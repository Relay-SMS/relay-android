/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.TypingSyncSink
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 66 — the hub's typing forwarder: a peer-typing state
 * becomes one `typing` frame on the server, with the hub
 * conversation id as a decimal string, the sender as received
 * and the hub receipt time as `t`. Best-effort throughout: a
 * server that is down (or has no sessions) swallows the forward
 * silently, and a throwing server never throws back into the
 * caller — a linked device that misses a START shows nothing
 * until the next heartbeat, and a missed STOP expires on its
 * own 10 s clock.
 */
class TypingSyncForwarderTest {

    private val receivedAtMs = 1_732_800_000_000L

    @Test
    fun `a START forwards one typing frame with the hub receipt time`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        val forwarder: TypingSyncSink = TypingSyncForwarder(server)

        forwarder.forwardTyping(123L, "+14845551234", typing = true, receivedAtMs)

        coVerify {
            server.broadcastTyping(
                match {
                    it.conversationId == "123" &&
                        it.sender == "+14845551234" &&
                        it.typing &&
                        it.t == receivedAtMs
                },
            )
        }
    }

    @Test
    fun `a STOP forwards one typing frame with typing false`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        val forwarder: TypingSyncSink = TypingSyncForwarder(server)

        forwarder.forwardTyping(123L, "+14845551234", typing = false, receivedAtMs)

        coVerify {
            server.broadcastTyping(
                match {
                    it.conversationId == "123" &&
                        it.sender == "+14845551234" &&
                        !it.typing &&
                        it.t == receivedAtMs
                },
            )
        }
    }

    @Test
    fun `a throwing server never throws back into the caller`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        coEvery { server.broadcastTyping(any()) } throws RuntimeException("boom")
        val forwarder: TypingSyncSink = TypingSyncForwarder(server)

        // No assertion on the call itself: the test fails if this throws.
        forwarder.forwardTyping(123L, "+14845551234", typing = true, receivedAtMs)
    }

    @Test
    fun `a server that is not running swallows the forward`() = runTest {
        // A real server, never started: `_running` is false, so
        // `broadcastTyping` returns before touching any session —
        // no socket, no throw, nothing sent.
        val server = SyncServer(
            store = mockk(relaxed = true),
            tlsProvider = mockk(relaxed = true),
            mdnsAdvertiser = mockk(relaxed = true),
            messageSource = mockk(relaxed = true),
            syncWakelock = mockk(relaxed = true),
        )
        val forwarder: TypingSyncSink = TypingSyncForwarder(server)

        forwarder.forwardTyping(123L, "+14845551234", typing = true, receivedAtMs)

        // The server never started, and the forward did not start it.
        assertThat(server.running.value).isFalse()
    }
}
