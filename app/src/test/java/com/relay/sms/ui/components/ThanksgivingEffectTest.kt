/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 Thanksgiving trigger keywords, whole-word matching. */
class ThanksgivingEffectTest {

    @Test
    fun `all keywords and phrases trigger`() {
        assertThat(thanksgivingTrigger("Happy Thanksgiving!")).isTrue()
        assertThat(thanksgivingTrigger("thanksgiving dinner")).isTrue()
        assertThat(thanksgivingTrigger("Turkey Day")).isTrue()
        assertThat(thanksgivingTrigger("so thankful for you")).isTrue()
        assertThat(thanksgivingTrigger("grateful")).isTrue()
        assertThat(thanksgivingTrigger("autumn")).isTrue()
        assertThat(thanksgivingTrigger("fall leaves")).isTrue()
        assertThat(thanksgivingTrigger("happy fall!")).isTrue()
        assertThat(thanksgivingTrigger("Happy Autumn")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(thanksgivingTrigger("thanksgivings")).isFalse()
        assertThat(thanksgivingTrigger("thankfully")).isFalse()
        assertThat(thanksgivingTrigger("autumnal")).isFalse()
        assertThat(thanksgivingTrigger("fall")).isFalse()
        assertThat(thanksgivingTrigger("don't fall down")).isFalse()
        assertThat(thanksgivingTrigger("see you tomorrow")).isFalse()
        assertThat(thanksgivingTrigger("")).isFalse()
    }
}
