/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.lostphone

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.settings.MapsProvider
import org.junit.jupiter.api.Test
import java.security.SecureRandom

class LostPhonePolicyTest {

    private val phrase = "correct horse battery staple"

    @Test
    fun `normalize trims lowercases and collapses whitespace`() {
        assertThat(LostPhonePolicy.normalize("  Correct   Horse\nBattery  Staple "))
            .isEqualTo(phrase)
    }

    @Test
    fun `acceptable phrase needs four words and twenty characters`() {
        assertThat(LostPhonePolicy.isAcceptablePhrase(phrase)).isTrue()
        assertThat(LostPhonePolicy.phraseProblem("only three words"))
            .isEqualTo(LostPhonePolicy.PhraseProblem.TOO_FEW_WORDS)
        assertThat(LostPhonePolicy.phraseProblem("a b c d e f"))
            .isEqualTo(LostPhonePolicy.PhraseProblem.TOO_SHORT)
        assertThat(LostPhonePolicy.phraseProblem("echo echo echo echo echo"))
            .isEqualTo(LostPhonePolicy.PhraseProblem.REPEATED_WORD)
        assertThat(LostPhonePolicy.phraseProblem("word ".repeat(40)))
            .isEqualTo(LostPhonePolicy.PhraseProblem.TOO_LONG)
    }

    @Test
    fun `generated phrase is acceptable with distinct words`() {
        repeat(50) {
            val generated = LostPhonePolicy.generatePhrase(SecureRandom())
            assertThat(LostPhonePolicy.isAcceptablePhrase(generated)).isTrue()
            val words = generated.split(' ')
            assertThat(words).hasSize(LostPhonePolicy.GENERATED_WORDS)
            assertThat(words.distinct()).hasSize(words.size)
        }
    }

    @Test
    fun `hash verifies exact normalized phrase only`() {
        val salt = LostPhonePolicy.newSalt()
        val hash = LostPhonePolicy.hashPhrase(phrase, salt, iterations = 1_000)
        assertThat(LostPhonePolicy.matches(phrase, salt, hash, 1_000)).isTrue()
        assertThat(LostPhonePolicy.matches("  CORRECT horse   battery staple ", salt, hash, 1_000))
            .isTrue()
        // Exact match only: contains, prefix, suffix and near-miss all fail.
        assertThat(LostPhonePolicy.matches("please $phrase now", salt, hash, 1_000)).isFalse()
        assertThat(LostPhonePolicy.matches("$phrase please", salt, hash, 1_000)).isFalse()
        assertThat(LostPhonePolicy.matches("correct horse battery staples", salt, hash, 1_000))
            .isFalse()
        assertThat(LostPhonePolicy.matches("wrong phrase entirely here", salt, hash, 1_000))
            .isFalse()
        assertThat(LostPhonePolicy.matches("hi", salt, hash, 1_000)).isFalse()
    }

    @Test
    fun `hash verifies keyboard artifacts but never changed content`() {
        val salt = LostPhonePolicy.newSalt()
        val hash = LostPhonePolicy.hashPhrase(phrase, salt, iterations = 1_000)
        // Double-space-to-period on the sending keyboard.
        assertThat(LostPhonePolicy.matches("$phrase.", salt, hash, 1_000)).isTrue()
        assertThat(LostPhonePolicy.matches("$phrase!", salt, hash, 1_000)).isTrue()
        // Non-breaking spaces between the words.
        assertThat(
            LostPhonePolicy.matches(phrase.replace(' ', '\u00A0'), salt, hash, 1_000),
        ).isTrue()
        // A trailing mark forgives presentation only: extra words
        // and changed words still fail, with or without the mark.
        assertThat(LostPhonePolicy.matches("$phrase please.", salt, hash, 1_000)).isFalse()
        assertThat(
            LostPhonePolicy.matches("correct horse battery staples.", salt, hash, 1_000),
        ).isFalse()
    }

    @Test
    fun `smart quotes verify against a straight-quote phrase and vice versa`() {
        val straight = "don't tell anyone the secret words"
        val salt = LostPhonePolicy.newSalt()
        val hash = LostPhonePolicy.hashPhrase(straight, salt, iterations = 1_000)
        assertThat(
            LostPhonePolicy.matches("don\u2019t tell anyone the secret words", salt, hash, 1_000),
        ).isTrue()
        // Saved with the smart quote (setup-field autocorrect), the
        // exact candidate still verifies.
        val smartHash = LostPhonePolicy.hashPhrase(
            "don\u2019t tell anyone the secret words",
            salt,
            iterations = 1_000,
        )
        assertThat(
            LostPhonePolicy.matches("don\u2019t tell anyone the secret words", salt, smartHash, 1_000),
        ).isTrue()
    }

    @Test
    fun `different salt gives different hash`() {
        val a = LostPhonePolicy.hashPhrase(phrase, ByteArray(16) { 1 }, iterations = 1_000)
        val b = LostPhonePolicy.hashPhrase(phrase, ByteArray(16) { 2 }, iterations = 1_000)
        assertThat(a).isNotEqualTo(b)
    }

    @Test
    fun `rate limit enforces interval and daily cap`() {
        val now = 1_000_000_000L
        assertThat(LostPhonePolicy.replyAllowed(emptyList(), now)).isTrue()
        assertThat(LostPhonePolicy.replyAllowed(listOf(now - 60_000), now)).isFalse()
        assertThat(
            LostPhonePolicy.replyAllowed(
                listOf(now - LostPhonePolicy.MIN_REPLY_INTERVAL_MS),
                now,
            ),
        ).isTrue()
        val tenToday = (1..10).map { now - it * LostPhonePolicy.MIN_REPLY_INTERVAL_MS }
        assertThat(LostPhonePolicy.replyAllowed(tenToday, now)).isFalse()
        // Yesterday's replies no longer count.
        val tenYesterday = (1..10).map { now - LostPhonePolicy.DAY_MS - it * 60_000L }
        assertThat(LostPhonePolicy.replyAllowed(tenYesterday, now)).isTrue()
        assertThat(LostPhonePolicy.pruneReplyTimes(tenYesterday + now, now))
            .containsExactly(now)
    }

    @Test
    fun `decision requires enabled pro hub match and rate headroom`() {
        val now = 1_000_000_000L
        fun decide(
            enabled: Boolean = true,
            isPro: Boolean = true,
            isClientMode: Boolean = false,
            phraseMatches: Boolean = true,
            past: List<Long> = emptyList(),
        ) = LostPhonePolicy.decide(enabled, isPro, isClientMode, phraseMatches, past, now)

        assertThat(decide()).isEqualTo(LostPhonePolicy.Decision.REPLY)
        assertThat(decide(enabled = false)).isEqualTo(LostPhonePolicy.Decision.IGNORE)
        // Pro downgrade disables even with a stored phrase.
        assertThat(decide(isPro = false)).isEqualTo(LostPhonePolicy.Decision.IGNORE)
        assertThat(decide(isClientMode = true)).isEqualTo(LostPhonePolicy.Decision.IGNORE)
        assertThat(decide(phraseMatches = false)).isEqualTo(LostPhonePolicy.Decision.IGNORE)
        assertThat(decide(past = listOf(now - 1_000)))
            .isEqualTo(LostPhonePolicy.Decision.IGNORE)
    }

    @Test
    fun `attempt outcome names the blocking gate`() {
        val now = 1_000_000_000L
        fun outcome(
            enabled: Boolean = true,
            isPro: Boolean = true,
            isClientMode: Boolean = false,
            past: List<Long> = emptyList(),
        ) = LostPhonePolicy.attemptOutcome(enabled, isPro, isClientMode, past, now)

        assertThat(outcome()).isEqualTo(LostPhonePolicy.AttemptOutcome.REPLIED)
        assertThat(outcome(enabled = false))
            .isEqualTo(LostPhonePolicy.AttemptOutcome.DISABLED)
        assertThat(outcome(isPro = false))
            .isEqualTo(LostPhonePolicy.AttemptOutcome.NOT_PRO)
        assertThat(outcome(isClientMode = true))
            .isEqualTo(LostPhonePolicy.AttemptOutcome.CLIENT_MODE)
        assertThat(outcome(past = listOf(now - 1_000)))
            .isEqualTo(LostPhonePolicy.AttemptOutcome.RATE_LIMITED)
    }

    @Test
    fun `reply format fresh fix fits one segment`() {
        val now = 1_000_000_000L
        val text = LostPhoneReply.format(
            fix = LostPhoneFix(40.123456, -73.123456, 12f, now - 60_000),
            nowMs = now,
            timeLabel = "11:42 AM",
            batteryPercent = 39,
        )
        assertThat(text).contains("40.12346,-73.12346")
        assertThat(text).contains("+/-12m")
        assertThat(text).contains("batt 39%")
        assertThat(text).contains("geo:40.12346,-73.12346?q=40.12346,-73.12346")
        assertThat(text).doesNotContain("last known")
        assertThat(LostPhoneReply.gsmSegments(text)).isEqualTo(1)
        assertThat(text.all { it.code < 128 }).isTrue()
    }

    @Test
    fun `reply format stale fix states age and coarse accuracy`() {
        val now = 1_000_000_000L
        val text = LostPhoneReply.format(
            fix = LostPhoneFix(40.0, -73.0, 2_500f, now - 25 * 60_000L),
            nowMs = now,
            timeLabel = "11:42 AM",
            batteryPercent = null,
        )
        assertThat(text).contains("+/-3km")
        assertThat(text).contains("last known 25m ago")
        assertThat(text).doesNotContain("batt")
    }

    @Test
    fun `reply format unavailable never invents coordinates`() {
        val text = LostPhoneReply.format(
            fix = null,
            nowMs = 1_000_000_000L,
            timeLabel = "11:42 AM",
            batteryPercent = 39,
        )
        assertThat(text).isEqualTo(
            "Relay lost phone: location unavailable 11:42 AM batt 39%",
        )
        assertThat(LostPhoneReply.gsmSegments(text)).isEqualTo(1)
    }

    @Test
    fun `reply link follows maps provider`() {
        val now = 1_000_000_000L
        fun link(provider: MapsProvider) = LostPhoneReply.format(
            fix = LostPhoneFix(40.123456, -73.123456, 12f, now),
            nowMs = now,
            timeLabel = "11:42 AM",
            batteryPercent = null,
            mapsProvider = provider,
        )
        assertThat(link(MapsProvider.SYSTEM_DEFAULT))
            .contains("geo:40.12346,-73.12346?q=40.12346,-73.12346")
        assertThat(link(MapsProvider.GOOGLE_MAPS)).contains(
            "https://www.google.com/maps/search/?api=1" +
                "&query=40.12346,-73.12346",
        )
        assertThat(link(MapsProvider.APPLE_MAPS)).contains(
            "https://maps.apple.com/?ll=40.12346,-73.12346" +
                "&q=40.12346,-73.12346",
        )
        assertThat(link(MapsProvider.OPENSTREETMAP)).contains(
            "https://www.openstreetmap.org/?mlat=40.12346" +
                "&mlon=-73.12346#map=16/40.12346/-73.12346",
        )
        // Coordinates/accuracy/time unchanged across providers.
        for (provider in MapsProvider.entries) {
            assertThat(link(provider))
                .contains("40.12346,-73.12346 +/-12m 11:42 AM")
        }
    }

    @Test
    fun `reply prefix recognized for deactivation exemption`() {
        assertThat(LostPhoneReply.isReply("Relay lost phone: 40.0,-75.0")).isTrue()
        assertThat(LostPhoneReply.isReply("Relay lost phone")).isFalse()
        assertThat(LostPhoneReply.isReply("hello there")).isFalse()
    }
}
