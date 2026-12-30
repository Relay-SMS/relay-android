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
 * Carrier-blocking backoff (2026-12-11; narrowed 2026-12-15
 * at Kristin's direction): Carrier-safe pauses only Relay's
 * AUTOMATIC traffic — discovery probes, presence, typing,
 * read receipts, profile/avatar, group-key requests, boot
 * pings and automatic missing-chunk requests/re-sends — for
 * [AUTOMATIC_BLOCK_MS] (24 h) after a fresh notice.
 *
 * It does NOT turn off HD photos/videos or other media the
 * user explicitly sends. Kristin's block was triggered by
 * SMS volume and stopped even a plain "hi"; forcing HD off
 * did nothing for that. User-authored text/media therefore
 * remains attemptable (paced as before), while the machine
 * traffic that can keep re-tripping the carrier goes quiet.
 * A fresh notice during a chunk dispatch still stops the
 * remaining automatic continuation of that dispatch.
 *
 * Recovery is evidence-based, not a test text: a delivery
 * report for a user SMS sent after the notice, a user SMS
 * accepted by the radio with no fresh notice for
 * [RECOVERY_GRACE_MS], or the 24-hour cooldown expiring lets
 * [CarrierSafeRecovery] turn Carrier-safe back off by itself.
 *
 * Persisted in filesDir (one `canonical|blockedUntil|level|
 * lastNoticeAt|automaticBlockedUntil|signalOverrideAt|
 * recoveryCandidateAt|recoveredAt` line per address, pruned
 * after [TTL_MS]) so a process death does not un-block an
 * address mid-episode. Instances re-read the file when it
 * changes on disk, so the Hilt singleton and context-built
 * ViewModel instances observe the same state. Best-effort
 * and never throws: a failed write still blocks in memory
 * for this process.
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
        val signalOverrideAt: Long = 0L,
        val recoveryCandidateAt: Long = 0L,
        val recoveredAt: Long = 0L,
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
        // Extension cap (2026-12-29 audit): a notice arriving
        // while an episode is already active does not push the
        // pause past the first notice + 24h. User sends stay
        // allowed during a block, so each refused text could
        // otherwise collect a notice and extend the pause
        // indefinitely. Recovery evidence still ends an
        // episode early; a notice after expiry starts fresh.
        val activeUntil = entries[GLOBAL_KEY]?.automaticBlockedUntil ?: 0L
        val until = if (activeUntil > now) activeUntil else now + AUTOMATIC_BLOCK_MS
        entries[key] = Entry(
            blockedUntil = until,
            level = 1,
            lastNoticeAt = now,
            automaticBlockedUntil = until,
        )
        // Any notice pauses automatic traffic to EVERYONE, not
        // just this destination: the carrier answers each
        // refused attempt under that destination's number, so
        // per-address-only backoff collected one notice per
        // contact while the sender line was flagged. Plain
        // user text and explicitly sent HD/media stay allowed.
        val global = entries[GLOBAL_KEY]
        val globalUntil = maxOf(until, global?.automaticBlockedUntil ?: 0L)
        entries[GLOBAL_KEY] = Entry(
            blockedUntil = globalUntil,
            level = 1,
            lastNoticeAt = now,
            automaticBlockedUntil = globalUntil,
            // A fresh notice invalidates any earlier override
            // or recovery evidence: Carrier-safe is on again.
            signalOverrideAt = 0L,
            recoveryCandidateAt = 0L,
            recoveredAt = 0L,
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

    /**
     * Explicit signal override: when Carrier-safe is already
     * off, presence/typing/read receipts may resume even if a
     * timed automatic pause has not been cleared yet. This is
     * a self-heal for older builds/manual toggles; leaving
     * Carrier-safe normally clears the whole episode through
     * [clearCarrierSafeEpisode]. A fresh notice clears this
     * override in [recordNotice].
     */
    fun allowSignalsAfterExplicitOverride(
        now: Long = System.currentTimeMillis(),
    ): Unit = synchronized(entries) {
        reloadLocked()
        val global = entries[GLOBAL_KEY] ?: return
        if (global.signalOverrideAt >= global.lastNoticeAt &&
            global.signalOverrideAt != 0L
        ) {
            return
        }
        entries[GLOBAL_KEY] = global.copy(signalOverrideAt = now)
        persistLocked()
    }

    /** True while presence/typing/read receipts are carrier-paused. */
    fun isSignalBlocked(now: Long = System.currentTimeMillis()): Boolean =
        signalBlockedUntil(now) > now

    /** Signal pause end (epoch ms), or 0 when signals may go out. */
    fun signalBlockedUntil(now: Long = System.currentTimeMillis()): Long =
        synchronized(entries) {
            reloadLocked()
            val global = entries[GLOBAL_KEY]
            val until = global?.automaticBlockedUntil ?: 0L
            val overridden = global != null &&
                global.signalOverrideAt >= global.lastNoticeAt &&
                global.signalOverrideAt != 0L
            if (overridden) 0L else until.takeIf { it > now } ?: 0L
        }

    /** Latest fresh carrier notice in the current episode, or 0. */
    fun lastNoticeAt(): Long = synchronized(entries) {
        reloadLocked()
        entries[GLOBAL_KEY]?.lastNoticeAt ?: 0L
    }

    /**
     * True when a carrier-blocking notice landed within
     * [windowMs] — recovery evidence does not clear this:
     * Kristin's line texted again the day after a block and
     * a sticker-pack burst re-tripped it (2026-12-15), so a
     * recently flagged line stays bulk-send-sensitive well
     * past the 24-hour automatic-traffic cooldown. Bulk
     * pack sends consult this to warn before dispatch.
     */
    fun hadRecentNotice(
        windowMs: Long = RECENT_NOTICE_WINDOW_MS,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val last = lastNoticeAt()
        return last > 0L && now - last in 0..windowMs
    }

    /**
     * Records that the radio accepted a user-authored SMS
     * after the latest notice. This alone is not proof the
     * carrier delivered it — a blocking notice can follow —
     * so [recoveryDue] also requires [RECOVERY_GRACE_MS]
     * with no fresher notice. No test message is ever sent.
     */
    fun recordUserSmsSentOk(now: Long = System.currentTimeMillis()): Unit =
        synchronized(entries) {
            reloadLocked()
            val global = entries[GLOBAL_KEY] ?: return
            if (global.lastNoticeAt <= global.recoveredAt ||
                now <= global.lastNoticeAt
            ) {
                return
            }
            if (global.recoveryCandidateAt > global.lastNoticeAt) return
            entries[GLOBAL_KEY] = global.copy(recoveryCandidateAt = now)
            persistLocked()
        }

    /**
     * True when Carrier-safe may turn itself off: a delivery
     * report proves a user SMS sent after the notice got
     * through, an accepted user SMS survived the grace
     * period without a fresh notice, or the automatic-traffic
     * cooldown simply expired. Manual Carrier-safe with no
     * carrier episode is never auto-disabled here.
     */
    fun recoveryDue(
        now: Long = System.currentTimeMillis(),
        deliveredMessageAt: Long? = null,
    ): Boolean = synchronized(entries) {
        reloadLocked()
        val global = entries[GLOBAL_KEY] ?: return@synchronized false
        if (global.lastNoticeAt <= global.recoveredAt) {
            return@synchronized false
        }
        val deliveredProof = deliveredMessageAt != null &&
            deliveredMessageAt > global.lastNoticeAt
        val sentOkProof = global.recoveryCandidateAt > global.lastNoticeAt &&
            now - global.recoveryCandidateAt >= RECOVERY_GRACE_MS
        val cooldownExpired = global.automaticBlockedUntil in 1..now
        deliveredProof || sentOkProof || cooldownExpired
    }

    /**
     * Ends the carrier episode: every automatic-traffic pause
     * lifts and later recovery checks stay quiet until a
     * fresh notice. Used both by automatic recovery and by
     * the user deliberately turning Carrier-safe off.
     */
    fun clearCarrierSafeEpisode(
        now: Long = System.currentTimeMillis(),
    ): Unit = synchronized(entries) {
        reloadLocked()
        if (entries.isEmpty()) return
        entries.replaceAll { _, entry ->
            entry.copy(
                blockedUntil = 0L,
                automaticBlockedUntil = 0L,
                signalOverrideAt = 0L,
                recoveryCandidateAt = 0L,
                recoveredAt = now,
            )
        }
        persistLocked()
    }

    /**
     * True while automatic chunk recovery/re-sends to
     * [address] are paused. Explicit user HD/media sends do
     * not consult this gate.
     */
    fun isBlocked(
        address: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean = blockedUntil(address, now) > now

    /** Automatic-traffic blocked-until for [address], or 0. */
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

    /** True while the account-wide automatic pause runs. */
    fun isGloballyBlocked(now: Long = System.currentTimeMillis()): Boolean =
        synchronized(entries) {
            reloadLocked()
            (entries[GLOBAL_KEY]?.blockedUntil ?: 0L) > now
        }

    /**
     * True when ANY of [addresses] is in the automatic
     * pause — used by automatic chunk recovery/re-sends.
     */
    fun anyBlocked(
        addresses: Collection<String>,
        now: Long = System.currentTimeMillis(),
    ): Boolean = addresses.any { isBlocked(it, now) }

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
                if (parts.size in 4..8) {
                    val until = parts[1].toLongOrNull()
                    val level = parts[2].toIntOrNull()
                    val last = parts[3].toLongOrNull()
                    // Older files have no automatic-gate column.
                    val automatic = if (parts.size >= 5) {
                        parts[4].toLongOrNull()
                    } else {
                        0L
                    }
                    val signalOverride = if (parts.size >= 6) {
                        parts[5].toLongOrNull()
                    } else {
                        0L
                    }
                    val recoveryCandidate = if (parts.size >= 7) {
                        parts[6].toLongOrNull()
                    } else {
                        0L
                    }
                    val recovered = if (parts.size == 8) {
                        parts[7].toLongOrNull()
                    } else {
                        0L
                    }
                    val parsed = listOfNotNull(
                        until,
                        level?.toLong(),
                        last,
                        automatic,
                        signalOverride,
                        recoveryCandidate,
                        recovered,
                    )
                    if (parts[0].isNotEmpty() && parsed.size == 7) {
                        fromDisk[parts[0]] = Entry(
                            until!!,
                            level!!,
                            last!!,
                            automatic!!,
                            signalOverride!!,
                            recoveryCandidate!!,
                            recovered!!,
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
                        "${entry.lastNoticeAt}|${entry.automaticBlockedUntil}|" +
                        "${entry.signalOverrideAt}|" +
                        "${entry.recoveryCandidateAt}|${entry.recoveredAt}"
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

        /**
         * Compatibility names for older callers/tests. There
         * is no separate HD pause or escalation any more:
         * every automatic-traffic pause is the same 24 hours.
         */
        const val BASE_BLOCK_MS: Long = AUTOMATIC_BLOCK_MS
        const val MAX_BLOCK_MS: Long = AUTOMATIC_BLOCK_MS
        const val ESCALATION_WINDOW_MS: Long = AUTOMATIC_BLOCK_MS

        /**
         * Quiet period after an accepted user SMS before it
         * counts as recovery evidence. A carrier blocking
         * notice normally follows a refused send promptly;
         * fifteen minutes with no fresh notice is the
         * no-delivery-report fallback.
         */
        const val RECOVERY_GRACE_MS: Long = 15L * 60 * 1000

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

        /**
         * Sticker-pack chunks pace far slower than HD media
         * chunks (2026-12-15): a pack is pure bulk — up to
         * 64 MMS with no user-visible urgency — and a pack burst
         * at HD pacing re-tripped Kristin's carrier block the
         * day after her line recovered. Two seconds apart
         * spreads a 20-message pack over ~40 s; the pack
         * bubble shows progress throughout.
         */
        const val PACK_CHUNK_PACING_MS: Long = 2_000L

        /**
         * How long after a carrier notice a bulk pack send
         * still warns first (see [hadRecentNotice]). Matches
         * the store's own entry TTL.
         */
        const val RECENT_NOTICE_WINDOW_MS: Long = TTL_MS

        // Guards the internal-SMS pacing state below. Chunk
        // pacing state lives in [ChunkMmsGate].
        private val paceLock = Any()

        /**
         * In-flight chunk window (Kristin, 2026-12-15/16):
         * at most [IN_FLIGHT_CHUNK_WINDOW] chunk MMS are
         * handed to Android awaiting its sent result, on top
         * of the [CHUNK_PACING_MS] minimum spacing. The
         * window is DYNAMIC ([ChunkMmsGate]): a slot refills
         * when Android's sentIntent reports that MMS finished
         * (carrier acceptance or failure), not on a static
         * timer — the 2026-12-15 "3 per 3 seconds" slide is
         * gone. A completion that never arrives expires
         * after [IN_FLIGHT_COMPLETION_TIMEOUT_MS] so pacing
         * degrades to a slow timer, never a stall. Chunks
         * already handed off cannot be recalled by cancel,
         * so the small window is what makes cancel actually
         * save carrier volume.
         */
        const val IN_FLIGHT_CHUNK_WINDOW: Int = ChunkMmsGate.WINDOW
        const val IN_FLIGHT_COMPLETION_TIMEOUT_MS: Long =
            ChunkMmsGate.COMPLETION_TIMEOUT_MS

        /**
         * Waits for this chunk's slot: a free in-flight
         * window slot plus the cumulative minimum-spacing
         * slot (see [CHUNK_PACING_MS]). Call immediately
         * before dispatching each chunk MMS, after the
         * cancel/blocked checks, recheck them after the
         * wait, then bind the permit to the dispatched
         * message ids (or release it if not dispatching).
         * The first chunk after an idle stretch goes at
         * once; a chunk that follows another transfer's
         * burst waits its turn instead of stacking a second
         * burst on the first.
         */
        suspend fun paceChunkSend(
            intervalMs: Long = CHUNK_PACING_MS,
            nowMs: () -> Long = System::currentTimeMillis,
        ): ChunkMmsGate.Permit = ChunkMmsGate.acquire(intervalMs, nowMs)

        /** Test-only: internal pacing is process-wide static state. */
        internal fun resetInternalPacingForTest() {
            synchronized(paceLock) {
                nextInternalSlotMs.clear()
                nextGlobalInternalSlotMs = 0L
                lastSignalMs.clear()
            }
        }

        /** Test-only: the pacer is process-wide static state. */
        internal fun resetChunkPacingForTest() {
            ChunkMmsGate.resetForTest()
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
         * transfers and senders in this process. Slowed
         * 2026-12-15 (150 ms + 60 ms jitter read as a machine
         * burst and Kristin's line was re-blocked the day it
         * recovered): fragments now leave 600-1000 ms apart,
         * nearer a person's texting rhythm. A compact media
         * key is 2 fragments, so a sticker's key adds under a
         * second before its MMS; a 10-chunk video's key
         * fragments spread over ~30 s instead
         * of leaving in one instant burst; the chunk MMS
         * pacing above already spaces the media itself.
         *
         * User text is NEVER delayed by this: [noteUserSend]
         * only records the send so internal traffic yields
         * after it (user traffic has priority; internal
         * traffic queues behind it, never the reverse).
         *
         * Per-peer AND global INTERNAL rate limiter at the
         * fragment-dispatch seam (global slot added
         * 2026-12-29): plain SMS and data-SMS signals keep
         * their own throttles; deferrable automatic kinds
         * additionally draw from the persisted budget at
         * the E2eDataSmsSender choke point.
         */
        const val INTERNAL_PACING_MS: Long = 600L

        /** Random extra spacing so internal sends are not metronome-regular. */
        const val INTERNAL_JITTER_MS: Long = 400L

        // Next free internal-send slot per canonical peer
        // address. Guarded by [paceLock] like the chunk slot.
        private val nextInternalSlotMs = mutableMapOf<String, Long>()

        // Next free GLOBAL internal-send slot (2026-12-29
        // carrier audit): per-peer pacing alone let parallel
        // peers each sustain 60-100 encoded fragments/minute,
        // so aggregate rate scaled with peer count. Every
        // paced internal fragment also reserves this slot,
        // capping the account-wide fragment rate.
        private var nextGlobalInternalSlotMs = 0L

        /** Global internal-fragment spacing across all peers. */
        const val GLOBAL_INTERNAL_PACING_MS: Long = 500L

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
                val slot = maxOf(
                    nowMs,
                    nextInternalSlotMs[key] ?: 0L,
                    nextGlobalInternalSlotMs,
                )
                nextInternalSlotMs[key] = slot + INTERNAL_PACING_MS +
                    kotlin.random.Random.nextLong(INTERNAL_JITTER_MS + 1)
                nextGlobalInternalSlotMs = slot + GLOBAL_INTERNAL_PACING_MS +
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
                // Internal traffic yields after a user send
                // globally too, not just to the same peer.
                if (until > nextGlobalInternalSlotMs) {
                    nextGlobalInternalSlotMs = until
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
