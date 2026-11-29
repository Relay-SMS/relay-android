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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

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
    private fun encodeQr(text: String) = QRCodeWriter().encode(
        text,
        BarcodeFormat.QR_CODE,
        SIZE,
        SIZE,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
    )

    /**
     * The decode path `QrCodeAnalyzer.decode` uses, mirrored here
     * because the analyzer itself is private: TRY_HARDER + QR-only
     * hints, decoded with `decodeWithState` (plain `decode()` clears
     * the hints — ZXing 3.5.4's `MultiFormatReader.decode` calls
     * `setHints(null)`), HybridBinarizer first with a
     * GlobalHistogramBinarizer retry.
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
    }

    private fun decodeBitmap(reader: MultiFormatReader, bitmap: BinaryBitmap): String? =
        runCatching { reader.decodeWithState(bitmap).text }.getOrNull()

    private companion object {
        /** Side of the square test QR frame, in pixels. */
        const val SIZE = 200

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
