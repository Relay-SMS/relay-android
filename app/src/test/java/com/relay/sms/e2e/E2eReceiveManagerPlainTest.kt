/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The plain-body / fallback half of the E2eReceiveManager receive path, split out of
 * E2eReceiveManagerTest in round 70 (Detekt LargeClass threshold 600): the plain-body
 * regression (§12.2), the peer-deleted-Relay fallback (round 41), and the
 * consecutive-plain override (round 48). The harness lives in E2eReceiveManagerHarness.
 *
 * Every test ends with a void assertion — JUnit silently skips a `@Test`
 * whose `runTest` body returns a value.
 */
class E2eReceiveManagerPlainTest {
    // ──────────────────────────── Plain-body regression (§12.2) ────────────────────────────

    @Test
    fun `ordinary texts never parse as fragments`() {
        assertThat(E2eWireFormat.parseFragment("Your code is 123456")).isNull()
        assertThat(E2eWireFormat.parseFragment("Reacted ❤️ to «Hello»")).isNull()
        assertThat(E2eWireFormat.parseFragment("RLY1:")).isNull()
        assertThat(E2eWireFormat.parseFragment("RLY1:zzz")).isNull()
        assertThat(E2eWireFormat.parseFragment("RLY1:abcdef:01/01:")).isNull()
        assertThat(E2eWireFormat.parseFragment("RLY1:abcdef:03/02:AAAA")).isNull()
        assertThat(E2eWireFormat.parseFragment("rly1:abcdef:01/01:AAAA")).isNull()
        assertThat(E2eWireFormat.parseFragment("")).isNull()
    }

    // ──────────────────── Peer-deleted-Relay fallback (round 41) ────────────────────
    // MMS has no test here: it never reaches onPlainSmsReceived — the MMS
    // receivers (TraitementMmsRecu / MmsWapPushReceiver / MmsDownloadedReceiver)
    // never reference E2eReceiveManager, so the exclusion is structural.

    @Test
    fun `a plain SMS from an encrypted peer downgrades to unknown and re-probes`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Long-encrypted (2 h), and our first encrypted send was 90
        // minutes ago — past the round-47 grace window, so the
        // fallback fires exactly as before.
        harness.seedEncryptedPeer(verified = true, updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS)
        coEvery { harness.messageDao.firstOutgoingEncryptedSince(any(), any()) } returns
            RECV_NOW - 90 * 60 * 1000L

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        // UNKNOWN, not NOT_RELAY — the re-probe must still be able to go out.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.UNKNOWN)
        // The verified flag clears, as on a key change.
        assertThat(harness.peerDao.peers[RECV_BOB]?.verified).isFalse()
        assertThat(harness.noticeDao.notices).hasSize(1)
        assertThat(harness.noticeDao.notices.single().kind).isEqualTo(E2eNoticeKind.DEACTIVATED)
        assertThat(harness.noticeDao.notices.single().conversationId).isEqualTo(RECV_CONV_ID)
        verify(exactly = 1) { harness.probeManager.reprobeAfterPeerLeft(RECV_BOB, 3) }
    }

    @Test
    fun `a plain SMS from a peer with no row does nothing`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // No peer row: UNKNOWN by default.

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        // No row is created, no notice, no re-probe.
        assertThat(harness.peerDao.peers).isEmpty()
        assertThat(harness.noticeDao.notices).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
    }

    @Test
    fun `a plain SMS from a probing peer does nothing`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.peerDao.peers[RECV_BOB] = E2ePeerEntity(
            address = RECV_BOB,
            state = E2ePeerState.PROBING,
            updatedAt = RECV_NOW,
        )

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.PROBING)
        assertThat(harness.noticeDao.notices).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
    }

    @Test
    fun `an encrypted message from an encrypted peer does not downgrade`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.feed(harness.bobFragments("first"))
        // Established: ENCRYPTED + the one-time ACTIVATED notice.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        harness.noticeDao.notices.clear()

        harness.feed(harness.bobFragments("second", messageId = "d4e5f6"))

        // Still encrypted, no DEACTIVATED notice, no peer-left re-probe.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.noticeDao.notices).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
    }

    // ──────── Round 70: self-heal on a decrypt of an existing session ────────
    // Lives here, not in E2eReceiveManagerTest: that file sits at 591
    // lines and these two tests would push it back over Detekt's
    // LargeClass threshold (600) — the reason for the round-70 split.

    @Test
    fun `a decrypt on an existing session heals a desynced peer state back to encrypted`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.feed(harness.bobFragments("first"))
        // Established: ENCRYPTED + the one-time ACTIVATED notice.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        harness.noticeDao.notices.clear()
        // The desync: the session is live, but the peer row says
        // PROBING — the state a manual retry leaves behind when
        // the bundle was ignored as a duplicate.
        harness.peerDao.peers[RECV_BOB] = E2ePeerEntity(
            address = RECV_BOB,
            state = E2ePeerState.PROBING,
            updatedAt = RECV_NOW,
        )

        harness.feed(harness.bobFragments("second", messageId = "d4e5f6"))

        // The message still lands, decrypted.
        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = "second",
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
        // Self-healed: back to ENCRYPTED, with no second ACTIVATED
        // notice (the activation already happened) and no retry —
        // the session was never new.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.noticeDao.notices).isEmpty()
        coVerify(exactly = 1) { harness.handshakeHandler.retryDecryptFailed(RECV_BOB) }
    }

    @Test
    fun `a decrypt on an existing session leaves an already-encrypted peer untouched`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.feed(harness.bobFragments("first"))
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        harness.noticeDao.notices.clear()
        // Age the row so a redundant setState would be visible.
        harness.peerDao.peers[RECV_BOB] = E2ePeerEntity(
            address = RECV_BOB,
            state = E2ePeerState.ENCRYPTED,
            updatedAt = RECV_NOW - 60 * 1000L,
        )

        harness.feed(harness.bobFragments("second", messageId = "d4e5f6"))

        // Still encrypted, same clock (no state churn), no notice.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.peerDao.peers[RECV_BOB]?.updatedAt).isEqualTo(RECV_NOW - 60 * 1000L)
        assertThat(harness.noticeDao.notices).isEmpty()
    }

    @Test
    fun `a plain SMS from a freshly encrypted peer does not downgrade`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Round 46 — grace guard: encrypted 5 minutes ago, so the peer
        // may not have flipped yet (it needs our first encrypted
        // message to build its session); the plain reply is expected.
        // Round 47: we never sent encrypted (the default stub returns
        // null), so the 24-hour never-sent backstop applies — and 5
        // minutes is far inside it.
        harness.seedEncryptedPeer(verified = true, updatedAt = RECV_NOW - 5 * 60 * 1000L)

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        // Nothing changes: state, verified flag, notices, re-probe.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.peerDao.peers[RECV_BOB]?.verified).isTrue()
        assertThat(harness.noticeDao.notices).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
    }

    @Test
    fun `a plain SMS at the exact grace edge fires the fallback`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Boundary: our first encrypted send was exactly the grace
        // window ago, and the guard is a strict `<` — so the window
        // has expired and the fallback fires, as for a long-encrypted
        // peer. (Round 47: the edge moved from the establishment to
        // the first encrypted send.)
        harness.seedEncryptedPeer(
            verified = true,
            updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS,
        )
        coEvery { harness.messageDao.firstOutgoingEncryptedSince(any(), any()) } returns
            RECV_NOW - E2eReceiveManager.DEACTIVATED_GRACE_MS

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.UNKNOWN)
        assertThat(harness.peerDao.peers[RECV_BOB]?.verified).isFalse()
        assertThat(harness.noticeDao.notices).hasSize(1)
        assertThat(harness.noticeDao.notices.single().kind).isEqualTo(E2eNoticeKind.DEACTIVATED)
        verify(exactly = 1) { harness.probeManager.reprobeAfterPeerLeft(RECV_BOB, 3) }
    }

    @Test
    fun `a second plain SMS after the fallback triggers nothing more`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Long-encrypted (2 h), first encrypted send 90 minutes ago:
        // past the round-47 grace window, so the first plain SMS fires
        // the fallback.
        harness.seedEncryptedPeer(updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS)
        coEvery { harness.messageDao.firstOutgoingEncryptedSince(any(), any()) } returns
            RECV_NOW - 90 * 60 * 1000L

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        // One notice, one re-probe: the state gate dedupes.
        assertThat(harness.noticeDao.notices).hasSize(1)
        verify(exactly = 1) { harness.probeManager.reprobeAfterPeerLeft(RECV_BOB, 3) }
    }

    @Test
    fun `a plain SMS minutes after our first encrypted send does not downgrade`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Round 47 — the 2026-11-23 case: established 62 minutes ago
        // (past the OLD grace window), but our first encrypted send
        // went out 1 minute ago — the peer may not have flipped yet,
        // so the plain reply is expected, not proof the peer lost
        // Relay.
        harness.seedEncryptedPeer(
            verified = true,
            updatedAt = RECV_NOW - 62 * 60 * 1000L,
        )
        coEvery { harness.messageDao.firstOutgoingEncryptedSince(any(), any()) } returns
            RECV_NOW - 60 * 1000L

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        // Nothing changes: state, verified flag, notices, re-probe.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.peerDao.peers[RECV_BOB]?.verified).isTrue()
        assertThat(harness.noticeDao.notices).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
    }

    @Test
    fun `a plain SMS with no encrypted send ever does not downgrade within a day`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Round 47 — established 2 hours ago, but we never sent
        // encrypted (the default stub returns null): the peer cannot
        // have flipped yet, so the plain message is expected.
        harness.seedEncryptedPeer(updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS)

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.noticeDao.notices).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
    }

    @Test
    fun `a plain SMS with no encrypted send ever downgrades after a day`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Round 47 — the backstop: established 25 hours ago and we
        // never sent encrypted, so the exchange is stale — downgrading
        // restarts it via the re-probe.
        harness.seedEncryptedPeer(
            updatedAt = RECV_NOW - E2eReceiveManager.DEACTIVATED_NEVER_SENT_MS - 60 * 60 * 1000L,
        )

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.UNKNOWN)
        assertThat(harness.noticeDao.notices).hasSize(1)
        assertThat(harness.noticeDao.notices.single().kind).isEqualTo(E2eNoticeKind.DEACTIVATED)
        verify(exactly = 1) { harness.probeManager.reprobeAfterPeerLeft(RECV_BOB, 3) }
    }

    @Test
    fun `a pre-key message after a deactivation records a second ACTIVATED notice`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // First establishment: one ACTIVATED notice.
        harness.feed(harness.bobFragments("first"))
        assertThat(harness.noticeDao.notices.filter { it.kind == E2eNoticeKind.ACTIVATED })
            .hasSize(1)
        // The peer-left fallback tore the session down (state + notice).
        harness.peers.setState(RECV_BOB, E2ePeerState.UNKNOWN, RECV_NOW)
        E2eNoticeStore(harness.noticeDao).record(RECV_CONV_ID, E2eNoticeKind.DEACTIVATED, RECV_NOW)

        // A pre-key message from a fresh identity re-establishes.
        harness.feed(harness.bobFragments("second", bob = harness.bob2Crypto, messageId = "d4e5f6"))

        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.noticeDao.notices.filter { it.kind == E2eNoticeKind.ACTIVATED })
            .hasSize(2)
        assertThat(harness.noticeDao.notices.map { it.kind }).containsExactly(
            E2eNoticeKind.ACTIVATED,
            E2eNoticeKind.DEACTIVATED,
            E2eNoticeKind.ACTIVATED,
        ).inOrder()
    }

    // ──────────── Consecutive-plain override (round 48) ────────────

    /** The fallback fired: UNKNOWN, verified cleared, one DEACTIVATED notice, one re-probe. */
    private fun assertDeactivated(harness: E2eReceiveManagerHarness) {
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.UNKNOWN)
        assertThat(harness.peerDao.peers[RECV_BOB]?.verified).isFalse()
        assertThat(harness.noticeDao.notices.filter { it.kind == E2eNoticeKind.DEACTIVATED }).hasSize(1)
        verify(exactly = 1) { harness.probeManager.reprobeAfterPeerLeft(RECV_BOB, 3) }
    }

    /** The fallback did not fire: still ENCRYPTED and verified, no DEACTIVATED notice, no re-probe. */
    private fun assertStillEncrypted(harness: E2eReceiveManagerHarness) {
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.peerDao.peers[RECV_BOB]?.verified).isTrue()
        assertThat(harness.noticeDao.notices.filter { it.kind == E2eNoticeKind.DEACTIVATED }).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
    }

    @Test
    fun `a third consecutive plain SMS fires the fallback inside the grace window`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Round 48 — the 2026-11-23 case: the peer switched default
        // SMS apps, but our first encrypted send went out 10 minutes
        // ago, so every plain reply falls inside the grace window.
        // One or two plain replies could be a race (in-flight before
        // the peer flipped); three in a row is a switch.
        harness.seedGracePeer()
        coEvery { harness.messageDao.countPlainIncomingSinceLastEncrypted(any(), any()) } returnsMany
            listOf(1, 2, 3)

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertDeactivated(harness)
    }

    @Test
    fun `one plain SMS inside the grace window does not fire the fallback`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.seedGracePeer()

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        // The default streak stub returns 1 — still inside the window.
        assertStillEncrypted(harness)
    }

    @Test
    fun `two plain SMS inside the grace window do not fire the fallback`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.seedGracePeer()
        coEvery { harness.messageDao.countPlainIncomingSinceLastEncrypted(any(), any()) } returnsMany
            listOf(1, 2)

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertStillEncrypted(harness)
    }

    @Test
    fun `an encrypted message from the peer resets the consecutive-plain count`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.seedGracePeer()
        // Two plain, then the peer sends encrypted (the streak
        // resets), then two more plain — still no fire. Only the
        // third plain after the reset fires.
        coEvery { harness.messageDao.countPlainIncomingSinceLastEncrypted(any(), any()) } returnsMany
            listOf(1, 2, 1, 2, 3)

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.feed(harness.bobFragments("still here", messageId = "b7c8d9"))
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        // 2 + 2 with an encrypted message in the middle: no fire.
        assertStillEncrypted(harness)

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        // The third plain after the reset fires.
        assertDeactivated(harness)
    }

    @Test
    fun `three consecutive plain SMS with no encrypted send ever still wait out the backstop`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Round 48 — the override applies only to the grace window:
        // when we never sent encrypted, the peer cannot have flipped
        // at all, so every plain message is expected no matter how
        // many arrive. The 24-hour backstop governs, not the count.
        harness.seedEncryptedPeer(updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS)
        coEvery { harness.messageDao.countPlainIncomingSinceLastEncrypted(any(), any()) } returns 3

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)
        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.noticeDao.notices).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
        // The backstop branch never consults the count at all.
        coVerify(exactly = 0) { harness.messageDao.countPlainIncomingSinceLastEncrypted(any(), any()) }
    }

    // ──────────── Encryption-state flap guard (round 70) ────────────
    // A successful decrypt of an EXISTING session never refreshed
    // the grace guard's clock (peer.updatedAt), so after the NPE
    // window the peer row looked days stale while the session was
    // live — and the next plain SMS fired DEACTIVATED within a
    // minute (blue for a second, then green). A recent encrypted
    // message from the peer now vetoes the flip: the session is
    // demonstrably live and the plain SMS is a race.

    @Test
    fun `a plain SMS while a recent encrypted message exists does not downgrade`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Long-encrypted (2 h), our first encrypted send 90 minutes
        // ago — past the grace window, so without the guard the
        // fallback would fire exactly as before.
        harness.seedEncryptedPeer(verified = true, updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS)
        coEvery { harness.messageDao.firstOutgoingEncryptedSince(any(), any()) } returns
            RECV_NOW - 90 * 60 * 1000L
        // But the peer sent encrypted 10 minutes ago: the session
        // is live, and this plain SMS is a race, not a switch.
        coEvery { harness.messageDao.newestEncryptedIncomingDate(any()) } returns
            RECV_NOW - 10 * 60 * 1000L

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertStillEncrypted(harness)
    }

    @Test
    fun `a plain SMS with only an old encrypted message still downgrades`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Same stale-clock setup as the test above, but the peer's
        // last encrypted message is 2 hours old — outside the grace
        // window, so the fallback fires as before.
        harness.seedEncryptedPeer(verified = true, updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS)
        coEvery { harness.messageDao.firstOutgoingEncryptedSince(any(), any()) } returns
            RECV_NOW - 90 * 60 * 1000L
        coEvery { harness.messageDao.newestEncryptedIncomingDate(any()) } returns
            RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertDeactivated(harness)
    }

    @Test
    fun `a plain SMS at the exact flap-guard edge downgrades`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Boundary: the peer's last encrypted message was exactly
        // the grace window ago, and the guard is a strict `<` — so
        // the window has expired and the fallback fires.
        harness.seedEncryptedPeer(verified = true, updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS)
        coEvery { harness.messageDao.firstOutgoingEncryptedSince(any(), any()) } returns
            RECV_NOW - 90 * 60 * 1000L
        coEvery { harness.messageDao.newestEncryptedIncomingDate(any()) } returns
            RECV_NOW - E2eReceiveManager.DEACTIVATED_GRACE_MS

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertDeactivated(harness)
    }
}
