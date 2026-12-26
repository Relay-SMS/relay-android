/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.crypto.AeadCipher
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.stickers.isStickerSend
import com.relay.sms.domain.e2e.CompactBinaryCodec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The media key message (round 48, design §3) — the FIXED contract
 * between the sender (round 48, this half) and the receiver
 * (round 48, Worker 1b). Do not change the JSON shape without
 * changing both halves.
 *
 * A media file itself can never travel the encrypted-text channel
 * (99 fragments × 106 bytes ≈ 10.5 KB), so the sender encrypts the
 * file with a fresh random per-file AES-256-GCM key, sends the key
 * + metadata as ONE ordinary encrypted text message (payload type
 * `0x03` MEDIA_KEY — see [E2eWireFormat.PayloadType]), and sends
 * the ciphertext bytes as the MMS attachment part. The receiver
 * matches the MMS part to the key by the file [id]:
 *
 *     {"v":1,
 *      "id":"<16 hex chars>",
 *      "key":"<base64, 32-byte AES-256-GCM key>",
 *      "mime":"<original MIME>",
 *      "size":<plaintext bytes>,
 *      "sha256":"<hex SHA-256 of the plaintext>",
 *      "name":"<filename or null>",
 *      "cap":"<base64, encrypted caption or null>",
 *      "mid":"<message UUID or null>"}
 *
 * Media delete-for-everyone — `mid` is the stable UUID of the
 * visible media message, shared by every file/chunk key of one
 * message (a grouped MMS, one chunked transfer). It rides only
 * to a peer that declared flags bit 5; older receivers ignore
 * the unknown field and never store it, so media sent before
 * both sides updated carries no UUID and cannot be deleted for
 * everyone. A malformed `mid` decodes to null (like `cap`, it
 * never rejects the key).
 *
 * Round 69 — the caption: the MMS text part is plaintext, so a
 * captioned encrypted MMS still leaked its caption. The sender
 * now encrypts the caption with the same per-file key
 * ([encryptCaption]) and carries the ciphertext in the key
 * message ([MediaKey.captionB64], JSON field `cap`) — the same
 * envelope as the file ([AeadCipher], `[version:1][iv:12]
 * [ciphertext+tag]`), base64'd, with the file id as AAD so a
 * caption cannot be transplanted onto another file's key. The
 * receiver decrypts it with the key ([decryptCaption]) and shows
 * the plaintext; a key without `cap` (an old sender, or no
 * caption) falls back to the plain MMS text part. `cap` is
 * opaque to [decode]: a malformed value never rejects the key
 * (the media must still decrypt) — it just decrypts to nothing.
 * A caption longer than [MAX_CAPTION_BYTES] UTF-8 bytes cannot
 * ride the key message (99 fragments × 106 bytes — the key JSON
 * must fit); the gates refuse such a send visibly instead of
 * sending the caption plain.
 *
 * - [MediaKey.id] is random per file (16 hex chars) and also names
 *   the ciphertext part file (`relay-media-<id>.bin`) — the id is
 *   the ONLY link between the key message and the MMS part, so the
 *   two must agree exactly.
 * - [MediaKey.key] is the raw 32-byte key, base64'd on the wire.
 *   It encrypts with [com.relay.sms.core.crypto.AeadCipher]
 *   (the notes attachment envelope — `[version:1][iv:12][ct+tag]`,
 *   29 bytes overhead), never with new crypto.
 * - [MediaKey.sha256Hex] is the SHA-256 of the PLAINTEXT: the
 *   receiver verifies the decrypted bytes against it before
 *   rendering, so a carrier that re-encoded the ciphertext part
 *   fails loudly instead of showing garbage (the GCM tag would
 *   fail first — the hash is the second check, and the one that
 *   names the cause).
 * - [MediaKey.fileName] is the original filename (or null): the
 *   receiver shows it on the decrypted attachment, since the part
 *   itself is named `relay-media-<id>.bin`.
 *
 * Key messages only ever go to a media-capable peer (see
 * [E2eMediaCapabilityManager]): an old build throws on the
 * unknown MEDIA_KEY payload type and its receive path turns that
 * into an undecryptable placeholder plus a re-probe, so a key
 * message to an old build would spam it with phantom failed
 * messages.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 * [decode] never throws: anything malformed (bad JSON, wrong
 * version, bad id/key/sha256 shape, negative size) returns null,
 * and the receiver treats a null key message as "no key" — the
 * ciphertext part stays pending, never garbage.
 */
@Suppress("TooManyFunctions") // v1 keys + v2 transfer envelope share one wire contract
object E2eMediaKeyMessage {

    /** JSON format version — the only version that exists. */
    const val FORMAT_VERSION: Int = 1

    /** File-id length: 16 hex chars (64 bits of randomness). */
    const val FILE_ID_HEX_CHARS: Int = 16

    /** The per-file key length: 32 bytes (AES-256). */
    const val KEY_BYTES: Int = 32

    /** The SHA-256 hex length: 64 chars. */
    const val SHA256_HEX_CHARS: Int = 64

    /**
     * Round 69 — the longest caption that can ride a key message,
     * in UTF-8 bytes. The key JSON must fit the fragment budget
     * (99 fragments × 106 bytes); 2 KB of caption is ~2.8 KB of
     * base64 inside a ~3.1 KB key JSON, far inside it. Longer
     * captions are refused by the gates, never sent plain.
     */
    const val MAX_CAPTION_BYTES: Int = 2048

    /**
     * The MIME type of a ciphertext MMS part: opaque bytes, never
     * the original MIME — a carrier or another app must not try to
     * render or transcode encrypted bytes as media.
     */
    const val MEDIA_PART_MIME: String = "application/octet-stream"

    /** The ciphertext part filename stem: `relay-media-<id>.bin`. */
    const val MEDIA_PART_PREFIX: String = "relay-media-"

    /** The ciphertext part filename suffix. */
    const val MEDIA_PART_SUFFIX: String = ".bin"

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val fileIdRegex = Regex("[0-9a-f]{$FILE_ID_HEX_CHARS}")
    private val sha256Regex = Regex("[0-9a-f]{$SHA256_HEX_CHARS}")
    private val partNameRegex = Regex("relay-media-([0-9a-f]{$FILE_ID_HEX_CHARS})\\.bin")

    /** Canonical UUID shape for `mid` (the mutation target id). */
    private val MESSAGE_ID_REGEX =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    /**
     * One file's key + metadata. A plain class, not a data class:
     * data-class equality on [key] ([ByteArray]) is referential,
     * which would silently break key comparisons (see
     * [E2eHandshake.HandshakePacket]). [toString] never prints
     * the key.
     */
    class MediaKey(
        /** Random per file (16 hex chars) — also the part filename stem. */
        val id: String,
        /** The raw 32-byte AES-256-GCM key for this file. */
        val key: ByteArray,
        /** The file's original MIME type (e.g. `image/jpeg`). */
        val mime: String,
        /** The plaintext size in bytes (before the 29-byte envelope). */
        val sizeBytes: Long,
        /** Lowercase hex SHA-256 of the plaintext. */
        val sha256Hex: String,
        /** The original filename, or null when there is none. */
        val fileName: String?,
        /**
         * Round 69 — the caption, encrypted with this file's key
         * (see [E2eMediaKeyMessage.encryptCaption]): base64 of the
         * [AeadCipher] envelope over the caption's UTF-8 bytes,
         * with the file id as AAD. Null when the sender sent no
         * caption, or the sender predates caption encryption — the
         * receiver then falls back to the plain MMS text part.
         * Defaulted so existing construction sites (and old
         * stored rows) keep compiling: no caption.
         */
        val captionB64: String? = null,
        /**
         * Tiny blurry preview (HD chunk leader only): base64 of
         * the AEAD envelope over a <=2 KB JPEG thumbnail, AAD
         * file id + ":thumb". Null for non-HD / old senders.
         * Optional JSON field: old receivers ignore unknown keys.
         */
        val thumbB64: String? = null,
        /**
         * Media delete-for-everyone — the stable UUID of the
         * visible media message this file belongs to (JSON
         * `mid`), shared across its files/chunks. Null only
         * when the sender predates it: chunked transfers then
         * derive the same UUID from the transfer id instead.
         */
        val messageId: String? = null,
        /** Chunked-transfer identity (kind:transferId), if derived. */
        val transferId: String? = null,
        val chunkIndex: Int? = null,
        val chunkTotal: Int? = null,
        /** Master secret on the leader row only (never on the wire per chunk). */
        val transferMaster: ByteArray? = null,
    ) {

        init {
            require(id.matches(fileIdRegex)) { "file id must be $FILE_ID_HEX_CHARS hex chars" }
            require(key.size == KEY_BYTES || key.size == SHORT_KEY_BYTES) {
                "media key must be $SHORT_KEY_BYTES or $KEY_BYTES bytes"
            }
            require(mime.isNotBlank()) { "mime must not be blank" }
            require(sizeBytes >= 0) { "size must not be negative" }
            require(sha256Hex.matches(sha256Regex)) {
                "sha256 must be $SHA256_HEX_CHARS hex chars"
            }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MediaKey) return false
            return id == other.id &&
                key.contentEquals(other.key) &&
                mime == other.mime &&
                sizeBytes == other.sizeBytes &&
                sha256Hex == other.sha256Hex &&
                fileName == other.fileName &&
                captionB64 == other.captionB64 &&
                thumbB64 == other.thumbB64 &&
                messageId == other.messageId &&
                transferId == other.transferId &&
                chunkIndex == other.chunkIndex &&
                chunkTotal == other.chunkTotal
        }

        override fun hashCode(): Int {
            var result = id.hashCode()
            result = 31 * result + key.contentHashCode()
            result = 31 * result + mime.hashCode()
            result = 31 * result + sizeBytes.hashCode()
            result = 31 * result + sha256Hex.hashCode()
            result = 31 * result + (fileName?.hashCode() ?: 0)
            result = 31 * result + (captionB64?.hashCode() ?: 0) * 31 + (thumbB64?.hashCode() ?: 0)
            result = 31 * result + (messageId?.hashCode() ?: 0)
            return result
        }

        override fun toString(): String =
            "MediaKey(id=$id, key=<32-byte key>, mime=$mime, sizeBytes=$sizeBytes, " +
                "sha256Hex=$sha256Hex, fileName=$fileName, captionPresent=${captionB64 != null}, " +
                "thumbPresent=${thumbB64 != null}, messageId=$messageId)"
    }

    /** A random file id: 16 lowercase hex chars. */
    fun generateFileId(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(FILE_ID_HEX_CHARS / 2)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** A fresh random per-file key: 32 bytes. */
    fun generateKey(random: SecureRandom = SecureRandom()): ByteArray {
        val key = ByteArray(KEY_BYTES)
        random.nextBytes(key)
        return key
    }

    /** A fresh random short per-file key: 16 bytes (v9 form). */
    fun generateShortKey(random: SecureRandom = SecureRandom()): ByteArray {
        val key = ByteArray(SHORT_KEY_BYTES)
        random.nextBytes(key)
        return key
    }

    /** Whether [mime] has a one-letter code, so a short key can ride v9. */
    fun canUseShortKey(mime: String): Boolean = mimeCode(mime).length == 1

    /**
     * The ciphertext MMS part filename for one file id:
     * `relay-media-<id>.bin`. The id is the ONLY link between the
     * key message and the part, so the sender names the part file
     * exactly this and the receiver matches on it. The name passes
     * the MMS builder's filename sanitizer unchanged
     * (`[A-Za-z0-9._-]` only, 32 chars).
     */
    fun partFileName(fileId: String): String = "$MEDIA_PART_PREFIX$fileId$MEDIA_PART_SUFFIX"

    /**
     * Whether [fileId] is a well-formed file id (16 lowercase
     * hex chars). The shared shape check for the key message
     * itself and for the round-67 key request, which carries a
     * bare file id.
     */
    fun isValidFileId(fileId: String): Boolean = fileId.matches(fileIdRegex)

    /**
     * The file id carried by a ciphertext part filename, or null
     * when the name is not a Relay media part (a plain attachment,
     * or a part another app named). The receiver's matcher.
     */
    fun fileIdFromPartName(name: String): String? =
        partNameRegex.matchEntire(name)?.groupValues?.getOrNull(1)

    /** Encode a key as its JSON wire form. */
    fun encode(key: MediaKey): String {
        return json.encodeToString(
            MediaKeyJson.serializer(),
            MediaKeyJson(
                v = FORMAT_VERSION,
                id = key.id,
                key = Base64.getEncoder().encodeToString(key.key),
                mime = key.mime,
                size = key.sizeBytes,
                sha256 = key.sha256Hex,
                name = key.fileName,
                cap = key.captionB64,
                thumb = key.thumbB64,
                mid = key.messageId,
            ),
        )
    }

    /**
     * Round 69 — encrypts a caption under a file's media key, for
     * the key message's `cap` field: the [AeadCipher] envelope
     * over the caption's UTF-8 bytes, base64'd, with the file id
     * as AAD. Returns null for a blank caption (no `cap` — the
     * receiver falls back to the plain text part, which is empty
     * anyway) or an encryption failure. Never throws.
     */
    fun encryptCaption(
        cipher: AeadCipher,
        key: ByteArray,
        fileId: String,
        caption: String,
    ): String? {
        if (caption.isBlank()) return null
        val envelope = when (
            val result = cipher.encryptRaw(
                key,
                caption.toByteArray(Charsets.UTF_8),
                fileId.toByteArray(Charsets.UTF_8),
            )
        ) {
            is Outcome.Success -> result.value
            is Outcome.Failure -> return null
        }
        return runCatching { Base64.getEncoder().encodeToString(envelope) }.getOrNull()
    }

    /**
     * Round 69 — decrypts a key's encrypted caption ([MediaKey
     * .captionB64]) under its own per-file key, with the file id
     * as AAD. Returns null when there is no encrypted caption (an
     * old sender, or no caption — the caller falls back to the
     * plain MMS text part), when the base64 is malformed, or when
     * the GCM tag fails (a caption transplanted onto another
     * file's key, or a mangled envelope). Never throws, and never
     * returns ciphertext: a failure is a missing caption, not a
     * caption to display.
     */
    fun decryptCaption(cipher: AeadCipher, key: MediaKey): String? {
        val encoded = key.captionB64 ?: return null
        val envelope = decodeBase64(encoded)
            ?: return null
        val plaintext = when (
            val result = cipher.decryptRaw(
                key.key,
                envelope,
                key.id.toByteArray(Charsets.UTF_8),
            )
        ) {
            is Outcome.Success -> result.value
            is Outcome.Failure -> return null
        }
        return plaintext.toString(Charsets.UTF_8)
    }

    /** Max tiny-preview JPEG bytes we send (fragment budget). */
    const val MAX_THUMB_BYTES: Int = 1024

    /** Largest preview an older sender may have sent; still accepted. */
    private const val MAX_RECEIVED_THUMB_BYTES: Int = 2048

    /** Encrypts a tiny preview JPEG under the file key (see [MediaKey.thumbB64]). */
    fun encryptThumb(
        cipher: AeadCipher,
        key: ByteArray,
        fileId: String,
        thumbJpeg: ByteArray,
    ): String? {
        if (thumbJpeg.isEmpty() || thumbJpeg.size > MAX_THUMB_BYTES) return null
        val envelope = when (
            val result = cipher.encryptRaw(
                key,
                thumbJpeg,
                "$fileId:thumb".toByteArray(Charsets.UTF_8),
            )
        ) {
            is Outcome.Success -> result.value
            is Outcome.Failure -> return null
        }
        return runCatching { Base64.getEncoder().encodeToString(envelope) }.getOrNull()
    }

    /** Decrypts [MediaKey.thumbB64]; null when absent/malformed. Never throws. */
    fun decryptThumb(cipher: AeadCipher, key: MediaKey): ByteArray? {
        val encoded = key.thumbB64 ?: return null
        val envelope = decodeBase64(encoded)
            ?: return null
        val plaintext = when (
            val result = cipher.decryptRaw(
                key.key,
                envelope,
                "${key.id}:thumb".toByteArray(Charsets.UTF_8),
            )
        ) {
            is Outcome.Success -> result.value
            is Outcome.Failure -> return null
        }
        return plaintext.takeIf { it.isNotEmpty() && it.size <= MAX_RECEIVED_THUMB_BYTES }
    }

    /**
     * Decode a key message's JSON plaintext. Returns null for
     * anything malformed — bad JSON, an unknown version, a
     * non-hex id, a key that is not base64 for exactly 32 bytes,
     * a blank MIME, a negative size, a non-hex SHA-256. Never
     * throws on input. A malformed `cap` is not malformed for
     * this purpose (round 69): it decodes through and decrypts
     * to nothing on the receive side, so the media still
     * decrypts and the caption falls back to plain.
     */
    fun decode(text: String): MediaKey? {
        if (text.trimStart().startsWith("[")) return decodeCompact(text)
        val parsed = runCatching {
            json.decodeFromString(MediaKeyJson.serializer(), text)
        }.getOrNull() ?: return null
        val keyBytes = runCatching { Base64.getDecoder().decode(parsed.key) }.getOrNull()
        // Round 48 CI fix — the seven-way conjunction tripped
        // ComplexCondition (threshold 4). Same checks, grouped
        // into named pairs so no expression exceeds three terms.
        val versionOk = parsed.v == FORMAT_VERSION
        val idOk = parsed.id.matches(fileIdRegex)
        val keyOk = keyBytes != null && keyBytes.size == KEY_BYTES
        val mimeOk = parsed.mime.isNotBlank()
        val sizeOk = parsed.size >= 0
        val shaOk = parsed.sha256.matches(sha256Regex)
        val headerOk = versionOk && idOk && keyOk
        val payloadOk = mimeOk && sizeOk && shaOk
        return if (headerOk && payloadOk) {
            MediaKey(
                id = parsed.id,
                key = keyBytes,
                mime = parsed.mime,
                sizeBytes = parsed.size,
                sha256Hex = parsed.sha256,
                fileName = parsed.name,
                // Round 69 — `cap` is opaque here: a malformed
                // value never rejects the key, it just decrypts
                // to nothing on the receive side.
                captionB64 = parsed.cap,
                thumbB64 = parsed.thumb,
                // A malformed `mid` never rejects the key: the
                // media still decrypts, it just cannot be
                // deleted for everyone.
                messageId = parsed.mid?.takeIf { MESSAGE_ID_REGEX.matches(it) },
            )
        } else {
            null
        }
    }

    /**
     * Compact single-file key (v3, 2026-12-15): positional JSON
     * array, capability-gated (flags2 bit 2) — old builds keep
     * receiving the verbose v1 object. The v1 form (~235 chars:
     * field names, hex id, 64-char SHA-256, 36-char UUID) made
     * every single sticker/photo key message FOUR RLY1 SMS
     * fragments; this form is ~112 chars and fits TWO. Fields:
     * `[3, id, key, mime, size, name, cap, thumb, mid]` with id
     * and mid as base64url of their raw bytes, key base64url,
     * mime as the one-letter code (see [mimeCode]), cap/thumb
     * base64url. No SHA-256: the file envelope's GCM tag already
     * authenticates the plaintext (the transfer envelope dropped
     * it the same way — [TRANSFER_SHA256] sentinel). Trailing
     * nulls are trimmed.
     */
    fun encodeCompact(key: MediaKey): String {
        val fields = mutableListOf<kotlinx.serialization.json.JsonElement>(
            JsonPrimitive(3),
            JsonPrimitive(b64Url(hexToBytes(key.id))),
            JsonPrimitive(b64Url(key.key)),
            JsonPrimitive(mimeCode(key.mime)),
            JsonPrimitive(key.sizeBytes),
            key.fileName?.let { JsonPrimitive(it) } ?: JsonNull,
            key.captionB64?.let { JsonPrimitive(reencodeUrl(it)) } ?: JsonNull,
            key.thumbB64?.let { JsonPrimitive(reencodeUrl(it)) } ?: JsonNull,
            key.messageId?.let { uuid ->
                runCatching { java.util.UUID.fromString(uuid) }.getOrNull()?.let {
                    val buf = java.nio.ByteBuffer.allocate(16)
                    buf.putLong(it.mostSignificantBits)
                    buf.putLong(it.leastSignificantBits)
                    JsonPrimitive(b64Url(buf.array()))
                }
            } ?: JsonNull,
        )
        while (fields.size > 5 && fields.last() == JsonNull) fields.removeAt(fields.lastIndex)
        return buildJsonArray { fields.forEach { add(it) } }.toString()
    }

    /** Decode the v3 positional form; null on anything malformed. Never throws. */
    @Suppress("ReturnCount")
    fun decodeCompact(text: String): MediaKey? {
        val array = runCatching {
            json.parseToJsonElement(text) as? JsonArray
        }.getOrNull() ?: return null
        if (array.size !in 5..9) return null
        fun str(i: Int): String? =
            (array.getOrNull(i) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val version = (array[0] as? JsonPrimitive)?.intOrNull
        val idBytes = str(1)?.let { decodeBase64(it) } ?: return null
        val keyBytes = str(2)?.let { decodeBase64(it) } ?: return null
        val mime = str(3)?.let { mimeFromCode(it) } ?: return null
        val size = (array[4] as? JsonPrimitive)?.longOrNull ?: return null
        val idsOk = version == 3 && idBytes.size == FILE_ID_HEX_CHARS / 2 &&
            keyBytes.size == KEY_BYTES
        val mimeOk = mime.isNotBlank() && mime.none { it.isISOControl() }
        val shapeOk = idsOk && mimeOk && size >= 0
        if (!shapeOk) return null
        val cap = str(6)?.takeIf { it.length <= MAX_CAPTION_B64_CHARS }
        val thumb = str(7)?.takeIf { it.length <= MAX_THUMB_B64_CHARS }
        val midBytes = str(8)?.let { decodeBase64(it) }?.takeIf { it.size == 16 }
        val mid = midBytes?.let {
            val buf = java.nio.ByteBuffer.wrap(it)
            java.util.UUID(buf.long, buf.long).toString()
        }
        return MediaKey(
            id = idBytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) },
            key = keyBytes,
            mime = mime,
            sizeBytes = size,
            sha256Hex = TRANSFER_SHA256,
            fileName = str(5),
            captionB64 = cap,
            thumbB64 = thumb,
            messageId = mid,
        )
    }

    /**
     * Binary single-file key (v4, 2026-12-18): the bare-minimum
     * form Kristin asked for — ONE SMS segment in steady state.
     * Layout: `[4][flags][key:32][mimeCode:1][mid:16?]`, 35
     * bytes without a message id, 51 with one. No file id on the
     * wire: it is derived from the key ([derivedFileIdFromKey]),
     * so the part filename still matches. No size (the resolver
     * accepts 0 and the GCM tag authenticates), no SHA-256, no
     * filename (synthesized from the MIME code).
     * Capability-gated (flags2 bit 3, the compact-binary era);
     * peers without the bit keep v3/v1.
     *
     * Segment math, corrected 2026-12-26: one RLY1 fragment
     * carries 142 base64 chars = at most 105 payload bytes.
     * A normal Olm message adds ~47 bytes (ratchet key,
     * counter, MAC) plus the 3-byte payload header, AND Olm
     * AES-CBC PKCS7 padding rounds plaintext up to the next
     * 16-byte block — so only plaintext <= 47 bytes fits one
     * fragment. This 51-byte form pads to 64 and costs TWO
     * segments in steady state (the earlier "~55 bytes of
     * plaintext" model forgot the padding; Kristin's slim
     * transfer test proved it at 160+28 chars, and her sticker
     * key the same day cost 2 segments + 1 MMS). The v9 form
     * below fixes it the same way slim v8 did: a 16-byte
     * (AES-128) file key, `[9][flags][key:16][mimeCode:1]
     * [mid:16?]` = 35 bytes with a message id, pads to 48,
     * one segment. Gated by the same flags2 bit 6 as slim v8
     * (one-segment media keys); caption/thumbnail envelopes
     * ride v9 raw exactly like v5.
     * The v3 JSON is ~124 chars (the 32-byte key alone is 43
     * base64 chars, the UUID 22, plus syntax), so it can never
     * fit one fragment either. A pre-key message
     * (first send after a re-establishment, before the peer
     * replies) carries identity + base keys too and still
     * costs two segments — steady state is one.
     *
     * Caption/thumbnail form (v5, same capability): a key
     * carrying an encrypted caption and/or thumbnail used to
     * fall back to the v3 JSON, where the AEAD envelopes rode
     * base64-inside-JSON-inside-base64-fragments — a 1 KB
     * thumbnail cost ~15 segments. V5 carries the envelopes
     * RAW: `[5][flags][key:32][mimeCode:1][mid:16?]
     * [capLen varint + cap?][thumbLen varint + thumb?]`
     * (flags bit 1 = caption, bit 2 = thumbnail), ~11
     * segments for the same thumbnail. The stored form is
     * unchanged: the receiver re-encodes the raw envelopes to
     * the base64 [MediaKey.captionB64] / [MediaKey.thumbB64]
     * the rest of the app already reads.
     */
    const val BINARY_FORMAT_VERSION: Int = 4

    /** Caption/thumbnail binary single-file key (see above). */
    const val BINARY_CAPTION_FORMAT_VERSION: Int = 5

    /** Short-key (16-byte) binary single-file key (see above). */
    const val BINARY_SHORT_FORMAT_VERSION: Int = 9

    /** AES-128 file key size for the v9 one-segment form. */
    const val SHORT_KEY_BYTES: Int = 16

    /** flags bit 0: a 16-byte message UUID follows the MIME code. */
    private const val BINARY_FLAG_MESSAGE_ID: Int = 0x01

    /** flags bit 1 (v5 / transfer): a raw caption envelope follows. */
    private const val BINARY_FLAG_CAPTION: Int = 0x02

    /** flags bit 2 (v5 / transfer): a raw thumbnail envelope follows. */
    private const val BINARY_FLAG_THUMB: Int = 0x04

    /**
     * flags bit 3 (single-file only): the file is a sticker.
     * The binary form carries no filename, so without this bit
     * the receiver synthesized `relay-media-<id>.png` and the
     * notification/list preview showed that long generated
     * name as a photo instead of 🏷️ Sticker (Kristin
     * 2026-12-26). No extra bytes — the key stays one segment.
     */
    private const val BINARY_FLAG_STICKER: Int = 0x08

    /** Largest raw caption envelope accepted (caption cap + AEAD overhead). */
    private const val MAX_CAPTION_ENVELOPE_BYTES: Int = MAX_CAPTION_BYTES + 64

    /** Largest raw thumbnail envelope accepted (received cap + AEAD overhead). */
    private const val MAX_THUMB_ENVELOPE_BYTES: Int = MAX_RECEIVED_THUMB_BYTES + 64

    /** File id derived from the per-file key: first 8 bytes of its SHA-256, hex. */
    fun derivedFileIdFromKey(key: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(key)
            .take(FILE_ID_HEX_CHARS / 2)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** Whether [key] can ride the binary form (known MIME, derived id, sane envelopes). */
    fun canEncodeBinary(key: MediaKey): Boolean =
        (key.key.size == KEY_BYTES || key.key.size == SHORT_KEY_BYTES) &&
            key.id == derivedFileIdFromKey(key.key) &&
            mimeCode(key.mime).length == 1 &&
            rawEnvelope(key.captionB64, MAX_CAPTION_ENVELOPE_BYTES) != null &&
            rawEnvelope(key.thumbB64, MAX_THUMB_ENVELOPE_BYTES) != null

    /** The raw envelope behind a stored base64 field; empty when absent. */
    private fun rawEnvelope(encoded: String?, maxBytes: Int): ByteArray? =
        if (encoded == null) {
            ByteArray(0)
        } else {
            decodeBase64(encoded)?.takeIf { it.isNotEmpty() && it.size <= maxBytes }
        }

    /**
     * Encode the binary form (v4, or v5 when a caption or
     * thumbnail rides); null when [canEncodeBinary] is false.
     */
    fun encodeBinary(key: MediaKey): ByteArray? {
        if (!canEncodeBinary(key)) return null
        val caption = rawEnvelope(key.captionB64, MAX_CAPTION_ENVELOPE_BYTES)
            ?: return null
        val thumb = rawEnvelope(key.thumbB64, MAX_THUMB_ENVELOPE_BYTES)
            ?: return null
        val mid = key.messageId?.takeIf {
            runCatching { java.util.UUID.fromString(it) }.isSuccess
        }
        var flags = 0
        if (mid != null) flags = flags or BINARY_FLAG_MESSAGE_ID
        if (caption.isNotEmpty()) flags = flags or BINARY_FLAG_CAPTION
        if (thumb.isNotEmpty()) flags = flags or BINARY_FLAG_THUMB
        if (isStickerSend(key.fileName, key.mime)) {
            flags = flags or BINARY_FLAG_STICKER
        }
        val version = when {
            key.key.size == SHORT_KEY_BYTES -> BINARY_SHORT_FORMAT_VERSION
            caption.isEmpty() && thumb.isEmpty() -> BINARY_FORMAT_VERSION
            else -> BINARY_CAPTION_FORMAT_VERSION
        }
        val writer = CompactBinaryCodec.Writer()
            .byte(version)
            .byte(flags)
            .bytes(key.key)
            .byte(mimeCode(key.mime)[0].code)
        if (mid != null) writer.uuid(mid)
        if (caption.isNotEmpty()) {
            writer.varint(caption.size.toLong())
            writer.bytes(caption)
        }
        if (thumb.isNotEmpty()) {
            writer.varint(thumb.size.toLong())
            writer.bytes(thumb)
        }
        return writer.build()
    }

    /** Decode the binary form (v4 or v5); null on anything malformed. Never throws. */
    @Suppress("ReturnCount")
    fun decodeBinary(bytes: ByteArray): MediaKey? {
        if (bytes.size < 19) return null
        val version = bytes[0].toInt() and 0xFF
        if (version != BINARY_FORMAT_VERSION &&
            version != BINARY_CAPTION_FORMAT_VERSION &&
            version != BINARY_SHORT_FORMAT_VERSION
        ) {
            return null
        }
        val reader = CompactBinaryCodec.Reader(bytes)
        reader.tag()
        val flags = reader.byte() ?: return null
        val knownFlags = BINARY_FLAG_MESSAGE_ID or BINARY_FLAG_CAPTION or
            BINARY_FLAG_THUMB or BINARY_FLAG_STICKER
        if (flags and knownFlags.inv() != 0) return null
        if (version == BINARY_FORMAT_VERSION &&
            flags and (BINARY_FLAG_CAPTION or BINARY_FLAG_THUMB) != 0
        ) {
            return null
        }
        val keyBytes = reader.bytes(
            if (version == BINARY_SHORT_FORMAT_VERSION) SHORT_KEY_BYTES else KEY_BYTES,
        ) ?: return null
        val mime = mimeFromCode((reader.byte() ?: return null).toChar().toString())
        if (mime.length == 1) return null
        val mid = if (flags and BINARY_FLAG_MESSAGE_ID != 0) {
            reader.uuid() ?: return null
        } else {
            null
        }
        val caption = readRawEnvelope(reader, flags, BINARY_FLAG_CAPTION, MAX_CAPTION_ENVELOPE_BYTES)
        val thumb = readRawEnvelope(reader, flags, BINARY_FLAG_THUMB, MAX_THUMB_ENVELOPE_BYTES)
        if (caption == null || thumb == null || !reader.exhausted()) return null
        val id = derivedFileIdFromKey(keyBytes)
        return MediaKey(
            id = id,
            key = keyBytes,
            mime = mime,
            sizeBytes = 0L,
            sha256Hex = TRANSFER_SHA256,
            // A sticker key synthesizes a `sticker-` name so
            // every label site (notification, list preview,
            // client sync) reads 🏷️ Sticker; anything else
            // keeps the generated relay-media name, which
            // label sites must never show verbatim.
            fileName = if (flags and BINARY_FLAG_STICKER != 0) {
                "sticker-$id." + mime.substringAfter('/')
            } else {
                "relay-media-$id." + mime.substringAfter('/')
            },
            captionB64 = caption.takeIf { it.isNotEmpty() }
                ?.let { Base64.getEncoder().encodeToString(it) },
            thumbB64 = thumb.takeIf { it.isNotEmpty() }
                ?.let { Base64.getEncoder().encodeToString(it) },
            messageId = mid,
        )
    }

    /**
     * One length-prefixed raw envelope when [flag] is set:
     * the bytes, empty when the flag is clear, null when
     * malformed (truncated or over [maxBytes]).
     */
    private fun readRawEnvelope(
        reader: CompactBinaryCodec.Reader,
        flags: Int,
        flag: Int,
        maxBytes: Int,
    ): ByteArray? {
        if (flags and flag == 0) return ByteArray(0)
        val length = reader.varint() ?: return null
        if (length < 1 || length > maxBytes) return null
        return reader.bytes(length.toInt())
    }

    internal fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }

    private val TRANSFER_ID_REGEX = Regex("(media|sticker|pack):[A-Za-z0-9._-]{1,64}")
    private const val MAX_CAPTION_B64_CHARS: Int = 4096
    private const val MAX_THUMB_B64_CHARS: Int = 4096

    /**
     * Sender-side stored transfer ids may carry a recipient-scope
     * hash before a unit separator; the wire/AAD identity is the
     * part after it. Received ids have no separator.
     */
    fun wireTransferId(storedTransferId: String): String =
        storedTransferId.substringAfter('\u001f', storedTransferId)

    /** Sentinel sha for derived chunks: GCM tag + AAD authenticate. */
    val TRANSFER_SHA256: String = "0".repeat(SHA256_HEX_CHARS)

    /**
     * One envelope for a whole chunked transfer (v2): a random
     * master secret from which every chunk key and part file id
     * is HKDF-derived. Replaces one key message (about four SMS
     * fragments) per chunk with one envelope per transfer.
     * Capability-gated (flags2 bit 1); old peers keep v1 keys.
     */
    class TransferKey(
        val transferId: String,
        val master: ByteArray,
        val total: Int,
        val mime: String,
        /** Leader chunk wire name; other names replace -1-of-N. */
        val leaderName: String,
        val chunkBytes: Int,
        val totalSizeBytes: Long? = null,
        val captionB64: String? = null,
        val thumbB64: String? = null,
        val messageId: String? = null,
    ) {
        fun copyWith(caption: String?, thumb: String?): TransferKey = TransferKey(
            transferId, master, total, mime, leaderName, chunkBytes,
            totalSizeBytes, caption, thumb, messageId,
        )
    }

    fun encodeTransfer(key: TransferKey): String = json.encodeToString(
        TransferKeyJson.serializer(),
        TransferKeyJson(
            v = 2,
            t = key.transferId,
            k = b64Url(key.master),
            n = key.total,
            m = mimeCode(key.mime),
            f = key.leaderName,
            c = key.chunkBytes,
            s = key.totalSizeBytes,
            cap = key.captionB64?.let { reencodeUrl(it) },
            th = key.thumbB64?.let { reencodeUrl(it) },
            mid = key.messageId,
        ),
    )

    fun decodeTransfer(text: String): TransferKey? {
        val parsed = runCatching {
            json.decodeFromString(TransferKeyJson.serializer(), text)
        }.getOrNull() ?: return null
        val master = decodeBase64(parsed.k)
        val shapeOk = parsed.v == 2 && master?.size == KEY_BYTES &&
            parsed.t.matches(TRANSFER_ID_REGEX) && parsed.n in 2..64 &&
            parsed.c in 1..(1024 * 1024)
        val nameOk = parsed.f.length in 1..160 &&
            parsed.f.contains("-1-of-${parsed.n}.")
        val mimeOk = parsed.m.length in 1..64 && parsed.m.none { it.isISOControl() }
        val sizeOk = parsed.s == null ||
            parsed.s in 1..(parsed.n.toLong() * parsed.c.toLong())
        val captionOk = (parsed.cap?.length ?: 0) <= MAX_CAPTION_B64_CHARS
        val thumbOk = (parsed.th?.length ?: 0) <= MAX_THUMB_B64_CHARS
        val ok = shapeOk && nameOk && mimeOk && sizeOk && captionOk && thumbOk
        if (!ok || master == null) return null
        return TransferKey(
            transferId = parsed.t,
            master = master,
            total = parsed.n,
            mime = mimeFromCode(parsed.m),
            leaderName = parsed.f,
            chunkBytes = parsed.c,
            totalSizeBytes = parsed.s?.takeIf { it > 0 },
            captionB64 = parsed.cap,
            thumbB64 = parsed.th,
            messageId = parsed.mid?.takeIf { MESSAGE_ID_REGEX.matches(it) },
        )
    }

    /**
     * Binary transfer envelope (v6, 2026-12-18, flags2 bit 3):
     * the JSON envelope is ~221 bytes — three SMS segments —
     * before any caption/thumbnail, which then ride
     * base64-in-JSON. The binary form
     * `[6][flags][master:32][kindCode][tid text][total varint]
     * [chunkBytes varint][totalSize varint?][mime][leaderName
     * text][mid:16?][cap raw?][thumb raw?]` is ~90 bytes
     * (two segments) with the envelopes raw. Flags: bit 0
     * message id, bit 1 caption, bit 2 thumbnail, bit 3 total
     * size present, bit 4 MIME as text (clear = one-letter
     * code). Only sent to a compact-binary peer (every member
     * for a group, on top of the transfer-envelope bit); the
     * receiver accepts both forms and validates this one
     * against the same caps as [decodeTransfer].
     */
    const val BINARY_TRANSFER_FORMAT_VERSION: Int = 6

    private const val BINARY_FLAG_TOTAL_SIZE: Int = 0x08
    private const val BINARY_FLAG_MIME_TEXT: Int = 0x10
    internal val TRANSFER_KINDS: List<String> = listOf("media", "sticker", "pack")

    /** Encode the binary transfer envelope; null when it cannot ride binary. */
    @Suppress("ReturnCount")
    fun encodeTransferBinary(key: TransferKey): ByteArray? {
        // v6 carries a fixed 32-byte master; a slim (v8)
        // transfer's 16-byte master can only ride slim.
        if (key.master.size != KEY_BYTES) return null
        if (!key.transferId.matches(TRANSFER_ID_REGEX)) return null
        val kind = key.transferId.substringBefore(':')
        val tid = key.transferId.substringAfter(':')
        val caption = rawEnvelope(key.captionB64, MAX_CAPTION_ENVELOPE_BYTES) ?: return null
        val thumb = rawEnvelope(key.thumbB64, MAX_THUMB_ENVELOPE_BYTES) ?: return null
        val mid = key.messageId?.takeIf { MESSAGE_ID_REGEX.matches(it) }
        val mime = mimeCode(key.mime)
        var flags = 0
        if (mid != null) flags = flags or BINARY_FLAG_MESSAGE_ID
        if (caption.isNotEmpty()) flags = flags or BINARY_FLAG_CAPTION
        if (thumb.isNotEmpty()) flags = flags or BINARY_FLAG_THUMB
        if (key.totalSizeBytes != null) flags = flags or BINARY_FLAG_TOTAL_SIZE
        if (mime.length != 1) flags = flags or BINARY_FLAG_MIME_TEXT
        val writer = CompactBinaryCodec.Writer()
            .byte(BINARY_TRANSFER_FORMAT_VERSION)
            .byte(flags)
            .bytes(key.master)
            .byte(TRANSFER_KINDS.indexOf(kind))
            .text(tid)
            .varint(key.total.toLong())
            .varint(key.chunkBytes.toLong())
        if (key.totalSizeBytes != null) writer.varint(key.totalSizeBytes)
        if (mime.length == 1) writer.byte(mime[0].code) else writer.text(key.mime)
        writer.text(key.leaderName)
        if (mid != null) writer.uuid(mid)
        if (caption.isNotEmpty()) {
            writer.varint(caption.size.toLong())
            writer.bytes(caption)
        }
        if (thumb.isNotEmpty()) {
            writer.varint(thumb.size.toLong())
            writer.bytes(thumb)
        }
        return writer.build()
    }

    /** Decode the binary transfer envelope; null on anything malformed. */
    @Suppress("ReturnCount", "ComplexCondition")
    fun decodeTransferBinary(bytes: ByteArray): TransferKey? {
        if (bytes.isNotEmpty() &&
            (bytes[0].toInt() and 0xFF) in
            SLIM_TRANSFER_V7_FORMAT_VERSION..SLIM_TRANSFER_FORMAT_VERSION
        ) {
            return decodeTransferSlim(bytes)
        }
        if (bytes.isEmpty() ||
            (bytes[0].toInt() and 0xFF) != BINARY_TRANSFER_FORMAT_VERSION
        ) {
            return null
        }
        val reader = CompactBinaryCodec.Reader(bytes)
        reader.tag()
        val flags = reader.byte() ?: return null
        val knownFlags = BINARY_FLAG_MESSAGE_ID or BINARY_FLAG_CAPTION or
            BINARY_FLAG_THUMB or BINARY_FLAG_TOTAL_SIZE or BINARY_FLAG_MIME_TEXT
        if (flags and knownFlags.inv() != 0) return null
        val master = reader.bytes(KEY_BYTES) ?: return null
        val kind = TRANSFER_KINDS.getOrNull(reader.byte() ?: return null) ?: return null
        val tid = reader.text(64) ?: return null
        val total = reader.varint() ?: return null
        val chunkBytes = reader.varint() ?: return null
        val totalSize = if (flags and BINARY_FLAG_TOTAL_SIZE != 0) {
            reader.varint() ?: return null
        } else {
            null
        }
        val mime = if (flags and BINARY_FLAG_MIME_TEXT != 0) {
            reader.text(64) ?: return null
        } else {
            mimeFromCode((reader.byte() ?: return null).toChar().toString())
        }
        val leaderName = reader.text(160) ?: return null
        val mid = if (flags and BINARY_FLAG_MESSAGE_ID != 0) {
            reader.uuid() ?: return null
        } else {
            null
        }
        val caption = readRawEnvelope(reader, flags, BINARY_FLAG_CAPTION, MAX_CAPTION_ENVELOPE_BYTES)
        val thumb = readRawEnvelope(reader, flags, BINARY_FLAG_THUMB, MAX_THUMB_ENVELOPE_BYTES)
        if (caption == null || thumb == null || !reader.exhausted()) return null
        val transferId = "$kind:$tid"
        val shapeOk = transferId.matches(TRANSFER_ID_REGEX) &&
            total in 2..64 && chunkBytes in 1..(1024 * 1024)
        val nameOk = leaderName.length in 1..160 &&
            leaderName.contains("-1-of-$total.")
        val mimeOk = mime.isNotBlank() && mime.none { it.isISOControl() }
        val sizeOk = totalSize == null || totalSize in 1..(total * chunkBytes)
        if (!shapeOk || !nameOk || !mimeOk || !sizeOk) return null
        return TransferKey(
            transferId = transferId,
            master = master,
            total = total.toInt(),
            mime = mime,
            leaderName = leaderName,
            chunkBytes = chunkBytes.toInt(),
            totalSizeBytes = totalSize?.takeIf { it > 0 },
            captionB64 = caption.takeIf { it.isNotEmpty() }
                ?.let { Base64.getEncoder().encodeToString(it) },
            thumbB64 = thumb.takeIf { it.isNotEmpty() }
                ?.let { Base64.getEncoder().encodeToString(it) },
            messageId = mid,
        )
    }

    /** Expands one transfer envelope into per-chunk media keys. */
    fun expandTransfer(key: TransferKey): List<MediaKey> = (1..key.total).map { index ->
        val size = key.totalSizeBytes?.let { total ->
            val remaining = total - (index - 1).toLong() * key.chunkBytes
            remaining.coerceIn(0, key.chunkBytes.toLong())
        } ?: if (index < key.total) key.chunkBytes.toLong() else 0L
        MediaKey(
            id = derivedFileId(key, index),
            key = deriveChunkKey(key, index),
            mime = key.mime,
            sizeBytes = size,
            sha256Hex = TRANSFER_SHA256,
            fileName = chunkName(key.leaderName, index, key.total),
            captionB64 = if (index == 1) key.captionB64 else null,
            thumbB64 = if (index == 1) key.thumbB64 else null,
            messageId = key.messageId,
            transferId = key.transferId,
            chunkIndex = index,
            chunkTotal = key.total,
            transferMaster = if (index == 1) key.master else null,
        )
    }

    fun derivedFileId(key: TransferKey, index: Int): String =
        hkdf(key.master, key.transferId, "Relay transfer file id v1:$index", 8)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun deriveChunkKey(key: TransferKey, index: Int): ByteArray =
        hkdf(key.master, key.transferId, "Relay transfer chunk key v1:$index", KEY_BYTES)

    /** AAD binding a derived chunk ciphertext to transfer + index. */
    fun chunkAad(transferId: String, index: Int): ByteArray =
        "Relay transfer chunk v1:$transferId:$index".toByteArray(Charsets.UTF_8)

    fun chunkName(leaderName: String, index: Int, total: Int): String =
        leaderName.replace("-1-of-$total.", "-$index-of-$total.")

    private fun hkdf(master: ByteArray, saltText: String, info: String, length: Int): ByteArray {
        val salt = MessageDigest.getInstance("SHA-256")
            .digest(saltText.toByteArray(Charsets.UTF_8))
        val prk = hmac(salt, master)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            previous = hmac(prk, previous + info.toByteArray(Charsets.UTF_8) + counter.toByte())
            val take = minOf(previous.size, length - offset)
            previous.copyInto(out, offset, 0, take)
            offset += take
            counter++
        }
        return out
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun b64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun reencodeUrl(encoded: String): String =
        decodeBase64(encoded)?.let { b64Url(it) } ?: encoded

    private fun decodeBase64(encoded: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
            ?: runCatching { Base64.getUrlDecoder().decode(encoded) }.getOrNull()

    internal fun mimeCode(mime: String): String = when (mime) {
        "image/jpeg" -> "j"
        "image/png" -> "p"
        "image/webp" -> "w"
        "image/gif" -> "g"
        "video/mp4" -> "v"
        "application/octet-stream" -> "o"
        "application/zip" -> "z"
        else -> mime
    }

    internal fun mimeFromCode(code: String): String = when (code) {
        "j" -> "image/jpeg"
        "p" -> "image/png"
        "w" -> "image/webp"
        "g" -> "image/gif"
        "v" -> "video/mp4"
        "o" -> "application/octet-stream"
        "z" -> "application/zip"
        else -> code
    }

    @Serializable
    private data class TransferKeyJson(
        val v: Int,
        val t: String,
        val k: String,
        val n: Int,
        val m: String,
        val f: String,
        val c: Int,
        val s: Long? = null,
        val cap: String? = null,
        val th: String? = null,
        val mid: String? = null,
    )

    /**
     * The JSON wire shape. Field names are the contract — `v`,
     * `id`, `key`, `mime`, `size`, `sha256`, `name`, `cap`.
     * `name` has a default so a sender that omits it still
     * decodes (null); `cap` has one so a pre-round-69 key
     * message (no caption field at all) still decodes — the
     * receiver falls back to the plain text part.
     */
    @Serializable
    private data class MediaKeyJson(
        val v: Int,
        val id: String,
        val key: String,
        val mime: String,
        val size: Long,
        val sha256: String,
        val name: String? = null,
        val cap: String? = null,
        val thumb: String? = null,
        val mid: String? = null,
    )
}
