/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Pack sending / receiving protocol: chunk naming, splitting, and
 * recognising a complete incoming offer (Signal link or pack file).
 */
class StickerPackOfferTest {

    private val transfer = "0123456789abcdef0123456789abcdef"

    @Test
    fun `chunk names round-trip`() {
        val name = stickerPackChunkFileName(transfer, 2, 5)
        assertThat(parseStickerPackChunk(name))
            .isEqualTo(StickerPackChunk(transfer, 2, 5))
        assertThat(parseStickerPackChunk("photo.jpg")).isNull()
        assertThat(parseStickerPackChunk(stickerPackChunkFileName(transfer, 6, 5))).isNull()
    }

    @Test
    fun `a small pack file is one chunk and a large one splits under the cap`() {
        assertThat(splitStickerPackZip(ByteArray(1000))).hasSize(1)
        val chunks = splitStickerPackZip(ByteArray(STICKER_PACK_CHUNK_BYTES * 2 + 1))!!
        assertThat(chunks).hasSize(3)
        assertThat(chunks.all { it.size <= STICKER_PACK_CHUNK_BYTES }).isTrue()
        assertThat(splitStickerPackZip(ByteArray(0))).isNull()
    }

    @Test
    fun `an absurdly large pack file is refused`() {
        val huge = ByteArray(STICKER_PACK_CHUNK_BYTES * (STICKER_PACK_MAX_CHUNKS + 1))
        assertThat(splitStickerPackZip(huge)).isNull()
    }

    @Test
    fun `single sticker chunk names round-trip and stay distinct from pack chunks`() {
        val name = singleStickerChunkFileName(transfer, 2, 3, "webp")
        assertThat(parseSingleStickerChunk(name))
            .isEqualTo(SingleStickerChunk(transfer, 2, 3, "webp"))
        assertThat(parseStickerPackChunk(name)).isNull()
        assertThat(parseSingleStickerChunk(stickerPackChunkFileName(transfer, 1, 2))).isNull()
        // A one-chunk "transfer" is not a chunked sticker.
        assertThat(parseSingleStickerChunk(singleStickerChunkFileName(transfer, 1, 1, "png")))
            .isNull()
    }

    @Test
    fun `a large sticker splits under the cap and an absurd one is refused`() {
        val chunks = splitSingleSticker(ByteArray(STICKER_PACK_CHUNK_BYTES * 2 + 1))!!
        assertThat(chunks).hasSize(3)
        assertThat(chunks.all { it.size <= STICKER_PACK_CHUNK_BYTES }).isTrue()
        assertThat(
            splitSingleSticker(ByteArray(STICKER_PACK_CHUNK_BYTES * (SINGLE_STICKER_MAX_CHUNKS + 1))),
        ).isNull()
    }

    @Test
    fun `single sticker chunks group into one transfer with its extension`() {
        val messages = listOf(
            message(1, attachments = listOf(11L to singleStickerChunkFileName(transfer, 2, 2, "tgs"))),
            message(2, attachments = listOf(10L to singleStickerChunkFileName(transfer, 1, 2, "tgs"))),
        )
        val transfers = stickerPackTransfers(
            messages.map {
                StickerPackOfferMessage(
                    messageId = it.messageId,
                    incoming = it.incoming,
                    body = it.body,
                    attachments = it.attachments,
                    address = it.address,
                )
            },
        )
        assertThat(transfers).hasSize(1)
        assertThat(transfers.single().complete).isTrue()
        assertThat(transfers.single().singleStickerExtension).isEqualTo("tgs")
        // A chunked sticker is never a pack install offer.
        assertThat(latestStickerPackOffer(messages)).isNull()
    }

    @Test
    fun `media chunk names round-trip with kind caps`() {
        val name = mediaChunkFileName(transfer, 2, 5, "mp4")
        assertThat(parseMediaChunk(name)).isEqualTo(MediaChunk(transfer, 2, 5, "mp4"))
        assertThat(parseMediaChunk(name)!!.isVideo).isTrue()
        assertThat(parseMediaChunk(mediaChunkFileName(transfer, 1, PHOTO_MAX_CHUNKS + 1, "jpg")))
            .isNull()
        // Legacy receive ceiling: an older build's 32-chunk photo
        // and 64-chunk video still parse and split for re-sends.
        assertThat(parseMediaChunk(mediaChunkFileName(transfer, 1, 32, "jpg"))).isNotNull()
        assertThat(parseMediaChunk(mediaChunkFileName(transfer, 1, 64, "mp4"))).isNotNull()
        assertThat(parseSingleStickerChunk(singleStickerChunkFileName(transfer, 1, 16, "webp")))
            .isNotNull()
        assertThat(parseMediaChunk(mediaChunkFileName(transfer, 1, 2, "exe"))).isNull()
        assertThat(splitMediaChunks(ByteArray(STICKER_PACK_CHUNK_BYTES * 3), "jpg"))
            .hasSize(3)
        assertThat(
            splitMediaChunks(ByteArray(STICKER_PACK_CHUNK_BYTES * (PHOTO_MAX_CHUNKS + 1)), "jpg"),
        ).isNull()
    }

    @Test
    fun `chunk caps are byte targets for compression, unknown kinds have none`() {
        // Send caps kept: photo/GIF 32 chunks (~7 MB), video 64 (~14 MB), sticker 16 (~3.5 MB).
        assertThat(mediaChunkCapBytes("jpg"))
            .isEqualTo(PHOTO_SEND_MAX_CHUNKS.toLong() * STICKER_PACK_CHUNK_BYTES)
        assertThat(mediaChunkCapBytes("gif"))
            .isEqualTo(32L * STICKER_PACK_CHUNK_BYTES)
        assertThat(mediaChunkCapBytes("MP4"))
            .isEqualTo(VIDEO_SEND_MAX_CHUNKS.toLong() * STICKER_PACK_CHUNK_BYTES)
        assertThat(PHOTO_SEND_MAX_CHUNKS).isEqualTo(32)
        assertThat(VIDEO_SEND_MAX_CHUNKS).isEqualTo(64)
        assertThat(SINGLE_STICKER_SEND_MAX_CHUNKS).isEqualTo(16)
        // Large stills target ~500 KB at 1920 px (Kristin's
        // 5560x3712 / 3 MB -> 1920x1282 / ~450 KB reference).
        assertThat(HD_PHOTO_TARGET_BYTES).isEqualTo(500L * 1024)
        assertThat(HD_PHOTO_LADDER_DIMS.toList()).containsExactly(1920, 1600, 1280, 1024)
        assertThat(HD_PHOTO_LADDER_QUALITIES.first()).isEqualTo(85)
        assertThat(mediaChunkCapBytes("exe")).isNull()
        assertThat(fitsMediaChunkCap(mediaChunkCapBytes("jpg")!!, "jpg")).isTrue()
        assertThat(fitsMediaChunkCap(mediaChunkCapBytes("jpg")!! + 1, "jpg")).isFalse()
        assertThat(fitsMediaChunkCap(100, "exe")).isFalse()
    }

    @Test
    fun `hd media fitting the carrier budget sends as one mms, over it chunks`() {
        // Compressed HD photo (~450 KB) inside a factual 600 KiB
        // carrier budget: one MMS, no pieces.
        assertThat(hdMediaFitsSingleMms(450L * 1024, 0L, 600L * 1024)).isTrue()
        // Same photo at the 280 KiB fallback budget: chunked.
        assertThat(hdMediaFitsSingleMms(450L * 1024, 0L, 280L * 1024)).isFalse()
        // Caption counts toward the payload; exact fit passes.
        assertThat(hdMediaFitsSingleMms(590L * 1024, 10L * 1024, 600L * 1024)).isTrue()
        assertThat(hdMediaFitsSingleMms(590L * 1024, 11L * 1024, 600L * 1024)).isFalse()
        assertThat(hdMediaFitsSingleMms(0L, 0L, 600L * 1024)).isFalse()
    }

    @Test
    fun `one media chunk alone already names kind and total for the placeholder`() {
        val messages = listOf(
            message(1, attachments = listOf(10L to mediaChunkFileName(transfer, 1, 40, "mp4"))),
        )
        val transfer = stickerPackTransfers(messages).single()
        assertThat(transfer.mediaExtension).isEqualTo("mp4")
        assertThat(transfer.total).isEqualTo(40)
        assertThat(transfer.parts).hasSize(1)
        assertThat(transfer.complete).isFalse()
    }

    @Test
    fun `media chunks group into one transfer, caption on the leader`() {
        val messages = listOf(
            message(1, body = "hi", attachments = listOf(10L to mediaChunkFileName(transfer, 1, 2, "jpg"))),
            message(2, attachments = listOf(11L to mediaChunkFileName(transfer, 2, 2, "jpg"))),
        )
        val transfer = stickerPackTransfers(messages).single()
        assertThat(transfer.complete).isTrue()
        assertThat(transfer.mediaExtension).isEqualTo("jpg")
        assertThat(latestStickerPackOffer(messages)).isNull()
    }

    @Test
    fun `transfer anchors at first chunk, both directions`() {
        // Kristin 2026-12-07 (Kozo grouped HD photos): anchoring
        // incoming at the last chunk re-dated the bubble to
        // "Today" when completion/repair landed two days after
        // the first chunk arrived. The anchor is the first
        // chunk both directions — the original received date.
        val incoming = listOf(
            message(1, body = "hi", attachments = listOf(10L to mediaChunkFileName(transfer, 1, 3, "jpg"))),
            message(2, attachments = listOf(11L to mediaChunkFileName(transfer, 2, 3, "jpg"))),
            message(3, attachments = listOf(12L to mediaChunkFileName(transfer, 3, 3, "jpg"))),
        )
        val received = stickerPackTransfers(incoming).single()
        assertThat(received.leaderMessageId).isEqualTo(1L)
        assertThat(received.anchorMessageId).isEqualTo(1L)
        assertThat(received.lastMessageId).isEqualTo(3L)

        val outgoing = incoming.map { it.copy(incoming = false) }
        val sent = stickerPackTransfers(outgoing).single()
        assertThat(sent.leaderMessageId).isEqualTo(1L)
        assertThat(sent.anchorMessageId).isEqualTo(1L)
    }

    @Test
    fun `a complete incoming chunk set is an offer, in chunk order`() {
        val messages = listOf(
            message(1, attachments = listOf(11L to stickerPackChunkFileName(transfer, 2, 2))),
            message(2, attachments = listOf(10L to stickerPackChunkFileName(transfer, 1, 2))),
        )
        val offer = latestStickerPackOffer(messages) as StickerPackOffer.PackFile
        assertThat(offer.transferId).isEqualTo(transfer)
        assertThat(offer.attachmentIds).containsExactly(10L, 11L).inOrder()
    }

    @Test
    fun `an incomplete chunk set offers nothing`() {
        val messages = listOf(
            message(1, attachments = listOf(10L to stickerPackChunkFileName(transfer, 1, 2))),
        )
        assertThat(latestStickerPackOffer(messages)).isNull()
    }

    @Test
    fun `outgoing pack chunks never offer — we sent those`() {
        val messages = listOf(
            message(
                1,
                incoming = false,
                attachments = listOf(10L to stickerPackChunkFileName(transfer, 1, 1)),
            ),
        )
        assertThat(latestStickerPackOffer(messages)).isNull()
    }

    @Test
    fun `an incoming Signal link is an offer`() {
        val packId = "b676ec334ee2f771cadff5d095971e8c"
        val packKey = "c957a57000626a2dc3cb69bf0e79c91c6b196b74d4d6ca1cbb830d3ad0ad4e36"
        val messages = listOf(message(1, body = signalPackLink(packId, packKey)))
        val offer = latestStickerPackOffer(messages) as StickerPackOffer.SignalLink
        assertThat(offer.link).isEqualTo(PackLink.Signal(packId, packKey))
    }

    @Test
    fun `an incoming Telegram link is an offer, case kept`() {
        val messages = listOf(
            message(1, body = "Cats\nhttps://t.me/addstickers/Cats_By_Example"),
        )
        val offer = latestStickerPackOffer(messages) as StickerPackOffer.TelegramLink
        assertThat(offer.link).isEqualTo(PackLink.Telegram("Cats_By_Example"))
        assertThat(offer.offerId).isEqualTo("telegram:Cats_By_Example")
        // Outgoing never offers — we sent those.
        assertThat(
            latestStickerPackOffer(
                listOf(message(1, incoming = false, body = telegramPackLink("cats"))),
            ),
        ).isNull()
    }

    @Test
    fun `transfers group chunks for the pack bubble, both directions`() {
        val messages = listOf(
            message(1, attachments = listOf(10L to stickerPackChunkFileName(transfer, 1, 2))),
            message(2, attachments = listOf(11L to stickerPackChunkFileName(transfer, 2, 2))),
            // The same pack sent back is its own transfer.
            message(
                3,
                incoming = false,
                attachments = listOf(12L to stickerPackChunkFileName(transfer, 1, 1)),
            ),
        )
        val transfers = stickerPackTransfers(messages)
        assertThat(transfers).hasSize(2)
        val received = transfers.single { it.incoming }
        assertThat(received.complete).isTrue()
        assertThat(received.leaderMessageId).isEqualTo(1L)
        assertThat(received.lastMessageId).isEqualTo(2L)
        assertThat(received.parts.map { it.attachmentId }).containsExactly(10L, 11L).inOrder()
        assertThat(transfers.single { !it.incoming }.complete).isTrue()
    }

    @Test
    fun `an incomplete transfer still groups, incomplete`() {
        val messages = listOf(
            message(1, attachments = listOf(11L to stickerPackChunkFileName(transfer, 2, 3))),
        )
        val transfer = stickerPackTransfers(messages).single()
        assertThat(transfer.complete).isFalse()
        assertThat(transfer.total).isEqualTo(3)
        assertThat(transfer.leaderMessageId).isEqualTo(1L)
    }

    @Test
    fun `transfers from different senders never merge`() {
        val messages = listOf(
            message(
                1,
                address = "+15550001111",
                attachments = listOf(10L to stickerPackChunkFileName(transfer, 1, 2)),
            ),
            message(
                2,
                address = "+15550002222",
                attachments = listOf(11L to stickerPackChunkFileName(transfer, 2, 2)),
            ),
        )
        val transfers = stickerPackTransfers(messages)
        assertThat(transfers).hasSize(2)
        assertThat(transfers.none { it.complete }).isTrue()
    }

    @Test
    fun `chunk transfer ref labels video photo sticker and pack`() {
        val video = parseChunkTransfer(mediaChunkFileName(transfer, 2, 5, "mp4"))
        assertThat(video?.label).isEqualTo("🎞️ Video")
        assertThat(video?.index).isEqualTo(2)
        assertThat(video?.total).isEqualTo(5)
        assertThat(parseChunkTransfer(mediaChunkFileName(transfer, 1, 2, "jpg"))?.label)
            .isEqualTo("🖼️ Photo")
        assertThat(
            parseChunkTransfer(singleStickerChunkFileName(transfer, 1, 2, "webp"))?.label,
        ).isEqualTo("🏷️ Sticker")
        assertThat(parseChunkTransfer(stickerPackChunkFileName(transfer, 1, 2))?.label)
            .isEqualTo("🏷️ Sticker pack")
        assertThat(parseChunkTransfer("relay-media-0123456789abcdef.bin")).isNull()
        assertThat(parseChunkTransfer("photo.jpg")).isNull()
        assertThat(parseChunkTransfer(null)).isNull()
    }

    @Test
    fun `ordinary sticker send names label as stickers, not attachments`() {
        // Kristin 2026-12-04: an ordinary same-pack sticker
        // previewed/notified as a paperclip while the chunked
        // one showed the sticker icon.
        assertThat(stickerPreviewLabel("sticker-123-512.png", "image/png"))
            .isEqualTo("🏷️ Sticker")
        assertThat(stickerPreviewLabel("sticker-0.webp", "image/webp"))
            .isEqualTo("🏷️ Sticker")
        assertThat(stickerPreviewLabel("sticker-1.tgs", "application/x-tgsticker"))
            .isEqualTo("🏷️ Sticker")
        assertThat(stickerPreviewLabel(null, "application/x-tgsticker"))
            .isEqualTo("🏷️ Sticker")
        assertThat(
            stickerPreviewLabel(singleStickerChunkFileName(transfer, 1, 2, "webp")),
        ).isEqualTo("🏷️ Sticker")
        assertThat(stickerPreviewLabel(stickerPackChunkFileName(transfer, 1, 2)))
            .isEqualTo("🏷️ Sticker pack")
        // The encrypted part name itself carries no identity.
        assertThat(stickerPreviewLabel("relay-media-0123456789abcdef.bin"))
            .isNull()
        assertThat(stickerPreviewLabel("photo.jpg", "image/jpeg")).isNull()
        assertThat(stickerPreviewLabel(null)).isNull()
    }

    private fun message(
        id: Long,
        incoming: Boolean = true,
        body: String = "",
        attachments: List<Pair<Long, String>> = emptyList(),
        address: String = "",
    ): StickerPackOfferMessage = StickerPackOfferMessage(
        messageId = id,
        incoming = incoming,
        body = body,
        attachments = attachments.map { (attachmentId, name) ->
            StickerPackOfferAttachment(attachmentId, name)
        },
        address = address,
    )
}
