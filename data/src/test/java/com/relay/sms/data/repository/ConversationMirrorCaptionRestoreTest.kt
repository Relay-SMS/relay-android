/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.repository

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.AppDatabase
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.dao.ScheduledMessageDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageType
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
 * Round 71 — the key-arrival body restore, mirror half
 * ([ConversationMirror.restoreEncryptedCaption]): a decrypted
 * caption lands in the empty body of an incoming encrypted MMS
 * and, when the message is still the newest, in the
 * conversation preview — atomically, without touching the
 * unread count.
 *
 * Strict MockK doubles (no Room) + the Room 2.8 `withTransaction`
 * stubs (see [ConversationMirrorE2eImportTest]): the restore
 * runs inside one transaction.
 */
class ConversationMirrorCaptionRestoreTest {

    private companion object {
        const val ALICE = "+33612345678"
        const val MSG_ID = 42L
        const val CONV_ID = 9L
        const val THREAD_ID = 5L
        const val NOW = 1_800_000_000_000L
        const val CAPTION = "beach day"
    }

    private val database = mockk<AppDatabase>()
    private val conversationDao = mockk<ConversationDao>()
    private val messageDao = mockk<MessageDao>()
    private val attachmentDao = mockk<AttachmentDao>()
    private val contacts = mockk<ContactRepository>()

    private fun mirror() = ConversationMirror(
        database = dbWithTransaction(),
        conversationDao = conversationDao,
        messageDao = messageDao,
        scheduledMessageDao = mockk<ScheduledMessageDao>(),
        attachmentDao = attachmentDao,
        contacts = contacts,
        phoneIdentity = mockk<PhoneIdentity>(),
        notifications = mockk<ConversationNotificationCanceller>(),
        io = Dispatchers.Unconfined,
    )

    /**
     * Room 2.8's `withTransaction` does NOT consult `inTransaction()`:
     * it resolves the transaction executor, reads the suspending
     * transaction ThreadLocal, then runs begin/setSuccessful/end
     * around the block on the executor. All five stubs, or the first
     * transaction path throws MockKException.
     */
    private fun dbWithTransaction(): AppDatabase {
        every { database.transactionExecutor } returns Executor { it.run() }
        every { database.suspendingTransactionContext } returns ThreadLocal()
        every { database.beginTransaction() } just Runs
        every { database.setTransactionSuccessful() } just Runs
        every { database.endTransaction() } just Runs
        return database
    }

    private fun conv(lastMessageAt: Long, preview: String?) = ConversationEntity(
        id = CONV_ID,
        threadId = THREAD_ID,
        addressesCsv = ALICE,
        displayName = "Alice",
        lastMessageAt = lastMessageAt,
        lastMessagePreview = preview,
    )

    private fun row(body: String, encrypted: Boolean = true) = MessageEntity(
        id = MSG_ID,
        conversationId = CONV_ID,
        telephonyUri = null,
        address = ALICE,
        body = body,
        type = MessageType.MMS,
        direction = MessageDirection.INCOMING,
        date = NOW,
        dateSent = NOW,
        encrypted = encrypted,
    )

    private fun stubRowAndConv(body: String, lastMessageAt: Long, preview: String?) {
        coEvery { attachmentDao.chunkNameForMessage(MSG_ID) } returns null
        coEvery { messageDao.findById(MSG_ID) } returns row(body)
        coEvery { conversationDao.findById(CONV_ID) } returns conv(lastMessageAt, preview)
        coEvery { messageDao.update(any()) } just Runs
        coEvery { conversationDao.update(any()) } just Runs
    }

    @Test
    fun `a caption restores the body and the preview when the message is newest`() = runTest {
        stubRowAndConv(body = "", lastMessageAt = 0L, preview = "🖼️")
        val bodySlot = slot<MessageEntity>()
        val convSlot = slot<ConversationEntity>()
        coEvery { messageDao.update(capture(bodySlot)) } just Runs
        coEvery { conversationDao.update(capture(convSlot)) } just Runs

        assertThat(mirror().restoreEncryptedCaption(MSG_ID, CAPTION)).isTrue()

        assertThat(bodySlot.captured.body).isEqualTo(CAPTION)
        assertThat(convSlot.captured.lastMessagePreview).isEqualTo(CAPTION)
        assertThat(convSlot.captured.lastMessageAt).isEqualTo(NOW)
        assertThat(convSlot.captured.unreadCount).isEqualTo(0)
    }

    @Test
    fun `a caption restores the body but leaves a newer preview alone`() = runTest {
        stubRowAndConv(body = "", lastMessageAt = NOW + 1_000L, preview = "newer text")
        val bodySlot = slot<MessageEntity>()
        val convSlot = slot<ConversationEntity>()
        coEvery { messageDao.update(capture(bodySlot)) } just Runs
        coEvery { conversationDao.update(capture(convSlot)) } just Runs

        assertThat(mirror().restoreEncryptedCaption(MSG_ID, CAPTION)).isTrue()

        assertThat(bodySlot.captured.body).isEqualTo(CAPTION)
        assertThat(convSlot.captured.lastMessagePreview).isEqualTo("newer text")
        assertThat(convSlot.captured.lastMessageAt).isEqualTo(NOW + 1_000L)
    }

    @Test
    fun `a message that already has a body is left alone`() = runTest {
        stubRowAndConv(body = "plain caption", lastMessageAt = 0L, preview = "plain caption")

        assertThat(mirror().restoreEncryptedCaption(MSG_ID, CAPTION)).isFalse()

        coVerify(exactly = 0) { messageDao.update(any()) }
        coVerify(exactly = 0) { conversationDao.update(any()) }
    }

    @Test
    fun `a missing message restores nothing`() = runTest {
        coEvery { messageDao.findById(MSG_ID) } returns null

        assertThat(mirror().restoreEncryptedCaption(MSG_ID, CAPTION)).isFalse()

        coVerify(exactly = 0) { messageDao.update(any()) }
        coVerify(exactly = 0) { conversationDao.update(any()) }
    }

    @Test
    fun `a plain message never takes an encrypted caption`() = runTest {
        coEvery { messageDao.findById(MSG_ID) } returns row(body = "", encrypted = false)
        coEvery { conversationDao.findById(CONV_ID) } returns conv(0L, "🖼️")

        assertThat(mirror().restoreEncryptedCaption(MSG_ID, CAPTION)).isFalse()

        coVerify(exactly = 0) { messageDao.update(any()) }
        coVerify(exactly = 0) { conversationDao.update(any()) }
    }

    @Test
    fun `a blank caption restores nothing`() = runTest {
        stubRowAndConv(body = "", lastMessageAt = 0L, preview = "🖼️")

        assertThat(mirror().restoreEncryptedCaption(MSG_ID, "   ")).isFalse()

        coVerify(exactly = 0) { messageDao.update(any()) }
        coVerify(exactly = 0) { conversationDao.update(any()) }
    }

    @Test
    fun `a late chunk label anchors to the transfer start and leaves a newer text preview`() = runTest {
        // The chunk row is dated NOW (its arrival), the transfer
        // started before the newer text that owns the preview.
        stubRowAndConv(body = "", lastMessageAt = NOW - 1_000L, preview = "ahh nice")
        coEvery { attachmentDao.chunkNameForMessage(MSG_ID) } returns
            "relay-media-0123456789abcdef-2-of-3.jpg.part"
        coEvery {
            attachmentDao.earliestChunkTransferDate(CONV_ID, "0123456789abcdef")
        } returns NOW - 120_000L
        val convSlot = slot<ConversationEntity>()
        coEvery { conversationDao.update(capture(convSlot)) } just Runs

        assertThat(mirror().restoreEncryptedPreviewLabel(MSG_ID, "🖼️ Photo")).isTrue()

        assertThat(convSlot.captured.lastMessagePreview).isEqualTo("ahh nice")
        assertThat(convSlot.captured.lastMessageAt).isEqualTo(NOW - 1_000L)
    }
}
