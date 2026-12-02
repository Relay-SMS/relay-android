/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.mms.OutgoingAttachmentStore
import com.relay.sms.domain.model.PhoneAddress
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Item 9 — the display name rides from the payload into the
 * durable promotion: the use case passes
 * [SendMediaMmsUseCase.AttachmentPayload.displayName] to
 * [OutgoingAttachmentStore.promoteToDurable] (the store keeps the
 * original filename), and a payload without one promotes with
 * `null` (the historical generated `out-…` name).
 */
class SendMediaMmsDisplayNameTest {

    /** A store that records every promotion and returns the staged file. */
    private class RecordingStore : OutgoingAttachmentStore {
        val promoted = mutableListOf<Pair<File, String?>>()

        override fun promoteToDurable(staged: File, displayName: String?): File {
            promoted += staged to displayName
            return staged
        }
    }

    private fun useCase(store: OutgoingAttachmentStore) = SendMediaMmsUseCase(
        defaultAppManager = alwaysDefaultSmsApp(),
        blockedRepo = BlockedList(emptySet()),
        mirror = NoopMirror(),
        sender = RecordingMmsDispatcher(),
        settings = DefaultSettingsSource(),
        attachmentStore = store,
    )

    @Test
    fun `the display name reaches the promotion`(@TempDir dir: File) = runTest {
        val store = RecordingStore()
        val staged = File(dir, "1793123456789-a1b2c3d4.pdf").apply { writeBytes(ByteArray(64) { 1 }) }

        val result = useCase(store).invoke(
            recipients = listOf(PhoneAddress.of("+33611111111")),
            attachments = listOf(
                SendMediaMmsUseCase.AttachmentPayload(
                    file = staged,
                    mimeType = "application/pdf",
                    displayName = "my report.pdf",
                ),
            ),
        )

        assertThat(result).isInstanceOf(Outcome.Success::class.java)
        assertThat(store.promoted).containsExactly(staged to "my report.pdf")
    }

    @Test
    fun `a payload without a display name promotes with null`(@TempDir dir: File) = runTest {
        val store = RecordingStore()
        val staged = File(dir, "1793123456789-a1b2c3d4.pdf").apply { writeBytes(ByteArray(64) { 1 }) }

        val result = useCase(store).invoke(
            recipients = listOf(PhoneAddress.of("+33611111111")),
            attachments = listOf(
                SendMediaMmsUseCase.AttachmentPayload(staged, "application/pdf"),
            ),
        )

        assertThat(result).isInstanceOf(Outcome.Success::class.java)
        assertThat(store.promoted).containsExactly(staged to null)
    }
}
