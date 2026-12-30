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
import com.relay.sms.domain.e2e.RelayEvidenceSink
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.notification.ConversationNotificationCanceller
import com.relay.sms.domain.repository.ContactRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.Executor

/**
 * Invite/marker evidence on bulk import: a newly imported incoming
 * invite link or first-text marker reports its sender for the
 * delayed auto-connect, the stored body/preview carry the
 * normalized text, and neither a re-imported (conflicted) row, an
 * outgoing invite, nor an ordinary imported thread ever reports —
 * an imported thread alone is not evidence.
 */
class ConversationMirrorEvidenceImportTest {

    private companion object {
        const val ALICE = "+33612345678"
        const val THREAD_ID = 5L
        const val CONV_ID = 9L
        const val INVITE =
            "Join me on Relay for private SMS messaging across your " +
                "devices. https://getrelaysms.com/download/"
    }

    private val database = mockk<AppDatabase>()
    private val conversationDao = mockk<ConversationDao>()
    private val messageDao = mockk<MessageDao>()
    private val contacts = mockk<ContactRepository>()
    private val reported = mutableListOf<List<String>>()
    private val sink = object : RelayEvidenceSink {
        override fun onImportedRelayEvidence(addresses: List<String>) {
            reported += addresses
        }
    }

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
        evidenceSink = sink,
    )

    private fun dbWithTransaction(): AppDatabase {
        every { database.transactionExecutor } returns Executor { it.run() }
        every { database.suspendingTransactionContext } returns ThreadLocal()
        every { database.beginTransaction() } just Runs
        every { database.setTransactionSuccessful() } just Runs
        every { database.endTransaction() } just Runs
        return database
    }

    private fun convEntity() = ConversationEntity(
        id = CONV_ID,
        threadId = THREAD_ID,
        addressesCsv = ALICE,
        displayName = "Alice",
        lastMessageAt = 0L,
        lastMessagePreview = null,
    )

    private fun row(
        body: String,
        date: Long,
        direction: MessageDirection = MessageDirection.INCOMING,
    ) = MessageEntity(
        conversationId = THREAD_ID,
        telephonyUri = "content://sms/$date",
        address = ALICE,
        body = body,
        type = MessageType.SMS,
        direction = direction,
        date = date,
        dateSent = null,
        status = MessageStatus.RECEIVED,
    )

    private fun stubConversation(insertIds: List<Long>? = null) {
        coEvery { contacts.lookupByPhone(any()) } returns null
        coEvery { conversationDao.findByThreadId(THREAD_ID) } returns convEntity()
        coEvery { conversationDao.findById(CONV_ID) } returns convEntity()
        coEvery { conversationDao.update(any()) } just Runs
        coEvery { messageDao.findGroupEchoCandidates(any()) } returns emptyList()
        coEvery { messageDao.findDirectTextProviderCandidates(any(), any(), any()) } returns emptyList()
        coEvery { messageDao.insertAll(any()) } answers {
            insertIds ?: List(firstArg<List<*>>().size) { it + 1L }
        }
    }

    @Test
    fun `newly imported invite reports its sender`() = runTest {
        stubConversation()

        mirror().bulkImportFromTelephony(listOf(row(INVITE, date = 1000L)))

        assertThat(reported).containsExactly(listOf(ALICE))
    }

    @Test
    fun `newly imported marker reports and stores normalized`() = runTest {
        stubConversation()
        val inserted = slot<List<MessageEntity>>()
        coEvery { messageDao.insertAll(capture(inserted)) } answers {
            List(firstArg<List<*>>().size) { it + 1L }
        }
        val touched = slot<ConversationEntity>()
        coEvery { conversationDao.update(capture(touched)) } just Runs

        mirror().bulkImportFromTelephony(listOf(row("𝖧i there", date = 1000L)))

        assertThat(reported).containsExactly(listOf(ALICE))
        assertThat(inserted.captured.single().body).isEqualTo("Hi there")
        assertThat(touched.captured.lastMessagePreview).isEqualTo("Hi there")
    }

    @Test
    fun `re-imported invite does not report again`() = runTest {
        // insertAll IGNORE conflict: the row already exists.
        stubConversation(insertIds = listOf(-1L))

        mirror().bulkImportFromTelephony(listOf(row(INVITE, date = 1000L)))

        assertThat(reported).isEmpty()
    }

    @Test
    fun `outgoing invite never reports`() = runTest {
        stubConversation()

        mirror().bulkImportFromTelephony(
            listOf(row(INVITE, date = 1000L, direction = MessageDirection.OUTGOING)),
        )

        assertThat(reported).isEmpty()
    }

    @Test
    fun `ordinary imported thread never reports`() = runTest {
        stubConversation()

        mirror().bulkImportFromTelephony(
            listOf(
                row("hello", date = 1000L),
                row("see getrelaysms.com sometime", date = 2000L),
            ),
        )

        assertThat(reported).isEmpty()
    }
}
