/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The first-text marker codec: marking replaces exactly the first
 * letter with its mathematical sans-serif lookalike, normalization
 * restores it, and unsuitable bodies are refused (so the one-time
 * claim is not consumed by a URL or a code).
 */
class FirstTextMarkerTest {

    @Test
    fun `marks the first capital letter`() {
        assertThat(FirstTextMarker.mark("Hi there")).isEqualTo("𝖧i there")
    }

    @Test
    fun `marks the first small letter`() {
        assertThat(FirstTextMarker.mark("hello")).isEqualTo("𝗁ello")
    }

    @Test
    fun `marks a one-word greeting with punctuation`() {
        assertThat(FirstTextMarker.mark("Hi!")).isEqualTo("𝖧i!")
        assertThat(FirstTextMarker.mark("OK")).isEqualTo("𝖮K")
        assertThat(FirstTextMarker.mark("I am here")).isEqualTo("𝖨 am here")
    }

    @Test
    fun `normalize restores the ordinary letter`() {
        assertThat(FirstTextMarker.normalize("𝖧i there")).isEqualTo("Hi there")
        assertThat(FirstTextMarker.normalize("𝗁ello")).isEqualTo("hello")
        assertThat(FirstTextMarker.normalize("𝖹oo")).isEqualTo("Zoo")
        assertThat(FirstTextMarker.normalize("𝗓oo")).isEqualTo("zoo")
    }

    @Test
    fun `round trip is identity for every letter`() {
        for (letter in 'A'..'Z') {
            val body = "$letter${letter.lowercase()} test"
            assertThat(FirstTextMarker.normalize(FirstTextMarker.mark(body)!!))
                .isEqualTo(body)
        }
        for (letter in 'a'..'z') {
            val body = "$letter${letter.uppercase()} test"
            assertThat(FirstTextMarker.normalize(FirstTextMarker.mark(body)!!))
                .isEqualTo(body)
        }
    }

    @Test
    fun `unmarked bodies do not normalize`() {
        assertThat(FirstTextMarker.normalize("Hi there")).isNull()
        assertThat(FirstTextMarker.normalize("")).isNull()
        assertThat(FirstTextMarker.normalize("1234")).isNull()
        assertThat(FirstTextMarker.isMarked("Hi")).isFalse()
        assertThat(FirstTextMarker.isMarked("𝖧i")).isTrue()
    }

    @Test
    fun `unsuitable bodies are refused`() {
        // URLs, domains, file names, codes, quotes, digits, emoji:
        // marking would damage them or look wrong.
        assertThat(FirstTextMarker.mark("https://example.com")).isNull()
        assertThat(FirstTextMarker.mark("www.example.com")).isNull()
        assertThat(FirstTextMarker.mark("example.com is down")).isNull()
        assertThat(FirstTextMarker.mark("A1 sauce")).isNull()
        assertThat(FirstTextMarker.mark("\"quoted\"")).isNull()
        assertThat(FirstTextMarker.mark("123456 is your code")).isNull()
        assertThat(FirstTextMarker.mark("❤️")).isNull()
        assertThat(FirstTextMarker.mark("")).isNull()
        assertThat(FirstTextMarker.mark(" hi")).isNull()
    }

    @Test
    fun `already marked body is not marked again`() {
        assertThat(FirstTextMarker.mark("𝖧i there")).isNull()
    }
}
