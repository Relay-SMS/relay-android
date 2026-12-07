/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.thumbSampleSize
import org.junit.jupiter.api.Test

/**
 * Incoming HD preview/flash (Kristin 2026-12-06): the blurry
 * preview must actually be generated (sampled decode, never a
 * full-size decode that can OOM and silently drop it), and a
 * chunk whose key has not landed must not flash its own
 * pending card during an active transfer.
 */
class HdIncomingPreviewTest {

    @Test
    fun `thumb decode samples large images down toward the preview size`() {
        assertThat(thumbSampleSize(4000, 3000)).isEqualTo(64)
        assertThat(thumbSampleSize(800, 600)).isEqualTo(16)
        assertThat(thumbSampleSize(96, 96)).isEqualTo(2)
        assertThat(thumbSampleSize(48, 48)).isEqualTo(1)
    }

    @Test
    fun `thumb decode samples unknown bounds instead of decoding full size`() {
        assertThat(thumbSampleSize(-1, -1)).isEqualTo(8)
        assertThat(thumbSampleSize(0, 0)).isEqualTo(8)
    }

    @Test
    fun `pending relay-media part suppresses during an active transfer`() {
        assertThat(
            shouldSuppressPendingChunkRow(
                incoming = true,
                encrypted = true,
                soleStoredFileName = "relay-media-0123456789abcdef.bin",
                keyNameKnown = false,
            ),
        ).isTrue()
    }

    @Test
    fun `classified or ordinary rows never suppress`() {
        // Key landed: real classification owns the row.
        assertThat(
            shouldSuppressPendingChunkRow(
                incoming = true,
                encrypted = true,
                soleStoredFileName = "relay-media-0123456789abcdef.bin",
                keyNameKnown = true,
            ),
        ).isFalse()
        // Ordinary attachment, not an encrypted part.
        assertThat(
            shouldSuppressPendingChunkRow(
                incoming = true,
                encrypted = true,
                soleStoredFileName = "photo.jpg",
                keyNameKnown = false,
            ),
        ).isFalse()
        // Outgoing rows are never pending chunks.
        assertThat(
            shouldSuppressPendingChunkRow(
                incoming = false,
                encrypted = true,
                soleStoredFileName = "relay-media-0123456789abcdef.bin",
                keyNameKnown = false,
            ),
        ).isFalse()
    }
}
