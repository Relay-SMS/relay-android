/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.media

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class VideoTranscodePlanTest {

    @Test
    fun `1080p downscales to 720p class with even sides`() {
        assertThat(scaledVideoDimensions(1920, 1080, 30_000)).isEqualTo(1280 to 720)
        assertThat(scaledVideoDimensions(1080, 1920, 30_000)).isEqualTo(720 to 1280)
    }

    @Test
    fun `small video is never upscaled and odd sides become even`() {
        assertThat(scaledVideoDimensions(640, 360, 30_000)).isEqualTo(640 to 360)
        assertThat(scaledVideoDimensions(641, 361, 30_000)).isEqualTo(640 to 360)
        assertThat(scaledVideoDimensions(0, 360, 30_000)).isEqualTo(0 to 0)
    }

    @Test
    fun `long video drops to 480p class`() {
        assertThat(scaledVideoDimensions(1920, 1080, 120_000)).isEqualTo(854 to 480)
    }

    @Test
    fun `bitrate fits the cap with headroom minus audio`() {
        val cap = 64L * 220 * 1024
        val bps = targetVideoBitrate(cap, 60_000, 128_000)
        val totalBytes = (bps + 128_000).toLong() * 60 / 8
        assertThat(totalBytes).isLessThan(cap)
        assertThat(bps).isGreaterThan(1_000_000)
    }

    @Test
    fun `routine compression targets large inefficient video only`() {
        val cap = 64L * 220 * 1024
        // 10 MB, 1080p, 20 s = 4 Mb/s source -> ~2.63 MB/s target plan.
        val target = plannedVideoTargetBytes(10L * 1024 * 1024, 1920, 1080, 20_000, cap)
        assertThat(target).isNotNull()
        assertThat(target!!).isLessThan(7_500_000L)
        // Small and already-efficient videos stay original.
        assertThat(plannedVideoTargetBytes(1024L * 1024, 1280, 720, 20_000, cap)).isNull()
        assertThat(plannedVideoTargetBytes(5L * 1024 * 1024, 1280, 720, 20_000, cap)).isNull()
        // Over cap always targets cap; long video uses 480p bitrate.
        assertThat(plannedVideoTargetBytes(cap + 1, 3840, 2160, 20_000, cap)).isEqualTo(cap)
        val long = plannedVideoTargetBytes(30L * 1024 * 1024, 1920, 1080, 120_000, cap)
        assertThat(long!!).isLessThan(31L * 1024 * 1024)
    }

    @Test
    fun `bitrate clamps at both ends`() {
        assertThat(targetVideoBitrate(1_000, 600_000, 128_000))
            .isEqualTo(MIN_VIDEO_BITRATE)
        assertThat(targetVideoBitrate(64L * 220 * 1024, 5_000, 0))
            .isEqualTo(MAX_VIDEO_BITRATE)
        assertThat(targetVideoBitrate(0, 0, 0)).isEqualTo(MIN_VIDEO_BITRATE)
    }
}
