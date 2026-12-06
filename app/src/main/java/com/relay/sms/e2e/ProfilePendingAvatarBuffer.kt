/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * Avatar-propagation self-heal — completed profile thumbnails
 * whose profile packet has not landed yet (data SMS order is
 * not guaranteed), one per sender, briefly buffered.
 *
 * The ordering rules are the whole point, and both were
 * violated by the inline map this replaces:
 * - a buffered thumbnail is removed ONLY by the packet it
 *   belongs to (same write time + hash) or by expiry — an
 *   older delayed packet arriving while a newer thumbnail
 *   waits must not evict it, or the newer avatar is lost and
 *   the old face stays until some later repair;
 * - a completed thumbnail is buffered ONLY when it is not
 *   superseded: its write time must be at least the stored
 *   record's and at least any already-buffered thumbnail's —
 *   a superseded burst finishing late must never evict the
 *   newer thumbnail waiting for its packet.
 *
 * Bounded ([MAX_PENDING]) and TTL-swept ([TTL_MS]) on every
 * offer/take. Not thread-safe by itself: the handler calls it
 * only under its profile mutex.
 */
internal class ProfilePendingAvatarBuffer {

    /** One completed thumbnail awaiting its profile packet. */
    class Entry(
        val updatedAtMs: Long,
        val hash: String,
        val bytes: ByteArray,
        val receivedAtMs: Long,
    )

    private val pending = mutableMapOf<String, Entry>()

    /**
     * Buffers [entry] for [sender] when it is not superseded
     * by the stored record ([storedUpdatedAtMs], null when no
     * record is stored yet) nor by an already-buffered entry.
     * Returns whether it was buffered.
     */
    fun offer(
        sender: String,
        entry: Entry,
        storedUpdatedAtMs: Long?,
        nowMs: Long,
    ): Boolean {
        sweepExpired(nowMs)
        if (storedUpdatedAtMs != null && entry.updatedAtMs < storedUpdatedAtMs) {
            return false
        }
        val existing = pending[sender]
        if (existing != null && entry.updatedAtMs < existing.updatedAtMs) {
            return false
        }
        if (existing == null && pending.size >= MAX_PENDING) return false
        pending[sender] = entry
        return true
    }

    /**
     * Takes the buffered thumbnail for [sender] when it
     * belongs to the arriving packet ([packetUpdatedAtMs] +
     * [packetHashHex]). A non-matching, unexpired entry stays
     * buffered; an expired entry is removed and never taken.
     */
    fun takeMatching(
        sender: String,
        packetUpdatedAtMs: Long,
        packetHashHex: String?,
        nowMs: Long,
    ): Entry? {
        val entry = pending[sender] ?: return null
        if (nowMs - entry.receivedAtMs > TTL_MS) {
            pending.remove(sender)
            return null
        }
        if (entry.updatedAtMs != packetUpdatedAtMs || entry.hash != packetHashHex) {
            return null
        }
        pending.remove(sender)
        return entry
    }

    /** Drops every expired entry (the offer path's sweep). */
    private fun sweepExpired(nowMs: Long) {
        pending.entries.removeIf { nowMs - it.value.receivedAtMs > TTL_MS }
    }

    internal companion object {
        /** How long a completed thumbnail waits for its profile packet. */
        const val TTL_MS: Long = 10 * 60 * 1000L

        /** Most orphaned thumbnails buffered at once. */
        const val MAX_PENDING: Int = 20
    }
}
