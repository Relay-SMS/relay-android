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
        assertThat(easterTrigger("Happy Resurrection Day")).isTrue()
        assertThat(easterTrigger("resurrection day")).isTrue()
        assertThat(easterTrigger("He is risen")).isTrue()
        assertThat(easterTrigger("he has risen indeed")).isTrue()
        assertThat(easterTrigger("Easter Sunday")).isTrue()
        assertThat(easterTrigger("easter")).isTrue()
        assertThat(easterTrigger("risen")).isTrue()
        assertThat(easterTrigger("spring is here")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(easterTrigger("springfield")).isFalse()
        assertThat(easterTrigger("easterly winds")).isFalse()
        assertThat(easterTrigger("see you tomorrow")).isFalse()
        assertThat(easterTrigger("")).isFalse()
    }
}
