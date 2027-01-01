/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.stickers.STICKER_PACK_CHUNK_BYTES
import com.relay.sms.data.stickers.mediaChunkFileName
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.SendReport
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.SendMediaMmsUseCase
import com.relay.sms.system.carrier.CarrierBlockStore
import com.relay.sms.system.carrier.ChunkMmsGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The missing-chunk responder: only the requested indices go
 * out again, under the same transfer id and wire names, and
 * only for the retained peer with matching kind/ext/total.
 * Rate limit and media-key re-send ride the same validation.
 *
 * Every test ends with a void assertion — JUnit silently skips
 * a `@Test` whose `runTest` body returns a value.
 */
class E2eChunkResenderTest {

    @TempDir
    lateinit var tempDir: File

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val SUB_ID = 2
        const val TID = "0123456789abcdef0123456789abcdef"
        const val BOB = "+33612345678"
        const val CAROL = "+33687654321"
        const val FILE_ID = "0123456789abcdef"
    }

    private inner class Harness(addresses: List<String> = listOf(BOB)) {
        val envoyer = mockk<EnvoyerMessageUseCase>()
        val repo = mockk<ConversationRepository>()
        val sendManager = mockk<E2eSendManager>()
        val mediaKeys = E2eMediaKeyStore(FakeE2eMediaKeyDao())
        val store = E2eChunkRetainedStore(File(tempDir, "chunked_retained"))
        val cancelStore = HdTransferCancelStore(File(tempDir, "cancelled.txt"))
        val attachmentDao = mockk<AttachmentDao>()
        val resender = E2eChunkResender(
            cacheDir = File(tempDir, "cache"),
            retainedStore = store,
            envoyer = envoyer,
            repo = repo,
            mediaKeys = mediaKeys,
            sendManager = sendManager,
            cancelStore = cancelStore,
            attachmentDao = attachmentDao,
        )
        val sentNames = mutableListOf<String>()
        val sentRecipients = mutableListOf<List<PhoneAddress>>()

        init {
            // The chunk gate is process-wide: reset it, and the
            // fake dispatch below reports finished like Android's
            // sent callback, or bound permits leak across tests
            // and later batches wait out the completion timeout.
            CarrierBlockStore.resetChunkPacingForTest()
            store.retain(
                transferId = TID,
                kind = E2eChunkRequest.KIND_MEDIA,
                extension = "mp4",
                bytes = ByteArray(STICKER_PACK_CHUNK_BYTES * 2 + 10) { 3 },
                addresses = addresses,
                total = 3,
                conversationId = 42L,
                now = NOW,
            )
            coEvery {
                envoyer.invoke(any(), any(), any(), any(), any(), any(), any(), any())
            } answers {
                sentRecipients += firstArg<List<PhoneAddress>>()
                sentNames += thirdArg<List<SendMediaMmsUseCase.AttachmentPayload>>()
                    .single().displayName!!
                ChunkMmsGate.noteDispatchFinished(1L)
                Outcome.Success(SendReport(listOf(1L), emptyList(), emptyList()))
            }
            coEvery { repo.findOneToOneConversationId(any()) } returns 42L
            coEvery { repo.deleteMessage(any(), any()) } returns listOf(7L)
            coEvery { attachmentDao.findChunkTransferRows(any()) } returns emptyList()
            coEvery {
                sendManager.sendMediaKey(any(), any<ByteArray>(), any(), any())
            } returns Outcome.Success(Unit)
        }

        fun request(
            missing: List<Int> = listOf(2),
            total: Int = 3,
            ext: String? = "mp4",
            key: List<String> = emptyList(),
        ) = E2eChunkRequest(
            tid = TID,
            kind = E2eChunkRequest.KIND_MEDIA,
            ext = ext,
            total = total,
            missing = missing,
            key = key,
        )
    }

    @Test
    fun `re-sends only the missing indices under the same wire names`() = runTest {
        val harness = Harness()

        harness.resender.onChunkRequest(
            BOB,
            harness.request(missing = listOf(3, 1)),
            SUB_ID,
            NOW,
        )

        assertThat(harness.sentNames).containsExactly(
            mediaChunkFileName(TID, 1, 3, "mp4"),
            mediaChunkFileName(TID, 3, 3, "mp4"),
        ).inOrder()
    }

    @Test
    fun `a requester who is not the retained peer is ignored`() = runTest {
        val harness = Harness()

        harness.resender.onChunkRequest(CAROL, harness.request(), SUB_ID, NOW)

        assertThat(harness.sentNames).isEmpty()
    }

    @Test
    fun `mismatched total or extension is ignored`() = runTest {
        val harness = Harness()

        harness.resender.onChunkRequest(
            BOB,
            harness.request(total = 4),
            SUB_ID,
            NOW,
        )
        harness.resender.onChunkRequest(
            BOB,
            harness.request(ext = "mov"),
            SUB_ID,
            NOW,
        )

        assertThat(harness.sentNames).isEmpty()
    }

    @Test
    fun `out-of-range missing indices are ignored`() = runTest {
        val harness = Harness()

        harness.resender.onChunkRequest(
            BOB,
            harness.request(missing = listOf(0, 4)),
            SUB_ID,
            NOW,
        )

        assertThat(harness.sentNames).isEmpty()
    }

    @Test
    fun `group transfer re-sends to every retained address`() = runTest {
        val harness = Harness(addresses = listOf(BOB, CAROL))

        harness.resender.onChunkRequest(CAROL, harness.request(), SUB_ID, NOW)

        assertThat(harness.sentRecipients.single().map { it.raw })
            .containsExactly(BOB, CAROL).inOrder()
    }

    @Test
    fun `rate limit spaces batches and caps their count`() = runTest {
        val harness = Harness()
        val interval = E2eChunkResender.RESEND_INTERVAL_MS

        harness.resender.onChunkRequest(BOB, harness.request(), SUB_ID, NOW)
        harness.resender.onChunkRequest(BOB, harness.request(), SUB_ID, NOW + 1_000L)
        assertThat(harness.sentNames).hasSize(1)

        for (batch in 2..E2eChunkResender.MAX_RESENDS) {
            harness.resender.onChunkRequest(
                BOB,
                harness.request(),
                SUB_ID,
                NOW + interval * batch,
            )
        }
        harness.resender.onChunkRequest(
            BOB,
            harness.request(),
            SUB_ID,
            NOW + interval * (E2eChunkResender.MAX_RESENDS + 1),
        )

        assertThat(harness.sentNames).hasSize(E2eChunkResender.MAX_RESENDS)
    }

    @Test
    fun `requested key for a chunk of this transfer is re-sent`() = runTest {
        val harness = Harness()
        harness.mediaKeys.storeSent(
            E2eMediaKeyMessage.MediaKey(
                id = FILE_ID,
                key = ByteArray(32) { it.toByte() },
                mime = "application/octet-stream",
                sizeBytes = 10L,
                sha256Hex = "ab".repeat(32),
                fileName = mediaChunkFileName(TID, 2, 3, "mp4"),
            ),
            now = NOW,
        )

        harness.resender.onChunkRequest(
            BOB,
            harness.request(missing = emptyList(), key = listOf(FILE_ID)),
            SUB_ID,
            NOW,
        )

        coVerify(exactly = 1) {
            harness.sendManager.sendMediaKey(BOB, any<String>(), NOW, SUB_ID)
        }
        assertThat(harness.sentNames).isEmpty()
    }

    @Test
    fun `requested key for another transfer is not re-sent`() = runTest {
        val harness = Harness()
        harness.mediaKeys.storeSent(
            E2eMediaKeyMessage.MediaKey(
                id = FILE_ID,
                key = ByteArray(32) { it.toByte() },
                mime = "application/octet-stream",
                sizeBytes = 10L,
                sha256Hex = "ab".repeat(32),
                fileName = mediaChunkFileName(
                    "fedcba9876543210fedcba9876543210",
                    2,
                    3,
                    "mp4",
                ),
            ),
            now = NOW,
        )

        harness.resender.onChunkRequest(
            BOB,
            harness.request(missing = emptyList(), key = listOf(FILE_ID)),
            SUB_ID,
            NOW,
        )

        coVerify(exactly = 0) {
            harness.sendManager.sendMediaKey(any(), any<ByteArray>(), any(), any())
        }
        assertThat(harness.sentNames).isEmpty()
    }

    /** Outgoing chunk rows for indices [indices] of the harness transfer. */
    private fun Harness.stubOutgoingRows(indices: List<Int>) {
        coEvery { attachmentDao.findChunkTransferRows(TID) } returns
            indices.map { index ->
                AttachmentDao.ChunkTransferRow(
                    messageId = 6L + index,
                    conversationId = 42L,
                    address = BOB,
                    direction = 1,
                    fileName = mediaChunkFileName(TID, index, 3, "mp4"),
                )
            }
    }

    // Kristin, 2027-01-01: group video (chunked MMS to every
    // member), each receiver cancelled on its open direct
    // channel and the sender kept dispatching — the direct
    // cancel only fed a set the 1:1 media gate polls, and
    // the SMS chunk-cancel was skipped as redundant. The
    // direct cancel must land the same tombstone + retained
    // drop as the SMS cancel so the dispatch loop stops.
    @Test
    fun `direct cancel from a group member stops the chunked transfer`() = runTest {
        val harness = Harness(addresses = listOf(BOB, CAROL))
        harness.stubOutgoingRows(listOf(1))

        harness.resender.onDirectTransferCancel(CAROL, TID, NOW)

        assertThat(harness.cancelStore.isCancelled(TID)).isTrue()
        assertThat(harness.store.getMeta(TID, NOW)).isNull()
        coVerify(exactly = 1) { harness.repo.deleteMessage(7L, setOf(TID)) }
        // And no later missing-chunk request revives it.
        harness.resender.onChunkRequest(
            BOB,
            harness.request(missing = listOf(2, 3)),
            SUB_ID,
            NOW,
        )
        assertThat(harness.sentNames).isEmpty()
    }

    @Test
    fun `direct cancel from a non-participant is ignored`() = runTest {
        val harness = Harness(addresses = listOf(BOB))

        harness.resender.onDirectTransferCancel(CAROL, TID, NOW)

        assertThat(harness.cancelStore.isCancelled(TID)).isFalse()
        assertThat(harness.store.getMeta(TID, NOW)).isNotNull()
        coVerify(exactly = 0) { harness.repo.deleteMessage(any(), any()) }
    }

    @Test
    fun `direct cancel for an unknown transfer is a no-op`() = runTest {
        val harness = Harness()
        val unknown = "fedcba9876543210fedcba9876543210"

        harness.resender.onDirectTransferCancel(BOB, unknown, NOW)

        assertThat(harness.cancelStore.isCancelled(unknown)).isFalse()
        assertThat(harness.store.getMeta(TID, NOW)).isNotNull()
    }

    // Every chunk already dispatched (receivers still
    // receiving): the sender's rows stay, but the tombstone
    // still lands so a missing-chunk request from another
    // member cannot re-send refused chunks.
    @Test
    fun `direct cancel after full dispatch tombstones without deleting rows`() = runTest {
        val harness = Harness(addresses = listOf(BOB, CAROL))
        harness.stubOutgoingRows(listOf(1, 2, 3))

        harness.resender.onDirectTransferCancel(BOB, TID, NOW)

        assertThat(harness.cancelStore.isCancelled(TID)).isTrue()
        assertThat(harness.store.getMeta(TID, NOW)).isNull()
        coVerify(exactly = 0) { harness.repo.deleteMessage(any(), any()) }
    }
}
