/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.settings.EncryptionSettings
import com.relay.sms.sync.E2eSyncSource
import com.relay.sms.sync.client.ClientActionSender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Quick-reply read receipt: a notification reply / mark-read
 * sends the same receipt the thread screen sends — 0x07 for a
 * 1:1, 0x08 for a group — through the hub's gated send in hub
 * mode and through the `send_read_receipt` frame in client
 * mode, and sends nothing when the toggle is off, the settings
 * are unreadable, or the conversation is gone. The session
 * gates themselves (ENCRYPTED peer / encrypted group) live in
 * the hub send and are pinned by its own tests; here the
 * routing, the toggle, and the watermark are what is pinned.
 */
class NotificationReadReceiptSenderTest {

    private val nowMs = NOW_MS

    private class Harness(
        conversation: Conversation?,
        settingsValue: AppSettings?,
        messages: List<Message> = listOf(incomingMessage(NOW_MS)),
    ) {
        val e2eSource = mockk<E2eSyncSource>()
        val clientSender = mockk<ClientActionSender>()
        val sender: NotificationReadReceiptSender

        init {
            val repository = mockk<ConversationRepository>()
            coEvery { repository.findById(CONV_ID) } returns conversation
            every { repository.observeMessages(CONV_ID) } returns flowOf(messages)
            val settings = mockk<AppSettingsSource>()
            coEvery { settings.hydratedOrNull() } returns settingsValue
            coEvery { e2eSource.sendReadReceipt(any(), any()) } returns true
            coEvery { e2eSource.sendGroupReadReceipt(any(), any()) } returns true
            coEvery { clientSender.sendReadReceipt(any(), any()) } returns true
            coEvery { clientSender.sendGroupReadReceipt(any(), any()) } returns true
            sender = NotificationReadReceiptSender(repository, settings, e2eSource, clientSender)
        }

        fun verifyNothingSent() {
            coVerify(exactly = 0) { e2eSource.sendReadReceipt(any(), any()) }
            coVerify(exactly = 0) { e2eSource.sendGroupReadReceipt(any(), any()) }
            coVerify(exactly = 0) { clientSender.sendReadReceipt(any(), any()) }
            coVerify(exactly = 0) { clientSender.sendGroupReadReceipt(any(), any()) }
        }
    }

    @Test
    fun `hub 1-1 sends the 0x07 receipt with the readable watermark`() = runTest {
        // The newest readable incoming message is dated ahead of
        // this clock (peer clock fast): the honest watermark is
        // that message's date, exactly as the thread path's is.
        // A newer decrypt-failed message must not raise it — it
        // was never read (Kristin 2026-12-15).
        val futureDated = nowMs + 60_000L
        val h = Harness(
            conversation(addresses = 1, lastMessageAt = nowMs),
            AppSettings(),
            messages = listOf(
                incomingMessage(futureDated),
                incomingMessage(futureDated + 60_000L, decryptFailed = true),
            ),
        )

        assertThat(h.sender.sendForConversation(CONV_ID, futureDated, nowMs)).isTrue()

        coVerify(exactly = 1) { h.e2eSource.sendReadReceipt(CONV_ID, futureDated) }
        coVerify(exactly = 0) { h.e2eSource.sendGroupReadReceipt(any(), any()) }
        coVerify(exactly = 0) { h.clientSender.sendReadReceipt(any(), any()) }
        coVerify(exactly = 0) { h.clientSender.sendGroupReadReceipt(any(), any()) }
    }

    @Test
    fun `hub group sends the 0x08 group receipt`() = runTest {
        val h = Harness(
            conversation(addresses = 2, lastMessageAt = nowMs - 60_000L),
            AppSettings(),
        )

        assertThat(h.sender.sendForConversation(CONV_ID, 0L, nowMs)).isTrue()

        coVerify(exactly = 1) { h.e2eSource.sendGroupReadReceipt(CONV_ID, nowMs) }
        coVerify(exactly = 0) { h.e2eSource.sendReadReceipt(any(), any()) }
        coVerify(exactly = 0) { h.clientSender.sendReadReceipt(any(), any()) }
        coVerify(exactly = 0) { h.clientSender.sendGroupReadReceipt(any(), any()) }
    }

    @Test
    fun `client 1-1 rides the send_read_receipt frame to the hub`() = runTest {
        val h = Harness(
            conversation(addresses = 1, lastMessageAt = nowMs - 60_000L),
            AppSettings(mode = DeviceMode.CLIENT),
        )

        assertThat(h.sender.sendForConversation(CONV_ID, 0L, nowMs)).isTrue()

        coVerify(exactly = 1) { h.clientSender.sendReadReceipt(CONV_ID, nowMs) }
        coVerify(exactly = 0) { h.clientSender.sendGroupReadReceipt(any(), any()) }
        coVerify(exactly = 0) { h.e2eSource.sendReadReceipt(any(), any()) }
        coVerify(exactly = 0) { h.e2eSource.sendGroupReadReceipt(any(), any()) }
    }

    @Test
    fun `client group rides the send_group_read_receipt frame to the hub`() = runTest {
        val h = Harness(
            conversation(addresses = 2, lastMessageAt = nowMs - 60_000L),
            AppSettings(mode = DeviceMode.CLIENT),
        )

        assertThat(h.sender.sendForConversation(CONV_ID, 0L, nowMs)).isTrue()

        coVerify(exactly = 1) { h.clientSender.sendGroupReadReceipt(CONV_ID, nowMs) }
        coVerify(exactly = 0) { h.clientSender.sendReadReceipt(any(), any()) }
        coVerify(exactly = 0) { h.e2eSource.sendReadReceipt(any(), any()) }
        coVerify(exactly = 0) { h.e2eSource.sendGroupReadReceipt(any(), any()) }
    }

    @Test
    fun `only a decrypt-failed incoming sends nothing`() = runTest {
        val h = Harness(
            conversation(addresses = 1, lastMessageAt = nowMs),
            AppSettings(),
            messages = listOf(incomingMessage(nowMs, decryptFailed = true)),
        )

        assertThat(h.sender.sendForConversation(CONV_ID, 0L, nowMs)).isFalse()

        h.verifyNothingSent()
    }

    @Test
    fun `the read-receipts toggle off sends nothing`() = runTest {
        val h = Harness(
            conversation(addresses = 1, lastMessageAt = nowMs),
            AppSettings(encryption = EncryptionSettings(readReceipts = false)),
        )

        assertThat(h.sender.sendForConversation(CONV_ID, 0L, nowMs)).isFalse()

        h.verifyNothingSent()
    }

    @Test
    fun `unreadable settings fail closed and send nothing`() = runTest {
        val h = Harness(conversation(addresses = 1, lastMessageAt = nowMs), null)

        assertThat(h.sender.sendForConversation(CONV_ID, 0L, nowMs)).isFalse()

        h.verifyNothingSent()
    }

    @Test
    fun `a missing conversation sends nothing`() = runTest {
        val h = Harness(null, AppSettings())

        assertThat(h.sender.sendForConversation(CONV_ID, 0L, nowMs)).isFalse()

        h.verifyNothingSent()
    }

    private fun conversation(addresses: Int, lastMessageAt: Long): Conversation = Conversation(
        id = CONV_ID,
        threadId = null,
        addresses = listOf("+33612345678", "+33687654321")
            .take(addresses)
            .map { PhoneAddress.of(it) },
        displayName = null,
        lastMessageAt = lastMessageAt,
        lastMessagePreview = null,
        unreadCount = 0,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
    )

    private companion object {
        const val CONV_ID = 7L
        const val NOW_MS = 1_800_000_000_000L

        fun incomingMessage(date: Long, decryptFailed: Boolean = false): Message = Message(
            id = date,
            conversationId = CONV_ID,
            address = "+33612345678",
            body = if (decryptFailed) "" else "hello",
            type = Message.Type.SMS,
            direction = Message.Direction.INCOMING,
            date = date,
            dateSent = date,
            read = true,
            starred = false,
            status = Message.Status.RECEIVED,
            errorCode = null,
            attachmentsCount = 0,
            subId = null,
            scheduledAt = null,
            encrypted = true,
            decryptFailed = decryptFailed,
        )
    }
}
