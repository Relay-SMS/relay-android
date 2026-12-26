/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-26: sticker notifications show Relay's sticker
 * icon, never the tag emoji. The stored label keeps the tag as an
 * internal marker; [stickerNotificationLabel] is the rule that
 * strips it before display. The icon span itself needs a device
 * (bitmap rendering), so only the marker rule is pinned here.
 */
class StickerNotificationIconTest {

    @Test fun `sticker label strips the tag marker`() {
        assertThat(stickerNotificationLabel("🏷️ Sticker")).isEqualTo("Sticker")
    }

    @Test fun `sticker pack label keeps its title`() {
        assertThat(stickerNotificationLabel("🏷️ Sticker pack: Kitty"))
            .isEqualTo("Sticker pack: Kitty")
    }

    @Test fun `ordinary text is not a sticker label`() {
        assertThat(stickerNotificationLabel("see you at 5")).isNull()
        assertThat(stickerNotificationLabel("🖼️ Photo")).isNull()
        assertThat(stickerNotificationLabel("Sticker")).isNull()
    }

    @Test fun `bare marker with no words is not a label`() {
        assertThat(stickerNotificationLabel("🏷️ ")).isNull()
    }
}
