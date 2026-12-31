/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.e2e.E2eNoticeStore
import com.relay.sms.e2e.E2ePeerRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Leaves the direct-failure pill in the 1:1 thread:
 * the no-internet pill when this phone had no path to
 * try, the peer-offline pill when a bounded attempt
 * (thread open, manual Retry, or media) actually ran
 * and the peer never answered, and the media variants
 * once a media send's MMS fallback is decided. Kind
 * selection and the honest-detection rule live in
 * [DirectFailureNoticePolicy].
 *
 * Never called for a suppressed attempt (cooldown,
 * backoff, carrier-safe, blocked, client mode,
 * incapable peer, direct disabled): no attempt was
 * made, so there is nothing to report. The one
 * exception is the no-path preflight, which is itself
 * the reportable fact — and it spends no setup SMS.
 * The store dedupes per kind over its window, so a
 * chunked transfer's later chunks and thread re-opens
 * inside the failure cooldown leave one pill.
 *
 * The pill is a local notice row: it spends no
 * SMS/MMS, is never sent to the peer, and syncs to
 * the user's linked tablet/desktop with the rest of
 * the notice set.
 */
@Singleton
class DirectMediaNoticeRecorder @Inject constructor(
    private val conversations: ConversationRepository,
    private val notices: E2eNoticeStore,
    private val peers: E2ePeerRepository,
) {
    /**
     * Records the pill for [kind] if this peer may have
     * one (encrypted 1:1, declared capability for the
     * attempt that failed). Returns true when recorded.
     */
    suspend fun recordFailure(address: String, kind: E2eNoticeKind): Boolean =
        runCatching {
            val flags = peers.laterCapabilityFlags(address)
            val mayRecord = DirectFailureNoticePolicy.mayRecord(
                kind = kind,
                peerEncrypted =
                peers.state(address) == E2ePeerState.ENCRYPTED,
                webrtcExtrasCapable = flags.webrtcExtrasCapable,
                directMediaCapable = flags.directMediaCapable,
            )
            if (!mayRecord) return false
            val conversationId =
                conversations.findOneToOneConversationId(address)
                    ?: return false
            notices.recordDirectFailure(conversationId, kind)
        }.onFailure {
            Timber.w(it, "Direct failure notice not recorded")
        }.getOrDefault(false)
}
