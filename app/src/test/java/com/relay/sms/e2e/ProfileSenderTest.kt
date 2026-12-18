/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.mms.MmsDispatcher
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import com.relay.sms.profile.OwnProfileRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Profile self-heal: [ProfileSender.sendCurrentProfile] is the
 * establishment/rescue trigger — it sends only to an ENCRYPTED
 * peer. An absent profile (empty, stamp 0) never sends —
 * absence is not a clear; a deliberate clear (stamp > 0) does.
 */
class ProfileSenderTest {

    private class RecordingSender : E2eDataSmsSender {
        val sent = mutableListOf<ByteArray>()
        val sentTexts = mutableListOf<String>()

        override fun sendDataMessage(
            address: String,
            subId: Int?,
            port: Int,
            data: ByteArray,
            kind: DataSmsKind,
        ): Boolean {
            sent += data
            return true
        }

        override fun sendTextMessage(
            address: String,
            subId: Int?,
            text: String,
            kind: DataSmsKind,
        ): Boolean {
            sentTexts += text
            return true
        }

        /** Plain-SMS repair parts decoded back to their chunk indices. */
        fun repairPartIndices(): List<Int> = sentTexts.mapNotNull { text ->
            E2eHandshakeSms.parse(text)?.let { ProfileAvatarSubChunkPacket.decode(it) }
        }.map { it.chunkIndex }
    }

    private fun senderWith(
        state: E2ePeerState,
        snapshot: OwnProfileRepository.Snapshot,
        recording: RecordingSender,
        clock: AutomaticSignalClock? = null,
    ): ProfileSender {
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.state(any()) } returns state
        val own = mockk<OwnProfileRepository>()
        coEvery { own.snapshot() } returns snapshot
        return ProfileSender(recording, peers, own, signalClock = clock)
    }

    private class RecordingMmsDispatcher(var succeeds: Boolean = true) : MmsDispatcher {
        val sent = mutableListOf<Pair<String, ByteArray>>()
        override suspend fun sendVoiceMms(
            localMessageId: Long,
            recipients: List<String>,
            audioFile: java.io.File,
            mimeType: String,
            subId: Int?,
            requestDeliveryReport: Boolean,
        ): Outcome<Unit> = Outcome.Failure(AppError.Validation("unused"))

        override suspend fun sendMediaMms(
            localMessageId: Long,
            recipients: List<String>,
            attachments: List<com.relay.sms.domain.mms.MmsAttachment>,
            textBody: String?,
            subId: Int?,
            requestDeliveryReport: Boolean,
        ): Outcome<Unit> = Outcome.Failure(AppError.Validation("unused"))

        override suspend fun sendInvisibleMms(
            recipient: String,
            fileName: String,
            mimeType: String,
            bytes: ByteArray,
            subId: Int?,
        ): Outcome<Unit> {
            sent += fileName to bytes
            return if (succeeds) {
                Outcome.Success(Unit)
            } else {
                Outcome.Failure(AppError.Telephony("dispatch failed"))
            }
        }
    }

    private fun senderWithMms(
        snapshot: OwnProfileRepository.Snapshot,
        recording: RecordingSender,
        mms: RecordingMmsDispatcher,
        avatarMmsCapable: Boolean,
        avatarSmsFallback: Boolean? = null,
    ): ProfileSender {
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.state(any()) } returns E2ePeerState.ENCRYPTED
        coEvery { peers.laterCapabilityFlags(any()) } returns
            E2ePeerRepository.LaterCapabilityFlags(
                groupMediaCapable = false,
                groupMediaAnnounced = false,
                chunkRecoveryCapable = false,
                chunkRecoveryAnnounced = false,
                editDeleteCapable = false,
                editDeleteAnnounced = false,
                avatarMmsCapable = avatarMmsCapable,
            )
        val own = mockk<OwnProfileRepository>()
        coEvery { own.snapshot() } returns snapshot
        val settings = avatarSmsFallback?.let { fallback ->
            mockk<AppSettingsSource>().also { source ->
                coEvery { source.hydratedOrNull() } returns AppSettings(
                    encryption = EncryptionSettings(avatarSmsFallback = fallback),
                )
            }
        }
        return ProfileSender(
            recording,
            peers,
            own,
            avatarMmsDispatcher = mms,
            settings = settings,
        ).also { it.chunkPacingMs = 0 }
    }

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

    @Test
    fun `announce if changed skips an unchanged profile`() = runTest {
        val recording = RecordingSender()
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, null, null)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        sender.nowMs = { 456L + 60_000L }
        assertThat(sender.announceIfChanged("5551234567", null)).isTrue()
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(recording.sent).hasSize(1)
    }

    @Test
    fun `establishment send silences the next thread entry announce`() = runTest {
        // Kristin 2026-12-17: no announcing unless a recent
        // change. A profile sent on session establishment /
        // rescue (or an explicit-request answer, same funnel)
        // must not be re-announced unchanged on thread entry.
        val recording = RecordingSender()
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, null, null)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        assertThat(sender.sendCurrentProfile("5551234567", null)).isTrue()
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(recording.sent).hasSize(1)
    }

    @Test
    fun `edit fan-out silences the next thread entry announce`() = runTest {
        val recording = RecordingSender()
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, null, null)
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.state(any()) } returns E2ePeerState.ENCRYPTED
        coEvery { peers.encryptedAddresses() } returns setOf("5551234567")
        val own = mockk<OwnProfileRepository>()
        coEvery { own.snapshot() } returns snapshot
        val sender = ProfileSender(recording, peers, own)
        assertThat(sender.sendToAllEncrypted(null, snapshot)).isTrue()
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(recording.sent).hasSize(1)
    }

    @Test
    fun `absent profile never announces on entry`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.ENCRYPTED,
            OwnProfileRepository.Snapshot(null, 0L, null, null),
            recording,
        )
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(recording.sent).isEmpty()
    }

    @Test
    fun `deliberate clear sends once and silences thread entry`() = runTest {
        // Empty WITH a real edit stamp is a deliberate clear:
        // it sends once, then thread entry stays silent.
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.ENCRYPTED,
            OwnProfileRepository.Snapshot(null, 1_700_000_000_000L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isTrue()
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(recording.sent).hasSize(1)
    }

    @Test
    fun `changed profile still announces after an earlier send`() = runTest {
        val recording = RecordingSender()
        var snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, null, null)
        val peers = mockk<E2ePeerRepository>()
        coEvery { peers.state(any()) } returns E2ePeerState.ENCRYPTED
        val own = mockk<OwnProfileRepository>()
        coEvery { own.snapshot() } answers { snapshot }
        val sender = ProfileSender(recording, peers, own)
        sender.nowMs = { 789L + 60_000L }
        assertThat(sender.announceIfChanged("5551234567", null)).isTrue()
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        // A real edit stamps past the announced stamp: the
        // next thread entry announces the change.
        snapshot = OwnProfileRepository.Snapshot("Kristin K", 789L, null, null)
        assertThat(sender.announceIfChanged("5551234567", null)).isTrue()
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(recording.sent).hasSize(2)
    }

    @Test
    fun `unacked profile re-enters packet only after retry interval`() = runTest {
        val recording = RecordingSender()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot(
            "Kristin",
            1_700_000_000_000L - 60_000L,
            hash,
            thumbnail,
        )
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        sender.chunkPacingMs = 0
        // Keep the scheduled ack-retry job out of the test;
        // retryDue itself reads the const first interval.
        sender.ackRetryDelaysMs = listOf(3_600_000L)
        var now = 1_700_000_000_000L
        sender.nowMs = { now }
        assertThat(sender.announceIfChanged("5551234567", null)).isTrue()
        val afterFirst = recording.sent.size
        // Inside the retry interval: unchanged, silent.
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(recording.sent).hasSize(afterFirst)
        // Unacked past the interval: ONE packet-only re-send,
        // never another chunk burst.
        now += ProfileSender.ACK_RETRY_DELAYS_MS.first()
        assertThat(sender.announceIfChanged("5551234567", null)).isTrue()
        assertThat(recording.sent).hasSize(afterFirst + 1)
        assertThat(ProfilePacket.decode(recording.sent.last())).isNotNull()
        assertThat(
            recording.sent.drop(afterFirst)
                .mapNotNull { ProfileAvatarChunkPacket.decode(it) },
        ).isEmpty()
    }

    @Test
    fun `deliberate clear sends empty packet at its edit stamp`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.ENCRYPTED,
            OwnProfileRepository.Snapshot(null, 1_700_000_000_000L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isTrue()
        assertThat(recording.sent).hasSize(1)
        val packet = ProfilePacket.decode(recording.sent.single())
        assertThat(packet?.displayName).isNull()
        assertThat(packet?.avatarHashHex).isNull()
        assertThat(packet?.updatedAtMs).isEqualTo(1_700_000_000_000L)
    }

    @Test
    fun `empty profile is not sent to a plain peer`() = runTest {
        val recording = RecordingSender()
        val sender = senderWith(
            E2ePeerState.UNKNOWN,
            OwnProfileRepository.Snapshot(null, 0L, null, null),
            recording,
        )
        assertThat(sender.sendCurrentProfile("5551234567", null)).isFalse()
        assertThat(recording.sent).isEmpty()
    }

    @Test
    fun `unacked profile retries packet-only and ack clears it`() = runTest {
        val recording = RecordingSender()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWith(E2ePeerState.ENCRYPTED, snapshot, recording)
        sender.chunkPacingMs = 0
        sender.ackRetryDelaysMs = listOf(60_000L, 60_000L)
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        assertThat(sender.hasPendingAck("5551234567", 456L)).isTrue()
        val afterFirst = recording.sent.size
        // No ack: EVERY retry is packet-only — never another
        // chunk burst (99+ blank notifications + carrier
        // message blocking, 2026-12-07).
        sender.retryPendingAck("5551234567")
        assertThat(recording.sent).hasSize(afterFirst + 1)
        assertThat(ProfilePacket.decode(recording.sent.last())).isNotNull()
        assertThat(sender.hasPendingAck("5551234567", 456L)).isTrue()
        val afterRetry = recording.sent.size
        sender.retryPendingAck("5551234567")
        assertThat(recording.sent).hasSize(afterRetry + 1)
        assertThat(ProfilePacket.decode(recording.sent.last())).isNotNull()
        // A stale ack does not clear the pending retry.
        sender.onProfileAck("5551234567", ProfileAckPacket.Decoded(455L, hash))
        assertThat(sender.hasPendingAck("5551234567", 456L)).isTrue()
        // Ack lands: pending clears.
        sender.onProfileAck(
            "5551234567",
            ProfileAckPacket.Decoded(456L, hash),
        )
        assertThat(sender.hasPendingAck("5551234567", 456L)).isFalse()
    }

    @Test
    fun `avatar MMS fast path sends one MMS and no chunks`() = runTest {
        val recording = RecordingSender()
        val mms = RecordingMmsDispatcher()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWithMms(snapshot, recording, mms, avatarMmsCapable = true)
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        assertThat(mms.sent).hasSize(1)
        assertThat(mms.sent.single().first).isEqualTo("relay-avatar-$hash-456.bin")
        assertThat(mms.sent.single().second).isEqualTo(thumbnail)
        // One profile packet only (1 SMS + 1 MMS): no repeat,
        // no chunk packets.
        assertThat(recording.sent).hasSize(1)
        assertThat(recording.sent.mapNotNull { ProfileAvatarChunkPacket.decode(it) }).isEmpty()
    }

    @Test
    fun `second attempt for same avatar falls back to SMS chunks`() = runTest {
        val recording = RecordingSender()
        val mms = RecordingMmsDispatcher()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWithMms(snapshot, recording, mms, avatarMmsCapable = true)
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        // Receiver still missing it (MMS lost downstream): the
        // profile-request answer must use SMS chunks, never a
        // second MMS for the same profile.
        assertThat(
            sender.sendProfile("5551234567", null, snapshot, forceChunks = true),
        ).isTrue()
        assertThat(mms.sent).hasSize(1)
        assertThat(recording.sent.mapNotNull { ProfileAvatarChunkPacket.decode(it) })
            .hasSize(1)
    }

    @Test
    fun `avatar MMS dispatch failure falls back to chunks immediately`() = runTest {
        val recording = RecordingSender()
        val mms = RecordingMmsDispatcher(succeeds = false)
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWithMms(snapshot, recording, mms, avatarMmsCapable = true)
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        assertThat(mms.sent).hasSize(1)
        assertThat(recording.sent.mapNotNull { ProfileAvatarChunkPacket.decode(it) })
            .hasSize(1)
    }

    @Test
    fun `peer without avatar MMS capability gets chunks only`() = runTest {
        val recording = RecordingSender()
        val mms = RecordingMmsDispatcher()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val sender = senderWithMms(snapshot, recording, mms, avatarMmsCapable = false)
        assertThat(sender.sendProfile("5551234567", null, snapshot)).isTrue()
        assertThat(mms.sent).isEmpty()
        assertThat(recording.sent.mapNotNull { ProfileAvatarChunkPacket.decode(it) })
            .hasSize(1)
    }

    @Test
    fun `profile ack dedupes across a restart inside the window`() {
        // 2026-12-17 +2 Profile: a peer re-announcing an
        // unchanged profile drew an ack every time. One ack
        // per stamp inside the window, persisted; the
        // sender's 5-minute retry still earns one.
        val file = java.io.File(
            java.nio.file.Files.createTempDirectory("profile-ack").toFile(),
            "clock.txt",
        )
        val recording = RecordingSender()
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, null, null)
        var now = 1_700_000_000_000L
        val first = senderWith(
            E2ePeerState.ENCRYPTED,
            snapshot,
            recording,
            AutomaticSignalClock(file),
        ).apply { nowMs = { now } }
        assertThat(first.sendProfileAck("5551234567", null, 456L, null)).isTrue()
        // Fresh instance (restart / app switch): still deduped.
        val restarted = senderWith(
            E2ePeerState.ENCRYPTED,
            snapshot,
            recording,
            AutomaticSignalClock(file),
        ).apply { nowMs = { now } }
        assertThat(restarted.sendProfileAck("5551234567", null, 456L, null)).isFalse()
        assertThat(recording.sent).hasSize(1)
        // A newer stamp acks at once; the same stamp acks
        // again once the window passes (the retry packet).
        assertThat(restarted.sendProfileAck("5551234567", null, 789L, null)).isTrue()
        now += ProfileSender.ACK_DEDUPE_MS
        assertThat(restarted.sendProfileAck("5551234567", null, 456L, null)).isTrue()
        assertThat(recording.sent).hasSize(3)
    }

    @Test
    fun `heal and repair asks dedupe across a restart`() {
        val file = java.io.File(
            java.nio.file.Files.createTempDirectory("profile-asks").toFile(),
            "clock.txt",
        )
        val recording = RecordingSender()
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, null, null)
        val now = 1_700_000_000_000L
        fun fresh() = senderWith(
            E2ePeerState.ENCRYPTED,
            snapshot,
            recording,
            AutomaticSignalClock(file),
        ).apply { nowMs = { now } }
        assertThat(
            fresh().sendProfileRequest("5551234567", null, 456L, null, false),
        ).isTrue()
        assertThat(
            fresh().sendProfileRequest("5551234567", null, 456L, null, false),
        ).isFalse()
        assertThat(
            fresh().sendAvatarChunkRequest(
                "5551234567",
                null,
                456L,
                "0123456789abcdef",
                chunkCount = 4,
                missingIndices = listOf(1, 3),
            ),
        ).isTrue()
        assertThat(
            fresh().sendAvatarChunkRequest(
                "5551234567",
                null,
                456L,
                "0123456789abcdef",
                chunkCount = 4,
                missingIndices = listOf(1, 3),
            ),
        ).isFalse()
        // Progress (a changed index set) asks immediately.
        assertThat(
            fresh().sendAvatarChunkRequest(
                "5551234567",
                null,
                456L,
                "0123456789abcdef",
                chunkCount = 4,
                missingIndices = listOf(3),
            ),
        ).isTrue()
        assertThat(recording.sent).hasSize(3)
    }

    @Test
    fun `acked profile stays repair-silent across a restart`() = runTest {
        val file = java.io.File(
            java.nio.file.Files.createTempDirectory("profile-acked").toFile(),
            "clock.txt",
        )
        val recording = RecordingSender()
        val thumbnail = ByteArray(400) { it.toByte() }
        thumbnail[0] = 0xFF.toByte()
        thumbnail[1] = 0xD8.toByte()
        thumbnail[2] = 0xFF.toByte()
        val hash = ProfileAvatarCodec.avatarHashHex(thumbnail)
        val snapshot = OwnProfileRepository.Snapshot("Kristin", 456L, hash, thumbnail)
        val first = senderWith(
            E2ePeerState.ENCRYPTED,
            snapshot,
            recording,
            AutomaticSignalClock(file),
        )
        first.onProfileAck("5551234567", ProfileAckPacket.Decoded(456L, hash))
        // Restart: the ack is persisted, so a repeated repair
        // ask paces out nothing.
        val restarted = senderWith(
            E2ePeerState.ENCRYPTED,
            snapshot,
            recording,
            AutomaticSignalClock(file),
        )
        restarted.repairPacingMs = 0
        val request = ProfileAvatarChunkRequestPacket.Decoded(
            updatedAtMs = 456L,
            avatarHashHex = hash,
            chunkCount = 4,
            missingIndices = listOf(1, 3),
        )
        assertThat(restarted.resendMissingChunks("5551234567", null, request)).isTrue()
        assertThat(recording.sentTexts).isEmpty()
        assertThat(recording.sent).isEmpty()
    }
}
