/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.sync.ScheduledSyncSink
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 72 — the hub's live scheduled-message forwarder: a
 * phone-created schedule becomes one `scheduled_message_new`
 * frame, a cancelled or deleted one becomes one
 * `scheduled_message_cancelled` frame, on the server. The mirror
 * of [PresenceSyncForwarderTest]. Best-effort throughout: a server
 * that is down (or has no sessions) swallows the forward silently,
 * and a throwing server never throws back into the caller — a
 * linked device that misses a NEW or a CANCELLED learns the truth
 * from the next `scheduled_messages` snapshot.
 */
class ScheduledSyncForwarderTest {

    private val sendAt = 1_800_000_000_000L

    @Test
    fun `a phone-created schedule forwards one new frame with the row id`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        val forwarder: ScheduledSyncSink = ScheduledSyncForwarder(dagger.Lazy { server })

        forwarder.onScheduledCreated(4242L, 123L, "Happy birthday!", sendAt)

        coVerify {
            server.broadcastScheduledMessageNew(
                match {
                    it.messageId == "4242" &&
                        it.conversationId == "123" &&
                        it.body == "Happy birthday!" &&
                        it.sendAt == sendAt &&
                        it.state == "pending"
                },
            )
        }
    }

    @Test
    fun `a cancelled schedule forwards one cancelled frame with the row id`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        val forwarder: ScheduledSyncSink = ScheduledSyncForwarder(dagger.Lazy { server })

        forwarder.onScheduledCancelled(4242L)

        coVerify {
            server.broadcastScheduledMessageCancelled(
                match { it.messageId == "4242" },
            )
        }
    }

    @Test
    fun `a throwing server never throws back into the caller`() = runTest {
        val server = mockk<SyncServer>(relaxed = true)
        coEvery { server.broadcastScheduledMessageNew(any()) } throws RuntimeException("boom")
        coEvery { server.broadcastScheduledMessageCancelled(any()) } throws RuntimeException("boom")
        val forwarder: ScheduledSyncSink = ScheduledSyncForwarder(dagger.Lazy { server })

        // No assertion on the calls themselves: the test fails if either throws.
        forwarder.onScheduledCreated(4242L, 123L, "Happy birthday!", sendAt)
        forwarder.onScheduledCancelled(4242L)
    }

    @Test
    fun `a server that is not running swallows the forward`() = runTest {
        // A real server, never started: `_running` is false, so
        // both broadcasts return before touching any session — no
        // socket, no throw, nothing sent.
        val server = SyncServer(
            store = mockk(relaxed = true),
            tlsProvider = mockk(relaxed = true),
            mdnsAdvertiser = mockk(relaxed = true),
            messageSource = mockk(relaxed = true),
            syncWakelock = mockk(relaxed = true),
        )
        val forwarder: ScheduledSyncSink = ScheduledSyncForwarder(dagger.Lazy { server })

        forwarder.onScheduledCreated(4242L, 123L, "Happy birthday!", sendAt)
        forwarder.onScheduledCancelled(4242L)

        // The server never started, and the forward did not start it.
        assertThat(server.running.value).isFalse()
    }
}
