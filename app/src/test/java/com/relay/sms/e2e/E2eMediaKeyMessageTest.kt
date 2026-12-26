/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.crypto.AeadCipher
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Media key message codec tests (round 48, design §3 — the FIXED
 * contract with Worker 1b's receiver): JSON round-trip, validation,
 * and the part-filename mapping. Pure JVM — no Android APIs.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose body returns a value.
 */
class E2eMediaKeyMessageTest {

    private val cipher = AeadCipher()

    private fun sampleKey(
        name: String? = "photo.jpg",
        captionB64: String? = null,
        thumbB64: String? = null,
        messageId: String? = null,
    ) =
        E2eMediaKeyMessage.MediaKey(
            id = "0123456789abcdef",
            key = ByteArray(32) { it.toByte() },
            mime = "image/jpeg",
            sizeBytes = 123_456L,
            sha256Hex = "a".repeat(64),
            fileName = name,
            captionB64 = captionB64,
            thumbB64 = thumbB64,
            messageId = messageId,
        )

    @Test
    fun `encode then decode round-trips every field`() {
        val key = sampleKey()

        val decoded = E2eMediaKeyMessage.decode(E2eMediaKeyMessage.encode(key))

        assertThat(decoded).isEqualTo(key)
    }

    @Test
    fun `compact v3 round-trips and is far shorter than v1`() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val key = sampleKey(name = "sticker.webp", messageId = uuid)
        val compact = E2eMediaKeyMessage.encodeCompact(key)
        // ~112 chars: with Olm overhead this fits two RLY1
        // fragments where the v1 object needed four.
        assertThat(compact.length).isLessThan(130)
        assertThat(E2eMediaKeyMessage.encode(key).length).isGreaterThan(200)
        val decoded = E2eMediaKeyMessage.decode(compact)!!
        assertThat(decoded.id).isEqualTo(key.id)
        assertThat(decoded.key.toList()).isEqualTo(key.key.toList())
        assertThat(decoded.mime).isEqualTo(key.mime)
        assertThat(decoded.sizeBytes).isEqualTo(key.sizeBytes)
        assertThat(decoded.fileName).isEqualTo("sticker.webp")
        assertThat(decoded.messageId).isEqualTo(uuid)
        assertThat(decoded.sha256Hex).isEqualTo(E2eMediaKeyMessage.TRANSFER_SHA256)
    }

    @Test
    fun `binary v4 is 51 bytes and pads to two fragments`() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val rawKey = ByteArray(32) { it.toByte() }
        val key = E2eMediaKeyMessage.MediaKey(
            id = E2eMediaKeyMessage.derivedFileIdFromKey(rawKey),
            key = rawKey,
            mime = "image/webp",
            sizeBytes = 307_200L,
            sha256Hex = "a".repeat(64),
            fileName = "sticker-123.webp",
            messageId = uuid,
        )
        val binary = E2eMediaKeyMessage.encodeBinary(key)!!
        assertThat(binary.size).isEqualTo(51)
        val decoded = E2eMediaKeyMessage.decodeBinary(binary)!!
        assertThat(decoded.id).isEqualTo(key.id)
        assertThat(decoded.key.toList()).isEqualTo(rawKey.toList())
        assertThat(decoded.mime).isEqualTo("image/webp")
        assertThat(decoded.messageId).isEqualTo(uuid)
        // Olm AES-CBC PKCS7 padding rounds 51 plaintext bytes
        // to 64 ciphertext; + ~47 overhead + 3 header = 114
        // payload bytes = 152 base64 chars, past one fragment's
        // 142 — two segments (Kristin's sticker, 2026-12-26).
        val padded = (binary.size / 16 + 1) * 16
        val olmSized = ByteArray(padded + 47)
        val fragments = E2eWireFormat.encode(
            "abcdef",
            EncryptedMessage(OlmMessageType.NORMAL, olmSized),
            E2eWireFormat.PayloadType.MEDIA_KEY,
        )
        assertThat(fragments).hasSize(2)
        assertThat(E2eMediaKeyMessage.encodeCompact(key).length).isGreaterThan(110)
    }

    @Test
    fun `binary v9 short key is 35 bytes and fits one fragment`() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val rawKey = ByteArray(16) { it.toByte() }
        val key = E2eMediaKeyMessage.MediaKey(
            id = E2eMediaKeyMessage.derivedFileIdFromKey(rawKey),
            key = rawKey,
            mime = "image/webp",
            sizeBytes = 307_200L,
            sha256Hex = "a".repeat(64),
            fileName = "sticker-123.webp",
            messageId = uuid,
        )
        val binary = E2eMediaKeyMessage.encodeBinary(key)!!
        assertThat(binary[0].toInt()).isEqualTo(
            E2eMediaKeyMessage.BINARY_SHORT_FORMAT_VERSION,
        )
        assertThat(binary.size).isEqualTo(35)
        val decoded = E2eMediaKeyMessage.decodeBinary(binary)!!
        assertThat(decoded.key.toList()).isEqualTo(rawKey.toList())
        assertThat(decoded.messageId).isEqualTo(uuid)
        assertThat(decoded.fileName).startsWith("sticker-")
        // 35 pads to 48; + 47 overhead + 3 header = 98 payload
        // bytes = 132 base64 chars, one fragment.
        val padded = (binary.size / 16 + 1) * 16
        val fragments = E2eWireFormat.encode(
            "abcdef",
            EncryptedMessage(OlmMessageType.NORMAL, ByteArray(padded + 47)),
            E2eWireFormat.PayloadType.MEDIA_KEY,
        )
        assertThat(fragments).hasSize(1)
    }

    @Test
    fun `binary sticker key keeps sticker identity for labels`() {
        val rawKey = ByteArray(32) { it.toByte() }
        val key = E2eMediaKeyMessage.MediaKey(
            id = E2eMediaKeyMessage.derivedFileIdFromKey(rawKey),
            key = rawKey,
            mime = "image/png",
            sizeBytes = 1L,
            sha256Hex = "a".repeat(64),
            fileName = "sticker-123-512.png",
        )
        val decoded = E2eMediaKeyMessage.decodeBinary(
            E2eMediaKeyMessage.encodeBinary(key)!!,
        )!!
        assertThat(decoded.fileName).startsWith("sticker-")
        assertThat(encryptedMediaPreviewLabel(decoded.fileName, decoded.mime))
            .isEqualTo("🏷️ Sticker")
    }

    @Test
    fun `binary v5 carries caption keys and malformed bytes refuse`() {
        val rawKey = ByteArray(32) { it.toByte() }
        val captioned = E2eMediaKeyMessage.MediaKey(
            id = E2eMediaKeyMessage.derivedFileIdFromKey(rawKey),
            key = rawKey,
            mime = "image/webp",
            sizeBytes = 1L,
            sha256Hex = "a".repeat(64),
            fileName = "sticker.webp",
            captionB64 = "AAAA",
        )
        // A caption key rides the v5 form (raw envelope), not v4.
        val binary = E2eMediaKeyMessage.encodeBinary(captioned)
        assertThat(binary).isNotNull()
        assertThat(binary!![0].toInt()).isEqualTo(
            E2eMediaKeyMessage.BINARY_CAPTION_FORMAT_VERSION,
        )
        assertThat(E2eMediaKeyMessage.decodeBinary(binary)!!.captionB64)
            .isEqualTo("AAAA")
        assertThat(E2eMediaKeyMessage.decodeBinary(ByteArray(51))).isNull()
        assertThat(E2eMediaKeyMessage.decodeBinary(ByteArray(0))).isNull()
    }

    @Test
    fun `compact v3 trims trailing nulls and rejects malformed arrays`() {
        val compact = E2eMediaKeyMessage.encodeCompact(sampleKey(name = null))
        val decoded = E2eMediaKeyMessage.decode(compact)!!
        assertThat(decoded.fileName).isNull()
        assertThat(decoded.messageId).isNull()
        assertThat(E2eMediaKeyMessage.decode("[3]")).isNull()
        assertThat(E2eMediaKeyMessage.decode("[2,\"x\",\"y\",\"j\",1]")).isNull()
        assertThat(E2eMediaKeyMessage.decode("[]")).isNull()
    }

    @Test
    fun `round-trip keeps a null filename null`() {
        val key = sampleKey(name = null)

        val decoded = E2eMediaKeyMessage.decode(E2eMediaKeyMessage.encode(key))

        assertThat(decoded).isEqualTo(key)
        assertThat(decoded!!.fileName).isNull()
    }

    @Test
    fun `round-trip escapes quotes backslashes and unicode in the filename`() {
        val key = sampleKey(name = "ma \"photo\" \\ été 🎉.jpg")

        val decoded = E2eMediaKeyMessage.decode(E2eMediaKeyMessage.encode(key))

        assertThat(decoded).isEqualTo(key)
    }

    @Test
    fun `the encoded JSON carries the fixed contract fields`() {
        val json = E2eMediaKeyMessage.encode(sampleKey())

        assertThat(json).contains("\"v\":1")
        assertThat(json).contains("\"id\":\"0123456789abcdef\"")
        assertThat(json).contains("\"mime\":\"image/jpeg\"")
        assertThat(json).contains("\"size\":123456")
        assertThat(json).contains("\"sha256\":\"${"a".repeat(64)}\"")
        assertThat(json).contains("\"name\":\"photo.jpg\"")
        assertThat(json).contains("\"key\":\"${Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })}\"")
    }

    @Test
    fun `decode rejects malformed JSON`() {
        assertThat(E2eMediaKeyMessage.decode("{not json")).isNull()
        assertThat(E2eMediaKeyMessage.decode("")).isNull()
        assertThat(E2eMediaKeyMessage.decode("[]")).isNull()
    }

    @Test
    fun `decode rejects a wrong version`() {
        val json = E2eMediaKeyMessage.encode(sampleKey()).replace("\"v\":1", "\"v\":2")

        assertThat(E2eMediaKeyMessage.decode(json)).isNull()
    }

    @Test
    fun `decode rejects a malformed file id`() {
        val short = E2eMediaKeyMessage.encode(sampleKey()).replace("0123456789abcdef", "0123")
        val upper = E2eMediaKeyMessage.encode(sampleKey()).replace("0123456789abcdef", "0123456789ABCDEF")

        assertThat(E2eMediaKeyMessage.decode(short)).isNull()
        assertThat(E2eMediaKeyMessage.decode(upper)).isNull()
    }

    @Test
    fun `decode rejects a key that is not 32 bytes`() {
        val shortKey = E2eMediaKeyMessage.encode(sampleKey()).replace(
            Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
            Base64.getEncoder().encodeToString(ByteArray(16)),
        )
        val badBase64 = E2eMediaKeyMessage.encode(sampleKey()).replace(
            Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
            "!!!not-base64!!!",
        )

        assertThat(E2eMediaKeyMessage.decode(shortKey)).isNull()
        assertThat(E2eMediaKeyMessage.decode(badBase64)).isNull()
    }

    @Test
    fun `decode rejects a blank mime a negative size and a bad sha256`() {
        val blankMime = E2eMediaKeyMessage.encode(sampleKey()).replace("\"image/jpeg\"", "\"  \"")
        val negativeSize = E2eMediaKeyMessage.encode(sampleKey()).replace("\"size\":123456", "\"size\":-1")
        val badSha = E2eMediaKeyMessage.encode(sampleKey()).replace("a".repeat(64), "zz".repeat(32))

        assertThat(E2eMediaKeyMessage.decode(blankMime)).isNull()
        assertThat(E2eMediaKeyMessage.decode(negativeSize)).isNull()
        assertThat(E2eMediaKeyMessage.decode(badSha)).isNull()
    }

    @Test
    fun `decode ignores unknown fields for forward compatibility`() {
        val json = E2eMediaKeyMessage.encode(sampleKey())
            .replaceFirst("{", "{\"future\":\"ignored\",")

        assertThat(E2eMediaKeyMessage.decode(json)).isEqualTo(sampleKey())
    }

    @Test
    fun `generateFileId yields 16 lowercase hex chars and is unique`() {
        val ids = (1..100).map { E2eMediaKeyMessage.generateFileId() }

        assertThat(ids).containsNoDuplicates()
        for (id in ids) {
            assertThat(id).matches("[0-9a-f]{16}")
        }
    }

    @Test
    fun `generateKey yields 32 random bytes`() {
        val key = E2eMediaKeyMessage.generateKey()

        assertThat(key.size).isEqualTo(32)
        assertThat(key).isNotEqualTo(ByteArray(32))
    }

    @Test
    fun `partFileName and fileIdFromPartName round-trip`() {
        val name = E2eMediaKeyMessage.partFileName("0123456789abcdef")

        assertThat(name).isEqualTo("relay-media-0123456789abcdef.bin")
        assertThat(E2eMediaKeyMessage.fileIdFromPartName(name)).isEqualTo("0123456789abcdef")
    }

    @Test
    fun `fileIdFromPartName rejects plain attachment names`() {
        assertThat(E2eMediaKeyMessage.fileIdFromPartName("photo.jpg")).isNull()
        assertThat(E2eMediaKeyMessage.fileIdFromPartName("relay-media-0123.bin")).isNull()
        assertThat(E2eMediaKeyMessage.fileIdFromPartName("relay-media-0123456789ABCDEF.bin")).isNull()
        assertThat(E2eMediaKeyMessage.fileIdFromPartName("relay-media-0123456789abcdef.jpg")).isNull()
    }

    @Test
    fun `toString never prints the key`() {
        val text = sampleKey().toString()

        assertThat(text).doesNotContain(Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }))
        assertThat(text).contains("0123456789abcdef")
    }

    // ─────────────── Round 69 — captions ───────────────

    @Test
    fun `caption encrypts and decrypts round-trip through encode and decode`() {
        val caption = "regarde ce coucher de soleil 🎉"
        val cap = E2eMediaKeyMessage.encryptCaption(
            cipher,
            ByteArray(32) { it.toByte() },
            "0123456789abcdef",
            caption,
        )
        val key = sampleKey(captionB64 = cap)

        val decoded = E2eMediaKeyMessage.decode(E2eMediaKeyMessage.encode(key))

        assertThat(decoded).isEqualTo(key)
        assertThat(E2eMediaKeyMessage.decryptCaption(cipher, decoded!!)).isEqualTo(caption)
    }

    @Test
    fun `encryptCaption returns null for a blank caption`() {
        assertThat(
            E2eMediaKeyMessage.encryptCaption(
                cipher,
                ByteArray(32) { it.toByte() },
                "0123456789abcdef",
                "   ",
            ),
        ).isNull()
    }

    @Test
    fun `decryptCaption returns null for another key or another file id`() {
        val keyBytes = ByteArray(32) { it.toByte() }
        val cap = E2eMediaKeyMessage.encryptCaption(
            cipher,
            keyBytes,
            "0123456789abcdef",
            "secret caption",
        )!!
        val otherKey = E2eMediaKeyMessage.MediaKey(
            id = "0123456789abcdef",
            key = ByteArray(32) { (it + 1).toByte() },
            mime = "image/jpeg",
            sizeBytes = 123_456L,
            sha256Hex = "a".repeat(64),
            fileName = "photo.jpg",
            captionB64 = cap,
        )
        val otherId = E2eMediaKeyMessage.MediaKey(
            id = "fedcba9876543210",
            key = keyBytes,
            mime = "image/jpeg",
            sizeBytes = 123_456L,
            sha256Hex = "a".repeat(64),
            fileName = "photo.jpg",
            captionB64 = cap,
        )

        assertThat(E2eMediaKeyMessage.decryptCaption(cipher, otherKey)).isNull()
        assertThat(E2eMediaKeyMessage.decryptCaption(cipher, otherId)).isNull()
    }

    @Test
    fun `decryptCaption returns null for a tampered caption`() {
        val cap = E2eMediaKeyMessage.encryptCaption(
            cipher,
            ByteArray(32) { it.toByte() },
            "0123456789abcdef",
            "secret caption",
        )!!
        val tampered = cap.dropLast(1) + if (cap.last() == 'A') 'B' else 'A'
        val key = sampleKey(captionB64 = tampered)

        assertThat(E2eMediaKeyMessage.decryptCaption(cipher, key)).isNull()
    }

    @Test
    fun `decode of a key without cap yields no encrypted caption`() {
        val keyB64 = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val oldJson = "{\"v\":1,\"id\":\"0123456789abcdef\",\"key\":\"$keyB64\"," +
            "\"mime\":\"image/jpeg\",\"size\":123456," +
            "\"sha256\":\"${"a".repeat(64)}\",\"name\":\"photo.jpg\"}"

        val decoded = E2eMediaKeyMessage.decode(oldJson)

        assertThat(decoded).isEqualTo(sampleKey())
        assertThat(decoded!!.captionB64).isNull()
        assertThat(E2eMediaKeyMessage.decryptCaption(cipher, decoded)).isNull()
    }

    @Test
    fun `toString never prints the caption`() {
        val cap = E2eMediaKeyMessage.encryptCaption(
            cipher,
            ByteArray(32) { it.toByte() },
            "0123456789abcdef",
            "secret caption",
        )
        val text = sampleKey(captionB64 = cap).toString()

        assertThat(text).doesNotContain("secret caption")
        assertThat(text).doesNotContain(cap)
        assertThat(text).contains("captionPresent=true")
    }

    @Test
    fun `thumb encrypts and decrypts round-trip through encode and decode`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        val thumb = E2eMediaKeyMessage.encryptThumb(
            cipher,
            ByteArray(32) { it.toByte() },
            "0123456789abcdef",
            jpeg,
        )
        val decoded = E2eMediaKeyMessage.decode(
            E2eMediaKeyMessage.encode(sampleKey(thumbB64 = thumb)),
        )
        assertThat(E2eMediaKeyMessage.decryptThumb(cipher, decoded!!))
            .isEqualTo(jpeg)
    }

    @Test
    fun `decode of a key without thumb yields no preview`() {
        val decoded = E2eMediaKeyMessage.decode(
            E2eMediaKeyMessage.encode(sampleKey()),
        )
        assertThat(decoded!!.thumbB64).isNull()
    }

    @Test
    fun `encryptThumb refuses oversize previews`() {
        val thumb = E2eMediaKeyMessage.encryptThumb(
            cipher,
            ByteArray(32) { it.toByte() },
            "0123456789abcdef",
            ByteArray(E2eMediaKeyMessage.MAX_THUMB_BYTES + 1),
        )
        assertThat(thumb).isNull()
    }

    @Test
    fun `message id round-trips and a malformed one decodes to null`() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val decoded = E2eMediaKeyMessage.decode(
            E2eMediaKeyMessage.encode(sampleKey(messageId = uuid)),
        )
        assertThat(decoded!!.messageId).isEqualTo(uuid)

        val malformed = E2eMediaKeyMessage.encode(sampleKey())
            .replace("\"name\"", "\"mid\":\"not-a-uuid\",\"name\"")
        val decodedMalformed = E2eMediaKeyMessage.decode(malformed)
        assertThat(decodedMalformed).isNotNull()
        assertThat(decodedMalformed!!.messageId).isNull()
    }

    @Test
    fun `transfer envelope expands to distinct derived chunk keys`() {
        val transfer = E2eMediaKeyMessage.TransferKey(
            transferId = "media:0123456789abcdef",
            master = ByteArray(32) { (it + 1).toByte() },
            total = 10,
            mime = "video/mp4",
            leaderName = "relay-media-0123456789abcdef-1-of-10.mp4.part",
            chunkBytes = 220 * 1024,
            totalSizeBytes = 2_100_000L,
        )
        val json = E2eMediaKeyMessage.encodeTransfer(transfer)
        val decoded = E2eMediaKeyMessage.decodeTransfer(json)!!
        val keys = E2eMediaKeyMessage.expandTransfer(decoded)

        assertThat(keys).hasSize(10)
        assertThat(keys.map { it.id }.distinct()).hasSize(10)
        assertThat(keys.map { it.key.toList() }.distinct()).hasSize(10)
        assertThat(keys[9].fileName)
            .isEqualTo("relay-media-0123456789abcdef-10-of-10.mp4.part")
        assertThat(keys[9].sizeBytes).isEqualTo(2_100_000L - 9L * 220 * 1024)
        assertThat(json).doesNotContain("null")
        assertThat(json.length).isLessThan(260)
    }

    @Test
    fun `derived chunk ciphertext binds transfer and index`() {
        val transfer = E2eMediaKeyMessage.TransferKey(
            transferId = "media:0123456789abcdef",
            master = ByteArray(32) { (it + 3).toByte() },
            total = 3,
            mime = "image/jpeg",
            leaderName = "relay-media-0123456789abcdef-1-of-3.jpg.part",
            chunkBytes = 220 * 1024,
        )
        val key = E2eMediaKeyMessage.expandTransfer(transfer)[1]
        val plain = "chunk bytes".toByteArray()
        val sealed = cipher.encryptRaw(
            key.key,
            plain,
            E2eMediaKeyMessage.chunkAad(transfer.transferId, 2),
        )
        val opened = cipher.decryptRaw(
            key.key,
            (sealed as com.relay.sms.core.result.Outcome.Success).value,
            E2eMediaKeyMessage.chunkAad(transfer.transferId, 2),
        )
        val wrongIndex = cipher.decryptRaw(
            key.key,
            (sealed as com.relay.sms.core.result.Outcome.Success).value,
            E2eMediaKeyMessage.chunkAad(transfer.transferId, 3),
        )

        assertThat(
            (opened as com.relay.sms.core.result.Outcome.Success).value,
        ).isEqualTo(plain)
        assertThat(wrongIndex)
            .isInstanceOf(com.relay.sms.core.result.Outcome.Failure::class.java)
    }

    @Test
    fun `v1 encode omits null optional fields`() {
        val json = E2eMediaKeyMessage.encode(sampleKey(name = null))

        assertThat(json).doesNotContain("null")
        assertThat(E2eMediaKeyMessage.decode(json)).isEqualTo(sampleKey(name = null))
    }
}
