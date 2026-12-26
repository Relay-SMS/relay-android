/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.e2e.CompactBinaryCodec

/**
 * Slim transfer envelope (v8, 2026-12-26, flags2 bit 6):
 * the v6 binary envelope is two SMS segments by design
 * (~150 bytes: it spells out the transfer id AND the
 * leader chunk name that embeds it, the 16-byte message
 * UUID, chunk size and total size). V7 (flags2 bit 5,
 * shipped 6f0c0f31) cut that to 53 bytes and still cost
 * Kristin 2 segments (160+28 chars): the segment model
 * forgot that Olm encrypts AES-CBC with PKCS7 padding,
 * so 53 plaintext bytes pad to a 64-byte ciphertext;
 * +~47 Olm overhead +3 payload header = 114 payload
 * bytes = 152 base64 chars, past one fragment's 142.
 * One fragment holds at most 105 payload bytes, so the
 * padded ciphertext must be <= 55 bytes, i.e. plaintext
 * <= 47 bytes (48 pads to 64). V8 therefore carries a
 * 16-byte (128-bit) master instead of 32 — chunk keys
 * and file ids are HKDF outputs, so 128 bits of master
 * entropy is the security level, same as AES-128:
 * `[8][master:16][kind][total][mimeCode][extCode]
 * [transferId:16 bytes]` = 37 bytes, padding to 48,
 * 98 payload bytes, 132 base64 chars, one 150-char SMS.
 * The leader name is rebuilt from kind/id/total/
 * extension, the message UUID is the deterministic
 * chunked-transfer derivation, chunk size is the fixed
 * 220 KiB wire ceiling, and total size is omitted
 * (receiving progress estimates from chunk count).
 * Only encodable when every omitted field is exactly
 * derivable — no caption/thumbnail, standard chunk
 * size, a 32-hex transfer id, a leader name in
 * canonical form, known MIME/extension, and a 16-byte
 * master (minted only for a slim-eligible transfer, see
 * [E2eMediaKeyStore.transferContext]) — anything else
 * returns null and the sender falls back to v6 with a
 * 32-byte master. Only sent to a peer that declared
 * flags2 bit 6; the receiver accepts v6, v7 (53-byte,
 * 32-byte master, from the one build that sent it) and
 * v8 alike.
 */
internal const val SLIM_TRANSFER_FORMAT_VERSION: Int = 8

/** The v7 slim form (53 bytes, 32-byte master) — decode only. */
internal const val SLIM_TRANSFER_V7_FORMAT_VERSION: Int = 7

/** Master-secret size for a slim (v8) transfer: 128 bits. */
internal const val SLIM_MASTER_BYTES: Int = 16

/** The fixed chunk wire ceiling slim assumes (220 KiB). */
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

/**
 * Whether a transfer with these fields can ride slim —
 * checked by the send gates BEFORE the master is minted,
 * because a slim transfer mints a 16-byte master that
 * the v6/JSON fallbacks cannot carry.
 */
@Suppress("ReturnCount")
internal fun slimTransferEligible(
    transferId: String,
    total: Int,
    mime: String,
    leaderName: String,
    caption: String?,
): Boolean {
    if (!caption.isNullOrBlank() || total !in 2..64) return false
    val kind = transferId.substringBefore(':')
    val tid = transferId.substringAfter(':')
    if (kind !in E2eMediaKeyMessage.TRANSFER_KINDS) return false
    if (!tid.matches(Regex("[0-9a-f]{32}"))) return false
    if (E2eMediaKeyMessage.mimeCode(mime).length != 1) return false
    return SLIM_EXTENSIONS.any { slimLeaderName(kind, tid, total, it) == leaderName }
}

/** Encode the slim v8 envelope; null when any omitted field is not derivable. */
@Suppress("ReturnCount")
fun E2eMediaKeyMessage.encodeTransferSlim(
    key: E2eMediaKeyMessage.TransferKey,
): ByteArray? {
    if (key.captionB64 != null || key.thumbB64 != null) return null
    if (key.master.size != SLIM_MASTER_BYTES) return null
    if (key.chunkBytes != SLIM_CHUNK_BYTES) return null
    if (!slimTransferEligible(key.transferId, key.total, key.mime, key.leaderName, null)) {
        return null
    }
    val kind = key.transferId.substringBefore(':')
    val tid = key.transferId.substringAfter(':')
    if (key.messageId != null && key.messageId != slimMessageId(tid)) return null
    val ext = SLIM_EXTENSIONS.first { slimLeaderName(kind, tid, key.total, it) == key.leaderName }
    return CompactBinaryCodec.Writer()
        .byte(SLIM_TRANSFER_FORMAT_VERSION)
        .bytes(key.master)
        .byte(TRANSFER_KINDS.indexOf(kind))
        .byte(key.total)
        .byte(mimeCode(key.mime)[0].code)
        .byte(SLIM_EXTENSIONS.indexOf(ext))
        .bytes(hexToBytes(tid))
        .build()
}

/** Decode a slim envelope (v8, or legacy v7); null on anything malformed. */
@Suppress("ReturnCount")
fun E2eMediaKeyMessage.decodeTransferSlim(
    bytes: ByteArray,
): E2eMediaKeyMessage.TransferKey? {
    val version = bytes.firstOrNull()?.toInt()?.and(0xFF) ?: return null
    val masterBytes = when {
        version == SLIM_TRANSFER_FORMAT_VERSION && bytes.size == 37 -> SLIM_MASTER_BYTES
        version == SLIM_TRANSFER_V7_FORMAT_VERSION && bytes.size == 53 -> KEY_BYTES
        else -> return null
    }
    val reader = CompactBinaryCodec.Reader(bytes)
    reader.tag()
    val master = reader.bytes(masterBytes) ?: return null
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
