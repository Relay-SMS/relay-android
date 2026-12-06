/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.sync.SyncProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Avatar-propagation self-heal — the tablet applies the
 * hub's `peer_profiles` frame wholesale: a local record
 * absent from the frame is deleted (an empty frame clears
 * the map), matching the desktop, instead of showing a
 * stale pushed name/avatar forever.
 */
class PeerProfilesWholesaleTest {

    private class FakePeerProfileStore(
        initial: Map<String, PeerProfileStore.Record>,
    ) : PeerProfileStore {
        private val state = MutableStateFlow(initial)
        override val flow: Flow<Map<String, PeerProfileStore.Record>> = state
        val deletedProfiles = mutableListOf<String>()

        override suspend fun applyIfNewer(
            peerAddress: String,
            displayName: String?,
            updatedAtMs: Long,
            avatarHashHex: String?,
        ): Boolean {
            val canonical = peerAddress.canonicalPhone()
            val existing = state.value[canonical]
            if (existing != null && existing.updatedAtMs >= updatedAtMs) return false
            state.value = state.value + (
                canonical to PeerProfileStore.Record(
                    displayName,
                    updatedAtMs,
                    avatarHashHex,
                )
                )
            return true
        }

        override suspend fun saveAvatar(peerAddress: String, bytes: ByteArray): File? = null

        override fun avatarFile(peerAddress: String): File? = null

        override suspend fun deleteAvatar(peerAddress: String) = Unit

        override suspend fun deleteProfile(peerAddress: String) {
            deletedProfiles += peerAddress
            state.value = state.value - peerAddress.canonicalPhone()
        }

        fun current(): Map<String, PeerProfileStore.Record> = state.value
    }

    private fun record(name: String, updatedAtMs: Long) =
        PeerProfileStore.Record(name, updatedAtMs, null)

    @Test fun `a peer absent from the frame is deleted, present peers stay`() = runTest {
        val store = FakePeerProfileStore(
            mapOf(
                "5551234567" to record("Alice", 1_000L),
                "5559876543" to record("Bob", 1_000L),
            ),
        )
        val frame = SyncProtocol.PeerProfiles(
            profiles = listOf(
                SyncProtocol.PeerProfile(
                    // +1 spelling of Alice's number: canonical
                    // match, so she is present, not deleted.
                    address = "+15551234567",
                    displayName = "Alice",
                    avatarBase64 = null,
                    avatarHashHex = null,
                    updatedAtMs = 2_000L,
                ),
            ),
        )

        applyPeerProfilesWholesale(store, frame)

        assertThat(store.current().keys).containsExactly("5551234567")
        assertThat(store.current()["5551234567"]?.updatedAtMs).isEqualTo(2_000L)
        assertThat(store.deletedProfiles).containsExactly("5559876543")
    }

    @Test fun `an empty frame clears every local record`() = runTest {
        val store = FakePeerProfileStore(
            mapOf("5551234567" to record("Alice", 1_000L)),
        )

        applyPeerProfilesWholesale(store, SyncProtocol.PeerProfiles(emptyList()))

        assertThat(store.current()).isEmpty()
        assertThat(store.deletedProfiles).containsExactly("5551234567")
    }
}
