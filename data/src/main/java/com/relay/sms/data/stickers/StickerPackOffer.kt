/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

/**
 * Sending a whole pack to a Relay contact, and recognising one on
 * arrival (pure Kotlin, unit-tested):
 *
 * - A Signal-origin pack travels as its link (see [signalPackLink]);
 *   the recipient's install prompt downloads it from Signal's CDN
 *   through the existing import path.
 * - A custom pack travels as its `.zip` file. One MMS is capped far
 *   below a pack's size, so the zip is split into numbered chunk
 *   attachments (`relay-sticker-pack-<transfer>-<i>-of-<n>.zippart`),
 *   one per message, each through the normal (encrypted, for a
 *   Relay peer) media path. The recipient reassembles the chunks
 *   once every part has arrived and is offered the install.
 */

/** One chunk of a pack-file transfer, as named on the wire. */
data class StickerPackChunk(
    val transferId: String,
    /** 1-based position. */
    val index: Int,
    val total: Int,
)

/** Bytes per chunk message: under the MMS cap with room for encryption overhead. */
const val STICKER_PACK_CHUNK_BYTES = 220 * 1024

/** Refuse absurd transfers instead of firing hundreds of MMS messages. */
const val STICKER_PACK_MAX_CHUNKS = 64

private val CHUNK_NAME = Regex(
    """relay-sticker-pack-([0-9a-fA-F]{16,64})-(\d{1,3})-of-(\d{1,3})\.zippart""",
)

/** The wire file name of chunk [index] (1-based) of [total] for [transferId]. */
fun stickerPackChunkFileName(transferId: String, index: Int, total: Int): String =
    "relay-sticker-pack-$transferId-$index-of-$total.zippart"

/** Parses a chunk file name, or null when [fileName] is not a pack chunk. */
/**
 * A single oversize sticker chunked Relay-to-Relay, same transport
 * as a pack file but a distinct wire name carrying the sticker's
 * extension, so the receiver reassembles ONE sticker message
 * (animation preserved) instead of offering a pack install.
 * Encrypted/Relay-evidence peers only — plain MMS keeps refusing.
 */
data class SingleStickerChunk(
    val transferId: String,
    val index: Int,
    val total: Int,
    /** webp / png / tgs — the reassembled sticker's format. */
    val extension: String,
)

/** Cap: 16 chunks ≈ 3.5 MB — beyond that the sticker is refused. */
const val SINGLE_STICKER_MAX_CHUNKS = 16

private val SINGLE_CHUNK_NAME = Regex(
    """relay-sticker-([0-9a-fA-F]{16,64})-(\d{1,3})-of-(\d{1,3})\.(webp|png|tgs)\.part""",
)

fun singleStickerChunkFileName(
    transferId: String,
    index: Int,
    total: Int,
    extension: String,
): String = "relay-sticker-$transferId-$index-of-$total.${extension.lowercase()}.part"

fun parseSingleStickerChunk(fileName: String?): SingleStickerChunk? {
    val match = fileName?.let { SINGLE_CHUNK_NAME.matchEntire(it.trim()) } ?: return null
    val index = match.groupValues[2].toIntOrNull() ?: return null
    val total = match.groupValues[3].toIntOrNull() ?: return null
    val inRange = total in 2..SINGLE_STICKER_MAX_CHUNKS && index in 1..total
    return if (inRange) {
        SingleStickerChunk(match.groupValues[1].lowercase(), index, total, match.groupValues[4])
    } else {
        null
    }
}

/** Splits one sticker's bytes, or null when over the chunk cap. */
fun splitSingleSticker(bytes: ByteArray): List<ByteArray>? {
    if (bytes.isEmpty()) return null
    val total = (bytes.size + STICKER_PACK_CHUNK_BYTES - 1) / STICKER_PACK_CHUNK_BYTES
    if (total > SINGLE_STICKER_MAX_CHUNKS) return null
    return (0 until total).map { part ->
        val from = part * STICKER_PACK_CHUNK_BYTES
        bytes.copyOfRange(from, minOf(from + STICKER_PACK_CHUNK_BYTES, bytes.size))
    }
}

/**
 * A chunked HD photo/video, same transport again: distinct wire
 * name carrying the media extension. Caps keep one send from
 * becoming dozens of MMS: photos 32 chunks (~7 MB), video 64
 * (~14 MB) at [STICKER_PACK_CHUNK_BYTES] each.
 */
data class MediaChunk(
    val transferId: String,
    val index: Int,
    val total: Int,
    val extension: String,
) {
    val isVideo: Boolean get() = extension in VIDEO_EXTENSIONS
}

val PHOTO_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif")
val VIDEO_EXTENSIONS = setOf("mp4", "mov", "webm", "3gp", "mkv")
const val PHOTO_MAX_CHUNKS = 32
const val VIDEO_MAX_CHUNKS = 64

private val MEDIA_CHUNK_NAME = Regex(
    """relay-media-([0-9a-fA-F]{16,64})-(\d{1,3})-of-(\d{1,3})\.([a-z0-9]{3,4})\.part""",
)

fun mediaChunkFileName(transferId: String, index: Int, total: Int, extension: String): String =
    "relay-media-$transferId-$index-of-$total.${extension.lowercase()}.part"

fun parseMediaChunk(fileName: String?): MediaChunk? {
    val match = fileName?.let { MEDIA_CHUNK_NAME.matchEntire(it.trim()) }
    val index = match?.groupValues?.get(2)?.toIntOrNull()
    val total = match?.groupValues?.get(3)?.toIntOrNull()
    val ext = match?.groupValues?.get(4)
    val cap = when (ext) {
        in VIDEO_EXTENSIONS -> VIDEO_MAX_CHUNKS
        in PHOTO_EXTENSIONS -> PHOTO_MAX_CHUNKS
        else -> null
    }
    if (match == null || index == null || total == null) return null
    if (ext == null || cap == null) return null
    if (total !in 2..cap || index !in 1..total) return null
    return MediaChunk(match.groupValues[1].lowercase(), index, total, ext)
}

/**
 * Byte cap for one chunked transfer of [extension] (photo ~7 MB,
 * video ~14 MB), or null when the extension is not chunkable media.
 * Over-cap photos/videos are compressed/transcoded down to this
 * target before chunking, so they still beat plain-MMS quality;
 * over-cap stickers are refused instead (see [SINGLE_STICKER_MAX_CHUNKS]).
 */
fun mediaChunkCapBytes(extension: String): Long? = when (extension.lowercase()) {
    in VIDEO_EXTENSIONS -> VIDEO_MAX_CHUNKS.toLong() * STICKER_PACK_CHUNK_BYTES
    in PHOTO_EXTENSIONS -> PHOTO_MAX_CHUNKS.toLong() * STICKER_PACK_CHUNK_BYTES
    else -> null
}

/** True when [sizeBytes] chunks as-is under [extension]'s cap. */
fun fitsMediaChunkCap(sizeBytes: Long, extension: String): Boolean {
    val cap = mediaChunkCapBytes(extension) ?: return false
    return sizeBytes in 1..cap
}

/** Splits HD media bytes, or null when over the kind's chunk cap. */
fun splitMediaChunks(bytes: ByteArray, extension: String): List<ByteArray>? {
    if (bytes.isEmpty()) return null
    val cap = when (extension.lowercase()) {
        in VIDEO_EXTENSIONS -> VIDEO_MAX_CHUNKS
        in PHOTO_EXTENSIONS -> PHOTO_MAX_CHUNKS
        else -> return null
    }
    val total = (bytes.size + STICKER_PACK_CHUNK_BYTES - 1) / STICKER_PACK_CHUNK_BYTES
    if (total > cap) return null
    return (0 until total).map { part ->
        val from = part * STICKER_PACK_CHUNK_BYTES
        bytes.copyOfRange(from, minOf(from + STICKER_PACK_CHUNK_BYTES, bytes.size))
    }
}

/** True when [fileName] is any chunk wire name (pack, single sticker, HD media). */
fun isChunkWireName(fileName: String?): Boolean =
    parseMediaChunk(fileName) != null ||
        parseStickerPackChunk(fileName) != null ||
        parseSingleStickerChunk(fileName) != null

fun parseStickerPackChunk(fileName: String?): StickerPackChunk? {
    val match = fileName?.let { CHUNK_NAME.matchEntire(it.trim()) } ?: return null
    val index = match.groupValues[2].toIntOrNull() ?: return null
    val total = match.groupValues[3].toIntOrNull() ?: return null
    val inRange = total in 1..STICKER_PACK_MAX_CHUNKS && index in 1..total
    return if (inRange) StickerPackChunk(match.groupValues[1].lowercase(), index, total) else null
}

/** Splits [zipBytes] into chunk payloads, or null when the transfer would be too large. */
fun splitStickerPackZip(zipBytes: ByteArray): List<ByteArray>? {
    if (zipBytes.isEmpty()) return null
    val total = (zipBytes.size + STICKER_PACK_CHUNK_BYTES - 1) / STICKER_PACK_CHUNK_BYTES
    if (total > STICKER_PACK_MAX_CHUNKS) return null
    return (0 until total).map { part ->
        val from = part * STICKER_PACK_CHUNK_BYTES
        val to = minOf(from + STICKER_PACK_CHUNK_BYTES, zipBytes.size)
        zipBytes.copyOfRange(from, to)
    }
}

/** One received attachment, reduced to what offer detection needs. */
data class StickerPackOfferAttachment(
    val attachmentId: Long,
    val fileName: String?,
)

/** One received message, reduced to what offer detection needs. */
data class StickerPackOfferMessage(
    val messageId: Long,
    val incoming: Boolean,
    val body: String,
    val attachments: List<StickerPackOfferAttachment>,
    /** The sender's address — transfers group per sender, so two
     * group members sending packs at once never merge. */
    val address: String = "",
)

/** A complete pack offer found in a thread, ready to prompt for install. */
sealed interface StickerPackOffer {
    /** Stable id for dismissal bookkeeping. */
    val offerId: String

    /** A Signal pack link in a message body. */
    data class SignalLink(
        val messageId: Long,
        val link: PackLink.Signal,
    ) : StickerPackOffer {
        override val offerId: String get() = "signal:${link.packId}"
    }

    /** Every chunk of a custom pack file has arrived. */
    data class PackFile(
        val transferId: String,
        /** Attachment ids in chunk order, for reassembly. */
        val attachmentIds: List<Long>,
    ) : StickerPackOffer {
        override val offerId: String get() = "file:$transferId"
    }
}

/** One present chunk of a pack transfer, with its carrying message. */
data class StickerPackTransferPart(
    /** 1-based position in the zip. */
    val index: Int,
    val messageId: Long,
    val attachmentId: Long,
)

/**
 * Every chunk of one pack-file transfer found in a thread, for
 * the thread bubble: the chunk messages collapse into ONE pack
 * bubble (the leader renders it, the rest render nothing), the
 * pack's own title comes from the zip manifest inside chunk 1,
 * and an incoming complete transfer offers the install in the
 * bubble itself — never a hash-named file row per chunk.
 */
data class StickerPackTransfer(
    val transferId: String,
    val incoming: Boolean,
    /** Chunks the sender split the zip into. */
    val total: Int,
    /** The chunks present, in chunk order (a re-sent chunk's
     * latest copy wins its slot). */
    val parts: List<StickerPackTransferPart>,
    /** The first chunk message chronologically — the transfer's
     * identity: caption and reaction ride it. */
    val leaderMessageId: Long,
    /** The last chunk message chronologically — its time/status
     * rides the pack bubble. */
    val lastMessageId: Long,
    /**
     * The chunk row the one bubble renders at. Incoming: the
     * LAST chunk — the image only exists for the receiver once
     * it completes, and its notification/preview date is the
     * completion, so the bubble sits at the bottom where the
     * receiver expects it. Anchoring at the first chunk made
     * the bubble jump a few messages earlier once paging
     * loaded the transfer's early chunks (Kristin 2026-12-06,
     * Kozo HD image: bottom on entry, gone from the bottom
     * after scrolling up). Outgoing: the FIRST chunk — send
     * initiation, so grouped images stay above a text sent
     * while their chunks were still dispatching.
     */
    val anchorMessageId: Long = leaderMessageId,
    /** Non-null for a chunked single sticker: its extension. */
    val singleStickerExtension: String? = null,
    /** Non-null for chunked HD media: its extension. */
    val mediaExtension: String? = null,
) {
    /** Every chunk has arrived — the zip can be reassembled. */
    val complete: Boolean
        get() = parts.size == total && parts.map { it.index } == (1..total).toList()
}

/**
 * All pack-file transfers in [messages] (oldest first), both
 * directions — the sender's thread collapses its chunk messages
 * into the same friendly bubble the recipient sees, minus the
 * install button. Grouped per transfer + direction + sender, so
 * a pack we sent and the same pack sent back never merge.
 */
fun stickerPackTransfers(messages: List<StickerPackOfferMessage>): List<StickerPackTransfer> {
    class Accumulator(
        val total: Int,
        val leaderMessageId: Long,
        val singleStickerExtension: String?,
        val mediaExtension: String?,
    ) {
        val partsByIndex = mutableMapOf<Int, StickerPackTransferPart>()
        var lastMessageId: Long = leaderMessageId
    }

    // Keyed by (transferId, incoming, sender address).
    val byKey = linkedMapOf<Triple<String, Boolean, String>, Accumulator>()
    for (message in messages) {
        for (attachment in message.attachments) {
            val packChunk = parseStickerPackChunk(attachment.fileName)
            val singleChunk = if (packChunk == null) {
                parseSingleStickerChunk(attachment.fileName)
            } else {
                null
            }
            val mediaChunk = if (packChunk == null && singleChunk == null) {
                parseMediaChunk(attachment.fileName)
            } else {
                null
            }
            val transferId = packChunk?.transferId ?: singleChunk?.transferId
                ?: mediaChunk?.transferId ?: continue
            val index = packChunk?.index ?: singleChunk?.index ?: mediaChunk!!.index
            val total = packChunk?.total ?: singleChunk?.total ?: mediaChunk!!.total
            // Kind rides in the key: a pack, a single sticker and HD
            // media sharing a transfer id never merge.
            val kindSuffix = singleChunk?.extension?.let { ":s:$it" }
                ?: mediaChunk?.extension?.let { ":m:$it" } ?: ""
            val key = Triple(transferId + kindSuffix, message.incoming, message.address)
            val acc = byKey.getOrPut(key) {
                Accumulator(total, message.messageId, singleChunk?.extension, mediaChunk?.extension)
            }
            acc.partsByIndex[index] = StickerPackTransferPart(
                index = index,
                messageId = message.messageId,
                attachmentId = attachment.attachmentId,
            )
            acc.lastMessageId = message.messageId
        }
    }
    return byKey.map { (key, acc) ->
        StickerPackTransfer(
            transferId = key.first.substringBefore(':'),
            incoming = key.second,
            total = acc.total,
            parts = acc.partsByIndex.values.sortedBy { it.index },
            leaderMessageId = acc.leaderMessageId,
            lastMessageId = acc.lastMessageId,
            anchorMessageId = if (key.second) {
                acc.lastMessageId
            } else {
                acc.leaderMessageId
            },
            singleStickerExtension = acc.singleStickerExtension,
            mediaExtension = acc.mediaExtension,
        )
    }
}

/**
 * The latest complete incoming pack offer in [messages] (oldest
 * first), or null. Outgoing messages never offer (we sent those),
 * and an incomplete chunk set offers nothing until its last part
 * lands. A later offer wins over an earlier one.
 */
fun latestStickerPackOffer(messages: List<StickerPackOfferMessage>): StickerPackOffer? {
    var latest: StickerPackOffer? = null
    val chunksByTransfer = mutableMapOf<String, MutableMap<Int, Long>>()
    val totalsByTransfer = mutableMapOf<String, Int>()
    for (message in messages) {
        if (!message.incoming) continue
        findSignalPackLink(message.body)?.let { link ->
            latest = StickerPackOffer.SignalLink(message.messageId, link)
        }
        for (attachment in message.attachments) {
            val chunk = parseStickerPackChunk(attachment.fileName) ?: continue
            totalsByTransfer[chunk.transferId] = chunk.total
            val parts = chunksByTransfer.getOrPut(chunk.transferId) { mutableMapOf() }
            parts[chunk.index] = attachment.attachmentId
            if (parts.size == chunk.total) {
                latest = StickerPackOffer.PackFile(
                    transferId = chunk.transferId,
                    attachmentIds = (1..chunk.total).map { parts.getValue(it) },
                )
            }
        }
    }
    return latest
}

/**
 * True when [fileName]/[mimeType] identify a single sticker send:
 * the `sticker-` send-name prefix every sticker path stages under
 * (built-in, custom pack, desktop upload) or the Telegram type.
 * An ordinary (non-chunked) encrypted sticker's stored part is an
 * octet-stream `relay-media-*.bin`; its identity lives in the
 * media key's original name, so label sites must ask here with
 * that name instead of reading the part as a generic attachment.
 */
fun isStickerSend(fileName: String?, mimeType: String? = null): Boolean =
    fileName?.startsWith("sticker-", ignoreCase = true) == true ||
        fileName?.endsWith(".tgs", ignoreCase = true) == true ||
        mimeType.equals("application/x-tgsticker", ignoreCase = true)

/**
 * The GIF preview/notification label, or null when not a GIF:
 * icon + "GIF", never the long file name (Kristin 2026-12-05).
 * The list rows swap the emoji for the real GIF glyph, like
 * the sticker label's tag.
 */
fun gifPreviewLabel(fileName: String?, mimeType: String? = null): String? =
    if (
        mimeType.equals("image/gif", ignoreCase = true) ||
        fileName?.endsWith(".gif", ignoreCase = true) == true
    ) {
        "🖼️ GIF"
    } else {
        null
    }

/** The sticker preview/notification label, or null when not a sticker. */
fun stickerPreviewLabel(fileName: String?, mimeType: String? = null): String? =
    when {
        parseStickerPackChunk(fileName) != null -> "\uD83C\uDFF7\uFE0F Sticker pack"
        parseSingleStickerChunk(fileName) != null || isStickerSend(fileName, mimeType) ->
            "\uD83C\uDFF7\uFE0F Sticker"
        else -> null
    }

/**
 * Any chunked transfer (HD media, single sticker, sticker pack)
 * reduced to what notification gating needs: which transfer, which
 * part, how many parts, and the label the ONE completion
 * notification carries — a video/photo/sticker icon, never the
 * generic paperclip a chunk's octet-stream part would otherwise
 * read as. [kindKey] separates kinds sharing a transfer id, like
 * [stickerPackTransfers] does.
 */
data class ChunkTransferRef(
    val transferId: String,
    val index: Int,
    val total: Int,
    val kindKey: String,
    val label: String,
)

/** Parses any chunk wire name, or null when [fileName] is not a chunk. */
fun parseChunkTransfer(fileName: String?): ChunkTransferRef? {
    parseMediaChunk(fileName)?.let { chunk ->
        return ChunkTransferRef(
            transferId = chunk.transferId,
            index = chunk.index,
            total = chunk.total,
            kindKey = "m:${chunk.extension}",
            label = if (chunk.isVideo) "🎞️ Video" else "🖼️ Photo",
        )
    }
    parseSingleStickerChunk(fileName)?.let { chunk ->
        return ChunkTransferRef(
            transferId = chunk.transferId,
            index = chunk.index,
            total = chunk.total,
            kindKey = "s:${chunk.extension}",
            label = "🏷️ Sticker",
        )
    }
    parseStickerPackChunk(fileName)?.let { chunk ->
        return ChunkTransferRef(
            transferId = chunk.transferId,
            index = chunk.index,
            total = chunk.total,
            kindKey = "pack",
            label = "🏷️ Sticker pack",
        )
    }
    return null
}
