/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.ProEntitlement
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * The sticker gate: it only answers whether Pro is active.
 * Free keeps 3 packs usable (overlay beyond that) and
 * custom-pack creation is Pro only, while Signal /
 * Telegram / received installs stay Free.
 */
class StickerPackGateImplTest {

    @AfterEach
    fun resetEntitlement() {
        ProEntitlement.publish(Entitlement.FREE)
    }

    @Test
    fun `free is not pro and pro is pro`() {
        val gate = StickerPackGateImpl()
        assertThat(gate.isPro()).isFalse()
        ProEntitlement.publish(Entitlement(pro = true))
        assertThat(gate.isPro()).isTrue()
    }
}
