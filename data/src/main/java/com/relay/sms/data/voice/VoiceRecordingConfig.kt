/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.data.voice

/**
 * Which speech codec a voice recording uses. The container is
 * always 3GP (`audio/3gpp`) either way — only the codec inside it
 * changes, so the MMS path, the E2E media path and the desktop
 * sync path all keep working untouched.
 */
enum class VoiceCodec {
    /** Narrowband, 8 kHz — the historic universal MMS voice codec. */
    AMR_NB,

    /** Wideband, 16 kHz — HD voice, the default since round 71. */
    AMR_WB,
}

/**
 * Everything [VoiceRecorder] needs to configure one
 * [android.media.MediaRecorder] session, decided from the two
 * Sending settings before any Android class is touched — so this
 * decision is unit-testable on plain JVM (see
 * [VoiceRecordingConfigTest]).
 *
 * [maxDurationMs] / [maxFileSizeBytes] are `null` when the length
 * limit is OFF: the recorder sets no cap at all and records until
 * the user stops it. When ON they carry the old hard caps.
 */
data class VoiceRecordingConfig(
    val codec: VoiceCodec,
    val sampleRateHz: Int,
    val bitrateBps: Int,
    val maxDurationMs: Int?,
    val maxFileSizeBytes: Long?,
)

/**
 * Round 71 — voice message quality: default to better sound, with
 * a compatibility switch, and no length limit by default.
 *
 * Codec choice:
 *   - Default ([compatibleVoiceFormat] = false): AMR-WB wideband,
 *     16 kHz, 12.65 kbps (mode 2). AMR-WB (G.722.2) is the 3GPP
 *     standard wideband speech codec — the "HD voice" codec of
 *     VoLTE calls, and the wideband codec Android's
 *     `MediaRecorder.AudioEncoder.AMR_WB` has offered since API 10.
 *     Mode 2 (12.65 kbps) is the standard HD-voice mode, not the
 *     top mode (23.85 kbps), deliberately: the quality jump over
 *     AMR-NB comes from the bandwidth doubling (8 → 16 kHz), not
 *     from the top bitrate — and at 12.65 kbps a ~3-minute
 *     recording still fits the 280 KB carrier MMS cap, so the
 *     no-limit default stays usable. At 23.85 kbps only ~95 s
 *     would fit, which would make the removed limit nearly moot.
 *     AAC was the alternative and was rejected: it is the codec
 *     v1.3.6 moved AWAY from, after some carrier/phone combos
 *     silently refused AAC MMS (Redmi 9A + Orange/SFR,
 *     2026-05-16) while the local bubble still showed.
 *   - Compat ON: AMR-NB, 8 kHz, 12.2 kbps (mode 7, the highest
 *     NB mode) — exactly the v1.3.6–round-70 values, the codec
 *     every MMSC and every Android ROM accepts.
 *
 * The 3GP container never changes: the desktop's
 * `extractAmrFrom3gp` already reads `sawb` sample entries with
 * the WB frame table (and its opencore-amr WASM decoder
 * auto-detects NB vs WB from the magic), so phone-recorded
 * AMR-WB clips play on the desktop through the sample-table
 * path — the plain-`mdat` fallback walk is NB-only and bails to
 * the system player for WB, so a WB clip whose `moov` is
 * unreadable would not decode in-app there (desktop follow-up
 * if that ever matters).
 */
object VoiceRecordingConfigResolver {

    /**
     * Resolves the recording configuration for one session.
     *
     * @param compatibleVoiceFormat the Settings → Sending switch:
     *   `true` = record AMR-NB (compatible), `false` = AMR-WB
     *   (better sound, the default).
     * @param limitVoiceLength the Settings → Sending switch:
     *   `true` = apply the old 120 s / 280 KB auto-stop,
     *   `false` = no cap (the default).
     */
    fun resolve(
        compatibleVoiceFormat: Boolean,
        limitVoiceLength: Boolean,
    ): VoiceRecordingConfig = if (compatibleVoiceFormat) {
        VoiceRecordingConfig(
            codec = VoiceCodec.AMR_NB,
            sampleRateHz = SAMPLE_RATE_NB_HZ,
            bitrateBps = BITRATE_NB_BPS,
            maxDurationMs = if (limitVoiceLength) VoiceRecorder.MAX_DURATION_MS else null,
            maxFileSizeBytes = if (limitVoiceLength) VoiceRecorder.MAX_SIZE_BYTES else null,
        )
    } else {
        VoiceRecordingConfig(
            codec = VoiceCodec.AMR_WB,
            sampleRateHz = SAMPLE_RATE_WB_HZ,
            bitrateBps = BITRATE_WB_BPS,
            maxDurationMs = if (limitVoiceLength) VoiceRecorder.MAX_DURATION_MS else null,
            maxFileSizeBytes = if (limitVoiceLength) VoiceRecorder.MAX_SIZE_BYTES else null,
        )
    }

    /**
     * AMR-NB is fixed by spec (RFC 3267) at 8 kHz mono; mode 7 is
     * the highest of the 8 NB modes — 12.2 kbps. The v1.3.6–
     * round-70 values, kept exactly for the compat switch.
     */
    const val SAMPLE_RATE_NB_HZ: Int = 8_000
    const val BITRATE_NB_BPS: Int = 12_200

    /**
     * AMR-WB (G.722.2) is fixed by spec at 16 kHz mono. Mode 2 —
     * 12.65 kbps — is the standard HD-voice mode (the one VoLTE
     * calls use); see the object KDoc for why it wins over the
     * 23.85 kbps top mode.
     */
    const val SAMPLE_RATE_WB_HZ: Int = 16_000
    const val BITRATE_WB_BPS: Int = 12_650
}
