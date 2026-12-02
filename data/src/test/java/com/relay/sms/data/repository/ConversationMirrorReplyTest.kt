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
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.notification.ConversationNotificationCanceller
import com.relay.sms.domain.reply.ReplyQuote
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.Executor

/**
 * The mirror half of item 7: an incoming reply — plain block or
 * explicit E2E snapshot — lands as a row whose body is the reply
 * text alone, with the resolved target id + snapshot, and the
 * conversation preview is the stripped text, never the quote
 * scaffolding. Strict MockK doubles (no Room) + the Room 2.8
 * `withTransaction` stubs (see [ConversationMirrorE2eImportTest]).
 */
class ConversationMirrorReplyTest {

    private companion object {
        const val ALICE = "+33611111111"
        const val BOB = "+33622222222"
        const val CONV_ID = 9L
        const val NOW = 1_800_000_000_000L
    }

    private val database = mockk<AppDatabase>()
    private val conversationDao = mockk<ConversationDao>()
    private val messageDao = mockk<MessageDao>()
    private val contacts = mockk<com.relay.sms.domain.repository.ContactRepository>()

    private fun mirror() = ConversationMirror(
        database = dbWithTransaction(),
        conversationDao = conversationDao,
        messageDao = messageDao,
        scheduledMessageDao = mockk<ScheduledMessageDao>(),
        attachmentDao = mockk<AttachmentDao>(),
        contacts = contacts,
        phoneIdentity = mockk<PhoneIdentity>(),
        notifications = mockk<ConversationNotificationCanceller>(),
        io = Dispatchers.Unconfined,
        stickyCategories = mockk<StickyCategoryStore>(relaxed = true),
    )

    private fun dbWithTransaction(): AppDatabase {
        io.mockk.every { database.transactionExecutor } returns Executor { it.run() }
        io.mockk.every { database.suspendingTransactionContext } returns ThreadLocal()
        io.mockk.every { database.beginTransaction() } just Runs
        io.mockk.every { database.setTransactionSuccessful() } just Runs
        io.mockk.every { database.endTransaction() } just Runs
        return database
    }

    private fun convEntity() = ConversationEntity(
        id = CONV_ID,
        threadId = null,
        addressesCsv = ALICE,
        displayName = "Alice",
        lastMessageAt = 0L,
        lastMessagePreview = null,
    )

    private fun targetRow(id: Long, body: String, date: Long) = MessageEntity(
        id = id,
        conversationId = CONV_ID,
        telephonyUri = "content://sms/$id",
        address = ALICE,
        body = body,
        type = MessageType.SMS,
        direction = MessageDirection.INCOMING,
        date = date,
        dateSent = null,
        status = MessageStatus.RECEIVED,
    )

    private fun stubConversation(recent: List<MessageEntity> = emptyList()) {
        coEvery { contacts.lookupByPhone(any()) } returns null
        coEvery { conversationDao.findByAddressesCsv(any()) } returns convEntity()
        coEvery { conversationDao.findById(CONV_ID) } returns convEntity()
        coEvery { conversationDao.update(any()) } just Runs
        coEvery { messageDao.findRecentForConversation(CONV_ID, any()) } returns recent
        coEvery { messageDao.insert(any()) } returns 100L
    }

    private fun block(quoted: String, reply: String) =
        "----\nReplying to \"$quoted\"\n\n$reply\n----"

    @Test
    fun `a plain reply block stores the stripped body with id and snapshot`() = runTest {
        stubConversation(listOf(targetRow(id = 11, body = "You said we could go...", date = NOW - 10_000)))
        val inserted = slot<MessageEntity>()
        val touched = slot<ConversationEntity>()
        coEvery { messageDao.insert(capture(inserted)) } returns 100L
        coEvery { conversationDao.update(capture(touched)) } just Runs

        val id = mirror().upsertIncomingSms(
            address = ALICE,
            body = block("You said we could go...", "Yes, that is ok"),
            date = NOW,
            telephonyUri = "content://sms/200",
        )

        assertThat(id).isEqualTo(100L)
        assertThat(inserted.captured.body).isEqualTo("Yes, that is ok")
        assertThat(inserted.captured.replyToMessageId).isEqualTo(11L)
        assertThat(inserted.captured.replyQuoteSender).isEqualTo(ALICE)
        assertThat(inserted.captured.replyQuoteText).isEqualTo("You said we could go...")
        // The conversation preview is the stripped reply, never the block.
        assertThat(touched.captured.lastMessagePreview).isEqualTo("Yes, that is ok")
    }

    @Test
    fun `identical-text twins link the most recent`() = runTest {
        stubConversation(
            listOf(
                targetRow(id = 12, body = "same text", date = NOW - 1_000),
                targetRow(id = 11, body = "same text", date = NOW - 100_000),
            ),
        )
        val inserted = slot<MessageEntity>()
        coEvery { messageDao.insert(capture(inserted)) } returns 100L

        mirror().upsertIncomingSms(
            address = ALICE,
            body = block("same text", "noted"),
            date = NOW,
            telephonyUri = "content://sms/200",
        )

        assertThat(inserted.captured.replyToMessageId).isEqualTo(12L)
        assertThat(inserted.captured.replyQuoteText).isEqualTo("same text")
    }

    @Test
    fun `an unresolvable reply keeps the snapshot with a null id`() = runTest {
        stubConversation(listOf(targetRow(id = 11, body = "something else", date = NOW - 10_000)))
        val inserted = slot<MessageEntity>()
        coEvery { messageDao.insert(capture(inserted)) } returns 100L

        mirror().upsertIncomingSms(
            address = ALICE,
            body = block("a message I never got", "ok then"),
            date = NOW,
            telephonyUri = "content://sms/200",
        )

        assertThat(inserted.captured.body).isEqualTo("ok then")
        assertThat(inserted.captured.replyToMessageId).isNull()
        assertThat(inserted.captured.replyQuoteText).isEqualTo("a message I never got")
    }

    @Test
    fun `an explicit E2E snapshot stores the reply with its sender`() = runTest {
        stubConversation(listOf(targetRow(id = 11, body = "the original text", date = NOW - 10_000)))
        val inserted = slot<MessageEntity>()
        coEvery { messageDao.insert(capture(inserted)) } returns 100L

        mirror().upsertIncomingSms(
            address = BOB,
            body = "the reply",
            date = NOW,
            telephonyUri = "content://sms/200",
            encrypted = true,
            replyQuote = ReplyQuote(senderAddress = BOB, text = "the original text"),
        )

        assertThat(inserted.captured.body).isEqualTo("the reply")
        assertThat(inserted.captured.replyToMessageId).isEqualTo(11L)
        assertThat(inserted.captured.replyQuoteSender).isEqualTo(BOB)
        assertThat(inserted.captured.replyQuoteText).isEqualTo("the original text")
        assertThat(inserted.captured.encrypted).isTrue()
    }

    @Test
    fun `a plain message passes through with no snapshot`() = runTest {
        stubConversation()
        val inserted = slot<MessageEntity>()
        coEvery { messageDao.insert(capture(inserted)) } returns 100L

        mirror().upsertIncomingSms(
            address = ALICE,
            body = "just a normal message",
            date = NOW,
            telephonyUri = "content://sms/200",
        )

        assertThat(inserted.captured.body).isEqualTo("just a normal message")
        assertThat(inserted.captured.replyToMessageId).isNull()
        assertThat(inserted.captured.replyQuoteSender).isNull()
        assertThat(inserted.captured.replyQuoteText).isNull()
    }

    @Test
    fun `a group reply block resolves the same way`() = runTest {
        stubConversation(listOf(targetRow(id = 11, body = "group original", date = NOW - 10_000)))
        val inserted = slot<MessageEntity>()
        coEvery { messageDao.insert(capture(inserted)) } returns 100L

        mirror().upsertIncomingGroupSms(
            conversationId = CONV_ID,
            senderAddress = BOB,
            body = block("group original", "agreed"),
            date = NOW,
            telephonyUri = "content://sms/200",
        )

        assertThat(inserted.captured.body).isEqualTo("agreed")
        assertThat(inserted.captured.replyToMessageId).isEqualTo(11L)
        assertThat(inserted.captured.replyQuoteText).isEqualTo("group original")
    }
}
