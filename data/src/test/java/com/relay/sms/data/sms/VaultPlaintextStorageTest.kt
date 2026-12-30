/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.sms

import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Vault suppression for readable Android storage: move-in
 * scrubs plaintext provider copies of encrypted texts,
 * move-out restores them only with the toggle ON.
 */
class VaultPlaintextStorageTest {

    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val reader = mockk<TelephonyReader>(relaxed = true)
    private val settings = mockk<AppSettingsSource>(relaxed = true)

    private fun storage(toggleOn: Boolean): VaultPlaintextStorage {
        coEvery { settings.hydratedOrNull() } returns AppSettings(
            encryption = EncryptionSettings(
                plaintextSystemStorage = toggleOn,
            ),
        )
        return VaultPlaintextStorage(
            conversationDao,
            messageDao,
            reader,
            settings,
        )
    }

    private fun conversation(
        id: Long = 7L,
        addressesCsv: String = "+15551234567",
        inVault: Boolean = false,
    ) = ConversationEntity(
        id = id,
        threadId = null,
        addressesCsv = addressesCsv,
        displayName = null,
        lastMessageAt = 0L,
        lastMessagePreview = null,
        inVault = inVault,
    )

    private fun message(
        id: Long = 11L,
        body: String = "secret text",
        direction: MessageDirection = MessageDirection.INCOMING,
        telephonyUri: String? = "content://sms/42",
        encrypted: Boolean = true,
        status: MessageStatus = MessageStatus.RECEIVED,
    ) = MessageEntity(
        id = id,
        conversationId = 7L,
        telephonyUri = telephonyUri,
        address = "+15551234567",
        body = body,
        type = MessageType.SMS,
        direction = direction,
        date = 1_000L,
        dateSent = 1_000L,
        read = true,
        status = status,
        encrypted = encrypted,
    )

    private fun stubConversation(
        conversation: ConversationEntity,
        messages: List<MessageEntity>,
    ) {
        coEvery { conversationDao.findById(conversation.id) } returns
            conversation
        coEvery {
            messageDao.findByConversation(conversation.id)
        } returns messages
    }

    @Test
    fun `scrub deletes a linked readable copy and unlinks it`() = runTest {
        stubConversation(
            conversation(inVault = true),
            listOf(message()),
        )
        every { reader.providerSmsBody("content://sms/42") } returns
            "secret text"
        every { reader.deleteProviderSms("content://sms/42") } returns true

        storage(toggleOn = true).scrubConversations(listOf(7L))

        verify(exactly = 1) { reader.deleteProviderSms("content://sms/42") }
        coVerify(exactly = 1) { messageDao.setTelephonyUri(11L, null) }
    }

    @Test
    fun `scrub keeps ciphertext fragment rows`() = runTest {
        stubConversation(
            conversation(inVault = true),
            listOf(message()),
        )
        every { reader.providerSmsBody("content://sms/42") } returns
            "RLY1:abc123:1/2:payload"

        storage(toggleOn = true).scrubConversations(listOf(7L))

        verify(exactly = 0) { reader.deleteProviderSms(any()) }
        verify(exactly = 0) {
            reader.deleteOneProviderSmsMatching(any(), any(), any(), any())
        }
    }

    @Test
    fun `scrub deletes unlinked per-member group copies`() = runTest {
        stubConversation(
            conversation(
                addressesCsv = "+15551234567;+15557654321",
                inVault = true,
            ),
            listOf(
                message(
                    direction = MessageDirection.OUTGOING,
                    telephonyUri = null,
                    status = MessageStatus.SENT,
                ),
            ),
        )

        storage(toggleOn = true).scrubConversations(listOf(7L))

        verify(exactly = 1) {
            reader.deleteOneProviderSmsMatching(
                "+15551234567",
                "secret text",
                1_000L,
                false,
            )
        }
        verify(exactly = 1) {
            reader.deleteOneProviderSmsMatching(
                "+15557654321",
                "secret text",
                1_000L,
                false,
            )
        }
    }

    @Test
    fun `scrub leaves plain texts alone`() = runTest {
        stubConversation(
            conversation(inVault = true),
            listOf(message(encrypted = false)),
        )

        storage(toggleOn = true).scrubConversations(listOf(7L))

        verify(exactly = 0) { reader.providerSmsBody(any()) }
        verify(exactly = 0) { reader.deleteProviderSms(any()) }
    }

    @Test
    fun `restore rewrites a linked fragment row when toggle on`() = runTest {
        stubConversation(conversation(), listOf(message()))
        every { reader.providerSmsBody("content://sms/42") } returns
            "RLY1:abc123:1/2:payload"

        storage(toggleOn = true).restoreConversations(listOf(7L))

        verify(exactly = 1) {
            reader.replaceFragmentWithPlaintext(
                "content://sms/42",
                "+15551234567",
                "abc123",
                "secret text",
            )
        }
    }

    @Test
    fun `restore writes and links a missing copy when toggle on`() = runTest {
        stubConversation(
            conversation(),
            listOf(message(telephonyUri = null)),
        )
        every {
            reader.findProviderSmsMatching(
                "+15551234567", "secret text", 1_000L, true,
            )
        } returns null
        val uri = mockk<android.net.Uri>()
        every { uri.toString() } returns "content://sms/99"
        every {
            reader.insertInboxSms(
                "+15551234567", "secret text", 1_000L, null, true,
            )
        } returns uri

        storage(toggleOn = true).restoreConversations(listOf(7L))

        coVerify(exactly = 1) {
            messageDao.setTelephonyUri(11L, "content://sms/99")
        }
    }

    @Test
    fun `restore dedupes against an existing readable copy`() = runTest {
        stubConversation(
            conversation(),
            listOf(message(telephonyUri = null)),
        )
        every {
            reader.findProviderSmsMatching(
                "+15551234567", "secret text", 1_000L, true,
            )
        } returns "content://sms/77"

        storage(toggleOn = true).restoreConversations(listOf(7L))

        verify(exactly = 0) {
            reader.insertInboxSms(any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) {
            messageDao.setTelephonyUri(11L, "content://sms/77")
        }
    }

    @Test
    fun `restore does nothing when toggle off`() = runTest {
        stubConversation(
            conversation(),
            listOf(message(telephonyUri = null)),
        )

        storage(toggleOn = false).restoreConversations(listOf(7L))

        verify(exactly = 0) {
            reader.insertInboxSms(any(), any(), any(), any(), any())
        }
        verify(exactly = 0) {
            reader.replaceFragmentWithPlaintext(any(), any(), any(), any())
        }
    }

    @Test
    fun `restore does nothing while still in vault`() = runTest {
        stubConversation(
            conversation(inVault = true),
            listOf(message(telephonyUri = null)),
        )

        storage(toggleOn = true).restoreConversations(listOf(7L))

        verify(exactly = 0) {
            reader.insertInboxSms(any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `restore skips failed outgoing texts`() = runTest {
        stubConversation(
            conversation(),
            listOf(
                message(
                    direction = MessageDirection.OUTGOING,
                    telephonyUri = null,
                    status = MessageStatus.FAILED,
                ),
            ),
        )

        storage(toggleOn = true).restoreConversations(listOf(7L))

        verify(exactly = 0) {
            reader.insertSentSms(any(), any(), any(), any(), any())
        }
    }
}
