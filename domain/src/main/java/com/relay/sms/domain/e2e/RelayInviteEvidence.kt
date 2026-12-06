/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

/**
 * Invite-link evidence (Kristin, 2026-12-03 / 2026-12-05): an
 * INCOMING text carrying Relay's invite link proves its sender ran
 * Relay when they sent it, so Relay may auto-connect to them —
 * spotted on SMS import (a few minutes after the import completes)
 * and on live receipt. An imported thread by itself is never
 * evidence; only the invite link (or the first-text marker, see
 * [FirstTextMarker]) counts.
 *
 * What counts, deliberately narrow:
 * - The download link `getrelaysms.com/download`, with or without
 *   scheme, `www.`, or trailing slash — the exact link every
 *   invite-friend message carries.
 * - The legacy bare domain `getrelaysms.com`, ONLY alongside the
 *   invite wording "Join me on Relay" — an ordinary homepage link
 *   someone pasted is not proof they run Relay.
 *
 * Lookalike hosts never count: the domain must not be glued to a
 * longer host on either side (`evilgetrelaysms.com`,
 * `getrelaysms.com.evil.example`).
 */
object RelayInviteEvidence {

    private val DOWNLOAD_LINK = Regex(
        """(?i)(?<![A-Za-z0-9.-])(?:https?://)?(?:www\.)?getrelaysms\.com/download(?:[/?#\s]|$)""",
    )

    private val LEGACY_DOMAIN = Regex(
        """(?i)(?<![A-Za-z0-9.-])(?:https?://)?(?:www\.)?getrelaysms\.com(?![A-Za-z0-9.-])""",
    )

    private const val INVITE_PHRASE = "join me on relay"

    /** Whether [body] carries invite-link evidence (see class KDoc). */
    fun isInviteEvidence(body: String): Boolean {
        val legacyInvite = LEGACY_DOMAIN.containsMatchIn(body) &&
            body.lowercase().contains(INVITE_PHRASE)
        return DOWNLOAD_LINK.containsMatchIn(body) || legacyInvite
    }
}
