/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 fireworks trigger phrases, whole-word matching. */
class FireworksEffectTest {

    @Test
    fun `her phrases trigger`() {
        assertThat(fireworksTrigger("Happy New Year!")).isTrue()
        assertThat(fireworksTrigger("fireworks tonight")).isTrue()
        assertThat(fireworksTrigger("Boom")).isTrue()
        assertThat(fireworksTrigger("lets celebrate")).isTrue()
        assertThat(fireworksTrigger("4th of July plans?")).isTrue()
        assertThat(fireworksTrigger("Independence Day")).isTrue()
        assertThat(fireworksTrigger("Congratulations!")).isTrue()
        assertThat(fireworksTrigger("congrats on the win")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(fireworksTrigger("boomerang")).isFalse()
        assertThat(fireworksTrigger("celebrated yesterday")).isFalse()
        assertThat(fireworksTrigger("congratsy")).isFalse()
        assertThat(fireworksTrigger("see you tomorrow")).isFalse()
        assertThat(fireworksTrigger("")).isFalse()
    }
}
