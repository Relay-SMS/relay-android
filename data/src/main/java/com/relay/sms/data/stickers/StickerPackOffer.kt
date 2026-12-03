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
    /** The first chunk message chronologically — it renders the
     * one pack bubble. */
    val leaderMessageId: Long,
    /** The last chunk message chronologically — its time/status
     * rides the pack bubble. */
    val lastMessageId: Long,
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
    class Accumulator(val total: Int, val leaderMessageId: Long) {
        val partsByIndex = mutableMapOf<Int, StickerPackTransferPart>()
        var lastMessageId: Long = leaderMessageId
    }

    // Keyed by (transferId, incoming, sender address).
    val byKey = linkedMapOf<Triple<String, Boolean, String>, Accumulator>()
    for (message in messages) {
        for (attachment in message.attachments) {
            val chunk = parseStickerPackChunk(attachment.fileName) ?: continue
            val key = Triple(chunk.transferId, message.incoming, message.address)
            val acc = byKey.getOrPut(key) { Accumulator(chunk.total, message.messageId) }
            acc.partsByIndex[chunk.index] = StickerPackTransferPart(
                index = chunk.index,
                messageId = message.messageId,
                attachmentId = attachment.attachmentId,
            )
            acc.lastMessageId = message.messageId
        }
    }
    return byKey.map { (key, acc) ->
        StickerPackTransfer(
            transferId = key.first,
            incoming = key.second,
            total = acc.total,
            parts = acc.partsByIndex.values.sortedBy { it.index },
            leaderMessageId = acc.leaderMessageId,
            lastMessageId = acc.lastMessageId,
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
