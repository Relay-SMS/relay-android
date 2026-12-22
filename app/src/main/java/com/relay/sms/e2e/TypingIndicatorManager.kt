/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 62 — typing indicators (Relay-to-Relay, data SMS): the
 * receive-side store. One set of conversation ids with a live
 * "peer is typing" indicator, fed by the handshake handler's
 * typing branch ([E2eHandshakeHandler]) and read by the thread
 * (the animated bubble above the composer) and the conversation
 * list (the preview row becomes the 3 dots).
 *
 * Expiry is the safety net: every START arms a job that clears
 * the id [TypingIndicatorPolicy.EXPIRY_MS] later unless a newer
 * heartbeat re-armed it first, so a lost STOP — or a peer whose
 * app died mid-typing — can never leave a stuck indicator. A
 * STOP clears immediately.
 *
 * Round 72 — sending-only gating: the toggle no longer gates
 * the receive side. Turning typing indicators OFF stops THIS
 * phone sending its own START / STOP (the send gate lives in
 * the thread ViewModel), but incoming packets still land here,
 * so the thread keeps showing the peer typing — the same
 * sending-only rule read receipts already follow. The manager
 * no longer reads settings at all.
 *
 * Round 65 — groups: the store is keyed by (conversation,
 * sender), not by conversation alone, so a group can hold
 * several typists at once and each expires on their own clock.
 * [typingSenders] carries the live sender addresses per group
 * conversation (canonical — the same number in +1 / no-+1 form
 * is one sender), so the thread can name WHO is typing. The
 * 1:1 path keeps its single slot (sender key `""`): the
 * conversation set is derived from the same store, so the list
 * and the 1:1 bubble see groups and 1:1s through one flow.
 * Client mode never reaches this — the data-SMS gate drops the
 * packet before the handler on a linked device.
 */
@Singleton
class TypingIndicatorManager @Inject constructor(
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val lock = Any()
    private val _typingConversationIds = MutableStateFlow<Set<Long>>(emptySet())
    val typingConversationIds: StateFlow<Set<Long>> = _typingConversationIds.asStateFlow()

    /**
     * Round 65 — the live typing senders per conversation:
     * conversation id → the canonical addresses currently
     * typing there (groups only — a 1:1 conversation never
     * appears here, its single sender is the peer). Read by the
     * thread to name WHO is typing in a group.
     */
    private val _typingSenders = MutableStateFlow<Map<Long, Set<String>>>(emptyMap())
    val typingSenders: StateFlow<Map<Long, Set<String>>> = _typingSenders.asStateFlow()

    /** Last START seen per (conversation, sender). Guarded by [lock]. */
    private val lastSeenMs = mutableMapOf<Pair<Long, String>, Long>()

    /** The expiry job per (conversation, sender). Guarded by [lock]. */
    private val expiryJobs = mutableMapOf<Pair<Long, String>, Job>()

    /**
     * Records a typing packet for [conversationId]: START adds the
     * id (and re-arms its expiry), STOP removes it at once.
     * Never gated on the toggle (round 72): the toggle controls
     * whether THIS phone sends typing, not whether it shows the
     * peer's. No longer suspend: nothing here reads settings.
     */
    fun onTypingReceived(
        conversationId: Long,
        typing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        record(conversationId, senderKey = "", typing, nowMs)
    }

    /**
     * Round 65 — records a group typing packet for
     * [conversationId] from [senderAddress] (the data-SMS origin
     * address): START adds that sender to the conversation's
     * typing set (and re-arms their expiry), STOP removes that
     * sender — the conversation stays typing while any sender
     * remains. The address is canonicalised, so the same number
     * in +1 / no-+1 form is one sender. Never gated on the
     * toggle, like the 1:1 path.
     */
    fun onGroupTypingReceived(
        conversationId: Long,
        senderAddress: String,
        typing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        record(conversationId, senderKey = senderAddress.canonicalPhone(), typing, nowMs)
    }

    /**
     * A message from the sender arrived: their typing episode
     * is over (senders no longer send STOP on send, Kristin
     * 2026-12-22 — the message itself clears it, expiry is
     * only the safety net). Clears both the 1:1 slot and the
     * group sender slot for [senderAddress] when known.
     */
    fun onMessageReceived(
        conversationId: Long,
        senderAddress: String? = null,
    ) {
        clear(conversationId, senderKey = "")
        if (senderAddress != null) {
            clear(conversationId, senderAddress.canonicalPhone())
        }
    }

    /** For tests: whether [conversationId] currently shows as typing. */
    fun isTyping(conversationId: Long): Boolean = _typingConversationIds.value.contains(conversationId)

    /** For tests: the canonical addresses typing in [conversationId] right now. */
    fun typingSendersFor(conversationId: Long): Set<String> =
        _typingSenders.value[conversationId] ?: emptySet()

    private fun record(
        conversationId: Long,
        senderKey: String,
        typing: Boolean,
        nowMs: Long,
    ) {
        if (typing) {
            synchronized(lock) {
                lastSeenMs[conversationId to senderKey] = nowMs
                recomputeLocked()
            }
            armExpiry(conversationId, senderKey, nowMs)
        } else {
            clear(conversationId, senderKey)
        }
    }

    /**
     * Recomputes both exposed flows from the live keys. Callers
     * hold [lock]: the conversation set is every id with a live
     * sender, and the senders map is the group senders only
     * (the 1:1 slot, key `""`, never appears there).
     */
    private fun recomputeLocked() {
        _typingConversationIds.value = lastSeenMs.keys.map { it.first }.toSet()
        _typingSenders.value = lastSeenMs.keys
            .filter { it.second.isNotEmpty() }
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.toSet() }
    }

    private fun armExpiry(conversationId: Long, senderKey: String, seenAtMs: Long) {
        // The remove, the launch and the put are one atomic step
        // under the lock: a STOP landing between the remove and
        // the put would otherwise leave this job in the map with
        // nothing to cancel it (its body would no-op on the
        // missing timestamp, but the stale entry would linger).
        // The launch itself never runs the body synchronously (it
        // suspends at the delay first), so holding the lock across
        // it cannot deadlock.
        val key = conversationId to senderKey
        synchronized(lock) {
            expiryJobs.remove(key)?.cancel()
            expiryJobs[key] = appScope.launch {
                delay(TypingIndicatorPolicy.EXPIRY_MS)
                // Clear only if nothing newer arrived while we slept:
                // the check and the removal are one atomic step under
                // the lock, so a heartbeat landing between them cannot
                // be cleared by this (now stale) job — the newer
                // heartbeat's own job owns the clear from then on.
                // The job entry is removed either way, so a STOP
                // that landed between the START and this launch
                // leaves no stale entry behind.
                synchronized(lock) {
                    expiryJobs.remove(key)
                    if (lastSeenMs[key] == seenAtMs) {
                        lastSeenMs.remove(key)
                        recomputeLocked()
                    }
                }
            }
        }
    }

    private fun clear(conversationId: Long, senderKey: String) {
        val key = conversationId to senderKey
        synchronized(lock) {
            expiryJobs.remove(key)?.cancel()
            lastSeenMs.remove(key)
            recomputeLocked()
        }
    }
}
