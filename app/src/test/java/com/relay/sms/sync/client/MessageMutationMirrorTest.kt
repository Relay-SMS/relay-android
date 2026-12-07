/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.repository.SyncedMessageResult
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.SyncedMessage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * E2E edit/delete — the client mirror's half: `message_updated`
 * applies body + edited markers under the revision guard,
 * `message_deleted` drops the row (and its pin), and the
 * tombstone keeps a stale copy from resurrecting.
 */
class MessageMutationMirrorTest {

    private class Fixture {
        val mirror = mockk<ConversationMirror>(relaxed = true)
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        val messageDao = mockk<MessageDao>(relaxed = true)
        val adapter = ConversationMirrorAdapter(
            mirror,
            conversationDao,
            messageDao,
            mockk(relaxed = true),
        )

        fun storedMessage(editRevision: Int = 0): MessageEntity = MessageEntity(
            id = 5L,
            conversationId = 7L,
            telephonyUri = null,
            address = "+15551234567",
            body = "before",
            type = MessageType.SMS,
            direction = MessageDirection.OUTGOING,
            date = 1_700_000_000_000L,
            dateSent = null,
            read = true,
            status = MessageStatus.DELIVERED,
            hubMessageId = 50L,
            encrypted = true,
            e2eMessageId = "e2e-uuid",
            editRevision = editRevision,
        )
    }

    @Test fun `applyMessageUpdated applies the edited body and markers`() = runTest {
        val f = Fixture()
        coEvery { f.messageDao.findByHubMessageId(50L) } returns f.storedMessage()
        val slot = slot<MessageEntity>()
        coEvery { f.messageDao.update(capture(slot)) } returns Unit

        f.adapter.applyMessageUpdated(
            SyncProtocol.MessageUpdated(
                messageId = "50",
                conversationId = "7",
                body = "after",
                editedAt = 1_700_000_100_000L,
                editRevision = 1,
                e2eMessageId = "e2e-uuid",
            ),
        )

        assertThat(slot.captured.body).isEqualTo("after")
        assertThat(slot.captured.editedAt).isEqualTo(1_700_000_100_000L)
        assertThat(slot.captured.editRevision).isEqualTo(1)
    }

    @Test fun `a stale edit revision never reverts a newer edit`() = runTest {
        val f = Fixture()
        coEvery { f.messageDao.findByHubMessageId(50L) } returns
            f.storedMessage(editRevision = 3).copy(body = "newest")
        val slot = slot<MessageEntity>()
        coEvery { f.messageDao.update(capture(slot)) } returns Unit

        f.adapter.applyMessageUpdated(
            SyncProtocol.MessageUpdated(
                messageId = "50",
                conversationId = "7",
                body = "stale",
                editedAt = 1_700_000_100_000L,
                editRevision = 1,
            ),
        )

        assertThat(slot.captured.body).isEqualTo("newest")
        assertThat(slot.captured.editRevision).isEqualTo(3)
    }

    @Test fun `applyMessageDeleted drops the row and clears its pin`() = runTest {
        val f = Fixture()
        coEvery { f.messageDao.findByHubMessageId(50L) } returns f.storedMessage()

        f.adapter.applyMessageDeleted(SyncProtocol.MessageDeleted("50", "7"))

        coVerify { f.messageDao.deleteByIds(listOf(5L)) }
        coVerify { f.conversationDao.clearPinnedMessageIfMessage(5L) }
    }

    @Test fun `a tombstoned message cannot resurrect through an upsert`() = runTest {
        val f = Fixture()
        coEvery { f.messageDao.findByHubMessageId(50L) } returns f.storedMessage()
        coEvery { f.mirror.upsertSyncedMessage(any()) } returns
            SyncedMessageResult(localId = 5L, inserted = false)

        f.adapter.applyMessageDeleted(SyncProtocol.MessageDeleted("50", "7"))
        val result = f.adapter.upsertSyncedMessage(
            SyncedMessage(
                id = "50",
                conversationId = "7",
                address = "+15551234567",
                body = "before",
                type = "sms",
                direction = "outgoing",
                date = 1_700_000_000_000L,
                dateSent = null,
                read = true,
                starred = false,
                status = "delivered",
                errorCode = null,
                replyToMessageId = null,
                reaction = null,
                attachments = emptyList(),
            ),
        )

        assertThat(result).isNull()
        coVerify(exactly = 0) { f.mirror.upsertSyncedMessage(any()) }
    }
}
