/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.carrier

import android.content.Context
import com.relay.sms.core.ext.canonicalPhone
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Carrier-blocking backoff (2026-12-11), with two separate
 * gates because the traffic is not equally necessary:
 *
 * 1. Automatic nonessential traffic — discovery probes,
 *    presence, typing, avatars/profile, read receipts and boot
 *    pings — pauses account-wide for [AUTOMATIC_BLOCK_MS]
 *    (24 h) after a fresh notice. A carrier flag can take
 *    about a day to clear, and none of this traffic is worth
 *    re-tripping it. Plain user text is never gated here.
 * 2. HD/media sends (chunk dispatch, sticker/pack chunks and
 *    missing-chunk re-sends) pause for at least
 *    [BASE_BLOCK_MS] (24 h — Kristin 2026-12-12: a carrier
 *    block can last over 24 h, maybe 48; there is no
 *    30-minute HD retry, it only re-trips the block). A fresh
 *    notice inside the episode extends the pause from that
 *    notice; a new episode within [ESCALATION_WINDOW_MS] of
 *    the previous one ending escalates to [MAX_BLOCK_MS]
 *    (48 h). No pointless manual retry while the pause runs:
 *    the gate refuses HD/media until it lifts.
 *
 * Persisted in filesDir (one `canonical|blockedUntil|level|
 * lastNoticeAt|automaticBlockedUntil` line per address, pruned
 * after [TTL_MS]) so a
 * process death does not un-block an address mid-episode.
 * Instances re-read the file when it changes on disk, so the
 * Hilt singleton (receiver, re-sender, probe manager) and the
 * context-built instances in ViewModels (whose constructors are
 * at the Detekt parameter limit) observe the same state.
 * Best-effort and never throws: a failed write still blocks in
 * memory for this process.
 */
@Singleton
class CarrierBlockStore internal constructor(
    private val file: File?,
) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        File(context.filesDir, FILE_NAME),
    )

    private data class Entry(
        val blockedUntil: Long,
        val level: Int,
        val lastNoticeAt: Long,
        val automaticBlockedUntil: Long = 0L,
    )

    // Canonical address -> backoff entry. Guarded by its own
    // monitor: receiver, dispatch and probe threads all read it.
    private val entries = mutableMapOf<String, Entry>()
    private var loadedMtime = Long.MIN_VALUE

    init {
        synchronized(entries) { reloadLocked(force = true) }
    }

    /**
     * Records one carrier-blocking notice for [address] and
     * returns the blocked-until time (epoch ms). See the class
     * KDoc for the refresh-vs-escalate rule.
     */
    fun recordNotice(
        address: String,
        now: Long = System.currentTimeMillis(),
    ): Long = synchronized(entries) {
        reloadLocked()
        val key = address.canonicalPhone()
        val existing = entries[key]
        val level = when {
            existing == null -> 1
            // Same episode (still blocked): refresh, no escalation.
            existing.blockedUntil > now -> existing.level
            // New episode soon after the last one ended: escalate.
            now - existing.blockedUntil <= ESCALATION_WINDOW_MS ->
                (existing.level + 1).coerceAtMost(MAX_LEVEL)
            // A quiet stretch resets to the base pause.
            else -> 1
        }
        val until = now + blockDurationMs(level)
        entries[key] = Entry(blockedUntil = until, level = level, lastNoticeAt = now)
        // Any notice pauses sending to EVERYONE, not just
        // this destination: the carrier answers each refused
        // attempt under that destination's number, and a
        // notice in a dormant thread (2026-12-11, last
        // message Dec 5) proved automatic traffic — the
        // auto-probe sweep checks contacts active within 30
        // days — collects one notice per contact while the
        // sender line is flagged. Per-address-only backoff
        // therefore kept feeding the block. The HD gate keeps
        // the shorter escalating window above; automatic
        // nonessential traffic gets its own flat 24 h gate.
        // Plain user text stays allowed throughout.
        val global = entries[GLOBAL_KEY]
        entries[GLOBAL_KEY] = Entry(
            blockedUntil = maxOf(until, global?.blockedUntil ?: 0L),
            level = maxOf(level, global?.level ?: 1),
            lastNoticeAt = now,
            automaticBlockedUntil = maxOf(
                now + AUTOMATIC_BLOCK_MS,
                global?.automaticBlockedUntil ?: 0L,
            ),
        )
        pruneLocked(now)
        persistLocked()
        until
    }

    /**
     * True while automatic nonessential traffic is paused
     * account-wide (24 h after the latest fresh notice).
     * Deliberately takes no address: probes, presence,
     * typing, profile/avatar, read receipts and boot pings
     * must not collect one notice per contact.
     */
    fun isAutomaticBlocked(now: Long = System.currentTimeMillis()): Boolean =
        automaticBlockedUntil(now) > now

    /** Automatic-traffic pause end (epoch ms), or 0 when not paused. */
    fun automaticBlockedUntil(now: Long = System.currentTimeMillis()): Long =
        synchronized(entries) {
            reloadLocked()
            (entries[GLOBAL_KEY]?.automaticBlockedUntil ?: 0L)
                .takeIf { it > now } ?: 0L
        }

    /** True while [address] is inside the HD/large-send backoff. */
    fun isBlocked(
        address: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = blockedUntil(address, now) > now

    /** HD/large-send blocked-until for [address], or 0 when not blocked. */
    fun blockedUntil(
        address: String,
        now: Long = System.currentTimeMillis(),
    ): Long = synchronized(entries) {
        reloadLocked()
        maxOf(
            entries[address.canonicalPhone()]?.blockedUntil ?: 0L,
            entries[GLOBAL_KEY]?.blockedUntil ?: 0L,
        ).takeIf { it > now } ?: 0L
    }

    /**
     * True when ANY of [addresses] is carrier-blocked — the
     * chunk-dispatch gate: a group transfer to one blocked
     * member pauses whole rather than bursting at the carrier
     * that just refused.
     */
    /** True while the account-wide HD/large-send pause runs. */
    fun isGloballyBlocked(now: Long = System.currentTimeMillis()): Boolean =
        synchronized(entries) {
            reloadLocked()
            (entries[GLOBAL_KEY]?.blockedUntil ?: 0L) > now
        }

    fun anyBlocked(
        addresses: Collection<String>,
        now: Long = System.currentTimeMillis(),
    ): Boolean = addresses.any { isBlocked(it, now) }

    private fun blockDurationMs(level: Int): Long =
        (BASE_BLOCK_MS shl (level - 1)).coerceAtMost(MAX_BLOCK_MS)

    private fun pruneLocked(now: Long) {
        entries.entries.removeAll { now - it.value.lastNoticeAt > TTL_MS }
    }

    /**
     * Re-reads the file when another instance wrote it (mtime
     * moved). In-memory entries the file does not know about —
     * a failed persist — survive the reload.
     */
    private fun reloadLocked(force: Boolean = false) {
        val target = file ?: return
        runCatching {
            if (!target.isFile) return
            val mtime = target.lastModified()
            if (!force && mtime == loadedMtime) return
            val fromDisk = mutableMapOf<String, Entry>()
            target.readLines().forEach { line ->
                val parts = line.split('|')
                if (parts.size == 4 || parts.size == 5) {
                    val until = parts[1].toLongOrNull()
                    val level = parts[2].toIntOrNull()
                    val last = parts[3].toLongOrNull()
                    // Older files have no automatic-gate column.
                    val automatic = if (parts.size == 5) {
                        parts[4].toLongOrNull()
                    } else {
                        0L
                    }
                    val parsed = listOfNotNull(
                        until,
                        level?.toLong(),
                        last,
                        automatic,
                    )
                    if (parts[0].isNotEmpty() && parsed.size == 4) {
                        fromDisk[parts[0]] = Entry(
                            until!!,
                            level!!,
                            last!!,
                            automatic!!,
                        )
                    }
                }
            }
            // Disk wins per address (it is the shared state);
            // memory-only entries stay.
            entries.putAll(fromDisk)
            loadedMtime = mtime
        }.onFailure { Timber.w(it, "Carrier-block backoff unreadable") }
    }

    private fun persistLocked() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(
                entries.entries.joinToString("\n") { (address, entry) ->
                    "$address|${entry.blockedUntil}|${entry.level}|" +
                        "${entry.lastNoticeAt}|${entry.automaticBlockedUntil}"
                },
            )
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
            loadedMtime = target.lastModified()
        }.onFailure { Timber.w(it, "Carrier-block backoff unwritable") }
    }

    companion object {
        private const val FILE_NAME = "carrier_blocked_addresses.txt"

        /** Persisted key for the account-wide pause; never a phone number. */
        private const val GLOBAL_KEY = "*"

        /** Flat account-wide pause for automatic nonessential traffic. */
        const val AUTOMATIC_BLOCK_MS: Long = 24L * 60 * 60 * 1000

        /** First-episode HD/media pause after a notice: 24 h. */
        const val BASE_BLOCK_MS: Long = 24L * 60 * 60 * 1000

        /** HD escalation cap: never pause longer than this per episode. */
        const val MAX_BLOCK_MS: Long = 48L * 60 * 60 * 1000

        private const val MAX_LEVEL = 2

        /** A new episode this soon after the last one escalates. */
        const val ESCALATION_WINDOW_MS: Long = 24L * 60 * 60 * 1000

        /** Entries older than this are forgotten entirely. */
        const val TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

        /**
         * Inter-chunk pacing for chunk MMS dispatch: the burst
         * itself is what trips carrier blocking. The volume
         * that tripped it on device was NOT one huge transfer:
         * repeated send/delete cycles of small (~2 MB, ~10
         * chunk) videos — each cycle ~10 chunk MMS plus a
         * media-key SMS per chunk, presence/typing/read
         * packets and a delete mutation — accumulate against
         * a carrier threshold nobody publishes. Pacing is
         * therefore CUMULATIVE across transfers ([paceChunkSend]
         * reserves slots process-wide), not just within one:
         * back-to-back small sends share one rate window.
         * Tradeoff, accepted and proportionate: a 10-chunk
         * video dispatches ~2.7 s slower, a 64-chunk video
         * ~19 s slower; the sending card shows progress
         * throughout, and a carrier block costs far more.
         */
        const val CHUNK_PACING_MS: Long = 300L

        // Next free chunk-send slot (epoch ms), shared by
        // every dispatch loop in the process — media, sticker,
        // pack, re-sends — so the rate window is cumulative
        // across transfers, not per transfer. Guarded by
        // [paceLock]; reservation is atomic, the wait itself
        // is a cancellable delay outside the lock.
        private val paceLock = Any()
        private var nextChunkSlotMs = 0L

        /**
         * Waits for this chunk's slot in the cumulative rate
         * window (see [CHUNK_PACING_MS]). Call immediately
         * before dispatching each chunk MMS, after the
         * cancel/blocked checks. The first chunk after an
         * idle stretch goes at once; a chunk that follows
         * another transfer's burst waits its turn instead of
         * stacking a second burst on the first.
         */
        suspend fun paceChunkSend(nowMs: Long = System.currentTimeMillis()) {
            val waitMs = synchronized(paceLock) {
                val slot = maxOf(nowMs, nextChunkSlotMs)
                nextChunkSlotMs = slot + CHUNK_PACING_MS
                slot - nowMs
            }
            if (waitMs > 0) kotlinx.coroutines.delay(waitMs)
        }

        /**
         * Per-peer internal-SMS pacing (2026-12-11, second
         * look): chunk MMS were only half the burst. Every
         * chunk also carries a media-key message — 4 RLY1 SMS
         * fragments — and the other app's thread showed those
         * 4-fragment key sets back to back with no gaps, plus
         * 2-fragment delete mutations, for two hours. Carriers
         * flag the RATE and the machine-regular pattern, not
         * any single message. Internal fragment dispatch
         * (media keys, mutations, key/chunk requests,
         * sender-key distributions) therefore reserves a
         * per-peer slot [INTERNAL_PACING_MS] apart with up to
         * [INTERNAL_JITTER_MS] of jitter, cumulative across
         * transfers and senders in this process. A 10-chunk
         * video's 40 key fragments spread over ~6 s instead
         * of leaving in one instant burst; the chunk MMS
         * pacing above already spaces the media itself.
         *
         * User text is NEVER delayed by this: [noteUserSend]
         * only records the send so internal traffic yields
         * after it (user traffic has priority; internal
         * traffic queues behind it, never the reverse).
         *
         * This is a per-peer INTERNAL rate limiter at the
         * fragment-dispatch seam, not a global SMS+MMS
         * limiter: plain SMS, handshake/probe texts, profile
         * and avatar packets and data-SMS signals keep their
         * own existing throttles (see the round report for
         * the global design and its seams).
         */
        const val INTERNAL_PACING_MS: Long = 150L

        /** Random extra spacing so internal sends are not metronome-regular. */
        const val INTERNAL_JITTER_MS: Long = 60L

        // Next free internal-send slot per canonical peer
        // address. Guarded by [paceLock] like the chunk slot.
        private val nextInternalSlotMs = mutableMapOf<String, Long>()

        // Last signal send per "address|kind", for the
        // coalescing window in [tryAcquireSignal].
        private val lastSignalMs = mutableMapOf<String, Long>()

        /**
         * Waits for this internal fragment's per-peer slot.
         * Call immediately before dispatching each internal
         * SMS fragment (media key, mutation, request). The
         * first fragment after an idle stretch goes at once.
         */
        suspend fun paceInternalSend(
            address: String,
            nowMs: Long = System.currentTimeMillis(),
        ) {
            val waitMs = synchronized(paceLock) {
                val key = address.canonicalPhone()
                val slot = maxOf(nowMs, nextInternalSlotMs[key] ?: 0L)
                nextInternalSlotMs[key] = slot + INTERNAL_PACING_MS +
                    kotlin.random.Random.nextLong(INTERNAL_JITTER_MS + 1)
                slot - nowMs
            }
            if (waitMs > 0) kotlinx.coroutines.delay(waitMs)
        }

        /**
         * Records a user-authored send to [address] WITHOUT
         * delaying it: internal traffic to the same peer
         * yields for one pacing interval after it, so a text
         * the user just sent is never followed instantly by
         * a machine burst.
         */
        fun noteUserSend(address: String, nowMs: Long = System.currentTimeMillis()) {
            synchronized(paceLock) {
                val key = address.canonicalPhone()
                val until = nowMs + INTERNAL_PACING_MS
                if (until > (nextInternalSlotMs[key] ?: 0L)) {
                    nextInternalSlotMs[key] = until
                }
            }
        }

        /**
         * Coalescing window for replaceable signals (typing,
         * read receipts): true when this (peer, kind) may
         * send now, false when one went out inside
         * [windowMs] and this one should be dropped — the
         * next heartbeat/state change re-sends the current
         * state, and both kinds expire on the receiver
         * anyway. Presence is deliberately NOT coalesced
         * this way (its STOP must not be dropped).
         */
        fun tryAcquireSignal(
            address: String,
            kind: String,
            windowMs: Long,
            nowMs: Long = System.currentTimeMillis(),
        ): Boolean = synchronized(paceLock) {
            val key = "${address.canonicalPhone()}|$kind"
            val last = lastSignalMs[key] ?: 0L
            if (nowMs - last < windowMs) {
                false
            } else {
                lastSignalMs[key] = nowMs
                true
            }
        }
    }
}
