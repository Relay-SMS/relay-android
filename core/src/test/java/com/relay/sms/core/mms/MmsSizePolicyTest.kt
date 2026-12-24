/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.core.mms

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class MmsSizePolicyTest {

    @Test fun `unknown carrier config keeps the historic 280 KiB budget`() {
        assertThat(MmsSizePolicy.payloadBudgetBytes(null))
            .isEqualTo(280L * 1024L)
        assertThat(MmsSizePolicy.payloadBudgetBytes(0L))
            .isEqualTo(280L * 1024L)
        assertThat(MmsSizePolicy.payloadBudgetBytes(-1L))
            .isEqualTo(280L * 1024L)
        assertThat(MmsSizePolicy.payloadBudgetBytes(1024L))
            .isEqualTo(280L * 1024L)
    }

    @Test fun `android default 300 KiB is not treated as a factual carrier max`() {
        // Android can supply this default without carrier config;
        // no guessed/default number sizes above the fallback.
        assertThat(MmsSizePolicy.payloadBudgetBytes(300L * 1024L))
            .isEqualTo(280L * 1024L)
    }

    @Test fun `large carrier maxes never size above the historic 280 KiB budget`() {
        // 2026-12-23: upsizing toward 600 KiB coincided with MMS
        // stalls on two phones; carrier detection only sizes down.
        assertThat(MmsSizePolicy.payloadBudgetBytes(614_400L))
            .isEqualTo(280L * 1024L)
        assertThat(MmsSizePolicy.payloadBudgetBytes(1024L * 1024L))
            .isEqualTo(280L * 1024L)
        assertThat(MmsSizePolicy.payloadBudgetBytes(3L * 1024L * 1024L))
            .isEqualTo(280L * 1024L)
    }

    @Test fun `a valid carrier max below the fallback is respected`() {
        assertThat(MmsSizePolicy.payloadBudgetBytes(200L * 1024L))
            .isEqualTo(184L * 1024L)
    }

    @Test fun `sticker target reserves headers inside the budget`() {
        assertThat(MmsSizePolicy.stickerTargetBytes(280L * 1024L))
            .isEqualTo(256L * 1024L)
        assertThat(MmsSizePolicy.stickerTargetBytes(200L * 1024L))
            .isEqualTo(176L * 1024L)
    }
}
