/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Capability declaration tests (round 48 media, round 49 groups,
 * design §2 / §13): the one-shot announce, the proven-channel
 * rule (recorded channel only; both channels when none is
 * recorded), the announce-back on receipt, and the blocked /
 * not-ENCRYPTED / radio-refused gates. Round 49: one packet
 * announces media + groups, and the announce re-fires when
 * EITHER announced flag is unset (a round-48 peer still needs
 * the group bit).
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
@Suppress("LargeClass") // One capability rule per bit, pinned case by case.
class E2eMediaCapabilityManagerTest {

    private companion object {
        const val BOB = "+33612345678"
        const val SUB_ID = 2
        const val NOW = 1_800_000_000_000L
    }

    private class Harness(
        val peerDao: FakeE2ePeerDao = FakeE2ePeerDao(),
        val sender: RecordingDataSmsSender = RecordingDataSmsSender(),
        blocked: Set<String> = emptySet(),
    ) {
        val peers = E2ePeerRepository(peerDao)
        val recorder: E2eFailureRecorder = mockk(relaxed = true)
        val manager = E2eMediaCapabilityManager(
            peers = peers,
            dataSmsSender = sender,
            blockedRepo = FakeBlockedRepo(blocked),
            recorder = recorder,
        )

        /** The newest capability bits' seed state (see [seedPeer]). */
        data class LatestCapabilitySeed(
            val disappearingAnnounced: Boolean = false,
            val disappearingCapable: Boolean = false,
            val webrtcExtrasAnnounced: Boolean = false,
            val webrtcExtrasCapable: Boolean = false,
            val directTextAnnounced: Boolean = false,
            val directTextCapable: Boolean = false,
            val directMediaAnnounced: Boolean = false,
            val directMediaCapable: Boolean = false,
            val directMediaStreamV2Announced: Boolean = false,
            val directMediaStreamV2Capable: Boolean = false,
        )

        fun seedPeer(
            state: E2ePeerState = E2ePeerState.ENCRYPTED,
            mediaAnnounced: Boolean = false,
            groupAnnounced: Boolean = false,
            groupMediaAnnounced: Boolean = false,
            chunkRecoveryAnnounced: Boolean = false,
            editDeleteAnnounced: Boolean = false,
            mediaDeleteAnnounced: Boolean = false,
            avatarMmsAnnounced: Boolean = false,
            groupLeaveAnnounced: Boolean = false,
            groupRejoinAnnounced: Boolean = false,
            transferKeyAnnounced: Boolean = false,
            compactMediaKeyAnnounced: Boolean = false,
            compactBinaryAnnounced: Boolean = false,
            compactBinaryCapable: Boolean = false,
            slimTransferAnnounced: Boolean = false,
            slimTransferCapable: Boolean = false,
            latest: LatestCapabilitySeed = LatestCapabilitySeed(),
            handshakeChannel: String? = null,
        ) {
            peerDao.peers[BOB] = E2ePeerEntity(
                address = BOB,
                state = state,
                mediaAnnounced = mediaAnnounced,
                groupAnnounced = groupAnnounced,
                groupMediaAnnounced = groupMediaAnnounced,
                chunkRecoveryAnnounced = chunkRecoveryAnnounced,
                editDeleteAnnounced = editDeleteAnnounced,
                mediaDeleteAnnounced = mediaDeleteAnnounced,
                avatarMmsAnnounced = avatarMmsAnnounced,
                groupLeaveAnnounced = groupLeaveAnnounced,
                groupRejoinAnnounced = groupRejoinAnnounced,
                transferKeyAnnounced = transferKeyAnnounced,
                compactMediaKeyAnnounced = compactMediaKeyAnnounced,
                compactBinaryAnnounced = compactBinaryAnnounced,
                compactBinaryCapable = compactBinaryCapable,
                slimTransferAnnounced = slimTransferAnnounced,
                slimTransferCapable = slimTransferCapable,
                disappearingAnnounced = latest.disappearingAnnounced,
                disappearingCapable = latest.disappearingCapable,
                webrtcExtrasAnnounced = latest.webrtcExtrasAnnounced,
                webrtcExtrasCapable = latest.webrtcExtrasCapable,
                directTextAnnounced = latest.directTextAnnounced,
                directTextCapable = latest.directTextCapable,
                directMediaAnnounced = latest.directMediaAnnounced,
                directMediaCapable = latest.directMediaCapable,
                directMediaStreamV2Announced = latest.directMediaStreamV2Announced,
                directMediaStreamV2Capable = latest.directMediaStreamV2Capable,
                handshakeChannel = handshakeChannel,
                updatedAt = NOW,
            )
        }
    }

    @Test
    fun `announceIfNeeded sends on the recorded data channel only`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "DATA_SMS")

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.sender.sentTexts).isEmpty()
        assertThat(harness.sender.sent[0].port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
        assertThat(harness.sender.sent[0].kind).isEqualTo(DataSmsKind.CAPABILITY)
        assertThat(harness.sender.sent[0].data.size).isEqualTo(70)
        assertThat(harness.peerDao.peers[BOB]!!.mediaAnnounced).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.groupAnnounced).isTrue()
        val message = slot<String>()
        verify(exactly = 1) { harness.recorder.recordEvent("e2e-capability-sent", capture(message)) }
        assertThat(message.captured).contains("channel=DATA_SMS")
        assertThat(message.captured).contains("to $BOB")
    }

    @Test
    fun `announceIfNeeded sends on the recorded text channel only`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).hasSize(1)
        assertThat(harness.sender.sentTexts[0].kind).isEqualTo(DataSmsKind.CAPABILITY)
        assertThat(harness.sender.sentTexts[0].text).startsWith("RLYH:")
        assertThat(harness.peerDao.peers[BOB]!!.mediaAnnounced).isTrue()
        val message = slot<String>()
        verify(exactly = 1) { harness.recorder.recordEvent("e2e-capability-sent", capture(message)) }
        assertThat(message.captured).contains("channel=TEXT_SMS")
        assertThat(message.captured).contains("to $BOB")
    }

    @Test
    fun `announceIfNeeded with no recorded channel sends on BOTH channels`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = null)

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        // Both, even though the data send was accepted: an
        // accepted data send may still be dropped downstream
        // (the partner pair's line), so the text send is not
        // skipped when the data send succeeds.
        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.sender.sentTexts).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.mediaAnnounced).isTrue()
        val message = slot<String>()
        verify(exactly = 1) { harness.recorder.recordEvent("e2e-capability-sent", capture(message)) }
        assertThat(message.captured).contains("channel=DATA_SMS+TEXT_SMS")
        assertThat(message.captured).contains("to $BOB")
    }

    @Test
    fun `announceIfNeeded is a no-op once announced`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = true,
            avatarMmsAnnounced = true,
            groupLeaveAnnounced = true,
            groupRejoinAnnounced = true,
            transferKeyAnnounced = true,
            compactMediaKeyAnnounced = true,
            compactBinaryAnnounced = true,
            compactBinaryCapable = true,
            slimTransferAnnounced = true,
            slimTransferCapable = true,
            latest = Harness.LatestCapabilitySeed(
                disappearingAnnounced = true,
                disappearingCapable = true,
                webrtcExtrasAnnounced = true,
                webrtcExtrasCapable = true,
                directTextAnnounced = true,
                directTextCapable = true,
                directMediaAnnounced = true,
                directMediaCapable = true,
                directMediaStreamV2Announced = true,
                directMediaStreamV2Capable = true,
            ),
        )

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isFalse()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).isEmpty()
        // A no-op records nothing: every thread-open on an
        // announced peer would otherwise spam the log.
        verify(exactly = 0) { harness.recorder.recordEvent(any(), any()) }
    }

    @Test
    fun `fully announced but peer never declared direct media stream v2 redeclares once asking announce back`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = true,
            avatarMmsAnnounced = true,
            groupLeaveAnnounced = true,
            groupRejoinAnnounced = true,
            transferKeyAnnounced = true,
            compactMediaKeyAnnounced = true,
            compactBinaryAnnounced = true,
            compactBinaryCapable = false,
            slimTransferAnnounced = true,
            handshakeChannel = "DATA_SMS",
            latest = Harness.LatestCapabilitySeed(
                disappearingAnnounced = true,
                webrtcExtrasAnnounced = true,
                directTextAnnounced = true,
                directMediaAnnounced = true,
                directMediaStreamV2Announced = true,
            ),
        )
        assertThat(harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        val decoded = E2eHandshake.decode(harness.sender.sent[0].data)
            as E2eHandshake.HandshakePacket.Capability
        assertThat(decoded.compactBinaryCapable).isTrue()
        assertThat(decoded.webrtcExtrasCapable).isTrue()
        assertThat(decoded.directTextCapable).isTrue()
        assertThat(decoded.directMediaCapable).isTrue()
        assertThat(decoded.directMediaStreamV2Capable).isTrue()
        assertThat(decoded.announceBackRequested).isTrue()
        // Bounded: second trigger within the hour sends nothing.
        assertThat(harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)).isFalse()
        assertThat(harness.sender.sent).hasSize(1)
        // After the interval it retries: a lost announce-back
        // (or a peer that updated later) must not seal forever.
        assertThat(
            harness.manager.announceIfNeeded(BOB, SUB_ID, NOW + 60L * 60L * 1000L),
        ).isTrue()
        assertThat(harness.sender.sent).hasSize(2)
    }

    @Test
    fun `refused redeclare does not consume the bound`() = runTest {
        val harness = Harness(sender = RecordingDataSmsSender(result = false))
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = true,
            avatarMmsAnnounced = true,
            groupLeaveAnnounced = true,
            groupRejoinAnnounced = true,
            transferKeyAnnounced = true,
            compactMediaKeyAnnounced = true,
            compactBinaryAnnounced = true,
            compactBinaryCapable = false,
            slimTransferAnnounced = true,
            handshakeChannel = "DATA_SMS",
            latest = Harness.LatestCapabilitySeed(
                disappearingAnnounced = true,
                webrtcExtrasAnnounced = true,
                directTextAnnounced = true,
                directMediaAnnounced = true,
                directMediaStreamV2Announced = true,
            ),
        )
        assertThat(harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)).isFalse()
        harness.sender.result = true
        assertThat(harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)).isTrue()
        assertThat(harness.sender.sent).hasSize(2)
    }

    @Test
    fun `stale declaration never clears compact binary capable`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = true,
            avatarMmsAnnounced = true,
            groupLeaveAnnounced = true,
            groupRejoinAnnounced = true,
            transferKeyAnnounced = true,
            compactMediaKeyAnnounced = true,
            compactBinaryAnnounced = true,
            compactBinaryCapable = true,
            slimTransferAnnounced = true,
            slimTransferCapable = true,
            handshakeChannel = "DATA_SMS",
            latest = Harness.LatestCapabilitySeed(
                disappearingAnnounced = true,
                disappearingCapable = true,
                webrtcExtrasAnnounced = true,
                webrtcExtrasCapable = true,
                directTextAnnounced = true,
                directTextCapable = true,
                directMediaAnnounced = true,
                directMediaCapable = true,
                directMediaStreamV2Announced = true,
                directMediaStreamV2Capable = true,
            ),
        )
        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                compactBinaryCapable = false,
            ),
        )
        assertThat(harness.peerDao.peers[BOB]!!.compactBinaryCapable).isTrue()
        // Monotonic for the newest bits too: a stale declaration
        // (flags3 zero) never clears WebRTC extras, direct
        // text, direct media or direct media stream v2 capable.
        assertThat(harness.peerDao.peers[BOB]!!.webrtcExtrasCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.directTextCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.directMediaCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.directMediaStreamV2Capable).isTrue()
    }

    @Test
    fun `announce back request fires even when fully announced`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = true,
            avatarMmsAnnounced = true,
            groupLeaveAnnounced = true,
            groupRejoinAnnounced = true,
            transferKeyAnnounced = true,
            compactMediaKeyAnnounced = true,
            compactBinaryAnnounced = true,
            compactBinaryCapable = true,
            slimTransferAnnounced = true,
            slimTransferCapable = true,
            handshakeChannel = "DATA_SMS",
            latest = Harness.LatestCapabilitySeed(
                disappearingAnnounced = true,
                disappearingCapable = true,
                webrtcExtrasAnnounced = true,
                webrtcExtrasCapable = true,
                directTextAnnounced = true,
                directTextCapable = true,
                directMediaAnnounced = true,
                directMediaCapable = true,
                directMediaStreamV2Announced = true,
                directMediaStreamV2Capable = true,
            ),
        )
        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                compactBinaryCapable = true,
            ),
            announceBackRequested = true,
        )
        assertThat(harness.sender.sent).hasSize(1)
        val decoded = E2eHandshake.decode(harness.sender.sent[0].data)
            as E2eHandshake.HandshakePacket.Capability
        assertThat(decoded.announceBackRequested).isFalse()
    }

    @Test
    fun `announceIfNeeded re-fires for a round-48 peer with only the media flag set`() = runTest {
        val harness = Harness()
        harness.seedPeer(mediaAnnounced = true, groupAnnounced = false, handshakeChannel = "DATA_SMS")

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.groupAnnounced).isTrue()
    }

    @Test
    fun `announceIfNeeded re-fires for a round-49 peer with only the media and group flags set`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = false,
            handshakeChannel = "DATA_SMS",
        )

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.groupMediaAnnounced).isTrue()
    }

    @Test
    fun `announceIfNeeded is a no-op for a non-ENCRYPTED peer`() = runTest {
        val harness = Harness()
        harness.seedPeer(state = E2ePeerState.PROBING)

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isFalse()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).isEmpty()
    }

    @Test
    fun `announceIfNeeded is a no-op for an unknown peer`() = runTest {
        val harness = Harness()
        // No peer row at all: state reads UNKNOWN.

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isFalse()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).isEmpty()
    }

    @Test
    fun `announceIfNeeded sends nothing to a blocked peer`() = runTest {
        val harness = Harness(blocked = setOf(BOB))
        harness.seedPeer()

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isFalse()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).isEmpty()
        assertThat(harness.peerDao.peers[BOB]!!.mediaAnnounced).isFalse()
        verify(exactly = 1) {
            harness.recorder.recordEvent(
                "e2e-capability-blocked",
                "Capability declaration refused for $BOB: number is blocked.",
            )
        }
        verify(exactly = 0) { harness.recorder.recordEvent("e2e-capability-sent", any()) }
    }

    @Test
    fun `a radio refusal leaves the announced flag clear for the next retry`() = runTest {
        val harness = Harness(sender = RecordingDataSmsSender(result = false))
        harness.seedPeer(handshakeChannel = "DATA_SMS")

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isFalse()
        assertThat(harness.peerDao.peers[BOB]!!.mediaAnnounced).isFalse()
        assertThat(harness.peerDao.peers[BOB]!!.webrtcExtrasAnnounced).isFalse()
        assertThat(harness.peerDao.peers[BOB]!!.directMediaStreamV2Announced).isFalse()
        verify(exactly = 1) {
            harness.recorder.recordEvent(
                "e2e-capability-send-failed",
                "Capability declaration refused by radio for $BOB on every attempted channel.",
            )
        }
        verify(exactly = 0) { harness.recorder.recordEvent("e2e-capability-sent", any()) }
    }

    @Test
    fun `announceNow re-announces even when already announced`() = runTest {
        val harness = Harness()
        harness.seedPeer(mediaAnnounced = true, handshakeChannel = "DATA_SMS")

        val sent = harness.manager.announceNow(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
    }

    @Test
    fun `announceNow still requires ENCRYPTED`() = runTest {
        val harness = Harness()
        harness.seedPeer(state = E2ePeerState.UNKNOWN)

        val sent = harness.manager.announceNow(BOB, SUB_ID, NOW)

        assertThat(sent).isFalse()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).isEmpty()
    }

    @Test
    fun `onDeclarationReceived marks the peer capable and announces back`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(BOB, SUB_ID, NOW)

        assertThat(harness.peerDao.peers[BOB]!!.mediaCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.groupCapable).isFalse()
        assertThat(harness.peerDao.peers[BOB]!!.groupMediaCapable).isFalse()
        assertThat(harness.sender.sentTexts).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.mediaAnnounced).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.groupAnnounced).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.groupMediaAnnounced).isTrue()
        // The receipt itself is recorded once, by the handler —
        // the manager writes only the announce-back send.
        verify(exactly = 0) { harness.recorder.recordEvent("e2e-capability-received", any()) }
        val sentMessage = slot<String>()
        verify(exactly = 1) {
            harness.recorder.recordEvent("e2e-capability-sent", capture(sentMessage))
        }
        assertThat(sentMessage.captured).contains("channel=TEXT_SMS")
    }

    @Test
    fun `onDeclarationReceived records a group-media declaration`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                mediaCapable = true,
                groupCapable = true,
                groupMediaCapable = true,
            ),
        )

        assertThat(harness.peerDao.peers[BOB]!!.mediaCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.groupCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.groupMediaCapable).isTrue()
        // The receipt itself is recorded once, by the handler —
        // the manager writes only the announce-back send.
        verify(exactly = 0) { harness.recorder.recordEvent("e2e-capability-received", any()) }
    }

    @Test
    fun `onDeclarationReceived does not announce back when not ENCRYPTED`() = runTest {
        val harness = Harness()
        // PROBING: we sent the bundle, the session does not exist
        // yet — the declaration is recorded, but the announce-back
        // waits for the session (the pre-key arrival announces).
        harness.seedPeer(state = E2ePeerState.PROBING, handshakeChannel = "DATA_SMS")

        harness.manager.onDeclarationReceived(BOB, SUB_ID, NOW)

        assertThat(harness.peerDao.peers[BOB]!!.mediaCapable).isTrue()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).isEmpty()
    }

    @Test
    fun `onDeclarationReceived does not announce back when already announced`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = true,
            avatarMmsAnnounced = true,
            groupLeaveAnnounced = true,
            groupRejoinAnnounced = true,
            transferKeyAnnounced = true,
            compactMediaKeyAnnounced = true,
            compactBinaryAnnounced = true,
            slimTransferAnnounced = true,
            handshakeChannel = "DATA_SMS",
            latest = Harness.LatestCapabilitySeed(
                disappearingAnnounced = true,
                webrtcExtrasAnnounced = true,
                directTextAnnounced = true,
                directMediaAnnounced = true,
                directMediaStreamV2Announced = true,
            ),
        )

        harness.manager.onDeclarationReceived(BOB, SUB_ID, NOW)

        assertThat(harness.peerDao.peers[BOB]!!.mediaCapable).isTrue()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).isEmpty()
    }

    @Test
    fun `onDeclarationReceived creates the peer row when none exists`() = runTest {
        val harness = Harness()
        // No peer row: the declaration is the first contact.
        // The announce-back is gated on ENCRYPTED, so nothing
        // goes out — but the capability is recorded.

        harness.manager.onDeclarationReceived(BOB, SUB_ID, NOW)

        assertThat(harness.peerDao.peers[BOB]).isNotNull()
        assertThat(harness.peerDao.peers[BOB]!!.mediaCapable).isTrue()
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).isEmpty()
    }

    @Test
    fun `announceIfNeeded re-fires for a peer announced before chunk recovery`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = false,
            handshakeChannel = "DATA_SMS",
        )

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.chunkRecoveryAnnounced).isTrue()
    }

    @Test
    fun `onDeclarationReceived records a chunk-recovery declaration`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                mediaCapable = true,
                groupCapable = true,
                groupMediaCapable = true,
                chunkRecoveryCapable = true,
            ),
        )

        assertThat(harness.peerDao.peers[BOB]!!.chunkRecoveryCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.chunkRecoveryAnnounced).isTrue()
    }

    @Test
    fun `announceIfNeeded re-fires for a peer announced before edit-delete`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = false,
            handshakeChannel = "DATA_SMS",
        )

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.editDeleteAnnounced).isTrue()
    }

    @Test
    fun `onDeclarationReceived records an edit-delete declaration`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                mediaCapable = true,
                groupCapable = true,
                groupMediaCapable = true,
                chunkRecoveryCapable = true,
                editDeleteCapable = true,
            ),
        )

        assertThat(harness.peerDao.peers[BOB]!!.editDeleteCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.editDeleteAnnounced).isTrue()
    }

    @Test
    fun `announceIfNeeded re-fires for a peer announced before media-delete`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = false,
            handshakeChannel = "DATA_SMS",
        )

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.mediaDeleteAnnounced).isTrue()
    }

    @Test
    fun `onDeclarationReceived records a media-delete declaration`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                mediaCapable = true,
                groupCapable = true,
                groupMediaCapable = true,
                chunkRecoveryCapable = true,
                editDeleteCapable = true,
                mediaDeleteCapable = true,
                avatarMmsCapable = true,
            ),
        )

        assertThat(harness.peerDao.peers[BOB]!!.mediaDeleteCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.mediaDeleteAnnounced).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.avatarMmsCapable).isTrue()
        assertThat(harness.peerDao.peers[BOB]!!.avatarMmsAnnounced).isTrue()
    }

    @Test
    fun `declaration channel is recorded and announce-back uses it only`() = runTest {
        // 2026-12-17 +6 Handshake: with no recorded channel
        // the announce-back paid BOTH channels (2 segments)
        // per peer. The declaration arrived on data SMS, so
        // that channel is proven: record it, answer once.
        val harness = Harness()
        harness.seedPeer(handshakeChannel = null)

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            channel = HandshakeChannel.DATA_SMS,
        )

        assertThat(harness.peerDao.peers[BOB]!!.handshakeChannel)
            .isEqualTo("DATA_SMS")
        assertThat(harness.sender.sent).hasSize(1)
        assertThat(harness.sender.sentTexts).isEmpty()
    }

    @Test
    fun `declaration never overwrites a recorded channel`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            channel = HandshakeChannel.DATA_SMS,
        )

        assertThat(harness.peerDao.peers[BOB]!!.handshakeChannel)
            .isEqualTo("TEXT_SMS")
        assertThat(harness.sender.sent).isEmpty()
        assertThat(harness.sender.sentTexts).hasSize(1)
    }

    @Test
    fun `announceIfNeeded re-fires for a peer announced before webrtc extras`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = true,
            avatarMmsAnnounced = true,
            groupLeaveAnnounced = true,
            groupRejoinAnnounced = true,
            transferKeyAnnounced = true,
            compactMediaKeyAnnounced = true,
            compactBinaryAnnounced = true,
            slimTransferAnnounced = true,
            handshakeChannel = "DATA_SMS",
            latest = Harness.LatestCapabilitySeed(
                disappearingAnnounced = true,
                webrtcExtrasAnnounced = false,
            ),
        )

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        val decoded = E2eHandshake.decode(harness.sender.sent[0].data)
            as E2eHandshake.HandshakePacket.Capability
        assertThat(decoded.webrtcExtrasCapable).isTrue()
        // Announced marks only after the accepted send above.
        assertThat(harness.peerDao.peers[BOB]!!.webrtcExtrasAnnounced).isTrue()
    }

    @Test
    fun `onDeclarationReceived records a webrtc extras declaration`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                mediaCapable = true,
                webrtcExtrasCapable = true,
            ),
        )

        assertThat(harness.peerDao.peers[BOB]!!.webrtcExtrasCapable).isTrue()
        // The announce-back carries flags3 and marks announced.
        assertThat(harness.sender.sentTexts).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.webrtcExtrasAnnounced).isTrue()
    }

    @Test
    fun `onDeclarationReceived records a direct text declaration`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                mediaCapable = true,
                webrtcExtrasCapable = true,
                directTextCapable = true,
            ),
        )

        assertThat(harness.peerDao.peers[BOB]!!.directTextCapable).isTrue()
        // The announce-back carries flags3 bit 1 and marks announced.
        assertThat(harness.sender.sentTexts).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.directTextAnnounced).isTrue()
    }

    @Test
    fun `announceIfNeeded re-fires for a peer announced before direct media stream v2`() = runTest {
        val harness = Harness()
        harness.seedPeer(
            mediaAnnounced = true,
            groupAnnounced = true,
            groupMediaAnnounced = true,
            chunkRecoveryAnnounced = true,
            editDeleteAnnounced = true,
            mediaDeleteAnnounced = true,
            avatarMmsAnnounced = true,
            groupLeaveAnnounced = true,
            groupRejoinAnnounced = true,
            transferKeyAnnounced = true,
            compactMediaKeyAnnounced = true,
            compactBinaryAnnounced = true,
            slimTransferAnnounced = true,
            handshakeChannel = "DATA_SMS",
            latest = Harness.LatestCapabilitySeed(
                disappearingAnnounced = true,
                webrtcExtrasAnnounced = true,
                directTextAnnounced = true,
                directMediaAnnounced = true,
                directMediaStreamV2Announced = false,
            ),
        )

        val sent = harness.manager.announceIfNeeded(BOB, SUB_ID, NOW)

        assertThat(sent).isTrue()
        assertThat(harness.sender.sent).hasSize(1)
        val decoded = E2eHandshake.decode(harness.sender.sent[0].data)
            as E2eHandshake.HandshakePacket.Capability
        assertThat(decoded.directMediaStreamV2Capable).isTrue()
        // Announced marks only after the accepted send above.
        assertThat(harness.peerDao.peers[BOB]!!.directMediaStreamV2Announced).isTrue()
    }

    @Test
    fun `onDeclarationReceived records a direct media stream v2 declaration`() = runTest {
        val harness = Harness()
        harness.seedPeer(handshakeChannel = "TEXT_SMS")

        harness.manager.onDeclarationReceived(
            BOB,
            SUB_ID,
            NOW,
            declared = DeclaredCapabilities(
                mediaCapable = true,
                webrtcExtrasCapable = true,
                directTextCapable = true,
                directMediaCapable = true,
                directMediaStreamV2Capable = true,
            ),
        )

        assertThat(harness.peerDao.peers[BOB]!!.directMediaStreamV2Capable).isTrue()
        // The announce-back carries flags3 bit 3 and marks announced.
        assertThat(harness.sender.sentTexts).hasSize(1)
        assertThat(harness.peerDao.peers[BOB]!!.directMediaStreamV2Announced).isTrue()
    }
}
