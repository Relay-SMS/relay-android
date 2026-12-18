/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.profile.OwnProfileRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Profile self-heal: [ProfileSender.sendCurrentProfile] is the
 * establishment/rescue trigger — it sends only to an ENCRYPTED
 * peer. An absent profile (empty, stamp 0) never sends —
 * absence is not a clear; a deliberate clear (stamp > 0) does.
 * Avatar chunk/MMS sending and chunk repair live here too;
 * announce/ack behavior is in [ProfileSenderAnnounceAckTest].
 */
class ProfileSenderTest {
    @Test
    fun `current profile sends to an encrypted peer`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.ENCRYPTED,
            OwnProfileRepository.Snapshot("Kristin", 123L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isTrue()
        assertThat(recording.sent).hasSize(1)
        assertThat(ProfilePacket.decode(recording.sent.single())?.displayName)
            .isEqualTo("Kristin")
    }

    @Test
    fun `absent profile never sends on establishment`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.ENCRYPTED,
            OwnProfileRepository.Snapshot(null, 0L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isFalse()
        assertThat(sender.sendCurrentProfile("5551234567", null)).isFalse()
        assertThat(recording.sent).isEmpty()
    }

    @Test
    fun `current profile is not sent to a plain peer`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.UNKNOWN,
            OwnProfileRepository.Snapshot("Kristin", 123L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isFalse()
        assertThat(recording.sent).isEmpty()
    }

    @Test
    fun `avatar send repeats profile packet after chunks`() = runTest {
        val recording = RecordingSender()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        // Profile packet, one chunk, profile packet again — a
        // lost first packet must not orphan the thumbnail.
        assertThat(recording.sent).hasSize(3)
        assertThat(ProfilePacket.decode(recording.sent[0])?.avatarHashHex)
            .isEqualTo(hash)
        assertThat(ProfileAvatarChunkPacket.decode(recording.sent[1])).isNotNull()
        assertThat(ProfilePacket.decode(recording.sent[2])?.avatarHashHex)
            .isEqualTo(hash)
    }

    @Test
    fun `packet only send skips chunks for unchanged refresh`() = runTest {
        val recording = RecordingSender()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        assertThat(
            sender.sendProfile(
                "5551234567",
                null,
                snapshot,
                includeChunks = false,
            ),
        ).isTrue()
        assertThat(recording.sent).hasSize(1)
        assertThat(ProfilePacket.decode(recording.sent.single())).isNotNull()
    }

    @Test
    fun `avatar sms fallback off sends packet only when mms unavailable`() = runTest {
        val recording = RecordingSender()
        val mms = RecordingMmsDispatcher()
        val thumbnail = ByteArray(300) { it.toByte() }
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWithMms(
            snapshot,
            recording,
            mms,
            avatarMmsCapable = false,
            avatarSmsFallback = false,
        )
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        // Name/profile packet only: no SMS chunks, no MMS.
        assertThat(recording.sent).hasSize(1)
        assertThat(ProfilePacket.decode(recording.sent.single())).isNotNull()
        assertThat(mms.sent).isEmpty()
    }

    @Test
    fun `avatar sms fallback off still sends avatar mms`() = runTest {
        val recording = RecordingSender()
        val mms = RecordingMmsDispatcher(succeeds = true)
        val thumbnail = ByteArray(300) { it.toByte() }
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWithMms(
            snapshot,
            recording,
            mms,
            avatarMmsCapable = true,
            avatarSmsFallback = false,
        )
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        assertThat(mms.sent).hasSize(1)
        // One profile packet, no repeat, no SMS chunks.
        assertThat(recording.sent).hasSize(1)
        assertThat(recording.sent.all { ProfilePacket.decode(it) != null }).isTrue()
    }

    @Test
    fun `duplicate burst to same peer is coalesced`() = runTest {
        val recording = RecordingSender()
        val thumbnail = ByteArray(300) { it.toByte() }
        thumbnail[0] = 0xFF.toByte()
        thumbnail[1] = 0xD8.toByte()
        thumbnail[2] = 0xFF.toByte()
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        sender.chunkPacingMs = 0
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        val firstCount = recording.sent.size
        // Same avatar again inside the dedupe window: the
        // profile packet still goes, the chunk burst does not.
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        assertThat(recording.sent).hasSize(firstCount + 1)
        assertThat(ProfilePacket.decode(recording.sent.last())).isNotNull()
    }

    @Test
    fun `resend missing sends only the named chunks`() = runTest {
        val recording = RecordingSender()
        val thumbnail = ByteArray(400) { it.toByte() }
        thumbnail[0] = 0xFF.toByte()
        thumbnail[1] = 0xD8.toByte()
        thumbnail[2] = 0xFF.toByte()
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        sender.repairPacingMs = 0
        val request = ProfileAvatarChunkRequestPacket.Decoded(
            updatedAtMs = 456L,
            avatarHashHex = hash,
            chunkCount = 4,
            missingIndices = listOf(1, 3),
        )
        assertThat(sender.resendMissingChunks("5551234567", null, request)).isTrue()
        // Combo: missing chunks travel as plain-SMS sub-chunk
        // parts only — no data-SMS chunk packets — and every
        // part is one hidden single-segment RLYH: text.
        assertThat(recording.sent.mapNotNull { ProfileAvatarChunkPacket.decode(it) })
            .isEmpty()
        assertThat(recording.repairPartIndices().distinct())
            .containsExactly(1, 3).inOrder()
        assertThat(recording.sentTexts.all { it.length == E2eHandshakeSms.PROBE_TEXT_LENGTH })
            .isTrue()
        // Repeat profile packet last (burst-end marker, data SMS).
        assertThat(ProfilePacket.decode(recording.sent.last())).isNotNull()
    }

    @Test
    fun `repair sends nothing once the profile is acked`() = runTest {
        val recording = RecordingSender()
        val thumbnail = ByteArray(400) { it.toByte() }
        thumbnail[0] = 0xFF.toByte()
        thumbnail[1] = 0xD8.toByte()
        thumbnail[2] = 0xFF.toByte()
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        sender.repairPacingMs = 0
        // The peer already holds this profile complete: a
        // repair ask racing the ack must not pace out parts.
        sender.onProfileAck("5551234567", ProfileAckPacket.Decoded(456L, hash))
        val request = ProfileAvatarChunkRequestPacket.Decoded(
            updatedAtMs = 456L,
            avatarHashHex = hash,
            chunkCount = 4,
            missingIndices = listOf(1, 3),
        )
        assertThat(sender.resendMissingChunks("5551234567", null, request)).isTrue()
        assertThat(recording.sentTexts).isEmpty()
        assertThat(recording.sent).isEmpty()
    }

    @Test
    fun `repair answers again after the rate window`() = runTest {
        val recording = RecordingSender()
        val thumbnail = ByteArray(400) { it.toByte() }
        thumbnail[0] = 0xFF.toByte()
        thumbnail[1] = 0xD8.toByte()
        thumbnail[2] = 0xFF.toByte()
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        sender.repairPacingMs = 0
        var now = 1_000_000L
        sender.nowMs = { now }
        val request = ProfileAvatarChunkRequestPacket.Decoded(
            updatedAtMs = 456L,
            avatarHashHex = hash,
            chunkCount = 4,
            missingIndices = listOf(1, 3),
        )
        assertThat(sender.resendMissingChunks("5551234567", null, request)).isTrue()
        // Inside the window a repeat ask is refused (bounded):
        // first the rate limit, then the duplicate-request
        // dedupe while the plain-SMS parts are still landing.
        assertThat(sender.resendMissingChunks("5551234567", null, request)).isFalse()
        now += ProfileSender.REPAIR_MIN_INTERVAL_MS + 1
        assertThat(sender.resendMissingChunks("5551234567", null, request)).isFalse()
        // After the dedupe window the same ask answers again —
        // bounded, never silenced for good.
        now += ProfileSender.REPAIR_DEDUPE_MS
        assertThat(sender.resendMissingChunks("5551234567", null, request)).isTrue()
        assertThat(recording.repairPartIndices().distinct())
            .containsExactly(1, 3).inOrder()
    }

    @Test
    fun `resend missing refuses a superseded avatar`() = runTest {
        val recording = RecordingSender()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1)
        val snapshot = OwnProfileRepository.Snapshot(
            "Kristin",
            456L,
            ProfileAvatarCodec.avatarHashHex(thumbnail),
            thumbnail,
        )
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        val request = ProfileAvatarChunkRequestPacket.Decoded(
            updatedAtMs = 456L,
            avatarHashHex = "0123456789abcdef",
            chunkCount = 1,
            missingIndices = listOf(0),
        )
        assertThat(sender.resendMissingChunks("5551234567", null, request)).isFalse()
        assertThat(recording.sent).isEmpty()
    }
}
