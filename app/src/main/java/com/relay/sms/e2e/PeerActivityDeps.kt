/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.repository.ConversationRepository
import javax.inject.Inject

/**
 * Round 67 — the peer-activity dependencies (typing + presence):
 * the receive-side typing store, the 1:1 conversation lookup the
 * typing and presence branches resolve through, the sink that
 * forwards peer typing to linked devices, the receive-side
 * presence store, and (round 69) the sink that forwards peer
 * presence to linked devices. Grouped so [E2eHandshakeHandler]'s constructor
 * stays under Detekt's LongParameterList threshold (the presence
 * manager pushed it to 20).
 *
 * All nullable, same precedent as the handler's other optional
 * seams: Hilt provides the real stores; a hand-constructed handler
 * in a test passes null (or a built deps) and the signals drop the
 * same way typing does — presence and typing are best-effort.
 *
 * NOTE: the parameters have NO defaults on purpose. An @Inject
 * constructor whose parameters ALL have defaults makes Kotlin
 * generate a second, parameterless @Inject constructor, and
 * Dagger allows exactly one injected constructor per type (CI:
 * "may only contain one injected constructor"). Callers that want
 * an empty deps pass explicit nulls.
 */
class PeerActivityDeps @Inject constructor(
    val typingManager: TypingIndicatorManager?,
    val conversationRepo: ConversationRepository?,
    val typingSyncSink: TypingSyncSink?,
    val presenceManager: PresenceManager?,
    val presenceSyncSink: PresenceSyncSink?,
    // Chunked transfers notify once on completion; grouped here
    // so E2eReceiveManager stays under the parameter threshold.
    val chunkGate: com.relay.sms.system.notifications.ChunkNotificationGate? = null,
    // Profile self-heal on inbound establishment, grouped
    // here for the same parameter-threshold reason.
    val profileSender: ProfileSender? = null,
)
