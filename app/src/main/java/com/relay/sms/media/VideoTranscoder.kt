/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.media

import android.graphics.ImageFormat
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.relay.sms.data.media.plainMmsVideoMaxLongSide
import com.relay.sms.data.media.plannedVideoTargetBytes
import com.relay.sms.data.media.scaledVideoDimensions
import com.relay.sms.data.media.targetVideoBitrate
import java.io.File
import java.nio.ByteBuffer

/**
 * On-the-fly video downscale for chunked HD sending: an over-cap
 * video to a Relay peer is re-encoded (H.264, 720p class, bitrate
 * fitted to the chunk cap) so it still sends chunked at far better
 * than plain-MMS quality, instead of being refused.
 *
 * Platform codecs only — no new dependency, nothing phones home.
 * AAC audio is copied through untouched; other audio codecs are
 * dropped (the video still sends). Any failure returns null and
 * the caller reports honestly; the original is never modified.
 *
 * Fast path (Kristin, 2026-12-31): decoder -> SurfaceTexture
 * -> GL quad -> hardware encoder input surface, scaled on the
 * GPU. The old path packed and scaled every YUV frame in
 * Kotlin byte loops — seconds for a 16 MB video where a
 * surface pipeline is near-instant. Any GL/encoder-surface
 * failure falls back to that CPU path ([ImageReader] YUV into
 * flexible-YUV), so odd devices keep working, just slower.
 */
object VideoTranscoder {

    private const val TIMEOUT_US = 10_000L
    private const val MAX_STALL_ROUNDS = 600
    private const val MIN_FRAME_INTERVAL_US = 33_333L

    /**
     * Transcodes [source] into [output] (MP4) aiming under
     * [capBytes]. Returns [output] on success, null on any failure
     * (including an output that still exceeds the cap).
     * [onProgress] receives the encoded fraction (frame timestamp
     * over duration, whole-percent steps) for the compressing
     * tile's loader; null when the duration is unknown.
     */
    /** Routine-compression target for [source], or null to send it as-is. */
    fun plannedTargetBytes(source: File, capBytes: Long): Long? =
        runCatching {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(source.absolutePath)
                val track = selectTrack(extractor, "video/") ?: return null
                val format = extractor.getTrackFormat(track)
                val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION) / 1000
                } else {
                    0L
                }
                plannedVideoTargetBytes(
                    source.length(),
                    format.getInteger(MediaFormat.KEY_WIDTH),
                    format.getInteger(MediaFormat.KEY_HEIGHT),
                    durationMs,
                    capBytes,
                )
            } finally {
                extractor.release()
            }
        }.getOrNull() ?: if (source.length() > capBytes) capBytes else null

    fun transcode(
        source: File,
        output: File,
        capBytes: Long,
        shouldCancel: () -> Boolean = { false },
        onProgress: (Float?) -> Unit = {},
    ): File? {
        var result = runCatching {
            transcodeOrThrow(
                source,
                output,
                capBytes,
                onProgress,
                shouldCancel,
                useSurface = true,
            )
        }
        if (result.isFailure && !shouldCancel()) {
            result.exceptionOrNull()?.let {
                timber.log.Timber.w(
                    it,
                    "surface transcode failed, CPU fallback",
                )
            }
            runCatching { output.delete() }
            result = runCatching {
                transcodeOrThrow(
                    source,
                    output,
                    capBytes,
                    onProgress,
                    shouldCancel,
                    useSurface = false,
                )
            }
        }
        result.exceptionOrNull()?.let {
            timber.log.Timber.w(it, "video transcode failed")
        }
        val file = result.getOrNull()
        if (file == null || file.length() !in 1..capBytes) {
            runCatching { output.delete() }
            return null
        }
        return file
    }

    private fun transcodeOrThrow(
        source: File,
        output: File,
        capBytes: Long,
        onProgress: (Float?) -> Unit,
        shouldCancel: () -> Boolean,
        useSurface: Boolean,
    ): File {
        check(!shouldCancel()) { "video compression cancelled" }
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var reader: ImageReader? = null
        var scaler: GlFrameScaler? = null
        var encoderSurface: android.view.Surface? = null
        try {
            extractor.setDataSource(source.absolutePath)
            val videoTrack = selectTrack(extractor, "video/")
                ?: error("no video track")
            val format = extractor.getTrackFormat(videoTrack)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION) / 1000
            } else {
                0L
            }
            // Plain-MMS caps are tiny next to the HD chunk cap:
            // fewer pixels, a lower bitrate floor, and AAC copy
            // only when it does not eat the whole budget (a copied
            // 128 kb/s track alone busts 280 KiB past ~17 s).
            val smallCap = capBytes < 1024L * 1024
            val (outWidth, outHeight) = scaledVideoDimensions(
                width,
                height,
                durationMs,
                maxLongSide = if (smallCap) {
                    plainMmsVideoMaxLongSide(capBytes, durationMs)
                } else {
                    0
                },
            )
            require(outWidth > 0 && outHeight > 0) { "bad dimensions" }

            val totalBps = if (durationMs > 0) {
                capBytes * 8.0 * 0.92 / (durationMs / 1000.0)
            } else {
                0.0
            }
            val audio = audioTrackInfo(source)?.takeIf {
                !smallCap || it.bitrate <= totalBps * 0.25
            }
            val bitrate = targetVideoBitrate(
                capBytes,
                durationMs,
                audio?.bitrate ?: 0,
                minBitrate = if (smallCap) 40_000 else 150_000,
            )

            encoder = createAvcEncoder().apply {
                configure(
                    encoderFormat(outWidth, outHeight, bitrate, useSurface),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
            }
            val decoderSurface = if (useSurface) {
                encoderSurface = encoder.createInputSurface()
                scaler = GlFrameScaler(
                    encoderSurface!!,
                    outWidth,
                    outHeight,
                )
                scaler!!.decoderSurface
            } else {
                reader = ImageReader.newInstance(
                    width,
                    height,
                    ImageFormat.YUV_420_888,
                    2,
                )
                reader!!.surface
            }
            encoder.start()
            decoder = MediaCodec.createDecoderByType(
                format.getString(MediaFormat.KEY_MIME) ?: error("no mime"),
            ).apply {
                configure(format, decoderSurface, null, 0)
                start()
            }
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                muxer.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION))
            }
            val audioTrackIndex = audio?.let { muxer.addTrack(it.format) } ?: -1

            extractor.selectTrack(videoTrack)
            val pump = FramePump(
                extractor = extractor,
                decoder = decoder,
                encoder = encoder,
                reader = reader,
                scaler = scaler,
                muxer = muxer,
                outWidth = outWidth,
                outHeight = outHeight,
                durationUs = durationMs * 1000,
                onProgress = { progress ->
                    check(!shouldCancel()) { "video compression cancelled" }
                    onProgress(progress)
                },
            )
            pump.run()
            if (audio != null && audioTrackIndex >= 0) {
                copyAudio(source, audio.track, muxer, audioTrackIndex)
            }
            muxer.stop()
            onProgress(1f)
            return output
        } finally {
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { muxer?.release() }
            runCatching { reader?.close() }
            runCatching { scaler?.release() }
            runCatching { encoderSurface?.release() }
            extractor.release()
        }
    }

    private fun encoderFormat(
        width: Int,
        height: Int,
        bitrate: Int,
        useSurface: Boolean,
    ): MediaFormat =
        MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            width,
            height,
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                if (useSurface) {
                    android.media.MediaCodecInfo.CodecCapabilities
                        .COLOR_FormatSurface
                } else {
                    android.media.MediaCodecInfo.CodecCapabilities
                        .COLOR_FormatYUV420Flexible
                },
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (useSurface) {
                // Fastest sane hardware path (Kristin,
                // 2026-12-31): lowest encoder complexity and
                // realtime priority. Quality tradeoff at the
                // same bitrate is small next to the CPU-scale
                // seconds this replaces; flagged for her
                // device comparison.
                setInteger(MediaFormat.KEY_COMPLEXITY, 0)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
        }

    /** Hardware AVC encoder when the device offers one. */
    private fun createAvcEncoder(): MediaCodec {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val hardware = runCatching {
                android.media.MediaCodecList(
                    android.media.MediaCodecList.REGULAR_CODECS,
                ).codecInfos.firstOrNull { info ->
                    info.isEncoder && info.isHardwareAccelerated &&
                        info.supportedTypes.any {
                            it.equals(
                                MediaFormat.MIMETYPE_VIDEO_AVC,
                                ignoreCase = true,
                            )
                        }
                }
            }.getOrNull()
            if (hardware != null) {
                return MediaCodec.createByCodecName(hardware.name)
            }
        }
        return MediaCodec.createEncoderByType(
            MediaFormat.MIMETYPE_VIDEO_AVC,
        )
    }

    private class AudioInfo(val track: Int, val format: MediaFormat, val bitrate: Int)

    /** AAC audio only: it copies through; anything else is dropped. */
    private fun audioTrackInfo(source: File): AudioInfo? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.absolutePath)
            val track = selectTrack(extractor, "audio/") ?: return null
            val format = extractor.getTrackFormat(track)
            if (format.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_AAC) {
                return null
            }
            val bitrate = if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                format.getInteger(MediaFormat.KEY_BIT_RATE)
            } else {
                128_000
            }
            return AudioInfo(track, format, bitrate)
        } finally {
            extractor.release()
        }
    }

    private fun selectTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
            if (mime != null && mime.startsWith(prefix)) return i
        }
        return null
    }

    private fun copyAudio(source: File, track: Int, muxer: MediaMuxer, muxerTrack: Int) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.absolutePath)
            extractor.selectTrack(track)
            val buffer = ByteBuffer.allocate(256 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                info.set(0, size, extractor.sampleTime, muxerFlags(extractor.sampleFlags))
                muxer.writeSampleData(muxerTrack, buffer, info)
                extractor.advance()
            }
        } finally {
            extractor.release()
        }
    }

    /**
     * Extractor sample flags and codec buffer flags are different
     * constant sets: map the ones the muxer understands. An
     * encrypted sample has no muxer flag (the copied AAC track is
     * plain, so it does not occur here).
     */
    private fun muxerFlags(sampleFlags: Int): Int {
        var flags = 0
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
            flags = flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return flags
    }

    /** Decoder → ImageReader → scaled encoder input → muxer. */
    private class FramePump(
        private val extractor: MediaExtractor,
        private val decoder: MediaCodec,
        private val encoder: MediaCodec,
        private val reader: ImageReader?,
        private val scaler: GlFrameScaler? = null,
        private val muxer: MediaMuxer,
        private val outWidth: Int,
        private val outHeight: Int,
        private val durationUs: Long,
        private val onProgress: (Float?) -> Unit,
    ) {
        private var muxerStarted = false
        private var muxerVideoTrack = -1
        private var inputDone = false
        private var decoderDone = false
        private var encoderDone = false
        private var lastQueuedPtsUs = Long.MIN_VALUE
        private var lastReportedPercent = -1

        fun run() {
            var stalls = 0
            while (!encoderDone) {
                var progressed = false
                if (!inputDone) progressed = feedDecoder() || progressed
                if (!decoderDone) progressed = drainDecoder() || progressed
                progressed = drainEncoder() || progressed
                stalls = if (progressed) 0 else stalls + 1
                check(stalls <= MAX_STALL_ROUNDS) { "transcode stalled" }
            }
        }

        private fun feedDecoder(): Boolean {
            val index = decoder.dequeueInputBuffer(TIMEOUT_US)
            if (index < 0) return false
            val buffer = decoder.getInputBuffer(index) ?: return false
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                decoder.queueInputBuffer(
                    index,
                    0,
                    0,
                    0,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                )
                inputDone = true
            } else {
                decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                extractor.advance()
            }
            return true
        }

        private fun drainDecoder(): Boolean {
            val info = MediaCodec.BufferInfo()
            val index = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
            if (index < 0) return false
            val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (info.size > 0) {
                decoder.releaseOutputBuffer(index, true)
                queueFrame(info.presentationTimeUs)
            } else {
                decoder.releaseOutputBuffer(index, false)
            }
            if (end) {
                decoderDone = true
                signalEncoderEnd()
            }
            return true
        }

        private fun queueFrame(ptsUs: Long) {
            // Cap at ~30 fps: extra frames cost bitrate, not quality.
            if (lastQueuedPtsUs != Long.MIN_VALUE &&
                ptsUs - lastQueuedPtsUs < MIN_FRAME_INTERVAL_US
            ) {
                reader?.acquireLatestImage()?.close()
                return
            }
            if (scaler != null) {
                if (scaler.drawFrame(ptsUs)) {
                    lastQueuedPtsUs = ptsUs
                    reportProgress(ptsUs)
                }
                return
            }
            val image = acquireImage()
            if (image != null) {
                try {
                    val index = encoder.dequeueInputBuffer(TIMEOUT_US * 10)
                    val input = if (index >= 0) {
                        encoder.getInputImage(index)
                    } else {
                        null
                    }
                    if (input != null) {
                        copyScaled(image, input, outWidth, outHeight)
                        encoder.queueInputBuffer(
                            index,
                            0,
                            outWidth * outHeight * 3 / 2,
                            ptsUs,
                            0,
                        )
                        lastQueuedPtsUs = ptsUs
                        reportProgress(ptsUs)
                    }
                } finally {
                    image.close()
                }
            }
        }

        /** Whole-percent steps only: the tile state must not churn per frame. */
        private fun reportProgress(ptsUs: Long) {
            if (durationUs <= 0L) {
                if (lastReportedPercent < 0) {
                    lastReportedPercent = 0
                    onProgress(null)
                }
                return
            }
            val percent = (ptsUs * 100 / durationUs).toInt().coerceIn(0, 99)
            if (percent != lastReportedPercent) {
                lastReportedPercent = percent
                onProgress(percent / 100f)
            }
        }

        private fun acquireImage(): Image? {
            repeat(50) {
                reader?.acquireLatestImage()?.let { return it }
                Thread.sleep(2)
            }
            return null
        }

        private fun signalEncoderEnd() {
            if (scaler != null) {
                encoder.signalEndOfInputStream()
                return
            }
            val index = encoder.dequeueInputBuffer(TIMEOUT_US * 10)
            if (index >= 0) {
                encoder.queueInputBuffer(
                    index,
                    0,
                    0,
                    0,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                )
            }
        }

        private fun drainEncoder(): Boolean {
            val info = MediaCodec.BufferInfo()
            val index = encoder.dequeueOutputBuffer(info, TIMEOUT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                muxer.start()
                muxerStarted = true
                return true
            }
            if (index < 0) return false
            val buffer = encoder.getOutputBuffer(index)
            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (buffer != null && info.size > 0) {
                if (!isConfig && muxerStarted) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    muxer.writeSampleData(muxerVideoTrack, buffer, info)
                }
            }
            encoder.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                encoderDone = true
            }
            return true
        }
    }

    /** Nearest-neighbour scale of a YUV_420_888 frame into the encoder image. */
    private fun copyScaled(src: Image, dst: Image, outWidth: Int, outHeight: Int) {
        for (plane in 0..2) {
            val srcW = if (plane == 0) src.width else (src.width + 1) / 2
            val srcH = if (plane == 0) src.height else (src.height + 1) / 2
            val dstW = if (plane == 0) outWidth else (outWidth + 1) / 2
            val dstH = if (plane == 0) outHeight else (outHeight + 1) / 2
            val packed = packPlane(src.planes[plane], srcW, srcH)
            writeScaled(packed, srcW, srcH, dst.planes[plane], dstW, dstH)
        }
    }

    private fun packPlane(plane: Image.Plane, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height)
        val buffer = plane.buffer.duplicate()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride == 1) {
            for (y in 0 until height) {
                buffer.position(y * rowStride)
                buffer.get(out, y * width, width)
            }
        } else {
            for (y in 0 until height) {
                var srcPos = y * rowStride
                var dstPos = y * width
                for (x in 0 until width) {
                    out[dstPos++] = buffer.get(srcPos)
                    srcPos += pixelStride
                }
            }
        }
        return out
    }

    private fun writeScaled(
        src: ByteArray,
        srcW: Int,
        srcH: Int,
        plane: Image.Plane,
        dstW: Int,
        dstH: Int,
    ) {
        val buffer = plane.buffer.duplicate()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val row = ByteArray(dstW)
        for (y in 0 until dstH) {
            val srcY = (y.toLong() * srcH / dstH).toInt().coerceAtMost(srcH - 1)
            val srcRow = srcY * srcW
            for (x in 0 until dstW) {
                val srcX = (x.toLong() * srcW / dstW).toInt().coerceAtMost(srcW - 1)
                row[x] = src[srcRow + srcX]
            }
            if (pixelStride == 1) {
                buffer.position(y * rowStride)
                buffer.put(row, 0, dstW)
            } else {
                var pos = y * rowStride
                for (x in 0 until dstW) {
                    buffer.put(pos, row[x])
                    pos += pixelStride
                }
            }
        }
    }
}
