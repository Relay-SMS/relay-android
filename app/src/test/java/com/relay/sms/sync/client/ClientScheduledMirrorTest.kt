/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.ScheduledMessageDao
import com.relay.sms.data.local.db.dao.ScheduledWithVaultFlag
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.ScheduledMessageEntity
import com.relay.sms.domain.model.ScheduledState
import com.relay.sms.sync.SyncProtocol
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 72 — the tablet's schedule mirror: the hub's
 * `scheduled_messages` snapshot and the live
 * `scheduled_message_new` / `scheduled_message_cancelled` frames
 * land in the tablet's own scheduled table, keyed `hub:<phone row
 * id>`, so its Scheduled Messages screen shows the phone's
 * schedules through the flow it already reads.
 */
class ClientScheduledMirrorTest {

    /** An in-memory scheduled table: the mirror's DAO calls land here. */
    private class FakeScheduledDao : ScheduledMessageDao {
        val rows = mutableMapOf<Long, ScheduledMessageEntity>()
        var nextId = 1L

        override suspend fun findByClientMessageId(key: String): ScheduledMessageEntity? =
            rows.values.firstOrNull { it.clientMessageId == key }

        override suspend fun findByClientMessageIdPrefix(prefix: String): List<ScheduledMessageEntity> =
            rows.values.filter { it.clientMessageId?.startsWith(prefix) == true }

        override suspend fun deleteByClientMessageId(key: String) {
            rows.values.firstOrNull { it.clientMessageId == key }?.let { rows.remove(it.id) }
        }

        override suspend fun upsert(entity: ScheduledMessageEntity): Long {
            // REPLACE semantics on the unique client key, like
            // SQLite INSERT OR REPLACE: a conflicting key deletes
            // the old row before the insert.
            val conflict = entity.clientMessageId?.let { key ->
                rows.values.firstOrNull { it.clientMessageId == key && it.id != entity.id }
            }
            if (conflict != null) rows.remove(conflict.id)
            val id = if (entity.id == 0L) nextId++ else entity.id
            rows[id] = entity.copy(id = id)
            return id
        }

        override suspend fun delete(id: Long) {
            rows.remove(id)
        }

        fun mirrored(): List<ScheduledMessageEntity> =
            rows.values.filter { it.clientMessageId?.startsWith("hub:") == true }

        override fun observePending(): Flow<List<ScheduledWithVaultFlag>> = flowOf(emptyList())
        override fun observeFailed(): Flow<List<ScheduledWithVaultFlag>> = flowOf(emptyList())
        override suspend fun findById(id: Long): ScheduledMessageEntity? = rows[id]
        override fun observeVisibleCount(): Flow<Int> = flowOf(0)
        override suspend fun reparentConversationId(fromConversationId: Long, toConversationId: Long) =
            TODO("not needed by this test")

        override suspend fun setState(id: Long, state: ScheduledState) =
            TODO("not needed by this test")

        override suspend fun claimForSending(id: Long, now: Long): Int =
            TODO("not needed by this test")

        override suspend fun markInterruptedIfStale(id: Long, cutoff: Long): Int =
            TODO("not needed by this test")

        override suspend fun cancelIfPending(id: Long): Int = TODO("not needed by this test")
        override suspend fun setWorkId(id: Long, workId: String?) = TODO("not needed by this test")
        override suspend fun rearmPending(id: Long, scheduledAt: Long) =
            TODO("not needed by this test")

        override suspend fun allUnsettled(): List<ScheduledMessageEntity> =
            TODO("not needed by this test")

        override suspend fun findForConversation(conversationId: Long): List<ScheduledMessageEntity> =
            TODO("not needed by this test")

        override suspend fun findWithAttachments(): List<ScheduledMessageEntity> =
            TODO("not needed by this test")
    }

    private fun convRow(localId: Long, hubId: Long, addressesCsv: String): ConversationEntity =
        ConversationEntity(
            id = localId,
            threadId = null,
            addressesCsv = addressesCsv,
            displayName = "Peer",
            lastMessageAt = 0,
            lastMessagePreview = null,
            hubConversationId = hubId,
        )

    private fun entry(
        messageId: String,
        conversationId: String,
        body: String,
        sendAt: Long,
        hasAttachments: Boolean = false,
    ) = SyncProtocol.ScheduledMessageEntry(
        messageId = messageId,
        conversationId = conversationId,
        body = body,
        sendAt = sendAt,
        state = "pending",
        hasAttachments = hasAttachments,
    )

    private fun mirror(
        dao: FakeScheduledDao,
        conversationDao: ConversationDao,
    ) = ClientScheduledMirror(dao, conversationDao)

    @Test fun `a snapshot mirrors the phone's schedules into local rows`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findByHubConversationId(123L) } returns
            convRow(11L, 123L, "+14845551234")
        coEvery { conversationDao.findByHubConversationId(124L) } returns
            convRow(12L, 124L, "+15557654321")

        mirror(dao, conversationDao).applySnapshot(
            listOf(
                entry("4242", "123", "Happy birthday!", 1_800_000_000_000L),
                entry("4243", "124", "", 1_800_000_001_000L),
            ),
        )

        val mirrored = dao.mirrored()
        assertThat(mirrored).hasSize(2)
        val first = mirrored.first { it.clientMessageId == "hub:4242" }
        assertThat(first.conversationId).isEqualTo(11L)
        assertThat(first.addressesCsv).isEqualTo("+14845551234")
        assertThat(first.body).isEqualTo("Happy birthday!")
        assertThat(first.scheduledAt).isEqualTo(1_800_000_000_000L)
        assertThat(first.state).isEqualTo(ScheduledState.PENDING)
        val second = mirrored.first { it.clientMessageId == "hub:4243" }
        assertThat(second.conversationId).isEqualTo(12L)
        assertThat(second.body).isEmpty()
    }

    @Test fun `a snapshot prunes rows the phone no longer lists and keeps client rows`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findByHubConversationId(123L) } returns
            convRow(11L, 123L, "+14845551234")
        val stale = dao.upsert(
            ScheduledMessageEntity(
                conversationId = 11L,
                addressesCsv = "+14845551234",
                body = "gone",
                scheduledAt = 1_800_000_000_000L,
                createdAt = 1_700_000_000_000L,
                clientMessageId = "hub:9999",
            ),
        )
        val kept = dao.upsert(
            ScheduledMessageEntity(
                conversationId = 11L,
                addressesCsv = "+14845551234",
                body = "Happy birthday!",
                scheduledAt = 1_800_000_000_000L,
                createdAt = 1_700_000_000_000L,
                clientMessageId = "hub:4242",
            ),
        )
        val own = dao.upsert(
            ScheduledMessageEntity(
                conversationId = 11L,
                addressesCsv = "+14845551234",
                body = "mine",
                scheduledAt = 1_800_000_002_000L,
                createdAt = 1_700_000_000_000L,
                clientMessageId = "uuid-1",
            ),
        )

        mirror(dao, conversationDao).applySnapshot(
            listOf(entry("4242", "123", "Happy birthday!", 1_800_000_000_000L)),
        )

        // The stale mirrored row is gone; the listed row keeps its
        // local id; the client-owned row is untouched.
        assertThat(dao.rows[stale]).isNull()
        assertThat(dao.rows[kept]).isNotNull()
        assertThat(dao.rows[own]).isNotNull()
        assertThat(dao.mirrored()).hasSize(1)
    }

    @Test fun `a snapshot entry for an unknown conversation is dropped`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findByHubConversationId(999L) } returns null

        mirror(dao, conversationDao).applySnapshot(
            listOf(entry("4242", "999", "Happy birthday!", 1_800_000_000_000L)),
        )

        assertThat(dao.mirrored()).isEmpty()
    }

    @Test fun `a snapshot entry with a non-numeric id is dropped`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)

        mirror(dao, conversationDao).applySnapshot(
            listOf(entry("not-a-number", "123", "Happy birthday!", 1_800_000_000_000L)),
        )

        assertThat(dao.mirrored()).isEmpty()
    }

    @Test fun `an empty snapshot clears every mirrored row`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        dao.upsert(
            ScheduledMessageEntity(
                conversationId = 11L,
                addressesCsv = "+14845551234",
                body = "gone",
                scheduledAt = 1_800_000_000_000L,
                createdAt = 1_700_000_000_000L,
                clientMessageId = "hub:4242",
            ),
        )

        mirror(dao, conversationDao).applySnapshot(emptyList())

        assertThat(dao.mirrored()).isEmpty()
    }

    @Test fun `a live new upserts one row`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findByHubConversationId(123L) } returns
            convRow(11L, 123L, "+14845551234")

        mirror(dao, conversationDao).applyNew(
            SyncProtocol.ScheduledMessageNew(
                messageId = "4242",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = 1_800_000_000_000L,
                state = "pending",
            ),
        )

        val mirrored = dao.mirrored()
        assertThat(mirrored).hasSize(1)
        assertThat(mirrored.single().clientMessageId).isEqualTo("hub:4242")
        assertThat(mirrored.single().conversationId).isEqualTo(11L)
        assertThat(mirrored.single().body).isEqualTo("Happy birthday!")
    }

    @Test fun `a live new refreshes an existing row instead of duplicating it`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findByHubConversationId(123L) } returns
            convRow(11L, 123L, "+14845551234")
        val localId = dao.upsert(
            ScheduledMessageEntity(
                conversationId = 11L,
                addressesCsv = "+14845551234",
                body = "old body",
                scheduledAt = 1_800_000_000_000L,
                createdAt = 1_700_000_000_000L,
                clientMessageId = "hub:4242",
            ),
        )
        val m = mirror(dao, conversationDao)

        m.applyNew(
            SyncProtocol.ScheduledMessageNew(
                messageId = "4242",
                conversationId = "123",
                body = "new body",
                sendAt = 1_800_000_001_000L,
                state = "pending",
            ),
        )

        assertThat(dao.mirrored()).hasSize(1)
        assertThat(dao.rows[localId]).isNotNull()
        assertThat(dao.rows[localId]!!.body).isEqualTo("new body")
        assertThat(dao.rows[localId]!!.scheduledAt).isEqualTo(1_800_000_001_000L)
    }

    @Test fun `a live new for an unknown conversation is dropped`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findByHubConversationId(999L) } returns null

        mirror(dao, conversationDao).applyNew(
            SyncProtocol.ScheduledMessageNew(
                messageId = "4242",
                conversationId = "999",
                body = "Happy birthday!",
                sendAt = 1_800_000_000_000L,
                state = "pending",
            ),
        )

        assertThat(dao.mirrored()).isEmpty()
    }

    @Test fun `a snapshot keeps the has_attachments flag as the marker`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findByHubConversationId(123L) } returns
            convRow(11L, 123L, "+14845551234")
        val m = mirror(dao, conversationDao)

        // Image-only hub schedule: empty body, flag set. The
        // marker is what stops the Scheduled screen rendering
        // an empty bubble.
        m.applySnapshot(
            listOf(entry("4242", "123", "", 1_800_000_000_000L, hasAttachments = true)),
        )
        assertThat(dao.mirrored().single().attachmentsJson)
            .isEqualTo(com.relay.sms.domain.model.ScheduledMessage.HUB_ATTACHMENTS_MARKER)

        // A later snapshot without the flag clears it.
        m.applySnapshot(
            listOf(entry("4242", "123", "text now", 1_800_000_000_000L)),
        )
        assertThat(dao.mirrored().single().attachmentsJson).isNull()
    }

    @Test fun `a live new preserves the snapshot attachment marker`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findByHubConversationId(123L) } returns
            convRow(11L, 123L, "+14845551234")
        val m = mirror(dao, conversationDao)
        m.applySnapshot(
            listOf(entry("4242", "123", "", 1_800_000_000_000L, hasAttachments = true)),
        )

        // The live frame carries no flag: it must not blank
        // what the snapshot stored.
        m.applyNew(
            SyncProtocol.ScheduledMessageNew(
                messageId = "4242",
                conversationId = "123",
                body = "",
                sendAt = 1_800_000_001_000L,
                state = "pending",
            ),
        )

        assertThat(dao.mirrored().single().attachmentsJson)
            .isEqualTo(com.relay.sms.domain.model.ScheduledMessage.HUB_ATTACHMENTS_MARKER)
    }

    @Test fun `a live cancelled deletes the mirrored row`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        val localId = dao.upsert(
            ScheduledMessageEntity(
                conversationId = 11L,
                addressesCsv = "+14845551234",
                body = "Happy birthday!",
                scheduledAt = 1_800_000_000_000L,
                createdAt = 1_700_000_000_000L,
                clientMessageId = "hub:4242",
            ),
        )

        mirror(dao, conversationDao).applyCancelled("4242")

        assertThat(dao.rows[localId]).isNull()
    }

    @Test fun `a live cancelled for an unknown id deletes nothing`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        val localId = dao.upsert(
            ScheduledMessageEntity(
                conversationId = 11L,
                addressesCsv = "+14845551234",
                body = "Happy birthday!",
                scheduledAt = 1_800_000_000_000L,
                createdAt = 1_700_000_000_000L,
                clientMessageId = "hub:4242",
            ),
        )

        mirror(dao, conversationDao).applyCancelled("9999")

        assertThat(dao.rows[localId]).isNotNull()
    }

    @Test fun `a live cancelled with a non-numeric id is dropped`() = runTest {
        val dao = FakeScheduledDao()
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        val localId = dao.upsert(
            ScheduledMessageEntity(
                conversationId = 11L,
                addressesCsv = "+14845551234",
                body = "Happy birthday!",
                scheduledAt = 1_800_000_000_000L,
                createdAt = 1_700_000_000_000L,
                clientMessageId = "hub:4242",
            ),
        )

        mirror(dao, conversationDao).applyCancelled("not-a-number")

        assertThat(dao.rows[localId]).isNotNull()
    }
}
