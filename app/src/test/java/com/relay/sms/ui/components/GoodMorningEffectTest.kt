/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 good morning trigger phrases, whole-word matching. */
class GoodMorningEffectTest {

    @Test
    fun `all keywords and phrases trigger`() {
        assertThat(goodMorningTrigger("Good morning!")).isTrue()
        assertThat(goodMorningTrigger("GM")).isTrue()
        assertThat(goodMorningTrigger("morning")).isTrue()
        assertThat(goodMorningTrigger("Rise and shine")).isTrue()
        assertThat(goodMorningTrigger("Top of the morning to you")).isTrue()
        assertThat(goodMorningTrigger("wake up")).isTrue()
        assertThat(goodMorningTrigger("Have a great day")).isTrue()
        assertThat(goodMorningTrigger("good day")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(goodMorningTrigger("goodness gracious")).isFalse()
        assertThat(goodMorningTrigger("see you tomorrow")).isFalse()
        assertThat(goodMorningTrigger("")).isFalse()
    }
}
