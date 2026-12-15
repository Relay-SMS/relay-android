/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class ConversationRowPreviewTest {

    @Test fun `one configured preview line reserves one line`() {
        assertThat(conversationPreviewReservedLines(1)).isEqualTo(1)
    }

    @Test fun `two configured preview lines reserve two lines`() {
        assertThat(conversationPreviewReservedLines(2)).isEqualTo(2)
    }

    @Test fun `reserved preview lines clamp to supported range`() {
        assertThat(conversationPreviewReservedLines(0)).isEqualTo(1)
        assertThat(conversationPreviewReservedLines(3)).isEqualTo(2)
    }

    @Test fun `decrypt failed label never hides readable preview words`() {
        assertThat(shouldShowDecryptFailedPreview(true, "")).isTrue()
        assertThat(shouldShowDecryptFailedPreview(true, "actual last words")).isFalse()
        assertThat(shouldShowDecryptFailedPreview(false, "")).isFalse()
    }

    @Test fun `gif preview label and legacy filename preview read as gif`() {
        assertThat(isGifPreview("🖼️ GIF")).isTrue()
        assertThat(isGifPreview("🖼️ hanukkah.gif")).isTrue()
        assertThat(isGifPreview("📎 hanukkah.GIF")).isTrue()
        assertThat(isGifPreview("🖼️ photo.jpg")).isFalse()
        assertThat(isGifPreview("GIF")).isFalse()
    }

    @Test fun `video preview labels read as video`() {
        assertThat(isVideoPreview("🎞️ Video")).isTrue()
        assertThat(isVideoPreview("🎞️ clip.mp4")).isTrue()
        assertThat(isVideoPreview("📎 clip.MOV")).isTrue()
        assertThat(
            isVideoPreview("relay-media-0123456789abcdef-1-of-4.mp4.part"),
        ).isTrue()
        assertThat(isVideoPreview("🖼️ Photo")).isFalse()
        assertThat(isVideoPreview("📎 report.pdf")).isFalse()
        assertThat(isVideoPreview("watch clip.mp4 later")).isFalse()
        assertThat(isVideoPreview("Video")).isFalse()
    }
}
