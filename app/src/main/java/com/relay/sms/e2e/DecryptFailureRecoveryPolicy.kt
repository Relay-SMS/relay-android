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
     * How old a decrypt failure may be and still count as the
     * fresh incident that earns the one automatic rescue (and,
     * after the grace, the banner). An older placeholder is
     * history — a stale row from an old session, a switch-back
     * repair set, a pre-feature failure — and must never claim
     * automatic repair just failed (Kristin 2026-12-17: the
     * banner appeared in a healthy thread on switch-back).
     */
    const val FRESH_FAILURE_WINDOW_MS: Long = 24 * 60 * 60 * 1000L

    /**
     * Whether the still-undecryptable banner shows. All of:
     *
     * - a placeholder still exists ([newestPlaceholderAtMs]);
     * - the one automatic rescue actually went out for this
     *   incident ([rescueIncidentAtMs], the persisted incident
     *   marker stamped when the rescue probe was sent) — no
     *   rescue, no "couldn't be repaired automatically" claim;
     * - the placeholder is the fresh failure that earned that
     *   rescue, not an old row predating it by more than
     *   [FRESH_FAILURE_WINDOW_MS];
     * - [RESCUE_BANNER_GRACE_MS] has passed since the rescue;
     * - no readable encrypted message has arrived since the
     *   placeholder ([newestReadableEncryptedAtMs]) — the
     *   session is demonstrably healthy again, whatever old
     *   ciphertext remains unreadable.
     */
    fun showsRescueBanner(
        newestPlaceholderAtMs: Long?,
        rescueIncidentAtMs: Long?,
        newestReadableEncryptedAtMs: Long?,
        nowMs: Long,
    ): Boolean {
        if (newestPlaceholderAtMs == null || rescueIncidentAtMs == null) {
            return false
        }
        if (newestPlaceholderAtMs < rescueIncidentAtMs - FRESH_FAILURE_WINDOW_MS) {
            return false
        }
        if (nowMs - rescueIncidentAtMs < RESCUE_BANNER_GRACE_MS) return false
        return newestReadableEncryptedAtMs == null ||
            newestReadableEncryptedAtMs <= newestPlaceholderAtMs
    }

    /**
     * Whether Details offers manual Retry encryption beside the
     * safety number for an ENCRYPTED peer. Only while the newest
     * decrypt failure is still the latest word from the peer: a
     * readable encrypted message since it proves the session is
     * healthy again, so an old undecryptable row in the loaded
     * window must not turn the encryption box back into a
     * retry dropdown (Kristin 2026-12-28: healthy encrypted
     * thread showed both retries + View safety number instead
     * of tapping straight to the safety number).
     */
    fun showsDetailsRetry(
        newestPlaceholderAtMs: Long?,
        newestReadableEncryptedAtMs: Long?,
    ): Boolean {
        if (newestPlaceholderAtMs == null) return false
        return newestReadableEncryptedAtMs == null ||
            newestReadableEncryptedAtMs <= newestPlaceholderAtMs
    }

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
        nowMs: Long,
    ): Boolean {
        if (newestPlaceholderAtMs == null) return false
        // Fresh failures only: an old placeholder (stale
        // session row, switch-back repair history) must not
        // mint a rescue probe — or, five minutes later, a
        // banner — just because the thread was opened.
        if (nowMs - newestPlaceholderAtMs > FRESH_FAILURE_WINDOW_MS) {
            return false
        }
        if (lastProbeAtMs == null) return true
        // One automatic rescue per incident (2026-12-17,
        // Kristin): a failure newer than the last probe may
        // fire the single rescue (the incident marker in the
        // probe manager refuses any repeat); an older
        // placeholder never re-fires on a daily clock.
        return newestPlaceholderAtMs > lastProbeAtMs
    }
}
