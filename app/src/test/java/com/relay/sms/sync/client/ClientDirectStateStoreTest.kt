/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.direct.DirectExtrasPolicy
import com.relay.sms.sync.SyncProtocol
import org.junit.jupiter.api.Test

/**
 * Direct-state sync (2026-12-29) — the linked tablet's hub
 * direct-state store: frames land as the diagnostic snapshot
 * the thread UI renders, keyed by canonical address.
 */
class ClientDirectStateStoreTest {

    private fun frame(
        state: String,
        retryAfterSeconds: Long? = null,
        directEnabled: Boolean = true,
        address: String = "+1 (484) 555-1234",
    ) = SyncProtocol.DirectState(
        conversationId = "123",
        address = address,
        state = state,
        retryAfterSeconds = retryAfterSeconds,
        directEnabled = directEnabled,
    )

    @Test
    fun `connected frame lands hub-synced under the canonical address`() {
        val store = ClientDirectStateStore()
        store.apply(frame(SyncProtocol.DirectState.CONNECTED), nowMs = 5_000L)
        val status = store.states.value["4845551234"]
        assertThat(status).isNotNull()
        assertThat(status?.state)
            .isEqualTo(DirectExtrasPolicy.ConnectionState.CONNECTED)
        assertThat(status?.directEnabled).isTrue()
        assertThat(status?.clientMode).isTrue()
        assertThat(status?.hubSynced).isTrue()
        assertThat(status?.retryAfterMs).isEqualTo(0L)
    }

    @Test
    fun `reconnecting counts the retry bound from receipt`() {
        val store = ClientDirectStateStore()
        store.apply(
            frame(
                SyncProtocol.DirectState.RECONNECTING,
                retryAfterSeconds = 240L,
            ),
            nowMs = 5_000L,
        )
        val status = store.states.value["4845551234"]
        assertThat(status?.state)
            .isEqualTo(DirectExtrasPolicy.ConnectionState.DISCONNECTED)
        assertThat(status?.retryAfterMs).isEqualTo(5_000L + 240_000L)
    }

    @Test
    fun `toggle-off frame replaces a connected entry`() {
        val store = ClientDirectStateStore()
        store.apply(frame(SyncProtocol.DirectState.CONNECTED), nowMs = 5_000L)
        store.apply(
            frame(
                SyncProtocol.DirectState.NOT_CONNECTED,
                directEnabled = false,
            ),
            nowMs = 6_000L,
        )
        val status = store.states.value["4845551234"]
        assertThat(status?.state)
            .isEqualTo(DirectExtrasPolicy.ConnectionState.DISCONNECTED)
        assertThat(status?.directEnabled).isFalse()
    }

    @Test
    fun `unknown future state is ignored and clear drops the set`() {
        val store = ClientDirectStateStore()
        store.apply(frame(SyncProtocol.DirectState.CONNECTED), nowMs = 5_000L)
        store.apply(frame("future_state"), nowMs = 6_000L)
        assertThat(store.states.value["4845551234"]?.state)
            .isEqualTo(DirectExtrasPolicy.ConnectionState.CONNECTED)
        store.clear()
        assertThat(store.states.value).isEmpty()
    }
}
