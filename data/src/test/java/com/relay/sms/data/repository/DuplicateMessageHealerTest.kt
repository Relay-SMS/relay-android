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
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.AttachmentEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.sync.DuplicateDeletionSink
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.Executor

/**
 * Duplicate heal (2026-12-12): proven imported echoes of rows
 * the phone already held are removed, the original wins, and
 * the removal is reported for linked-device sync. Anything not
 * proven identical is left alone.
 */
class DuplicateMessageHealerTest {

    private fun row(
        id: Long,
        conversationId: Long = 7L,
        telephonyUri: String? = null,
        address: String = "+16100000001;+16100000002",
        body: String = "hello group",
        type: MessageType = MessageType.MMS,
        direction: MessageDirection = MessageDirection.OUTGOING,
        date: Long = 1_700_000_000_123L,
        mmsSystemId: Long? = null,
        attachmentsCount: Int = 0,
        reactionEmoji: String? = null,
        starred: Boolean = false,
        status: MessageStatus = MessageStatus.SENT,
    ) = MessageEntity(
        id = id,
        conversationId = conversationId,
        telephonyUri = telephonyUri,
        address = address,
        body = body,
        type = type,
        direction = direction,
        date = date,
        dateSent = null,
        read = true,
        starred = starred,
        status = status,
        attachmentsCount = attachmentsCount,
        mmsSystemId = mmsSystemId,
        reactionEmoji = reactionEmoji,
    )

    @Test
    fun `mms system id pair keeps the original`() {
        val keeper = row(id = 1, mmsSystemId = 42L)
        val echo = row(
            id = 2,
            telephonyUri = "content://mms/42",
            date = 1_700_000_000_000L,
            status = MessageStatus.SENT,
        )
        val pairs = DuplicatePairing.find(listOf(keeper, echo), emptyMap())
        assertThat(pairs).containsExactly(keeper to echo)
    }

    @Test
    fun `mms pair in another conversation is never merged`() {
        val keeper = row(id = 1, mmsSystemId = 42L)
        val echo = row(id = 2, conversationId = 9L, telephonyUri = "content://mms/42")
        assertThat(DuplicatePairing.find(listOf(keeper, echo), emptyMap())).isEmpty()
    }

    @Test
    fun `group sms echo absorbs per-recipient sent rows`() {
        val echo = row(id = 1, type = MessageType.SMS)
        val aliceCopy = row(
            id = 2,
            type = MessageType.SMS,
            telephonyUri = "content://sms/100",
            address = "+16100000001",
        )
        val bobCopy = row(
            id = 3,
            type = MessageType.SMS,
            telephonyUri = "content://sms/101",
            address = "+16100000002",
        )
        // Same text a minute later is a new message, not a copy.
        val later = row(
            id = 4,
            type = MessageType.SMS,
            telephonyUri = "content://sms/102",
            address = "+16100000001",
            date = 1_700_000_060_123L,
        )
        val pairs = DuplicatePairing.find(
            listOf(echo, aliceCopy, bobCopy, later),
            emptyMap(),
        )
        assertThat(pairs).containsExactly(echo to aliceCopy, echo to bobCopy)
    }

    @Test
    fun `unstamped outgoing gif mms pairs on unique content match`() {
        val keeper = row(id = 1, body = "", attachmentsCount = 1)
        val echo = row(
            id = 2,
            body = "",
            telephonyUri = "content://mms/77",
            date = 1_700_000_000_000L,
            attachmentsCount = 1,
        )
        val pairs = DuplicatePairing.find(
            listOf(keeper, echo),
            mapOf(1L to listOf("image/gif"), 2L to listOf("image/gif")),
        )
        assertThat(pairs).containsExactly(keeper to echo)
    }

    @Test
    fun `two gifs in the same second never cross-merge`() {
        val keeperA = row(id = 1, body = "", attachmentsCount = 1)
        val keeperB = row(id = 2, body = "", attachmentsCount = 1)
        val echo = row(
            id = 3,
            body = "",
            telephonyUri = "content://mms/77",
            date = 1_700_000_000_000L,
            attachmentsCount = 1,
        )
        val pairs = DuplicatePairing.find(
            listOf(keeperA, keeperB, echo),
            mapOf(
                1L to listOf("image/gif"),
                2L to listOf("image/gif"),
                3L to listOf("image/gif"),
            ),
        )
        assertThat(pairs).isEmpty()
    }

    @Test
    fun `sms uri spellings of one row pair only when proven identical`() {
        val keeper = row(
            id = 1,
            type = MessageType.SMS,
            telephonyUri = "content://sms/9164",
            address = "+16100000001",
        )
        val echo = row(
            id = 2,
            type = MessageType.SMS,
            telephonyUri = "content://sms/sent/9164",
            address = "+16100000001",
        )
        val different = echo.copy(id = 3, body = "another text")
        assertThat(
            DuplicatePairing.find(listOf(keeper, echo), emptyMap()),
        ).containsExactly(keeper to echo)
        assertThat(
            DuplicatePairing.find(listOf(keeper, different), emptyMap()),
        ).isEmpty()
    }

    @Test
    fun `heal merges echo reaction, deletes echo, reports deletion`() = runTest {
        val keeper = row(id = 1, mmsSystemId = 42L, attachmentsCount = 1)
        val echo = row(
            id = 2,
            telephonyUri = "content://mms/42",
            date = 1_700_000_000_000L,
            attachmentsCount = 1,
            reactionEmoji = "❤️",
            starred = true,
        )
        val database = mockk<AppDatabase>()
        every { database.transactionExecutor } returns Executor { it.run() }
        every { database.suspendingTransactionContext } returns ThreadLocal()
        every { database.beginTransaction() } just Runs
        every { database.setTransactionSuccessful() } just Runs
        every { database.endTransaction() } just Runs
        val messageDao = mockk<MessageDao>()
        val attachmentDao = mockk<AttachmentDao>()
        coEvery { messageDao.duplicateHealCandidates() } returns listOf(keeper, echo)
        coEvery { attachmentDao.findForMessages(any()) } returns listOf(
            AttachmentEntity(
                id = 10,
                messageId = 1,
                mimeType = "image/gif",
                fileName = "a.gif",
                sizeBytes = 5,
                localUri = "/tmp/a.gif",
            ),
            AttachmentEntity(
                id = 11,
                messageId = 2,
                mimeType = "image/gif",
                fileName = "a.gif",
                sizeBytes = 5,
                localUri = "content://mms/part/9",
            ),
        )
        val updated = slot<MessageEntity>()
        coEvery { messageDao.update(capture(updated)) } just Runs
        coEvery { messageDao.repointReplyTargets(2L, 1L) } just Runs
        coEvery { messageDao.delete(2L) } just Runs
        coEvery { messageDao.setTelephonyUri(1L, "content://mms/42") } just Runs
        val reported = ArrayList<Pair<Long, Long>>()
        val sink = object : DuplicateDeletionSink {
            override fun onDuplicatesDeleted(rows: List<Pair<Long, Long>>) {
                reported += rows
            }
        }
        val healer = DuplicateMessageHealer(database, messageDao, attachmentDao, sink)

        assertThat(healer.heal()).isEqualTo(1)
        // Original wins; the echo-only reaction/star merge onto it.
        assertThat(updated.captured.id).isEqualTo(1L)
        assertThat(updated.captured.reactionEmoji).isEqualTo("❤️")
        assertThat(updated.captured.starred).isTrue()
        assertThat(updated.captured.status).isEqualTo(MessageStatus.SENT)
        coVerify(exactly = 1) { messageDao.delete(2L) }
        coVerify(exactly = 1) { messageDao.setTelephonyUri(1L, "content://mms/42") }
        assertThat(reported).containsExactly(2L to 7L)
    }
}
