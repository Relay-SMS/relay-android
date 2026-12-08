/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ChunkRecoveryCandidate
import com.relay.sms.data.stickers.parseChunkTransfer
import javax.inject.Inject
import javax.inject.Singleton

/** One incomplete incoming transfer found by [ChunkRecoveryScanner]. */
data class ChunkRecoveryTransfer(
    val conversationId: Long,
    val sender: String,
    val transferId: String,
    val kind: String,
    val extension: String,
    val total: Int,
    val presentIndices: List<Int>,
    val lastChunkAtMs: Long,
    val subId: Int?,
)

/**
 * Groups recent chunk rows into incomplete transfers. Grouping
 * is per conversation + individual sender + transfer + kind, so
 * group members sending at once never merge and the recovery
 * request goes pairwise to the actual sender. Complete transfers
 * are excluded. By default only stalled transfers (no new chunk
 * for [ChunkRecoveryManager.STALL_MS]) are returned;
 * [includeRecent] also returns transfers still making progress,
 * which the background scan needs to know whether to keep its
 * five-minute check chain alive. The manager re-checks every
 * gate before sending.
 */
fun chunkRecoveryTransfers(
    rows: List<ChunkRecoveryCandidate>,
    now: Long,
    includeRecent: Boolean = false,
): List<ChunkRecoveryTransfer> {
    data class Key(
        val conversationId: Long,
        val sender: String,
        val transferId: String,
        val kindKey: String,
        val total: Int,
    )

    val grouped = linkedMapOf<Key, MutableList<Pair<ChunkRecoveryCandidate, Int>>>()
    for (row in rows) {
        val ref = parseChunkTransfer(row.fileName) ?: continue
        val key = Key(
            conversationId = row.conversationId,
            sender = row.address,
            transferId = ref.transferId,
            kindKey = ref.kindKey,
            total = ref.total,
        )
        grouped.getOrPut(key) { mutableListOf() } += row to ref.index
    }
    return grouped.mapNotNull { (key, parts) ->
        val present = parts.map { it.second }.distinct().sorted()
        val lastChunkAtMs = parts.maxOf { it.first.date }
        val stalled = now - lastChunkAtMs >= ChunkRecoveryManager.STALL_MS
        if ((!stalled && !includeRecent) || present.size >= key.total) {
            null
        } else {
            val (kind, extension) = when {
                key.kindKey.startsWith("m:") ->
                    E2eChunkRequestMessage.KIND_MEDIA to key.kindKey.removePrefix("m:")
                key.kindKey.startsWith("s:") ->
                    E2eChunkRequestMessage.KIND_STICKER to key.kindKey.removePrefix("s:")
                else -> E2eChunkRequestMessage.KIND_STICKER to "zip"
            }
            ChunkRecoveryTransfer(
                conversationId = key.conversationId,
                sender = key.sender,
                transferId = key.transferId,
                kind = kind,
                extension = extension,
                total = key.total,
                presentIndices = present,
                lastChunkAtMs = lastChunkAtMs,
                subId = parts.maxByOrNull { it.first.date }?.first?.subId,
            )
        }
    }
}

/**
 * Outcome of one [ChunkRecoveryScanner.scan]: how many recovery
 * requests went out, and how many incomplete transfers remain
 * (stalled or still progressing). The worker keeps its
 * five-minute check chain alive only while [incompleteTransfers]
 * is non-zero, and stops when it reaches zero.
 */
data class ChunkRecoveryScanResult(
    val sentRequests: Int,
    val incompleteTransfers: Int,
)

/**
 * Background half of chunk recovery: scans recent incoming chunk
 * rows and reports every incomplete stalled transfer to
 * [ChunkRecoveryManager], so recovery no longer depends on the
 * receiving card being rendered (or tapped). The manager owns
 * mode, encryption, capability and backoff gates — on a linked
 * device it writes back to the hub instead of asking directly.
 * The scan window matches the receiving card's 24-hour lifetime.
 * A database failure propagates to the worker, which retries a
 * bounded number of times instead of silently stopping the
 * chain while a transfer is still incomplete.
 */
@Singleton
class ChunkRecoveryScanner @Inject constructor(
    private val attachmentDao: AttachmentDao,
    private val chunkRecoveryManager: ChunkRecoveryManager,
) {

    /**
     * Scans once: reports each stalled transfer to the manager
     * (which applies the stall/backoff gates before any request
     * goes out) and counts every incomplete transfer, including
     * ones still progressing, so the worker knows whether to
     * schedule the next five-minute check.
     */
    suspend fun scan(now: Long = System.currentTimeMillis()): ChunkRecoveryScanResult {
        val rows = attachmentDao.findChunkRecoveryCandidates(now - SCAN_WINDOW_MS)
        val incomplete = chunkRecoveryTransfers(rows, now, includeRecent = true)
            .filter { !chunkRecoveryManager.isTransferCancelled(it.transferId) }
        var sent = 0
        for (transfer in incomplete) {
            if (now - transfer.lastChunkAtMs < ChunkRecoveryManager.STALL_MS) continue
            val requested = chunkRecoveryManager.onTransferRendered(
                sender = transfer.sender,
                tid = transfer.transferId,
                kind = transfer.kind,
                ext = transfer.extension,
                total = transfer.total,
                presentIndices = transfer.presentIndices,
                lastChunkAtMs = transfer.lastChunkAtMs,
                encrypted = true,
                subId = transfer.subId,
                now = now,
                conversationId = transfer.conversationId,
            )
            if (requested) sent++
        }
        return ChunkRecoveryScanResult(
            sentRequests = sent,
            incompleteTransfers = incomplete.size,
        )
    }

    companion object {
        /** Receiving-card lifetime: older stalls are not resurrected. */
        const val SCAN_WINDOW_MS: Long = 24 * 60 * 60_000L
    }
}
