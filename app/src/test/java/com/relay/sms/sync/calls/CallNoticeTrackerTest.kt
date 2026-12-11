/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.calls

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import org.junit.Test

class CallNoticeTrackerTest {

    @Test
    fun `ringing then ended is missed at ring start`() {
        val tracker = CallNoticeTracker()
        assertThat(tracker.onEvent(CallEvent.Ringing("+15551234567", 1_000))).isNull()
        val done = tracker.onEvent(CallEvent.Ended("+15551234567", 21_000))
        assertThat(done?.kind).isEqualTo(E2eNoticeKind.CALL_MISSED)
        assertThat(done?.startMs).isEqualTo(1_000)
        assertThat(done?.durationSec).isNull()
        assertThat(done?.subject).isEqualTo("call:1000:-1")
    }

    @Test
    fun `answered incoming carries talk duration`() {
        val tracker = CallNoticeTracker()
        tracker.onEvent(CallEvent.Ringing("+15551234567", 1_000))
        tracker.onEvent(CallEvent.Active("+15551234567", 6_000))
        val done = tracker.onEvent(CallEvent.Ended("+15551234567", 160_000))
        assertThat(done?.kind).isEqualTo(E2eNoticeKind.CALL_INCOMING)
        assertThat(done?.durationSec).isEqualTo(154)
        assertThat(callNoticeDurationSec(done?.subject)).isEqualTo(154)
        assertThat(formatCallDuration(154)).isEqualTo("2:34")
        assertThat(formatCallDuration(3723)).isEqualTo("1:02:03")
    }

    @Test
    fun `relay dial adopts pending number, no duration`() {
        val tracker = CallNoticeTracker()
        tracker.noteOutgoingDial("+15557654321", 1_000)
        tracker.onEvent(CallEvent.Dialing("", 2_000))
        val done = tracker.onEvent(CallEvent.Ended("", 92_000))
        assertThat(done?.kind).isEqualTo(E2eNoticeKind.CALL_OUTGOING)
        assertThat(done?.number).isEqualTo("+15557654321")
        assertThat(done?.durationSec).isNull()
    }

    @Test
    fun `outgoing without known number records nothing`() {
        val tracker = CallNoticeTracker()
        tracker.onEvent(CallEvent.Dialing("", 2_000))
        assertThat(tracker.onEvent(CallEvent.Ended("", 92_000))).isNull()
    }

    @Test
    fun `stale pending dial is not adopted`() {
        val tracker = CallNoticeTracker()
        tracker.noteOutgoingDial("+15557654321", 1_000)
        tracker.onEvent(CallEvent.Dialing("", 1_000 + CallNoticeTracker.PENDING_DIAL_WINDOW_MS + 1))
        assertThat(tracker.onEvent(CallEvent.Ended("", 200_000))).isNull()
    }
}
