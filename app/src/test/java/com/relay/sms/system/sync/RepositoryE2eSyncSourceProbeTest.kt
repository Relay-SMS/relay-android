/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.AttachmentEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.e2e.HandshakeChannel
import com.relay.sms.e2e.ProbeGate
import com.relay.sms.e2e.ProbeResult
import com.relay.sms.sync.ActionResult
import com.relay.sms.sync.SyncProtocol
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 42 + 48 — the probe-retry address resolution and the media-key
 * arrival signal of the E2E sync glue. Split from
 * RepositoryE2eSyncSourceTest when that class passed Detekt's LargeClass
 * limit; the harness lives in RepositoryE2eSyncSourceHarness.
 */
class RepositoryE2eSyncSourceProbeTest {

    @Test fun `retryProbe resolves the conversation by exact CSV and probes manually`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns
            conversation(CONVERSATION_ID, ALICE)
        coEvery {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        } returns ProbeResult.Sent()

        val result = harness.source.retryProbe(ALICE, null)

        assertThat(result.ok).isTrue()
        assertThat(result.budgetExhausted).isFalse()
        coVerify(exactly = 1) {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        }
        // The exact match wins — the identity fallback never runs.
        coVerify(exactly = 0) { harness.phoneIdentity.snapshot() }
    }

    @Test fun `retryProbe falls back to identity matching when the exact CSV misses`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns null
        coEvery { harness.conversations.snapshotOneToOneConversations() } returns listOf(
            conversation(CONVERSATION_ID, "0612345678"),
        )
        val snapshot = mockk<PhoneIdentity.Snapshot>()
        every { snapshot.matches("0612345678", ALICE) } returns true
        coEvery { harness.phoneIdentity.snapshot() } returns snapshot
        coEvery {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        } returns ProbeResult.Sent()

        val result = harness.source.retryProbe(ALICE, null)

        assertThat(result.ok).isTrue()
        coVerify(exactly = 1) {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        }
    }

    @Test fun `retryProbe answers unknown_conversation when no conversation exists`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns null
        coEvery { harness.conversations.snapshotOneToOneConversations() } returns emptyList()
        val snapshot = mockk<PhoneIdentity.Snapshot>()
        coEvery { harness.phoneIdentity.snapshot() } returns snapshot

        val result = harness.source.retryProbe(ALICE, null)

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION)
        coVerify(exactly = 0) { harness.probes.retryProbeDetailed(any(), any()) }
    }

    @Test fun `retryProbe answers send_failed when the probe could not go out`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns
            conversation(CONVERSATION_ID, ALICE)
        coEvery {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        } returns ProbeResult.SendFailed

        val result = harness.source.retryProbe(ALICE, null)

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.SEND_FAILED)
    }

    // ---- Desktop encryption-box update — method routing + result codes ----

    @Test fun `retryProbe with the alternate method sends the probe as a text SMS`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns
            conversation(CONVERSATION_ID, ALICE)
        coEvery {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.TEXT_SMS)
        } returns ProbeResult.Sent()

        val result = harness.source.retryProbe(ALICE, "alternate")

        assertThat(result.ok).isTrue()
        coVerify(exactly = 1) {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.TEXT_SMS)
        }
        coVerify(exactly = 0) {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        }
    }

    @Test fun `retryProbe with the standard method sends the probe as a data SMS`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns
            conversation(CONVERSATION_ID, ALICE)
        coEvery {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        } returns ProbeResult.Sent()

        val result = harness.source.retryProbe(ALICE, "standard")

        assertThat(result.ok).isTrue()
        coVerify(exactly = 1) {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        }
    }

    @Test fun `retryProbe with an unknown method falls back to the data SMS`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns
            conversation(CONVERSATION_ID, ALICE)
        coEvery {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        } returns ProbeResult.Sent()

        val result = harness.source.retryProbe(ALICE, "smoke-signal")

        assertThat(result.ok).isTrue()
        coVerify(exactly = 1) {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        }
    }

    @Test fun `retryProbe carries the budget flag when the send spent the last slot`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns
            conversation(CONVERSATION_ID, ALICE)
        coEvery {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        } returns ProbeResult.Sent(budgetExhausted = true)

        val result = harness.source.retryProbe(ALICE, null)

        assertThat(result.ok).isTrue()
        assertThat(result.budgetExhausted).isTrue()
    }

    @Test fun `retryProbe maps a missing conversation to unknown_conversation`() = runTest {
        val result = retryProbeResultFor(ProbeResult.Gated(ProbeGate.NoConversation))

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION)
        assertThat(result.message).isEqualTo("Conversation not found.")
    }

    @Test fun `retryProbe maps a group conversation to not_one_to_one`() = runTest {
        val result = retryProbeResultFor(ProbeResult.Gated(ProbeGate.NotOneToOne))

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.NOT_ONE_TO_ONE)
    }

    @Test fun `retryProbe maps an unprobeable address to invalid_address`() = runTest {
        val result = retryProbeResultFor(ProbeResult.Gated(ProbeGate.InvalidAddress))

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.INVALID_ADDRESS)
    }

    @Test fun `retryProbe maps a blocked number to blocked`() = runTest {
        val result = retryProbeResultFor(ProbeResult.Gated(ProbeGate.Blocked))

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.BLOCKED)
    }

    @Test fun `retryProbe maps an encrypted peer to already_encrypted`() = runTest {
        val result = retryProbeResultFor(ProbeResult.Gated(ProbeGate.AlreadyEncrypted))

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.ALREADY_ENCRYPTED)
    }

    @Test fun `retryProbe maps an exhausted budget to rate_limited`() = runTest {
        // Unreachable from a manual retry (the budget is lifted
        // there) — the mapping is total anyway.
        val result = retryProbeResultFor(ProbeResult.Gated(ProbeGate.BudgetExhausted))

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.RATE_LIMITED)
    }

    @Test fun `retryProbe maps a too-soon probe to rate_limited`() = runTest {
        // Round 59 — the 24-hour spacing is lifted for a manual
        // retry too, so this is unreachable from one as well; the
        // mapping is total anyway.
        val result = retryProbeResultFor(ProbeResult.Gated(ProbeGate.ProbeTooSoon))

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.RATE_LIMITED)
    }

    @Test fun `retryProbe maps a switched-off discovery to discovery_off`() = runTest {
        // Unreachable from a manual retry (the toggle is lifted
        // there) — the mapping is total anyway.
        val result = retryProbeResultFor(ProbeResult.Gated(ProbeGate.DiscoveryOff))

        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo(SyncProtocol.MessageFailed.DISCOVERY_OFF)
    }

    /** One retry's answer when the probe manager reports [probeResult]. */
    private suspend fun retryProbeResultFor(probeResult: ProbeResult): ActionResult {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.conversations.findByAddressesCsv(ALICE) } returns
            conversation(CONVERSATION_ID, ALICE)
        coEvery {
            harness.probes.retryProbeDetailed(CONVERSATION_ID, HandshakeChannel.DATA_SMS)
        } returns probeResult
        return harness.source.retryProbe(ALICE, null)
    }

    // ---- Round 48 — media-key arrivals ----

    @Test
    fun `conversationForMediaKey resolves the part's conversation`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val attachment = mockk<AttachmentEntity>()
        every { attachment.messageId } returns 77L
        val message = mockk<MessageEntity>()
        every { message.conversationId } returns CONVERSATION_ID
        coEvery {
            harness.attachmentDao.findByFileName("relay-media-0123456789abcdef.bin")
        } returns attachment
        coEvery { harness.messageDao.findById(77L) } returns message

        val result = harness.source.conversationForMediaKey("0123456789abcdef")

        assertThat(result).isEqualTo(CONVERSATION_ID)
    }

    @Test
    fun `conversationForMediaKey answers null when the part has not arrived`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        coEvery { harness.attachmentDao.findByFileName(any()) } returns null

        val result = harness.source.conversationForMediaKey("0123456789abcdef")

        assertThat(result).isNull()
        coVerify(exactly = 0) { harness.messageDao.findById(any()) }
    }

    @Test
    fun `conversationForMediaKey answers null when the message is gone`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        val attachment = mockk<AttachmentEntity>()
        every { attachment.messageId } returns 77L
        coEvery { harness.attachmentDao.findByFileName(any()) } returns attachment
        coEvery { harness.messageDao.findById(77L) } returns null

        val result = harness.source.conversationForMediaKey("0123456789abcdef")

        assertThat(result).isNull()
    }

    @Test
    fun `observeMediaKeyArrivals delegates to the store flow`() = runTest {
        val harness = RepositoryE2eSyncSourceHarness()
        every { harness.mediaKeys.keyArrivals } returns flowOf("0123456789abcdef")

        val arrivals = mutableListOf<String>()
        harness.source.observeMediaKeyArrivals().collect { arrivals += it }

        assertThat(arrivals).containsExactly("0123456789abcdef")
    }
}
