/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.PresenceLastSeenStore
import io.mockk.coEvery
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Last-seen on receipt at the receive-manager level: an encrypted
 * 1:1 text, an encrypted group text, and a plain SMS each stamp
 * the sender's last-seen with the message time (see
 * [PresenceManager.onMessageReceived] /
 * [PresenceManager.onGroupMessageReceived]). The harness lives in
 * E2eReceiveManagerHarness; the group wire helpers mirror
 * E2eReceiveManagerGroupTest.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class E2eReceiveManagerLastSeenTest {

    private class FakePresenceLastSeenStore(
        initial: Map<Long, Long> = emptyMap(),
    ) : PresenceLastSeenStore {
        override val flow: Flow<Map<Long, Long>> = flowOf(initial)
        val recorded = mutableListOf<Pair<Long, Long>>()
        override suspend fun record(conversationId: Long, seenAtMs: Long) {
            recorded += conversationId to seenAtMs
        }
        val replaced = mutableListOf<Map<Long, Long>>()
        override suspend fun replaceAll(entries: Map<Long, Long>) {
            replaced += entries
        }
    }

    private companion object {
        const val ALICE = "6108423232"
        const val CAROL = "6108423234"
        const val CONV_ID = RECV_CONV_ID
        const val MSG_ID = 101L
        const val NOW = RECV_NOW

        // The member list holds bob's CANONICAL address
        // ("+33612345678" → "33612345678"), like a real key row.
        val MEMBERS = listOf(ALICE, "33612345678", CAROL)
        val GROUP_ID = E2eGroupWireFormat.deriveGroupIdHex(MEMBERS)
        const val KEY_ID = "0123456789abcdef"
    }

    /** A well-formed envelope for this group (the receive path parses it on failure). */
    private fun envelope(): ByteArray = E2eGroupWireFormat.encodeEnvelope(
        GROUP_ID,
        KEY_ID,
        ByteArray(40) { it.toByte() },
    )!!

    /** A GROUP fragment set around [envelopeBytes] (the envelope is opaque here). */
    private fun groupFragments(
        envelopeBytes: ByteArray,
        payloadType: E2eWireFormat.PayloadType,
        messageId: String = RECV_MSG_ID,
    ): List<String> = E2eWireFormat.encode(
        messageId,
        EncryptedMessage(OlmMessageType.GROUP, envelopeBytes),
        payloadType,
    )

    // ──────── Encrypted 1:1 ────────

    @Test
    fun `an encrypted 1-1 text stamps the sender's last-seen`() = runTest {
        val store = FakePresenceLastSeenStore()
        val presence = PresenceManager(this, store, null)
        val harness = E2eReceiveManagerHarness(presenceManager = presence)

        harness.feed(harness.bobFragments("hello"))

        assertThat(presence.lastSeenMsFor(RECV_CONV_ID)).isEqualTo(RECV_NOW)
        // Sending proves activity at send time, not viewing now.
        assertThat(presence.isActive(RECV_CONV_ID)).isFalse()
        assertThat(store.recorded).containsExactly(RECV_CONV_ID to RECV_NOW)
    }

    // A delayed delivery — or the repair re-feeding an old set —
    // carries an old send time: it must not drag last-seen back.
    @Test
    fun `a delayed encrypted text never regresses a newer last-seen`() = runTest {
        val store = FakePresenceLastSeenStore()
        val presence = PresenceManager(this, store, null)
        val harness = E2eReceiveManagerHarness(presenceManager = presence)
        harness.feed(harness.bobFragments("first"))
        assertThat(presence.lastSeenMsFor(RECV_CONV_ID)).isEqualTo(RECV_NOW)

        val oldFragments = harness.bobFragments("late arrival", messageId = "e7e8e9")
        for (text in oldFragments) {
            val fragment = E2eWireFormat.parseFragment(text) ?: error("not a fragment: $text")
            harness.manager.handleFragment(
                RECV_BOB,
                fragment,
                "content://sms/1",
                RECV_NOW - 3_600_000L,
                3,
                RECV_NOW,
            )
        }

        assertThat(presence.lastSeenMsFor(RECV_CONV_ID)).isEqualTo(RECV_NOW)
        assertThat(store.recorded).containsExactly(RECV_CONV_ID to RECV_NOW)
    }

    // The stamp runs after the conversation resolves: a message
    // with no conversation to land in stamps nothing.
    @Test
    fun `an encrypted text with no resolvable conversation stamps nothing`() = runTest {
        val store = FakePresenceLastSeenStore()
        val presence = PresenceManager(this, store, null)
        val harness = E2eReceiveManagerHarness(presenceManager = presence)
        coEvery { harness.conversationRepo.findMessageForResend(any()) } returns null

        harness.feed(harness.bobFragments("hello"))

        assertThat(presence.lastSeenMsFor(RECV_CONV_ID)).isNull()
        assertThat(store.recorded).isEmpty()
    }

    // ──────── Plain SMS ────────

    // The point of the fix: a plain text proves the sender was
    // active even when they have no E2E row at all — previously
    // only presence packets stamped, so a plain-only peer never
    // got a last-seen.
    @Test
    fun `a plain SMS stamps last-seen even for a peer with no E2E row`() = runTest {
        val store = FakePresenceLastSeenStore()
        val presence = PresenceManager(this, store, null)
        val harness = E2eReceiveManagerHarness(presenceManager = presence)

        harness.manager.onPlainSmsReceived(
            RECV_BOB,
            RECV_CONV_ID,
            3,
            RECV_NOW,
            messageDateMs = RECV_NOW - 60_000L,
        )

        assertThat(presence.lastSeenMsFor(RECV_CONV_ID)).isEqualTo(RECV_NOW - 60_000L)
        assertThat(presence.isActive(RECV_CONV_ID)).isFalse()
        assertThat(store.recorded).containsExactly(RECV_CONV_ID to RECV_NOW - 60_000L)
        // And nothing else changed: no peer row, no notice, no re-probe.
        assertThat(harness.peerDao.peers).isEmpty()
        assertThat(harness.noticeDao.notices).isEmpty()
        verify(exactly = 0) { harness.probeManager.reprobeAfterPeerLeft(any(), any()) }
    }

    // Without a message date the receipt time is the stamp — the
    // fallback for direct callers that do not know the send time.
    @Test
    fun `a plain SMS with no message date stamps the receipt time`() = runTest {
        val store = FakePresenceLastSeenStore()
        val presence = PresenceManager(this, store, null)
        val harness = E2eReceiveManagerHarness(presenceManager = presence)

        harness.manager.onPlainSmsReceived(RECV_BOB, RECV_CONV_ID, 3, RECV_NOW)

        assertThat(presence.lastSeenMsFor(RECV_CONV_ID)).isEqualTo(RECV_NOW)
        assertThat(store.recorded).containsExactly(RECV_CONV_ID to RECV_NOW)
    }

    // ──────── Encrypted group ────────

    @Test
    fun `a group text stamps the sender member's last-seen, not the 1-1 map`() = runTest {
        val store = FakePresenceLastSeenStore()
        val presence = PresenceManager(this, store, null)
        val harness = E2eReceiveManagerHarness(presenceManager = presence)
        coEvery {
            harness.groupSessions.decryptGroupMessage(any(), any())
        } returns GroupDecrypted("hello group", GROUP_ID, MEMBERS, KEY_ID)
        coEvery {
            harness.groupSessions.conversationIdForGroup(GROUP_ID, MEMBERS)
        } returns CONV_ID
        coEvery {
            harness.mirror.upsertIncomingGroupSms(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns MSG_ID

        harness.feed(groupFragments(envelope(), E2eWireFormat.PayloadType.GROUP_TEXT))

        assertThat(presence.groupLastSeenMsFor(CONV_ID, RECV_BOB)).isEqualTo(NOW)
        assertThat(presence.isGroupMemberActive(CONV_ID, RECV_BOB)).isFalse()
        // The 1:1 map stays empty: a group message has no 1:1 peer.
        assertThat(presence.lastSeenMsFor(CONV_ID)).isNull()
        // Group last-seen is in-memory only: nothing persists.
        assertThat(store.recorded).isEmpty()
    }

    @Test
    fun `a group text with no resolvable conversation stamps nothing`() = runTest {
        val store = FakePresenceLastSeenStore()
        val presence = PresenceManager(this, store, null)
        val harness = E2eReceiveManagerHarness(presenceManager = presence)
        coEvery {
            harness.groupSessions.decryptGroupMessage(any(), any())
        } returns GroupDecrypted("hello group", GROUP_ID, MEMBERS, KEY_ID)
        coEvery {
            harness.groupSessions.conversationIdForGroup(GROUP_ID, MEMBERS)
        } returns null

        harness.feed(groupFragments(envelope(), E2eWireFormat.PayloadType.GROUP_TEXT))

        assertThat(presence.groupLastSeenMsFor(CONV_ID, RECV_BOB)).isNull()
        assertThat(presence.groupLastSeenMs.value).isEmpty()
    }
}
