/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 Easter trigger keywords, whole-word matching. */
class EasterEffectTest {

    @Test
    fun `all keywords and phrases trigger`() {
        assertThat(easterTrigger("Happy Easter!")).isTrue()
        assertThat(easterTrigger("Easter Sunday")).isTrue()
        assertThat(easterTrigger("easter")).isTrue()
        assertThat(easterTrigger("spring is here")).isTrue()
    }

    @Test
    fun `resurrection phrases belong to the separate effect`() {
        assertThat(easterTrigger("Happy Resurrection Day")).isFalse()
        assertThat(easterTrigger("He is risen")).isFalse()
        assertThat(easterTrigger("risen")).isFalse()
        assertThat(easterTrigger("empty tomb")).isFalse()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(easterTrigger("springfield")).isFalse()
        assertThat(easterTrigger("easterly winds")).isFalse()
        assertThat(easterTrigger("see you tomorrow")).isFalse()
        assertThat(easterTrigger("")).isFalse()
    }
}
