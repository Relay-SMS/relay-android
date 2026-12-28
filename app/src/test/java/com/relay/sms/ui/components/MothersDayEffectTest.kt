/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Kristin 2026-12-28 Mother's Day trigger keywords, whole-word matching. */
class MothersDayEffectTest {

    @Test
    fun `all keywords and phrases trigger`() {
        assertThat(mothersDayTrigger("Happy Mother's Day!")).isTrue()
        assertThat(mothersDayTrigger("happy mothers day")).isTrue()
        assertThat(mothersDayTrigger("Mother's Day")).isTrue()
        assertThat(mothersDayTrigger("Love you Mom")).isTrue()
        assertThat(mothersDayTrigger("best mom ever")).isTrue()
        assertThat(mothersDayTrigger("Thanks Mom")).isTrue()
        assertThat(mothersDayTrigger("thank you mom")).isTrue()
        assertThat(mothersDayTrigger("hi mom")).isTrue()
        assertThat(mothersDayTrigger("mama")).isTrue()
    }

    @Test
    fun `substrings and unrelated text do not`() {
        assertThat(mothersDayTrigger("momentum")).isFalse()
        assertThat(mothersDayTrigger("mamasita")).isFalse()
        assertThat(mothersDayTrigger("see you tomorrow")).isFalse()
        assertThat(mothersDayTrigger("")).isFalse()
    }
}
