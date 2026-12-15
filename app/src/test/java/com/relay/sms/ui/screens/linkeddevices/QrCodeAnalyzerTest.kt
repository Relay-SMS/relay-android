/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.linkeddevices

import com.google.common.truth.Truth.assertThat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.relay.sms.ui.components.RotatedYuv
import com.relay.sms.ui.components.downsampleYuv2x
import com.relay.sms.ui.components.rotateYuv90CounterClockwise
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.math.cos

/**
 * Regression test for the 2026-11-13 crash: tapping Link device
 * killed the app on the first camera frame with
 * `UnsupportedOperationException: This luminance source does not
 * support rotation by 90 degrees`. ZXing 3.5.4's
 * `PlanarYUVLuminanceSource` does not override
 * `rotateCounterClockwise()` — the base method unconditionally throws
 * — and the analyzer called it on every portrait frame, outside the
 * `runCatching` that only wrapped `reader.decode`, on a background
 * executor thread where an uncaught exception kills the process.
 *
 * The fix rotates the Y-plane bytes manually before building the
 * source. These tests drive that rotation plus the exact decode path
 * the analyzer uses, on pure JVM (no Android APIs).
 *
 * Round 67 extends the path: TRY_HARDER + QR-only hints decoded
 * with `decodeWithState` (plain `decode()` clears the hints — ZXing
 * 3.5.4's `MultiFormatReader.decode` calls `setHints(null)`), and a
 * GlobalHistogramBinarizer retry when HybridBinarizer fails. The
 * dense-payload test covers the real pairing QR (version 9).
 *
 * Round 68 adds the 2x-downsampled retry for LCD moiré: a
 * sinusoidal overlay at the sensor Nyquist (period 2 px) defeats
 * both full-res binarizers, and the downsampled path recovers the
 * same code — the moiré hypothesis, turned from guessed into
 * tested. The overlay is the worst-case beat of a monitor grid
 * against the sensor pitch: the tester's screenshot shows the
 * code large, sharp and centred with visible interference
 * fringes across the modules, and the hold-steady hint proving
 * frames flow — distance, aim, blur and a dead analyzer are all
 * ruled out, leaving the moiré itself.
 */
class QrCodeAnalyzerTest {

    @Test fun `rotating four times returns the original bytes`() {
        val width = 7
        val height = 5
        val data = ByteArray(width * height) { (it * 37 % 251).toByte() }
        var rotated = RotatedYuv(data, width, height)
        repeat(4) {
            rotated = rotateYuv90CounterClockwise(rotated.data, rotated.width, rotated.height)
        }
        assertThat(rotated.width).isEqualTo(width)
        assertThat(rotated.height).isEqualTo(height)
        assertThat(rotated.data).isEqualTo(data)
    }

    @Test fun `a single rotation turns counter-clockwise with swapped dimensions`() {
        // 2 wide x 3 high:
        //   0 1
        //   2 3
        //   4 5
        // counter-clockwise 90 degrees becomes 3 wide x 2 high:
        //   1 3 5
        //   0 2 4
        val rotated = rotateYuv90CounterClockwise(byteArrayOf(0, 1, 2, 3, 4, 5), 2, 3)
        assertThat(rotated.width).isEqualTo(3)
        assertThat(rotated.height).isEqualTo(2)
        assertThat(rotated.data).isEqualTo(byteArrayOf(1, 3, 5, 0, 2, 4))
    }

    @Test fun `a QR frame rotated 90 degrees still decodes`() {
        assertThat(decodeRotatedQr(PAYLOAD, rotations = 1)).isEqualTo(PAYLOAD)
    }

    @Test fun `a QR frame rotated 270 degrees still decodes`() {
        assertThat(decodeRotatedQr(PAYLOAD, rotations = 3)).isEqualTo(PAYLOAD)
    }

    @Test fun `dense version-9 pairing payload still decodes`() {
        assertThat(decodeQr(DENSE_PAYLOAD)).isEqualTo(DENSE_PAYLOAD)
    }

    @Test fun `dense version-9 pairing payload still decodes rotated 90 degrees`() {
        assertThat(decodeRotatedQr(DENSE_PAYLOAD, rotations = 1)).isEqualTo(DENSE_PAYLOAD)
    }

    @Test fun `downsampling averages each 2x2 block`() {
        // 4x4, values 0..15 row-major: the top-left block
        // (0, 1, 4, 5) averages to 2 (integer division) and the
        // bottom-right block (10, 11, 14, 15) to 12.
        val data = ByteArray(16) { it.toByte() }
        val downsampled = downsampleYuv2x(data, 4, 4)
        assertThat(downsampled.width).isEqualTo(2)
        assertThat(downsampled.height).isEqualTo(2)
        assertThat(downsampled.data).isEqualTo(byteArrayOf(2, 4, 10, 12))
    }

    @Test fun `moire overlay defeats full-res decode but downsampled retry recovers it`() {
        // A 400 px frame, not 200: the downsampled frame is 200 px,
        // the same module density the dense test already proves
        // decodable — at a 200 px frame the downsampled modules
        // (~1.6 px) would be too thin for any binarizer, moiré or
        // not. The real scanner runs at 1280x720 (~7 px per
        // module, ~3.5 px downsampled), so 400 px is the honest
        // scale for this test.
        val moire = moireQr(DENSE_PAYLOAD)
        assertThat(decodeYuvFullResOnly(moire.data, moire.width, moire.height)).isNull()
        assertThat(decodeYuv(moire.data, moire.width, moire.height)).isEqualTo(DENSE_PAYLOAD)
    }

    @Test fun `planar YUV source does not support rotation`() {
        // The trap itself: ZXing 3.5.4's PlanarYUVLuminanceSource
        // inherits the base rotateCounterClockwise(), which
        // unconditionally throws. If a future ZXing version supports
        // rotation, this test fails and the manual rotation above can
        // be revisited — until then, never call it.
        val source = PlanarYUVLuminanceSource(ByteArray(16), 4, 4, 0, 0, 4, 4, false)
        assertThrows<UnsupportedOperationException> { source.rotateCounterClockwise() }
    }

    /**
     * Encodes [text] as a QR code into Y-plane bytes, rotates the
     * bytes [rotations] times, then runs the exact decode path
     * `QrCodeAnalyzer.decode` uses. Returns the decoded text, or null
     * if anything in the path fails.
     */
    private fun decodeRotatedQr(text: String, rotations: Int): String? {
        val matrix = encodeQr(text)
        // BitMatrix -> Y-plane bytes: a black module is dark (0),
        // a white module is bright (255).
        val data = ByteArray(SIZE * SIZE)
        for (y in 0 until SIZE) {
            for (x in 0 until SIZE) {
                data[y * SIZE + x] = if (matrix[x, y]) 0 else 0xFF.toByte()
            }
        }
        var frame = RotatedYuv(data, SIZE, SIZE)
        repeat(rotations) {
            frame = rotateYuv90CounterClockwise(frame.data, frame.width, frame.height)
        }
        return decodeYuv(frame.data, frame.width, frame.height)
    }

    /** Encodes [text] as a QR code into Y-plane bytes and decodes it, unrotated. */
    private fun decodeQr(text: String): String? {
        val matrix = encodeQr(text)
        val data = ByteArray(SIZE * SIZE)
        for (y in 0 until SIZE) {
            for (x in 0 until SIZE) {
                data[y * SIZE + x] = if (matrix[x, y]) 0 else 0xFF.toByte()
            }
        }
        return decodeYuv(data, SIZE, SIZE)
    }

    /**
     * Encodes [text] with the real pairing QR's error-correction
     * level (M), so the dense payload lands on the same version the
     * desktop shows. Without the hint the writer defaults to L and
     * the same text fits a smaller version.
     */
    private fun encodeQr(text: String, size: Int = SIZE) = QRCodeWriter().encode(
        text,
        BarcodeFormat.QR_CODE,
        size,
        size,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
    )

    /**
     * Encodes [text] as a QR code into Y-plane bytes, then overlays
     * a sinusoidal moiré pattern at the sensor Nyquist (period 2 px
     * in both axes — the worst-case beat of an LCD grid against the
     * sensor pitch): `amplitude * cos(pi * x) * cos(pi * y)`,
     * clamped to the byte range. At integer pixels that is a
     * checkerboard of +/- amplitude — every 2x2 block holds two of
     * each, so the downsampled average cancels it exactly, while
     * at full resolution half the pixels cross the local threshold
     * the wrong way.
     */
    private fun moireQr(text: String): RotatedYuv {
        val matrix = encodeQr(text, MOIRE_SIZE)
        val data = ByteArray(MOIRE_SIZE * MOIRE_SIZE)
        for (y in 0 until MOIRE_SIZE) {
            for (x in 0 until MOIRE_SIZE) {
                val base = if (matrix[x, y]) 0 else 255
                val moire = (
                    MOIRE_AMPLITUDE * cos(Math.PI * x) *
                        cos(Math.PI * y)
                    ).toInt()
                data[y * MOIRE_SIZE + x] = (base + moire).coerceIn(0, 255).toByte()
            }
        }
        return RotatedYuv(data, MOIRE_SIZE, MOIRE_SIZE)
    }

    /**
     * The decode path `QrCodeAnalyzer.decode` uses, mirrored here
     * because the analyzer itself is private: TRY_HARDER + QR-only
     * hints, decoded with `decodeWithState` (plain `decode()` clears
     * the hints — ZXing 3.5.4's `MultiFormatReader.decode` calls
     * `setHints(null)`), HybridBinarizer first with a
     * GlobalHistogramBinarizer retry, then (round 68) the
     * 2x-downsampled HybridBinarizer retry, using the production
     * [downsampleYuv2x].
     */
    private fun decodeYuv(data: ByteArray, width: Int, height: Int): String? {
        val source = PlanarYUVLuminanceSource(
            data,
            width,
            height,
            0,
            0,
            width,
            height,
            false,
        )
        val reader = MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true,
                ),
            )
        }
        return decodeBitmap(reader, BinaryBitmap(HybridBinarizer(source)))
            ?: decodeBitmap(reader, BinaryBitmap(GlobalHistogramBinarizer(source)))
            ?: decodeDownsampled(reader, data, width, height)
    }

    /** The full-res half of [decodeYuv] only: no downsampled retry. */
    private fun decodeYuvFullResOnly(data: ByteArray, width: Int, height: Int): String? {
        val source = PlanarYUVLuminanceSource(
            data,
            width,
            height,
            0,
            0,
            width,
            height,
            false,
        )
        val reader = MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true,
                ),
            )
        }
        return decodeBitmap(reader, BinaryBitmap(HybridBinarizer(source)))
            ?: decodeBitmap(reader, BinaryBitmap(GlobalHistogramBinarizer(source)))
    }

    /** The round-68 downsampled retry, mirroring `QrCodeAnalyzer.decodeDownsampled`. */
    private fun decodeDownsampled(
        reader: MultiFormatReader,
        data: ByteArray,
        width: Int,
        height: Int,
    ): String? {
        val downsampled = downsampleYuv2x(data, width, height)
        val source = PlanarYUVLuminanceSource(
            downsampled.data,
            downsampled.width,
            downsampled.height,
            0,
            0,
            downsampled.width,
            downsampled.height,
            false,
        )
        return decodeBitmap(reader, BinaryBitmap(HybridBinarizer(source)))
    }

    private fun decodeBitmap(reader: MultiFormatReader, bitmap: BinaryBitmap): String? =
        runCatching { reader.decodeWithState(bitmap).text }.getOrNull()

    private companion object {
        /** Side of the square test QR frame, in pixels. */
        const val SIZE = 200

        /** Side of the moiré test frame: downsampled to [SIZE]. */
        const val MOIRE_SIZE = 400

        /**
         * Moiré amplitude in luminance levels: 140 flips a black
         * module to 140 and a white one to 115, both across a
         * ~127 local threshold — enough to defeat both full-res
         * binarizers — while the 2x2 average cancels it exactly.
         */
        const val MOIRE_AMPLITUDE = 140.0

        /** A pairing payload shaped like the real one. */
        const val PAYLOAD = "relay://pair?v=1&id=abc&kind=desktop&name=Test&key=xyz"

        /**
         * A pairing payload shaped exactly like the real one: 134
         * chars (36-char UUID id, desktop kind, device name, 43-char
         * base64url Ed25519 key), error-correction M — a version-9
         * QR, 53x53 modules. At the 200 px test frame that is ~3.5
         * px per module, the same density that failed on the
         * tester's phone at 640x480.
         */
        const val DENSE_PAYLOAD =
            "relay://pair?v=1&id=123e4567-e89b-12d3-a456-426614174000" +
                "&kind=desktop&name=KozoHoshino" +
                "&key=ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopq"
    }
}
