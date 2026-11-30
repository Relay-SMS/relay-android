/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.PresenceSyncSink
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 69 — the hub's presence forwarder: a peer-presence state
 * becomes one `presence` frame on the server, with the hub
 * conversation id as a decimal string, the sender's CANONICAL
 * address and the hub receipt time as `t`. The mirror of
 * [TypingSyncForwarderTest]. Best-effort throughout: a server that
 * is down (or has no sessions) swallows the forward silently, and
 * a throwing server never throws back into the caller — a linked
 * device that misses a VIEWING shows nothing until the next
 * heartbeat, and a missed STOP expires on its own 45 s clock.
 */
class PresenceSyncForwarderTest {

    private val receivedAtMs = 1_732_800_000_000L

    @Test
    fun `a VIEWING forwards one presence frame with the hub receipt time`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        val forwarder: PresenceSyncSink = PresenceSyncForwarder(server)

        forwarder.forwardPresence(123L, "+33612345678", viewing = true, receivedAtMs)

        coVerify {
            server.broadcastPresence(
                match {
                    it.conversationId == "123" &&
                        it.sender == "+33612345678" &&
                        it.viewing &&
                        it.t == receivedAtMs
                },
            )
        }
    }

    @Test
    fun `a STOP forwards one presence frame with viewing false`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        val forwarder: PresenceSyncSink = PresenceSyncForwarder(server)

        forwarder.forwardPresence(123L, "+33612345678", viewing = false, receivedAtMs)

        coVerify {
            server.broadcastPresence(
                match {
                    it.conversationId == "123" &&
                        it.sender == "+33612345678" &&
                        !it.viewing &&
                        it.t == receivedAtMs
                },
            )
        }
    }

    @Test
    fun `the sender is canonicalised before it crosses the link`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        val forwarder: PresenceSyncSink = PresenceSyncForwarder(server)

        // The data-SMS origin address in +1 form: the frame carries
        // the canonical national form, so a linked device can match
        // it against its synced conversation addresses directly.
        forwarder.forwardPresence(123L, "+14845551234", viewing = true, receivedAtMs)

        coVerify {
            server.broadcastPresence(
                match { it.sender == "4845551234" },
            )
        }
    }

    @Test
    fun `a throwing server never throws back into the caller`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        coEvery { server.broadcastPresence(any()) } throws RuntimeException("boom")
        val forwarder: PresenceSyncSink = PresenceSyncForwarder(server)

        // No assertion on the call itself: the test fails if this throws.
        forwarder.forwardPresence(123L, "+33612345678", viewing = true, receivedAtMs)
    }

    @Test
    fun `a server that is not running swallows the forward`() = runTest {
        // A real server, never started: `_running` is false, so
        // `broadcastPresence` returns before touching any session —
        // no socket, no throw, nothing sent.
        val server = SyncServer(
            store = mockk(relaxed = true),
            tlsProvider = mockk(relaxed = true),
            mdnsAdvertiser = mockk(relaxed = true),
            messageSource = mockk(relaxed = true),
            syncWakelock = mockk(relaxed = true),
        )
        val forwarder: PresenceSyncSink = PresenceSyncForwarder(server)

        forwarder.forwardPresence(123L, "+33612345678", viewing = true, receivedAtMs)

        // The server never started, and the forward did not start it.
        assertThat(server.running.value).isFalse()
    }
}
