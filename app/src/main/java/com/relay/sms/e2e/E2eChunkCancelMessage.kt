/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The chunked-transfer cancel message — either side of an HD /
 * sticker transfer can stop it, and this tells the other side
 * to stop too (sender: drop the incomplete card; receiver:
 * stop dispatching / re-sending the remaining chunks).
 *
 * It rides the EXISTING chunk-request payload type (`0x0C`
 * CHUNK_REQUEST, see [E2eChunkRequestMessage]) as its version
 * 2 shape:
 *
 *     {"v":2,"tid":"<hex>","kind":"m","ext":"mp4","total":20,
 *      "cancel":true}
 *
 * Backward compatibility is the point of reusing the payload:
 * a build that predates cancel decodes chunk requests strictly
 * by version, gets null for v2, and drops it silently — no
 * placeholder, no re-probe, exactly like a malformed request.
 * And like a chunk request it is only ever sent to a peer that
 * declared chunk-recovery capability (handshake flags bit 3),
 * over the pairwise session, so only the session peer could
 * have sent it. The receiver still validates the transfer
 * against its own rows / retained metadata before deleting
 * anything (see [E2eChunkResender.onChunkCancel]).
 *
 * Fields mirror [E2eChunkRequestMessage]: `kind` `"m"` HD
 * media / `"s"` sticker (pack = `"s"` + `zip`), `ext` from the
 * same allowlists, `total` capped at the video chunk cap.
 * Pure Kotlin; [decode] never throws.
 */
object E2eChunkCancelMessage {

    /** JSON format version — 2, the cancel shape of CHUNK_REQUEST. */
    const val FORMAT_VERSION: Int = 2

    private const val MAX_JSON_CHARS: Int = 512
    private val TID_REGEX: Regex = Regex("[0-9a-f]{16,64}")

    private val json = Json { ignoreUnknownKeys = false }

    /** One decoded transfer cancel (see the class KDoc). */
    data class Cancel(
        val tid: String,
        val kind: String,
        val ext: String,
        val total: Int,
    )

    /** Encode one cancel as its JSON wire form. Throws on a caller bug. */
    fun encode(cancel: Cancel): String {
        require(isValid(cancel)) { "invalid chunk cancel" }
        return json.encodeToString(
            ChunkCancelJson.serializer(),
            ChunkCancelJson(
                v = FORMAT_VERSION,
                tid = cancel.tid,
                kind = cancel.kind,
                ext = cancel.ext,
                total = cancel.total,
                cancel = true,
            ),
        )
    }

    /** Decode a cancel's JSON plaintext, or null for anything malformed. */
    fun decode(text: String): Cancel? {
        if (text.length > MAX_JSON_CHARS) return null
        val parsed = runCatching {
            json.decodeFromString(ChunkCancelJson.serializer(), text)
        }.getOrNull() ?: return null
        if (parsed.v != FORMAT_VERSION || !parsed.cancel) return null
        val cancel = Cancel(
            tid = parsed.tid,
            kind = parsed.kind,
            ext = parsed.ext,
            total = parsed.total,
        )
        return cancel.takeIf(::isValid)
    }

    /** Whether [cancel] satisfies every cap and allowlist above. */
    fun isValid(cancel: Cancel): Boolean {
        val extensions = when (cancel.kind) {
            E2eChunkRequestMessage.KIND_MEDIA ->
                E2eChunkRequestMessage.MEDIA_EXTENSIONS
            E2eChunkRequestMessage.KIND_STICKER ->
                E2eChunkRequestMessage.STICKER_EXTENSIONS
            else -> return false
        }
        return cancel.tid.matches(TID_REGEX) &&
            cancel.ext in extensions &&
            cancel.total in 1..E2eChunkRequestMessage.MAX_TOTAL
    }

    /** The cancel JSON wire shape. */
    @Serializable
    private data class ChunkCancelJson(
        val v: Int,
        val tid: String,
        val kind: String,
        val ext: String,
        val total: Int,
        val cancel: Boolean,
    )
}
