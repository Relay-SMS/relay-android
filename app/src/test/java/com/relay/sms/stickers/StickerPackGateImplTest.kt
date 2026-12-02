/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round A — the install gate hook, v1: always open. When the Pro
 * tier ships, [StickerPackGateImpl] is the ONE place that changes;
 * this test pins the v1 behaviour (plus-icon installs are allowed,
 * so the install flow never dead-ends before the tier exists).
 */
class StickerPackGateImplTest {

    @Test
    fun `the v1 gate allows adding a sticker pack`() {
        assertThat(StickerPackGateImpl().canAddStickerPack()).isTrue()
    }
}
