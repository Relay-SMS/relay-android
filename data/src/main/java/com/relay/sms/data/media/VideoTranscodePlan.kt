/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.media

/**
 * Pure planning for on-the-fly video downscaling: an over-cap video
 * to a Relay peer is transcoded to fit the send cap (~14 MB)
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
    maxLongSide: Int = 0,
): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 0 to 0
    val maxLong = when {
        maxLongSide > 0 -> maxLongSide
        durationMs > TRANSCODE_LONG_VIDEO_SECONDS * 1000 ->
            TRANSCODE_LONG_VIDEO_MAX_LONG_SIDE
        else -> TRANSCODE_MAX_LONG_SIDE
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
    minBitrate: Int = MIN_VIDEO_BITRATE,
): Int {
    if (capBytes <= 0 || durationMs <= 0) return minBitrate
    val totalBps = capBytes * 8.0 * 0.92 / (durationMs / 1000.0)
    val videoBps = totalBps - audioBitrate.coerceAtLeast(0)
    return videoBps.toInt().coerceIn(minBitrate, MAX_VIDEO_BITRATE)
}

/**
 * Long-side ceiling for a plain-MMS budget: a 280 KiB cap over a
 * long clip leaves a tiny bitrate, and 720p at that bitrate is
 * mush — fewer pixels at the same bits reads better.
 */
fun plainMmsVideoMaxLongSide(capBytes: Long, durationMs: Long): Int {
    if (capBytes <= 0 || durationMs <= 0) return 640
    val totalBps = capBytes * 8.0 * 0.92 / (durationMs / 1000.0)
    return when {
        totalBps < 250_000 -> 480
        totalBps < 500_000 -> 640
        totalBps < 1_000_000 -> 854
        else -> TRANSCODE_MAX_LONG_SIDE
    }
}

const val MIN_VIDEO_BITRATE = 150_000
const val MAX_VIDEO_BITRATE = 8_000_000

/** Routine compression trigger: strictly over 4 MiB. */
const val VIDEO_COMPRESS_TRIGGER_BYTES = 4L * 1024 * 1024
const val VIDEO_COMPRESS_MIN_SOURCE_BYTES = 1024L * 1024
const val VIDEO_TARGET_BITRATE_720P = 2_500_000
const val VIDEO_TARGET_BITRATE_480P = 1_800_000
const val VIDEO_TARGET_AUDIO_BITRATE = 128_000

/**
 * Target bytes for routine HD video compression, or null to send
 * the original. Over-cap always targets the cap. Otherwise a
 * video compresses only when over 4 MiB (or over 1080p and over
 * 1 MiB) AND its source bitrate is at least 25% above the
 * 720p/480p target (2.5/1.8 Mb/s video + 128 kb/s audio), so
 * small or already-efficient videos are not recompressed.
 */
fun plannedVideoTargetBytes(
    sizeBytes: Long,
    width: Int,
    height: Int,
    durationMs: Long,
    capBytes: Long,
): Long? {
    if (sizeBytes > capBytes) return capBytes
    val over1080p = maxOf(width, height) > 1920 || minOf(width, height) > 1080
    val tooSmall = sizeBytes <= VIDEO_COMPRESS_TRIGGER_BYTES &&
        !(over1080p && sizeBytes > VIDEO_COMPRESS_MIN_SOURCE_BYTES)
    val invalid = durationMs <= 0 || width <= 0 || height <= 0
    if (invalid || tooSmall) return null
    val videoBitrate = if (durationMs > TRANSCODE_LONG_VIDEO_SECONDS * 1000) {
        VIDEO_TARGET_BITRATE_480P
    } else {
        VIDEO_TARGET_BITRATE_720P
    }
    val targetBps = videoBitrate + VIDEO_TARGET_AUDIO_BITRATE
    val sourceBps = sizeBytes * 8.0 * 1000 / durationMs
    if (sourceBps <= targetBps * 1.25) return null
    val target = (targetBps.toDouble() * durationMs / 1000 / 8 * 1.08).toLong()
    return target.coerceIn(512L * 1024, capBytes).takeIf { it < sizeBytes }
}
