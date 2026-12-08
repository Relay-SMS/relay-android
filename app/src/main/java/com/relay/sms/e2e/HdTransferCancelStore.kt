/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tombstones for cancelled chunked transfers (HD media /
 * single sticker / sticker pack), keyed by transfer id.
 *
 * Cancelling deletes the transfer's rows, but three things can
 * still resurrect it without a tombstone: the sender's dispatch
 * loop (already running, between chunk MMS sends), a peer's
 * missing-chunk request or our own recovery scan (re-sending /
 * re-asking for the rest), and a chunk MMS already in flight
 * landing after the rows were deleted. Every one of those
 * checks [isCancelled] first.
 *
 * Persisted in filesDir (one `tid|epochMs` line per cancel,
 * pruned after [TTL_MS]) so a process death mid-transfer does
 * not un-cancel it. Best-effort and never throws: a failed
 * write still cancels in memory for this process.
 */
@Singleton
class HdTransferCancelStore internal constructor(
    private val file: File?,
) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        File(context.filesDir, FILE_NAME),
    )

    // tid (lowercase) -> cancel time. Guarded by its own monitor:
    // dispatch, recovery and render threads all read it.
    private val cancelled = mutableMapOf<String, Long>()

    init {
        runCatching {
            file?.takeIf { it.isFile }?.readLines()?.forEach { line ->
                val tid = line.substringBefore('|').trim().lowercase()
                val at = line.substringAfter('|', "").trim().toLongOrNull()
                if (TID_PATTERN.matches(tid) && at != null) {
                    cancelled[tid] = at
                }
            }
            pruneLocked(System.currentTimeMillis())
        }.onFailure { Timber.w(it, "HD cancel tombstones unreadable") }
    }

    /** Records [transferId] as cancelled, durably where possible. */
    fun cancel(transferId: String, now: Long = System.currentTimeMillis()) {
        synchronized(cancelled) {
            cancelled[transferId.lowercase()] = now
            pruneLocked(now)
            persistLocked()
        }
    }

    /** True when [transferId] was cancelled (and not yet pruned). */
    fun isCancelled(transferId: String): Boolean =
        synchronized(cancelled) {
            transferId.lowercase() in cancelled
        }

    private fun pruneLocked(now: Long) {
        cancelled.entries.removeAll { now - it.value > TTL_MS }
    }

    private fun persistLocked() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(
                cancelled.entries.joinToString("\n") { (tid, at) -> "$tid|$at" },
            )
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        }.onFailure { Timber.w(it, "HD cancel tombstones unwritable") }
    }

    companion object {
        private const val FILE_NAME = "hd_cancelled_transfers.txt"

        /** Past the retained-source and receiving-card lifetimes. */
        const val TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

        private val TID_PATTERN = Regex("[0-9a-f]{16,64}")
    }
}
