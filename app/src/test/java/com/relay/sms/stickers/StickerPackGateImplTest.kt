/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.FREE_STICKER_PACK_LIMIT
import com.relay.sms.domain.licensing.ProEntitlement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * Barebones licensing — the sticker install gate: free up to
 * [FREE_STICKER_PACK_LIMIT] packs, unlimited with Pro. Installed packs
 * are never revoked; only adding another self-imported pack gates.
 */
class StickerPackGateImplTest {

    @AfterEach
    fun resetEntitlement() {
        ProEntitlement.publish(Entitlement.FREE)
    }

    @Test
    fun `free users may add packs up to the limit`() {
        val gate = StickerPackGateImpl()
        assertThat(gate.canAddStickerPack(0)).isTrue()
        assertThat(gate.canAddStickerPack(FREE_STICKER_PACK_LIMIT - 1)).isTrue()
        assertThat(gate.canAddStickerPack(FREE_STICKER_PACK_LIMIT)).isFalse()
        assertThat(gate.canAddStickerPack(FREE_STICKER_PACK_LIMIT + 5)).isFalse()
    }

    @Test
    fun `pro users may add unlimited packs`() {
        ProEntitlement.publish(Entitlement(pro = true))
        val gate = StickerPackGateImpl()
        assertThat(gate.canAddStickerPack(FREE_STICKER_PACK_LIMIT)).isTrue()
        assertThat(gate.canAddStickerPack(100)).isTrue()
    }
}
