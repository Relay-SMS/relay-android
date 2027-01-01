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
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.notification.ConversationNotificationCanceller
import com.relay.sms.domain.reaction.IncomingReactionDecoder.DecodedReaction.Kind
import com.relay.sms.domain.repository.ContactRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Relay direct groups (2027-01-01) — a decrypted GROUP_REACTION
 * knows its group, so its fold is scoped to that conversation
 * ([ConversationMirror.applyIncomingReaction]'s
 * `onlyConversationId`). Unscoped, the fold searched the
 * reactor's 1:1 thread first: phones where that thread held the
 * same quoted text (or any message, for a no-preview reaction)
 * got the notification with the badge in the 1:1 thread and no
 * reaction in the group thread, while other phones folded onto
 * the group target — and the fragment-set dedupe dropped the SMS
 * copy, so the misfold never corrected itself.
 *
 * Strict MockK doubles (no Room), as in
 * [ConversationMirrorReactionRefoldTest].
 */
class ConversationMirrorGroupReactionScopeTest {

    private companion object {
        const val REACTOR = "+33600000001"
        const val OTHER_MEMBER = "+33600000002"
        const val ONE_TO_ONE_ID = 9L
        const val GROUP_ID = 11L
        const val ONE_TO_ONE_TARGET_ID = 41L
        const val GROUP_TARGET_ID = 42L
    }

    private val db = mockk<AppDatabase>()
    private val conversationDao = mockk<ConversationDao>()
    private val messageDao = mockk<MessageDao>()
    private val phoneIdentity = mockk<PhoneIdentity>()
    private val contacts = mockk<ContactRepository>()

    private fun mirror() = ConversationMirror(
        database = db,
        conversationDao = conversationDao,
        messageDao = messageDao,
        scheduledMessageDao = mockk<ScheduledMessageDao>(),
        attachmentDao = mockk<AttachmentDao>(),
        contacts = contacts,
        phoneIdentity = phoneIdentity,
        notifications = mockk<ConversationNotificationCanceller>(),
        io = Dispatchers.Unconfined,
    )

    private fun convEntity(id: Long, csv: String) = ConversationEntity(
        id = id,
        threadId = null,
        addressesCsv = csv,
        displayName = null,
        lastMessageAt = 0L,
        lastMessagePreview = null,
    )

    private fun messageEntity(id: Long, conversationId: Long, body: String) = MessageEntity(
        id = id,
        conversationId = conversationId,
        telephonyUri = null,
        address = OTHER_MEMBER,
        body = body,
        type = MessageType.SMS,
        direction = MessageDirection.INCOMING,
        date = 1000L,
        dateSent = null,
        status = MessageStatus.RECEIVED,
    )

    /**
     * Both threads hold a "Hello" the reactor could match: the
     * 1:1 thread (which the unscoped search tries first) and the
     * group. The bump reads the group row back and writes it.
     */
    private fun stubBothThreads() {
        val oneToOne = convEntity(ONE_TO_ONE_ID, REACTOR)
        val group = convEntity(GROUP_ID, "$REACTOR;$OTHER_MEMBER")
        coEvery { phoneIdentity.snapshot() } returns PhoneIdentity.Snapshot("US")
        coEvery { contacts.lookupByPhone(any()) } returns null
        coEvery { conversationDao.findByAddressesCsv(any()) } returns oneToOne
        coEvery { conversationDao.snapshotGroupConversations() } returns listOf(group)
        coEvery { conversationDao.findById(GROUP_ID) } returns group
        coEvery { conversationDao.update(any()) } just Runs
        coEvery { messageDao.setReactionWithAuthor(any(), any(), any(), any()) } just Runs
        coEvery {
            messageDao.findRecentForConversation(ONE_TO_ONE_ID, any())
        } returns listOf(messageEntity(ONE_TO_ONE_TARGET_ID, ONE_TO_ONE_ID, "Hello"))
        coEvery {
            messageDao.findRecentForConversation(GROUP_ID, any())
        } returns listOf(messageEntity(GROUP_TARGET_ID, GROUP_ID, "Hello"))
    }

    @Test
    fun `a scoped group reaction folds in the group, not the reactor 1-1 thread`() = runTest {
        stubBothThreads()

        val applied = mirror().applyIncomingReaction(
            address = REACTOR,
            emoji = "❤️",
            bodyPrefix = "Hello",
            kind = Kind.Tapback,
            wasTruncated = false,
            onlyConversationId = GROUP_ID,
        )

        assertThat(applied?.conversationId).isEqualTo(GROUP_ID)
        assertThat(applied?.targetMessageId).isEqualTo(GROUP_TARGET_ID)
        coVerify(exactly = 1) {
            messageDao.setReactionWithAuthor(GROUP_TARGET_ID, "❤️", REACTOR, false)
        }
        coVerify(exactly = 0) {
            messageDao.setReactionWithAuthor(ONE_TO_ONE_TARGET_ID, any(), any(), any())
        }
    }

    @Test
    fun `a scoped no-preview group reaction takes the group most recent, not the 1-1 one`() =
        runTest {
            stubBothThreads()
            coEvery { messageDao.findMostRecent(ONE_TO_ONE_ID) } returns
                messageEntity(ONE_TO_ONE_TARGET_ID, ONE_TO_ONE_ID, "anything")
            coEvery { messageDao.findMostRecent(GROUP_ID) } returns
                messageEntity(GROUP_TARGET_ID, GROUP_ID, "the group photo caption")

            val applied = mirror().applyIncomingReaction(
                address = REACTOR,
                emoji = "❤️",
                bodyPrefix = null,
                kind = Kind.Tapback,
                wasTruncated = false,
                onlyConversationId = GROUP_ID,
            )

            assertThat(applied?.conversationId).isEqualTo(GROUP_ID)
            assertThat(applied?.targetMessageId).isEqualTo(GROUP_TARGET_ID)
        }

    @Test
    fun `a scoped group reaction with no group target never falls back to the 1-1 thread`() =
        runTest {
            stubBothThreads()
            coEvery {
                messageDao.findRecentForConversation(GROUP_ID, any())
            } returns emptyList()

            val applied = mirror().applyIncomingReaction(
                address = REACTOR,
                emoji = "❤️",
                bodyPrefix = "Hello",
                kind = Kind.Tapback,
                wasTruncated = false,
                onlyConversationId = GROUP_ID,
            )

            // No fold: the caller preserves the body as a bubble
            // in the GROUP conversation instead of badging the
            // 1:1 thread and notifying against it.
            assertThat(applied).isNull()
            coVerify(exactly = 0) {
                messageDao.setReactionWithAuthor(any(), any(), any(), any())
            }
        }
}
