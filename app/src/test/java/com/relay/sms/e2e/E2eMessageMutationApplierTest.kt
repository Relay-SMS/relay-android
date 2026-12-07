/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.E2eMessageMutationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.AttachmentEntity
import com.relay.sms.data.local.db.entity.E2eMessageMutationEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.repository.ConversationEraser
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.notification.ConversationNotificationCanceller
import com.relay.sms.sync.MessageMutationSyncForwarder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Edit/delete applier: ordering (higher revision only, same
 * revision idempotent, delete terminal), pending mutations that
 * arrive before their original, and target validation (the row
 * must match UUID + conversation + original sender and be an
 * incoming encrypted text). Authentication itself happens before
 * the applier — pairwise session for 1:1, sender key for groups —
 * so these tests hand it already-authenticated mutations.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class E2eMessageMutationApplierTest {

    private companion object {
        const val BOB = "+33612345678"
        const val EVE = "+33698765432"
        const val CONVERSATION = 7L
        const val NOW = 1_800_000_000_000L
        const val E2E_ID = "123e4567-e89b-12d3-a456-426614174000"
    }

    private class FakeMutationDao : E2eMessageMutationDao {
        val stored = mutableMapOf<Triple<String, String, String>, E2eMessageMutationEntity>()

        override suspend fun find(
            scopeKey: String,
            senderAddress: String,
            e2eMessageId: String,
        ): E2eMessageMutationEntity? = stored[Triple(scopeKey, senderAddress, e2eMessageId)]

        override suspend fun findByE2eMessageId(
            e2eMessageId: String,
        ): List<E2eMessageMutationEntity> =
            stored.values.filter { it.e2eMessageId == e2eMessageId }

        override suspend fun upsert(mutation: E2eMessageMutationEntity) {
            stored[Triple(mutation.scopeKey, mutation.senderAddress, mutation.e2eMessageId)] =
                mutation
        }
    }

    private class Harness {
        val rows = mutableMapOf<Long, MessageEntity>()
        val messageDao: MessageDao = mockk(relaxed = true)
        val mutationDao = FakeMutationDao()
        val conversationDao: ConversationDao = mockk(relaxed = true)
        val eraser: ConversationEraser = mockk()
        val notifications: ConversationNotificationCanceller = mockk(relaxed = true)
        val syncForwarder: MessageMutationSyncForwarder = mockk(relaxed = true)
        val attachmentDao: AttachmentDao = mockk(relaxed = true)
        val mediaKeys: E2eMediaKeyStore = mockk(relaxed = true)
        val attachments = mutableListOf<AttachmentEntity>()
        var eraseResult = true
        val applier = E2eMessageMutationApplier(
            messageDao = messageDao,
            mutationDao = mutationDao,
            conversationDao = conversationDao,
            eraser = eraser,
            notifications = notifications,
            syncForwarder = dagger.Lazy { syncForwarder },
            attachmentDao = attachmentDao,
            mediaKeys = mediaKeys,
        )

        init {
            coEvery { messageDao.findById(any()) } answers { rows[firstArg()] }
            coEvery { messageDao.findByE2eMessageId(any()) } answers {
                rows.values.filter { it.e2eMessageId == firstArg<String>() }
            }
            coEvery { messageDao.applyE2eEdit(any(), any(), any(), any()) } answers {
                val row = rows[firstArg<Long>()]
                if (row == null || row.editRevision >= arg<Int>(3)) {
                    0
                } else {
                    rows[row.id] = row.copy(
                        body = arg(1),
                        editedAt = arg(2),
                        editRevision = arg(3),
                    )
                    1
                }
            }
            coEvery { messageDao.updateReplyQuoteTextForTarget(any(), any(), any()) } returns 0
            coEvery { eraser.eraseMessages(any()) } answers {
                val ids = firstArg<Collection<Long>>().toList()
                if (!eraseResult) {
                    emptyList()
                } else {
                    ids.forEach { rows.remove(it) }
                    ids
                }
            }
            coEvery { attachmentDao.findForMessage(any()) } answers {
                attachments.filter { it.messageId == firstArg<Long>() }
            }
            coEvery { attachmentDao.findForConversation(any()) } answers {
                attachments.filter { rows[it.messageId]?.conversationId == firstArg<Long>() }
            }
            coEvery { attachmentDao.findByFileName(any()) } answers {
                attachments.firstOrNull { it.fileName == firstArg<String>() }
            }
        }

        fun addRow(row: MessageEntity = originalRow()): MessageEntity {
            rows[row.id] = row
            return row
        }
    }

    private fun mutation(rev: Int, body: String?): E2eMessageMutationCodec.Mutation =
        E2eMessageMutationCodec.Mutation(id = E2E_ID, rev = rev, at = NOW + rev, body = body)

    @Test
    fun `an edit rewrites the body and refreshes quote preview and notification`() = runTest {
        val harness = Harness()
        harness.addRow(originalRow(reactionEmoji = "❤️"))

        val result = harness.applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = "edited text"),
            isDelete = false,
            conversationId = CONVERSATION,
            now = NOW,
        )

        assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        val row = harness.rows[1L]!!
        assertThat(row.body).isEqualTo("edited text")
        assertThat(row.editedAt).isEqualTo(NOW + 1)
        assertThat(row.editRevision).isEqualTo(1)
        // The reaction badge on the bubble survives an edit.
        assertThat(row.reactionEmoji).isEqualTo("❤️")
        coVerify(exactly = 1) {
            harness.messageDao.updateReplyQuoteTextForTarget(CONVERSATION, 1L, "edited text")
        }
        coVerify(exactly = 1) { harness.messageDao.refreshConversationPreview(CONVERSATION) }
        verify(exactly = 1) { harness.notifications.cancelForMessage(CONVERSATION, 1L) }
    }

    @Test
    fun `a delete erases the row and clears pinned unread and preview`() = runTest {
        val harness = Harness()
        harness.addRow()

        val result = harness.applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = null),
            isDelete = true,
            conversationId = CONVERSATION,
            now = NOW,
        )

        assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        assertThat(harness.rows).isEmpty()
        coVerify(exactly = 1) { harness.eraser.eraseMessages(listOf(1L)) }
        coVerify(exactly = 1) { harness.conversationDao.clearPinnedMessageIfMessage(1L) }
        coVerify(exactly = 1) { harness.conversationDao.recomputeUnreadCount(CONVERSATION) }
        coVerify(exactly = 1) { harness.messageDao.refreshConversationPreview(CONVERSATION) }
        // Linked devices learn of the peer delete live + via tombstone.
        coVerify(exactly = 1) { harness.syncForwarder.onMessagesDeleted(listOf(1L to CONVERSATION)) }
    }

    @Test
    fun `a pending edit applies when the original lands`() = runTest {
        val harness = Harness()
        val scope = E2eMessageMutationApplier.scopeOneToOne(BOB)

        val pending = harness.applier.applyReceived(
            scopeKey = scope,
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = "edited before arrival"),
            isDelete = false,
            conversationId = null,
            now = NOW,
        )
        harness.addRow()
        val outcome = harness.applier.onOriginalInserted(1L, scope, BOB)

        assertThat(pending).isEqualTo(E2eMessageMutationApplier.Result.PENDING)
        assertThat(outcome.deleted).isFalse()
        assertThat(outcome.body).isEqualTo("edited before arrival")
        assertThat(harness.rows[1L]!!.body).isEqualTo("edited before arrival")
        assertThat(harness.rows[1L]!!.editRevision).isEqualTo(1)
    }

    @Test
    fun `a pending delete removes the original before it can notify`() = runTest {
        val harness = Harness()
        val scope = E2eMessageMutationApplier.scopeOneToOne(BOB)

        val pending = harness.applier.applyReceived(
            scopeKey = scope,
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = null),
            isDelete = true,
            conversationId = CONVERSATION,
            now = NOW,
        )
        harness.addRow()
        val outcome = harness.applier.onOriginalInserted(1L, scope, BOB)

        assertThat(pending).isEqualTo(E2eMessageMutationApplier.Result.PENDING)
        assertThat(outcome.deleted).isTrue()
        assertThat(outcome.body).isNull()
        assertThat(harness.rows).isEmpty()
    }

    @Test
    fun `only a higher revision applies and a replay is idempotent`() = runTest {
        val harness = Harness()
        harness.addRow()
        val scope = E2eMessageMutationApplier.scopeOneToOne(BOB)

        suspend fun edit(rev: Int, body: String) = harness.applier.applyReceived(
            scopeKey = scope,
            senderAddress = BOB,
            mutation = mutation(rev = rev, body = body),
            isDelete = false,
            conversationId = CONVERSATION,
            now = NOW,
        )

        assertThat(edit(2, "second")).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        assertThat(edit(2, "replay")).isEqualTo(E2eMessageMutationApplier.Result.IGNORED)
        assertThat(edit(1, "stale")).isEqualTo(E2eMessageMutationApplier.Result.IGNORED)
        assertThat(harness.rows[1L]!!.body).isEqualTo("second")
        assertThat(edit(3, "third")).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        assertThat(harness.rows[1L]!!.body).isEqualTo("third")
        assertThat(harness.rows[1L]!!.editRevision).isEqualTo(3)
    }

    @Test
    fun `a delete wins over a later higher-revision edit`() = runTest {
        val harness = Harness()
        harness.addRow()
        val scope = E2eMessageMutationApplier.scopeOneToOne(BOB)

        val deleted = harness.applier.applyReceived(
            scopeKey = scope,
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = null),
            isDelete = true,
            conversationId = CONVERSATION,
            now = NOW,
        )
        val edited = harness.applier.applyReceived(
            scopeKey = scope,
            senderAddress = BOB,
            mutation = mutation(rev = 5, body = "resurrected"),
            isDelete = false,
            conversationId = CONVERSATION,
            now = NOW,
        )

        assertThat(deleted).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        assertThat(edited).isEqualTo(E2eMessageMutationApplier.Result.IGNORED)
        assertThat(harness.rows).isEmpty()
    }

    @Test
    fun `a stale delete against an edited row is not stored`() = runTest {
        val harness = Harness()
        harness.addRow(originalRow(body = "already edited", editRevision = 2))
        val scope = E2eMessageMutationApplier.scopeOneToOne(BOB)

        val stale = harness.applier.applyReceived(
            scopeKey = scope,
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = null),
            isDelete = true,
            conversationId = CONVERSATION,
            now = NOW,
        )
        val later = harness.applier.applyReceived(
            scopeKey = scope,
            senderAddress = BOB,
            mutation = mutation(rev = 3, body = "legitimate later edit"),
            isDelete = false,
            conversationId = CONVERSATION,
            now = NOW,
        )

        assertThat(stale).isEqualTo(E2eMessageMutationApplier.Result.IGNORED)
        assertThat(later).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        assertThat(harness.rows[1L]!!.body).isEqualTo("legitimate later edit")
    }

    @Test
    fun `a mutation from another sender never touches the row`() = runTest {
        val harness = Harness()
        harness.addRow()

        val result = harness.applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(EVE),
            senderAddress = EVE,
            mutation = mutation(rev = 1, body = "forged edit"),
            isDelete = false,
            conversationId = CONVERSATION,
            now = NOW,
        )

        // Stored under Eve's key as pending; Bob's row is untouched.
        assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.PENDING)
        assertThat(harness.rows[1L]!!.body).isEqualTo("original text")
        coVerify(exactly = 0) { harness.messageDao.applyE2eEdit(any(), any(), any(), any()) }
    }

    @Test
    fun `a mutation for another conversation never touches the row`() = runTest {
        val harness = Harness()
        harness.addRow()

        val result = harness.applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = "wrong thread"),
            isDelete = false,
            conversationId = CONVERSATION + 1,
            now = NOW,
        )

        assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.PENDING)
        assertThat(harness.rows[1L]!!.body).isEqualTo("original text")
        coVerify(exactly = 0) { harness.messageDao.applyE2eEdit(any(), any(), any(), any()) }
    }

    @Test
    fun `outgoing and plain rows are never delete targets`() = runTest {
        val rows = listOf(
            originalRow(direction = MessageDirection.OUTGOING),
            originalRow(encrypted = false),
        )
        for (row in rows) {
            val harness = Harness()
            harness.addRow(row)
            val result = harness.applier.applyReceived(
                scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
                senderAddress = BOB,
                mutation = mutation(rev = 1, body = null),
                isDelete = true,
                conversationId = CONVERSATION,
                now = NOW,
            )
            assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.PENDING)
            assertThat(harness.rows[1L]!!.body).isEqualTo("original text")
            coVerify(exactly = 0) { harness.eraser.eraseMessages(any()) }
        }
    }

    @Test
    fun `a delete erases identified media rows sharing the UUID`() = runTest {
        val harness = Harness()
        harness.addRow(originalRow(type = MessageType.MMS, attachmentsCount = 1))
        harness.addRow(
            originalRow(type = MessageType.MMS, attachmentsCount = 1).copy(id = 2L),
        )
        val result = harness.applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = null),
            isDelete = true,
            conversationId = CONVERSATION,
            now = NOW,
        )
        assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        assertThat(harness.rows).isEmpty()
    }

    @Test
    fun `a delete takes hidden and decrypt-failed rows authenticated by UUID`() = runTest {
        // The grouped-delete leftover: a chunk row that failed to
        // decrypt (or sits hidden) used to survive its transfer's
        // delete as "this message couldn't be decrypted".
        for (row in listOf(
            originalRow(hidden = true),
            originalRow(decryptFailed = true),
            originalRow(type = MessageType.MMS, attachmentsCount = 0),
        )) {
            val harness = Harness()
            harness.addRow(row)
            val result = harness.applier.applyReceived(
                scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
                senderAddress = BOB,
                mutation = mutation(rev = 1, body = null),
                isDelete = true,
                conversationId = CONVERSATION,
                now = NOW,
            )
            assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
            assertThat(harness.rows).isEmpty()
        }
    }

    @Test
    fun `a media delete erases every chunk in one batch and forwards once`() = runTest {
        val harness = Harness()
        harness.addRow(originalRow(type = MessageType.MMS, attachmentsCount = 1))
        harness.addRow(
            originalRow(type = MessageType.MMS, attachmentsCount = 1).copy(id = 2L),
        )
        harness.addRow(
            originalRow(type = MessageType.MMS, attachmentsCount = 1).copy(id = 3L),
        )
        val result = harness.applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = null),
            isDelete = true,
            conversationId = CONVERSATION,
            now = NOW,
        )
        assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        assertThat(harness.rows).isEmpty()
        // ONE batch erase + ONE batch forward: no per-chunk
        // emission can render the half-deleted transfer.
        coVerify(exactly = 1) { harness.eraser.eraseMessages(listOf(1L, 2L, 3L)) }
        coVerify(exactly = 1) {
            harness.syncForwarder.onMessagesDeleted(
                listOf(1L to CONVERSATION, 2L to CONVERSATION, 3L to CONVERSATION),
            )
        }
        coVerify(exactly = 1) { harness.conversationDao.recomputeUnreadCount(CONVERSATION) }
    }

    @Test
    fun `a media delete takes unstamped sibling chunks of the transfer`() = runTest {
        val harness = Harness()
        // Row 1 carries the UUID; row 2 is a chunk of the same
        // transfer whose stamp never landed and which failed to
        // decrypt — it must go with the transfer, not survive.
        harness.addRow(originalRow(type = MessageType.MMS, attachmentsCount = 1))
        harness.addRow(
            originalRow(type = MessageType.MMS, attachmentsCount = 1, decryptFailed = true)
                .copy(id = 2L, e2eMessageId = null),
        )
        val transfer = "a".repeat(32)
        harness.attachments += AttachmentEntity(
            id = 11L,
            messageId = 1L,
            mimeType = "application/octet-stream",
            fileName = "relay-media-0123456789abcdef.bin",
            sizeBytes = 10L,
            localUri = "/tmp/1",
        )
        harness.attachments += AttachmentEntity(
            id = 12L,
            messageId = 2L,
            mimeType = "application/octet-stream",
            fileName = "relay-media-fedcba9876543210.bin",
            sizeBytes = 10L,
            localUri = "/tmp/2",
        )
        coEvery { harness.mediaKeys.get("0123456789abcdef") } returns mediaKey(
            id = "0123456789abcdef",
            fileName = "relay-media-$transfer-1-of-2.jpg.part",
        )
        coEvery { harness.mediaKeys.get("fedcba9876543210") } returns mediaKey(
            id = "fedcba9876543210",
            fileName = "relay-media-$transfer-2-of-2.jpg.part",
        )
        coEvery { harness.mediaKeys.keysForMessageId(E2E_ID) } returns emptyList()

        val result = harness.applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = null),
            isDelete = true,
            conversationId = CONVERSATION,
            now = NOW,
        )

        assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.APPLIED)
        assertThat(harness.rows).isEmpty()
        coVerify(exactly = 1) { harness.eraser.eraseMessages(listOf(1L, 2L)) }
    }

    @Test
    fun `an edit never targets media`() = runTest {
        val harness = Harness()
        harness.addRow(originalRow(type = MessageType.MMS, attachmentsCount = 1))
        val result = harness.applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(BOB),
            senderAddress = BOB,
            mutation = mutation(rev = 1, body = "edited caption"),
            isDelete = false,
            conversationId = CONVERSATION,
            now = NOW,
        )
        assertThat(result).isEqualTo(E2eMessageMutationApplier.Result.PENDING)
        assertThat(harness.rows[1L]!!.body).isEqualTo("original text")
    }
}

private fun originalRow(
    body: String = "original text",
    direction: MessageDirection = MessageDirection.INCOMING,
    type: MessageType = MessageType.SMS,
    attachmentsCount: Int = 0,
    encrypted: Boolean = true,
    decryptFailed: Boolean = false,
    hidden: Boolean = false,
    reactionEmoji: String? = null,
    editRevision: Int = 0,
): MessageEntity = MessageEntity(
    id = 1L,
    conversationId = 7L,
    telephonyUri = null,
    address = "+33612345678",
    body = body,
    type = type,
    direction = direction,
    date = 1_800_000_000_000L,
    dateSent = null,
    status = MessageStatus.RECEIVED,
    attachmentsCount = attachmentsCount,
    reactionEmoji = reactionEmoji,
    hidden = hidden,
    encrypted = encrypted,
    decryptFailed = decryptFailed,
    e2eMessageId = "123e4567-e89b-12d3-a456-426614174000",
    editRevision = editRevision,
)

private fun mediaKey(id: String, fileName: String): E2eMediaKeyMessage.MediaKey =
    E2eMediaKeyMessage.MediaKey(
        id = id,
        key = ByteArray(32),
        mime = "image/jpeg",
        sizeBytes = 10L,
        sha256Hex = "0".repeat(64),
        fileName = fileName,
    )
