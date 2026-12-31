/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.e2e.E2eNoticeStore
import com.relay.sms.e2e.E2ePeerRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Leaves the "couldn't establish a direct connection"
 * pill in the 1:1 thread after a bounded direct attempt
 * made for media (or on thread open) actually ran and
 * failed. Never called for a suppressed attempt (cooldown,
 * backoff, carrier-safe, blocked, client mode, incapable
 * peer): no attempt was made, so there is nothing to
 * report, and the media simply went by MMS. The store
 * dedupes per conversation over its window, so a chunked
 * transfer's later chunks and thread re-opens inside the
 * failure cooldown leave one pill.
 */
@Singleton
class DirectMediaNoticeRecorder @Inject constructor(
    private val conversations: ConversationRepository,
    private val notices: E2eNoticeStore,
    private val peers: E2ePeerRepository,
) {
    suspend fun recordAttemptFailed(address: String) {
        runCatching {
            // Only a peer that declared direct media gets
            // the pill: a thread-open extras attempt to an
            // older build failing is not a media failure.
            if (!peers.laterCapabilityFlags(address).directMediaCapable) {
                return
            }
            val conversationId =
                conversations.findOneToOneConversationId(address) ?: return
            notices.recordDirectConnectFailed(conversationId)
        }.onFailure {
            Timber.w(it, "Direct media: failure notice not recorded")
        }
    }
}
