/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream

/**
 * Round A — Signal sticker crypto: the HKDF against the RFC 5869
 * vector, the attachment encrypt/decrypt round-trip (including the
 * tampered-MAC refusal), and the hand-rolled protobuf manifest
 * reader on hand-built bytes.
 */
class SignalStickerCryptoTest {

    @Test
    fun `HKDF-SHA256 matches RFC 5869 test case 1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = byteArrayOf(
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07,
            0x08, 0x09, 0x0a, 0x0b, 0x0c,
        )
        val info = byteArrayOf(
            0xf0.toByte(), 0xf1.toByte(), 0xf2.toByte(), 0xf3.toByte(), 0xf4.toByte(),
            0xf5.toByte(), 0xf6.toByte(), 0xf7.toByte(), 0xf8.toByte(), 0xf9.toByte(),
        )
        val okm = SignalStickerCrypto.hkdfSha256(salt, ikm, info, 42)
        assertThat(okm.toHex()).isEqualTo(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
        )
    }

    @Test
    fun `deriveKeys splits a 32-byte pack key into 32-byte AES and HMAC keys`() {
        val keys = SignalStickerCrypto.deriveKeys(ByteArray(32) { it.toByte() })
        assertThat(keys.aesKey).hasLength(32)
        assertThat(keys.hmacKey).hasLength(32)
        assertThat(keys.aesKey.contentEquals(keys.hmacKey)).isFalse()
    }

    @Test
    fun `deriveKeys pins the Signal keys for a known pack key`() {
        // HKDF-SHA256, salt 32 zero bytes, info "Sticker Pack", 64
        // bytes out, pack_key 0x01..0x20 — independently computed with
        // a manual RFC 5869 HKDF. The wrong info ("Signal_Stickers")
        // derives a different AES key (424bb050…), so this test is
        // the lock against that regression.
        val keys = SignalStickerCrypto.deriveKeys(ByteArray(32) { (it + 1).toByte() })
        assertThat(keys.aesKey.toHex()).isEqualTo(
            "2540faf1834cea9a8b450b67bce7bd6e85bdeb3b680719b15834db4ba845a527",
        )
        assertThat(keys.hmacKey.toHex()).isEqualTo(
            "34d41ecebadf1921fe349efceb0fa97bab876fca9f44686929aa248ff12c0d01",
        )
    }

    @Test
    fun `deriveKeys rejects a short pack key`() {
        assertThrows<IllegalArgumentException> {
            SignalStickerCrypto.deriveKeys(ByteArray(16))
        }
    }

    @Test
    fun `an attachment round-trips through encrypt and decrypt`() {
        val keys = SignalStickerCrypto.deriveKeys(ByteArray(32) { 0x42 })
        val plaintext = "sticker-manifest".toByteArray(Charsets.UTF_8)
        val iv = ByteArray(16) { it.toByte() }
        val blob = SignalStickerCrypto.encryptAttachment(plaintext, keys, iv)
        assertThat(SignalStickerCrypto.decryptAttachment(blob, keys)).isEqualTo(plaintext)
    }

    @Test
    fun `a tampered ciphertext fails the MAC and decrypts to null`() {
        val keys = SignalStickerCrypto.deriveKeys(ByteArray(32) { 0x42 })
        val blob = SignalStickerCrypto.encryptAttachment(
            "sticker-manifest".toByteArray(Charsets.UTF_8),
            keys,
            ByteArray(16),
        )
        val tampered = blob.copyOf().also { it[20] = (it[20].toInt() xor 0x01).toByte() }
        assertThat(SignalStickerCrypto.decryptAttachment(tampered, keys)).isNull()
    }

    @Test
    fun `a truncated blob decrypts to null`() {
        val keys = SignalStickerCrypto.deriveKeys(ByteArray(32) { 0x42 })
        assertThat(SignalStickerCrypto.decryptAttachment(ByteArray(10), keys)).isNull()
    }

    @Test
    fun `a hand-built manifest proto parses title author cover and stickers`() {
        val bytes = manifestProto(
            title = "Cats",
            author = "Kristin",
            coverId = 0,
            stickers = listOf(0 to "😂", 1 to "😍"),
        )
        val manifest = SignalStickerCrypto.parseManifestProto(bytes)
        assertThat(manifest).isNotNull()
        manifest!!
        assertThat(manifest.title).isEqualTo("Cats")
        assertThat(manifest.author).isEqualTo("Kristin")
        assertThat(manifest.coverId).isEqualTo(0)
        assertThat(manifest.stickerIds).containsExactly(0, 1).inOrder()
        assertThat(manifest.emojiById).containsExactly(0, "😂", 1, "😍")
    }

    @Test
    fun `a manifest without a title parses as a nameless pack`() {
        val bytes = manifestProto(title = "", author = null, coverId = null, stickers = listOf(0 to "😂"))
        val manifest = SignalStickerCrypto.parseManifestProto(bytes)
        assertThat(manifest).isNotNull()
        assertThat(manifest!!.title).isEmpty()
        assertThat(manifest.stickerIds).containsExactly(0)
    }

    @Test
    fun `a manifest without stickers does not parse`() {
        val bytes = manifestProto(title = "Cats", author = null, coverId = null, stickers = emptyList())
        assertThat(SignalStickerCrypto.parseManifestProto(bytes)).isNull()
    }

    @Test
    fun `garbage bytes do not parse as a manifest`() {
        assertThat(SignalStickerCrypto.parseManifestProto("not a proto".toByteArray())).isNull()
    }

    /** Builds a StickerPackManifest proto: title=1, author=2, cover=3, stickers=4. */
    private fun manifestProto(
        title: String,
        author: String?,
        coverId: Int?,
        stickers: List<Pair<Int, String>>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        if (title.isNotEmpty()) {
            out.write(0x0A)
            writeLengthDelimited(out, title.toByteArray(Charsets.UTF_8))
        }
        if (author != null) {
            out.write(0x12)
            writeLengthDelimited(out, author.toByteArray(Charsets.UTF_8))
        }
        if (coverId != null) {
            out.write(0x1A)
            writeLengthDelimited(out, stickerProto(coverId, ""))
        }
        for ((id, emoji) in stickers) {
            out.write(0x22)
            writeLengthDelimited(out, stickerProto(id, emoji))
        }
        return out.toByteArray()
    }

    /** Builds a Sticker proto: id=1 (varint), emoji=2. */
    private fun stickerProto(id: Int, emoji: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x08)
        writeVarint(out, id.toLong())
        if (emoji.isNotEmpty()) {
            out.write(0x12)
            writeLengthDelimited(out, emoji.toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    private fun writeLengthDelimited(out: ByteArrayOutputStream, bytes: ByteArray) {
        writeVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var remaining = value
        while (true) {
            val bits = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining == 0L) {
                out.write(bits)
                return
            }
            out.write(bits or 0x80)
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
