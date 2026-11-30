/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.mms.MmsAttachment
import com.relay.sms.domain.mms.MmsDispatcher
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.SendErrorCode
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.OutgoingMessageMirror
import com.relay.sms.domain.sender.SmsSender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Round 63 — **la bulle rouge d'un MMS se relance désormais.**
 *
 * L'ancienne garde (v1.28.3, audit global B-1) refusait tout MMS : le
 * chemin SMS repartait avec la légende seule, sans la pièce jointe.
 * `RetrySendUseCase` reconstruit désormais le MMS depuis la ligne
 * stockée + ses fichiers durables et le renvoie par [MmsDispatcher] —
 * le même chemin que le premier envoi. Ce fichier prouve le renvoi,
 * les refus restants (fichier disparu, chiffré non re-chiffrable,
 * ligne de groupe), et que le SMS ne change pas.
 *
 * Dans `:app` parce que `:domain` n'a pas mockk et que [ConversationRepository] est trop large
 * pour une doublure à la main.
 */
class RetrySendMmsTest {

    private val repo = mockk<ConversationRepository>()
    private val sender = mockk<SmsSender>()
    private val mirror = mockk<OutgoingMessageMirror>()
    private val blocked = mockk<BlockedNumberRepository>()
    private val gate = mockk<E2eSendGate>()
    private val mms = mockk<MmsDispatcher>()
    private val mediaGate = mockk<E2eMediaGate>()

    private fun useCase() = RetrySendUseCase(repo, sender, mirror, blocked, gate, mms, mediaGate)

    private fun ligne(
        type: Message.Type,
        address: String = ADDR,
        body: String = "légende",
        encrypted: Boolean = false,
    ) = Message(
        id = 42L,
        conversationId = 1L,
        address = address,
        body = body,
        type = type,
        direction = Message.Direction.OUTGOING,
        date = 0L,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.FAILED,
        errorCode = SendErrorCode.SYNCHRONOUS,
        attachmentsCount = if (type == Message.Type.MMS) 1 else 0,
        subId = null,
        scheduledAt = null,
        encrypted = encrypted,
    )

    private fun piece(
        file: File,
        mimeType: String = "image/jpeg",
        durationMs: Long? = null,
    ) = Attachment(
        id = 1L,
        messageId = 42L,
        mimeType = mimeType,
        fileName = file.name,
        sizeBytes = file.length(),
        localUri = file.absolutePath,
        width = null,
        height = null,
        durationMs = durationMs,
    )

    private fun fichier(dir: File, nom: String): File =
        File(dir, nom).apply { writeBytes(ByteArray(64) { 1 }) }

    @Test
    fun `un MMS en echec repart par le chemin MMS avec ses pieces jointes`(@TempDir dir: File) = runTest {
        val photo = fichier(dir, "photo.jpg")
        coEvery { repo.findMessageForResend(42L) } returns ligne(Message.Type.MMS)
        coEvery { repo.findAttachmentsForMessage(42L) } returns listOf(piece(photo))
        coEvery { blocked.isBlocked(any()) } returns false
        coEvery { mirror.resetOutgoingForRetry(42L) } returns 2
        coEvery { mms.sendMediaMms(42L, listOf(ADDR), any(), "légende", null, false) } returns
            Outcome.Success(Unit)

        val issue = useCase().invoke(42L)

        assertThat(issue).isEqualTo(Outcome.Success(Unit))
        coVerify(exactly = 1) { mirror.resetOutgoingForRetry(42L) }
        val pieces = slot<List<MmsAttachment>>()
        coVerify(exactly = 1) {
            mms.sendMediaMms(42L, listOf(ADDR), capture(pieces), "légende", null, false)
        }
        assertThat(pieces.captured).hasSize(1)
        assertThat(pieces.captured.single().file).isEqualTo(photo)
        assertThat(pieces.captured.single().mimeType).isEqualTo("image/jpeg")
        assertThat(pieces.captured.single().kind).isEqualTo(MmsAttachment.Kind.IMAGE)
        // Jamais par le chemin SMS : la légende seule ne part pas.
        coVerify(exactly = 0) { sender.send(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { mediaGate.prepareMediaSend(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `une note vocale en echec repart par le chemin vocal, sans son apercu en texte`(
        @TempDir dir: File,
    ) = runTest {
        val audio = fichier(dir, "note.m4a")
        coEvery { repo.findMessageForResend(42L) } returns ligne(Message.Type.MMS, body = "🎤 0:07")
        coEvery { repo.findAttachmentsForMessage(42L) } returns
            listOf(piece(audio, mimeType = "audio/mpeg", durationMs = 7_000L))
        coEvery { blocked.isBlocked(any()) } returns false
        coEvery { mirror.resetOutgoingForRetry(42L) } returns 2
        coEvery { mms.sendVoiceMms(42L, listOf(ADDR), any(), "audio/mpeg", null, false) } returns
            Outcome.Success(Unit)

        val issue = useCase().invoke(42L)

        assertThat(issue).isEqualTo(Outcome.Success(Unit))
        coVerify(exactly = 1) {
            mms.sendVoiceMms(42L, listOf(ADDR), audio, "audio/mpeg", null, false)
        }
        coVerify(exactly = 0) { mms.sendMediaMms(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `un fichier joint disparu refuse sans rien ecrire ni envoyer`(@TempDir dir: File) = runTest {
        val disparu = File(dir, "partie.jpg")
        coEvery { repo.findMessageForResend(42L) } returns ligne(Message.Type.MMS)
        coEvery { repo.findAttachmentsForMessage(42L) } returns listOf(piece(disparu))
        coEvery { blocked.isBlocked(any()) } returns false

        val issue = useCase().invoke(42L)

        assertThat(issue).isEqualTo(Outcome.Failure(AppError.MmsRetryUnsupported))
        // Le refus est AVANT la rétrogradation : la ligne reste FAILED.
        coVerify(exactly = 0) { mirror.resetOutgoingForRetry(any()) }
        coVerify(exactly = 0) { mms.sendMediaMms(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { mms.sendVoiceMms(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `un MMS chiffre repart chiffre, jamais en clair`(@TempDir dir: File) = runTest {
        val photo = fichier(dir, "photo.jpg")
        val chiffre = fichier(dir, "relay-media-1.bin")
        coEvery { repo.findMessageForResend(42L) } returns ligne(Message.Type.MMS, encrypted = true)
        coEvery { repo.findAttachmentsForMessage(42L) } returns listOf(piece(photo))
        coEvery { blocked.isBlocked(any()) } returns false
        coEvery { mirror.resetOutgoingForRetry(42L) } returns 2
        // Round 69 — the stored caption ("légende") re-encrypts
        // with the fresh key; the re-send itself carries no plain
        // caption (the `null` textBody below).
        val caption = slot<String?>()
        coEvery {
            mediaGate.prepareMediaSend(any(), any(), any(), any(), any(), captureNullable(caption))
        } returns
            E2eMediaGate.PrepareResult.Encrypted(
                listOf(MmsAttachment(chiffre, "application/octet-stream", MmsAttachment.Kind.OTHER)),
            )
        coEvery { mms.sendMediaMms(42L, listOf(ADDR), any(), null, null, false) } returns
            Outcome.Success(Unit)

        val issue = useCase().invoke(42L)

        assertThat(issue).isEqualTo(Outcome.Success(Unit))
        assertThat(caption.captured).isEqualTo("légende")
        val pieces = slot<List<MmsAttachment>>()
        coVerify(exactly = 1) {
            mms.sendMediaMms(42L, listOf(ADDR), capture(pieces), null, null, false)
        }
        assertThat(pieces.captured.single().file).isEqualTo(chiffre)
        // Le fichier chiffré temporaire est supprimé après la remise,
        // le fichier en clair, lui, reste (il appartient à la ligne).
        assertThat(chiffre.exists()).isFalse()
        assertThat(photo.exists()).isTrue()
        coVerify(exactly = 0) { sender.send(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `un MMS chiffre dont le pair n'est plus chiffre refuse au lieu d'envoyer en clair`(
        @TempDir dir: File,
    ) = runTest {
        val photo = fichier(dir, "photo.jpg")
        coEvery { repo.findMessageForResend(42L) } returns ligne(Message.Type.MMS, encrypted = true)
        coEvery { repo.findAttachmentsForMessage(42L) } returns listOf(piece(photo))
        coEvery { blocked.isBlocked(any()) } returns false
        coEvery { mirror.resetOutgoingForRetry(42L) } returns 2
        coEvery { mirror.updateOutgoingStatus(any(), any(), any(), any()) } returns true
        coEvery { mediaGate.prepareMediaSend(any(), any(), any(), any(), any(), any()) } returns
            E2eMediaGate.PrepareResult.Plain

        val issue = useCase().invoke(42L)

        assertThat(issue).isEqualTo(Outcome.Failure(AppError.MmsRetryUnsupported))
        coVerify(exactly = 0) { mms.sendMediaMms(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { sender.send(any(), any(), any(), any(), any(), any()) }
        // Le refus est APRÈS la rétrogradation : la branche d'échec
        // remet la ligne en FAILED, elle ne reste pas PENDING.
        coVerify(exactly = 1) {
            mirror.updateOutgoingStatus(42L, MessageStatus.FAILED, SendErrorCode.SYNCHRONOUS, 2)
        }
    }

    @Test
    fun `un MMS chiffre refuse par le gate echoue avec le motif`(@TempDir dir: File) = runTest {
        val photo = fichier(dir, "photo.jpg")
        coEvery { repo.findMessageForResend(42L) } returns ligne(Message.Type.MMS, encrypted = true)
        coEvery { repo.findAttachmentsForMessage(42L) } returns listOf(piece(photo))
        coEvery { blocked.isBlocked(any()) } returns false
        coEvery { mirror.resetOutgoingForRetry(42L) } returns 2
        coEvery { mirror.updateOutgoingStatus(any(), any(), any(), any()) } returns true
        coEvery { mediaGate.prepareMediaSend(any(), any(), any(), any(), any(), any()) } returns
            E2eMediaGate.PrepareResult.Refuse("ciphertext over the cap")

        val issue = useCase().invoke(42L)

        assertThat(issue).isEqualTo(Outcome.Failure(AppError.Validation("ciphertext over the cap")))
        coVerify(exactly = 0) { mms.sendMediaMms(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `une ligne de MMS de groupe est refusee, typiquement, sans rien ecrire ni envoyer`() =
        runTest {
            coEvery { repo.findMessageForResend(42L) } returns ligne(
                Message.Type.MMS,
                address = "0617332729;0607231541",
            )
            coEvery { blocked.isBlocked(any()) } returns false

            val issue = useCase().invoke(42L)

            assertThat(issue).isEqualTo(Outcome.Failure(AppError.GroupEchoRetryUnsupported))
            coVerify(exactly = 0) { mirror.resetOutgoingForRetry(any()) }
            coVerify(exactly = 0) { mms.sendMediaMms(any(), any(), any(), any(), any(), any()) }
        }

    /**
     * Contrôle POSITIF, sans lequel les précédents ne prouveraient rien : une garde qui
     * refuserait tout passerait les tests ci-dessus et tuerait la relance des SMS.
     */
    @Test
    fun `un SMS en echec repart par le meme chemin`() = runTest {
        coEvery { repo.findMessageForResend(42L) } returns ligne(Message.Type.SMS)
        coEvery { blocked.isBlocked(any()) } returns false
        coEvery { mirror.resetOutgoingForRetry(42L) } returns 2
        every { sender.send(42L, ADDR, "légende", null, any(), attempt = 2) } returns
            Outcome.Success(Unit)

        val issue = useCase().invoke(42L)

        assertThat(issue).isEqualTo(Outcome.Success(Unit))
        coVerify(exactly = 1) { mirror.resetOutgoingForRetry(42L) }
        coVerify(exactly = 0) { mms.sendMediaMms(any(), any(), any(), any(), any(), any()) }
    }

    private companion object {
        const val ADDR = "+33611111111"
    }
}
