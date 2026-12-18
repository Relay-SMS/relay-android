/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persisted clocks for automatic-signal dedupe/backoff
 * (2026-12-17 unlock +8 segments): several automatic senders
 * kept their rate-limit state in memory only, so a process
 * restart — unlock after the OS killed Relay, an app update,
 * a force-stop — re-armed every clock at once and the next
 * resume/thread-open re-sent profile requests, profile
 * announces, chunk-recovery asks and media-key asks that had
 * already gone out minutes earlier. Diagnostics showed the
 * total climbing by a fixed step on every unlock with no
 * thread open. The group sender-key clock was persisted for
 * the same reason on 2026-12-13 ([GroupKeyRequestClock]);
 * this is the shared version for the remaining clocks.
 *
 * One small file in filesDir, `key|atMs|count|stamp` per line,
 * pruned to [RETENTION_MS] on write — except the state-like
 * entries in [STATE_PREFIXES], which are not clocks: the
 * profile stamp last announced to a peer, the stamp a peer
 * last acked, and the profile-request record a complete
 * stored profile is spaced against. Pruning one after a
 * week made the next thread entry re-announce an unchanged
 * profile or re-ask for one already held complete (Kristin
 * 2026-12-17: no announcing unless a recent change), so
 * state entries are exempt and bounded by peer count
 * instead. A null file (hand-built
 * tests) keeps the same logic in memory only. Fail-closed on
 * a corrupt file: unreadable lines are dropped, never a
 * reason to send more — a dropped line only loses that
 * clock's history, it cannot widen any bound. Keys are
 * sanitized of the field separator by the callers' shapes
 * (canonical numbers, hex ids, fixed prefixes); [sanitize]
 * enforces it here too.
 *
 * Singleton: every automatic sender shares the one instance
 * (and the one file), so concurrent writers cannot clobber
 * each other's entries.
 */
@Singleton
class AutomaticSignalClock @Inject constructor(
    @ApplicationContext context: Context?,
) {

    /** Test/hand-built constructor: [file] null = in memory only. */
    internal constructor(file: File?) : this(null as Context?) {
        this.file = file
    }

    private var file: File? =
        context?.let { File(it.filesDir, FILE_NAME) }

    /** One clock entry: last send time, streak count, and a caller stamp. */
    data class Entry(
        val atMs: Long,
        val count: Int = 0,
        val stamp: Long = 0L,
    )

    private val lock = Any()
    private var loaded = false
    private val entries = mutableMapOf<String, Entry>()

    /** The entry for [key], or null when nothing was recorded. */
    fun get(key: String): Entry? = synchronized(lock) {
        loadLocked()
        entries[sanitize(key)]
    }

    /** Records [entry] for [key], replacing any previous entry. */
    fun put(key: String, entry: Entry) {
        synchronized(lock) {
            loadLocked()
            entries[sanitize(key)] = entry
            pruneLocked(entry.atMs)
            persistLocked()
        }
    }

    /** Drops [key]'s entry (the clock's work is done). */
    fun remove(key: String) {
        synchronized(lock) {
            loadLocked()
            if (entries.remove(sanitize(key)) != null) persistLocked()
        }
    }

    /**
     * Records a send for [key] at [now] and returns true when
     * it may go out; false when the previous send is younger
     * than [intervalMs] (nothing is recorded then). The
     * responder-side cap shape: one answer per requester per
     * interval, across process restarts.
     */
    fun tryAcquire(key: String, now: Long, intervalMs: Long): Boolean =
        synchronized(lock) {
            loadLocked()
            val clean = sanitize(key)
            val last = entries[clean]
            if (last != null && now - last.atMs < intervalMs) return false
            entries[clean] = Entry(now)
            pruneLocked(now)
            persistLocked()
            true
        }

    /**
     * Records a send for [key] at [now] and returns true when
     * it may go out; false when the previous send is younger
     * than [intervalMs] or [maxCount] sends already went out
     * (nothing is recorded then). The bounded-responder shape:
     * at most [maxCount] answers per key, spaced by
     * [intervalMs], across process restarts — the chunk
     * re-sender's per-(peer, transfer) budget.
     */
    fun tryClaim(
        key: String,
        now: Long,
        intervalMs: Long,
        maxCount: Int,
    ): Boolean = synchronized(lock) {
        loadLocked()
        val clean = sanitize(key)
        val last = entries[clean]
        if (last != null && last.count >= maxCount) return false
        if (last != null && now - last.atMs < intervalMs) return false
        entries[clean] = Entry(now, count = (last?.count ?: 0) + 1)
        pruneLocked(now)
        persistLocked()
        true
    }

    private fun sanitize(key: String): String =
        key.replace('|', '_').replace('\n', '_')

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        val lines = runCatching { file?.readLines() }.getOrNull() ?: return
        for (line in lines) {
            val parts = line.split('|')
            if (parts.size == 4) {
                val at = parts[1].toLongOrNull()
                val count = parts[2].toIntOrNull()
                val stamp = parts[3].toLongOrNull()
                if (at != null && count != null && stamp != null) {
                    entries[parts[0]] = Entry(at, count, stamp)
                }
            }
        }
    }

    private fun pruneLocked(now: Long) {
        entries.entries.removeAll { entry ->
            STATE_PREFIXES.none { entry.key.startsWith(it) } &&
                now - entry.value.atMs > RETENTION_MS
        }
    }

    private fun persistLocked() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(
                entries.entries.joinToString("\n") { (key, entry) ->
                    "$key|${entry.atMs}|${entry.count}|${entry.stamp}"
                },
            )
            tmp.renameTo(target)
        }
    }

    companion object {
        /** The clock file in filesDir. */
        const val FILE_NAME: String = "automatic-signal-clocks.txt"

        /** Entries older than this are forgotten on write. */
        const val RETENTION_MS: Long = 7L * 24 * 60 * 60 * 1000

        /**
         * Key prefix for the per-peer announced-profile stamp
         * ([com.relay.sms.e2e.ProfileSender.announceIfChanged]).
         * State, not a clock — exempt from [RETENTION_MS]
         * pruning so an unchanged profile is never
         * re-announced just because a week passed.
         */
        const val PROFILE_ANNOUNCE_PREFIX: String = "profile-announce:"

        /** One-rescue-per-incident marker (2026-12-17). */
        const val RESCUE_INCIDENT_PREFIX: String = "rescue-incident:"

        /** Last manual Retry tap, for its cooldown. */
        const val MANUAL_RETRY_PREFIX: String = "manual-retry:"

        /** Rescue-banner dismissal, stamped with the incident time. */
        const val RESCUE_BANNER_DISMISSED_PREFIX: String =
            "rescue-banner-dismissed:"

        /**
         * Key prefixes that are state, not clocks — exempt
         * from [RETENTION_MS] pruning (see the class KDoc):
         * announced profile stamp, acked profile stamp, and
         * the profile-request spacing record (its complete-
         * profile interval is itself a week, so pruning at a
         * week would forget it just as it came due and the
         * next entry would seed instead of asking — or, for
         * the announce stamp, re-announce unchanged).
         */
        val STATE_PREFIXES: List<String> = listOf(
            PROFILE_ANNOUNCE_PREFIX,
            "profile-acked:",
            "profile-req:",
            "rescue-incident:",
            "manual-retry:",
            "rescue-banner-dismissed:",
            "avatar-mms:",
            "profile-pending:",
            "repair-set:",
        )
    }
}
