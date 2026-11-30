/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2eNoticeEntity
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.e2e.E2eSafetyNumber
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Round 42 — the E2E sync glue: the safety-number derivation reuse
 * (the desktop number is byte-identical to the phone's), the
 * never-create-an-identity gate, the wire mapping (lowercase
 * states/kinds, decimal-string ids).
 *
 * Strict MockK collaborators: the peer store, the account, the
 * notice store, the probe manager and the conversation lookup are
 * all stubbed, so each test pins the glue's own decision — not the
 * stack beneath it (which has its own tests).
 */
class RepositoryE2eSyncSourceTest {

    @Test fun `safetyNumbers derives the same number as the verification sheet`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val ours = ourKeys()
        coEvery { harness.peers.allPeers() } returns listOf(peer())
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } returns ours

        val numbers = harness.source.safetyNumbers()

        assertThat(numbers).hasSize(1)
        assertThat(numbers[0].address).isEqualTo(ALICE)
        assertThat(numbers[0].state).isEqualTo("encrypted")
        assertThat(numbers[0].verified).isFalse()
        // The reuse proof: the synced string equals the canonical
        // derivation for the same keys — the same function the
        // verification sheet calls, so the desktop shows
        // byte-identical numbers to the phone.
        val expected = E2eSafetyNumber.derive(
            ours.curve25519,
            ByteArray(32) { (it + 32).toByte() },
            ours.ed25519,
            ByteArray(32) { (it + 96).toByte() },
        )
        assertThat(numbers[0].safetyNumber).isEqualTo(expected)
    }

    @Test fun `safetyNumbers maps every peer state to its lowercase wire string`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.peers.allPeers() } returns listOf(
            peer(address = ALICE, state = E2ePeerState.ENCRYPTED),
            peer(address = BOB, state = E2ePeerState.NOT_RELAY, curveKey = null, edKey = null),
            peer(address = "+33123456789", state = E2ePeerState.PROBING, curveKey = null, edKey = null),
            peer(address = "+33987654321", state = E2ePeerState.UNKNOWN, curveKey = null, edKey = null),
        )
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } returns ourKeys()

        val numbers = harness.source.safetyNumbers()

        assertThat(numbers.map { it.state })
            .containsExactly("encrypted", "not_relay", "probing", "unknown")
    }

    @Test fun `safetyNumbers never loads our keys when no peer holds keys`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.peers.allPeers() } returns listOf(
            peer(state = E2ePeerState.UNKNOWN, curveKey = null, edKey = null),
            peer(address = BOB, state = E2ePeerState.PROBING, curveKey = null, edKey = null),
        )

        val numbers = harness.source.safetyNumbers()

        assertThat(numbers.map { it.safetyNumber }).containsExactly(null, null)
        // The identity gate: neither the account read nor the key
        // load runs — sync must never create an identity.
        coVerify(exactly = 0) { harness.accounts.hasAccount() }
        coVerify(exactly = 0) { harness.accounts.identityKeys() }
    }

    @Test fun `safetyNumbers never creates an identity when no account exists`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.peers.allPeers() } returns listOf(peer())
        coEvery { harness.accounts.hasAccount() } returns false

        val numbers = harness.source.safetyNumbers()

        // The peer holds keys but we hold no account (an
        // inconsistent store): the number stays null, and the
        // account-creating load never runs.
        assertThat(numbers[0].safetyNumber).isNull()
        coVerify(exactly = 0) { harness.accounts.identityKeys() }
    }

    @Test fun `safetyNumbers degrades to null numbers when our keys are unreadable`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.peers.allPeers() } returns listOf(peer())
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } throws IllegalStateException("keystore unhappy")

        val numbers = harness.source.safetyNumbers()

        // A Keystore failure must not fail the sync: the peer
        // still syncs with its state + verified flag.
        assertThat(numbers).hasSize(1)
        assertThat(numbers[0].state).isEqualTo("encrypted")
        assertThat(numbers[0].safetyNumber).isNull()
    }

    @Test fun `observeSafetyNumbers derives on every emission`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.peers.observeAllPeers() } returns flowOf(listOf(peer(verified = true)))
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } returns ourKeys()

        var emitted = 0
        harness.source.observeSafetyNumbers().collect { numbers ->
            emitted++
            assertThat(numbers).hasSize(1)
            assertThat(numbers[0].verified).isTrue()
            assertThat(numbers[0].safetyNumber).isNotNull()
        }
        assertThat(emitted).isEqualTo(1)
    }

    // ---- Round 48 — canonical-address dedup at the sync boundary ----

    @Test fun `safetyNumbers dedupes a legacy +1 row and its canonical row into one peer`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val ours = ourKeys()
        // The DAO's ORDER BY address ASC puts "+1…" first — the
        // shape that used to make the desktop resolve the keyless
        // legacy row and show "No safety number yet" for an
        // encrypted peer (device-proven 2026-11-23).
        coEvery { harness.peers.allPeers() } returns listOf(
            peer(
                address = "+16108423232",
                curveKey = null,
                edKey = null,
                verified = false,
                updatedAt = NOW,
            ),
            peer(
                address = "6108423232",
                verified = true,
                updatedAt = NOW + 1_000,
            ),
        )
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } returns ours

        val numbers = harness.source.safetyNumbers()

        assertThat(numbers).hasSize(1)
        assertThat(numbers[0].address).isEqualTo("6108423232")
        assertThat(numbers[0].verified).isTrue()
        val expected = E2eSafetyNumber.derive(
            ours.curve25519,
            ByteArray(32) { (it + 32).toByte() },
            ours.ed25519,
            ByteArray(32) { (it + 96).toByte() },
        )
        assertThat(numbers[0].safetyNumber).isEqualTo(expected)
    }

    @Test fun `safetyNumbers leaves a single canonical row unchanged`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val ours = ourKeys()
        coEvery { harness.peers.allPeers() } returns listOf(
            peer(address = "6108423232", verified = true),
        )
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } returns ours

        val numbers = harness.source.safetyNumbers()

        // The dedup is a no-op for a peer with one row: same
        // address, number and verified flag as before.
        assertThat(numbers).hasSize(1)
        assertThat(numbers[0].address).isEqualTo("6108423232")
        assertThat(numbers[0].verified).isTrue()
        val expected = E2eSafetyNumber.derive(
            ours.curve25519,
            ByteArray(32) { (it + 32).toByte() },
            ours.ed25519,
            ByteArray(32) { (it + 96).toByte() },
        )
        assertThat(numbers[0].safetyNumber).isEqualTo(expected)
    }

    @Test fun `safetyNumbers keeps distinct peers as separate entries`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.peers.allPeers() } returns listOf(
            peer(address = ALICE),
            peer(address = BOB, verified = true),
        )
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } returns ourKeys()

        val numbers = harness.source.safetyNumbers()

        assertThat(numbers).hasSize(2)
        assertThat(numbers.map { it.address }).containsExactly(ALICE, BOB).inOrder()
        assertThat(numbers.map { it.verified }).containsExactly(false, true).inOrder()
        assertThat(numbers[0].safetyNumber).isNotNull()
        assertThat(numbers[1].safetyNumber).isNotNull()
    }

    @Test fun `safetyNumbers prefers the most recently updated row when both hold keys`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val ours = ourKeys()
        val oldCurve = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val oldEd = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 16).toByte() })
        coEvery { harness.peers.allPeers() } returns listOf(
            peer(
                address = "+16108423232",
                curveKey = oldCurve,
                edKey = oldEd,
                verified = false,
                updatedAt = NOW,
            ),
            peer(
                address = "6108423232",
                verified = true,
                updatedAt = NOW + 1_000,
            ),
        )
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } returns ours

        val numbers = harness.source.safetyNumbers()

        // Both rows hold keys, so the tie-break is recency: the
        // newer canonical row's number + verified flag win.
        assertThat(numbers).hasSize(1)
        assertThat(numbers[0].address).isEqualTo("6108423232")
        assertThat(numbers[0].verified).isTrue()
        val expected = E2eSafetyNumber.derive(
            ours.curve25519,
            ByteArray(32) { (it + 32).toByte() },
            ours.ed25519,
            ByteArray(32) { (it + 96).toByte() },
        )
        assertThat(numbers[0].safetyNumber).isEqualTo(expected)
    }

    @Test fun `observeSafetyNumbers dedupes on every emission too`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.peers.observeAllPeers() } returns flowOf(
            listOf(
                peer(
                    address = "+16108423232",
                    curveKey = null,
                    edKey = null,
                    verified = false,
                    updatedAt = NOW,
                ),
                peer(
                    address = "6108423232",
                    verified = true,
                    updatedAt = NOW + 1_000,
                ),
            ),
        )
        coEvery { harness.accounts.hasAccount() } returns true
        coEvery { harness.accounts.identityKeys() } returns ourKeys()

        var emitted = 0
        harness.source.observeSafetyNumbers().collect { numbers ->
            emitted++
            assertThat(numbers).hasSize(1)
            assertThat(numbers[0].address).isEqualTo("6108423232")
            assertThat(numbers[0].verified).isTrue()
            assertThat(numbers[0].safetyNumber).isNotNull()
        }
        assertThat(emitted).isEqualTo(1)
    }

    @Test fun `notices maps kinds to lowercase wire strings and ids to decimal strings`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.notices.allNotices() } returns listOf(
            E2eNoticeEntity(id = 12, conversationId = 123, kind = E2eNoticeKind.ACTIVATED, date = NOW),
            E2eNoticeEntity(id = 13, conversationId = 123, kind = E2eNoticeKind.KEY_CHANGED, date = NOW + 1),
            E2eNoticeEntity(id = 14, conversationId = 456, kind = E2eNoticeKind.KEY_CHANGED_VERIFIED, date = NOW + 2),
            E2eNoticeEntity(id = 15, conversationId = 456, kind = E2eNoticeKind.DEACTIVATED, date = NOW + 3),
        )

        val result = harness.source.notices()

        assertThat(result.map { it.id }).containsExactly("12", "13", "14", "15").inOrder()
        assertThat(result.map { it.conversationId })
            .containsExactly("123", "123", "456", "456").inOrder()
        assertThat(result.map { it.kind })
            .containsExactly("activated", "key_changed", "key_changed_verified", "deactivated")
            .inOrder()
        assertThat(result.map { it.date })
            .containsExactly(NOW, NOW + 1, NOW + 2, NOW + 3).inOrder()
    }

    @Test fun `observeNotices maps on every emission`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.notices.observeAllNotices() } returns flowOf(
            listOf(
                E2eNoticeEntity(id = 12, conversationId = 123, kind = E2eNoticeKind.ACTIVATED, date = NOW),
            ),
        )

        var emitted = 0
        harness.source.observeNotices().collect { result ->
            emitted++
            assertThat(result).hasSize(1)
            assertThat(result[0].kind).isEqualTo("activated")
        }
        assertThat(emitted).isEqualTo(1)
    }

    @Test fun `setVerified writes through to the peer store`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.peers.setVerified(any(), any(), any()) } returns Unit

        val result = harness.source.setVerified(ALICE, true)

        assertThat(result.ok).isTrue()
        coVerify(exactly = 1) { harness.peers.setVerified(ALICE, true, any()) }
    }
}
