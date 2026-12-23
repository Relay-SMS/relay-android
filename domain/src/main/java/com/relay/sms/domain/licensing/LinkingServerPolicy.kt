/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.licensing

/**
 * Linking-server entitlement policy (Kristin, 2026-12-22).
 *
 * The stored toggle is the user's preference, not permission to run:
 * it defaults off, and only a hub with active Pro (paid, trial, or a
 * retained cancelled grant still in its paid period) may run the
 * server. When Pro ends the effective toggle reads off and the
 * service stops, disconnecting linked sessions. The preference itself
 * is remembered, so re-upgrading restores the server only when it was
 * enabled before the downgrade; a user who never enabled it, or who
 * turned it off while Pro, stays off after upgrading.
 */
object LinkingServerPolicy {

    /** Whether the toggle should read on right now. */
    fun effectiveEnabled(preferenceEnabled: Boolean, isPro: Boolean): Boolean =
        preferenceEnabled && isPro

    /** Whether the hub's linking server may run right now. */
    fun shouldRun(isHub: Boolean, preferenceEnabled: Boolean, isPro: Boolean): Boolean =
        isHub && effectiveEnabled(preferenceEnabled, isPro)
}
