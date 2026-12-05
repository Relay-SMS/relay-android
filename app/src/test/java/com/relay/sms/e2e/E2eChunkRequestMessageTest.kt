/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The missing-chunk request message: the JSON wire shape, the
 * strict validation (caps, allowlists, distinct in-range
 * indices), and the never-throws decode. Pure JVM — no crypto,
 * no Android APIs.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose body returns a value.
 */
class E2eChunkRequestMessageTest {

    private companion object {
        const val TID = "0123456789abcdef"
    }

    private fun request(
        tid: String = TID,
        kind: String = "m",
        ext: String = "mp4",
        total: Int = 20,
        missing: List<Int> = listOf(3, 17),
        key: Boolean = false,
    ) = E2eChunkRequestMessage.Request(tid, kind, ext, total, missing, key)

    @Test
    fun `encode then decode round-trips the request`() {
        val json = E2eChunkRequestMessage.encode(request())

        assertThat(json).isEqualTo(
            """{"v":1,"tid":"$TID","kind":"m","ext":"mp4","total":20,"missing":[3,17],"key":false}""",
        )
        assertThat(E2eChunkRequestMessage.decode(json)).isEqualTo(request())
    }

    @Test
    fun `encode sorts missing and decode sorts missing`() {
        val json = E2eChunkRequestMessage.encode(request(missing = listOf(17, 3)))

        assertThat(json).contains(""""missing":[3,17]""")
        val decoded = E2eChunkRequestMessage.decode(
            """{"v":1,"tid":"$TID","kind":"m","ext":"mp4","total":20,"missing":[17,3],"key":true}""",
        )
        assertThat(decoded!!.missing).containsExactly(3, 17).inOrder()
        assertThat(decoded.key).isTrue()
    }

    @Test
    fun `a key-only request with no missing indices is valid`() {
        val json = E2eChunkRequestMessage.encode(request(missing = emptyList(), key = true))

        assertThat(E2eChunkRequestMessage.decode(json))
            .isEqualTo(request(missing = emptyList(), key = true))
    }

    @Test
    fun `sticker and pack extensions are valid for the sticker kind`() {
        assertThat(
            E2eChunkRequestMessage.decode(
                E2eChunkRequestMessage.encode(request(kind = "s", ext = "webp", total = 4, missing = listOf(3))),
            ),
        ).isNotNull()
        assertThat(
            E2eChunkRequestMessage.decode(
                E2eChunkRequestMessage.encode(request(kind = "s", ext = "zip", total = 4, missing = listOf(3))),
            ),
        ).isNotNull()
    }

    @Test
    fun `decode rejects an unknown version and unknown keys`() {
        assertThat(
            E2eChunkRequestMessage.decode(
                """{"v":2,"tid":"$TID","kind":"m","ext":"mp4","total":20,"missing":[3],"key":false}""",
            ),
        ).isNull()
        assertThat(
            E2eChunkRequestMessage.decode(
                """{"v":1,"tid":"$TID","kind":"m","ext":"mp4","total":20,"missing":[3],"key":false,"x":1}""",
            ),
        ).isNull()
    }

    @Test
    fun `decode rejects a malformed transfer id`() {
        for (tid in listOf("not-hex", "0123", "0123456789ABCDEF", "0123456789abcdefg")) {
            assertThat(
                E2eChunkRequestMessage.decode(
                    """{"v":1,"tid":"$tid","kind":"m","ext":"mp4","total":20,"missing":[3],"key":false}""",
                ),
            ).isNull()
        }
    }

    @Test
    fun `decode rejects an unknown kind or extension`() {
        assertThat(E2eChunkRequestMessage.isValid(request(kind = "media"))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(kind = "g"))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(ext = "exe"))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(ext = "MP4"))).isFalse()
        // Allowlisted, but for the wrong kind.
        assertThat(E2eChunkRequestMessage.isValid(request(kind = "s", ext = "mp4"))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(kind = "m", ext = "zip"))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(kind = "m", ext = "tgs"))).isFalse()
    }

    @Test
    fun `decode rejects an out-of-cap total`() {
        assertThat(E2eChunkRequestMessage.isValid(request(total = 0))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(total = 65))).isFalse()
        assertThat(
            E2eChunkRequestMessage.isValid(request(total = 64, missing = listOf(64))),
        ).isTrue()
        assertThat(
            E2eChunkRequestMessage.decode(
                """{"v":1,"tid":"$TID","kind":"m","ext":"mp4","total":999,"missing":[3],"key":false}""",
            ),
        ).isNull()
    }

    @Test
    fun `decode rejects duplicate and out-of-range missing indices`() {
        assertThat(E2eChunkRequestMessage.isValid(request(missing = listOf(3, 3)))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(missing = listOf(0)))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(missing = listOf(21)))).isFalse()
        assertThat(E2eChunkRequestMessage.isValid(request(missing = listOf(-1)))).isFalse()
    }

    @Test
    fun `decode rejects an empty missing list with no key request`() {
        assertThat(
            E2eChunkRequestMessage.decode(
                """{"v":1,"tid":"$TID","kind":"m","ext":"mp4","total":20,"missing":[],"key":false}""",
            ),
        ).isNull()
    }

    @Test
    fun `decode rejects bad json and oversized input`() {
        assertThat(E2eChunkRequestMessage.decode("not json")).isNull()
        assertThat(E2eChunkRequestMessage.decode("")).isNull()
        assertThat(E2eChunkRequestMessage.decode("""{"v":1}""")).isNull()
        assertThat(E2eChunkRequestMessage.decode("x".repeat(2048))).isNull()
    }

    @Test
    fun `encode throws on an invalid request`() {
        assertThrows<IllegalArgumentException> {
            E2eChunkRequestMessage.encode(request(total = 65))
        }
        assertThrows<IllegalArgumentException> {
            E2eChunkRequestMessage.encode(request(missing = listOf(3, 3)))
        }
    }

    @Test
    fun `the handler mapping names media sticker and pack kinds`() {
        with(E2eChunkRequestMessage) {
            val media = request().toChunkRequest()
            assertThat(media.kind).isEqualTo(E2eChunkRequest.KIND_MEDIA)
            assertThat(media.ext).isEqualTo("mp4")
            assertThat(media.missing).containsExactly(3, 17).inOrder()
            assertThat(media.key).isEmpty()

            val sticker = request(kind = "s", ext = "webp", total = 4, missing = listOf(3)).toChunkRequest()
            assertThat(sticker.kind).isEqualTo(E2eChunkRequest.KIND_STICKER)
            assertThat(sticker.ext).isEqualTo("webp")

            val pack = request(kind = "s", ext = "zip", total = 4, missing = listOf(3)).toChunkRequest()
            assertThat(pack.kind).isEqualTo(E2eChunkRequest.KIND_PACK)
            assertThat(pack.ext).isNull()
        }
    }
}
