/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.e2e.CompactBinaryCodec

/**
 * Slim transfer envelope (v7, 2026-12-26, flags2 bit 5):
 * the v6 binary envelope is two SMS segments by design
 * (~90+ bytes: it spells out the transfer id AND the
 * leader chunk name that embeds it, the 16-byte message
 * UUID, chunk size and total size). Kristin 2026-12-26:
 * an HD photo (2 MMS) still cost a 2-segment media key
 * even with compact binary declared — the single-file v4
 * key fits one segment, the chunked-transfer envelope
 * never did. V7 sends only what cannot be derived:
 * `[7][master:32][kind][total][mimeCode][extCode]
 * [transferId:16 bytes]` = 53 bytes, one segment at
 * steady state. The leader name is rebuilt from
 * kind/id/total/extension, the message UUID is the
 * deterministic chunked-transfer derivation, chunk size
 * is the fixed 220 KiB wire ceiling, and total size is
 * omitted (receiving progress estimates from chunk
 * count). Only encodable when every omitted field is
 * exactly derivable — no caption/thumbnail, standard
 * chunk size, a 32-hex transfer id, a leader name in
 * canonical form, known MIME/extension — anything else
 * returns null and the sender falls back to v6. Only
 * sent to a peer that declared flags2 bit 5; the
 * receiver accepts v6 and v7 alike.
 */
internal const val SLIM_TRANSFER_FORMAT_VERSION: Int = 7

/** The fixed chunk wire ceiling v7 assumes (220 KiB). */
private const val SLIM_CHUNK_BYTES: Int = 220 * 1024

private val SLIM_EXTENSIONS: List<String> = listOf(
    "jpg", "jpeg", "png", "webp", "gif", "heic", "heif",
    "mp4", "mov", "webm", "3gp", "mkv", "tgs", "zip",
)

/** Canonical leader chunk name for [kind]/[tid]/[total]/[ext]. */
private fun slimLeaderName(kind: String, tid: String, total: Int, ext: String): String =
    when (kind) {
        "media" -> "relay-media-$tid-1-of-$total.$ext.part"
        "sticker" -> "relay-sticker-$tid-1-of-$total.$ext.part"
        else -> "relay-sticker-pack-$tid-1-of-$total.zippart"
    }

/** Deterministic chunked-transfer message UUID (see domain ChunkedTransferName). */
private fun slimMessageId(tid: String): String =
    java.util.UUID.nameUUIDFromBytes(
        "relay-media-delete:$tid".toByteArray(Charsets.UTF_8),
    ).toString()

/** Encode the slim v7 envelope; null when any omitted field is not derivable. */
@Suppress("ReturnCount")
fun E2eMediaKeyMessage.encodeTransferSlim(
    key: E2eMediaKeyMessage.TransferKey,
): ByteArray? {
    if (key.captionB64 != null || key.thumbB64 != null) return null
    if (key.chunkBytes != SLIM_CHUNK_BYTES) return null
    if (key.total !in 2..64) return null
    val kind = key.transferId.substringBefore(':')
    val tid = key.transferId.substringAfter(':')
    if (kind !in TRANSFER_KINDS || !tid.matches(Regex("[0-9a-f]{32}"))) return null
    val mime = mimeCode(key.mime)
    if (mime.length != 1) return null
    val ext = SLIM_EXTENSIONS.firstOrNull {
        slimLeaderName(kind, tid, key.total, it) == key.leaderName
    } ?: return null
    if (key.messageId != null && key.messageId != slimMessageId(tid)) return null
    return CompactBinaryCodec.Writer()
        .byte(SLIM_TRANSFER_FORMAT_VERSION)
        .bytes(key.master)
        .byte(TRANSFER_KINDS.indexOf(kind))
        .byte(key.total)
        .byte(mime[0].code)
        .byte(SLIM_EXTENSIONS.indexOf(ext))
        .bytes(hexToBytes(tid))
        .build()
}

/** Decode the slim v7 envelope; null on anything malformed. */
@Suppress("ReturnCount")
fun E2eMediaKeyMessage.decodeTransferSlim(
    bytes: ByteArray,
): E2eMediaKeyMessage.TransferKey? {
    if (bytes.size != 53 ||
        (bytes[0].toInt() and 0xFF) != SLIM_TRANSFER_FORMAT_VERSION
    ) {
        return null
    }
    val reader = CompactBinaryCodec.Reader(bytes)
    reader.tag()
    val master = reader.bytes(KEY_BYTES) ?: return null
    val kind = TRANSFER_KINDS.getOrNull(reader.byte() ?: return null) ?: return null
    val total = reader.byte() ?: return null
    if (total !in 2..64) return null
    val mime = mimeFromCode((reader.byte() ?: return null).toChar().toString())
    if (mime.length == 1) return null
    val ext = SLIM_EXTENSIONS.getOrNull(reader.byte() ?: return null) ?: return null
    val tidBytes = reader.bytes(16) ?: return null
    if (!reader.exhausted()) return null
    val tid = tidBytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    return E2eMediaKeyMessage.TransferKey(
        transferId = "$kind:$tid",
        master = master,
        total = total,
        mime = mime,
        leaderName = slimLeaderName(kind, tid, total, ext),
        chunkBytes = SLIM_CHUNK_BYTES,
        totalSizeBytes = null,
        messageId = slimMessageId(tid),
    )
}
