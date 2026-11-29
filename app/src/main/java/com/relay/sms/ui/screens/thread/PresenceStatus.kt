/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

/**
 * Round 67 — last active / presence: the thread-header status,
 * resolved from the ViewModel's [ThreadViewModel.PeerPresence].
 * `null` means "no presence to show" — the header keeps the
 * phone number. The text is the same size as the number
 * (12sp, the header subtitle style); the dot is a solid 8dp
 * circle, green while the peer is active, grey once they were
 * last seen.
 *
 * The text ages live: while a "Last seen …" status is shown, a
 * 60 s ticker re-resolves the bucket ([PresencePolicy
 * .lastSeenBucket]), so "Last seen just now" becomes "Last seen
 * 5 mins ago" without waiting for a new message or a new packet.
 * The ticker only runs for a last-seen status — "Active now"
 * flips off on its own when the store's active set expires.
 *
 * Its own file so Detekt's MatchingDeclarationName is satisfied
 * (the file is named for the single public top-level declaration;
 * the composables live in [ThreadPresenceSubtitle.kt]).
 */
data class PresenceStatus(
    /** The status text ("Active now" / "Last seen …"). */
    val text: String,
    /** True for "Active now" (green dot + text), false for last-seen (grey). */
    val active: Boolean,
)
