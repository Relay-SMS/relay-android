/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.crypto.AeadCipher
import org.junit.jupiter.api.Test

/**
 * Compact binary packet tests (flags2 bit 3): sender-key
 * distribution, leave/rejoin, chunk request/cancel, and the
 * media-key v5 (raw caption/thumbnail) + v6 (binary transfer
 * envelope) forms. Each form round-trips, still accepts its
 * legacy JSON twin, refuses malformed input, and — the point
 * of the exercise — costs fewer SMS segments than the JSON
 * form it replaces.
 *
 * Segment model: one RLY1 fragment carries 142 base64
 * chars (105 payload bytes); a steady-state (normal) Olm
 * message adds ~47 bytes plus the 3-byte payload header,
 * and Olm AES-CBC PKCS7 padding rounds the plaintext up
 * to the next 16-byte block (Kristin 2026-12-26: the
 * 53-byte v7 slim envelope padded to 64 and still cost
 * 2 segments, 160+28 chars). Plaintext must be <= 47
 * bytes to fit one fragment.
 */
class CompactBinaryPacketsTest {

    private companion object {
        const val FRAGMENT_CHUNK_CHARS = 142
        const val OLM_OVERHEAD_BYTES = 50
        const val AT = 1_700_000_000_000L
        val MEMBERS = listOf("2158423232", "6108423232", "8568423232")

        fun segments(plaintextBytes: Int): Int {
            val padded = (plaintextBytes / 16 + 1) * 16
            val payloadBytes = padded + OLM_OVERHEAD_BYTES
            val base64Chars = (payloadBytes + 2) / 3 * 4
            return (base64Chars + FRAGMENT_CHUNK_CHARS - 1) / FRAGMENT_CHUNK_CHARS
        }

        fun segments(text: String): Int = segments(text.toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun `binary sender-key distribution round-trips in two segments`() {
        val distribution = E2eGroupSenderKeyMessage.SenderKeyDistribution(
            groupId = E2eGroupWireFormat.deriveGroupIdHex(MEMBERS),
            keyId = "0123456789abcdef",
            key = ByteArray(32) { it.toByte() },
            members = MEMBERS,
            generation = 1,
        )
        val binary = E2eGroupSenderKeyMessage.encodeDistributionBinary(distribution)
        val legacy = E2eGroupSenderKeyMessage.encodeDistribution(distribution)

        assertThat(binary).isNotNull()
        val decoded = E2eGroupSenderKeyMessage.decodeDistributionBytes(binary!!)
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.groupId).isEqualTo(distribution.groupId)
        assertThat(decoded.keyId).isEqualTo(distribution.keyId)
        assertThat(decoded.key).isEqualTo(distribution.key)
        assertThat(decoded.members).isEqualTo(MEMBERS)
        assertThat(decoded.generation).isEqualTo(1)

        // ~187 JSON bytes (3 segments per member) become ~61.
        assertThat(segments(legacy)).isEqualTo(3)
        assertThat(segments(binary.size)).isEqualTo(2)

        // Legacy JSON still decodes; a non-packable member
        // keeps the sender on the JSON form.
        val decodedLegacy = E2eGroupSenderKeyMessage.decodeDistributionBytes(
            legacy.toByteArray(Charsets.UTF_8),
        )
        assertThat(decodedLegacy!!.groupId).isEqualTo(distribution.groupId)
        val unpackable = E2eGroupSenderKeyMessage.SenderKeyDistribution(
            groupId = E2eGroupWireFormat.deriveGroupIdHex(
                listOf("2158423232", "6108423232", "BANK-ALERT"),
            ),
            keyId = "0123456789abcdef",
            key = ByteArray(32),
            members = listOf("2158423232", "6108423232", "BANK-ALERT"),
            generation = 1,
        )
        assertThat(
            E2eGroupSenderKeyMessage.encodeDistributionBinary(unpackable),
        ).isNull()
        assertThat(
            E2eGroupSenderKeyMessage.decodeDistributionBytes(binary.copyOf(20)),
        ).isNull()
    }

    @Test
    fun `binary group key request round-trips`() {
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(MEMBERS)
        val binary = E2eGroupSenderKeyMessage.encodeKeyRequestBinary(groupId)
        assertThat(binary).isNotNull()
        assertThat(binary).hasLength(17)
        assertThat(E2eGroupSenderKeyMessage.decodeKeyRequestBytes(binary!!))
            .isEqualTo(groupId)
        val legacy = E2eGroupSenderKeyMessage.encodeKeyRequest(groupId)
        assertThat(
            E2eGroupSenderKeyMessage.decodeKeyRequestBytes(
                legacy.toByteArray(Charsets.UTF_8),
            ),
        ).isEqualTo(groupId)
    }

    @Test
    fun `binary leave and rejoin fit one segment`() {
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(MEMBERS)
        val leave = E2eGroupLeaveMessage.Leave(groupId, MEMBERS, AT)
        val binaryLeave = E2eGroupLeaveMessage.encodeBinary(leave)
        assertThat(binaryLeave).isNotNull()
        val decodedLeave = E2eGroupLeaveMessage.decodeBytes(binaryLeave!!)
        assertThat(decodedLeave!!.groupId).isEqualTo(groupId)
        assertThat(decodedLeave.members).isEqualTo(MEMBERS)
        assertThat(decodedLeave.leftAt).isEqualTo(AT)
        assertThat(segments(E2eGroupLeaveMessage.encode(leave))).isEqualTo(2)
        assertThat(segments(binaryLeave.size)).isEqualTo(1)

        val rejoin = E2eGroupLeaveMessage.Rejoin(groupId, MEMBERS, MEMBERS[1], AT + 1000)
        val binaryRejoin = E2eGroupLeaveMessage.encodeRejoinBinary(rejoin)
        assertThat(binaryRejoin).isNotNull()
        val decodedRejoin = E2eGroupLeaveMessage.decodeRejoinBytes(binaryRejoin!!)
        assertThat(decodedRejoin!!.leaver).isEqualTo(MEMBERS[1])
        assertThat(decodedRejoin.rejoinedAt).isEqualTo(AT + 1000)
        assertThat(segments(E2eGroupLeaveMessage.encodeRejoin(rejoin))).isEqualTo(2)
        assertThat(segments(binaryRejoin.size)).isEqualTo(1)

        // Legacy JSON still decodes through the byte entry points.
        assertThat(
            E2eGroupLeaveMessage.decodeBytes(
                E2eGroupLeaveMessage.encode(leave).toByteArray(Charsets.UTF_8),
            )!!.leftAt,
        ).isEqualTo(AT)
        // A leave notice is not a rejoin notice.
        assertThat(E2eGroupLeaveMessage.decodeRejoinBytes(binaryLeave)).isNull()
    }

    @Test
    fun `binary chunk request and cancel fit one segment`() {
        val request = E2eChunkRequestMessage.Request(
            tid = "0123456789abcdef",
            kind = E2eChunkRequestMessage.KIND_MEDIA,
            ext = "mp4",
            total = 20,
            missing = listOf(3, 17),
            key = false,
        )
        val binary = E2eChunkRequestMessage.encodeBinary(request)
        val decoded = E2eChunkRequestMessage.decodeBytes(binary)
        assertThat(decoded).isEqualTo(request)
        assertThat(segments(E2eChunkRequestMessage.encode(request))).isEqualTo(2)
        assertThat(segments(binary.size)).isEqualTo(1)

        // Every chunk missing from a maximal transfer: the
        // bitmap keeps even that to one segment.
        val maximal = request.copy(total = 64, missing = (1..64).toList(), key = true)
        val binaryMaximal = E2eChunkRequestMessage.encodeBinary(maximal)
        assertThat(E2eChunkRequestMessage.decodeBytes(binaryMaximal)).isEqualTo(maximal)
        assertThat(segments(binaryMaximal.size)).isEqualTo(1)

        val cancel = E2eChunkCancelMessage.Cancel(
            tid = "0123456789abcdef",
            kind = E2eChunkRequestMessage.KIND_STICKER,
            ext = "zip",
            total = 12,
        )
        val binaryCancel = E2eChunkCancelMessage.encodeBinary(cancel)
        assertThat(E2eChunkCancelMessage.decodeBytes(binaryCancel)).isEqualTo(cancel)
        assertThat(segments(binaryCancel.size)).isEqualTo(1)

        // Legacy JSON still decodes; cross-form confusion refuses.
        assertThat(
            E2eChunkRequestMessage.decodeBytes(
                E2eChunkRequestMessage.encode(request).toByteArray(Charsets.UTF_8),
            ),
        ).isEqualTo(request)
        assertThat(E2eChunkCancelMessage.decodeBytes(binary)).isNull()
        assertThat(E2eChunkRequestMessage.decodeBytes(binaryCancel)).isNull()
    }

    @Test
    fun `media key v5 carries caption and thumbnail raw`() {
        val cipher = AeadCipher()
        val key = ByteArray(32) { (it * 7).toByte() }
        val id = E2eMediaKeyMessage.derivedFileIdFromKey(key)
        val caption = E2eMediaKeyMessage.encryptCaption(cipher, key, id, "look at this!")
        val thumbJpeg = ByteArray(1024) { (it % 251).toByte() }
        val thumb = E2eMediaKeyMessage.encryptThumb(cipher, key, id, thumbJpeg)
        assertThat(caption).isNotNull()
        assertThat(thumb).isNotNull()
        val mediaKey = E2eMediaKeyMessage.MediaKey(
            id = id,
            key = key,
            mime = "image/jpeg",
            sizeBytes = 123_456,
            sha256Hex = E2eMediaKeyMessage.TRANSFER_SHA256,
            fileName = "photo.jpg",
            captionB64 = caption,
            thumbB64 = thumb,
            messageId = "123e4567-e89b-12d3-a456-426614174000",
        )

        val binary = E2eMediaKeyMessage.encodeBinary(mediaKey)
        assertThat(binary).isNotNull()
        assertThat(binary!![0].toInt()).isEqualTo(
            E2eMediaKeyMessage.BINARY_CAPTION_FORMAT_VERSION,
        )
        val decoded = E2eMediaKeyMessage.decodeBinary(binary)
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.id).isEqualTo(id)
        assertThat(decoded.messageId).isEqualTo(mediaKey.messageId)
        assertThat(E2eMediaKeyMessage.decryptCaption(cipher, decoded))
            .isEqualTo("look at this!")
        assertThat(E2eMediaKeyMessage.decryptThumb(cipher, decoded))
            .isEqualTo(thumbJpeg)

        // Raw envelopes instead of base64-in-JSON: the 1 KB
        // thumbnail + caption key drops several segments.
        val legacy = E2eMediaKeyMessage.encodeCompact(mediaKey)
        assertThat(segments(binary.size)).isLessThan(segments(legacy))
        assertThat(segments(binary.size)).isEqualTo(12)
    }

    @Test
    fun `binary transfer envelope round-trips in two segments`() {
        val cipher = AeadCipher()
        val master = ByteArray(32) { (it * 3).toByte() }
        val leaderId = "0123456789abcdef"
        val leaderKey = ByteArray(32) { 9 }
        val caption = E2eMediaKeyMessage.encryptCaption(
            cipher,
            leaderKey,
            leaderId,
            "the whole trip",
        )
        val transfer = E2eMediaKeyMessage.TransferKey(
            transferId = "media:0123456789abcdef",
            master = master,
            total = 20,
            mime = "video/mp4",
            leaderName = "relay-media-0123456789abcdef-1-of-20.mp4.part",
            chunkBytes = 380_000,
            totalSizeBytes = 7_000_000,
            captionB64 = caption,
            messageId = "123e4567-e89b-12d3-a456-426614174000",
        )
        val binary = E2eMediaKeyMessage.encodeTransferBinary(transfer)
        assertThat(binary).isNotNull()
        val decoded = E2eMediaKeyMessage.decodeTransferBinary(binary!!)
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.transferId).isEqualTo(transfer.transferId)
        assertThat(decoded.master).isEqualTo(master)
        assertThat(decoded.total).isEqualTo(20)
        assertThat(decoded.mime).isEqualTo("video/mp4")
        assertThat(decoded.leaderName).isEqualTo(transfer.leaderName)
        assertThat(decoded.chunkBytes).isEqualTo(380_000)
        assertThat(decoded.totalSizeBytes).isEqualTo(7_000_000)
        assertThat(decoded.captionB64).isEqualTo(caption)
        assertThat(decoded.messageId).isEqualTo(transfer.messageId)

        // Without a caption the JSON envelope is ~221 bytes
        // (3 segments); binary is two.
        val bare = transfer.copyWith(caption = null, thumb = null)
        val binaryBare = E2eMediaKeyMessage.encodeTransferBinary(bare)!!
        assertThat(segments(E2eMediaKeyMessage.encodeTransfer(bare))).isEqualTo(3)
        assertThat(segments(binaryBare.size)).isEqualTo(2)

        // Malformed binary refuses; expansion still works.
        assertThat(
            E2eMediaKeyMessage.decodeTransferBinary(binary.copyOf(10)),
        ).isNull()
        assertThat(E2eMediaKeyMessage.expandTransfer(decoded)).hasSize(20)
    }

    @Test
    fun `slim transfer envelope fits one segment for an HD photo`() {
        // Kristin 2026-12-26: HD photo, 2 MMS, media key still
        // 2 SMS segments with compact binary declared — the v6
        // envelope spells out the 32-hex transfer id, the
        // 60-char leader name embedding it, and the 16-byte
        // message UUID. V7 derives all three.
        val tid = "0123456789abcdef0123456789abcdef"
        val transfer = E2eMediaKeyMessage.TransferKey(
            transferId = "media:$tid",
            master = ByteArray(16) { (it * 5).toByte() },
            total = 2,
            mime = "image/jpeg",
            leaderName = "relay-media-$tid-1-of-2.jpg.part",
            chunkBytes = 220 * 1024,
            totalSizeBytes = 460_000,
            messageId = java.util.UUID.nameUUIDFromBytes(
                "relay-media-delete:$tid".toByteArray(Charsets.UTF_8),
            ).toString(),
        )
        val slim = E2eMediaKeyMessage.encodeTransferSlim(transfer)
        assertThat(slim).isNotNull()
        assertThat(slim!!.size).isEqualTo(37)
        assertThat(segments(slim.size)).isEqualTo(1)
        // The v7 form (53 bytes, 32-byte master) padded to
        // a 64-byte ciphertext and cost 2 segments on
        // Kristin's phone (160+28 chars); it still decodes.
        val v7 = byteArrayOf(7) + ByteArray(32) { it.toByte() } +
            slim.copyOfRange(17, slim.size)
        assertThat(v7.size).isEqualTo(53)
        assertThat(segments(v7.size)).isEqualTo(2)
        val decodedV7 = E2eMediaKeyMessage.decodeTransferBinary(v7)
        assertThat(decodedV7).isNotNull()
        assertThat(decodedV7!!.master.size).isEqualTo(32)
        // A 32-byte master cannot ride v8 slim, and a
        // 16-byte master cannot ride v6 binary.
        val fullMaster = E2eMediaKeyMessage.TransferKey(
            transferId = transfer.transferId,
            master = ByteArray(32),
            total = 2,
            mime = "image/jpeg",
            leaderName = transfer.leaderName,
            chunkBytes = 220 * 1024,
        )
        assertThat(E2eMediaKeyMessage.encodeTransferSlim(fullMaster)).isNull()
        assertThat(E2eMediaKeyMessage.encodeTransferBinary(transfer)).isNull()
        assertThat(
            segments(E2eMediaKeyMessage.encodeTransferBinary(fullMaster)!!.size),
        ).isEqualTo(2)

        val decoded = E2eMediaKeyMessage.decodeTransferBinary(slim)
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.transferId).isEqualTo(transfer.transferId)
        assertThat(decoded.master).isEqualTo(transfer.master)
        assertThat(decoded.total).isEqualTo(2)
        assertThat(decoded.mime).isEqualTo("image/jpeg")
        assertThat(decoded.leaderName).isEqualTo(transfer.leaderName)
        assertThat(decoded.chunkBytes).isEqualTo(220 * 1024)
        assertThat(decoded.messageId).isEqualTo(transfer.messageId)
        assertThat(E2eMediaKeyMessage.expandTransfer(decoded)).hasSize(2)

        // A caption cannot ride slim: null, sender falls back
        // to v6 (which carries the raw caption envelope).
        val captioned = transfer.copyWith(caption = "aGVsbG8=", thumb = null)
        assertThat(E2eMediaKeyMessage.encodeTransferSlim(captioned)).isNull()
        // A non-canonical leader name cannot be derived: null.
        val renamed = E2eMediaKeyMessage.TransferKey(
            transferId = transfer.transferId,
            master = transfer.master,
            total = 2,
            mime = "image/jpeg",
            leaderName = "holiday-$tid-1-of-2.jpg.part",
            chunkBytes = 220 * 1024,
        )
        assertThat(E2eMediaKeyMessage.encodeTransferSlim(renamed)).isNull()
        // Malformed slim refuses.
        assertThat(E2eMediaKeyMessage.decodeTransferSlim(slim.copyOf(36))).isNull()
    }
}
