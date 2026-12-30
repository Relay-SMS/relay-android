/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.repository

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.categories.StickyCategoryStore
import com.relay.sms.data.local.db.AppDatabase
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.dao.ScheduledMessageDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.notification.ConversationNotificationCanceller
import com.relay.sms.domain.repository.ContactRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.Executor

/**
 * Round 62 — an archived conversation auto-un-archives when a new
 * message arrives ([ConversationMirror] `touchConversation`
 * `unarchive` arm).
 *
 * Only the INCOMING paths un-archive (SMS, group SMS, MMS — the
 * E2E insert rides [ConversationMirror.upsertIncomingSms] too, so
 * a decrypted message un-archives as well). Outgoing sends leave
 * the flag alone: replying from an archived thread is the user's
 * explicit choice to stay in it, and the bulk import must never
 * un-archive years of deliberately archived history.
 *
 * Strict MockK doubles (no Room) + the Room 2.8 `withTransaction`
 * stubs (see [ConversationMirrorE2eImportTest]).
 */
class ConversationMirrorUnarchiveTest {

    private companion object {
        const val ALICE = "+16100000001"
        const val CONV_ID = 9L
    }

    private val database = mockk<AppDatabase>()
    private val conversationDao = mockk<ConversationDao>()
    private val messageDao = mockk<MessageDao>()
    private val attachmentDao = mockk<AttachmentDao>()
    private val contacts = mockk<ContactRepository>()
    private val phoneIdentity = mockk<PhoneIdentity>()

    private fun mirror() = ConversationMirror(
        database = dbWithTransaction(),
        conversationDao = conversationDao,
        messageDao = messageDao,
        scheduledMessageDao = mockk<ScheduledMessageDao>(),
        attachmentDao = attachmentDao,
        contacts = contacts,
        phoneIdentity = phoneIdentity,
        notifications = mockk<ConversationNotificationCanceller>(),
        io = Dispatchers.Unconfined,
        stickyCategories = mockk<StickyCategoryStore>(relaxed = true),
    )

    private fun dbWithTransaction(): AppDatabase {
        every { database.transactionExecutor } returns Executor { it.run() }
        every { database.suspendingTransactionContext } returns ThreadLocal()
        every { database.beginTransaction() } just Runs
        every { database.setTransactionSuccessful() } just Runs
        every { database.endTransaction() } just Runs
        return database
    }

    private fun archivedConv() = ConversationEntity(
        id = CONV_ID,
        threadId = 7L,
        addressesCsv = ALICE,
        displayName = "Alice",
        lastMessageAt = 1_000L,
        lastMessagePreview = "old",
        archived = true,
    )

    private fun stubArchivedConversation() {
        coEvery { contacts.lookupByPhone(any()) } returns null
        coEvery { conversationDao.findByAddressesCsv(any()) } returns archivedConv()
        coEvery { conversationDao.findById(CONV_ID) } returns archivedConv()
        coEvery { conversationDao.update(any()) } just Runs
        coEvery { messageDao.insert(any<MessageEntity>()) } returns 1L
        coEvery { attachmentDao.chunkNameForMessage(any()) } returns null
    }

    @Test
    fun `an incoming SMS un-archives the conversation`() = runTest {
        stubArchivedConversation()
        val touched = slot<ConversationEntity>()
        coEvery { conversationDao.update(capture(touched)) } just Runs

        val id = mirror().upsertIncomingSms(
            address = ALICE,
            body = "hello",
            date = 2_000L,
            telephonyUri = "content://sms/1",
        )

        assertThat(id).isEqualTo(1L)
        assertThat(touched.captured.archived).isFalse()
        assertThat(touched.captured.unreadCount).isEqualTo(1)
    }

    @Test
    fun `a decrypted incoming SMS un-archives the conversation`() = runTest {
        stubArchivedConversation()
        val touched = slot<ConversationEntity>()
        coEvery { conversationDao.update(capture(touched)) } just Runs

        mirror().upsertIncomingSms(
            address = ALICE,
            body = "decrypted hello",
            date = 2_000L,
            telephonyUri = "content://sms/1",
            encrypted = true,
        )

        assertThat(touched.captured.archived).isFalse()
    }

    @Test
    fun `an incoming group SMS un-archives the conversation`() = runTest {
        stubArchivedConversation()
        val touched = slot<ConversationEntity>()
        coEvery { conversationDao.update(capture(touched)) } just Runs

        val id = mirror().upsertIncomingGroupSms(
            conversationId = CONV_ID,
            senderAddress = ALICE,
            body = "group hello",
            date = 2_000L,
            telephonyUri = "content://sms/2",
        )

        assertThat(id).isEqualTo(1L)
        assertThat(touched.captured.archived).isFalse()
    }

    @Test
    fun `a read placeholder inserts read and bumps no unread count`() = runTest {
        // Round 68 — an undecryptable placeholder is content the
        // user cannot read: it inserts read, with no unread bump.
        stubArchivedConversation()
        val inserted = slot<MessageEntity>()
        val touched = slot<ConversationEntity>()
        coEvery { messageDao.insert(capture(inserted)) } returns 1L
        coEvery { conversationDao.update(capture(touched)) } just Runs

        mirror().upsertIncomingSms(
            address = ALICE,
            body = "",
            date = 2_000L,
            telephonyUri = "content://sms/1",
            encrypted = true,
            read = true,
        )

        assertThat(inserted.captured.read).isTrue()
        assertThat(touched.captured.unreadCount).isEqualTo(0)
    }

    @Test
    fun `a read group placeholder inserts read and bumps no unread count`() = runTest {
        stubArchivedConversation()
        val inserted = slot<MessageEntity>()
        val touched = slot<ConversationEntity>()
        coEvery { messageDao.insert(capture(inserted)) } returns 1L
        coEvery { conversationDao.update(capture(touched)) } just Runs

        mirror().upsertIncomingGroupSms(
            conversationId = CONV_ID,
            senderAddress = ALICE,
            body = "",
            date = 2_000L,
            telephonyUri = "content://sms/2",
            encrypted = true,
            read = true,
        )

        assertThat(inserted.captured.read).isTrue()
        assertThat(touched.captured.unreadCount).isEqualTo(0)
    }

    @Test
    fun `an incoming MMS un-archives the conversation`() = runTest {
        stubArchivedConversation()
        val touched = slot<ConversationEntity>()
        coEvery { conversationDao.update(capture(touched)) } just Runs

        val result = mirror().inscrireMmsRecu(
            address = ALICE,
            pieces = emptyList(),
            caption = "mms hello",
            previewLabel = "mms hello",
            date = 2_000L,
            telephonyUri = "content://mms/3",
        )

        assertThat(result?.nouveau).isTrue()
        assertThat(touched.captured.archived).isFalse()
    }

    @Test
    fun `an outgoing SMS leaves the archived flag alone`() = runTest {
        stubArchivedConversation()
        val touched = mutableListOf<ConversationEntity>()
        coEvery { conversationDao.update(capture(touched)) } just Runs

        mirror().upsertOutgoingSms(
            address = ALICE,
            body = "reply from the archived thread",
            date = 2_000L,
            telephonyUri = "content://sms/4",
            subId = null,
            initialStatus = MessageStatus.PENDING,
            replyToMessageId = null,
            localMirrorBody = null,
            clientMessageId = null,
            encrypted = false,
        )

        assertThat(touched).isNotEmpty()
        assertThat(touched.all { it.archived }).isTrue()
    }

    @Test
    fun `a duplicate e2e uuid in the same conversation inserts nothing`() = runTest {
        stubArchivedConversation()
        // The direct copy already landed; the late SMS fallback
        // copy of the same UUID must dedupe inside the insert
        // transaction: no second row, no unread bump, no touch.
        val existing = MessageEntity(
            id = 77L,
            conversationId = CONV_ID,
            telephonyUri = "content://sms/77",
            address = ALICE,
            body = "direct hello",
            type = com.relay.sms.domain.model.MessageType.SMS,
            direction = com.relay.sms.domain.model.MessageDirection.INCOMING,
            date = 2_000L,
            dateSent = null,
            status = com.relay.sms.domain.model.MessageStatus.RECEIVED,
            encrypted = true,
            e2eMessageId = "uuid-1",
        )
        coEvery {
            messageDao.findIncomingByE2eMessageId(CONV_ID, "uuid-1")
        } returns existing

        val result = mirror().upsertIncomingSmsResult(
            address = ALICE,
            body = "direct hello",
            date = 2_000L,
            telephonyUri = null,
            encrypted = true,
            e2eMessageId = "uuid-1",
        )

        assertThat(result.id).isEqualTo(77L)
        assertThat(result.duplicate).isTrue()
        coVerify(exactly = 0) { messageDao.insert(any<MessageEntity>()) }
        coVerify(exactly = 0) { conversationDao.update(any()) }
    }
}
