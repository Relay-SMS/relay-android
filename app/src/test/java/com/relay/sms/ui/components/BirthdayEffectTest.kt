/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 birthday trigger keywords, whole-word matching. */
class BirthdayEffectTest {

    @Test
    fun `all four keywords trigger`() {
        assertThat(birthdayTrigger("Happy Birthday!")).isTrue()
        assertThat(birthdayTrigger("hbd to you")).isTrue()
        assertThat(birthdayTrigger("whose birthday is it")).isTrue()
        assertThat(birthdayTrigger("Bday plans?")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(birthdayTrigger("birthdays are great")).isFalse()
        assertThat(birthdayTrigger("hbday")).isFalse()
        assertThat(birthdayTrigger("see you tomorrow")).isFalse()
        assertThat(birthdayTrigger("")).isFalse()
    }
}
