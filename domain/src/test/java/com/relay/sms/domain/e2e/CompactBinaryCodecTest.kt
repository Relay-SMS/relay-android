/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.e2e.CompactBinaryCodec.members
import com.relay.sms.domain.e2e.CompactBinaryCodec.phone
import com.relay.sms.domain.reply.E2eReplyEnvelope
import com.relay.sms.domain.reply.ReplyQuote
import org.junit.jupiter.api.Test

/**
 * Compact binary packet tests (flags2 bit 3): the shared
 * primitives, the binary identified/edit/delete and reply
 * envelopes, legacy-form acceptance, strict malformed
 * rejection, and the segment counts that are the point of
 * the whole exercise.
 *
 * Segment model: one RLY1 fragment carries 106 payload
 * bytes; a steady-state (normal) Olm message adds ~47 bytes
 * plus the 3-byte payload header, so a plaintext of at most
 * 56 bytes fits ONE SMS segment. A group envelope adds 24
 * header bytes + 29 AEAD bytes + the 3-byte header.
 */
class CompactBinaryCodecTest {

    private companion object {
        const val ID = "123e4567-e89b-12d3-a456-426614174000"
        const val AT = 1_700_000_000_000L
        const val FRAGMENT_PAYLOAD_BYTES = 106
        const val OLM_OVERHEAD_BYTES = 50
        const val GROUP_OVERHEAD_BYTES = 56

        fun segments(plaintextBytes: Int, overhead: Int = OLM_OVERHEAD_BYTES): Int =
            (plaintextBytes + overhead + FRAGMENT_PAYLOAD_BYTES - 1) /
                FRAGMENT_PAYLOAD_BYTES
    }

    @Test
    fun `packed phone round-trips canonical forms and refuses the rest`() {
        for (address in listOf("6108423232", "+33612345678", "+442071234567", "1234567")) {
            val packed = CompactBinaryCodec.packPhone(address)
            assertThat(packed).isNotNull()
            val reader = CompactBinaryCodec.Reader(packed!!)
            assertThat(reader.phone()).isEqualTo(address)
            assertThat(reader.exhausted()).isTrue()
        }
        // 10 digits pack to 6 bytes (header + 5 BCD bytes).
        assertThat(CompactBinaryCodec.packPhone("6108423232")).hasLength(6)
        // Non-canonical addresses never pack: the caller falls
        // back to the legacy JSON form for the whole packet.
        for (address in listOf("BANK-ALERT", "user@example.com", "12345", "+1 610 842 3232", "")) {
            assertThat(CompactBinaryCodec.packPhone(address)).isNull()
        }
        assertThat(
            CompactBinaryCodec.packMembers(listOf("6108423232", "BANK-ALERT")),
        ).isNull()
    }

    @Test
    fun `member list round-trips and malformed lists are refused`() {
        val members = listOf("6108423232", "2158423232", "+33612345678")
        val packed = CompactBinaryCodec.packMembers(members)!!
        val reader = CompactBinaryCodec.Reader(packed)
        assertThat(reader.members(256)).isEqualTo(members)
        assertThat(reader.exhausted()).isTrue()

        val truncated = packed.copyOf(packed.size - 1)
        assertThat(CompactBinaryCodec.Reader(truncated).members(256)).isNull()
        // A digit nibble above 9 is malformed, not a digit.
        val badNibble = byteArrayOf(0x07, 0x1A, 0x23, 0x45, 0x60)
        assertThat(CompactBinaryCodec.Reader(badNibble).phone()).isNull()
    }

    @Test
    fun `binary identified text round-trips and fits one segment`() {
        val binary = E2eMessageMutationCodec.encodeIdentifiedBinary(ID, 0, AT, "hi")
        val legacy = E2eMessageMutationCodec.encodeIdentified(ID, 0, AT, "hi")

        val decoded = E2eMessageMutationCodec.decodeIdentifiedBytes(binary)
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.id).isEqualTo(ID)
        assertThat(decoded.rev).isEqualTo(0)
        assertThat(decoded.at).isEqualTo(AT)
        assertThat(decoded.body).isEqualTo("hi")

        // 25 bytes of overhead instead of the JSON envelope's
        // ~88: two segments become one, 1:1 and in a group.
        assertThat(binary).hasLength(27)
        assertThat(segments(binary.size)).isEqualTo(1)
        assertThat(segments(binary.size, GROUP_OVERHEAD_BYTES)).isEqualTo(1)
        assertThat(segments(legacy.toByteArray(Charsets.UTF_8).size)).isEqualTo(2)
    }

    @Test
    fun `binary delete and short edit fit one segment`() {
        val delete = E2eMessageMutationCodec.encodeDeleteBinary(ID, 1, AT)
        val legacyDelete = E2eMessageMutationCodec.encodeDelete(ID, 1, AT)
        assertThat(delete).hasLength(25)
        assertThat(segments(delete.size)).isEqualTo(1)
        assertThat(segments(legacyDelete.toByteArray(Charsets.UTF_8).size)).isEqualTo(2)
        val decodedDelete = E2eMessageMutationCodec.decodeMutationBytes(delete, isDelete = true)
        assertThat(decodedDelete!!.body).isNull()
        assertThat(decodedDelete.rev).isEqualTo(1)
        assertThat(decodedDelete.at).isEqualTo(AT)

        val edit = E2eMessageMutationCodec.encodeEditBinary(ID, 1, AT, "fixed it")
        assertThat(segments(edit.size)).isEqualTo(1)
        val decodedEdit = E2eMessageMutationCodec.decodeMutationBytes(edit, isDelete = false)
        assertThat(decodedEdit!!.body).isEqualTo("fixed it")
    }

    @Test
    fun `byte decoders still accept the legacy JSON forms`() {
        val identified = E2eMessageMutationCodec.encodeIdentified(ID, 0, AT, "hi")
        val decoded = E2eMessageMutationCodec.decodeIdentifiedBytes(
            identified.toByteArray(Charsets.UTF_8),
        )
        assertThat(decoded!!.body).isEqualTo("hi")

        val delete = E2eMessageMutationCodec.encodeDelete(ID, 2, AT)
        val decodedDelete = E2eMessageMutationCodec.decodeMutationBytes(
            delete.toByteArray(Charsets.UTF_8),
            isDelete = true,
        )
        assertThat(decodedDelete!!.rev).isEqualTo(2)
    }

    @Test
    fun `malformed binary mutations are refused`() {
        val delete = E2eMessageMutationCodec.encodeDeleteBinary(ID, 1, AT)
        // A delete decoded as an edit (and the reverse) refuses.
        assertThat(
            E2eMessageMutationCodec.decodeMutationBytes(delete, isDelete = false),
        ).isNull()
        val edit = E2eMessageMutationCodec.encodeEditBinary(ID, 1, AT, "x")
        assertThat(
            E2eMessageMutationCodec.decodeMutationBytes(edit, isDelete = true),
        ).isNull()
        // Trailing garbage, truncation, unknown flags, rev 0
        // mutation: all malformed, never partially applied.
        assertThat(
            E2eMessageMutationCodec.decodeMutationBytes(delete + 0x00, isDelete = true),
        ).isNull()
        assertThat(
            E2eMessageMutationCodec.decodeMutationBytes(
                delete.copyOf(delete.size - 1),
                isDelete = true,
            ),
        ).isNull()
        val badFlags = delete.copyOf().also { it[1] = 0x40 }
        assertThat(
            E2eMessageMutationCodec.decodeMutationBytes(badFlags, isDelete = true),
        ).isNull()
        val revZero = E2eMessageMutationCodec.encodeIdentifiedBinary(ID, 0, AT, "hi")
        assertThat(
            E2eMessageMutationCodec.decodeMutationBytes(revZero, isDelete = false),
        ).isNull()
    }

    @Test
    fun `binary reply round-trips with id and packed sender`() {
        val quote = ReplyQuote(senderAddress = "6108423232", text = "are we still on?")
        val binary = E2eReplyEnvelope.encodeBinary(quote, "yes!", ID)
        val legacy = E2eReplyEnvelope.encode(quote, "yes!", ID)

        val decoded = E2eReplyEnvelope.decodeBytes(binary)
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.quote.senderAddress).isEqualTo("6108423232")
        assertThat(decoded.quote.text).isEqualTo("are we still on?")
        assertThat(decoded.body).isEqualTo("yes!")
        assertThat(decoded.e2eMessageId).isEqualTo(ID)

        // The full excerpt rides (never shortened — target
        // resolution matches on it); the win is pure overhead.
        assertThat(segments(binary.size)).isEqualTo(1)
        assertThat(segments(legacy.toByteArray(Charsets.UTF_8).size)).isEqualTo(2)

        // Legacy JSON still decodes through the byte entry point.
        val decodedLegacy = E2eReplyEnvelope.decodeBytes(
            legacy.toByteArray(Charsets.UTF_8),
        )
        assertThat(decodedLegacy!!.body).isEqualTo("yes!")
        assertThat(decodedLegacy.e2eMessageId).isEqualTo(ID)
    }

    @Test
    fun `binary reply without id or with a text sender round-trips`() {
        val noId = E2eReplyEnvelope.encodeBinary(
            ReplyQuote(senderAddress = null, text = "hello"),
            "hi back",
        )
        val decodedNoId = E2eReplyEnvelope.decodeBytes(noId)
        assertThat(decodedNoId!!.e2eMessageId).isNull()
        assertThat(decodedNoId.quote.senderAddress).isNull()
        assertThat(decodedNoId.body).isEqualTo("hi back")

        val textSender = E2eReplyEnvelope.encodeBinary(
            ReplyQuote(senderAddress = "BANK-ALERT", text = "your code is 123456"),
            "thanks",
            ID,
        )
        val decodedText = E2eReplyEnvelope.decodeBytes(textSender)
        assertThat(decodedText!!.quote.senderAddress).isEqualTo("BANK-ALERT")
        assertThat(decodedText.e2eMessageId).isEqualTo(ID)
    }

    @Test
    fun `malformed binary replies are refused`() {
        val binary = E2eReplyEnvelope.encodeBinary(
            ReplyQuote(senderAddress = "6108423232", text = "hello"),
            "hi",
            ID,
        )
        assertThat(E2eReplyEnvelope.decodeBytes(binary.copyOf(10))).isNull()
        val badFlags = binary.copyOf().also { it[1] = 0x40 }
        assertThat(E2eReplyEnvelope.decodeBytes(badFlags)).isNull()
    }

    @Test
    fun `disappearing setting round-trips every timer and fits one segment`() {
        for (timerSeconds in DisappearingSettingCodec.VALID_TIMER_SECONDS) {
            val binary = DisappearingSettingCodec.encode(timerSeconds, AT)
            // [0xC9][timer varint][changedAt varint]: at most
            // 11 bytes, one segment 1:1 and in a group.
            assertThat(binary.size).isAtMost(11)
            assertThat(segments(binary.size)).isEqualTo(1)
            assertThat(segments(binary.size, GROUP_OVERHEAD_BYTES)).isEqualTo(1)
            assertThat(CompactBinaryCodec.isCompact(binary)).isTrue()
            val decoded = DisappearingSettingCodec.decode(binary)
            assertThat(decoded).isNotNull()
            assertThat(decoded!!.timerSeconds).isEqualTo(timerSeconds)
            assertThat(decoded.changedAtMs).isEqualTo(AT)
            assertThat(decoded.timerMs)
                .isEqualTo(if (timerSeconds == 0L) null else timerSeconds * 1_000L)
        }
        assertThat(DisappearingSettingCodec.isValidTimerMs(null)).isTrue()
        assertThat(DisappearingSettingCodec.isValidTimerMs(86_400_000L)).isTrue()
        assertThat(DisappearingSettingCodec.isValidTimerMs(45_000L)).isFalse()
        assertThat(DisappearingSettingCodec.isValidTimerMs(86_400_500L)).isFalse()
    }

    @Test
    fun `malformed disappearing settings are refused`() {
        val binary = DisappearingSettingCodec.encode(86_400L, AT)
        // Wrong tag, truncation, trailing garbage.
        val badTag = binary.copyOf().also { it[0] = 0xC8.toByte() }
        assertThat(DisappearingSettingCodec.decode(badTag)).isNull()
        assertThat(DisappearingSettingCodec.decode(binary.copyOf(binary.size - 1))).isNull()
        assertThat(DisappearingSettingCodec.decode(binary + 0x00)).isNull()
        assertThat(DisappearingSettingCodec.decode(ByteArray(0))).isNull()
        // Out-of-set timer and non-positive changedAt, hand-built
        // (encode refuses both, so build them with the writer).
        val badTimer = CompactBinaryCodec.Writer()
            .byte(CompactBinaryCodec.TAG_DISAPPEARING).varint(45L).varint(AT).build()
        assertThat(DisappearingSettingCodec.decode(badTimer)).isNull()
        val zeroAt = CompactBinaryCodec.Writer()
            .byte(CompactBinaryCodec.TAG_DISAPPEARING).varint(60L).varint(0L).build()
        assertThat(DisappearingSettingCodec.decode(zeroAt)).isNull()
    }
}
