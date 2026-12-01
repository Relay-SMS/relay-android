/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Round 72 — the `set_chat_background` frame's pure shape: the
 * build, the validation, and the brightness conversion. No
 * Android, no I/O — the frame encode/decode, the hub relay, the
 * receive-and-apply path and the snapshot all share these
 * functions, so they are pinned here.
 */
class ChatBackgroundSyncTest {

    /** Three JPEG-magic bytes plus a payload byte (`FF D8 FF 00`). */
    private val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00.toByte())
    private val jpegB64 = Base64.getEncoder().encodeToString(jpegBytes)
    private val jpegB64Url = Base64.getUrlEncoder().encodeToString(jpegBytes)

    @Test fun `an image builds with standard base64 and the brightness in 0-100`() {
        val frame = buildSetChatBackground(123L, jpegBytes, null, 0.5f)
        assertThat(frame.conversationId).isEqualTo("123")
        assertThat(frame.kind).isEqualTo("image")
        assertThat(frame.imageB64).isEqualTo(jpegB64)
        assertThat(frame.brightness).isEqualTo(50)
        assertThat(frame.color).isNull()
    }

    @Test fun `a colour builds with the uppercase hex and no image or brightness`() {
        val frame = buildSetChatBackground(123L, null, 0xFFC2185B.toInt(), 0.5f)
        assertThat(frame.kind).isEqualTo("color")
        assertThat(frame.color).isEqualTo("#C2185B")
        assertThat(frame.imageB64).isNull()
        assertThat(frame.brightness).isNull()
    }

    @Test fun `neither image nor colour builds a clear`() {
        val frame = buildSetChatBackground(123L, null, null, 0.5f)
        assertThat(frame.kind).isEqualTo("clear")
        assertThat(frame.color).isNull()
        assertThat(frame.imageB64).isNull()
        assertThat(frame.brightness).isNull()
    }

    @Test fun `an image wins over a colour when both are given`() {
        val frame = buildSetChatBackground(123L, jpegBytes, 0xFFC2185B.toInt(), null)
        assertThat(frame.kind).isEqualTo("image")
        assertThat(frame.color).isNull()
    }

    @Test fun `brightness converts both ways, rounding to the nearest point`() {
        assertThat(brightnessToWire(null)).isNull()
        assertThat(brightnessToWire(0f)).isEqualTo(0)
        assertThat(brightnessToWire(1f)).isEqualTo(100)
        assertThat(brightnessToWire(0.505f)).isEqualTo(51)
        assertThat(brightnessToWire(0.004f)).isEqualTo(0)
    }

    @Test fun `a valid image frame validates with its bytes and brightness`() {
        val update = SyncProtocol.SetChatBackground(
            conversationId = "123",
            kind = "image",
            imageB64 = jpegB64,
            brightness = 75,
        ).toBackgroundUpdate()
        assertThat(update).isInstanceOf(ChatBackgroundUpdate.Image::class.java)
        val image = update as ChatBackgroundUpdate.Image
        assertThat(image.bytes).isEqualTo(jpegBytes)
        assertThat(image.brightness).isEqualTo(0.75f)
    }

    @Test fun `an image without brightness validates with a null brightness`() {
        val update = SyncProtocol.SetChatBackground(
            conversationId = "123",
            kind = "image",
            imageB64 = jpegB64,
        ).toBackgroundUpdate()
        assertThat((update as ChatBackgroundUpdate.Image).brightness).isNull()
    }

    @Test fun `base64url bytes validate too`() {
        val update = SyncProtocol.SetChatBackground(
            conversationId = "123",
            kind = "image",
            imageB64 = jpegB64Url,
        ).toBackgroundUpdate()
        assertThat((update as ChatBackgroundUpdate.Image).bytes).isEqualTo(jpegBytes)
    }

    @Test fun `a valid colour frame validates to its argb`() {
        val update = SyncProtocol.SetChatBackground(
            conversationId = "123",
            kind = "color",
            color = "#c2185b",
        ).toBackgroundUpdate()
        assertThat(update).isEqualTo(ChatBackgroundUpdate.Color(0xFFC2185B.toInt()))
    }

    @Test fun `a clear frame validates`() {
        val update = SyncProtocol.SetChatBackground(
            conversationId = "123",
            kind = "clear",
        ).toBackgroundUpdate()
        assertThat(update).isEqualTo(ChatBackgroundUpdate.Clear)
    }

    @Test fun `an unknown kind is invalid`() {
        assertThat(
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "gradient")
                .toBackgroundUpdate(),
        ).isNull()
    }

    @Test fun `an image without bytes is invalid`() {
        assertThat(
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "image")
                .toBackgroundUpdate(),
        ).isNull()
    }

    @Test fun `undecodable bytes are invalid`() {
        assertThat(
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "image",
                imageB64 = "!!!not-base64!!!",
            ).toBackgroundUpdate(),
        ).isNull()
    }

    @Test fun `non-JPEG bytes are invalid`() {
        val png = Base64.getEncoder().encodeToString(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        assertThat(
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "image", imageB64 = png)
                .toBackgroundUpdate(),
        ).isNull()
    }

    @Test fun `an oversized image is invalid`() {
        val big = ByteArray(MAX_CHAT_BACKGROUND_IMAGE_BYTES + 1)
        big[0] = 0xFF.toByte()
        big[1] = 0xD8.toByte()
        big[2] = 0xFF.toByte()
        assertThat(
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "image",
                imageB64 = Base64.getEncoder().encodeToString(big),
            ).toBackgroundUpdate(),
        ).isNull()
    }

    @Test fun `a malformed colour is invalid`() {
        assertThat(
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "color", color = "red")
                .toBackgroundUpdate(),
        ).isNull()
        assertThat(
            SyncProtocol.SetChatBackground(conversationId = "123", kind = "color")
                .toBackgroundUpdate(),
        ).isNull()
    }

    @Test fun `a brightness outside 0-100 is invalid`() {
        assertThat(
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "image",
                imageB64 = jpegB64,
                brightness = 101,
            ).toBackgroundUpdate(),
        ).isNull()
        assertThat(
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "image",
                imageB64 = jpegB64,
                brightness = -1,
            ).toBackgroundUpdate(),
        ).isNull()
    }
}
