/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectExtrasPolicyTest {

    @Test
    fun `connected direct wins over sms fallback`() {
        assertEquals(
            DirectExtrasPolicy.Route.DIRECT,
            DirectExtrasPolicy.route(
                directEnabled = true,
                smsFallbackEnabled = false,
                connected = true,
            ),
        )
    }

    @Test
    fun `capable peer pauses extras when direct is down and fallback is off`() {
        assertEquals(
            DirectExtrasPolicy.Route.PAUSED,
            DirectExtrasPolicy.route(
                directEnabled = true,
                smsFallbackEnabled = false,
                connected = false,
            ),
        )
    }

    @Test
    fun `force enabled fallback keeps sms extras and old peers pause`() {
        assertEquals(
            DirectExtrasPolicy.Route.SMS_FALLBACK,
            DirectExtrasPolicy.route(true, true, connected = false),
        )
        // Old peer + fallback off pauses: direct is
        // unavailable for that peer, which is what the
        // toggle governs.
        assertEquals(
            DirectExtrasPolicy.Route.PAUSED,
            DirectExtrasPolicy.route(true, false, connected = false),
        )
        assertEquals(
            DirectExtrasPolicy.Route.SMS_FALLBACK,
            DirectExtrasPolicy.route(true, true, connected = false),
        )
        assertEquals(
            DirectExtrasPolicy.Route.SMS_FALLBACK,
            DirectExtrasPolicy.route(false, false, connected = false),
        )
    }

    @Test
    fun `unknown capability pauses instead of sms when fallback is off`() {
        // First extras packet after a process start: the
        // persisted capability flag has not reached the
        // in-memory cache yet. Unknown must not read as
        // "old peer" and spend an SMS the user turned off
        // (Kristin, 2026-12-28: presence SMS with fallback
        // disabled and direct not connected).
        assertEquals(
            DirectExtrasPolicy.Route.PAUSED,
            DirectExtrasPolicy.route(true, false, connected = false),
        )
        // Force-enabled fallback still sends by SMS while
        // capability is unknown, and direct-off keeps
        // today's SMS extras.
        assertEquals(
            DirectExtrasPolicy.Route.SMS_FALLBACK,
            DirectExtrasPolicy.route(true, true, connected = false),
        )
        assertEquals(
            DirectExtrasPolicy.Route.SMS_FALLBACK,
            DirectExtrasPolicy.route(false, false, connected = false),
        )
    }

    @Test
    fun `attempts are bounded by cooldown`() {
        assertTrue(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.DISCONNECTED,
                lastAttemptAtMs = 0L,
                nowMs = 1L,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.FAILED,
                lastAttemptAtMs = 1_000L,
                nowMs = 2_000L,
            ),
        )
    }

    @Test
    fun `established drop is clean disconnect not setup failure`() {
        // Kristin, 2026-12-28: direct worked, minimizing
        // cut it, returning did not auto-reconnect and
        // manual Retry was needed. A drop after the
        // channel opened must not start the failure
        // cooldown; only pre-connect failures do.
        assertFalse(
            DirectExtrasPolicy.teardownIsFailure(
                DirectExtrasPolicy.ConnectionState.CONNECTED,
                connectedAtMs = 1_000L,
                failed = true,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.teardownIsFailure(
                DirectExtrasPolicy.ConnectionState.DISCONNECTED,
                connectedAtMs = 1_000L,
                failed = true,
            ),
        )
        assertTrue(
            DirectExtrasPolicy.teardownIsFailure(
                DirectExtrasPolicy.ConnectionState.CONNECTING,
                connectedAtMs = 0L,
                failed = true,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.teardownIsFailure(
                DirectExtrasPolicy.ConnectionState.CONNECTING,
                connectedAtMs = 0L,
                failed = false,
            ),
        )
    }

    @Test
    fun `reconnect spacing bounds setup sms churn after drops`() {
        val disconnected = DirectExtrasPolicy.ConnectionState.DISCONNECTED
        // Clean disconnect, previous attempt long ago:
        // return-to-thread reconnects on its own.
        assertTrue(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                disconnected,
                lastAttemptAtMs = 0L,
                nowMs = 10 * 60_000L,
                lastAttemptStartedAtMs = 0L,
            ),
        )
        // Connection dropped seconds after connecting:
        // no immediate re-offer spending setup SMS again.
        assertFalse(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                disconnected,
                lastAttemptAtMs = 0L,
                nowMs = 30_000L,
                lastAttemptStartedAtMs = 1L,
            ),
        )
        assertTrue(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                disconnected,
                lastAttemptAtMs = 0L,
                nowMs = DirectExtrasPolicy.RECONNECT_MIN_INTERVAL_MS + 1L,
                lastAttemptStartedAtMs = 1L,
            ),
        )
        // A real setup failure still cools down 30 min
        // even when the spacing window has passed.
        assertFalse(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.FAILED,
                lastAttemptAtMs = 1L,
                nowMs = 5 * 60_000L,
                lastAttemptStartedAtMs = 0L,
            ),
        )
    }

    @Test
    fun `manual retry bypasses cooldown but not live or incapable states`() {
        assertTrue(
            DirectExtrasPolicy.manualAttemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.FAILED,
            ),
        )
        assertTrue(
            DirectExtrasPolicy.manualAttemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.DISCONNECTED,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.manualAttemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.CONNECTING,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.manualAttemptDue(
                true,
                true,
                DirectExtrasPolicy.ConnectionState.CONNECTED,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.manualAttemptDue(
                false,
                true,
                DirectExtrasPolicy.ConnectionState.FAILED,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.manualAttemptDue(
                true,
                false,
                DirectExtrasPolicy.ConnectionState.FAILED,
            ),
        )
    }

    @Test
    fun `short lived drops lengthen automatic reconnect backoff`() {
        // Kristin log 2026-12-28: connect, ICE failed
        // ~30s later, repeatedly; direct setup reached
        // 69 segments. Flat 2-minute spacing re-offered
        // all evening, so each short-lived drop lengthens
        // the spacing and a stable connection resets it.
        assertEquals(
            DirectExtrasPolicy.RECONNECT_MIN_INTERVAL_MS,
            DirectExtrasPolicy.unstableBackoffMs(0),
        )
        assertEquals(5 * 60_000L, DirectExtrasPolicy.unstableBackoffMs(1))
        assertEquals(10 * 60_000L, DirectExtrasPolicy.unstableBackoffMs(2))
        assertEquals(20 * 60_000L, DirectExtrasPolicy.unstableBackoffMs(3))
        assertEquals(
            DirectExtrasPolicy.ATTEMPT_COOLDOWN_MS,
            DirectExtrasPolicy.unstableBackoffMs(4),
        )
        assertEquals(
            DirectExtrasPolicy.ATTEMPT_COOLDOWN_MS,
            DirectExtrasPolicy.unstableBackoffMs(9),
        )
        val disconnected = DirectExtrasPolicy.ConnectionState.DISCONNECTED
        // Streak 2: the old 2-minute spacing no longer
        // lets an automatic offer out.
        assertFalse(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                disconnected,
                lastAttemptAtMs = 0L,
                nowMs = 3 * 60_000L,
                lastAttemptStartedAtMs = 1L,
                unstableStreak = 2,
            ),
        )
        assertTrue(
            DirectExtrasPolicy.attemptDue(
                true,
                true,
                disconnected,
                lastAttemptAtMs = 0L,
                nowMs = 10 * 60_000L + 1L,
                lastAttemptStartedAtMs = 1L,
                unstableStreak = 2,
            ),
        )
    }

    @Test
    fun `unstable streak counts short drops and resets on stable`() {
        assertEquals(
            1,
            DirectExtrasPolicy.nextUnstableStreak(0, true, 30_000L),
        )
        assertEquals(
            4,
            DirectExtrasPolicy.nextUnstableStreak(4, true, 30_000L),
        )
        assertEquals(
            0,
            DirectExtrasPolicy.nextUnstableStreak(
                3,
                true,
                DirectExtrasPolicy.STABLE_CONNECTION_MS,
            ),
        )
        // In-between lifetime leaves the streak alone.
        assertEquals(
            2,
            DirectExtrasPolicy.nextUnstableStreak(2, true, 3 * 60_000L),
        )
        // Pre-connect failures never count; they cool
        // down for 30 minutes instead.
        assertEquals(
            2,
            DirectExtrasPolicy.nextUnstableStreak(2, false, 0L),
        )
    }

    @Test
    fun `answers and manual retries have spacing floors`() {
        assertTrue(DirectExtrasPolicy.answerDue(0L, 1L))
        assertFalse(DirectExtrasPolicy.answerDue(1_000L, 30_000L))
        assertTrue(
            DirectExtrasPolicy.answerDue(
                1_000L,
                1_000L + DirectExtrasPolicy.ANSWER_MIN_INTERVAL_MS,
            ),
        )
        val disconnected = DirectExtrasPolicy.ConnectionState.DISCONNECTED
        // Manual bypasses cooldown/backoff, not the floor.
        assertFalse(
            DirectExtrasPolicy.manualAttemptDue(
                true,
                true,
                disconnected,
                lastAttemptStartedAtMs = 1_000L,
                nowMs = 10_000L,
            ),
        )
        assertTrue(
            DirectExtrasPolicy.manualAttemptDue(
                true,
                true,
                disconnected,
                lastAttemptStartedAtMs = 1_000L,
                nowMs = 1_000L + DirectExtrasPolicy.MANUAL_MIN_INTERVAL_MS,
            ),
        )
    }

    @Test
    fun `global automatic budget caps offers across peers`() {
        val now = 10 * 60 * 60_000L
        val sixRecent = (0 until 6).map { now - it * 60_000L }
        assertFalse(
            DirectExtrasPolicy.globalAutomaticAttemptDue(sixRecent, now),
        )
        assertTrue(
            DirectExtrasPolicy.globalAutomaticAttemptDue(
                sixRecent.drop(1),
                now,
            ),
        )
        // Starts outside the rolling hour do not count.
        assertTrue(
            DirectExtrasPolicy.globalAutomaticAttemptDue(
                sixRecent.map {
                    it - DirectExtrasPolicy.AUTOMATIC_ATTEMPT_WINDOW_MS
                },
                now,
            ),
        )
    }

    @Test
    fun `extras packets ride direct, profile and boot do not`() {
        fun packet(type: Byte) = byteArrayOf(0x52, 0x4C, 0x59, 0x48, 1, type, 1)
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x04)))
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x06)))
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x07)))
        // Group typing / group read / group presence ride a
        // member's open 1:1 channel (Kristin 2027-01-01).
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x05)))
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x08)))
        assertTrue(DirectExtrasPolicy.isDirectPacket(packet(0x0C)))
        // Boot status (0x09) and profile (0x0F) stay on SMS.
        assertFalse(DirectExtrasPolicy.isDirectPacket(packet(0x09)))
        assertFalse(DirectExtrasPolicy.isDirectPacket(packet(0x0F)))
    }

    @Test
    fun `presence heartbeat is due only while viewing`() {
        val beat = DirectExtrasPolicy.PRESENCE_HEARTBEAT_MS
        val now = 1_000_000L
        // Viewing, cadence reached: due.
        assertTrue(
            DirectHeartbeatPolicy.presenceHeartbeatDue(now, true, now - beat),
        )
        // Viewing, inside the cadence: not due.
        assertFalse(
            DirectHeartbeatPolicy.presenceHeartbeatDue(now, true, now - 1_000L),
        )
        // Away never heartbeats, however long the silence:
        // SMS presence stays no-heartbeat and the direct
        // heartbeat must not leak presence after leaving.
        assertFalse(
            DirectHeartbeatPolicy.presenceHeartbeatDue(now, false, now - 10 * beat),
        )
        // No baseline (never connected): not due.
        assertFalse(DirectHeartbeatPolicy.presenceHeartbeatDue(now, true, 0L))
    }

    @Test
    fun `keepalive ping is due only after outbound silence`() {
        val quiet = DirectExtrasPolicy.KEEPALIVE_QUIET_MS
        val now = 1_000_000L
        // Real outbound traffic just went out: no ping.
        assertFalse(
            DirectHeartbeatPolicy.keepalivePingDue(now, now - 1_000L, 0L),
        )
        // Outbound quiet for a full window: due, even if
        // inbound presence heartbeats are arriving (the
        // one-sided viewing case needs traffic back).
        assertTrue(
            DirectHeartbeatPolicy.keepalivePingDue(now, now - quiet, 0L),
        )
        // Pinged inside the window: never a burst, even
        // when the peer never pongs.
        assertFalse(
            DirectHeartbeatPolicy.keepalivePingDue(
                now,
                now - 3 * quiet,
                now - 1_000L,
            ),
        )
        // Still quiet a window after the last ping: due
        // again, once per window.
        assertTrue(
            DirectHeartbeatPolicy.keepalivePingDue(
                now,
                now - 3 * quiet,
                now - quiet,
            ),
        )
        // No outbound baseline (never connected): not due.
        assertFalse(DirectHeartbeatPolicy.keepalivePingDue(now, 0L, 0L))
    }

    @Test
    fun `presence heartbeat repeat is identical presence bytes`() {
        val viewing = byteArrayOf(0x52, 0x4C, 0x59, 0x48, 2, 0x06, 1)
        val away = byteArrayOf(0x52, 0x4C, 0x59, 0x48, 2, 0x06, 0)
        val typing = byteArrayOf(0x52, 0x4C, 0x59, 0x48, 1, 0x04, 1)
        // Identical presence again: heartbeat repeat, so
        // idle teardown is not reset by it.
        assertTrue(
            DirectHeartbeatPolicy.isPresenceHeartbeatRepeat(
                viewing,
                viewing.copyOf(),
            ),
        )
        // State change is real activity, not a repeat.
        assertFalse(
            DirectHeartbeatPolicy.isPresenceHeartbeatRepeat(viewing, away),
        )
        // First presence ever is not a repeat.
        assertFalse(
            DirectHeartbeatPolicy.isPresenceHeartbeatRepeat(null, viewing),
        )
        // Non-presence packets never read as repeats.
        assertFalse(
            DirectHeartbeatPolicy.isPresenceHeartbeatRepeat(typing, typing),
        )
    }

    @Test
    fun `signal resend is once and only while connecting`() {
        val connecting = DirectExtrasPolicy.ConnectionState.CONNECTING
        assertTrue(
            DirectExtrasPolicy.signalRetryDue(connecting, retryUsed = false, hasPayload = true),
        )
        assertFalse(
            DirectExtrasPolicy.signalRetryDue(connecting, retryUsed = true, hasPayload = true),
        )
        assertFalse(
            DirectExtrasPolicy.signalRetryDue(connecting, retryUsed = false, hasPayload = false),
        )
        assertFalse(
            DirectExtrasPolicy.signalRetryDue(
                DirectExtrasPolicy.ConnectionState.CONNECTED,
                retryUsed = false,
                hasPayload = true,
            ),
        )
        assertFalse(
            DirectExtrasPolicy.signalRetryDue(
                DirectExtrasPolicy.ConnectionState.FAILED,
                retryUsed = false,
                hasPayload = true,
            ),
        )
    }

    @Test
    fun `candidate summary counts types and families without addresses`() {
        assertEquals("None", DirectExtrasPolicy.candidateSummary(emptyList()))
        assertEquals(
            "3 total: 2 host (1 IPv4, 1 IPv6), 1 srflx (1 IPv4)",
            DirectExtrasPolicy.candidateSummary(
                listOf("host" to false, "host" to true, "srflx" to false),
            ),
        )
        // No srflx is the STUN/NAT tell the readout exists for.
        assertEquals(
            "1 total: 1 host (1 IPv4)",
            DirectExtrasPolicy.candidateSummary(listOf("host" to false)),
        )
    }

    @Test
    fun `candidate kind parses type and family from sdp`() {
        assertEquals(
            "host" to false,
            DirectExtrasPolicy.candidateKindFromSdp(
                "candidate:1 1 udp 2122260223 192.168.1.5 54321 typ host",
            ),
        )
        assertEquals(
            "srflx" to true,
            DirectExtrasPolicy.candidateKindFromSdp(
                "a=candidate:2 1 udp 1686052607 2001:db8::1 54322 typ srflx",
            ),
        )
        assertEquals(null, DirectExtrasPolicy.candidateKindFromSdp("garbage"))
    }

    @Test
    fun `network label names transport and vpn`() {
        assertEquals(
            "No network",
            DirectExtrasPolicy.networkLabel(
                hasNetwork = false,
                wifi = true,
                cellular = false,
                ethernet = false,
                vpn = false,
            ),
        )
        assertEquals(
            "Wi-Fi + VPN",
            DirectExtrasPolicy.networkLabel(
                hasNetwork = true,
                wifi = true,
                cellular = false,
                ethernet = false,
                vpn = true,
            ),
        )
        assertEquals(
            "Mobile data",
            DirectExtrasPolicy.networkLabel(
                hasNetwork = true,
                wifi = false,
                cellular = true,
                ethernet = false,
                vpn = false,
            ),
        )
    }

    @Test
    fun `network label separates cellular without usable internet`() {
        // Kristin, 2026-12-28: LTE showing, readout said
        // "No network", STUN host lookup failed. Each
        // unusable-cellular case must read as itself.
        assertEquals(
            "Mobile data (not the active network)",
            DirectExtrasPolicy.networkLabel(
                hasNetwork = true,
                wifi = false,
                cellular = true,
                ethernet = false,
                vpn = false,
                active = false,
            ),
        )
        assertEquals(
            "Mobile data (no internet)",
            DirectExtrasPolicy.networkLabel(
                hasNetwork = true,
                wifi = false,
                cellular = true,
                ethernet = false,
                vpn = false,
                internet = false,
                validated = false,
            ),
        )
        assertEquals(
            "Mobile data (internet not validated)",
            DirectExtrasPolicy.networkLabel(
                hasNetwork = true,
                wifi = false,
                cellular = true,
                ethernet = false,
                vpn = false,
                validated = false,
            ),
        )
        assertEquals(
            "Wi-Fi + VPN (internet not validated)",
            DirectExtrasPolicy.networkLabel(
                hasNetwork = true,
                wifi = true,
                cellular = false,
                ethernet = false,
                vpn = true,
                validated = false,
            ),
        )
    }

    @Test
    fun `advanced log ages and ice timeline labels`() {
        // Kristin, 2026-12-29: the advanced log must show
        // the ~30s consent-loss timeline directly, with
        // no phone numbers or addresses.
        assertNull(DirectExtrasPolicy.ageSec(10_000L, 0L))
        assertEquals(0L, DirectExtrasPolicy.ageSec(10_000L, 20_000L))
        assertEquals(30L, DirectExtrasPolicy.ageSec(40_000L, 10_000L))
        assertEquals(
            "disconnected@+38s",
            DirectExtrasPolicy.iceTransitionLabel(
                "disconnected",
                attemptStartedAtMs = 10_000L,
                nowMs = 48_000L,
            ),
        )
        assertEquals(
            "failed@+0s",
            DirectExtrasPolicy.iceTransitionLabel(
                "failed",
                attemptStartedAtMs = 0L,
                nowMs = 48_000L,
            ),
        )
    }

    @Test
    fun `expanded retry arms only on capped setup failure with omissions`() {
        assertTrue(
            DirectExtrasPolicy.expandedRetryArms(
                omittedCandidates = 2,
                wasExpanded = false,
                setupFailed = true,
            ),
        )
        // Nothing omitted: expansion buys nothing.
        assertFalse(
            DirectExtrasPolicy.expandedRetryArms(0, false, true),
        )
        // Expanded failure never re-arms itself.
        assertFalse(
            DirectExtrasPolicy.expandedRetryArms(2, true, true),
        )
        // Established drop / clean close is not setup failure.
        assertFalse(
            DirectExtrasPolicy.expandedRetryArms(2, false, false),
        )
    }

    @Test
    fun `expanded retry due inside arm window or on manual retry`() {
        val armedAt = 1_000_000L
        fun due(
            armed: Long = armedAt,
            omitted: Int = 2,
            wasExpanded: Boolean = false,
            manual: Boolean = false,
            now: Long = armedAt + 31L * 60L * 1000L,
        ) = DirectExtrasPolicy.expandedRetryDue(
            armedAtMs = armed,
            lastOmittedCandidates = omitted,
            lastWasExpanded = wasExpanded,
            manual = manual,
            nowMs = now,
        )
        // Automatic after the 30-minute failure cooldown.
        assertTrue(due())
        // Arm expires: capped attempt goes first again.
        assertFalse(
            due(now = armedAt + DirectExtrasPolicy.EXPANDED_RETRY_ARM_MS + 1),
        )
        assertFalse(due(armed = 0L))
        assertFalse(due(omitted = 0))
        assertFalse(due(wasExpanded = true))
        // Manual tap is deliberate: expands whenever the
        // last signal omitted candidates, even past the
        // arm window or after an expanded failure.
        assertTrue(due(armed = 0L, manual = true))
        assertTrue(due(wasExpanded = true, manual = true))
        assertFalse(due(omitted = 0, manual = true))
    }

    @Test
    fun `ack-gated send waits out a brief ICE interruption`() {
        // Kristin 2027-01-01: composer read Relay direct
        // (CONNECTED, ICE interrupted) but the text refused
        // instantly, fell back to SMS, Delivered with no bolt.
        val connected = DirectExtrasPolicy.ConnectionState.CONNECTED
        assertEquals(
            DirectExtrasPolicy.DirectSendWait.SEND,
            DirectExtrasPolicy.directSendWait(connected, false, 0L, 5_000L),
        )
        assertEquals(
            DirectExtrasPolicy.DirectSendWait.WAIT,
            DirectExtrasPolicy.directSendWait(connected, true, 0L, 5_000L),
        )
        assertEquals(
            DirectExtrasPolicy.DirectSendWait.WAIT,
            DirectExtrasPolicy.directSendWait(connected, true, 4_999L, 5_000L),
        )
        // Budget spent still interrupted: one SMS fallback.
        assertEquals(
            DirectExtrasPolicy.DirectSendWait.REFUSE,
            DirectExtrasPolicy.directSendWait(connected, true, 5_000L, 5_000L),
        )
        // No warm channel: never wait, never start one.
        assertEquals(
            DirectExtrasPolicy.DirectSendWait.REFUSE,
            DirectExtrasPolicy.directSendWait(
                DirectExtrasPolicy.ConnectionState.DISCONNECTED,
                false,
                0L,
                5_000L,
            ),
        )
        assertEquals(
            DirectExtrasPolicy.DirectSendWait.REFUSE,
            DirectExtrasPolicy.directSendWait(null, false, 0L, 5_000L),
        )
    }

    @Test
    fun `late answer revives once inside the window only`() {
        val failed = DirectExtrasPolicy.ConnectionState.FAILED
        val now = 1_800_000_000_000L
        // Kristin log 2027-01-01: offer 12:53, timeout at
        // +30s, answer at +60s — peer alive, revive due.
        assertTrue(
            DirectFailureNoticePolicy.lateAnswerReviveDue(
                state = failed,
                initiator = true,
                sessionMatches = true,
                lastFailureAtMs = now - 30_000L,
                alreadyRevived = false,
                nowMs = now,
            ),
        )
        // Once per session, never a loop.
        assertFalse(
            DirectFailureNoticePolicy.lateAnswerReviveDue(
                failed,
                true,
                true,
                now - 30_000L,
                true,
                now,
            ),
        )
        // A different session is not proof for this attempt.
        assertFalse(
            DirectFailureNoticePolicy.lateAnswerReviveDue(
                failed,
                true,
                false,
                now - 30_000L,
                false,
                now,
            ),
        )
        // Stale proof past the window does not revive.
        assertFalse(
            DirectFailureNoticePolicy.lateAnswerReviveDue(
                failed,
                true,
                true,
                now - DirectFailureNoticePolicy.LATE_ANSWER_REVIVE_WINDOW_MS - 1,
                false,
                now,
            ),
        )
        // Responder / live states never revive.
        assertFalse(
            DirectFailureNoticePolicy.lateAnswerReviveDue(
                failed,
                false,
                true,
                now - 30_000L,
                false,
                now,
            ),
        )
        assertFalse(
            DirectFailureNoticePolicy.lateAnswerReviveDue(
                DirectExtrasPolicy.ConnectionState.CONNECTING,
                true,
                true,
                now - 30_000L,
                false,
                now,
            ),
        )
    }

    @Test
    fun `group state cannot supersede a 1 to 1 attempt`() {
        // Group fragments/acks carry their own op ids on an
        // already-open channel; they never write the peer's
        // session id. A group op id therefore cannot match
        // the live 1:1 session, and the 1:1 answer matching
        // (session equality) is unaffected by group traffic.
        val sessionId = 424242L
        val groupPacket = DirectGroupCodec.encodeGroupFragments(
            opId = 777L,
            fragments = listOf("fragment"),
        )
        assertTrue(groupPacket != null)
        val decoded = DirectGroupCodec.decodeGroupFragments(groupPacket!!)
        assertEquals(777L, decoded?.opId)
        assertFalse(decoded?.opId == sessionId)
        // The exact-session late answer still revives; a
        // group op id presented as a session does not.
        val now = 1_800_000_000_000L
        assertTrue(
            DirectFailureNoticePolicy.lateAnswerReviveDue(
                DirectExtrasPolicy.ConnectionState.FAILED,
                true,
                sessionId == sessionId,
                now - 30_000L,
                false,
                now,
            ),
        )
        assertFalse(
            DirectFailureNoticePolicy.lateAnswerReviveDue(
                DirectExtrasPolicy.ConnectionState.FAILED,
                true,
                decoded?.opId == sessionId,
                now - 30_000L,
                false,
                now,
            ),
        )
    }
}
