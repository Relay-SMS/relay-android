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
import com.relay.sms.domain.e2e.E2eGroupSendGate
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.e2e.MediaFileInput
import com.relay.sms.domain.mms.CHUNK_ENCRYPTION_REFUSED
import com.relay.sms.domain.mms.MmsAttachment
import com.relay.sms.domain.mms.isChunkedTransferName
import com.relay.sms.domain.model.PhoneAddress
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Chunked Relay-to-Relay transfers (HD media / sticker / pack
 * chunks) must refuse visibly instead of dispatching plain when
 * encryption cannot happen. Normal media keeps its plain and
 * fallback behavior (covered in [SendMediaMmsE2eTest]).
 */
class SendMediaChunkRefusalTest {

    private companion object {
        const val ALICE = "+33611111111"
        const val BOB = "+33622222222"
    }

    private class FakeMediaGate(
        private val result: E2eMediaGate.PrepareResult =
            E2eMediaGate.PrepareResult.Plain,
    ) : E2eMediaGate {
        override suspend fun prepareMediaSend(
            address: String,
            files: List<MediaFileInput>,
            maxTotalBytes: Long,
            date: Long,
            subId: Int?,
            caption: String?,
            messageId: String?,
        ): E2eMediaGate.PrepareResult = result
    }

    private class FakeGroupMediaGate(
        private val result: E2eGroupSendGate.GroupMediaPrepareResult,
    ) : E2eGroupSendGate {
        override suspend fun decideGroupSend(
            memberAddresses: List<String>,
            body: String,
        ): E2eGroupSendGate.Decision = E2eGroupSendGate.Decision.Plain

        override suspend fun encryptGroupMessage(
            memberAddresses: List<String>,
            body: String,
            subId: Int?,
            date: Long,
            payloadType: E2ePayloadType,
        ): Outcome<E2eGroupSendGate.EncryptedGroupMessage> =
            Outcome.Failure(AppError.Validation("unused in chunk tests"))

        override suspend fun recordGroupActivated(memberAddresses: List<String>, now: Long) = Unit

        override suspend fun decideGroupMediaSend(
            memberAddresses: List<String>,
        ): E2eGroupSendGate.Decision = E2eGroupSendGate.Decision.Plain

        override suspend fun prepareGroupMediaSend(
            memberAddresses: List<String>,
            files: List<MediaFileInput>,
            maxTotalBytes: Long,
            date: Long,
            subId: Int?,
            caption: String?,
            messageId: String?,
        ): E2eGroupSendGate.GroupMediaPrepareResult = result
    }

    private fun fichier(dir: File, nom: String): File =
        File(dir, nom).apply { writeBytes(ByteArray(64) { 1 }) }

    private fun chiffre(dir: File, id: String): MmsAttachment {
        val file = File(dir, "relay-media-$id.bin").apply { writeBytes(ByteArray(93) { 2 }) }
        return MmsAttachment(file, "application/octet-stream", MmsAttachment.Kind.OTHER)
    }

    private fun mediaUseCase(
        mirror: NoopMirror,
        dispatcher: RecordingMmsDispatcher,
        gate: E2eMediaGate,
        groupGate: E2eGroupSendGate = E2eGroupSendGate.NoOp,
    ) = SendMediaMmsUseCase(
        defaultAppManager = alwaysDefaultSmsApp(),
        blockedRepo = BlockedList(emptySet()),
        mirror = mirror,
        sender = dispatcher,
        settings = DefaultSettingsSource(),
        attachmentStore = PassthroughAttachmentStore(),
        mediaGate = gate,
        groupGate = groupGate,
    )

    private fun chunkPayload(dir: File, name: String) =
        SendMediaMmsUseCase.AttachmentPayload(
            fichier(dir, name),
            "application/octet-stream",
            displayName = name,
        )

    @Test
    fun `chunk names are recognized and encrypted parts are not chunks`() {
        assertThat(
            isChunkedTransferName("relay-media-0123456789abcdef-1-of-3.jpg.part"),
        ).isTrue()
        assertThat(
            isChunkedTransferName("relay-sticker-0123456789abcdef-2-of-3.webp.part"),
        ).isTrue()
        assertThat(
            isChunkedTransferName("relay-sticker-pack-0123456789abcdef-1-of-3.zippart"),
        ).isTrue()
        assertThat(isChunkedTransferName("relay-media-0123456789abcdef.bin")).isFalse()
        assertThat(isChunkedTransferName("photo.jpg")).isFalse()
        assertThat(isChunkedTransferName(null)).isFalse()
    }

    @Test
    fun `a chunk refuses when the peer is not media capable`(@TempDir dir: File) {
        val mirror = NoopMirror()
        val dispatcher = RecordingMmsDispatcher()
        val uc = mediaUseCase(mirror, dispatcher, FakeMediaGate())

        val out = runBlocking {
            uc.invoke(
                recipients = listOf(PhoneAddress.of(ALICE)),
                attachments = listOf(
                    chunkPayload(dir, "relay-media-0123456789abcdef-1-of-3.jpg.part"),
                ),
            )
        }

        assertThat(out).isInstanceOf(Outcome.Failure::class.java)
        assertThat(((out as Outcome.Failure).error as AppError.Validation).message)
            .isEqualTo(CHUNK_ENCRYPTION_REFUSED)
        assertThat(dispatcher.appels).isEqualTo(0)
        assertThat(mirror.lignes).isEmpty()
    }

    @Test
    fun `requireEncrypted media refuses plain like a chunk`(@TempDir dir: File) {
        // HD media that fits one MMS carries no chunk wire name,
        // but it was staged for an encrypted thread: a Plain gate
        // outcome must refuse, never dispatch the photo plain.
        val mirror = NoopMirror()
        val dispatcher = RecordingMmsDispatcher()
        val uc = mediaUseCase(mirror, dispatcher, FakeMediaGate())

        val out = runBlocking {
            uc.invoke(
                recipients = listOf(PhoneAddress.of(ALICE)),
                attachments = listOf(
                    SendMediaMmsUseCase.AttachmentPayload(
                        fichier(dir, "photo.jpg"),
                        "image/jpeg",
                        displayName = "photo.jpg",
                    ),
                ),
                requireEncrypted = true,
            )
        }

        assertThat(out).isInstanceOf(Outcome.Failure::class.java)
        assertThat(((out as Outcome.Failure).error as AppError.Validation).message)
            .isEqualTo(CHUNK_ENCRYPTION_REFUSED)
        assertThat(dispatcher.appels).isEqualTo(0)
        assertThat(mirror.lignes).isEmpty()
    }

    @Test
    fun `a chunk refuses instead of falling back to plain`(@TempDir dir: File) {
        val mirror = NoopMirror()
        val dispatcher = RecordingMmsDispatcher()
        val gate = FakeMediaGate(E2eMediaGate.PrepareResult.FallbackToPlain)
        val uc = mediaUseCase(mirror, dispatcher, gate)

        val out = runBlocking {
            uc.invoke(
                recipients = listOf(PhoneAddress.of(ALICE)),
                attachments = listOf(
                    chunkPayload(dir, "relay-sticker-0123456789abcdef-1-of-2.webp.part"),
                ),
            )
        }

        assertThat(out).isInstanceOf(Outcome.Failure::class.java)
        assertThat(dispatcher.appels).isEqualTo(0)
        assertThat(mirror.lignes).isEmpty()
    }

    @Test
    fun `a pack chunk refuses plain and an encrypted chunk still sends`(@TempDir dir: File) {
        val mirror = NoopMirror()
        val dispatcher = RecordingMmsDispatcher()
        val part = chiffre(dir, "0123456789abcdef")
        val gate = FakeMediaGate(E2eMediaGate.PrepareResult.Encrypted(listOf(part)))
        val uc = mediaUseCase(mirror, dispatcher, gate)
        val name = "relay-sticker-pack-0123456789abcdef-1-of-2.zippart"

        val plainOut = runBlocking {
            mediaUseCase(NoopMirror(), RecordingMmsDispatcher(), FakeMediaGate()).invoke(
                recipients = listOf(PhoneAddress.of(ALICE)),
                attachments = listOf(chunkPayload(dir, name)),
            )
        }
        assertThat(plainOut).isInstanceOf(Outcome.Failure::class.java)

        val out = runBlocking {
            uc.invoke(
                recipients = listOf(PhoneAddress.of(ALICE)),
                attachments = listOf(chunkPayload(dir, name)),
            )
        }
        assertThat(out).isInstanceOf(Outcome.Success::class.java)
        assertThat(dispatcher.dernierPiecesJointes).containsExactly(part)
        assertThat(mirror.lignes.single().encrypted).isTrue()
    }

    @Test
    fun `a chunk refuses on the gateless multi-recipient path`(@TempDir dir: File) {
        val mirror = NoopMirror()
        val dispatcher = RecordingMmsDispatcher()
        val uc = mediaUseCase(mirror, dispatcher, FakeMediaGate())

        val out = runBlocking {
            uc.invoke(
                recipients = listOf(PhoneAddress.of(ALICE), PhoneAddress.of(BOB)),
                attachments = listOf(
                    chunkPayload(dir, "relay-media-0123456789abcdef-1-of-3.mp4.part"),
                ),
                echoInGroup = true,
            )
        }

        assertThat(out).isInstanceOf(Outcome.Failure::class.java)
        assertThat(dispatcher.appels).isEqualTo(0)
        assertThat(mirror.lignes).isEmpty()
        assertThat(mirror.echos).isEmpty()
    }

    @Test
    fun `a chunk refuses when the group cannot encrypt media`(@TempDir dir: File) {
        val mirror = NoopMirror()
        val dispatcher = RecordingMmsDispatcher()
        val groupGate = FakeGroupMediaGate(
            E2eGroupSendGate.GroupMediaPrepareResult.Plain,
        )
        val uc = mediaUseCase(mirror, dispatcher, FakeMediaGate(), groupGate = groupGate)

        val out = runBlocking {
            uc.invoke(
                recipients = listOf(PhoneAddress.of(ALICE), PhoneAddress.of(BOB)),
                attachments = listOf(
                    chunkPayload(dir, "relay-media-0123456789abcdef-1-of-3.jpg.part"),
                ),
                groupMms = true,
            )
        }

        assertThat(out).isInstanceOf(Outcome.Failure::class.java)
        assertThat(dispatcher.appels).isEqualTo(0)
        assertThat(mirror.lignes).isEmpty()
    }
}
