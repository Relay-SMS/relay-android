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
 * Kristin 2026-12-28 — Winter triggers are every keyword and phrase
 * in the effect file she supplied, whole-word. Snow wording plays
 * Winter only, never Christmas too.
 */
class WinterEffectTest {

    @Test
    fun `every phrase from her file triggers`() {
        assertThat(winterTrigger("Happy Winter!")).isTrue()
        assertThat(winterTrigger("winter wonderland")).isTrue()
        assertThat(winterTrigger("snow day tomorrow")).isTrue()
        assertThat(winterTrigger("let it snow")).isTrue()
        assertThat(winterTrigger("it's snowing")).isTrue()
        assertThat(winterTrigger("winter")).isTrue()
        assertThat(winterTrigger("snow")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(winterTrigger("snowman")).isFalse()
        assertThat(winterTrigger("snowy")).isFalse()
        assertThat(winterTrigger("winters")).isFalse()
        assertThat(winterTrigger("snowing")).isFalse()
        assertThat(winterTrigger("see you tomorrow")).isFalse()
        assertThat(winterTrigger("")).isFalse()
    }

    @Test
    fun `snow wording fires winter only, christmas wording christmas only`() {
        assertThat(messageEffectsFor("snow"))
            .containsExactly(MessageEffectKind.WINTER)
        assertThat(messageEffectsFor("let it snow"))
            .containsExactly(MessageEffectKind.WINTER)
        assertThat(messageEffectsFor("Happy Winter"))
            .containsExactly(MessageEffectKind.WINTER)
        assertThat(messageEffectsFor("Merry Christmas"))
            .containsExactly(MessageEffectKind.CHRISTMAS)
    }
}
