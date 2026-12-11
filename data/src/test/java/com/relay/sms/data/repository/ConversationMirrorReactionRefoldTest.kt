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
import com.relay.sms.data.local.db.entity.AttachmentEntity
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.notification.ConversationNotificationCanceller
import com.relay.sms.domain.reaction.IncomingReactionDecoder.DecodedReaction.Kind
import com.relay.sms.domain.reaction.ReactionTargetMedia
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
 * Round 70 — re-fold signal: [ConversationMirror.applyIncomingReaction]
 * reports `wasAlreadyPresent` when the target already carries the
 * identical badge from the same sender, so both receivers can fold
 * silently instead of re-notifying a reaction the repair re-fed
 * (a reaction folded before round 68 has no sentinel, and the
 * in-memory dedup does not survive a restart). The badge itself is
 * still rewritten — only the signal differs.
 *
 * Strict MockK doubles (no Room), as in
 * [ConversationMirrorOwnReactionFoldTest]: the fold only touches the
 * two DAOs, the phone identity, and — for incoming tapbacks — the
 * conversation touch.
 */
class ConversationMirrorReactionRefoldTest {

    private val db = mockk<AppDatabase>()
    private val conversationDao = mockk<ConversationDao>()
    private val messageDao = mockk<MessageDao>()
    private val phoneIdentity = mockk<PhoneIdentity>()
    private val attachmentDao = mockk<AttachmentDao>()

    private fun mirror() = ConversationMirror(
        database = db,
        conversationDao = conversationDao,
        messageDao = messageDao,
        scheduledMessageDao = mockk<ScheduledMessageDao>(),
        attachmentDao = attachmentDao,
        contacts = mockk<ContactRepository>(),
        phoneIdentity = phoneIdentity,
        notifications = mockk<ConversationNotificationCanceller>(),
        io = Dispatchers.Unconfined,
    )

    private fun convEntity() = ConversationEntity(
        id = 9L,
        threadId = null,
        addressesCsv = "+33600000001",
        displayName = null,
        lastMessageAt = 0L,
        lastMessagePreview = null,
    )

    private fun messageEntity(
        id: Long,
        direction: MessageDirection,
        body: String,
        date: Long = 1000L,
        reactionEmoji: String? = null,
        reactionByAddress: String? = null,
        reactionIsOwn: Boolean = false,
        attachmentsCount: Int = 0,
    ) = MessageEntity(
        id = id,
        conversationId = 9L,
        telephonyUri = null,
        address = "+33600000001",
        body = body,
        type = MessageType.SMS,
        direction = direction,
        date = date,
        dateSent = null,
        status = MessageStatus.RECEIVED,
        reactionEmoji = reactionEmoji,
        reactionByAddress = reactionByAddress,
        reactionIsOwn = reactionIsOwn,
        attachmentsCount = attachmentsCount,
    )

    private fun stubConversation() {
        coEvery { phoneIdentity.snapshot() } returns PhoneIdentity.Snapshot("US")
        coEvery { conversationDao.findByAddressesCsv(any()) } returns convEntity()
        coEvery { conversationDao.snapshotGroupConversations() } returns emptyList()
        coEvery { messageDao.setReactionWithAuthor(any(), any(), any(), any()) } just Runs
    }

    /** An incoming tapback bumps the conversation: the touch reads the row back and writes it. */
    private fun stubBump() {
        coEvery { conversationDao.findById(9L) } returns convEntity()
        coEvery { conversationDao.update(any()) } just Runs
    }

    @Test
    fun `re-fold of the identical badge from the same sender reports wasAlreadyPresent`() = runTest {
        stubConversation()
        stubBump()
        val target = messageEntity(
            id = 42L,
            direction = MessageDirection.OUTGOING,
            body = "salut",
            reactionEmoji = "❤️",
            reactionByAddress = "+33600000001",
            reactionIsOwn = false,
        )
        coEvery { messageDao.findRecentForConversation(9L, any()) } returns listOf(target)

        val applied = mirror().applyIncomingReaction(
            address = "+33600000001",
            emoji = "❤️",
            bodyPrefix = "salut",
            kind = Kind.Tapback,
            wasTruncated = false,
            isOwnReaction = false,
        )

        assertThat(applied).isNotNull()
        assertThat(applied!!.targetMessageId).isEqualTo(42L)
        assertThat(applied.wasAlreadyPresent).isTrue()
        // The badge is still rewritten — the write stays idempotent.
        coVerify { messageDao.setReactionWithAuthor(42L, "❤️", "+33600000001", false) }
    }

    @Test
    fun `same emoji from a different sender is a new reaction`() = runTest {
        stubConversation()
        stubBump()
        val target = messageEntity(
            id = 42L,
            direction = MessageDirection.OUTGOING,
            body = "salut",
            reactionEmoji = "❤️",
            reactionByAddress = "+33600000001",
            reactionIsOwn = false,
        )
        coEvery { messageDao.findRecentForConversation(9L, any()) } returns listOf(target)

        val applied = mirror().applyIncomingReaction(
            address = "+33600000002",
            emoji = "❤️",
            bodyPrefix = "salut",
            kind = Kind.Tapback,
            wasTruncated = false,
            isOwnReaction = false,
        )

        assertThat(applied).isNotNull()
        assertThat(applied!!.wasAlreadyPresent).isFalse()
    }

    @Test
    fun `a different emoji from the same sender is a new reaction`() = runTest {
        stubConversation()
        stubBump()
        val target = messageEntity(
            id = 42L,
            direction = MessageDirection.OUTGOING,
            body = "salut",
            reactionEmoji = "❤️",
            reactionByAddress = "+33600000001",
            reactionIsOwn = false,
        )
        coEvery { messageDao.findRecentForConversation(9L, any()) } returns listOf(target)

        val applied = mirror().applyIncomingReaction(
            address = "+33600000001",
            emoji = "👍",
            bodyPrefix = "salut",
            kind = Kind.Tapback,
            wasTruncated = false,
            isOwnReaction = false,
        )

        assertThat(applied).isNotNull()
        assertThat(applied!!.wasAlreadyPresent).isFalse()
        coVerify { messageDao.setReactionWithAuthor(42L, "👍", "+33600000001", false) }
    }

    @Test
    fun `own re-fold reports wasAlreadyPresent`() = runTest {
        stubConversation()
        val target = messageEntity(
            id = 42L,
            direction = MessageDirection.OUTGOING,
            body = "salut",
            reactionEmoji = "👍",
            reactionIsOwn = true,
        )
        coEvery { messageDao.findRecentForConversation(9L, any()) } returns listOf(target)

        val applied = mirror().applyIncomingReaction(
            address = "+33600000001",
            emoji = "👍",
            bodyPrefix = "salut",
            kind = Kind.Tapback,
            wasTruncated = false,
            isOwnReaction = true,
        )

        assertThat(applied).isNotNull()
        assertThat(applied!!.wasAlreadyPresent).isTrue()
        coVerify { messageDao.setReactionWithAuthor(42L, "👍", null, true) }
    }

    @Test
    fun `same emoji on an unknown-owner badge is not treated as a re-fold`() = runTest {
        stubConversation()
        stubBump()
        // Legacy row: stored before the author columns existed, so
        // neither address nor own flag is set — it cannot prove this
        // sender set the badge, so a second person reacting with the
        // same emoji must still notify.
        val legacy = messageEntity(
            id = 42L,
            direction = MessageDirection.OUTGOING,
            body = "salut",
            reactionEmoji = "❤️",
        )
        coEvery { messageDao.findRecentForConversation(9L, any()) } returns listOf(legacy)

        val applied = mirror().applyIncomingReaction(
            address = "+33600000001",
            emoji = "❤️",
            bodyPrefix = "salut",
            kind = Kind.Tapback,
            wasTruncated = false,
            isOwnReaction = false,
        )

        assertThat(applied).isNotNull()
        assertThat(applied!!.wasAlreadyPresent).isFalse()
    }

    @Test
    fun `media reaction binds the video, not the sticker sent after it`() = runTest {
        // Kristin 2026-12-10: partner liked the HD video; the
        // sticker below it is more recent and used to steal the
        // badge because the tapback named no target.
        stubConversation()
        stubBump()
        val sticker = messageEntity(
            id = 43L,
            direction = MessageDirection.OUTGOING,
            body = "",
            date = 2000L,
            attachmentsCount = 1,
        )
        val video = messageEntity(
            id = 42L,
            direction = MessageDirection.OUTGOING,
            body = "",
            date = 1000L,
            attachmentsCount = 1,
        )
        coEvery { messageDao.findRecentForConversation(9L, any()) } returns
            listOf(sticker, video)
        coEvery { attachmentDao.findForMessageEffectiveNames(43L) } returns listOf(
            AttachmentEntity(
                id = 1L, messageId = 43L, mimeType = "image/webp",
                fileName = "sticker-thumb.webp", sizeBytes = 1L, localUri = "file:///s",
            ),
        )
        coEvery { attachmentDao.findForMessageEffectiveNames(42L) } returns listOf(
            AttachmentEntity(
                id = 2L, messageId = 42L, mimeType = "application/octet-stream",
                fileName = "relay-media-0123456789abcdef-1-of-9.mp4.part",
                sizeBytes = 1L, localUri = "file:///v",
            ),
        )

        val applied = mirror().applyIncomingReaction(
            address = "+33600000001",
            emoji = "👍",
            bodyPrefix = null,
            kind = Kind.Tapback,
            targetsImage = true,
            targetMedia = ReactionTargetMedia.VIDEO,
        )

        assertThat(applied).isNotNull()
        assertThat(applied!!.targetMessageId).isEqualTo(42L)
        coVerify { messageDao.setReactionWithAuthor(42L, "👍", "+33600000001", false) }
    }
}
