/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 Father's Day trigger keywords, whole-word matching. */
class FathersDayEffectTest {

    @Test
    fun `all keywords and phrases trigger`() {
        assertThat(fathersDayTrigger("Happy Father's Day!")).isTrue()
        assertThat(fathersDayTrigger("happy fathers day")).isTrue()
        assertThat(fathersDayTrigger("Father's Day")).isTrue()
        assertThat(fathersDayTrigger("Love you Dad")).isTrue()
        assertThat(fathersDayTrigger("best dad ever")).isTrue()
        assertThat(fathersDayTrigger("Thanks Dad")).isTrue()
        assertThat(fathersDayTrigger("thank you dad")).isTrue()
        assertThat(fathersDayTrigger("hi dad")).isTrue()
        assertThat(fathersDayTrigger("papa")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(fathersDayTrigger("daddy")).isFalse()
        assertThat(fathersDayTrigger("papaya")).isFalse()
        assertThat(fathersDayTrigger("see you tomorrow")).isFalse()
        assertThat(fathersDayTrigger("")).isFalse()
    }
}
