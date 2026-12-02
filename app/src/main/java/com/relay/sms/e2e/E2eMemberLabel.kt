/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.db.entity.E2ePeerState

/**
 * One group member's encryption label in the Details panel,
 * matching the desktop member rows: "Encrypted", "Verified ✓",
 * "Checking…", "Not on Relay", or "Not checked".
 *
 * Derived per member from that member's peer row — the same row
 * the 1:1 thread reads — so a group shows each member's own
 * state instead of only the group's whole-state row. On a linked
 * device the peer rows are the hub's mirror, so the labels (and
 * the safety-number sheet behind the encrypted ones) work there
 * too, display-only.
 */
enum class E2eMemberLabel {
    /** A live session with this member, not yet verified. */
    Encrypted,

    /** A live session, and the safety number was verified. */
    Verified,

    /** A probe is out; the exchange is still in flight. */
    Checking,

    /** The probe budget ran out with no reply. */
    NotOnRelay,

    /** No exchange has ever started with this member. */
    NotChecked;

    /**
     * Whether tapping the label can open a safety number: only a
     * member with a live session holds the keys the number is
     * derived (or mirrored) from. The other labels are plain
     * text — no chevron, no dead sheet.
     */
    val opensSafetyNumber: Boolean
        get() = this == Encrypted || this == Verified

    companion object {
        /**
         * The label for one member. [state] is the member's peer
         * state (null = no peer row, nothing has happened yet);
         * [verified] is the local verified flag, which only
         * counts while the session is live — a verified flag left
         * on a peer whose session is gone must not read
         * "Verified ✓" over a plain thread.
         */
        fun derive(state: E2ePeerState?, verified: Boolean): E2eMemberLabel =
            when (state) {
                E2ePeerState.ENCRYPTED ->
                    if (verified) Verified else Encrypted
                E2ePeerState.PROBING -> Checking
                E2ePeerState.NOT_RELAY -> NotOnRelay
                E2ePeerState.UNKNOWN, null -> NotChecked
            }
    }
}
