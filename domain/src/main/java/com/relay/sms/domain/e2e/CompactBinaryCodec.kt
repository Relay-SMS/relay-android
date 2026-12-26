/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Shared primitives for the compact binary packet forms
 * (2026-12-18, capability flags2 bit 3): the JSON envelopes
 * they replace cost 78–221 plaintext bytes before any content,
 * which put every short identified text, delete, sender-key
 * distribution, leave notice and chunk request at two or three
 * SMS segments. The binary forms carry the same fields in
 * 16–61 bytes. One fragment carries 142 base64 chars (105
 * payload bytes); a normal Olm message adds ~47 bytes plus
 * the 3-byte payload header, and Olm AES-CBC PKCS7 padding
 * rounds plaintext up to the next 16-byte block — so only
 * plaintext <= 47 bytes fits ONE segment in steady state
 * (learned 2026-12-26: a 53-byte form padded to 64 and
 * still cost two).
 *
 * Every compact form is capability-gated: a peer that did not
 * declare flags2 bit 3 only ever receives the legacy JSON
 * form, and every receiver accepts BOTH forms (the first
 * plaintext byte is a compact tag `0xC1`–`0xC9`, which no
 * legacy JSON envelope can start with — JSON starts with
 * `{` or `[`, and a raw text body never travels under the
 * payload types these forms use).
 *
 * Primitives: unsigned LEB128 varints (timestamps stay exact
 * epoch millis — 6 bytes, no precision loss), raw UUIDs
 * (16 bytes), hex ids as raw bytes, and packed phone numbers
 * (BCD digits, 6 bytes for a 10-digit canonical number
 * instead of 10–12 chars). A member address that is not a
 * plain digit string (an alphanumeric sender id, an email)
 * cannot pack: [packPhone] returns null and the caller falls
 * back to the legacy JSON form for the whole packet — never
 * a lossy spelling of somebody's address.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable.
 */
object CompactBinaryCodec {

    /** First-byte tag: identified text / edit / delete envelope. */
    const val TAG_MUTATION: Int = 0xC1

    /** First-byte tag: sender-key distribution. */
    const val TAG_SENDER_KEY: Int = 0xC2

    /** First-byte tag: group leave notice. */
    const val TAG_LEAVE: Int = 0xC3

    /** First-byte tag: group rejoin notice. */
    const val TAG_REJOIN: Int = 0xC4

    /** First-byte tag: missing-chunk request. */
    const val TAG_CHUNK_REQUEST: Int = 0xC5

    /** First-byte tag: chunked-transfer cancel. */
    const val TAG_CHUNK_CANCEL: Int = 0xC6

    /** First-byte tag: group sender-key request. */
    const val TAG_KEY_REQUEST: Int = 0xC7

    /** First-byte tag: reply envelope. */
    const val TAG_REPLY: Int = 0xC8

    /** First-byte tag: disappearing-messages setting change. */
    const val TAG_DISAPPEARING: Int = 0xC9

    /** Whether [bytes] starts with a compact tag (never true for JSON). */
    fun isCompact(bytes: ByteArray): Boolean =
        bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF) in TAG_MUTATION..TAG_DISAPPEARING

    /** Growable binary writer: bytes, varints, packed fields. */
    class Writer {
        private val out = ByteArrayOutputStream()

        fun byte(value: Int): Writer = apply { out.write(value and 0xFF) }

        fun bytes(value: ByteArray): Writer = apply { out.write(value) }

        /** Unsigned LEB128. [value] must be non-negative. */
        fun varint(value: Long): Writer = apply {
            require(value >= 0) { "varint must not be negative" }
            var rest = value
            while (true) {
                val low = (rest and 0x7F).toInt()
                rest = rest ushr 7
                if (rest == 0L) {
                    out.write(low)
                    break
                }
                out.write(low or 0x80)
            }
        }

        /** A canonical UUID as its raw 16 bytes. */
        fun uuid(id: String): Writer = apply {
            val parsed = UUID.fromString(id)
            val buffer = ByteBuffer.allocate(16)
            buffer.putLong(parsed.mostSignificantBits)
            buffer.putLong(parsed.leastSignificantBits)
            out.write(buffer.array())
        }

        /** A length-prefixed (varint) UTF-8 string. */
        fun text(value: String): Writer = apply {
            val encoded = value.toByteArray(Charsets.UTF_8)
            varint(encoded.size.toLong())
            out.write(encoded)
        }

        fun build(): ByteArray = out.toByteArray()
    }

    /**
     * Strict binary reader: every read returns null (and
     * poisons the reader) on truncation or a malformed value,
     * so a decoder is a chain of `?: return null` and a final
     * [exhausted] check — trailing garbage is malformed, never
     * silently ignored.
     */
    class Reader(private val bytes: ByteArray) {
        private var pos: Int = 0
        private var failed: Boolean = false

        /** The first byte as an unsigned tag, or null when empty. */
        fun tag(): Int? = byte()

        fun byte(): Int? {
            if (failed || pos >= bytes.size) {
                failed = true
                return null
            }
            return bytes[pos++].toInt() and 0xFF
        }

        fun bytes(count: Int): ByteArray? {
            if (failed || count < 0 || pos + count > bytes.size) {
                failed = true
                return null
            }
            val slice = bytes.copyOfRange(pos, pos + count)
            pos += count
            return slice
        }

        /** Unsigned LEB128; null on truncation or overflow past 63 bits. */
        fun varint(): Long? {
            var result = 0L
            var shift = 0
            while (true) {
                val next = byte() ?: return null
                if (shift == 63 && next > 1) {
                    failed = true
                    return null
                }
                result = result or ((next and 0x7F).toLong() shl shift)
                if (next and 0x80 == 0) return result
                shift += 7
                if (shift > 63) {
                    failed = true
                    return null
                }
            }
        }

        /** A raw 16-byte UUID in canonical lowercase form. */
        fun uuid(): String? {
            val raw = bytes(16) ?: return null
            val buffer = ByteBuffer.wrap(raw)
            return UUID(buffer.long, buffer.long).toString()
        }

        /** A length-prefixed (varint) UTF-8 string, at most [maxBytes]. */
        fun text(maxBytes: Int): String? {
            val length = varint() ?: return null
            if (length > maxBytes) {
                failed = true
                return null
            }
            return bytes(length.toInt())?.toString(Charsets.UTF_8)
        }

        /** The rest of the packet as UTF-8 (a trailing body field). */
        fun restText(maxBytes: Int): String? {
            if (failed || bytes.size - pos > maxBytes) {
                failed = true
                return null
            }
            val slice = bytes.copyOfRange(pos, bytes.size)
            pos = bytes.size
            return slice.toString(Charsets.UTF_8)
        }

        /** True when every byte was consumed and nothing failed. */
        fun exhausted(): Boolean = !failed && pos == bytes.size
    }

    private val PACKABLE_PHONE = Regex("\\+?\\d{7,15}")

    /**
     * One canonical phone number packed: `[header][BCD digits]`
     * where the header's high bit is the `+` and the low bits
     * are the digit count. A 10-digit number packs to 6 bytes.
     * Null when [address] is not a plain digit string — the
     * caller then sends the legacy JSON form instead.
     */
    fun packPhone(address: String): ByteArray? {
        if (!PACKABLE_PHONE.matches(address)) return null
        val plus = address.startsWith("+")
        val digits = if (plus) address.substring(1) else address
        val out = ByteArray(1 + (digits.length + 1) / 2)
        out[0] = ((if (plus) 0x80 else 0) or digits.length).toByte()
        for (i in digits.indices) {
            val digit = digits[i] - '0'
            val index = 1 + i / 2
            out[index] = if (i % 2 == 0) {
                (digit shl 4).toByte()
            } else {
                (out[index].toInt() or digit).toByte()
            }
        }
        return out
    }

    /** Reads one [packPhone] value; null when malformed. */
    @Suppress("ReturnCount")
    fun Reader.phone(): String? {
        val header = byte() ?: return null
        val plus = header and 0x80 != 0
        val count = header and 0x7F
        if (count !in 7..15) return null
        val packed = bytes((count + 1) / 2) ?: return null
        val digits = StringBuilder(count)
        for (i in 0 until count) {
            val packedByte = packed[i / 2].toInt() and 0xFF
            val digit = if (i % 2 == 0) packedByte ushr 4 else packedByte and 0x0F
            if (digit > 9) return null
            digits.append('0' + digit)
        }
        // An odd digit count leaves a zero low nibble; anything
        // else there is malformed, not a digit to invent.
        if (count % 2 == 1 && (packed.last().toInt() and 0x0F) != 0) return null
        return if (plus) "+$digits" else digits.toString()
    }

    /** A member list packed, or null when any member cannot pack. */
    fun packMembers(members: List<String>): ByteArray? {
        val writer = Writer()
        writer.varint(members.size.toLong())
        for (member in members) {
            val packed = packPhone(member) ?: return null
            writer.bytes(packed)
        }
        return writer.build()
    }

    /** Reads a [packMembers] list (at most [maxMembers]); null when malformed. */
    fun Reader.members(maxMembers: Int): List<String>? {
        val count = varint() ?: return null
        if (count < 1 || count > maxMembers) return null
        val members = ArrayList<String>(count.toInt())
        repeat(count.toInt()) {
            members += phone() ?: return null
        }
        return members
    }

    /** Lowercase hex to raw bytes; null on odd length or non-hex. */
    fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return runCatching {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    /** Raw bytes to lowercase hex. */
    fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
