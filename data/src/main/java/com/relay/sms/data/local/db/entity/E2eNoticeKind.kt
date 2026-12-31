/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

/**
 * E2E encryption (schema v22) — the kind of an in-thread encryption notice
 * (design §6.4). Stored BY NAME in `e2e_notices.kind`, like the sticky category:
 * add entries, never rename them. An unknown name — a row from a future build —
 * reads as [ACTIVATED] instead of crashing the read (the safest fallback: the
 * notice still renders as an encryption event, not as a key-change warning).
 *
 * Notices are never sent to the peer and never backed up — but they
 * DO sync to the user's own linked devices over the encrypted device
 * link (round 42), so a desktop thread shows the same system rows as
 * the phone thread.
 */
enum class E2eNoticeKind {
    /** "Messages are now end-to-end encrypted." — the state flipped to ENCRYPTED. */
    ACTIVATED,

    /** The peer's identity key changed (peer was not verified). */
    KEY_CHANGED,

    /** The peer's identity key changed (peer WAS verified — re-compare the number). */
    KEY_CHANGED_VERIFIED,

    /**
     * Round 41 — a plain SMS text arrived from an ENCRYPTED peer, so
     * the peer lost Relay: "Encryption ended — NAME no longer uses
     * Relay." The peer drops to UNKNOWN and a re-probe goes out.
     */
    DEACTIVATED,

    /**
     * Round 49 — the group's first encrypted message (sent or
     * received): "Messages in this group are now end-to-end
     * encrypted." Groups have no single establishment event (the
     * exchange is distributed across members), so the first
     * encrypted message is the observable moment. Recorded once
     * per conversation.
     */
    GROUP_ACTIVATED,

    /**
     * Round 49 — a member of an encrypted group lost Relay (a plain
     * message arrived from them): "Encryption ended in this group
     * — NAME no longer uses Relay." The group drops to plain until
     * the member re-establishes; the 1:1 thread gets its own
     * DEACTIVATED notice in parallel.
     */
    GROUP_DEACTIVATED,

    /**
     * Round 49 — a group member's identity key changed (they were
     * not verified): "NAME's security code changed. Messages in
     * this group are still end-to-end encrypted." The member
     * distributes a fresh sender key; the 1:1 thread gets its own
     * KEY_CHANGED notice in parallel.
     */
    GROUP_KEY_CHANGED,

    /**
     * Round 49 — a group member's identity key changed (they WERE
     * verified): "NAME's security code changed. NAME was verified
     * — compare the safety number again to confirm it's still
     * them." Verification itself lives in the 1:1 thread; this
     * notice points there.
     */
    GROUP_KEY_CHANGED_VERIFIED,
    GROUP_MEMBER_LEFT,
    GROUP_LEFT_SELF,
    GROUP_MEMBER_REJOINED,

    /**
     * Carrier blocking (2026-12-11): the carrier answered with a
     * message-blocking notice ("Free Msg: Unable to send message
     * - Message Blocking is active") that looked like it came
     * from the peer: "Your carrier is blocking messages to NAME
     * right now — large sends are paused for a while." The notice
     * itself is never a bubble and never ends encryption; this
     * pill is the one honest, deduped trace of the episode (see
     * `E2eNoticeStore.recordCarrierBlocked`). Stored in the same
     * table so it syncs to linked devices like every other
     * system row, even though it is not an encryption event.
     */
    CARRIER_BLOCKED,

    /** Call history: ringing ended unanswered — "Missed call from NAME". */
    CALL_MISSED,

    /** Call history: answered incoming — "Incoming call from NAME · 2:34". */
    CALL_INCOMING,

    /** Call history: outgoing — "Outgoing call to NAME" (no duration: no answer moment). */
    CALL_OUTGOING,

    /**
     * Disappearing-messages timer changed (flags2 bit 7
     * sync, or our own accepted send): "You set disappearing
     * messages to 1 day." / "Disappearing messages turned
     * off." The subject carries "timerSeconds|self" or
     * "timerSeconds|peer" (0 = off) — never an address — and
     * the row date is the change's changedAtMs, which is
     * also the last-writer-wins ledger the receive path
     * compares against.
     */
    DISAPPEARING_CHANGED,

    /**
     * Direct connection could not be established for a
     * media attempt that actually ran and failed inside
     * its bounded budget, and the media fell back to
     * MMS: "Couldn't establish a direct connection —
     * they may be offline. Texts still send as encrypted
     * SMS, and the media is going by MMS instead."
     * (Wording revised 2026-12-31; the stored name is
     * kept so existing rows re-render with the clearer
     * text.) Deduped per conversation over the
     * direct-failure family (see
     * `E2eNoticeStore.recordDirectFailure`) so a chunked
     * transfer or repeated thread opens inside the
     * failure cooldown leave one pill, not a stack.
     */
    DIRECT_CONNECT_FAILED,

    /**
     * This phone had no usable internet/data path and
     * no local transport, so a direct attempt could not
     * even be tried (no setup SMS spent): "No internet
     * connection, so Relay direct can't connect. Texts
     * still send as encrypted SMS." Never recorded for
     * Wi-Fi/Ethernet without internet — a same-network
     * peer can still connect by host candidates.
     */
    DIRECT_NO_INTERNET,

    /**
     * A bounded direct attempt (thread open or manual
     * Retry) actually ran and the peer never answered:
     * "Couldn't establish a direct connection — they
     * may be offline. Texts still send as encrypted
     * SMS, or tap Retry in Details." Never recorded
     * for a suppressed attempt or an established drop.
     */
    DIRECT_PEER_OFFLINE,

    /**
     * The media variant of [DIRECT_NO_INTERNET]: no
     * path to try, and the media fell back to MMS:
     * "No internet connection, so Relay direct can't
     * connect. Texts still send as encrypted SMS, and
     * the media is going by MMS instead."
     */
    DIRECT_MEDIA_NO_INTERNET,
}
