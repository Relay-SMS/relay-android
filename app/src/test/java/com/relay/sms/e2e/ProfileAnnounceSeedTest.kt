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
import com.relay.sms.domain.mms.MmsAttachment
import com.relay.sms.domain.mms.MmsDispatcher
import com.relay.sms.profile.OwnProfileRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Kristin 2026-12-17: avatar changed a week earlier, neither
 * side changed it since, yet thread entry sent packet +
 * avatar MMS because the announce record did not exist yet
 * for an already-encrypted peer. Absence of a record for a
 * profile that is not a recent change is not a change:
 * seed silently, send nothing — for every peer, on every
 * entry, across restarts. A genuinely recent edit with no
 * record still announces exactly once, then the record
 * silences repeats.
 */
class ProfileAnnounceSeedTest {

    private class RecordingSender : E2eDataSmsSender {
        val sent = mutableListOf<ByteArray>()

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
        ): Boolean = true
    }

    private class RecordingMmsDispatcher : MmsDispatcher {
        val sent = mutableListOf<String>()

        override suspend fun sendVoiceMms(
            localMessageId: Long,
            recipients: List<String>,
            audioFile: File,
            mimeType: String,
            subId: Int?,
            requestDeliveryReport: Boolean,
        ): Outcome<Unit> = Outcome.Failure(AppError.Validation("unused"))

        override suspend fun sendMediaMms(
            localMessageId: Long,
            recipients: List<String>,
            attachments: List<MmsAttachment>,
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
            sent += recipient
            return Outcome.Success(Unit)
        }
    }

    private fun sender(
        recording: RecordingSender,
        mms: RecordingMmsDispatcher,
        snapshot: OwnProfileRepository.Snapshot,
        clock: AutomaticSignalClock,
        now: Long,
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
                avatarMmsCapable = true,
            )
        val own = mockk<OwnProfileRepository>()
        coEvery { own.snapshot() } returns snapshot
        return ProfileSender(
            recording,
            peers,
            own,
            avatarMmsDispatcher = mms,
            signalClock = clock,
        ).apply {
            nowMs = { now }
            chunkPacingMs = 0
            // No scheduled ack-retry jobs in these tests; the
            // retry cycle is driven explicitly where tested.
            ackRetryDelaysMs = listOf(3_600_000L, 3_600_000L, 3_600_000L)
        }
    }

    private fun snapshotAt(stamp: Long): OwnProfileRepository.Snapshot {
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        return OwnProfileRepository.Snapshot(
            "Kristin",
            stamp,
            ProfileAvatarCodec.avatarHashHex(thumbnail),
            thumbnail,
        )
    }

    @Test
    fun `week old unchanged profile seeds silently for every peer and restart`(
        @TempDir dir: File,
    ) = runTest {
        val now = 1_800_000_000_000L
        val weekAgo = now - 7L * 24 * 60 * 60 * 1000
        val snapshot = snapshotAt(weekAgo)
        val file = File(dir, AutomaticSignalClock.FILE_NAME)
        val peers = listOf("5551234567", "+1 (555) 987-6543", "5550001111")
        repeat(2) { round ->
            // Round 2 is a process restart: a fresh sender and
            // a fresh clock instance over the same file.
            val recording = RecordingSender()
            val mms = RecordingMmsDispatcher()
            val sender = sender(
                recording,
                mms,
                snapshot,
                AutomaticSignalClock(file),
                now + round * 60_000L,
            )
            for (peer in peers) {
                assertThat(sender.announceIfChanged(peer, null)).isFalse()
                assertThat(sender.announceIfChanged(peer, null)).isFalse()
            }
            assertThat(recording.sent).isEmpty()
            assertThat(mms.sent).isEmpty()
        }
    }

    @Test
    fun `recent edit with no record announces once then record silences`(
        @TempDir dir: File,
    ) = runTest {
        val now = 1_800_000_000_000L
        val snapshot = snapshotAt(now - 60_000L)
        val file = File(dir, AutomaticSignalClock.FILE_NAME)
        val recording = RecordingSender()
        val mms = RecordingMmsDispatcher()
        val sender = sender(
            recording,
            mms,
            snapshot,
            AutomaticSignalClock(file),
            now,
        )
        assertThat(sender.announceIfChanged("5551234567", null)).isTrue()
        assertThat(mms.sent).hasSize(1)
        val packetsAfterFirst = recording.sent.size
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        // Restart: the persisted record is recognized, and a
        // differently formatted address is the same peer.
        val restarted = sender(
            recording,
            mms,
            snapshot,
            AutomaticSignalClock(file),
            now + 60_000L,
        )
        assertThat(restarted.announceIfChanged("+1 (555) 123-4567", null)).isFalse()
        assertThat(recording.sent).hasSize(packetsAfterFirst)
        assertThat(mms.sent).hasSize(1)
    }

    @Test
    fun `ack retry cycle exhausts and re-entry stays silent`() = runTest {
        val now = 1_800_000_000_000L
        val snapshot = snapshotAt(now - 60_000L)
        val recording = RecordingSender()
        val mms = RecordingMmsDispatcher()
        var clockNow = now
        val sender = sender(
            recording,
            mms,
            snapshot,
            AutomaticSignalClock(null as File?),
            now,
        ).apply { nowMs = { clockNow } }
        assertThat(sender.announceIfChanged("5551234567", null)).isTrue()
        // No ack ever lands: drive the bounded cycle out.
        repeat(3) {
            clockNow += 6 * 60_000L
            sender.retryPendingAck("5551234567")
        }
        val packetsAfterCycle = recording.sent.size
        // Re-entering long after must not mint another packet.
        clockNow += 24L * 60 * 60 * 1000
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(sender.announceIfChanged("5551234567", null)).isFalse()
        assertThat(recording.sent).hasSize(packetsAfterCycle)
        assertThat(mms.sent).hasSize(1)
    }
}
