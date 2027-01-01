/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

/**
 * Pure routing and attempt-budget rules for direct (WebRTC)
 * 1:1 extras. Presence, typing, and read state prefer the
 * direct channel; when it is not connected they travel by SMS
 * only when the user explicitly force-enabled SMS fallback
 * extras. Otherwise they pause instead of silently spending
 * carrier texts. Media is never routed here; a 1:1 encrypted
 * text may ride an already-open channel (Slice 1) but never
 * starts one, and its SMS fallback is unconditional — a user
 * message is never paused by the extras rules.
 *
 * Groups are deliberately outside this slice: group extras
 * keep today's SMS behavior until a mesh design is measured.
 * A group mesh needs one peer connection per member pair and
 * no tunnel/SFU for text extras, but every pair still has its
 * own NAT success/failure and setup cost.
 */
object DirectExtrasPolicy {

    /** Minimum spacing between direct setup attempts to one peer. */
    const val ATTEMPT_COOLDOWN_MS: Long = 30L * 60L * 1000L

    /** How long a warm connection may idle before teardown. */
    const val IDLE_TEARDOWN_MS: Long = 5L * 60L * 1000L

    /**
     * Minimum spacing between automatic setup attempts.
     * Every fresh connection spends setup SMS (offer and
     * answer), so a connection that keeps dropping seconds
     * after it connects must not re-offer on every extras
     * packet. Two minutes still lets the normal
     * minimize-and-return case reconnect on its own: that
     * attempt starts well after the previous one.
     */
    const val RECONNECT_MIN_INTERVAL_MS: Long = 2L * 60L * 1000L

    /**
     * A connection that drops inside this window never
     * proved the path stable (Kristin log 2026-12-28:
     * repeated connect, then ICE failed ~30s later).
     * Consecutive short-lived drops lengthen the automatic
     * reconnect spacing (see [unstableBackoffMs]) instead
     * of re-offering every two minutes all evening; the
     * flat spacing alone still allowed ~30 offers/hour.
     */
    const val SHORT_LIVED_CONNECTION_MS: Long = 2L * 60L * 1000L

    /** A connection alive this long resets the unstable streak. */
    const val STABLE_CONNECTION_MS: Long = 5L * 60L * 1000L

    /**
     * Minimum spacing between answers to one peer. The
     * responder spends answer SMS too, and it previously
     * had no bound at all: every offer was answered, and
     * answering did not stamp the attempt clock, so after
     * a drop both phones could re-offer into glare and
     * spend three signals for one reconnect.
     */
    const val ANSWER_MIN_INTERVAL_MS: Long = 60_000L

    /**
     * Manual Retry bypasses the failure cooldown and the
     * unstable backoff (deliberate network-combination
     * testing), but not this floor: rapid taps after a
     * drop must not each spend an offer.
     */
    const val MANUAL_MIN_INTERVAL_MS: Long = 30_000L

    /** Automatic offers across all peers per rolling hour. */
    const val MAX_AUTOMATIC_ATTEMPTS_PER_HOUR: Int = 6

    const val AUTOMATIC_ATTEMPT_WINDOW_MS: Long = 60L * 60L * 1000L

    /**
     * Automatic reconnect spacing after [streak]
     * consecutive short-lived established drops:
     * 2, 5, 10, 20, then 30 minutes. A stable connection
     * resets the streak, so the normal
     * minimize-and-return case keeps the 2-minute floor.
     */
    fun unstableBackoffMs(streak: Int): Long = when {
        streak <= 0 -> RECONNECT_MIN_INTERVAL_MS
        streak == 1 -> 5L * 60L * 1000L
        streak == 2 -> 10L * 60L * 1000L
        streak == 3 -> 20L * 60L * 1000L
        else -> ATTEMPT_COOLDOWN_MS
    }

    /**
     * Streak after one established connection ends.
     * Short-lived drops count up (capped where the
     * backoff caps), a stable lifetime resets, and the
     * in-between lifetimes leave the streak unchanged.
     * Non-established endings never touch it: setup
     * failures already cool down for 30 minutes.
     */
    fun nextUnstableStreak(
        streak: Int,
        established: Boolean,
        lifetimeMs: Long,
    ): Int = when {
        !established -> streak
        lifetimeMs >= STABLE_CONNECTION_MS -> 0
        lifetimeMs < SHORT_LIVED_CONNECTION_MS ->
            minOf(streak + 1, 4)
        else -> streak
    }

    /** Whether answering one more offer stays inside the bound. */
    fun answerDue(lastAnswerStartedAtMs: Long, nowMs: Long): Boolean =
        lastAnswerStartedAtMs <= 0L ||
            nowMs - lastAnswerStartedAtMs >= ANSWER_MIN_INTERVAL_MS

    /**
     * Global automatic-offer budget across peers, so
     * several unstable peers cannot each spend at their
     * own per-peer rate. Manual retries and answers are
     * not counted here; they have their own bounds.
     */
    fun globalAutomaticAttemptDue(
        recentAutomaticStartsMs: List<Long>,
        nowMs: Long,
    ): Boolean = recentAutomaticStartsMs.count {
        nowMs - it < AUTOMATIC_ATTEMPT_WINDOW_MS
    } < MAX_AUTOMATIC_ATTEMPTS_PER_HOUR

    /**
     * How long a capped setup failure that omitted
     * candidates arms the one expanded retry (Kristin,
     * 2026-12-29): the retry may include the 5th/6th
     * candidates and spend a third fragment, but only
     * once per failure episode and only soon after —
     * the failure cooldown is 30 minutes, so an
     * automatic expanded retry lands 30–60 minutes
     * after the failure; past that the network has
     * likely changed and a capped attempt goes first
     * again. Manual Retry is deliberate and may expand
     * whenever the last signal omitted candidates.
     */
    const val EXPANDED_RETRY_ARM_MS: Long = 60L * 60L * 1000L

    /** Whether a setup failure arms the expanded retry. */
    fun expandedRetryArms(
        omittedCandidates: Int,
        wasExpanded: Boolean,
        setupFailed: Boolean,
    ): Boolean = setupFailed && omittedCandidates > 0 && !wasExpanded

    /**
     * Whether the next attempt may expand its candidate
     * set. Automatic: only inside the arm window after
     * a capped failure that omitted candidates, and the
     * arm is consumed by that attempt, so an expanded
     * failure never re-arms itself. Manual: the tap is
     * deliberate, so it may expand whenever the last
     * signal omitted candidates. Either way the normal
     * gates still apply first — failure cooldown and
     * unstable backoff and the global hourly budget for
     * automatic attempts, the 30-second floor for
     * manual ones; expansion changes only which
     * candidates ride the signal.
     */
    fun expandedRetryDue(
        armedAtMs: Long,
        lastOmittedCandidates: Int,
        lastWasExpanded: Boolean,
        manual: Boolean,
        nowMs: Long,
    ): Boolean = if (manual) {
        lastOmittedCandidates > 0
    } else {
        armedAtMs > 0L &&
            nowMs - armedAtMs <= EXPANDED_RETRY_ARM_MS &&
            lastOmittedCandidates > 0 &&
            !lastWasExpanded
    }

    /** Setup must connect inside this window or fall back. */
    const val CONNECT_TIMEOUT_MS: Long = 30_000L

    /** ICE gathering cap before the compact offer/answer is sent. */
    const val GATHER_TIMEOUT_MS: Long = 4_000L

    /** Pause before the one signal resend after a radio rejection. */
    const val SIGNAL_RETRY_DELAY_MS: Long = 3_000L

    /**
     * How long an edit/delete sent over direct waits for
     * the peer's ack before falling back to the encrypted
     * SMS packet exactly once. Short: the channel is
     * already connected, so an ack is one round trip;
     * no ack means the peer build does not speak
     * mutation-over-direct or the channel is dying.
     */
    const val MUTATION_ACK_TIMEOUT_MS: Long = 3_000L

    /**
     * How long a reaction sent over direct waits for the
     * peer's ack before falling back to the encrypted SMS
     * packet exactly once. Same bound as a mutation: the
     * channel is already connected and the fold is one
     * round trip; no ack means the peer build does not
     * speak reaction-over-direct or the channel is dying.
     */
    const val REACTION_ACK_TIMEOUT_MS: Long = 3_000L

    /**
     * Group fragment-set ack wait, per member: the receiver
     * reassembles and sender-key-decrypts before acking, so
     * this matches the 1:1 text budget.
     */
    const val GROUP_ACK_TIMEOUT_MS: Long = 5_000L

    /**
     * How long a 1:1 text sent over direct waits for the
     * peer's ack before falling back to the encrypted SMS
     * fragments exactly once. Longer than the mutation wait:
     * the receiver acks only after the durable Room insert
     * plus the plaintext provider row, and a needless timeout
     * spends the very SMS segments direct exists to save
     * (the UUID dedupe makes the late copy harmless either
     * way). Still short enough that a dying channel delays
     * the SMS send by seconds, not minutes.
     */
    const val TEXT_ACK_TIMEOUT_MS: Long = 5_000L

    /**
     * Keepalive ping cadence (Kristin log, 2026-12-29:
     * ICE disconnected ~20-27s after connect on a ~26s
     * cycle, host-to-host over Wi-Fi + VPN). A ping is due
     * only after this much inbound silence, so it lands
     * well inside the observed disconnect window without
     * adding traffic while real packets are flowing. The
     * check runs at half the quiet window; the worst case
     * is one tiny packet per quiet window per connected
     * peer, and only until the idle teardown — ping/pong
     * never extend it. Battery tradeoff, stated plainly:
     * up to ~30 extra radio wakes across a five-minute
     * idle tail, against setup SMS (offer + answer, 2
     * segments each side) for every reconnect the ping
     * prevents.
     */
    const val KEEPALIVE_QUIET_MS: Long = 10_000L

    /** How often the keepalive loop checks for due pings. */
    const val KEEPALIVE_CHECK_MS: Long = 5_000L

    /**
     * Presence heartbeat cadence over direct only (Kristin,
     * 2026-12-29): while this phone is viewing the thread
     * and the direct channel is connected, the latest
     * viewing presence packet re-sends at this cadence.
     * It costs no SMS — the channel is already open — and
     * the traffic itself may keep the path (radio, VPN/NAT
     * mapping) alive through the ~26s disconnect cycle in
     * her log. It also keeps "Active now" honest past the
     * receiver's 10-minute expiry for a long stare, which
     * the no-heartbeat SMS design deliberately gave up.
     * SMS presence stays no-heartbeat exactly as before:
     * this loop only ever sends on the open channel, and
     * when the channel drops the heartbeat stops with it
     * instead of falling back to SMS.
     */
    const val PRESENCE_HEARTBEAT_MS: Long = 10_000L

    enum class Route {
        DIRECT,
        SMS_FALLBACK,
        PAUSED,
    }

    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        FAILED,
    }

    /** What an ack-gated direct send does with the channel right now. */
    enum class DirectSendWait {
        /** Channel usable: send and wait for the ack. */
        SEND,

        /** Connected but ICE interrupted: wait out the recovery. */
        WAIT,

        /** No warm channel: SMS fallback, spend nothing waiting. */
        REFUSE,
    }

    /**
     * Ack-gated send (text / reaction / edit-delete) channel
     * decision. The composer reads Relay direct while the
     * state is CONNECTED, ICE interruption included — but the
     * send used to refuse instantly on that interruption and
     * fall back to SMS, so a text showed Delivered with no
     * bolt under a Relay direct composer while the next text
     * bolted (Kristin 2027-01-01). A brief interruption now
     * waits inside the same ack budget for ICE to recover;
     * only a channel that is not connected at all, or one
     * still interrupted when the budget runs out, falls back
     * to SMS exactly once. Pure, unit-tested.
     */
    fun directSendWait(
        state: ConnectionState?,
        iceInterrupted: Boolean,
        elapsedMs: Long,
        budgetMs: Long,
    ): DirectSendWait = when {
        state != ConnectionState.CONNECTED -> DirectSendWait.REFUSE
        !iceInterrupted -> DirectSendWait.SEND
        elapsedMs < budgetMs -> DirectSendWait.WAIT
        else -> DirectSendWait.REFUSE
    }

    /**
     * Peer capability is tri-state upstream: `null` means the peer's
     * declared capability has not been loaded yet (the first
     * extras packet after a process start, before the
     * persisted peer flags reach the in-memory cache).
     * Unknown must never read as "old peer": with direct on
     * and SMS fallback off, an unknown peer pauses exactly
     * like a capable one, or the first presence/typing/read
     * packet after every restart silently spends an SMS the
     * user turned off (Kristin, 2026-12-28: presence 3 with
     * fallback disabled). A proven old peer pauses too: the
     * fallback toggle says extras must not spend SMS when
     * direct is unavailable, and an old peer is exactly
     * that case (log 2026-12-28: presence SMS to a peer
     * declaring webrtc extras=false, fallback off). Only
     * direct-off keeps today's SMS extras, because then the
     * user has not opted into direct-or-pause at all.
     */
    fun route(
        directEnabled: Boolean,
        smsFallbackEnabled: Boolean,
        connected: Boolean,
    ): Route = when {
        directEnabled && connected -> Route.DIRECT
        !directEnabled -> Route.SMS_FALLBACK
        smsFallbackEnabled -> Route.SMS_FALLBACK
        else -> Route.PAUSED
    }

    fun attemptDue(
        directEnabled: Boolean,
        peerCapable: Boolean,
        state: ConnectionState,
        lastAttemptAtMs: Long,
        nowMs: Long,
        lastAttemptStartedAtMs: Long = 0L,
        unstableStreak: Int = 0,
    ): Boolean {
        if (!directEnabled || !peerCapable) return false
        if (state == ConnectionState.CONNECTING || state == ConnectionState.CONNECTED) {
            return false
        }
        val failureCooldownOver = lastAttemptAtMs <= 0L ||
            nowMs - lastAttemptAtMs >= ATTEMPT_COOLDOWN_MS
        val spacingOver = lastAttemptStartedAtMs <= 0L ||
            nowMs - lastAttemptStartedAtMs >= unstableBackoffMs(unstableStreak)
        return failureCooldownOver && spacingOver
    }

    /**
     * Whether a teardown counts as a setup failure that
     * starts the 30-minute cooldown. A channel that had
     * already connected and then dropped (app minimized
     * and the OS froze the process, peer closed Relay,
     * ICE consent lost) is a clean disconnect, not a
     * failed setup: the setup demonstrably worked, and
     * treating the drop as a failure left the next
     * return-to-thread blocked by the cooldown until
     * Kristin tapped Retry direct by hand (2026-12-28).
     * Only failures before the channel ever opened cool
     * down; reconnect churn after established drops is
     * bounded by [RECONNECT_MIN_INTERVAL_MS] instead.
     */
    fun teardownIsFailure(
        state: ConnectionState,
        connectedAtMs: Long,
        failed: Boolean,
    ): Boolean = failed &&
        state != ConnectionState.CONNECTED &&
        connectedAtMs <= 0L

    /**
     * Manual Details retry (Kristin, 2026-12-28): one tap
     * bypasses only the automatic failure cooldown, so she can
     * try network combinations (both Wi-Fi, both mobile data,
     * VPN on/off) without waiting 30 minutes. It never
     * interrupts a live/connecting channel and still requires
     * direct on plus a peer that declared support; the manager
     * separately keeps client-mode, carrier-safe, and blocked
     * guards. Each tap starts at most one offer.
     */
    fun manualAttemptDue(
        directEnabled: Boolean,
        peerCapable: Boolean,
        state: ConnectionState,
        lastAttemptStartedAtMs: Long = 0L,
        nowMs: Long = 0L,
    ): Boolean =
        directEnabled && peerCapable &&
            state != ConnectionState.CONNECTING &&
            state != ConnectionState.CONNECTED &&
            (
                lastAttemptStartedAtMs <= 0L ||
                    nowMs - lastAttemptStartedAtMs >= MANUAL_MIN_INTERVAL_MS
                )

    /**
     * Glare rule when both phones offer at once: the smaller
     * unsigned session id wins and its owner stays initiator;
     * the other abandons its offer and answers. Equal ids are
     * a replay of the same offer, never a second session.
     */
    fun localOfferWins(localSessionId: Long, remoteSessionId: Long): Boolean =
        java.lang.Long.compareUnsigned(localSessionId, remoteSessionId) < 0

    /**
     * One resend of the same offer/answer payload when a
     * signaling fragment is rejected by the radio while the
     * attempt is still connecting (Kristin logs 2026-12-28:
     * first fragment instantly rejected with
     * RESULT_NO_DEFAULT_SMS_APP, second fragment accepted;
     * the offer could never reassemble). Bounded to one:
     * a second rejection fails the attempt into the normal
     * cooldown, so a genuinely broken radio/default-app
     * state cannot drain SMS in a retry loop.
     */
    fun signalRetryDue(
        state: ConnectionState,
        retryUsed: Boolean,
        hasPayload: Boolean,
    ): Boolean =
        state == ConnectionState.CONNECTING && !retryUsed && hasPayload

    /**
     * Plain candidate summary for Details diagnostics:
     * counts by type and address family only, never the
     * addresses themselves, so a screenshot of the readout
     * does not hand out either phone's IP. Entries are
     * (type, isIpv6), e.g. ("srflx", false). A missing
     * srflx entry is the tell that STUN/NAT gave the phone
     * no public candidate to offer.
     */
    fun candidateSummary(entries: List<Pair<String, Boolean>>): String {
        if (entries.isEmpty()) return "None"
        val byType = entries.groupBy { it.first }
        val parts = byType.entries
            .sortedBy { it.key }
            .map { (type, group) ->
                val ipv4 = group.count { !it.second }
                val ipv6 = group.count { it.second }
                val families = listOfNotNull(
                    if (ipv4 > 0) "$ipv4 IPv4" else null,
                    if (ipv6 > 0) "$ipv6 IPv6" else null,
                ).joinToString(", ")
                "${group.size} $type ($families)"
            }
        return "${entries.size} total: ${parts.joinToString(", ")}"
    }

    /**
     * (type, isIpv6) from one ICE candidate SDP line, or
     * null when unparseable. The address itself is read
     * only to tell IPv4 from IPv6 and is never stored.
     */
    fun candidateKindFromSdp(sdp: String): Pair<String, Boolean>? {
        val parts = sdp.trim().removePrefix("a=").split(Regex("\\s+"))
        val typIndex = parts.indexOf("typ")
        if (typIndex < 0 || typIndex + 1 >= parts.size) return null
        val address = parts.getOrNull(4) ?: return null
        return parts[typIndex + 1] to address.contains(':')
    }

    /**
     * Network label for diagnostics, from transport flags:
     * "Wi-Fi", "Mobile data", "Wi-Fi + VPN", "No network".
     * Kristin tries combinations (both Wi-Fi, both mobile
     * data, VPN on/off), so the readout names the network
     * at attempt time and the network now.
     *
     * The qualifiers separate the cellular cases a bare
     * "No network" used to collapse (Kristin, 2026-12-28:
     * LTE showing, readout "No network", STUN host lookup
     * failing): a cellular network that exists but is not
     * the active/default network, one without internet
     * capability, and one whose internet Android has not
     * validated (captive portal, data off, no DNS) each
     * read differently, because only the validated case
     * can carry a direct connection. When the app itself
     * is denied network access (GrapheneOS network
     * permission) Android shows the app no networks at
     * all, which still reads "No network" — the readout
     * cannot distinguish that from data being off.
     */
    fun networkLabel(
        hasNetwork: Boolean,
        wifi: Boolean,
        cellular: Boolean,
        ethernet: Boolean,
        vpn: Boolean,
        active: Boolean = true,
        internet: Boolean = true,
        validated: Boolean = true,
    ): String {
        if (!hasNetwork) return "No network"
        val base = when {
            wifi -> "Wi-Fi"
            cellular -> "Mobile data"
            ethernet -> "Ethernet"
            else -> "Other network"
        }
        val withVpn = if (vpn) "$base + VPN" else base
        val qualifier = when {
            !active -> " (not the active network)"
            !internet -> " (no internet)"
            !validated -> " (internet not validated)"
            else -> ""
        }
        return withVpn + qualifier
    }

    /**
     * Whole seconds between [stampMs] and [nowMs] for the
     * advanced direct log, or null when never stamped.
     * Negative clock skew reads as 0, never negative.
     */
    fun ageSec(nowMs: Long, stampMs: Long): Long? =
        if (stampMs <= 0L) null else maxOf(0L, (nowMs - stampMs) / 1000L)

    /**
     * One ICE transition for the advanced log timeline,
     * e.g. "disconnected@+38s" measured from attempt
     * start, so a ~30s consent loss reads directly off
     * the entry without subtracting timestamps.
     */
    fun iceTransitionLabel(state: String, attemptStartedAtMs: Long, nowMs: Long): String =
        "$state@+${ageSec(nowMs, attemptStartedAtMs) ?: 0L}s"

    /**
     * Only 1:1 extras, edit/delete mutation/ack, 1:1
     * text/ack, and 1:1 reaction/ack packets may ride direct. Group forms,
     * profile, boot-status, and every other handshake
     * packet stay on their existing SMS paths.
     */
    fun isDirectPacket(data: ByteArray): Boolean {
        if (data.size < 6) return false
        val magic = byteArrayOf(0x52, 0x4C, 0x59, 0x48)
        if (!data.copyOfRange(0, 4).contentEquals(magic)) return false
        return when (data[5]) {
            0x04.toByte(), 0x06.toByte(), 0x07.toByte(),
            // Group extras (Kristin 2027-01-01): group typing,
            // group read receipt, group presence ride a
            // member's open 1:1 channel like their 1:1 forms;
            // unconnected members keep the existing SMS policy.
            0x05.toByte(), 0x08.toByte(), 0x0C.toByte(),
            DirectGroupCodec.TYPE_GROUP_FRAGMENTS,
            DirectGroupCodec.TYPE_ACK,
            DirectMutationCodec.TYPE_MUTATION,
            DirectMutationCodec.TYPE_ACK,
            DirectTextCodec.TYPE_TEXT,
            DirectTextCodec.TYPE_TEXT_ACK,
            DirectReactionCodec.TYPE_REACTION,
            DirectReactionCodec.TYPE_ACK,
            DirectKeepaliveCodec.TYPE_PING,
            DirectKeepaliveCodec.TYPE_PONG,
            DirectMediaCodec.TYPE_BEGIN,
            DirectMediaCodec.TYPE_DATA,
            DirectMediaCodec.TYPE_ACK,
            DirectMediaCodec.TYPE_CANCEL,
            -> true
            else -> false
        }
    }
}
