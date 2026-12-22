/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.crypto.AeadCipher
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.e2e.MediaFileInput
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Media gate tests (round 48, design §3): the decide + encrypt +
 * key-send path — the decision matrix, the ciphertext part format,
 * the key/part id match, the cap refusal, and the never-silent
 * fallback.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class E2eMediaGateImplTest {

    private companion object {
        const val BOB = "+33612345678"
        const val NOW = 1_800_000_000_000L
        const val SUB_ID = 2
        const val CAP = 300L * 1024L
    }

    @TempDir
    lateinit var tempDir: File

    private class Harness(
        private val tempDir: File,
        val peerDao: FakeE2ePeerDao = FakeE2ePeerDao(),
        keySendResult: Outcome<Unit> = Outcome.Success(Unit),
    ) {
        val context = mockk<Context>()
        val sendManager = mockk<E2eSendManager>()
        val probeManager = mockk<E2eProbeManager>()
        val mediaCapability = mockk<E2eMediaCapabilityManager>(relaxed = true)
        val recorder = mockk<E2eFailureRecorder>(relaxed = true)
        val keyJsons = mutableListOf<String>()

        // Round 67 — a REAL store over the fake DAO (like the
        // receive tests): the retention tests assert on the
        // stored rows.
        val mediaKeyDao = FakeE2eMediaKeyDao()
        val mediaKeys = E2eMediaKeyStore(mediaKeyDao)

        val gate = E2eMediaGateImpl(
            peers = E2ePeerRepository(peerDao),
            sendManager = sendManager,
            probeManager = probeManager,
            preparer = E2eMediaFilePreparer(AeadCipher(), context),
            mediaCapability = mediaCapability,
            failureRecorder = recorder,
            mediaKeys = mediaKeys,
        )

        init {
            every { context.cacheDir } returns tempDir
            every { context.filesDir } returns tempDir
            every { probeManager.probeForSend(any(), any()) } just Runs
            val keyJsonSlot = slot<ByteArray>()
            coEvery {
                sendManager.sendMediaKey(any(), capture(keyJsonSlot), any(), any())
            } answers {
                keyJsons += String(keyJsonSlot.captured, Charsets.UTF_8)
                keySendResult
            }
        }

        fun seedPeer(
            state: E2ePeerState = E2ePeerState.ENCRYPTED,
            mediaCapable: Boolean = true,
            transferKeyCapable: Boolean = false,
            address: String = BOB,
        ) {
            peerDao.peers[address] = E2ePeerEntity(
                address = address,
                state = state,
                mediaCapable = mediaCapable,
                transferKeyCapable = transferKeyCapable,
                updatedAt = NOW,
            )
        }

        fun cipherDir(): File = File(tempDir, "media_encrypted")
    }

    private fun mediaFile(name: String, bytes: ByteArray): File =
        File(tempDir, name).apply { writeBytes(bytes) }

    private fun plaintextBytes(size: Int) = ByteArray(size) { (it % 251).toByte() }

    @Test
    fun `capable plus ENCRYPTED encrypts with an octet-stream relay-media part`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val bytes = plaintextBytes(1000)
        val file = mediaFile("photo.jpg", bytes)

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Encrypted::class.java)
        val attachments = (result as E2eMediaGate.PrepareResult.Encrypted).attachments
        assertThat(attachments).hasSize(1)
        assertThat(attachments[0].mimeType).isEqualTo("application/octet-stream")
        assertThat(attachments[0].kind)
            .isEqualTo(com.relay.sms.domain.mms.MmsAttachment.Kind.OTHER)
        assertThat(attachments[0].file.name).matches("relay-media-[0-9a-f]{16}\\.bin")
        // The ciphertext is the envelope (29 bytes) over the plaintext.
        assertThat(attachments[0].file.length()).isEqualTo(bytes.size + 29L)
    }

    @Test
    fun `ENCRYPTED but not media-capable sends plain and re-declares capability`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer(mediaCapable = false)
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        // Round 54 (design §8.4) — the current send stays plain
        // (never block the user on a first media send), but the
        // send itself re-declares OUR capability, so the peer's
        // announce-back makes the NEXT media send encrypt.
        assertThat(result).isEqualTo(E2eMediaGate.PrepareResult.Plain)
        // `now` is defaulted on both sides of the call, so it must
        // be matched with `any()` — the gate fills it at send time
        // and this verify would fill it again at verify time, and
        // the two millisecond values never agree.
        coVerify(exactly = 1) { harness.mediaCapability.announceIfNeeded(BOB, SUB_ID, any()) }
        assertThat(harness.keyJsons).isEmpty()
    }

    @Test
    fun `capable ENCRYPTED peer re-declares once on a media send`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Encrypted::class.java)
        // Kristin 2026-12-22: capability bits added after the peer
        // was last announced never re-declared, so media keys
        // stayed 2 segments. The gate re-declares on media send;
        // announceIfNeeded itself dedupes when nothing changed.
        coVerify(exactly = 1) { harness.mediaCapability.announceIfNeeded(BOB, SUB_ID, any()) }
    }

    @Test
    fun `the sent key decrypts the part and the id matches the filename`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val bytes = plaintextBytes(500)
        val file = mediaFile("photo.jpg", bytes)

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        val attachments = (result as E2eMediaGate.PrepareResult.Encrypted).attachments
        assertThat(harness.keyJsons).hasSize(1)
        val key = E2eMediaKeyMessage.decode(harness.keyJsons[0])!!
        assertThat(key.id).isEqualTo(E2eMediaKeyMessage.fileIdFromPartName(attachments[0].file.name))
        assertThat(key.mime).isEqualTo("image/jpeg")
        assertThat(key.sizeBytes).isEqualTo(bytes.size.toLong())
        assertThat(key.fileName).isEqualTo("photo.jpg")
        val decrypted = AeadCipher().decryptRaw(key.key, attachments[0].file.readBytes())
        assertThat(decrypted).isInstanceOf(Outcome.Success::class.java)
        assertThat((decrypted as Outcome.Success<ByteArray>).value).isEqualTo(bytes)
    }

    @Test
    fun `a key message goes out per file with distinct ids`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val files = listOf(
            MediaFileInput(mediaFile("a.jpg", plaintextBytes(100)), "image/jpeg"),
            MediaFileInput(mediaFile("b.jpg", plaintextBytes(200)), "image/jpeg"),
        )

        val result = harness.gate.prepareMediaSend(BOB, files, CAP, NOW, SUB_ID)

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Encrypted::class.java)
        assertThat(harness.keyJsons).hasSize(2)
        val ids = harness.keyJsons.map { E2eMediaKeyMessage.decode(it)!!.id }
        assertThat(ids).containsNoDuplicates()
        val partIds = (result as E2eMediaGate.PrepareResult.Encrypted).attachments
            .map { E2eMediaKeyMessage.fileIdFromPartName(it.file.name) }
        assertThat(partIds).containsExactlyElementsIn(ids)
    }

    @Test
    fun `not media-capable sends plain and never touches the key channel`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer(mediaCapable = false)
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        assertThat(result).isEqualTo(E2eMediaGate.PrepareResult.Plain)
        assertThat(harness.keyJsons).isEmpty()
        verify(exactly = 0) { harness.recorder.recordEvent(any(), any()) }
    }

    @Test
    fun `not ENCRYPTED sends plain and probes in the background`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer(state = E2ePeerState.PROBING)
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        assertThat(result).isEqualTo(E2eMediaGate.PrepareResult.Plain)
        assertThat(harness.keyJsons).isEmpty()
        verify { harness.probeManager.probeForSend(BOB, SUB_ID) }
    }

    @Test
    fun `an unknown peer sends plain and probes in the background`() = runTest {
        val harness = Harness(tempDir)
        // No peer row at all.
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        assertThat(result).isEqualTo(E2eMediaGate.PrepareResult.Plain)
        verify { harness.probeManager.probeForSend(BOB, SUB_ID) }
    }

    @Test
    fun `an encrypted send retains the sent key for a later key request`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Encrypted::class.java)
        // The retained key is the SAME key that went out (same id,
        // same bytes) — the responder re-sends this row, never a
        // re-encrypted key under a new id.
        assertThat(harness.keyJsons).hasSize(1)
        val sentKey = E2eMediaKeyMessage.decode(harness.keyJsons[0])!!
        val retained = harness.mediaKeys.get(sentKey.id)
        assertThat(retained).isEqualTo(sentKey)
        // Retention is silent: no key-arrival signal (nothing local
        // flips on a sent key — the part is on the receiver), so
        // the sync engine does not re-push the conversation.
        val arrival = kotlinx.coroutines.withTimeoutOrNull(100) {
            harness.mediaKeys.keyArrivals.first()
        }
        assertThat(arrival).isNull()
    }

    @Test
    fun `a key-send failure retains no key`() = runTest {
        val harness = Harness(tempDir, keySendResult = Outcome.Failure(AppError.Telephony("refused")))
        harness.seedPeer()
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        // The send fell back to plain: no encrypted part exists to
        // ask about, so no key is retained.
        assertThat(result).isEqualTo(E2eMediaGate.PrepareResult.FallbackToPlain)
        assertThat(harness.mediaKeyDao.keys).isEmpty()
    }

    @Test
    fun `a key-send failure falls back to plain and records it`() = runTest {
        val harness = Harness(tempDir, keySendResult = Outcome.Failure(AppError.Telephony("refused")))
        harness.seedPeer()
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        assertThat(result).isEqualTo(E2eMediaGate.PrepareResult.FallbackToPlain)
        verify { harness.recorder.recordEvent("e2e-media-fallback", any()) }
        // No temp files leak: the staged ciphertext is deleted.
        assertThat(harness.cipherDir().listFiles().orEmpty()).isEmpty()
    }

    @Test
    fun `ciphertext over the cap refuses loudly and sends no key`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        // 100 bytes plaintext + 29 envelope = 129 > the 100-byte cap.
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            100L,
            NOW,
            SUB_ID,
        )

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Refuse::class.java)
        assertThat((result as E2eMediaGate.PrepareResult.Refuse).message).contains("size cap")
        assertThat(harness.keyJsons).isEmpty()
        assertThat(harness.cipherDir().listFiles().orEmpty()).isEmpty()
    }

    @Test
    fun `an unreadable file falls back to plain and records it`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val missing = File(tempDir, "gone.jpg") // never created

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(missing, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
        )

        assertThat(result).isEqualTo(E2eMediaGate.PrepareResult.FallbackToPlain)
        verify { harness.recorder.recordEvent("e2e-media-fallback", any()) }
    }

    @Test
    fun `no files is plain`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()

        val result = harness.gate.prepareMediaSend(BOB, emptyList(), CAP, NOW, SUB_ID)

        assertThat(result).isEqualTo(E2eMediaGate.PrepareResult.Plain)
        assertThat(harness.keyJsons).isEmpty()
    }

    // ─────────────── Round 69 — captions ───────────────

    @Test
    fun `caption rides the first file's key message encrypted`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val files = listOf(
            MediaFileInput(mediaFile("a.jpg", plaintextBytes(100)), "image/jpeg"),
            MediaFileInput(mediaFile("b.jpg", plaintextBytes(200)), "image/jpeg"),
        )

        val result = harness.gate.prepareMediaSend(
            BOB,
            files,
            CAP,
            NOW,
            SUB_ID,
            caption = "regarde",
        )

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Encrypted::class.java)
        assertThat(harness.keyJsons).hasSize(2)
        val first = E2eMediaKeyMessage.decode(harness.keyJsons[0])!!
        val second = E2eMediaKeyMessage.decode(harness.keyJsons[1])!!
        assertThat(E2eMediaKeyMessage.decryptCaption(AeadCipher(), first)).isEqualTo("regarde")
        assertThat(second.captionB64).isNull()
        // The retained key carries the caption too, so a later
        // key request re-sends it encrypted.
        val retained = harness.mediaKeys.get(first.id)!!
        assertThat(E2eMediaKeyMessage.decryptCaption(AeadCipher(), retained)).isEqualTo("regarde")
    }

    @Test
    fun `no caption sends key messages without cap`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(BOB, listOf(MediaFileInput(file, "image/jpeg")), CAP, NOW, SUB_ID)

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Encrypted::class.java)
        assertThat(harness.keyJsons).hasSize(1)
        assertThat(E2eMediaKeyMessage.decode(harness.keyJsons[0])!!.captionB64).isNull()
    }

    @Test
    fun `a caption over the key-message budget refuses instead of going plain`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer()
        val file = mediaFile("photo.jpg", plaintextBytes(100))

        val result = harness.gate.prepareMediaSend(
            BOB,
            listOf(MediaFileInput(file, "image/jpeg")),
            CAP,
            NOW,
            SUB_ID,
            caption = "x".repeat(E2eMediaKeyMessage.MAX_CAPTION_BYTES + 1),
        )

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Refuse::class.java)
        assertThat(harness.keyJsons).isEmpty()
    }

    @Test
    fun `transfer capable peer gets one envelope for all chunks`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer(transferKeyCapable = true)
        val tid = "0123456789abcdef"
        for (index in 1..3) {
            val file = mediaFile(
                "relay-media-$tid-$index-of-3.mp4.part",
                plaintextBytes(100),
            )
            val result = harness.gate.prepareMediaSend(
                BOB,
                listOf(MediaFileInput(file, "video/mp4")),
                CAP,
                NOW,
                SUB_ID,
            )
            assertThat(result)
                .isInstanceOf(E2eMediaGate.PrepareResult.Encrypted::class.java)
        }

        assertThat(harness.keyJsons).hasSize(1)
        val transfer = E2eMediaKeyMessage.decodeTransfer(harness.keyJsons[0])!!
        assertThat(transfer.total).isEqualTo(3)
        assertThat(harness.mediaKeyDao.keys.values.map { it.chunkIndex })
            .containsExactly(1, 2, 3)
    }

    @Test
    fun `old peer keeps one v1 key per chunk`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer(transferKeyCapable = false)
        val tid = "0123456789abcdef"
        for (index in 1..3) {
            val file = mediaFile(
                "relay-media-$tid-$index-of-3.mp4.part",
                plaintextBytes(100),
            )
            harness.gate.prepareMediaSend(
                BOB,
                listOf(MediaFileInput(file, "video/mp4")),
                CAP,
                NOW,
                SUB_ID,
            )
        }

        assertThat(harness.keyJsons).hasSize(3)
        assertThat(harness.keyJsons.map { E2eMediaKeyMessage.decode(it) })
            .doesNotContain(null)
    }

    @Test
    fun `one batch of chunks sends one envelope`() = runTest {
        val harness = Harness(tempDir)
        harness.seedPeer(transferKeyCapable = true)
        val tid = "0123456789abcdef"
        val files = (1..3).map { index ->
            MediaFileInput(
                mediaFile("relay-media-$tid-$index-of-3.mp4.part", plaintextBytes(100)),
                "video/mp4",
            )
        }

        val result = harness.gate.prepareMediaSend(BOB, files, CAP, NOW, SUB_ID)

        assertThat(result).isInstanceOf(E2eMediaGate.PrepareResult.Encrypted::class.java)
        assertThat(harness.keyJsons).hasSize(1)
    }

    @Test
    fun `same transfer to a second peer gets its own envelope`() = runTest {
        val harness = Harness(tempDir)
        val carol = "+33698765432"
        harness.seedPeer(transferKeyCapable = true)
        harness.seedPeer(transferKeyCapable = true, address = carol)
        val tid = "0123456789abcdef"
        for (peer in listOf(BOB, carol)) {
            val file = mediaFile("relay-media-$tid-1-of-3.mp4.part", plaintextBytes(100))
            harness.gate.prepareMediaSend(
                peer,
                listOf(MediaFileInput(file, "video/mp4")),
                CAP,
                NOW,
                SUB_ID,
            )
        }

        assertThat(harness.keyJsons).hasSize(2)
        val masters = harness.keyJsons.map {
            E2eMediaKeyMessage.decodeTransfer(it)!!.master.toList()
        }
        assertThat(masters.distinct()).hasSize(2)
    }
}
