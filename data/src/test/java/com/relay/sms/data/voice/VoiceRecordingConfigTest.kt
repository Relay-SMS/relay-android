/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.data.voice

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 71 — voice message quality: the codec + caps decision is
 * pure (no `MediaRecorder` involved), so it pins here on plain JVM.
 * The recorder itself applies whatever this resolves; the mapping
 * enum → `MediaRecorder.AudioEncoder` constant is two lines in
 * `VoiceRecorder` and is device-verified.
 */
class VoiceRecordingConfigTest {

    @Test
    fun `default - wideband, no caps`() {
        val config = VoiceRecordingConfigResolver.resolve(
            compatibleVoiceFormat = false,
            limitVoiceLength = false,
        )
        assertThat(config.codec).isEqualTo(VoiceCodec.AMR_WB)
        assertThat(config.sampleRateHz).isEqualTo(16_000)
        assertThat(config.bitrateBps).isEqualTo(12_650)
        assertThat(config.maxDurationMs).isNull()
        assertThat(config.maxFileSizeBytes).isNull()
    }

    @Test
    fun `compat on - narrowband with todays exact values`() {
        val config = VoiceRecordingConfigResolver.resolve(
            compatibleVoiceFormat = true,
            limitVoiceLength = false,
        )
        assertThat(config.codec).isEqualTo(VoiceCodec.AMR_NB)
        // The v1.3.6–round-70 values, exactly: 8 kHz mono, mode 7.
        assertThat(config.sampleRateHz).isEqualTo(8_000)
        assertThat(config.bitrateBps).isEqualTo(12_200)
        assertThat(config.maxDurationMs).isNull()
        assertThat(config.maxFileSizeBytes).isNull()
    }

    @Test
    fun `limit on - old caps, either codec`() {
        val wideband = VoiceRecordingConfigResolver.resolve(
            compatibleVoiceFormat = false,
            limitVoiceLength = true,
        )
        assertThat(wideband.maxDurationMs).isEqualTo(120_000)
        assertThat(wideband.maxFileSizeBytes).isEqualTo(280L * 1024L)

        val narrowband = VoiceRecordingConfigResolver.resolve(
            compatibleVoiceFormat = true,
            limitVoiceLength = true,
        )
        assertThat(narrowband.maxDurationMs).isEqualTo(120_000)
        assertThat(narrowband.maxFileSizeBytes).isEqualTo(280L * 1024L)
    }

    @Test
    fun `limit off - no caps even in compat mode`() {
        val config = VoiceRecordingConfigResolver.resolve(
            compatibleVoiceFormat = true,
            limitVoiceLength = false,
        )
        assertThat(config.maxDurationMs).isNull()
        assertThat(config.maxFileSizeBytes).isNull()
    }
}
