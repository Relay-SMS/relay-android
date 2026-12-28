/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 Christmas trigger keywords, whole-word matching. */
class ChristmasEffectTest {

    @Test
    fun `all keywords and phrases trigger`() {
        assertThat(christmasTrigger("Merry Christmas!")).isTrue()
        assertThat(christmasTrigger("merry christmas everyone")).isTrue()
        assertThat(christmasTrigger("Happy Christmas")).isTrue()
        assertThat(christmasTrigger("christmas dinner at six")).isTrue()
        assertThat(christmasTrigger("CHRISTMAS")).isTrue()
        assertThat(christmasTrigger("xmas")).isTrue()
        assertThat(christmasTrigger("Happy Holidays!")).isTrue()
        assertThat(christmasTrigger("Season's Greetings")).isTrue()
        assertThat(christmasTrigger("seasons greetings")).isTrue()
        // Bare snow wording belongs to the Winter effect now.
        assertThat(christmasTrigger("snow")).isFalse()
        assertThat(christmasTrigger("let it snow tonight")).isFalse()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(christmasTrigger("christmases")).isFalse()
        assertThat(christmasTrigger("christmastime")).isFalse()
        assertThat(christmasTrigger("merry")).isFalse()
        assertThat(christmasTrigger("snowman")).isFalse()
        assertThat(christmasTrigger("snowy")).isFalse()
        assertThat(christmasTrigger("holidays")).isFalse()
        assertThat(christmasTrigger("see you tomorrow")).isFalse()
        assertThat(christmasTrigger("")).isFalse()
    }
}
