/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Presence send side: one v2 packet ([PresencePacket] /
 * [GroupPresencePacket]) as a data SMS on the handshake port.
 * The packet carries the state (away / bottom / scrolled) and
 * the honest read claim, so state changes confirm reads and
 * no per-text read SMS is spent.
 *
 * Coalescing is STATE-aware: a bottom<->scrolled transition
 * (or a return from away) always sends — the peer's live-Read
 * derivation depends on it — while a same-state repeat inside
 * [PresencePolicy.VIEWING_COALESCE_MS] coalesces as before
 * (its newer read claim rides the next transition/leave, and
 * the peer live-reads meanwhile). Origin-aware: phone and
 * linked devices each record their state here, and the peer
 * sees the effective state (any bottom wins, else any
 * scrolled, else away) — so one device leaving/scrolling
 * while another sits at the bottom sends nothing, and the
 * last bottom device leaving a scrolled one behind sends
 * the scrolled transition. A held (flap-grace) away packet
 * carries the LATEST read claim supplied while held.
 */
@Singleton
class PresenceSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
    private val groupSessions: E2eGroupSessionManager,
    // Carrier blocking: no presence into a carrier block.
    // Nullable so hand-constructed tests keep compiling.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
    // Persisted automatic-signal clocks: coalesce + last-sent
    // state survive a process restart. Nullable for tests.
    signalClock: AutomaticSignalClock? = null,
    // Direct extras (WebRTC 1:1): presence prefers the data
    // channel and pauses instead of SMS when the peer is
    // direct-capable, direct is down, and SMS fallback extras
    // are off. Lazy + nullable for hand-constructed tests.
    private val directExtras:
    dagger.Lazy<com.relay.sms.direct.DirectExtrasManager>? = null,
) {

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    /** Clock seam for tests (a var: Hilt cannot bind `() -> Long`). */
    internal var nowMs: () -> Long = System::currentTimeMillis

    // Flap-grace away packets held by this singleton: leaving
    // pops the ViewModel, so the grace lives here; a return
    // inside it cancels the held packet (+0 SMS).
    internal var stopGraceMs: Long = PresencePolicy.STOP_GRACE_MS
    private val pendingStopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingStops = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** A held away packet: latest signal wins while held. */
    private data class HeldStop(
        val signal: PresenceSignal,
        val linkedOrigin: Boolean,
        val heldSinceMs: Long,
    )

    private val heldStops = java.util.concurrent.ConcurrentHashMap<String, HeldStop>()

    /**
     * Holds [held] under [key], updating the payload of an
     * already-held packet (latest read claim) without
     * extending the original grace. [action] receives the
     * latest held value when the grace expires.
     */
    private fun schedulePendingStop(
        key: String,
        held: HeldStop,
        action: suspend (HeldStop) -> Unit,
    ) {
        heldStops.compute(key) { _, existing ->
            if (existing == null) {
                held
            } else {
                HeldStop(
                    signal = mergeClaim(existing.signal, held.signal),
                    linkedOrigin = held.linkedOrigin,
                    heldSinceMs = existing.heldSinceMs,
                )
            }
        }
        pendingStops.computeIfAbsent(key) {
            pendingStopScope.launch {
                delay(stopGraceMs)
                pendingStops.remove(key)
                val latest = heldStops.remove(key) ?: held
                action(latest)
            }
        }
    }

    /** Cancels a held away packet; returns it when one was held. */
    private fun cancelPendingStop(key: String): HeldStop? {
        val held = heldStops.remove(key)
        pendingStops.remove(key)?.cancel()
        return held
    }

    /** The newest read claim of the two signals (id follows it). */
    private fun mergeClaim(a: PresenceSignal, b: PresenceSignal): PresenceSignal {
        val winner = when {
            b.readUpToMs > a.readUpToMs -> b
            a.readUpToMs > b.readUpToMs -> a
            else -> if (b.e2eMessageId != null) b else a
        }
        return a.copy(readUpToMs = winner.readUpToMs, e2eMessageId = winner.e2eMessageId)
    }

    private fun maxClaim(signals: List<PresenceSignal>): PresenceSignal =
        signals.reduceOrNull { acc, next -> mergeClaim(acc, next) }
            ?: PresenceSignal(PresenceState.Away)

    // -- last-sent state (coalesce + transition detection) ----

    private val lastSentSignals =
        java.util.concurrent.ConcurrentHashMap<String, PresenceSignal>()

    /**
     * The last signal the peer was actually sent for [key]:
     * in-memory, else persisted (state byte in the clock
     * entry's count, read claim in its stamp), else the legacy
     * shape (a persisted VIEWING with no state meant bottom).
     */
    private fun lastSentSignal(key: String): PresenceSignal? {
        lastSentSignals[key]?.let { return it }
        val persisted = clock.get("presence-state:$key")
        if (persisted != null) {
            return PresenceSignal(
                PresenceState.fromWireByte(persisted.count.toByte()),
                persisted.stamp,
            )
        }
        return when {
            clock.get("presence-viewing:$key") != null ->
                PresenceSignal(PresenceState.ViewingBottom)
            clock.get("presence-stop:$key") != null ->
                PresenceSignal(PresenceState.Away)
            else -> null
        }
    }

    private fun recordSent(key: String, signal: PresenceSignal) {
        lastSentSignals[key] = signal
        clock.put(
            "presence-state:$key",
            AutomaticSignalClock.Entry(
                atMs = nowMs(),
                count = signal.state.wireByte.toInt(),
                stamp = signal.readUpToMs,
            ),
        )
        if (signal.viewing) {
            clock.put(
                "presence-viewing:$key",
                AutomaticSignalClock.Entry(nowMs()),
            )
            clock.remove("presence-stop:$key")
        } else {
            clock.put(
                "presence-stop:$key",
                AutomaticSignalClock.Entry(nowMs()),
            )
            clock.remove("presence-viewing:$key")
        }
    }

    private fun isCoalescedViewing(
        key: String,
        linkedOrigin: Boolean,
        directFast: Boolean = false,
    ): Boolean {
        val windowMs = if (directFast) {
            PresencePolicy.DIRECT_COALESCE_MS
        } else if (linkedOrigin) {
            PresencePolicy.LINKED_VIEWING_COALESCE_MS
        } else {
            PresencePolicy.VIEWING_COALESCE_MS
        }
        val last = clock.get("presence-viewing:$key")?.atMs ?: return false
        return nowMs() - last < windowMs
    }

    private fun isDuplicateStop(key: String, directFast: Boolean = false): Boolean {
        val last = clock.get("presence-stop:$key")?.atMs ?: return false
        val window = if (directFast) {
            PresencePolicy.DIRECT_COALESCE_MS
        } else {
            PresencePolicy.STOP_GRACE_MS
        }
        return nowMs() - last < window
    }

    /** Explicit Carrier-safe-off override for signals only. */
    fun allowSignalsAfterExplicitOverride() {
        carrierBlockStore?.allowSignalsAfterExplicitOverride()
    }

    // -- per-origin state --------------------------------------

    private data class OriginRecord(val signal: PresenceSignal, val atMs: Long)

    private val originRecords =
        java.util.concurrent.ConcurrentHashMap<
            String,
            java.util.concurrent.ConcurrentHashMap<Boolean, OriginRecord>,
            >()

    private fun originKey(key: String, linkedOrigin: Boolean): String =
        if (linkedOrigin) "presence-viewing-linked:$key" else "presence-viewing-phone:$key"

    private fun recordOrigin(key: String, linkedOrigin: Boolean, signal: PresenceSignal) {
        originRecords.computeIfAbsent(key) {
            java.util.concurrent.ConcurrentHashMap()
        }[linkedOrigin] = OriginRecord(signal, nowMs())
        clock.put(
            originKey(key, linkedOrigin),
            AutomaticSignalClock.Entry(
                atMs = nowMs(),
                count = signal.state.wireByte.toInt(),
                stamp = signal.readUpToMs,
            ),
        )
    }

    /** Removes one origin; returns its last record, if any. */
    private fun removeOrigin(key: String, linkedOrigin: Boolean): OriginRecord? {
        val record = originRecords[key]?.remove(linkedOrigin)
        clock.remove(originKey(key, linkedOrigin))
        return record
    }

    /**
     * Origins still viewing inside the receiver's active
     * window: in-memory records, plus persisted ones after a
     * restart (legacy persisted viewing = bottom, no claim).
     */
    private fun liveOrigins(key: String): List<OriginRecord> {
        val now = nowMs()
        return listOf(false, true).mapNotNull { linked ->
            val memory = originRecords[key]?.get(linked)
            val record = memory ?: clock.get(originKey(key, linked))?.let { entry ->
                OriginRecord(
                    PresenceSignal(
                        if (entry.count == 0) {
                            PresenceState.ViewingBottom
                        } else {
                            PresenceState.fromWireByte(entry.count.toByte())
                        },
                        entry.stamp,
                    ),
                    entry.atMs,
                )
            }
            record?.takeIf {
                it.signal.viewing && now - it.atMs < PresencePolicy.ACTIVE_WINDOW_MS
            }
        }
    }

    /** True when the peer still holds Active from our last viewing packet. */
    private fun peerHoldsActive(key: String): Boolean {
        val last = clock.get("presence-viewing:$key")?.atMs ?: return false
        return nowMs() - last < PresencePolicy.ACTIVE_WINDOW_MS
    }

    // -- the decision ------------------------------------------

    private sealed interface Decision {
        data object Suppress : Decision
        data class Hold(val signal: PresenceSignal) : Decision
        data class Send(val signal: PresenceSignal) : Decision
    }

    /**
     * Resolves one incoming [signal] from one origin into what
     * the peer should be sent. Mutates the origin records
     * (viewing records, away removes) even when suppressed:
     * the device IS in that state whether or not a packet
     * was needed.
     */
    private fun decide(
        key: String,
        signal: PresenceSignal,
        linkedOrigin: Boolean,
        stopGrace: Boolean,
        bootAnswer: Boolean,
        cancelledHeldStop: Boolean,
        directFast: Boolean = false,
    ): Decision {
        if (bootAnswer) {
            // Answering "away" while anyone here views is a
            // wasted segment and a false last-seen. No read
            // claim ever rides a boot answer.
            return if (liveOrigins(key).isNotEmpty() || peerHoldsActive(key)) {
                Decision.Suppress
            } else {
                awayDecision(key, PresenceSignal(PresenceState.Away), stopGrace = false)
            }
        }
        val departing = if (signal.viewing) {
            recordOrigin(key, linkedOrigin, signal)
            null
        } else {
            removeOrigin(key, linkedOrigin)
        }
        val origins = liveOrigins(key)
        if (signal.viewing || origins.isNotEmpty()) {
            val claims = origins.map { it.signal } +
                listOfNotNull(signal, departing?.signal)
            val effective = maxClaim(claims).copy(
                state = PresenceState.effective(origins.map { it.signal.state }),
            )
            val lastSent = lastSentSignal(key)
            val sameState = effective.state == lastSent?.state
            val coalesced = sameState && (
                isCoalescedViewing(key, linkedOrigin, directFast) ||
                    (cancelledHeldStop && peerHoldsActive(key))
                )
            // A remaining origin in the same state the peer
            // already holds needs no packet (one device left,
            // another still bottom/scrolled as before).
            val redundantLeave = !signal.viewing && sameState
            return when {
                coalesced || redundantLeave -> Decision.Suppress
                // One origin leaving while another remains in
                // a different state: hold the transition for
                // the flap grace instead of sending at once
                // (screen-off +2, Kristin 2026-12-22: phone
                // away sent ViewingScrolled for the remaining
                // desktop origin, then Away when it left).
                // Expiry re-decides: still viewing -> one
                // transition packet; gone -> one away.
                !signal.viewing && stopGrace && !directFast -> Decision.Hold(
                    maxClaim(listOfNotNull(signal, departing?.signal))
                        .copy(state = PresenceState.Away),
                )
                else -> Decision.Send(effective)
            }
        }
        val away = maxClaim(
            listOfNotNull(signal, departing?.signal),
        ).copy(state = PresenceState.Away)
        return awayDecision(key, away, stopGrace, directFast)
    }

    private fun awayDecision(
        key: String,
        away: PresenceSignal,
        stopGrace: Boolean,
        directFast: Boolean = false,
    ): Decision {
        if (stopGrace && !directFast) return Decision.Hold(away)
        val lastSent = lastSentSignal(key)
        val duplicate = lastSent?.state == PresenceState.Away &&
            isDuplicateStop(key, directFast) &&
            away.readUpToMs <= lastSent.readUpToMs
        return if (duplicate) Decision.Suppress else Decision.Send(away)
    }

    /** Records an accepted send; an away send ends the episode. */
    private fun recordAccepted(key: String, signal: PresenceSignal) {
        recordSent(key, signal)
        if (!signal.viewing) {
            originRecords.remove(key)
            clock.remove(originKey(key, linkedOrigin = false))
            clock.remove(originKey(key, linkedOrigin = true))
        }
    }

    // -- 1:1 ----------------------------------------------------

    /**
     * Sends one presence signal to [address]. [linkedOrigin]
     * marks a linked device's state forwarded through the hub.
     * [stopGrace] holds an away packet for the flap grace
     * (a transition to a remaining origin's state is never
     * held). Returns `true` when the radio accepted the send,
     * or it coalesced/suppressed/held as redundant.
     */
    fun sendPresence(
        address: String,
        subId: Int?,
        signal: PresenceSignal,
        linkedOrigin: Boolean = false,
        stopGrace: Boolean = false,
    ): Boolean = sendPresenceInternal(
        address,
        subId,
        signal,
        linkedOrigin,
        stopGrace,
        bootAnswer = false,
    )

    /** Boolean-shaped convenience: viewing = bottom, no claim. */
    fun sendPresence(
        address: String,
        subId: Int?,
        viewing: Boolean,
        linkedOrigin: Boolean = false,
        stopGrace: Boolean = false,
    ): Boolean = sendPresence(
        address,
        subId,
        PresenceSignal.of(viewing),
        linkedOrigin,
        stopGrace,
    )

    /**
     * A boot/status answer away packet: sent only when nobody
     * here is viewing, and never with a read claim.
     */
    fun sendBootAnswerStop(address: String, subId: Int?): Boolean =
        sendPresenceInternal(
            address,
            subId,
            PresenceSignal(PresenceState.Away),
            linkedOrigin = false,
            stopGrace = false,
            bootAnswer = true,
        )

    /** True while the peer holds Active for our 1:1 thread with [address]. */
    internal fun isPeerViewingHeld(address: String): Boolean =
        peerHoldsActive("peer:${address.canonicalPhone()}")

    /** True while any member holds Active for our viewing of group [groupIdHex]. */
    internal fun isGroupViewingHeld(
        groupIdHex: String,
        memberAddresses: List<String>,
    ): Boolean = memberAddresses.any {
        peerHoldsActive("group:$groupIdHex:${it.canonicalPhone()}")
    }

    private fun sendPresenceInternal(
        address: String,
        subId: Int?,
        signal: PresenceSignal,
        linkedOrigin: Boolean,
        stopGrace: Boolean,
        bootAnswer: Boolean,
    ): Boolean {
        // A live direct channel spends no SMS, so carrier
        // blocking must not suppress presence that can ride it.
        if (carrierBlockStore?.isSignalBlocked() == true &&
            directExtras?.get()?.isConnected(address) != true
        ) {
            return false
        }
        val directFast = directExtras?.get()?.isConnected(address) == true
        if (signal.viewing && !bootAnswer) {
            // Returning to the thread is real extras
            // activity even when the presence packet
            // itself coalesces/suppresses below and never
            // reaches route(): poke the direct manager so
            // a cleanly disconnected channel reconnects
            // without typing or manual Retry, and a live
            // channel's idle teardown resets.
            directExtras?.get()?.onExtrasActivity(address, subId)
        }
        val key = "peer:${address.canonicalPhone()}"
        var incoming = signal
        var cancelledHeldStop = false
        if (incoming.viewing) {
            val held = cancelPendingStop(key)
            cancelledHeldStop = held != null
            if (held != null) incoming = mergeClaim(incoming, held.signal)
        }
        return when (
            val decision = decide(
                key,
                incoming,
                linkedOrigin,
                stopGrace,
                bootAnswer,
                cancelledHeldStop,
                directFast,
            )
        ) {
            Decision.Suppress -> true
            is Decision.Hold -> {
                schedulePendingStop(
                    key,
                    HeldStop(decision.signal, linkedOrigin, nowMs()),
                ) { latest ->
                    sendPresenceInternal(
                        address,
                        subId,
                        latest.signal,
                        latest.linkedOrigin,
                        stopGrace = false,
                        bootAnswer = false,
                    )
                }
                true
            }
            is Decision.Send -> {
                // An immediate away supersedes a held one, but
                // keeps its (possibly newer) read claim.
                var outgoing = decision.signal
                if (!outgoing.viewing) {
                    cancelPendingStop(key)?.let { held ->
                        outgoing = mergeClaim(outgoing, held.signal)
                    }
                }
                val packet = PresencePacket.encode(outgoing)
                val route = directExtras?.get()?.route(address, packet, subId)
                val sent = when (route) {
                    com.relay.sms.direct.DirectExtrasPolicy.Route.DIRECT,
                    com.relay.sms.direct.DirectExtrasPolicy.Route.PAUSED,
                    -> true
                    else -> dataSmsSender.sendDataMessage(
                        address = address,
                        subId = subId,
                        port = E2eHandshake.E2E_DATA_SMS_PORT,
                        data = packet,
                        kind = DataSmsKind.PRESENCE,
                    )
                }
                if (sent) {
                    recordAccepted(key, outgoing)
                    if (route ==
                        com.relay.sms.direct.DirectExtrasPolicy.Route.SMS_FALLBACK
                    ) {
                        directExtras?.get()?.noteFallbackSent(address)
                    }
                }
                sent
            }
        }
    }

    // -- groups --------------------------------------------------

    private fun groupPendingKey(memberAddresses: List<String>): String =
        "group-members:" +
            memberAddresses.map { it.canonicalPhone() }.sorted().joinToString(",")

    /** Cancels a held group away packet; `true` when one was held. */
    fun cancelPendingGroupStop(memberAddresses: List<String>): Boolean =
        cancelPendingStop(groupPendingKey(memberAddresses)) != null

    /**
     * Holds a group away packet for the flap grace,
     * synchronously — the caller's ViewModel may clear before
     * an async send could schedule it. [signal] carries the
     * read claim at leave; a later hold updates it.
     */
    fun scheduleGroupPresenceStop(
        memberAddresses: List<String>,
        subId: Int?,
        signal: PresenceSignal = PresenceSignal(PresenceState.Away),
    ): Boolean = scheduleGroupStop(memberAddresses, subId, linkedOrigin = false, signal)

    /** Linked-origin twin of [scheduleGroupPresenceStop]. */
    fun scheduleLinkedGroupPresenceStop(
        memberAddresses: List<String>,
        subId: Int?,
        signal: PresenceSignal = PresenceSignal(PresenceState.Away),
    ): Boolean = scheduleGroupStop(memberAddresses, subId, linkedOrigin = true, signal)

    private fun scheduleGroupStop(
        memberAddresses: List<String>,
        subId: Int?,
        linkedOrigin: Boolean,
        signal: PresenceSignal,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        schedulePendingStop(
            groupPendingKey(memberAddresses),
            HeldStop(signal.copy(state = PresenceState.Away), linkedOrigin, nowMs()),
        ) { latest ->
            sendGroupPresenceInternal(
                memberAddresses,
                subId,
                latest.signal,
                latest.linkedOrigin,
                bootAnswer = false,
            )
        }
        return true
    }

    /**
     * Sends one group presence signal to every member (one
     * data SMS per member; the effective state is resolved
     * per member, like 1:1). Returns `true` when at least one
     * member's send was accepted or suppressed as redundant.
     */
    suspend fun sendGroupPresence(
        memberAddresses: List<String>,
        subId: Int?,
        signal: PresenceSignal,
        linkedOrigin: Boolean = false,
    ): Boolean = sendGroupPresenceInternal(
        memberAddresses,
        subId,
        signal,
        linkedOrigin,
        bootAnswer = false,
    )

    /** Boolean-shaped convenience: viewing = bottom, no claim. */
    suspend fun sendGroupPresence(
        memberAddresses: List<String>,
        subId: Int?,
        viewing: Boolean,
        linkedOrigin: Boolean = false,
    ): Boolean = sendGroupPresence(
        memberAddresses,
        subId,
        PresenceSignal.of(viewing),
        linkedOrigin,
    )

    /** Group twin of [sendBootAnswerStop]. */
    suspend fun sendGroupBootAnswerStop(
        memberAddresses: List<String>,
        subId: Int?,
    ): Boolean = sendGroupPresenceInternal(
        memberAddresses,
        subId,
        PresenceSignal(PresenceState.Away),
        linkedOrigin = false,
        bootAnswer = true,
    )

    private suspend fun sendGroupPresenceInternal(
        memberAddresses: List<String>,
        subId: Int?,
        signal: PresenceSignal,
        linkedOrigin: Boolean,
        bootAnswer: Boolean,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        var incoming = signal
        var cancelledHeldStop = false
        if (incoming.viewing) {
            val held = cancelPendingStop(groupPendingKey(memberAddresses))
            cancelledHeldStop = held != null
            if (held != null) incoming = mergeClaim(incoming, held.signal)
        } else if (!bootAnswer) {
            // An immediate group away supersedes a held one,
            // keeping its read claim.
            cancelPendingStop(groupPendingKey(memberAddresses))?.let { held ->
                incoming = mergeClaim(incoming, held.signal)
            }
        }
        val full = runCatching { groupSessions.resolveMemberList(memberAddresses) }
            .getOrNull() ?: return false
        val groupIdHex = E2eGroupWireFormat.deriveGroupIdHex(full)
        if (incoming.viewing && !bootAnswer) {
            // Group thread open (Kristin 2027-01-01): poke
            // each member's bounded direct attempt path —
            // already-open channels reset idle, clean
            // disconnects start one coalesced attempt under
            // the existing churn/cooldown/caps (setup SMS
            // per pair, named in Details). Never a send-time
            // connection.
            memberAddresses.forEach { address ->
                directExtras?.get()?.onExtrasActivity(address, subId)
            }
        }
        var anySent = false
        for (address in memberAddresses) {
            val sent = sendGroupData(
                address,
                subId,
                incoming,
                groupIdHex,
                linkedOrigin,
                cancelledHeldStop,
                bootAnswer,
            )
            if (sent) anySent = true
        }
        return anySent
    }

    /** One member's group presence data SMS; `true` when accepted/suppressed. */
    private fun sendGroupData(
        address: String,
        subId: Int?,
        signal: PresenceSignal,
        groupIdHex: String,
        linkedOrigin: Boolean,
        cancelledHeldStop: Boolean,
        bootAnswer: Boolean,
    ): Boolean {
        // A live direct channel spends no SMS, so carrier
        // blocking must not suppress presence that can ride it.
        if (carrierBlockStore?.isSignalBlocked() == true &&
            directExtras?.get()?.isConnected(address) != true
        ) {
            return false
        }
        val key = "group:$groupIdHex:${address.canonicalPhone()}"
        return when (
            val decision = decide(
                key,
                signal,
                linkedOrigin,
                stopGrace = false,
                bootAnswer,
                cancelledHeldStop,
            )
        ) {
            Decision.Suppress -> true
            is Decision.Hold -> true // groups hold outside, never here
            is Decision.Send -> {
                val packet = runCatching {
                    GroupPresencePacket.encode(groupIdHex, decision.signal)
                }.getOrNull() ?: return false
                // Partial direct: a connected member gets
                // presence over their channel; PAUSED keeps
                // the existing SMS-fallback-extras policy.
                when (directExtras?.get()?.route(address, packet, subId)) {
                    com.relay.sms.direct.DirectExtrasPolicy.Route.DIRECT,
                    com.relay.sms.direct.DirectExtrasPolicy.Route.PAUSED,
                    -> {
                        recordAccepted(key, decision.signal)
                        return true
                    }
                    else -> Unit
                }
                val sent = dataSmsSender.sendDataMessage(
                    address = address,
                    subId = subId,
                    port = E2eHandshake.E2E_DATA_SMS_PORT,
                    data = packet,
                    kind = DataSmsKind.PRESENCE,
                )
                if (sent) {
                    recordAccepted(key, decision.signal)
                    directExtras?.get()?.noteFallbackSent(address)
                }
                sent
            }
        }
    }
}
