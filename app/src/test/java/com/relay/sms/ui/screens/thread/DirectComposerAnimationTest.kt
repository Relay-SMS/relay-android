/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-30 — the Relay direct composer choreography plays
 * only on the transition into direct while the thread is open:
 * never on recomposition, never on re-entering an already-direct
 * thread (first composition, or the entry-hydration flip inside the
 * settle grace), and leaving direct gets the quiet fallback.
 */
class DirectComposerAnimationTest {

    @Test fun `first composition never animates, direct or not`() {
        assertThat(directComposerTransition(null, current = true, 0L))
            .isEqualTo(DirectComposerTransition.None)
        assertThat(directComposerTransition(null, current = false, 0L))
            .isEqualTo(DirectComposerTransition.None)
    }

    @Test fun `entry hydration flip inside the grace does not animate`() {
        assertThat(
            directComposerTransition(
                previous = false,
                current = true,
                millisSinceFirstComposition = DIRECT_COMPOSER_SETTLE_MS,
            ),
        ).isEqualTo(DirectComposerTransition.None)
    }

    @Test fun `connecting while the thread is open plays the choreography`() {
        assertThat(
            directComposerTransition(
                previous = false,
                current = true,
                millisSinceFirstComposition = DIRECT_COMPOSER_SETTLE_MS + 1,
            ),
        ).isEqualTo(DirectComposerTransition.EnterDirect)
    }

    @Test fun `staying direct or staying on SMS does nothing`() {
        assertThat(directComposerTransition(true, current = true, 60_000L))
            .isEqualTo(DirectComposerTransition.None)
        assertThat(directComposerTransition(false, current = false, 60_000L))
            .isEqualTo(DirectComposerTransition.None)
    }

    @Test fun `dropping out of direct gets the quiet fallback`() {
        assertThat(directComposerTransition(true, current = false, 60_000L))
            .isEqualTo(DirectComposerTransition.ExitDirect)
        assertThat(directComposerTransition(true, current = false, 100L))
            .isEqualTo(DirectComposerTransition.ExitDirect)
    }
}
