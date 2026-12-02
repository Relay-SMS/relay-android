/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** Telegram `.tgs` validation: gunzip, Lottie shape, canvas size, caps. */
class TelegramStickerTest {

    @Test
    fun `a valid tgs parses with its canvas`() {
        val info = parseTelegramSticker(tgs(json(w = 512, h = 512)))!!
        assertThat(info.width).isEqualTo(512)
        assertThat(info.height).isEqualTo(512)
        assertThat(info.json).contains("\"layers\"")
    }

    @Test
    fun `a valid tgs validates as a sticker`() {
        assertThat(validateStickerImage(tgs(json(w = 512, h = 256))))
            .isEqualTo(Result.success(StickerImageFormat.TGS))
    }

    @Test
    fun `a wrong-sized tgs canvas needs resize`() {
        assertThat(validateStickerImage(tgs(json(w = 256, h = 256))))
            .isEqualTo(Result.failure(StickerImageError.AnimatedNeedsResize))
    }

    @Test
    fun `non-gzip bytes are not a tgs`() {
        assertThat(parseTelegramSticker(json(w = 512, h = 512).toByteArray())).isNull()
        assertThat(isTelegramStickerBytes(byteArrayOf(0x1F, 0x8B.toByte()))).isTrue()
    }

    @Test
    fun `gzip of non-Lottie JSON is refused`() {
        assertThat(parseTelegramSticker(tgs("""{"hello":"world"}"""))).isNull()
        assertThat(parseTelegramSticker(tgs(json(w = 512, h = 512, layers = "[]")))).isNull()
    }

    @Test
    fun `a decompression bomb is refused by the JSON cap`() {
        val huge = json(w = 512, h = 512, extra = ",\"pad\":\"" + "x".repeat(3 * 1024 * 1024) + "\"")
        assertThat(parseTelegramSticker(tgs(huge))).isNull()
    }

    private fun json(w: Int, h: Int, layers: String = """[{"ty":4}]""", extra: String = ""): String =
        """{"v":"5.5.2","fr":60,"ip":0,"op":60,"w":$w,"h":$h,"layers":$layers$extra}"""

    private fun tgs(json: String): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        return out.toByteArray()
    }
}
