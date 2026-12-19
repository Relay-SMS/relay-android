/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.e2e.CompactBinaryCodec
import com.relay.sms.domain.e2e.CompactBinaryCodec.toHex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The missing-chunk request message — the FIXED contract between
 * the requester (a receiver whose chunked transfer stalled) and
 * the responder (the sender, which can re-send the chunks that
 * never landed). Do not change the JSON shape without changing
 * both halves.
 *
 * A chunked HD/sticker transfer travels as numbered MMS parts
 * (`relay-media-<tid>-<i>-of-<n>.<ext>.part` and its sticker
 * twins); when one part is lost in transit the receiver sits on
 * an incomplete set forever — nothing re-sends it. So the
 * receiver asks for the missing indices themselves, over the
 * pairwise vodozemac session, as ONE ordinary encrypted text
 * message (payload type `0x0C` CHUNK_REQUEST — see
 * [E2eWireFormat.PayloadType]), exactly like the media-key
 * request ([E2eMediaKeyRequestMessage]):
 *
 *     {"v":1,"tid":"<hex>","kind":"m","ext":"mp4","total":20,
 *      "missing":[3,17],"key":false}
 *
 * - `tid` is the transfer id from the chunk wire name (hex).
 * - `kind` is `"m"` for HD media (`relay-media-…`) or `"s"` for
 *   a sticker transfer (single sticker or sticker pack).
 * - `ext` is the chunk wire name's extension (`mp4`, `webp`,
 *   `zip` for a pack), from a fixed allowlist per kind — the
 *   responder rebuilds wire names from it, so anything else is
 *   rejected, never sanitized into a name.
 * - `total` is the transfer's chunk count, capped at
 *   [MAX_TOTAL] (the video cap; no transfer is larger).
 * - `missing` is the 1-based indices that never arrived,
 *   distinct and inside `1..total`. It may be empty only when
 *   `key` is true (every chunk present, some keyless).
 * - `key` says present chunks are missing their media keys, so
 *   the responder should also re-send the retained keys for the
 *   transfer. Present-but-keyless chunks are NOT listed in
 *   `missing` — their bytes arrived; only the key is owed.
 *
 * The request carries no key material and no message content:
 * it arrives decrypted under the pairwise session, so only the
 * peer holding the session could have sent it. Only ever sent
 * to a peer that declared chunk-recovery capability (handshake
 * flags bit 3 — see [E2eHandshake]): an old build throws on the
 * unknown payload type and turns it into an undecryptable
 * placeholder plus a re-probe, so the capability gate is what
 * keeps that from happening.
 *
 * Compact binary form (2026-12-18, flags2 bit 3): the JSON
 * request is ~92 bytes — two SMS segments for a recovery
 * ping. The binary form `[0xC5][flags][extCode][total]
 * [tidLen][tid bytes][missing bitmap]` (flags bit 0 = sticker
 * kind, bit 1 = keys owed; the bitmap has one bit per chunk,
 * so even a 64-chunk transfer's full missing set is 8 bytes)
 * is ~16 bytes for a typical transfer: one segment. Only
 * sent to a peer that declared compact-binary capability (on
 * top of chunk-recovery); the receiver accepts both forms
 * and validates the binary form against the same allowlists
 * and caps as the JSON form.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 * [decode] never throws: anything malformed returns null, and
 * the responder drops it silently (a malformed request is not
 * a message). [encode] throws on an invalid request — that is
 * a caller bug, not wire input.
 */
object E2eChunkRequestMessage {

    /** JSON format version — the only version that exists. */
    const val FORMAT_VERSION: Int = 1

    /** Largest transfer that exists (the video chunk cap). */
    const val MAX_TOTAL: Int = 64

    /** Kind tag for an HD media transfer (`relay-media-…`). */
    const val KIND_MEDIA: String = "m"

    /** Kind tag for a sticker transfer (single sticker or pack). */
    const val KIND_STICKER: String = "s"

    /** Extensions a media chunk wire name may carry. */
    val MEDIA_EXTENSIONS: Set<String> = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "heic", "heif",
        "mp4", "mov", "webm", "3gp", "mkv",
    )

    /** Extensions a sticker chunk wire name may carry (`zip` = a pack). */
    val STICKER_EXTENSIONS: Set<String> = setOf("webp", "png", "tgs", "jpg", "jpeg", "gif", "zip")

    // A maximal request (64 missing indices) is well under this;
    // anything longer is not a request, whatever it parses as.
    private const val MAX_JSON_CHARS: Int = 1024
    private const val MIN_TID_HEX_CHARS: Int = 16
    private const val MAX_TID_HEX_CHARS: Int = 64
    private val TID_REGEX: Regex = Regex("[0-9a-f]{$MIN_TID_HEX_CHARS,$MAX_TID_HEX_CHARS}")

    // Strict: an unknown key is a malformed request, not a
    // future field to skip — the version field is the extension
    // point, and it must bump for any shape change.
    private val json = Json { ignoreUnknownKeys = false }

    /** One decoded chunk request (see the class KDoc for the fields). */
    data class Request(
        val tid: String,
        val kind: String,
        val ext: String,
        val total: Int,
        val missing: List<Int>,
        val key: Boolean,
    )

    /**
     * Encode one chunk request as its JSON wire form, with
     * [Request.missing] sorted ascending.
     *
     * @throws IllegalArgumentException when the request is
     * invalid (see [isValid]) — a caller bug, never wire input.
     */
    fun encode(request: Request): String {
        require(isValid(request)) { "invalid chunk request" }
        return json.encodeToString(
            ChunkRequestJson.serializer(),
            ChunkRequestJson(
                v = FORMAT_VERSION,
                tid = request.tid,
                kind = request.kind,
                ext = request.ext,
                total = request.total,
                missing = request.missing.sorted(),
                key = request.key,
            ),
        )
    }

    /**
     * Decode a chunk request's JSON plaintext, or null for
     * anything malformed (bad JSON, an unknown version or key,
     * a non-hex transfer id, an unknown kind or extension, an
     * over-cap total, duplicate or out-of-range missing
     * indices, an empty missing list with no key request).
     * Never throws on input. The returned missing list is
     * sorted ascending.
     */
    fun decode(text: String): Request? {
        if (text.length > MAX_JSON_CHARS) return null
        val parsed = runCatching {
            json.decodeFromString(ChunkRequestJson.serializer(), text)
        }.getOrNull() ?: return null
        if (parsed.v != FORMAT_VERSION) return null
        val request = Request(
            tid = parsed.tid,
            kind = parsed.kind,
            ext = parsed.ext,
            total = parsed.total,
            missing = parsed.missing.sorted(),
            key = parsed.key,
        )
        return request.takeIf(::isValid)
    }

    /** Whether [request] satisfies every cap and allowlist above. */
    fun isValid(request: Request): Boolean {
        val extensions = when (request.kind) {
            KIND_MEDIA -> MEDIA_EXTENSIONS
            KIND_STICKER -> STICKER_EXTENSIONS
            else -> return false
        }
        return request.tid.matches(TID_REGEX) &&
            request.ext in extensions &&
            request.total in 1..MAX_TOTAL &&
            request.missing.distinct().size == request.missing.size &&
            request.missing.all { it in 1..request.total } &&
            (request.missing.isNotEmpty() || request.key)
    }

    /**
     * This request as the responder's [E2eChunkRequest]: the
     * wire kind tags map onto the responder's kind names
     * (`"m"` → media, `"s"` → sticker, `"s"` + `zip` → pack
     * with no extension — a pack wire name carries none). The
     * wire key flag does not map: the responder's key list
     * names media-key file ids, which the wire deliberately
     * does not carry — present-but-keyless chunks ask for
     * their keys through the existing media-key request path
     * instead (see [ChunkRecoveryManager]), so the mapped
     * list is empty and the flag's only job is telling the
     * responder keys are owed for this transfer.
     */
    fun Request.toChunkRequest(): E2eChunkRequest = when {
        kind == KIND_MEDIA -> E2eChunkRequest(
            tid = tid,
            kind = E2eChunkRequest.KIND_MEDIA,
            ext = ext,
            total = total,
            missing = missing,
        )
        ext == "zip" -> E2eChunkRequest(
            tid = tid,
            kind = E2eChunkRequest.KIND_PACK,
            ext = null,
            total = total,
            missing = missing,
        )
        else -> E2eChunkRequest(
            tid = tid,
            kind = E2eChunkRequest.KIND_STICKER,
            ext = ext,
            total = total,
            missing = missing,
        )
    }

    /** Every extension either kind allows, in wire-code order. */
    private val EXTENSIONS_BY_CODE: List<String> =
        (MEDIA_EXTENSIONS + STICKER_EXTENSIONS).distinct().sorted()

    /** Binary flags bit 0: sticker kind (clear = media). */
    private const val BINARY_FLAG_STICKER: Int = 0x01

    /** Binary flags bit 1: present chunks are missing their keys. */
    private const val BINARY_FLAG_KEY: Int = 0x02

    /**
     * Encode one chunk request in the compact binary form.
     * Throws on an invalid request, like [encode].
     */
    fun encodeBinary(request: Request): ByteArray {
        require(isValid(request)) { "invalid chunk request" }
        val tid = checkNotNull(CompactBinaryCodec.hexToBytes(request.tid))
        var flags = 0
        if (request.kind == KIND_STICKER) flags = flags or BINARY_FLAG_STICKER
        if (request.key) flags = flags or BINARY_FLAG_KEY
        val bitmap = ByteArray((request.total + 7) / 8)
        for (index in request.missing) {
            val bit = index - 1
            bitmap[bit / 8] = (bitmap[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
        }
        return CompactBinaryCodec.Writer()
            .byte(CompactBinaryCodec.TAG_CHUNK_REQUEST)
            .byte(flags)
            .byte(EXTENSIONS_BY_CODE.indexOf(request.ext))
            .byte(request.total)
            .byte(tid.size)
            .bytes(tid)
            .bytes(bitmap)
            .build()
    }

    /** Decode a chunk request from either form; null when malformed. */
    @Suppress("ReturnCount")
    fun decodeBytes(plaintext: ByteArray): Request? {
        if (plaintext.isEmpty() ||
            (plaintext[0].toInt() and 0xFF) != CompactBinaryCodec.TAG_CHUNK_REQUEST
        ) {
            return decode(plaintext.toString(Charsets.UTF_8))
        }
        val reader = CompactBinaryCodec.Reader(plaintext)
        if (reader.tag() != CompactBinaryCodec.TAG_CHUNK_REQUEST) return null
        val flags = reader.byte() ?: return null
        if (flags and (BINARY_FLAG_STICKER or BINARY_FLAG_KEY).inv() != 0) return null
        val ext = EXTENSIONS_BY_CODE.getOrNull(reader.byte() ?: return null) ?: return null
        val total = reader.byte() ?: return null
        val tidBytes = reader.bytes(reader.byte() ?: return null) ?: return null
        if (total !in 1..MAX_TOTAL) return null
        val bitmap = reader.bytes((total + 7) / 8) ?: return null
        if (!reader.exhausted()) return null
        // Bits past the total are malformed, not extra chunks.
        val spareBits = bitmap.size * 8 - total
        if (spareBits > 0 &&
            (bitmap.last().toInt() and 0xFF) ushr (8 - spareBits) != 0
        ) {
            return null
        }
        val missing = (1..total).filter { index ->
            val bit = index - 1
            bitmap[bit / 8].toInt() and (1 shl (bit % 8)) != 0
        }
        val request = Request(
            tid = tidBytes.toHex(),
            kind = if (flags and BINARY_FLAG_STICKER != 0) KIND_STICKER else KIND_MEDIA,
            ext = ext,
            total = total,
            missing = missing,
            key = flags and BINARY_FLAG_KEY != 0,
        )
        return request.takeIf(::isValid)
    }

    /** The wire code for [ext], shared with the cancel form. */
    internal fun extensionCode(ext: String): Int = EXTENSIONS_BY_CODE.indexOf(ext)

    /** The extension for a wire [code], shared with the cancel form. */
    internal fun extensionForCode(code: Int): String? = EXTENSIONS_BY_CODE.getOrNull(code)

    /** The chunk-request JSON wire shape. */
    @Serializable
    private data class ChunkRequestJson(
        val v: Int,
        val tid: String,
        val kind: String,
        val ext: String,
        val total: Int,
        val missing: List<Int>,
        val key: Boolean,
    )
}
