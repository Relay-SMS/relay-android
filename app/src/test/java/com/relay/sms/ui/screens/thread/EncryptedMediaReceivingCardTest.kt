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
 * A Photo preview must never sit above an invisible thread row:
 * pending-key and unclassified-chunk encrypted media show the
 * receiving card until the decrypted bubble / transfer card
 * claims the row (Kristin 2026-12-06).
 */
class EncryptedMediaReceivingCardTest {

    @Test
    fun `pending key shows receiving card`() {
        assertThat(
            shouldShowEncryptedMediaReceivingCard(
                anyKeyPending = true,
                soleEffectiveName = null,
            ),
        ).isTrue()
    }

    @Test
    fun `unclassified chunk shows receiving card`() {
        assertThat(
            shouldShowEncryptedMediaReceivingCard(
                anyKeyPending = false,
                soleEffectiveName = "relay-media-0123456789abcdef-1-of-9.jpg.part",
            ),
        ).isTrue()
    }

    @Test
    fun `ready plain photo does not show receiving card`() {
        assertThat(
            shouldShowEncryptedMediaReceivingCard(
                anyKeyPending = false,
                soleEffectiveName = "photo.jpg",
            ),
        ).isFalse()
    }
}
