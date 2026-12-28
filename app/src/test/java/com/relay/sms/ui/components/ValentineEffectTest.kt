/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 Valentine trigger keywords, whole-word matching. */
class ValentineEffectTest {

    @Test
    fun `all keywords and phrases trigger`() {
        assertThat(valentineTrigger("Happy Valentine's Day!")).isTrue()
        assertThat(valentineTrigger("happy valentines day")).isTrue()
        assertThat(valentineTrigger("I love you")).isTrue()
        assertThat(valentineTrigger("love you")).isTrue()
        assertThat(valentineTrigger("Be my valentine?")).isTrue()
        assertThat(valentineTrigger("XOXO")).isTrue()
        assertThat(valentineTrigger("my valentine")).isTrue()
        assertThat(valentineTrigger("a heart for you")).isTrue()
        assertThat(valentineTrigger("Hearts everywhere")).isTrue()
        assertThat(valentineTrigger("so much love")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(valentineTrigger("lovely gloves")).isFalse()
        assertThat(valentineTrigger("heartfelt thanks")).isFalse()
        assertThat(valentineTrigger("see you tomorrow")).isFalse()
        assertThat(valentineTrigger("")).isFalse()
    }
}
