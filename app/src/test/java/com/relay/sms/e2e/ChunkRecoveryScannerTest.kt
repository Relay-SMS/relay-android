/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ChunkRecoveryCandidate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Background chunk-recovery scan: grouping recent chunk rows
 * into incomplete stalled transfers (per conversation + sender,
 * so groups never merge) and reporting each to the manager.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class ChunkRecoveryScannerTest {

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val MINUTE = 60_000L
        const val TID = "0123456789abcdef"
        const val BOB = "+33612345678"
        const val CAROL = "+33687654321"
    }

    private fun row(
        conversationId: Long = 7L,
        address: String = BOB,
        date: Long = NOW - 10 * MINUTE,
        fileName: String,
    ) = ChunkRecoveryCandidate(
        conversationId = conversationId,
        address = address,
        date = date,
        subId = 2,
        fileName = fileName,
    )

    @Test
    fun `an incomplete stalled transfer is grouped for recovery`() {
        val transfers = chunkRecoveryTransfers(
            rows = listOf(
                row(fileName = "relay-media-$TID-1-of-3.jpg.part"),
                row(fileName = "relay-media-$TID-3-of-3.jpg.part"),
                // A duplicate copy of chunk 3 never double-counts.
                row(fileName = "relay-media-$TID-3-of-3.jpg.part"),
            ),
            now = NOW,
        )

        assertThat(transfers).hasSize(1)
        val transfer = transfers.single()
        assertThat(transfer.conversationId).isEqualTo(7L)
        assertThat(transfer.sender).isEqualTo(BOB)
        assertThat(transfer.transferId).isEqualTo(TID)
        assertThat(transfer.kind).isEqualTo(E2eChunkRequestMessage.KIND_MEDIA)
        assertThat(transfer.extension).isEqualTo("jpg")
        assertThat(transfer.total).isEqualTo(3)
        assertThat(transfer.presentIndices).containsExactly(1, 3).inOrder()
        assertThat(transfer.lastChunkAtMs).isEqualTo(NOW - 10 * MINUTE)
    }

    @Test
    fun `complete and recently progressing transfers are excluded`() {
        val transfers = chunkRecoveryTransfers(
            rows = listOf(
                row(fileName = "relay-media-$TID-1-of-2.jpg.part"),
                row(fileName = "relay-media-$TID-2-of-2.jpg.part"),
                row(
                    date = NOW - MINUTE,
                    fileName = "relay-sticker-$TID-1-of-4.webp.part",
                ),
            ),
            now = NOW,
        )

        assertThat(transfers).isEmpty()
    }

    @Test
    fun `group senders never merge into one transfer`() {
        val transfers = chunkRecoveryTransfers(
            rows = listOf(
                row(address = BOB, fileName = "relay-media-$TID-1-of-2.jpg.part"),
                row(address = CAROL, fileName = "relay-media-$TID-2-of-2.jpg.part"),
            ),
            now = NOW,
        )

        assertThat(transfers).hasSize(2)
        assertThat(transfers.map { it.sender }).containsExactly(BOB, CAROL)
        assertThat(transfers.map { it.presentIndices })
            .containsExactly(listOf(1), listOf(2))
    }

    @Test
    fun `a sticker pack maps to the sticker kind with zip extension`() {
        val transfers = chunkRecoveryTransfers(
            rows = listOf(row(fileName = "relay-sticker-pack-$TID-1-of-3.zippart")),
            now = NOW,
        )

        assertThat(transfers).hasSize(1)
        assertThat(transfers.single().kind).isEqualTo(E2eChunkRequestMessage.KIND_STICKER)
        assertThat(transfers.single().extension).isEqualTo("zip")
    }

    @Test
    fun `scan reports each stalled transfer to the manager`() = runTest {
        val attachmentDao: AttachmentDao = mockk()
        val manager: ChunkRecoveryManager = mockk(relaxed = true)
        coEvery {
            attachmentDao.findChunkRecoveryCandidates(NOW - ChunkRecoveryScanner.SCAN_WINDOW_MS)
        } returns listOf(
            row(fileName = "relay-media-$TID-1-of-3.jpg.part"),
            row(fileName = "relay-media-$TID-3-of-3.jpg.part"),
        )
        coEvery {
            manager.onTransferRendered(
                sender = BOB,
                tid = TID,
                kind = E2eChunkRequestMessage.KIND_MEDIA,
                ext = "jpg",
                total = 3,
                presentIndices = listOf(1, 3),
                lastChunkAtMs = NOW - 10 * MINUTE,
                encrypted = true,
                subId = 2,
                now = NOW,
                conversationId = 7L,
            )
        } returns true

        val result = ChunkRecoveryScanner(attachmentDao, manager).scan(NOW)

        assertThat(result.sentRequests).isEqualTo(1)
        assertThat(result.incompleteTransfers).isEqualTo(1)
        coVerify(exactly = 1) {
            manager.onTransferRendered(
                sender = any(),
                tid = any(),
                kind = any(),
                ext = any(),
                total = any(),
                presentIndices = any(),
                lastChunkAtMs = any(),
                encrypted = any(),
                subId = any(),
                now = any(),
                conversationId = any(),
            )
        }
    }

    @Test
    fun `a still-progressing transfer keeps the chain alive without a request`() = runTest {
        val attachmentDao: AttachmentDao = mockk()
        val manager: ChunkRecoveryManager = mockk(relaxed = true)
        coEvery {
            attachmentDao.findChunkRecoveryCandidates(NOW - ChunkRecoveryScanner.SCAN_WINDOW_MS)
        } returns listOf(
            row(
                date = NOW - MINUTE,
                fileName = "relay-media-$TID-1-of-3.jpg.part",
            ),
        )

        val result = ChunkRecoveryScanner(attachmentDao, manager).scan(NOW)

        // Incomplete, so the worker schedules the next
        // five-minute check — but not stalled, so no request
        // goes out yet (the three-minute stall gate holds).
        assertThat(result.incompleteTransfers).isEqualTo(1)
        assertThat(result.sentRequests).isEqualTo(0)
        coVerify(exactly = 0) {
            manager.onTransferRendered(
                sender = any(),
                tid = any(),
                kind = any(),
                ext = any(),
                total = any(),
                presentIndices = any(),
                lastChunkAtMs = any(),
                encrypted = any(),
                subId = any(),
                now = any(),
                conversationId = any(),
            )
        }
    }

    @Test
    fun `no incomplete transfers stops the chain`() = runTest {
        val attachmentDao: AttachmentDao = mockk()
        val manager: ChunkRecoveryManager = mockk(relaxed = true)
        coEvery {
            attachmentDao.findChunkRecoveryCandidates(NOW - ChunkRecoveryScanner.SCAN_WINDOW_MS)
        } returns listOf(
            row(fileName = "relay-media-$TID-1-of-2.jpg.part"),
            row(fileName = "relay-media-$TID-2-of-2.jpg.part"),
        )

        val result = ChunkRecoveryScanner(attachmentDao, manager).scan(NOW)

        assertThat(result.incompleteTransfers).isEqualTo(0)
        assertThat(result.sentRequests).isEqualTo(0)
    }
}
