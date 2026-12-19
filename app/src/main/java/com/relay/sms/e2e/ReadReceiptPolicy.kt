/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.model.Message

/**
 * Round 70 — read receipts (Kristin's redesign): the timing and
 * display policy, as pure logic (no Android APIs, no radio) so the
 * rules are unit-testable on the JVM, in the same shape as
 * [PresencePolicy] / [TypingIndicatorPolicy].
 *
 * The 0x07 protocol itself is UNCHANGED (same packet, same
 * watermark semantics: "everything dated at or before
 * [readUpToMs] has been read"). What changes is WHEN a receipt
 * goes out and WHEN a bubble shows "Read":
 *
 * - (a) LIVE READ WHILE VIEWING: when the peer is currently
 *   viewing this thread (presence ACTIVE for the conversation),
 *   our outgoing encrypted messages show "Read" in real time,
 *   derived from presence — no extra text per message, and no
 *   `readAt` written to the database for it (the durable receipt
 *   in (b) is what persists). The display derivation lives in
 *   the thread screen ([liveReadApplies]); the ViewModel folds
 *   presence + the read-receipts toggle into one flag
 *   ([liveReadEnabled]).
 * - (b) LEAVE RECEIPT AS THE DURABLE CONFIRMATION: when the
 *   reader leaves the thread screen, their phone sends ONE 0x07
 *   receipt covering everything read up to the leave. The old
 *   code only sent on mark-read episodes (open, or leave before
 *   the deferred mark-read fired), so a message that arrived
 *   while the reader was ALREADY viewing — after the open
 *   receipt went out — never got a receipt and stayed
 *   "Delivered" on the sender's phone even after the reader
 *   replied to it. The leave receipt closes that hole
 *   ([hasNewIncomingSince]).
 *
 * The toggle gating stays SENDING-ONLY (round 68): the toggle
 * decides whether this phone SENDS receipts (and, for (a),
 * whether it shows live Read from presence). It does NOT gate
 * the receive side — a peer's receipt still marks our outgoing
 * messages read when the toggle is off. Per-message receipts
 * are NOT part of this design: the watermark stays.
 */
object ReadReceiptPolicy {

    /**
     * The "read up to" watermark for a receipt sent now: `now`
     * alone would miss messages dated ahead of this clock (the
     * peer's clock running fast), so the newest incoming message
     * date in the loaded window wins when it is later.
     */
    fun readUpToMs(nowMs: Long, newestIncomingMs: Long): Long = maxOf(nowMs, newestIncomingMs)

    /**
     * The honest watermark: the newest incoming message the
     * reader could actually READ (not decrypt-failed), or 0
     * when there is none. The `now`-based [readUpToMs] claimed
     * everything dated up to the receipt moment — including a
     * "hi" that failed to decrypt or never landed — so the
     * sender saw Read for a message the reader never saw
     * (Kristin 2026-12-15). A receipt now covers only up to
     * the newest readable incoming message.
     */
    fun readableWatermarkMs(messages: List<Message>): Long =
        messages.filter { it.isIncoming && !it.decryptFailed }
            .maxOfOrNull { it.date } ?: 0L

    /**
     * The exact newest readable incoming message's ID, carried
     * on the v2 receipt so the sender marks up to that row —
     * the watermark date alone is a carrier-second timestamp
     * that misses the sender's exact-millis outgoing row.
     */
    fun newestReadableMessageId(messages: List<Message>): String? =
        messages.filter { it.isIncoming && !it.decryptFailed }
            .maxByOrNull { it.date }?.e2eMessageId

    /**
     * Whether a receipt with watermark [readUpToMs] says anything
     * the last sent receipt ([lastSentUpToMs]) did not already
     * say. Equal (or older) is a duplicate: the peer already
     * knows everything up to that point.
     */
    fun shouldSend(readUpToMs: Long, lastSentUpToMs: Long): Boolean =
        readUpToMs > lastSentUpToMs

    /**
     * The leave receipt's gate: whether any incoming message
     * arrived AFTER the last sent receipt — i.e. whether the
     * leave receipt would cover anything new. The plain
     * [shouldSend] check cannot answer this: the watermark
     * carries `now`, so it advances on every leave even when
     * nothing arrived, and leaving would spam a duplicate
     * receipt each time. The newest incoming date is the only
     * part that moves when a message actually arrives, so the
     * leave receipt goes out only when it moved past the last
     * sent watermark. A message dated at or before the last
     * watermark was already covered by that receipt (its
     * watermark is "everything dated at or before …"), so it
     * needs no second one — including a late-arriving message
     * backdated before the watermark, which the earlier receipt
     * already claimed.
     */
    fun hasNewIncomingSince(newestIncomingMs: Long, lastSentUpToMs: Long): Boolean =
        newestIncomingMs > lastSentUpToMs

    /**
     * Whether live Read may be shown at all: the peer is viewing
     * the thread right now AND the read-receipts toggle is on.
     * The toggle is the user's opt-out of the feature: with it
     * off, presence still drives the header ("Active now") but
     * no bubble ever shows live Read from it. (A peer whose
     * presence toggle is off never reaches "viewing" in the
     * first place — [PresenceManager] drops their packets — so
     * that toggle gates the signal implicitly.)
     */
    fun liveReadEnabled(peerViewing: Boolean, readReceiptsEnabled: Boolean): Boolean =
        peerViewing && readReceiptsEnabled

    /**
     * Whether [message] shows "Read" live, right now, from
     * presence alone ([peerViewingLiveRead] already folds in
     * presence-ACTIVE, the 1:1 ENCRYPTED session, and the
     * read-receipts toggle — see the thread ViewModel). Only an
     * outgoing encrypted message that has actually reached the
     * peer's phone ([Message.Status.DELIVERED]) and has no
     * durable read time yet ([Message.readAt]) qualifies:
     * - a plain message (green) never shows Read — the peer is
     *   not on Relay, so presence cannot be speaking for them;
     * - an incoming message is the other direction;
     * - a message still sending (PENDING / SENT) has not
     *   reached the peer yet, so they cannot have read it;
     * - a message with a durable `readAt` already shows
     *   "Read <time>" from the database — the live derivation
     *   must not overwrite its time.
     *
     * Groups: the flag is never true there (presence is 1:1
     * only — a group has no single peer and no group presence
     * frame exists yet), so group bubbles keep showing only
     * durable group receipts (0x08). The live derivation is a
     * display copy only — the caller must NOT write it back.
     */
    @Suppress("FunctionOnlyReturningConstant", "UNUSED_PARAMETER")
    fun liveReadApplies(message: Message, peerViewingLiveRead: Boolean): Boolean {
        // Presence proves the peer is VIEWING, not that this
        // message decrypted — or even arrived — on their
        // phone. Deriving Read from it showed Read for a
        // missing/undecryptable "hi" (Kristin 2026-12-15).
        // Read now comes only from the peer's receipt, which
        // their phone sends promptly when a readable message
        // lands while viewing and caps at the newest readable
        // incoming message ([readableWatermarkMs]).
        return false
    }
}
