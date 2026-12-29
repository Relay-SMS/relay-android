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
 * Kristin 2026-12-28 — Good Friday is its own effect, separate
 * from Easter and Resurrection Day: no Easter or resurrection
 * wording triggers it, and its phrases trigger neither of those.
 */
class GoodFridayEffectTest {

    @Test
    fun `good friday phrases trigger`() {
        assertThat(goodFridayTrigger("Blessed Good Friday")).isTrue()
        assertThat(goodFridayTrigger("Wishing you a blessed Good Friday."))
            .isTrue()
        assertThat(goodFridayTrigger("good friday")).isTrue()
        assertThat(goodFridayTrigger("GOOD FRIDAY!")).isTrue()
        assertThat(goodFridayTrigger("Holy Friday")).isTrue()
        assertThat(goodFridayTrigger("remember the cross today")).isTrue()
        assertThat(goodFridayTrigger("It is finished")).isTrue()
        assertThat(goodFridayTrigger("✝️")).isTrue()
        assertThat(goodFridayTrigger("peaceful day ✝️")).isTrue()
    }

    @Test
    fun `it is finished needs the whole phrase, not an exact message`() {
        // Whole words anywhere in the message, like every other
        // effect: trailing punctuation or more words still count.
        assertThat(goodFridayTrigger("it is finished?")).isTrue()
        assertThat(goodFridayTrigger("\"It is finished.\"")).isTrue()
        assertThat(goodFridayTrigger("it is finished now")).isTrue()
        assertThat(goodFridayTrigger("it is finish")).isFalse()
        assertThat(goodFridayTrigger("its finished")).isFalse()
        assertThat(goodFridayTrigger("finished")).isFalse()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(goodFridayTrigger("good fridays")).isFalse()
        assertThat(goodFridayTrigger("holy fridays")).isFalse()
        assertThat(goodFridayTrigger("blessed friday")).isFalse()
        assertThat(goodFridayTrigger("good monday")).isFalse()
        assertThat(goodFridayTrigger("crossroads")).isFalse()
        assertThat(goodFridayTrigger("the crossroads")).isFalse()
        assertThat(goodFridayTrigger("cross")).isFalse()
        assertThat(goodFridayTrigger("a cross")).isFalse()
        assertThat(goodFridayTrigger("see you tomorrow")).isFalse()
        assertThat(goodFridayTrigger("")).isFalse()
    }

    @Test
    fun `easter and resurrection wording does not trigger good friday`() {
        assertThat(goodFridayTrigger("Happy Easter!")).isFalse()
        assertThat(goodFridayTrigger("Easter Sunday")).isFalse()
        assertThat(goodFridayTrigger("spring is here")).isFalse()
        assertThat(goodFridayTrigger("Happy Resurrection Day")).isFalse()
        assertThat(goodFridayTrigger("He is risen")).isFalse()
        assertThat(goodFridayTrigger("the empty tomb")).isFalse()
    }

    @Test
    fun `good friday, easter and resurrection never cross-fire`() {
        assertThat(messageEffectsFor("Blessed Good Friday"))
            .containsExactly(MessageEffectKind.GOOD_FRIDAY)
        assertThat(messageEffectsFor("good friday"))
            .containsExactly(MessageEffectKind.GOOD_FRIDAY)
        assertThat(messageEffectsFor("Holy Friday"))
            .containsExactly(MessageEffectKind.GOOD_FRIDAY)
        assertThat(messageEffectsFor("the cross"))
            .containsExactly(MessageEffectKind.GOOD_FRIDAY)
        assertThat(messageEffectsFor("It is finished"))
            .containsExactly(MessageEffectKind.GOOD_FRIDAY)
        assertThat(messageEffectsFor("✝️"))
            .containsExactly(MessageEffectKind.GOOD_FRIDAY)
        assertThat(messageEffectsFor("Happy Easter!"))
            .containsExactly(MessageEffectKind.EASTER)
        assertThat(messageEffectsFor("He is risen"))
            .containsExactly(MessageEffectKind.RESURRECTION_DAY)
        assertThat(messageEffectsFor("Happy Resurrection Day"))
            .containsExactly(MessageEffectKind.RESURRECTION_DAY)
        // Both phrases in one message still play both effects;
        // the partition is per phrase, not a suppression.
        assertThat(messageEffectsFor("Good Friday, then happy Easter"))
            .containsExactly(
                MessageEffectKind.GOOD_FRIDAY,
                MessageEffectKind.EASTER,
            )
    }
}
