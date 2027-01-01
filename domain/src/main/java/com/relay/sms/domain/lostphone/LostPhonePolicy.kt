/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.lostphone

import com.relay.sms.domain.settings.MapsProvider
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Lost phone (Pro) — the pure decision layer.
 *
 * The owner sets a long secret phrase on the hub phone. Texting that
 * exact phrase to the lost phone from any number makes it reply by SMS
 * with its location. Everything security-shaped lives here, pure and
 * unit-testable: phrase normalization/strength, salted PBKDF2 hashing
 * (the plaintext phrase is never stored), the exact-match trigger
 * decision, the reply rate limit, and the reply text format.
 *
 * Deliberate properties:
 *  - EXACT match only (after trim/case/whitespace normalization, plus
 *    the keyboard-artifact variants in [matches]). A
 *    contains/partial match would let a guessed fragment trigger a
 *    location disclosure, and a wrong phrase gets silence — there is
 *    no guessing oracle.
 *  - The phrase must be long: at least [MIN_WORDS] words and
 *    [MIN_CHARS] characters. The generated phrase is [GENERATED_WORDS]
 *    words from a [WORDS]-word list (~35 bits from the generator alone,
 *    before PBKDF2 stretching).
 *  - Replies are bounded: at most one per [MIN_REPLY_INTERVAL_MS] and
 *    [MAX_REPLIES_PER_DAY] per rolling 24 hours, so a leaked phrase
 *    cannot flood the owner or exhaust a carrier plan.
 */
object LostPhonePolicy {

    const val MIN_WORDS = 4
    const val MIN_CHARS = 20
    const val MAX_CHARS = 160
    const val GENERATED_WORDS = 5

    /** PBKDF2 iterations for the stored verifier. */
    const val PBKDF2_ITERATIONS = 60_000
    const val SALT_BYTES = 16
    const val HASH_BYTES = 32

    /** At most one location reply per this interval. */
    const val MIN_REPLY_INTERVAL_MS = 5L * 60L * 1000L

    /** At most this many location replies per rolling 24 hours. */
    const val MAX_REPLIES_PER_DAY = 10
    const val DAY_MS = 24L * 60L * 60L * 1000L

    /**
     * Canonical form for comparison and hashing: trimmed, lowercased,
     * every run of whitespace collapsed to one space. Unicode spaces
     * (a non-breaking space pasted or typed on some keyboards) count
     * as whitespace — Kotlin's `\s` does not match them, so without
     * the fold a phrase separated by non-breaking spaces read as one
     * long word and could never trigger. Punctuation is kept here;
     * the one keyboard artifact forgiven at verify time (a trailing
     * sentence mark) lives in [matches], so a verifier stored before
     * that forgiveness existed still verifies.
     */
    fun normalize(phrase: String): String =
        phrase.replace(UNICODE_SPACES, " ")
            .trim().lowercase(Locale.ROOT).replace(WHITESPACE, " ")

    /** Why a candidate phrase cannot be saved, or null when it can. */
    enum class PhraseProblem { TOO_FEW_WORDS, TOO_SHORT, TOO_LONG, REPEATED_WORD }

    fun phraseProblem(phrase: String): PhraseProblem? {
        val normalized = normalize(phrase)
        val words = normalized.split(' ').filter { it.isNotEmpty() }
        return when {
            words.size < MIN_WORDS -> PhraseProblem.TOO_FEW_WORDS
            normalized.length < MIN_CHARS -> PhraseProblem.TOO_SHORT
            normalized.length > MAX_CHARS -> PhraseProblem.TOO_LONG
            words.distinct().size == 1 -> PhraseProblem.REPEATED_WORD
            else -> null
        }
    }

    fun isAcceptablePhrase(phrase: String): Boolean = phraseProblem(phrase) == null

    /**
     * Cheap pre-filter before the PBKDF2 verify runs on an incoming
     * SMS: a body that could not be an acceptable phrase (too few
     * words, too short, too long) never pays the hashing cost, so
     * ordinary texts and spam cannot make the receiver burn CPU.
     */
    fun couldBePhrase(body: String): Boolean {
        val normalized = normalize(body)
        if (normalized.length < MIN_CHARS || normalized.length > MAX_CHARS) return false
        return normalized.split(' ').count { it.isNotEmpty() } >= MIN_WORDS
    }

    /** A fresh random phrase, [GENERATED_WORDS] distinct words. */
    fun generatePhrase(random: SecureRandom = SecureRandom()): String {
        val picked = LinkedHashSet<String>()
        while (picked.size < GENERATED_WORDS) {
            picked += WORDS[random.nextInt(WORDS.size)]
        }
        return picked.joinToString(" ")
    }

    /** Salted PBKDF2 verifier for [phrase]; store salt + hash + iterations. */
    fun hashPhrase(
        phrase: String,
        salt: ByteArray,
        iterations: Int = PBKDF2_ITERATIONS,
    ): ByteArray {
        val spec = PBEKeySpec(
            normalize(phrase).toCharArray(),
            salt,
            iterations,
            HASH_BYTES * 8,
        )
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            .generateSecret(spec).encoded
    }

    fun newSalt(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(SALT_BYTES).also { random.nextBytes(it) }

    /**
     * Constant-time verify of a candidate body against the stored
     * verifier. Exact after [normalize], plus ONE forgiven variant
     * for artifacts the sending keyboard adds on its own — smart
     * quotes/apostrophes where the phrase was saved with straight
     * ones, zero-width characters, and a single trailing sentence
     * mark (the double-space-to-period shortcut ends many typed
     * phrases with a full stop the owner never chose). The variant
     * is only hashed when the body actually carries such an
     * artifact, so an ordinary text still pays one PBKDF2. This
     * forgives presentation, never content: an extra word, a
     * changed word, or internal punctuation still fails, and a
     * phrase saved WITH a trailing mark or smart quote still
     * verifies through the exact candidate.
     */
    fun matches(
        candidateBody: String,
        salt: ByteArray,
        expectedHash: ByteArray,
        iterations: Int,
    ): Boolean {
        if (!couldBePhrase(candidateBody)) return false
        val exact = hashPhrase(candidateBody, salt, iterations)
        if (MessageDigest.isEqual(exact, expectedHash)) return true
        val folded = foldKeyboardArtifacts(candidateBody)
        if (folded == candidateBody || !couldBePhrase(folded)) return false
        val variant = hashPhrase(folded, salt, iterations)
        return MessageDigest.isEqual(variant, expectedHash)
    }

    /** [body] with keyboard-added presentation artifacts folded away. */
    private fun foldKeyboardArtifacts(body: String): String {
        val folded = StringBuilder(body.length)
        for (ch in body) {
            when (ch) {
                '\u2018', '\u2019', '\u201A', '\u201B' -> folded.append('\'')
                '\u201C', '\u201D', '\u201E', '\u201F' -> folded.append('"')
                '\u200B', '\uFEFF', '\u2060' -> Unit
                else -> folded.append(ch)
            }
        }
        return folded.toString().trimEnd().trimEnd('.', '!', '?', '\u2026')
    }

    /**
     * Whether a reply may go out now, given the timestamps of past
     * replies (epoch ms, any order). Both bounds must pass.
     */
    fun replyAllowed(pastReplyTimesMs: List<Long>, nowMs: Long): Boolean {
        val recent = pastReplyTimesMs.filter { nowMs - it in 0 until DAY_MS }
        if (recent.size >= MAX_REPLIES_PER_DAY) return false
        val last = recent.maxOrNull() ?: return true
        return nowMs - last >= MIN_REPLY_INTERVAL_MS
    }

    /** Past reply times still inside the rolling day, for persistence pruning. */
    fun pruneReplyTimes(pastReplyTimesMs: List<Long>, nowMs: Long): List<Long> =
        pastReplyTimesMs.filter { nowMs - it in 0 until DAY_MS }.sorted()

    /**
     * The trigger decision, in one place so every gate is pinned by a
     * test: the feature must be enabled, Pro must be active (a lapse
     * disables it even though the phrase hash is kept), this device
     * must be the hub (a client has no SIM and never answers), the
     * body must match exactly, and the rate limit must allow a reply.
     */
    enum class Decision { REPLY, IGNORE }

    /**
     * Why a text that DID match the exact phrase did or did not get a
     * reply. Recorded locally for the setup screen only (never sent
     * anywhere, never shown to the sender — a wrong phrase still gets
     * silence, so this is not a guessing oracle). Without it, a
     * matched phrase blocked by a gate was indistinguishable from a
     * phrase that never arrived (Kristin 2026-12-28: "nothing
     * happened", with no way to tell which gate said no).
     */
    enum class AttemptOutcome {
        REPLIED,
        REPLIED_LOCATION_UNAVAILABLE,
        SEND_FAILED,
        RATE_LIMITED,
        ALREADY_REPLIED_RECENTLY,
        NOT_PRO,
        CLIENT_MODE,
        DISABLED,
    }

    /** The gate outcome for a matched phrase, in gate order. */
    fun attemptOutcome(
        enabled: Boolean,
        isPro: Boolean,
        isClientMode: Boolean,
        pastReplyTimesMs: List<Long>,
        nowMs: Long,
    ): AttemptOutcome = when {
        !enabled -> AttemptOutcome.DISABLED
        !isPro -> AttemptOutcome.NOT_PRO
        isClientMode -> AttemptOutcome.CLIENT_MODE
        !replyAllowed(pastReplyTimesMs, nowMs) -> AttemptOutcome.RATE_LIMITED
        else -> AttemptOutcome.REPLIED
    }

    fun decide(
        enabled: Boolean,
        isPro: Boolean,
        isClientMode: Boolean,
        phraseMatches: Boolean,
        pastReplyTimesMs: List<Long>,
        nowMs: Long,
    ): Decision = when {
        !phraseMatches -> Decision.IGNORE
        attemptOutcome(enabled, isPro, isClientMode, pastReplyTimesMs, nowMs) ==
            AttemptOutcome.REPLIED -> Decision.REPLY
        else -> Decision.IGNORE
    }

    private val WHITESPACE = Regex("\\s+")

    /** Unicode space separators Kotlin's `\s` does not match. */
    private val UNICODE_SPACES = Regex("[\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000]")

    // Generator word list: short, unambiguous, easy to type from a
    // borrowed phone. 128 words, 5 picked distinct.
    private val WORDS = listOf(
        "amber", "anchor", "apple", "arrow", "aspen", "atlas", "autumn", "baker",
        "bamboo", "banjo", "basil", "beacon", "birch", "biscuit", "blanket", "breeze",
        "bridge", "brook", "butter", "cabin", "cactus", "candle", "canyon", "carpet",
        "cedar", "chalk", "cherry", "chestnut", "cinder", "clover", "cobalt", "compass",
        "copper", "coral", "cotton", "cricket", "crystal", "daisy", "dawn", "delta",
        "desert", "dolphin", "domino", "dragon", "drift", "eagle", "ember", "falcon",
        "fern", "fiddle", "fjord", "flannel", "flint", "forest", "frost", "garden",
        "garnet", "ginger", "glacier", "granite", "harbor", "harvest", "hazel", "heron",
        "hickory", "honey", "horizon", "indigo", "iris", "iron", "ivory", "jasper",
        "juniper", "karma", "kayak", "kettle", "lagoon", "lantern", "larch", "laurel",
        "lava", "lemon", "lilac", "linen", "lion", "lotus", "lumber", "magnet",
        "mango", "maple", "marble", "meadow", "meridian", "mesa", "mint", "mist",
        "mocha", "moss", "nectar", "north", "oak", "oasis", "ocean", "olive",
        "onyx", "opal", "orchard", "otter", "paddle", "palm", "paper", "pebble",
        "pepper", "pine", "pioneer", "plum", "pond", "prairie", "quartz", "quilt",
        "rain", "raven", "reed", "ridge", "river", "robin", "rocket", "saddle",
        "sage", "sail", "salmon", "sand", "sapphire", "sequoia", "shadow", "shell",
        "sierra", "silver", "skylark", "slate", "snow", "solar", "sparrow", "spruce",
        "stone", "storm", "summit", "sunset", "tamarind", "teak", "thistle", "tide",
        "timber", "topaz", "tundra", "turtle", "umber", "valley", "velvet", "violet",
        "walnut", "wander", "willow", "winter", "wren", "yellow", "yonder", "zephyr",
    )
}

/** One location reading for the reply text. */
data class LostPhoneFix(
    val latitude: Double,
    val longitude: Double,
    /** Accuracy radius in metres, null when the system gives none. */
    val accuracyMetres: Float?,
    /** When the fix was taken, epoch ms. */
    val fixTimeMs: Long,
)

/**
 * The reply SMS text. ASCII only (GSM-7, so one segment holds 160
 * chars), coordinates at five decimals, accuracy stated honestly,
 * a maps link in the lost phone's Appearance Maps provider
 * (Kristin, 2026-12-31 — the owner's setting shapes the link the
 * recipient receives), battery when known. A stale fix says how
 * old it is; no fix at all says location is unavailable instead
 * of inventing one.
 */
object LostPhoneReply {

    /** Every reply starts with this; the receive side keys on it. */
    const val PREFIX = "Relay lost phone:"

    /**
     * Whether [body] is a Lost Phone location reply. The receive
     * side exempts these from the peer-left-Relay fallback: the
     * reply is machine-sent plain SMS when the encrypted route
     * was unavailable, and must never deactivate the session or
     * hide behind a DEACTIVATED notice.
     */
    fun isReply(body: String): Boolean = body.startsWith(PREFIX)

    fun format(
        fix: LostPhoneFix?,
        nowMs: Long,
        timeLabel: String,
        batteryPercent: Int?,
        mapsProvider: MapsProvider = MapsProvider.SYSTEM_DEFAULT,
    ): String {
        val battery = batteryPercent?.let { " batt $it%" } ?: ""
        if (fix == null) {
            return "$PREFIX location unavailable $timeLabel$battery"
        }
        val lat = String.format(Locale.ROOT, "%.5f", fix.latitude)
        val lon = String.format(Locale.ROOT, "%.5f", fix.longitude)
        val accuracy = fix.accuracyMetres?.let { metres ->
            if (metres >= 1000f) {
                " +/-${ceil(metres / 1000f).toInt()}km"
            } else {
                " +/-${metres.roundToInt()}m"
            }
        } ?: ""
        val ageMs = nowMs - fix.fixTimeMs
        val age = if (ageMs > FRESH_MS) " last known ${ageLabel(ageMs)} ago" else ""
        val link = mapsLink(mapsProvider, lat, lon)
        return "$PREFIX $lat,$lon$accuracy $timeLabel$age$battery $link"
    }

    /** Provider link for [lat]/[lon] (already 5-decimal strings). */
    fun mapsLink(provider: MapsProvider, lat: String, lon: String): String =
        when (provider) {
            // Universal: recipient's own maps app resolves it.
            MapsProvider.SYSTEM_DEFAULT -> "geo:$lat,$lon?q=$lat,$lon"
            MapsProvider.GOOGLE_MAPS ->
                "https://www.google.com/maps/search/?api=1&query=$lat,$lon"
            MapsProvider.APPLE_MAPS ->
                "https://maps.apple.com/?ll=$lat,$lon&q=$lat,$lon"
            MapsProvider.OPENSTREETMAP ->
                "https://www.openstreetmap.org/?mlat=$lat&mlon=$lon" +
                    "#map=16/$lat/$lon"
        }

    /** GSM-7 segment count for [text] (160 chars single, 153 concatenated). */
    fun gsmSegments(text: String): Int = when {
        text.length <= 160 -> 1
        else -> ceil(text.length / 153.0).toInt()
    }

    private fun ageLabel(ageMs: Long): String {
        val minutes = ageMs / 60_000L
        return when {
            minutes < 60 -> "${minutes}m"
            minutes < 24 * 60 -> "${minutes / 60}h"
            else -> "${minutes / (24 * 60)}d"
        }
    }

    /** A fix younger than this is presented as current, without an age. */
    const val FRESH_MS = 5L * 60L * 1000L
}
