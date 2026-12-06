/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

/**
 * The first-text Relay marker (Kristin, 2026-12-05): the FIRST plain
 * 1:1 SMS this install sends to a not-yet-connected peer carries its
 * first letter as a mathematical sans-serif lookalike (`Hi` goes out
 * as `𝖧i`). A receiving Relay recognizes the lookalike, restores the
 * ordinary letter everywhere the message is stored or shown, and
 * treats the text as proof the sender runs Relay — so the handshake
 * starts without either side probing blindly. A non-Relay phone just
 * shows a slightly styled first letter; nothing looks garbled.
 *
 * Once per person per install, never repeated: the caller claims the
 * peer before marking (see [E2eSendGate.claimFirstTextMarker]) and
 * only marks when the claim succeeds. If the peer installs Relay
 * later and texts first, THEIR marker triggers the connection from
 * this side; the manual encryption retry remains the fallback when
 * neither marker ever fires.
 *
 * Trade-off, accepted: one lookalike forces Unicode SMS encoding, so
 * that one message has shorter segments (and a long first text can
 * convert to MMS under the usual segment rule). It happens at most
 * once per contact.
 *
 * [mark] refuses bodies it would damage or that would look wrong:
 * the first character must be an ASCII letter and the first word
 * (ignoring trailing sentence punctuation) must be plain ASCII
 * letters — so URLs, e-mail addresses, file names, codes like
 * `A1`, and quoted text go out unmarked and do NOT consume the
 * one-time claim; a later suitable text still carries the marker.
 */
object FirstTextMarker {

    /** U+1D5A0 MATHEMATICAL SANS-SERIF CAPITAL A. */
    private const val CAPITAL_BASE = 0x1D5A0

    /** U+1D5BA MATHEMATICAL SANS-SERIF SMALL A. */
    private const val SMALL_BASE = 0x1D5BA

    private const val ALPHABET_SIZE = 26

    /**
     * [body] with its first letter replaced by the lookalike, or
     * `null` when the body is not suitable to mark (see class KDoc)
     * or already carries the marker.
     */
    fun mark(body: String): String? {
        val first = body.firstOrNull() ?: return null
        if (first !in 'A'..'Z' && first !in 'a'..'z') return null
        val firstWord = body.takeWhile { !it.isWhitespace() }
            .trimEnd('.', '!', '?', ',', ';', ':', '\'', '"')
        if (firstWord.isEmpty() || !firstWord.all { it in 'A'..'Z' || it in 'a'..'z' }) {
            return null
        }
        val lookalike = if (first in 'A'..'Z') {
            CAPITAL_BASE + (first - 'A')
        } else {
            SMALL_BASE + (first - 'a')
        }
        return String(Character.toChars(lookalike)) + body.substring(1)
    }

    /**
     * The ordinary text behind a marked [body] — first lookalike
     * restored to its ASCII letter — or `null` when [body] carries
     * no marker. The receiver stores and shows the restored text;
     * the marker itself is never displayed.
     */
    fun normalize(body: String): String? {
        if (body.isEmpty()) return null
        val codePoint = body.codePointAt(0)
        val restored = when (codePoint) {
            in CAPITAL_BASE until CAPITAL_BASE + ALPHABET_SIZE ->
                'A' + (codePoint - CAPITAL_BASE)
            in SMALL_BASE until SMALL_BASE + ALPHABET_SIZE ->
                'a' + (codePoint - SMALL_BASE)
            else -> return null
        }
        return restored + body.substring(Character.charCount(codePoint))
    }

    /** Whether [body] carries the marker. */
    fun isMarked(body: String): Boolean = normalize(body) != null
}
