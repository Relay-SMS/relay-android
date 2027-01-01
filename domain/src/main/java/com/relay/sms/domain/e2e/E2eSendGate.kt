/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome

/**
 * Domain port for the end-to-end encryption send path (design §3.4).
 *
 * `SendSmsUseCase` and `RetrySendUseCase` live in `:domain`, which cannot
 * see the encryption code (`:app`, `com.relay.sms.e2e`), so the
 * encrypt-or-plain decision and the fragment dispatch go through this
 * port. The real implementation ([com.relay.sms.e2e.E2eSendManager])
 * is bound by Hilt; [NoOp] keeps `:domain` tests compiling untouched and
 * is the plain-only behavior when encryption is unavailable.
 *
 * The contract the use cases rely on:
 *
 * - [decideSend] answers the question "does this 1:1 text go out
 *   encrypted?" — ENCRYPTED peer state, plus the 8,000-character cap.
 *   [Decision.RefuseOverCap] is a REFUSAL, never a silent fall back to
 *   plain: the caller returns a failure without writing a row or
 *   touching the radio.
 * - [sendEncrypted] encrypts with the peer's current session, fragments,
 *   writes each fragment to the system sent box, and dispatches each
 *   fragment as its own single-part send. A failure anywhere returns
 *   [Outcome.Failure] — the caller marks the row FAILED and the user can
 *   retry. It NEVER sends the plaintext instead.
 * - [probeForSend] is fire-and-forget: it kicks off a probe for a peer
 *   that is not ENCRYPTED yet (the send-path probe trigger, design
 *   §2.4) and returns immediately, so the plain send is never delayed.
 * - [claimFirstTextMarker] / [releaseFirstTextMarker] gate the
 *   first-text marker ([FirstTextMarker]): one marked text per peer
 *   per install, claimed atomically before the send and released
 *   when the send never dispatched.
 */
interface E2eSendGate {

    /** The encryption decision for one 1:1 text send. */
    sealed interface Decision {
        /** Send plain (peer is not ENCRYPTED); the caller triggers a probe. */
        data object Plain : Decision

        /**
         * Send encrypted (peer is ENCRYPTED and the body fits the
         * cap). [editDeleteCapable] says the peer declared
         * edit/delete capability (flags bit 4): only then may the
         * send use an identified envelope the peer could later be
         * edited/deleted against — otherwise the legacy payload
         * goes out, exactly as before.
         */
        data class Encrypted(
            val editDeleteCapable: Boolean = false,
            /** Media delete-for-everyone (flags bit 5). */
            val mediaDeleteCapable: Boolean = false,
            /**
             * Compact binary packets (flags2 bit 3): the peer
             * decodes the binary identified/reply envelopes, so
             * the send may use them (one segment for a short
             * text) instead of the JSON forms.
             */
            val compactBinaryCapable: Boolean = false,
            /**
             * Direct text (flags3 bit 1): the peer can receive
             * a 1:1 encrypted text over an already-open direct
             * channel and ack it after the durable insert.
             * Only then may the send try direct first; no ack
             * (old build, dying channel) falls back to the
             * encrypted SMS fragments exactly once.
             */
            val directTextCapable: Boolean = false,
        ) : Decision

        /**
         * Refuse the send: the peer IS encrypted but the body exceeds the
         * 8,000-character encrypted cap. Never fall back to plain.
         */
        data object RefuseOverCap : Decision
    }

    /**
     * Whether this 1:1 text to [address] goes out encrypted, plain, or
     * is refused (over the cap while encrypted). [body] is the final
     * wire body (signature included). Pure decision — no sending.
     */
    suspend fun decideSend(address: String, body: String): Decision

    /**
     * Encrypts [body] with the peer's current session and sends it as
     * fragments. [localMessageId] is the Room row the fragments are
     * tracked against (their sent/delivery reports update it); the
     * fragment set id derives from it, so a retry re-sends the same
     * bytes under the same id. [date] is the message timestamp, written
     * on the fragment rows in the system sent box. [attempt] is the
     * send-attempt number (0 for a first send), carried into the
     * tracking intents so a stale attempt's reports are ignored.
     * [payloadType] is the content kind carried on the wire:
     * [E2ePayloadType.TEXT] for an ordinary message,
     * [E2ePayloadType.REACTION] for a 1:1 reaction (the formatted
     * tapback body, encrypted — the receiver folds it onto its target
     * instead of showing a bubble), [E2ePayloadType.TEXT_REPLY] for
     * a 1:1 reply (the reply-envelope JSON, encrypted — the receiver
     * renders the quote from the snapshot).
     */
    suspend fun sendEncrypted(
        localMessageId: Long,
        address: String,
        body: String,
        date: Long,
        subId: Int?,
        requestDeliveryReport: Boolean,
        attempt: Int = 0,
        payloadType: E2ePayloadType = E2ePayloadType.TEXT,
    ): Outcome<Unit>

    /**
     * The [sendEncrypted] twin for a compact binary plaintext
     * (flags2 bit 3 — an identified text or reply envelope in
     * binary form, which is not valid UTF-8 text and so cannot
     * ride the String body). Same contract in every other
     * respect: same fragment-set id derivation, same stored
     * ciphertext for retry, never a plain fallback. The
     * default decodes as UTF-8 and delegates — only correct
     * for gates that never see a binary body (tests, [NoOp]);
     * the real implementation overrides it.
     */
    suspend fun sendEncryptedBytes(
        localMessageId: Long,
        address: String,
        body: ByteArray,
        date: Long,
        subId: Int?,
        requestDeliveryReport: Boolean,
        attempt: Int = 0,
        payloadType: E2ePayloadType = E2ePayloadType.TEXT,
    ): Outcome<Unit> = sendEncrypted(
        localMessageId,
        address,
        body.toString(Charsets.UTF_8),
        date,
        subId,
        requestDeliveryReport,
        attempt,
        payloadType,
    )

    /**
     * Tries to carry one identified 1:1 text over an
     * already-open direct channel (Slice 1). [envelope] is
     * the exact identified / reply envelope bytes the SMS
     * path would encrypt as its plaintext ([isReply] says
     * which); [plainBody] is the visible text, for the
     * plaintext system-provider row a direct-carried text
     * leaves behind so transferring SMS apps keeps it.
     * Returns `true` only when the peer acked the durable
     * insert — the row is then DELIVERED and no SMS is
     * spent. `false` (not capable, direct off, client mode,
     * blocked, not connected, no ack) means the caller sends
     * the encrypted SMS fragments exactly once; the envelope
     * UUID dedupes a late direct copy against that fallback.
     * Never starts a connection: a text rides a channel that
     * is already up or it goes by SMS. Default `false`:
     * gates without direct support (tests, [NoOp]) always
     * take the SMS path, byte-identically to before.
     */
    suspend fun sendDirectText(
        localMessageId: Long,
        address: String,
        plainBody: String,
        envelope: ByteArray,
        isReply: Boolean,
        date: Long,
        subId: Int?,
    ): Boolean = false

    /**
     * Tries to carry one 1:1 reaction (set / change / remove)
     * over an already-open direct channel, mirroring the
     * edit/delete mutation policy. [tapbackBody] is the exact
     * formatted tapback string the encrypted SMS path would
     * carry as its REACTION plaintext. Returns `true` only
     * when the peer acked folding it onto its target — the
     * reaction then spends no SMS. `false` (direct off,
     * client mode, blocked, not connected, no ack from an
     * older build) means the caller sends the encrypted SMS
     * fragments exactly once; the receiver's tapback fold is
     * idempotent, so a late direct copy plus that fallback
     * cannot double-apply. Never starts a connection: a
     * reaction rides a channel that is already up or it goes
     * by SMS. Default `false`: gates without direct support
     * (tests, [NoOp]) always take the SMS path.
     */
    suspend fun sendDirectReaction(
        address: String,
        tapbackBody: String,
        date: Long,
    ): Boolean = false

    /**
     * Relay direct groups (Kristin 2027-01-01): carry one
     * encrypted group fragment set to ONE member over their
     * already-open 1:1 direct channel. `true` only when the
     * member acked reassembly + decrypt, so the caller
     * skips that member's SMS fragments; `false` means the
     * caller sends the encrypted SMS fragment set to that
     * member exactly once (partial direct: connected
     * members direct, the rest SMS). Never starts a
     * connection. Default `false`: gates without direct
     * support always take the SMS path.
     */
    suspend fun sendDirectGroupFragments(
        address: String,
        fragments: List<String>,
    ): Boolean = false

    /**
     * Fire-and-forget probe trigger for the send path: a 1:1 send to a
     * peer that is not ENCRYPTED yet starts the key exchange in the
     * background. Returns immediately; the probe itself is
     * eligibility- and budget-gated inside the manager.
     */
    fun probeForSend(address: String, subId: Int?)

    /**
     * Atomically claims the one first-text marker for [address]:
     * `true` exactly once per peer per install (and only while the
     * peer is not ENCRYPTED and the address could belong to a Relay
     * user), so the caller may mark this send's wire body with
     * [FirstTextMarker.mark]. Every later claim answers `false` —
     * the marker never repeats. Default `false`: gates without
     * marker support (tests, [NoOp]) send plain, unmarked.
     */
    suspend fun claimFirstTextMarker(address: String): Boolean = false

    /**
     * Gives back a claim from [claimFirstTextMarker] whose send
     * never dispatched (blocked recipient, radio refusal), so the
     * retry can carry the marker instead. Default no-op.
     */
    suspend fun releaseFirstTextMarker(address: String) = Unit

    companion object {
        /**
         * Plain-only gate: every send is [Decision.Plain], encryption is
         * refused as unavailable, probes are no-ops. The default for the
         * use-case constructors, so `:domain` tests that never touch
         * encryption keep compiling — and the plain path is byte-identical
         * to the pre-encryption behavior.
         */
        val NoOp: E2eSendGate = object : E2eSendGate {
            override suspend fun decideSend(address: String, body: String): Decision =
                Decision.Plain

            override suspend fun sendEncrypted(
                localMessageId: Long,
                address: String,
                body: String,
                date: Long,
                subId: Int?,
                requestDeliveryReport: Boolean,
                attempt: Int,
                payloadType: E2ePayloadType,
            ): Outcome<Unit> =
                Outcome.Failure(AppError.Validation("encryption unavailable"))

            override fun probeForSend(address: String, subId: Int?) = Unit
        }
    }
}
