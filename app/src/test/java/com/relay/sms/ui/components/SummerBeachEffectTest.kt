/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-28 — Summer/Beach triggers are every keyword and
 * phrase in the effect file she supplied, whole-word.
 */
class SummerBeachEffectTest {

    @Test
    fun `every phrase from her file triggers`() {
        assertThat(summerTrigger("Happy Summer!")).isTrue()
        assertThat(summerTrigger("summer vacation plans")).isTrue()
        assertThat(summerTrigger("going to the beach tomorrow")).isTrue()
        assertThat(summerTrigger("beach day")).isTrue()
        assertThat(summerTrigger("our beach trip")).isTrue()
        assertThat(summerTrigger("pool party saturday")).isTrue()
        assertThat(summerTrigger("beach")).isTrue()
        assertThat(summerTrigger("summer")).isTrue()
        assertThat(summerTrigger("the ocean")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(summerTrigger("summertime")).isFalse()
        assertThat(summerTrigger("beaches")).isFalse()
        assertThat(summerTrigger("oceanic")).isFalse()
        assertThat(summerTrigger("pool")).isFalse()
        assertThat(summerTrigger("see you tomorrow")).isFalse()
        assertThat(summerTrigger("")).isFalse()
    }

    @Test
    fun `summer phrases fire only the summer effect`() {
        assertThat(messageEffectsFor("Happy Summer!"))
            .containsExactly(MessageEffectKind.SUMMER_BEACH)
        assertThat(messageEffectsFor("pool party"))
            .containsExactly(MessageEffectKind.SUMMER_BEACH)
        assertThat(messageEffectsFor("going to the beach"))
            .containsExactly(MessageEffectKind.SUMMER_BEACH)
    }
}
