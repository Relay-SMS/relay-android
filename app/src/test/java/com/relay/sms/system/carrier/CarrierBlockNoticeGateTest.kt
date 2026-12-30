/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.carrier

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.sms.TelephonyReader
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.e2e.E2eFailureRecorder
import com.relay.sms.e2e.E2eNoticeStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The carrier-blocking branch of [com.relay.sms.system.receiver
 * .SmsDeliverReceiver], tested through [CarrierBlockNoticeGate]
 * — the receiver delegates every decision to it (the receiver
 * is a Hilt entry point and cannot be exercised on plain JVM).
 *
 * Every test ends with a void assertion — JUnit silently skips
 * a `@Test` whose `runTest` body returns a value.
 */
class CarrierBlockNoticeGateTest {

    private val address = "+15551234567"
    private val noticeBody =
        "Free Msg: Unable to send message - Message Blocking is active"
    private val now = 1_800_000_000_000L

    private class Harness(
        val reader: TelephonyReader = mockk(),
        val repo: ConversationRepository = mockk(),
        val noticeStore: E2eNoticeStore = mockk(),
        val blockStore: CarrierBlockStore = CarrierBlockStore(null),
        val recorder: E2eFailureRecorder = mockk(relaxed = true),
        var carrierSafeEnabled: Boolean = false,
    ) {
        val gate = CarrierBlockNoticeGate(
            reader,
            repo,
            noticeStore,
            blockStore,
            recorder,
        ) { carrierSafeEnabled = true }
    }

    @Test
    fun `an ordinary message falls through untouched`() = runTest {
        val h = Harness()

        val handled = h.gate.handle(address, "See you at 7!", now, null, now)

        assertThat(handled).isFalse()
        verify(exactly = 0) { h.reader.insertInboxSms(any(), any(), any(), any()) }
        assertThat(h.blockStore.isBlocked(address, now)).isFalse()
    }

    @Test
    fun `a carrier notice lands in the system inbox and pauses sending`() = runTest {
        val h = Harness()
        every { h.reader.insertInboxSms(any(), any(), any(), any()) } returns null
        coEvery { h.repo.findOneToOneConversationId(address) } returns 7L
        coEvery { h.noticeStore.recordCarrierBlocked(7L, now, any(), any(), noticeBody) } returns true

        val handled = h.gate.handle(address, noticeBody, now, null, now)

        assertThat(handled).isTrue()
        verify(exactly = 1) {
            h.reader.insertInboxSms(address, noticeBody, now, null)
        }
        coVerify(exactly = 1) { h.noticeStore.recordCarrierBlocked(7L, now, any(), any(), noticeBody) }
        assertThat(h.blockStore.isBlocked(address, now)).isTrue()
        assertThat(h.carrierSafeEnabled).isTrue()
    }

    @Test
    fun `a notice with no conversation still backs off, without a pill`() = runTest {
        val h = Harness()
        every { h.reader.insertInboxSms(any(), any(), any(), any()) } returns null
        coEvery { h.repo.findOneToOneConversationId(address) } returns null

        val handled = h.gate.handle(address, noticeBody, now, null, now)

        assertThat(handled).isTrue()
        coVerify(exactly = 0) { h.noticeStore.recordCarrierBlocked(any(), any(), any(), any(), any()) }
        assertThat(h.blockStore.isBlocked(address, now)).isTrue()
    }

    @Test
    fun `repeated notices do not extend the backoff`() = runTest {
        val h = Harness()
        every { h.reader.insertInboxSms(any(), any(), any(), any()) } returns null
        coEvery { h.repo.findOneToOneConversationId(address) } returns 7L
        coEvery { h.noticeStore.recordCarrierBlocked(7L, any(), any(), any(), any()) } returnsMany
            listOf(true, false, false)

        repeat(3) { i ->
            val at = now + i * 60_000L
            assertThat(h.gate.handle(address, noticeBody, at, null, at)).isTrue()
        }

        // One episode, extension-capped (2026-12-29 audit): the
        // pause ends 24h after the FIRST notice; repeats inside
        // the episode never push it later.
        assertThat(h.blockStore.blockedUntil(address, now))
            .isEqualTo(now + CarrierBlockStore.BASE_BLOCK_MS)
    }

    @Test
    fun `a future-dated notice starts no cooldown`() = runTest {
        val h = Harness()
        every { h.reader.insertInboxSms(any(), any(), any(), any()) } returns null
        val future = now + CarrierBlockNoticeGate.FRESH_NOTICE_MS + 1

        assertThat(h.gate.handle(address, noticeBody, future, null, now)).isTrue()
        assertThat(h.blockStore.isBlocked(address, now)).isFalse()
        assertThat(h.carrierSafeEnabled).isFalse()
    }

    @Test
    fun `an old notice is suppressed but starts no cooldown`() = runTest {
        val h = Harness()
        every { h.reader.insertInboxSms(any(), any(), any(), any()) } returns null
        val old = now - CarrierBlockNoticeGate.FRESH_NOTICE_MS - 1

        val handled = h.gate.handle(address, noticeBody, old, null, now)

        assertThat(handled).isTrue()
        assertThat(h.blockStore.isBlocked(address, now)).isFalse()
        coVerify(exactly = 0) { h.noticeStore.recordCarrierBlocked(any(), any(), any(), any(), any()) }
    }
}
