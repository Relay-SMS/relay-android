/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 good night trigger phrases, whole-word matching. */
class GoodNightEffectTest {

    @Test
    fun `all keywords and phrases trigger`() {
        assertThat(goodNightTrigger("Good night!")).isTrue()
        assertThat(goodNightTrigger("goodnight")).isTrue()
        assertThat(goodNightTrigger("GN")).isTrue()
        assertThat(goodNightTrigger("Sweet dreams")).isTrue()
        assertThat(goodNightTrigger("nighty night")).isTrue()
        assertThat(goodNightTrigger("Sleep tight")).isTrue()
        assertThat(goodNightTrigger("sleep well")).isTrue()
        assertThat(goodNightTrigger("💤")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(goodNightTrigger("nightmare fuel")).isFalse()
        assertThat(goodNightTrigger("see you tomorrow")).isFalse()
        assertThat(goodNightTrigger("")).isFalse()
    }
}
