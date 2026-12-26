/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.theme

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-26 — Material motion, standard scheme, not expressive.
 * These pins keep Relay's mirrored tokens at the published standard values:
 * spatial damping 0.9 (minimal overshoot), effects damping 1.0 (no
 * overshoot in colour or opacity), stiffness stepping down fast to slow.
 */
class RelayMotionTest {

    @Test
    fun `spatial tokens are the standard springs`() {
        assertThat(RelayMotion.fastSpatial<Float>().isSpringWith(0.9f, 1400f)).isTrue()
        assertThat(RelayMotion.defaultSpatial<Float>().isSpringWith(0.9f, 700f)).isTrue()
        assertThat(RelayMotion.slowSpatial<Float>().isSpringWith(0.9f, 300f)).isTrue()
    }

    @Test
    fun `effects tokens are critically damped standard springs`() {
        assertThat(RelayMotion.fastEffects<Float>().isSpringWith(1.0f, 3800f)).isTrue()
        assertThat(RelayMotion.defaultEffects<Float>().isSpringWith(1.0f, 1600f)).isTrue()
        assertThat(RelayMotion.slowEffects<Float>().isSpringWith(1.0f, 800f)).isTrue()
    }
}
