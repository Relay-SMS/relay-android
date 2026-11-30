/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.GroupNameStore
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 71 — group name sync (send side): one `0x0B` packet
 * per member, on the handshake port, under the group-name kind
 * — and the local last-writer-wins record is written first, so
 * a delayed older packet cannot rewind the fresh local name.
 * The radio's verdict comes back unchanged.
 */
class GroupNameSenderTest {

    private val bob = "+33612345678"
    private val carol = "+33687654321"
    private val own = "+33111222333"
    private val members = listOf(bob, carol)
    private val full = listOf(own, bob, carol).sorted()
    private val groupIdHex = E2eGroupWireFormat.deriveGroupIdHex(full)
    private val updatedAtMs = 1_800_000_000_000L

    /** In-memory [GroupNameStore], mirroring the real store's last-writer-wins contract. */
    private class FakeGroupNameStore : GroupNameStore {
        val records = mutableMapOf<String, GroupNameStore.Record>()
        override val flow: Flow<Map<String, GroupNameStore.Record>> =
            MutableStateFlow(emptyMap<String, GroupNameStore.Record>())

        override suspend fun applyIfNewer(
            groupIdHex: String,
            name: String?,
            updatedAtMs: Long,
            senderAddress: String,
        ): Boolean {
            val sender = senderAddress.canonicalPhone()
            val existing = records[groupIdHex]
            val won = existing == null ||
                updatedAtMs > existing.updatedAtMs ||
                (updatedAtMs == existing.updatedAtMs && sender > existing.senderAddress)
            if (won) records[groupIdHex] = GroupNameStore.Record(name, updatedAtMs, sender)
            return won
        }
    }

    private fun sender(
        store: FakeGroupNameStore = FakeGroupNameStore(),
        radio: RecordingDataSmsSender = RecordingDataSmsSender(),
    ): Pair<GroupNameSender, FakeGroupNameStore> {
        val sessions = mockk<E2eGroupSessionManager>()
        coEvery { sessions.resolveMemberList(members) } returns full
        coEvery { sessions.ownNumber() } returns own
        return GroupNameSender(radio, sessions, store) to store
    }

    @Test
    fun `sends one group-name packet per member on the handshake port`() = runTest {
        val radio = RecordingDataSmsSender()
        val (groupNameSender, _) = sender(radio = radio)

        assertThat(groupNameSender.sendGroupName(members, 3, "Family", updatedAtMs)).isTrue()
        assertThat(radio.sent).hasSize(2)
        for (sent in radio.sent) {
            assertThat(sent.subId).isEqualTo(3)
            assertThat(sent.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
            assertThat(sent.kind).isEqualTo(DataSmsKind.GROUP_NAME)
            val decoded = GroupNamePacket.decode(sent.data)
            assertThat(decoded?.groupIdHex).isEqualTo(groupIdHex)
            assertThat(decoded?.updatedAtMs).isEqualTo(updatedAtMs)
            assertThat(decoded?.name).isEqualTo("Family")
        }
        assertThat(radio.sent.map { it.address }).containsExactly(bob, carol)
    }

    @Test
    fun `records the local rename before sending`() = runTest {
        val radio = RecordingDataSmsSender()
        val (groupNameSender, store) = sender(radio = radio)

        groupNameSender.sendGroupName(members, null, "Family", updatedAtMs)

        assertThat(store.records[groupIdHex])
            .isEqualTo(GroupNameStore.Record("Family", updatedAtMs, own))
    }

    @Test
    fun `a cleared name sends an empty-name packet`() = runTest {
        val radio = RecordingDataSmsSender()
        val (groupNameSender, _) = sender(radio = radio)

        assertThat(groupNameSender.sendGroupName(members, null, null, updatedAtMs)).isTrue()
        assertThat(radio.sent).hasSize(2)
        for (sent in radio.sent) {
            assertThat(GroupNamePacket.decode(sent.data)?.name).isNull()
        }
    }

    @Test
    fun `no members sends nothing`() = runTest {
        val radio = RecordingDataSmsSender()
        val (groupNameSender, store) = sender(radio = radio)

        assertThat(groupNameSender.sendGroupName(emptyList(), null, "Family", updatedAtMs))
            .isFalse()
        assertThat(radio.sent).isEmpty()
        assertThat(store.records).isEmpty()
    }

    @Test
    fun `an unresolvable member list sends nothing`() = runTest {
        val radio = RecordingDataSmsSender()
        val sessions = mockk<E2eGroupSessionManager>()
        coEvery { sessions.resolveMemberList(members) } returns null
        val groupNameSender = GroupNameSender(radio, sessions, FakeGroupNameStore())

        assertThat(groupNameSender.sendGroupName(members, null, "Family", updatedAtMs)).isFalse()
        assertThat(radio.sent).isEmpty()
    }

    @Test
    fun `a refused send returns false but the local record still lands`() = runTest {
        val radio = RecordingDataSmsSender(result = false)
        val (groupNameSender, store) = sender(radio = radio)

        assertThat(groupNameSender.sendGroupName(members, null, "Family", updatedAtMs)).isFalse()
        assertThat(radio.sent).hasSize(2)
        assertThat(store.records[groupIdHex])
            .isEqualTo(GroupNameStore.Record("Family", updatedAtMs, own))
    }
}
