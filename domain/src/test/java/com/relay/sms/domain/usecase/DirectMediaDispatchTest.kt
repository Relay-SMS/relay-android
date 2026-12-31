/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.e2e.DirectMediaGate
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.e2e.MediaFileInput
import com.relay.sms.domain.mms.MmsAttachment
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.PhoneAddress
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Direct media at the use-case seam: a preparation that
 * deferred its key SMS attempts direct before any MMS;
 * Delivered marks the row DELIVERED with no MMS dispatch,
 * FallbackToMms dispatches the MMS exactly once, Cancelled
 * dispatches nothing, Failed dispatches nothing and fails
 * the row. No deferral (old peer) never touches the gate.
 */
class DirectMediaDispatchTest {

    private companion object {
        const val ALICE = "+33611111111"
    }

    private class FakeDirectGate(
        var outcome: DirectMediaGate.Outcome,
    ) : DirectMediaGate {
        val requests = mutableListOf<DirectMediaGate.Request>()
        override suspend fun isEligible(address: String): Boolean = true
        override suspend fun attempt(
            request: DirectMediaGate.Request,
        ): DirectMediaGate.Outcome {
            requests += request
            return outcome
        }
    }

    private class FakeMediaGate(
        private val result: E2eMediaGate.PrepareResult,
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

    private fun run(
        dir: File,
        directOutcome: DirectMediaGate.Outcome,
        defer: Boolean = true,
    ): Triple<Outcome<*>, RecordingMmsDispatcher, NoopMirror> {
        val mirror = NoopMirror()
        val dispatcher = RecordingMmsDispatcher()
        val partFile = File(dir, "relay-media-0123456789abcdef.bin")
            .apply { writeBytes(ByteArray(93) { 2 }) }
        val part = MmsAttachment(
            partFile,
            "application/octet-stream",
            MmsAttachment.Kind.OTHER,
        )
        val gate = FakeMediaGate(
            E2eMediaGate.PrepareResult.Encrypted(
                attachments = listOf(part),
                directKeyPayloads = if (defer) {
                    listOf(byteArrayOf(1, 2, 3))
                } else {
                    null
                },
            ),
        )
        val direct = FakeDirectGate(directOutcome)
        val uc = SendMediaMmsUseCase(
            defaultAppManager = alwaysDefaultSmsApp(),
            blockedRepo = BlockedList(emptySet()),
            mirror = mirror,
            sender = dispatcher,
            settings = DefaultSettingsSource(),
            attachmentStore = PassthroughAttachmentStore(),
            mediaGate = gate,
            directGate = direct,
        )
        val photo = File(dir, "photo.jpg").apply { writeBytes(ByteArray(64)) }
        val out = runBlocking {
            uc.invoke(
                recipients = listOf(PhoneAddress.of(ALICE)),
                attachments = listOf(
                    SendMediaMmsUseCase.AttachmentPayload(photo, "image/jpeg"),
                ),
                textBody = "regarde",
            )
        }
        if (defer) {
            assertThat(direct.requests).hasSize(1)
            assertThat(direct.requests[0].keyPayloads[0])
                .isEqualTo(byteArrayOf(1, 2, 3))
            assertThat(direct.requests[0].caption).isEqualTo("regarde")
        } else {
            assertThat(direct.requests).isEmpty()
        }
        return Triple(out, dispatcher, mirror)
    }

    @Test
    fun `delivered direct marks delivered and dispatches no MMS`(
        @TempDir dir: File,
    ) {
        val (out, dispatcher, mirror) =
            run(dir, DirectMediaGate.Outcome.Delivered)
        assertThat(out).isInstanceOf(Outcome.Success::class.java)
        assertThat(dispatcher.appelsMedia).isEqualTo(0)
        assertThat(mirror.statuts.map { it.second })
            .contains(MessageStatus.DELIVERED)
    }

    @Test
    fun `fallback dispatches the MMS exactly once`(@TempDir dir: File) {
        val (out, dispatcher, _) =
            run(dir, DirectMediaGate.Outcome.FallbackToMms)
        assertThat(out).isInstanceOf(Outcome.Success::class.java)
        assertThat(dispatcher.appelsMedia).isEqualTo(1)
    }

    @Test
    fun `cancelled dispatches nothing`(@TempDir dir: File) {
        val (out, dispatcher, mirror) =
            run(dir, DirectMediaGate.Outcome.Cancelled)
        assertThat(out).isInstanceOf(Outcome.Success::class.java)
        assertThat(dispatcher.appelsMedia).isEqualTo(0)
        assertThat(mirror.statuts.map { it.second })
            .doesNotContain(MessageStatus.DELIVERED)
    }

    @Test
    fun `failed dispatches nothing and fails the row`(@TempDir dir: File) {
        val (out, dispatcher, mirror) =
            run(dir, DirectMediaGate.Outcome.Failed("key refused"))
        assertThat(dispatcher.appelsMedia).isEqualTo(0)
        assertThat(mirror.statuts.map { it.second })
            .contains(MessageStatus.FAILED)
    }

    @Test
    fun `no deferral never attempts direct`(@TempDir dir: File) {
        val (out, dispatcher, _) =
            run(dir, DirectMediaGate.Outcome.Delivered, defer = false)
        assertThat(out).isInstanceOf(Outcome.Success::class.java)
        assertThat(dispatcher.appelsMedia).isEqualTo(1)
    }
}
