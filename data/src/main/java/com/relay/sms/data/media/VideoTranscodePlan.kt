/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.media

/**
 * Pure planning for on-the-fly video downscaling: an over-cap video
 * to a Relay peer is transcoded to fit the chunk cap (~14 MB)
 * instead of being refused or crushed to plain-MMS quality.
 */

/** Long-side ceiling for a transcoded video (720p class). */
const val TRANSCODE_MAX_LONG_SIDE = 1280

/** Longer videos drop to 480p class so the bitrate still holds up. */
const val TRANSCODE_LONG_VIDEO_MAX_LONG_SIDE = 854
const val TRANSCODE_LONG_VIDEO_SECONDS = 60L

/**
 * Output dimensions: aspect kept, long side capped, both sides even
 * (H.264 requirement), never upscaled.
 */
fun scaledVideoDimensions(
    width: Int,
    height: Int,
    durationMs: Long,
): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 0 to 0
    val maxLong = if (durationMs > TRANSCODE_LONG_VIDEO_SECONDS * 1000) {
        TRANSCODE_LONG_VIDEO_MAX_LONG_SIDE
    } else {
        TRANSCODE_MAX_LONG_SIDE
    }
    val long = maxOf(width, height)
    val scale = if (long > maxLong) maxLong.toFloat() / long else 1f
    fun even(value: Float): Int = (value.toInt() / 2 * 2).coerceAtLeast(2)
    return even(width * scale) to even(height * scale)
}

/**
 * Video bitrate that lands the whole file under [capBytes]:
 * 92% of the byte budget (container/keyframe headroom), minus the
 * audio track's share, clamped to a sane range.
 */
fun targetVideoBitrate(
    capBytes: Long,
    durationMs: Long,
    audioBitrate: Int,
): Int {
    if (capBytes <= 0 || durationMs <= 0) return MIN_VIDEO_BITRATE
    val totalBps = capBytes * 8.0 * 0.92 / (durationMs / 1000.0)
    val videoBps = totalBps - audioBitrate.coerceAtLeast(0)
    return videoBps.toInt().coerceIn(MIN_VIDEO_BITRATE, MAX_VIDEO_BITRATE)
}

const val MIN_VIDEO_BITRATE = 150_000
const val MAX_VIDEO_BITRATE = 8_000_000
