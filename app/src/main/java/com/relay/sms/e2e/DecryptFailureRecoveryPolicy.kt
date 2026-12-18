/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * 2026-12-15 — decrypt-failure visibility and session recovery
 * (Kristin: a text that arrives but cannot be read must still
 * show in the thread, and the session must heal itself).
 *
 * Two pure decisions, kept out of the receive/probe managers so
 * they are unit-testable without crypto or a database:
 *
 * - [showsPlaceholder]: only a payload that would have become a
 *   visible message earns the "This message couldn't be
 *   decrypted." row. Internal payloads (reactions, media keys,
 *   sender keys, key/chunk requests, edit/delete mutations,
 *   group leave) have no bubble of their own — minting a
 *   placeholder for one put a phantom pill in the thread and,
 *   as the newest row, a phantom "couldn't be decrypted"
 *   conversation preview for a message that was never a text.
 *   The rescue re-probe still fires for every failure; only
 *   the row is gated.
 * - [shouldRescueOnThreadOpen]: a placeholder whose rescue
 *   probe was refused at failure time (carrier cooldown, the
 *   rescue throttle) used to sit forever — nothing re-fired
 *   the rescue until the peer sent another undecryptable
 *   message. Opening the thread now re-evaluates: rescue when
 *   a placeholder is newer than the last probe (the failure
 *   postdates the last rescue attempt), or when the last
 *   probe is at least a day old (a lost bundle gets one
 *   retry a day, never a probe per thread open).
 */
object DecryptFailureRecoveryPolicy {

    /**
     * Grace after a decrypt failure before the thread tells
     * the user automatic repair did not work (2026-12-17,
     * Kristin): one automatic rescue probe, then — if the
     * message is still undecryptable a few minutes later —
     * one banner pointing at Retry encryption in Details.
     * No daily automatic repeats, ever.
     */
    const val RESCUE_BANNER_GRACE_MS: Long = 5 * 60 * 1000L

    /**
     * Whether the still-undecryptable banner shows: a
     * placeholder at least [RESCUE_BANNER_GRACE_MS] old.
     * Dismissal is per placeholder in the UI, so it shows
     * once per incident, never repeatedly.
     */
    fun showsRescueBanner(newestPlaceholderAtMs: Long?, nowMs: Long): Boolean =
        newestPlaceholderAtMs != null &&
            nowMs - newestPlaceholderAtMs >= RESCUE_BANNER_GRACE_MS

    /**
     * Whether an undecryptable [payloadType] becomes a visible
     * placeholder row. Text-shaped payloads only — the same
     * set the kept-ciphertext retry can later restore.
     */
    fun showsPlaceholder(payloadType: E2eWireFormat.PayloadType): Boolean =
        when (payloadType) {
            E2eWireFormat.PayloadType.TEXT,
            E2eWireFormat.PayloadType.TEXT_REPLY,
            E2eWireFormat.PayloadType.IDENTIFIED_TEXT,
            E2eWireFormat.PayloadType.GROUP_TEXT,
            E2eWireFormat.PayloadType.GROUP_TEXT_REPLY,
            E2eWireFormat.PayloadType.GROUP_IDENTIFIED_TEXT,
            -> true
            else -> false
        }

    /**
     * Whether opening a thread with decrypt-failed placeholders
     * should fire the rescue re-probe. [newestPlaceholderAtMs]
     * is the newest placeholder's date, [lastProbeAtMs] the
     * peer's last probe of any kind (null = never probed).
     */
    fun shouldRescueOnThreadOpen(
        newestPlaceholderAtMs: Long?,
        lastProbeAtMs: Long?,
    ): Boolean {
        if (newestPlaceholderAtMs == null) return false
        if (lastProbeAtMs == null) return true
        // One automatic rescue per incident (2026-12-17,
        // Kristin): a failure newer than the last probe may
        // fire the single rescue (the incident marker in the
        // probe manager refuses any repeat); an older
        // placeholder never re-fires on a daily clock.
        return newestPlaceholderAtMs > lastProbeAtMs
    }
}
