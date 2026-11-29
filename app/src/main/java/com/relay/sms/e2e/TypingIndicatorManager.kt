/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.di.ApplicationScope
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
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
 * STOP clears immediately. The toggle gates the display here:
 * when typing indicators are OFF, incoming packets are dropped
 * before they reach the set, so both UIs simply see nothing —
 * and a peer still typing when the user turns the toggle back ON
 * reappears at their next heartbeat (at most 5 s later).
 *
 * 1:1 only: the frame carries no group id, so the handler only
 * ever hands this a 1:1 conversation id. Client mode never
 * reaches this — the data-SMS gate drops the packet before the
 * handler on a linked device.
 */
@Singleton
class TypingIndicatorManager @Inject constructor(
    private val settings: AppSettingsSource,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val lock = Any()
    private val _typingConversationIds = MutableStateFlow<Set<Long>>(emptySet())
    val typingConversationIds: StateFlow<Set<Long>> = _typingConversationIds.asStateFlow()

    /** Last START seen per conversation. Guarded by [lock]. */
    private val lastSeenMs = mutableMapOf<Long, Long>()

    /** The expiry job per conversation. Guarded by [lock]. */
    private val expiryJobs = mutableMapOf<Long, Job>()

    /**
     * Records a typing packet for [conversationId]: START adds the
     * id (and re-arms its expiry), STOP removes it at once. A
     * no-op when the toggle is off. Suspends only to read the
     * toggle from the store ([AppSettingsSource.hydratedOrNull] —
     * a receiver can wake on a cold process, where `state.value`
     * would still hold the defaults); the read is free when the
     * process is already hydrated.
     */
    suspend fun onTypingReceived(
        conversationId: Long,
        typing: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (!typingIndicatorsEnabled()) return
        if (typing) {
            synchronized(lock) {
                lastSeenMs[conversationId] = nowMs
                _typingConversationIds.value += conversationId
            }
            armExpiry(conversationId, nowMs)
        } else {
            clear(conversationId)
        }
    }

    /** For tests: whether [conversationId] currently shows as typing. */
    fun isTyping(conversationId: Long): Boolean = _typingConversationIds.value.contains(conversationId)

    private suspend fun typingIndicatorsEnabled(): Boolean =
        (settings.hydratedOrNull() ?: AppSettings()).encryption.typingIndicators

    private fun armExpiry(conversationId: Long, seenAtMs: Long) {
        // The remove, the launch and the put are one atomic step
        // under the lock: a STOP landing between the remove and
        // the put would otherwise leave this job in the map with
        // nothing to cancel it (its body would no-op on the
        // missing timestamp, but the stale entry would linger).
        // The launch itself never runs the body synchronously (it
        // suspends at the delay first), so holding the lock across
        // it cannot deadlock.
        synchronized(lock) {
            expiryJobs.remove(conversationId)?.cancel()
            expiryJobs[conversationId] = appScope.launch {
                delay(TypingIndicatorPolicy.EXPIRY_MS)
                // Clear only if nothing newer arrived while we slept:
                // the check and the removal are one atomic step under
                // the lock, so a heartbeat landing between them cannot
                // be cleared by this (now stale) job — the newer
                // heartbeat's own job owns the clear from then on.
                val shouldClear = synchronized(lock) {
                    if (lastSeenMs[conversationId] == seenAtMs) {
                        expiryJobs.remove(conversationId)
                        lastSeenMs.remove(conversationId)
                        true
                    } else {
                        false
                    }
                }
                if (shouldClear) {
                    _typingConversationIds.value -= conversationId
                }
            }
        }
    }

    private fun clear(conversationId: Long) {
        synchronized(lock) {
            expiryJobs.remove(conversationId)?.cancel()
            lastSeenMs.remove(conversationId)
            _typingConversationIds.value -= conversationId
        }
    }
}
