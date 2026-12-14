/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import java.io.File

/**
 * Persisted bound on outgoing group sender-key requests
 * (2026-12-13 app-open pings): a request is a visible `RLY1:`
 * fragment set on a peer who is not in Relay / not default, so
 * it must never repeat just because the process restarted.
 * The old in-memory clock reset on every app open, so an
 * undecryptable group message re-asked on each launch.
 *
 * Two bounds, both over a rolling day: at most one request per
 * (group, sender), and at most [MAX_PER_DAY] requests total —
 * opening the app can never fan out to every Relay contact.
 * State lives in a small file in filesDir (group|sender|ms per
 * line, pruned on write); a null file (unit tests) keeps the
 * same logic in memory only. Fail-closed on a corrupt file:
 * unreadable lines are dropped, never a reason to send more.
 */
class GroupKeyRequestClock(private val file: File?) {

    private val lock = Any()
    private var loaded = false
    private val requests = mutableMapOf<Pair<String, String>, Long>()

    /**
     * Records a request for ([groupId], [sender]) at [now] and
     * returns true when it may go out; false when either bound
     * is already hit (nothing is recorded then).
     */
    fun tryAcquire(groupId: String, sender: String, now: Long): Boolean =
        synchronized(lock) {
            loadLocked()
            pruneLocked(now)
            val last = requests[groupId to sender]
            if (last != null && now - last < INTERVAL_MS) return false
            if (requests.size >= MAX_PER_DAY) return false
            requests[groupId to sender] = now
            persistLocked()
            true
        }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        val lines = runCatching { file?.readLines() }.getOrNull() ?: return
        for (line in lines) {
            val parts = line.split('|')
            val at = if (parts.size == 3) parts[2].toLongOrNull() else null
            if (at != null) requests[parts[0] to parts[1]] = at
        }
    }

    private fun pruneLocked(now: Long) {
        requests.entries.removeAll { now - it.value >= INTERVAL_MS }
    }

    private fun persistLocked() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(
                requests.entries.joinToString("\n") { (key, at) ->
                    "${key.first}|${key.second}|$at"
                },
            )
            tmp.renameTo(target)
        }
    }

    companion object {
        /** One request per (group, sender) per day. */
        const val INTERVAL_MS: Long = 86_400_000L

        /** Hard ceiling on key requests to anyone per day. */
        const val MAX_PER_DAY: Int = 5
    }
}
