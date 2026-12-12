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
 * The active-pack gate (Kristin 2026-12-12): it only answers
 * whether Pro is active. Installing is never refused; Free
 * keeps 3 packs active and swaps which ones.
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
