/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.carrier

/**
 * Carrier message-blocking notices (device-proven 2026-12-11):
 * when a carrier's spam/blocking system trips — Relay's HD chunk
 * dispatch sends each ~220 KB chunk as its own MMS plus a
 * media-key SMS, so even a small ~2 MB video is ~10 MMS + ~10
 * SMS, and repeated send/delete test cycles accumulate fast —
 * the carrier answers with a plain SMS that LOOKS like it comes
 * from the peer's number:
 *
 *     Free Msg: Unable to send message - Message Blocking is active
 *
 * That text is not from the peer. Treated as an ordinary incoming
 * SMS it pollutes the thread with bubbles, fires notifications,
 * becomes the conversation preview, stamps the peer's last-seen,
 * and — worst — counts toward the plain-SMS streak that ends E2E
 * encryption ("Encryption ended — NAME no longer uses Relay"),
 * after which the re-probe traffic can deepen the carrier block.
 * Every consumer that would treat an incoming SMS as peer-authored
 * (the live receiver, the bulk import) therefore asks here first.
 *
 * The match is deliberately strict — a carrier-notice SHAPE, not a
 * topic: either the `Free Msg` carrier prefix together with
 * blocking-is-active semantics, or the full canonical phrase pair
 * ("unable to send message" + "message blocking is active") in a
 * short body. Ordinary user text merely mentioning blocking —
 * "I think message blocking is active on your phone" — matches
 * neither shape and stays a normal message. Case and punctuation
 * are tolerated (carriers vary both); wording is not.
 */
object CarrierBlockNotice {

    /**
     * True when [body] is a carrier message-blocking notice, not
     * a message the peer wrote. See the class KDoc for the two
     * accepted shapes and why the match stays this strict.
     */
    fun isCarrierBlockNotice(body: String): Boolean {
        val normalized = normalize(body)
        if (normalized.isEmpty() || normalized.length > MAX_NOTICE_CHARS) return false
        // Word boundaries (2026-12-29 audit): pad so phrases
        // match whole words only — "unblocking is active" and
        // "blocking is actively" must not match by substring.
        val padded = " $normalized "
        val blockingActive = BLOCKING_ACTIVE_PHRASES.any { " $it " in padded }
        if (!blockingActive) return false
        val carrierPrefix = CARRIER_PREFIXES.any {
            normalized == it || normalized.startsWith("$it ")
        }
        if (carrierPrefix) return true
        // No prefix: only the full canonical phrase pair counts.
        // Either phrase alone is something a person could type.
        return " $UNABLE_TO_SEND_PHRASE " in padded &&
            " $CANONICAL_BLOCKING_PHRASE " in padded
    }

    /**
     * Lowercase, every run of non-alphanumerics collapsed to one
     * space, trimmed: "Free Msg: Unable to send message - Message
     * Blocking is active" becomes "free msg unable to send
     * message message blocking is active", so punctuation and
     * spacing variants compare equal.
     */
    private fun normalize(body: String): String =
        body.lowercase()
            .replace(NON_ALPHANUMERIC, " ")
            .trim()
            .replace(WHITESPACE_RUN, " ")

    /**
     * Carrier notices are one short line. A long body that
     * happens to quote the phrase inside a real conversation is
     * the user's text, not the carrier's.
     */
    private const val MAX_NOTICE_CHARS = 140

    /** The carrier free-message prefix, normalized. */
    private val CARRIER_PREFIXES = listOf("free msg", "free message")

    /** Blocking-is-active semantics, normalized. */
    private val BLOCKING_ACTIVE_PHRASES = listOf(
        "message blocking is active",
        "msg blocking is active",
        "blocking is active",
    )

    private const val UNABLE_TO_SEND_PHRASE = "unable to send message"
    private const val CANONICAL_BLOCKING_PHRASE = "message blocking is active"

    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")
    private val WHITESPACE_RUN = Regex("\\s+")
}
