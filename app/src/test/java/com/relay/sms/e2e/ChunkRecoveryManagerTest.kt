/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.sync.client.ClientActionSender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Receiver stall detection for chunked transfers: the gates
 * (hub mode, incomplete, stalled, encrypted, peer declared
 * chunk recovery), the per-transfer backoff with its request
 * cap and progress reset, and the key-missing path through
 * the existing media-key request.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class ChunkRecoveryManagerTest {

    private companion object {
        const val BOB = "+33612345678"
        const val TID = "0123456789abcdef"
        const val SUB_ID = 2
        const val NOW = 1_800_000_000_000L
        const val MINUTE = 60_000L
    }

    /** A settings source fixed at [mode], always hydrated. */
    private class FakeSettings(mode: DeviceMode) : AppSettingsSource {
        private val value = AppSettings().copy(mode = mode)
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    private class Harness(
        state: E2ePeerState = E2ePeerState.ENCRYPTED,
        chunkRecoveryCapable: Boolean = true,
        mode: DeviceMode = DeviceMode.HUB,
    ) {
        val peerDao = FakeE2ePeerDao()
        val sendManager: E2eSendManager = mockk()
        val mediaKeyRequester: E2eMediaKeyRequester = mockk(relaxed = true)
        val clientActionSender: ClientActionSender = mockk(relaxed = true)
        val sentJson = slot<ByteArray>()
        val manager: ChunkRecoveryManager

        init {
            peerDao.peers[BOB] = E2ePeerEntity(
                address = BOB,
                state = state,
                chunkRecoveryCapable = chunkRecoveryCapable,
                updatedAt = NOW,
            )
            coEvery {
                sendManager.sendChunkRequestBytes(any(), capture(sentJson), any(), any())
            } returns Outcome.Success(Unit)
            manager = ChunkRecoveryManager(
                peers = E2ePeerRepository(peerDao),
                sendManager = sendManager,
                mediaKeyRequester = mediaKeyRequester,
                settings = FakeSettings(mode),
                clientActionSender = dagger.Lazy { clientActionSender },
            )
        }

        suspend fun render(
            present: List<Int> = (1..20).filter { it != 7 },
            lastChunkAtMs: Long = NOW - 10 * MINUTE,
            keyMissingFileIds: List<String> = emptyList(),
            encrypted: Boolean = true,
            now: Long = NOW,
            total: Int = 20,
            conversationId: Long? = null,
        ): Boolean = manager.onTransferRendered(
            sender = BOB,
            tid = TID,
            kind = E2eChunkRequestMessage.KIND_MEDIA,
            ext = "mp4",
            total = total,
            presentIndices = present,
            lastChunkAtMs = lastChunkAtMs,
            keyMissingFileIds = keyMissingFileIds,
            encrypted = encrypted,
            subId = SUB_ID,
            now = now,
            conversationId = conversationId,
        )
    }

    @Test
    fun `a stalled incomplete transfer asks for its missing chunks`() = runTest {
        val harness = Harness()

        val sent = harness.render()

        assertThat(sent).isTrue()
        val decoded = E2eChunkRequestMessage.decodeBytes(harness.sentJson.captured)
        assertThat(decoded!!.tid).isEqualTo(TID)
        assertThat(decoded.kind).isEqualTo("m")
        assertThat(decoded.ext).isEqualTo("mp4")
        assertThat(decoded.total).isEqualTo(20)
        assertThat(decoded.missing).containsExactly(7)
        assertThat(decoded.key).isFalse()
    }

    @Test
    fun `a transfer with recent progress does not ask yet`() = runTest {
        val harness = Harness()

        val sent = harness.render(lastChunkAtMs = NOW - 2 * MINUTE)

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
    }

    @Test
    fun `a complete transfer never asks`() = runTest {
        val harness = Harness()

        val sent = harness.render(present = (1..20).toList())

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
    }

    @Test
    fun `a plain transfer never asks`() = runTest {
        val harness = Harness()

        val sent = harness.render(encrypted = false)

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
    }

    @Test
    fun `client mode never asks directly, even for a stalled transfer`() = runTest {
        val harness = Harness(mode = DeviceMode.CLIENT)

        val sent = harness.render()

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
        coVerify(exactly = 0) {
            harness.mediaKeyRequester.requestMediaKey(any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            harness.clientActionSender.requestChunkRecovery(any(), any())
        }
    }

    @Test
    fun `client mode write-back is throttled by the backoff clock`() = runTest {
        val harness = Harness(mode = DeviceMode.CLIENT)
        val stall = NOW - 10 * MINUTE

        assertThat(
            harness.render(lastChunkAtMs = stall, now = NOW, conversationId = 7L),
        ).isTrue()
        // The card's minute re-check must not spam the hub.
        assertThat(
            harness.render(lastChunkAtMs = stall, now = NOW + MINUTE, conversationId = 7L),
        ).isFalse()
        assertThat(
            harness.render(lastChunkAtMs = stall, now = NOW + 3 * MINUTE, conversationId = 7L),
        ).isTrue()

        coVerify(exactly = 2) {
            harness.clientActionSender.requestChunkRecovery(7L, TID)
        }
        coVerify(exactly = 0) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
    }

    @Test
    fun `a peer that never declared chunk recovery is never asked`() = runTest {
        val harness = Harness(chunkRecoveryCapable = false)

        val sent = harness.render()

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
    }

    @Test
    fun `a peer that is not ENCRYPTED is never asked`() = runTest {
        val harness = Harness(state = E2ePeerState.PROBING)

        val sent = harness.render()

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
    }

    @Test
    fun `the backoff gaps grow 3 10 30 60 then hourly`() = runTest {
        val harness = Harness()
        val stall = NOW - 10 * MINUTE

        assertThat(harness.render(lastChunkAtMs = stall, now = NOW)).isTrue()
        // Inside the 3-minute gap: no second request.
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 2 * MINUTE)).isFalse()
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 3 * MINUTE)).isTrue()
        // Inside the 10-minute gap.
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 12 * MINUTE)).isFalse()
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 13 * MINUTE)).isTrue()
        // Inside the 30-minute gap.
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 42 * MINUTE)).isFalse()
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 43 * MINUTE)).isTrue()
        // Inside the 60-minute gap, then hourly.
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 102 * MINUTE)).isFalse()
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 103 * MINUTE)).isTrue()
        assertThat(harness.render(lastChunkAtMs = stall, now = NOW + 163 * MINUTE)).isTrue()

        coVerify(exactly = 6) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
    }

    @Test
    fun `requests are capped per transfer`() = runTest {
        val harness = Harness()
        val stall = NOW - 10 * MINUTE
        var now = NOW
        var sentCount = 0
        repeat(ChunkRecoveryManager.MAX_REQUESTS + 3) {
            if (harness.render(lastChunkAtMs = stall, now = now)) sentCount++
            now += 61 * MINUTE
        }

        assertThat(sentCount).isEqualTo(ChunkRecoveryManager.MAX_REQUESTS)
    }

    @Test
    fun `new progress resets the backoff`() = runTest {
        val harness = Harness()
        val stall = NOW - 10 * MINUTE

        // Missing two chunks: the first request goes out.
        assertThat(
            harness.render(
                present = (1..20).filter { it != 7 && it != 8 },
                lastChunkAtMs = stall,
                now = NOW,
            ),
        ).isTrue()
        // Same state inside the 3-minute gap: no second request.
        assertThat(
            harness.render(
                present = (1..20).filter { it != 7 && it != 8 },
                lastChunkAtMs = stall,
                now = NOW + MINUTE,
            ),
        ).isFalse()
        // One chunk landed, then it stalled again: progress
        // resets the schedule, so the next request is immediate.
        assertThat(
            harness.render(
                present = (1..20).filter { it != 7 },
                lastChunkAtMs = stall,
                now = NOW + MINUTE,
            ),
        ).isTrue()
    }

    @Test
    fun `keyless chunks set the key flag and ask through the media-key path`() = runTest {
        val harness = Harness()
        val fileId = "fedcba9876543210"

        val sent = harness.render(
            present = (1..20).toList(),
            keyMissingFileIds = listOf(fileId),
        )

        assertThat(sent).isTrue()
        val decoded = E2eChunkRequestMessage.decodeBytes(harness.sentJson.captured)
        assertThat(decoded!!.missing).isEmpty()
        assertThat(decoded.key).isTrue()
        coVerify(exactly = 1) {
            harness.mediaKeyRequester.requestMediaKey(BOB, fileId, SUB_ID, NOW)
        }
    }

    @Test
    fun `an invalid transfer shape never asks`() = runTest {
        val harness = Harness()

        val sent = harness.render(total = 65, present = listOf(1))

        assertThat(sent).isFalse()
        coVerify(exactly = 0) { harness.sendManager.sendChunkRequestBytes(any(), any(), any(), any()) }
    }
}
