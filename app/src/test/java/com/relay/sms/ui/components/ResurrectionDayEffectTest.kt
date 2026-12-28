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
 * Kristin 2026-12-28 — Resurrection Day is its own effect, separate
 * from Easter: no Easter wording triggers it, and the resurrection
 * phrases no longer trigger Easter.
 */
class ResurrectionDayEffectTest {

    @Test
    fun `resurrection phrases trigger`() {
        assertThat(resurrectionTrigger("Happy Resurrection Day!")).isTrue()
        assertThat(resurrectionTrigger("resurrection day")).isTrue()
        assertThat(resurrectionTrigger("He is risen")).isTrue()
        assertThat(resurrectionTrigger("he has risen indeed")).isTrue()
        assertThat(resurrectionTrigger("risen")).isTrue()
        assertThat(resurrectionTrigger("the empty tomb")).isTrue()
    }

    @Test
    fun `easter wording does not trigger resurrection`() {
        assertThat(resurrectionTrigger("Happy Easter!")).isFalse()
        assertThat(resurrectionTrigger("Easter Sunday")).isFalse()
        assertThat(resurrectionTrigger("easter")).isFalse()
        assertThat(resurrectionTrigger("spring is here")).isFalse()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(resurrectionTrigger("risenup")).isFalse()
        assertThat(resurrectionTrigger("resurrections")).isFalse()
        assertThat(resurrectionTrigger("see you tomorrow")).isFalse()
        assertThat(resurrectionTrigger("")).isFalse()
    }

    @Test
    fun `easter and resurrection never both fire for one phrase`() {
        assertThat(messageEffectsFor("Happy Easter!"))
            .containsExactly(MessageEffectKind.EASTER)
        assertThat(messageEffectsFor("easter"))
            .containsExactly(MessageEffectKind.EASTER)
        assertThat(messageEffectsFor("He is risen"))
            .containsExactly(MessageEffectKind.RESURRECTION_DAY)
        assertThat(messageEffectsFor("Happy Resurrection Day"))
            .containsExactly(MessageEffectKind.RESURRECTION_DAY)
        assertThat(messageEffectsFor("empty tomb"))
            .containsExactly(MessageEffectKind.RESURRECTION_DAY)
    }
}
