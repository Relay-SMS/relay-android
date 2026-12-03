/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import java.io.ByteArrayInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Round A — Signal sticker-pack cryptography, implemented from Signal's
 * public sticker protocol (see signalstickers-client's
 * STICKERS_INTERNALS.md and the stickerclient Elixir port):
 *
 * - CDN: `https://cdn.signal.org/stickers/{pack_id}/manifest.proto` and
 *   `https://cdn.signal.org/stickers/{pack_id}/full/{sticker_id}`.
 * - The 32-byte `pack_key` (hex in the link) is split by HKDF-SHA256
 *   into a 32-byte AES key + a 32-byte HMAC key.
 * - Every blob (manifest + each sticker) is a Signal attachment
 *   ciphertext: `IV (16) || AES-256-CBC ciphertext || HMAC-SHA256
 *   (32)`, the MAC covering IV + ciphertext.
 * - The manifest is a protobuf: `StickerPackManifest { title = 1,
 *   author = 2, cover = 3, stickers = 4 }` with `Sticker { id = 1,
 *   emoji = 2 }`.
 *
 * Pure JVM (`javax.crypto` only) so the key derivation, the
 * decrypt round-trip and the protobuf reader are unit-tested. The
 * HTTP fetch lives in the app module
 * ([com.relay.sms.stickers.SignalStickerPackDownloader]).
 *
 * VERIFIED: the HKDF `info` string is "Sticker Pack" (with a space),
 * matching signalstickers-client's `derive_key`
 * (`info = b"Sticker Pack"`, salt 32 zero bytes, 512 bytes derived,
 * first 64 used — identical to a 64-byte derive). The previous value
 * "Signal_Stickers" was wrong and derived completely different keys,
 * so every real pack failed the HMAC check and the installer reported
 * "couldn't open this Signal pack" ([InstallRejection.DECRYPT_FAILED]).
 * The pinned-keys test below locks the value so it cannot regress.
 * The link parser, the endpoints and the attachment-cipher layout
 * above ARE verified against the public clients.
 */
object SignalStickerCrypto {

    /** HKDF info string for Signal sticker packs. See the KDoc above. */
    const val HKDF_INFO = "Sticker Pack"

    /** Salt for the HKDF extract step: 32 zero bytes. */
    private val HKDF_SALT = ByteArray(32)

    /** The derived pair: AES-256 key + HMAC-SHA256 key. */
    data class DerivedKeys(val aesKey: ByteArray, val hmacKey: ByteArray)

    /** HKDF-SHA256 (RFC 5869): 64 bytes out (32 AES + 32 HMAC). */
    fun deriveKeys(packKey: ByteArray): DerivedKeys {
        require(packKey.size == 32) { "pack_key must be 32 bytes" }
        val okm = hkdfSha256(HKDF_SALT, packKey, HKDF_INFO.toByteArray(Charsets.UTF_8), 64)
        return DerivedKeys(
            aesKey = okm.copyOfRange(0, 32),
            hmacKey = okm.copyOfRange(32, 64),
        )
    }

    /** RFC 5869 HKDF with SHA-256. */
    fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val realSalt = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(realSalt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var produced = 0
        var counter = 1
        while (produced < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - produced)
            previous.copyInto(out, produced, 0, take)
            produced += take
            counter++
        }
        return out
    }

    /**
     * Decrypts one Signal attachment ciphertext (`IV || ciphertext ||
     * MAC`): verifies the HMAC first, then AES-256-CBC-decrypts.
     * `null` on any failure (short input, bad MAC, bad padding) — the
     * caller maps it to DECRYPT_FAILED.
     */
    fun decryptAttachment(blob: ByteArray, keys: DerivedKeys): ByteArray? = runCatching {
        if (blob.size < 16 + 32 + 16) return@runCatching null
        val iv = blob.copyOfRange(0, 16)
        val macBytes = blob.copyOfRange(blob.size - 32, blob.size)
        val ciphertext = blob.copyOfRange(16, blob.size - 32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keys.hmacKey, "HmacSHA256"))
        mac.update(iv)
        mac.update(ciphertext)
        val expected = mac.doFinal()
        if (!expected.contentEquals(macBytes)) return@runCatching null
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.aesKey, "AES"), IvParameterSpec(iv))
        cipher.doFinal(ciphertext)
    }.getOrNull()

    /**
     * Encrypts in the same layout (test round-trip + the pack exporter
     * never needs it — Relay packs are stored in the clear locally).
     */
    fun encryptAttachment(plaintext: ByteArray, keys: DerivedKeys, iv: ByteArray): ByteArray {
        require(iv.size == 16) { "IV must be 16 bytes" }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.aesKey, "AES"), IvParameterSpec(iv))
        val ciphertext = cipher.doFinal(plaintext)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keys.hmacKey, "HmacSHA256"))
        mac.update(iv)
        mac.update(ciphertext)
        return iv + ciphertext + mac.doFinal()
    }

    /** A parsed Signal manifest, converted to Relay's install model. */
    data class SignalManifest(
        val title: String,
        val author: String?,
        /** Sticker ids in pack order; the cover id is one of them. */
        val stickerIds: List<Int>,
        /** Sticker id → emoji. */
        val emojiById: Map<Int, String>,
        /** The cover sticker's id, or null → first sticker. */
        val coverId: Int?,
    )

    /**
     * Minimal protobuf reader for the Signal sticker manifest — no
     * protobuf dependency. Fields: `StickerPackManifest { string
     * title = 1; string author = 2; Sticker cover = 3; repeated
     * Sticker stickers = 4 }`, `Sticker { uint32 id = 1; string
     * emoji = 2 }`. Unknown fields are skipped per the wire format.
     * `null` on malformed input or no stickers. A missing/blank
     * title parses as an empty title — a nameless pack, which the
     * importer flags so the import UI can offer a name field.
     */
    fun parseManifestProto(bytes: ByteArray): SignalManifest? = runCatching {
        var title: String? = null
        var author: String? = null
        var coverId: Int? = null
        val ids = mutableListOf<Int>()
        val emojiById = mutableMapOf<Int, String>()
        val input = ByteArrayInputStream(bytes)
        while (input.available() > 0) {
            val (field, wireType) = readTag(input) ?: return@runCatching null
            when (field to wireType) {
                1 to 2 -> title = readString(input)
                2 to 2 -> author = readString(input)
                3 to 2 -> {
                    val coverBytes = readBytes(input) ?: return@runCatching null
                    coverId = parseSticker(ByteArrayInputStream(coverBytes)).first
                }
                4 to 2 -> {
                    val stickerBytes = readBytes(input) ?: return@runCatching null
                    val (id, emoji) = parseSticker(ByteArrayInputStream(stickerBytes))
                    if (id != null) {
                        ids += id
                        emojiById[id] = emoji ?: ""
                    }
                }
                else -> skipField(input, wireType) ?: return@runCatching null
            }
        }
        val cleanTitle = title?.trim().orEmpty()
        if (ids.isEmpty()) return@runCatching null
        SignalManifest(
            title = cleanTitle,
            author = author?.trim()?.takeIf { it.isNotEmpty() },
            stickerIds = ids,
            emojiById = emojiById,
            coverId = coverId,
        )
    }.getOrNull()

    /** Parses one `Sticker` message: (id, emoji). */
    private fun parseSticker(input: ByteArrayInputStream): Pair<Int?, String?> {
        var id: Int? = null
        var emoji: String? = null
        var failed = false
        var tag = readTag(input)
        while (tag != null && !failed) {
            val (field, wireType) = tag
            when (field to wireType) {
                1 to 0 -> id = readVarint(input)?.toInt()
                2 to 2 -> emoji = readString(input)
                else -> failed = skipField(input, wireType) == null
            }
            tag = if (!failed && input.available() > 0) readTag(input) else null
        }
        return id to emoji
    }

    private fun readTag(input: ByteArrayInputStream): Pair<Int, Int>? {
        val tag = readVarint(input) ?: return null
        val field = (tag ushr 3).toInt()
        val wireType = (tag and 0x07).toInt()
        if (field <= 0 || wireType !in 0..5) return null
        return field to wireType
    }

    private fun readVarint(input: ByteArrayInputStream): Long? {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            val b = input.read()
            if (b < 0) return null
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        return null
    }

    private fun readBytes(input: ByteArrayInputStream): ByteArray? {
        val length = readVarint(input)?.toInt() ?: return null
        if (length < 0 || length > input.available()) return null
        // InputStream.readNBytes is API 33+ (minSdk is 26); read manually instead.
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return buffer.copyOf(offset)
    }

    private fun readString(input: ByteArrayInputStream): String? =
        readBytes(input)?.decodeToString()

    private fun skipField(input: ByteArrayInputStream, wireType: Int): Unit? {
        val ok = when (wireType) {
            0 -> readVarint(input) != null
            1 -> input.skip(8) == 8L
            2 -> readBytes(input) != null
            5 -> input.skip(4) == 4L
            else -> false
        }
        return if (ok) Unit else null
    }
}
