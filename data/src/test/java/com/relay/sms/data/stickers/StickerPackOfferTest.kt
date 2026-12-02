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

    private fun message(
        id: Long,
        incoming: Boolean = true,
        body: String = "",
        attachments: List<Pair<Long, String>> = emptyList(),
    ): StickerPackOfferMessage = StickerPackOfferMessage(
        messageId = id,
        incoming = incoming,
        body = body,
        attachments = attachments.map { (attachmentId, name) ->
            StickerPackOfferAttachment(attachmentId, name)
        },
    )
}
