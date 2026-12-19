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
 * Round 67 — last active / presence (Relay-to-Relay, data SMS):
 * the send side. One 7-byte packet ([PresencePacket.encode]) as
 * a data SMS on the handshake port, via the same sender the
 * probes use — invisible, never stored, no new permission. The
 * send is synchronous and returns the radio's verdict, like a
 * probe send: the caller (the thread ViewModel) owns the
 * throttling ([PresencePolicy]) and decides when to call.
 *
 * 1:1 only, and only to a peer with a live E2E session (the
 * caller checks [E2ePeerState.ENCRYPTED]): presence is a
 * Relay-to-Relay signal, and a peer without a session has not
 * proven to run Relay yet — a presence frame to a non-Relay phone
 * would be silently dropped by its OS, but there is no reason
 * to spend the segment finding that out. The toggle gates the
 * send in the caller, next to the session check.
 *
 * Round 72 — groups: [sendGroupPresence] sends the group frame
 * ([GroupPresencePacket], 23 bytes — the group id plus the
 * state byte) to every member of the group, so the receivers
 * know WHICH group and WHO is viewing (the sender is the
 * data-SMS origin address). Same gate as 1:1, on the group
 * being encrypted ([GroupEncryptionState.Encrypted]) — the
 * caller checks. The group id needs the full member list
 * (thread + ourselves), which is a suspend lookup
 * ([E2eGroupSessionManager.resolveMemberList]), so the group
 * send is suspend while the 1:1 send stays synchronous. One
 * data SMS per member per event — a VIEWING plus its 20 s
 * heartbeats in a group of N costs at most 3 × (N − 1) segments
 * a minute (same budget shape as group typing, per member).
 */
@Singleton
class PresenceSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
    private val groupSessions: E2eGroupSessionManager,
    // Carrier blocking (2026-12-11): no presence heartbeat into
    // a carrier block — a VIEWING every 20 s is exactly the
    // automatic traffic that deepens it. Nullable with a null
    // default so hand-constructed tests keep compiling; Hilt
    // provides the real store.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
    // Persisted automatic-signal clocks (2026-12-17): the
    // VIEWING coalesce must survive a process restart, or
    // the first thread entry after an unlock re-sends a
    // VIEWING the peer already holds. Nullable for
    // hand-built tests (in-memory clock).
    signalClock: AutomaticSignalClock? = null,
) {

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    /**
     * Clock seam for the coalescing gate's tests. A var, not a
     * constructor parameter: Hilt cannot bind `() -> Long`
     * (CI MissingBinding, 2026-12-12).
     */
    internal var nowMs: () -> Long = System::currentTimeMillis

    // Flap-grace STOPs held by this singleton (2026-12-18):
    // the grace used to live in ThreadViewModel, but leaving a
    // thread pops it and onCleared sent STOP at once, so a
    // quick re-enter paid STOP + VIEWING. Held here, the STOP
    // survives navigation; a VIEWING inside the grace cancels
    // it and coalesces into the signal the peer already holds.
    internal var stopGraceMs: Long = PresencePolicy.STOP_GRACE_MS
    private val pendingStopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingStops = java.util.concurrent.ConcurrentHashMap<String, Job>()

    private fun schedulePendingStop(key: String, action: suspend () -> Unit) {
        pendingStops.computeIfAbsent(key) {
            pendingStopScope.launch {
                delay(stopGraceMs)
                pendingStops.remove(key)
                action()
            }
        }
    }

    /** Cancels a held STOP; `true` when one was actually held. */
    private fun cancelPendingStop(key: String): Boolean {
        val held = pendingStops.remove(key) ?: return false
        held.cancel()
        return true
    }

    // VIEWING coalescing (2026-12-12): last accepted VIEWING per
    // signal key (1:1 peer, or group + member — a group VIEWING
    // must never coalesce away the 1:1 signal to the same
    // person, or the reverse), persisted in [clock] since
    // 2026-12-17 ("presence-viewing:<key>"). Thread open/close
    // flapping across screens (each with its own ViewModel)
    // previously emitted a VIEWING per flap; the peer already
    // holds the signal inside
    // [PresencePolicy.VIEWING_COALESCE_MS], so a repeat is
    // dropped here, at the one sender every path shares. A
    // STOP clears the entry, so leaving and genuinely
    // returning re-sends at once. Only a send the radio
    // accepted is recorded (2026-12-15): recording before the
    // send let one refused/dropped packet coalesce away its
    // own retries.

    /**
     * True when this VIEWING is a coalesced duplicate. A
     * linked device's VIEWING ([linkedOrigin]) coalesces over
     * the longer [PresencePolicy.LINKED_VIEWING_COALESCE_MS]:
     * phone + desktop + tablet viewing the same thread must
     * not each pay a segment per heartbeat (2026-12-16).
     */
    private fun isCoalescedViewing(key: String, linkedOrigin: Boolean): Boolean {
        val windowMs = if (linkedOrigin) {
            PresencePolicy.LINKED_VIEWING_COALESCE_MS
        } else {
            PresencePolicy.VIEWING_COALESCE_MS
        }
        val last = clock.get("presence-viewing:$key")?.atMs ?: return false
        return nowMs() - last < windowMs
    }

    /** Records an accepted VIEWING for [key] (see the coalescing note above). */
    private fun recordViewing(key: String) {
        clock.put(
            "presence-viewing:$key",
            AutomaticSignalClock.Entry(nowMs()),
        )
        clock.remove("presence-stop:$key")
    }

    private fun isDuplicateStop(key: String): Boolean {
        val last = clock.get("presence-stop:$key")?.atMs ?: return false
        return nowMs() - last < PresencePolicy.STOP_GRACE_MS
    }

    private fun recordStop(key: String) {
        clock.put(
            "presence-stop:$key",
            AutomaticSignalClock.Entry(nowMs()),
        )
    }

    /** Explicit Carrier-safe-off override for signals only. */
    fun allowSignalsAfterExplicitOverride() {
        carrierBlockStore?.allowSignalsAfterExplicitOverride()
    }

    /** A STOP ends the episode: the next VIEWING is never coalesced. */
    private fun clearViewing(key: String) {
        clock.remove("presence-viewing:$key")
        clock.remove(originKey(key, linkedOrigin = false))
        clock.remove(originKey(key, linkedOrigin = true))
    }

    // Origin-aware episodes (2026-12-18, Kristin's exit/re-enter
    // counts: 84/44 -> 86/46 -> 47 -> 48, presence packets
    // seconds apart in the log): phone and linked devices view
    // the same thread through this one sender, but a STOP from
    // either origin used to send unconditionally and clear the
    // coalesce — desktop idle/suspend STOP while the phone sat
    // in the thread cost a segment, killed the peer's Active,
    // and the next VIEWING paid again. Each origin's viewing is
    // now recorded separately (even when its packet coalesced:
    // the device IS viewing), and a STOP is suppressed while
    // the OTHER origin still views inside the receiver's
    // active window. A boot-answer STOP is suppressed while
    // ANY origin views: answering "not viewing" for a thread
    // on screen is both a wasted segment and a false last-seen.
    private fun originKey(key: String, linkedOrigin: Boolean): String =
        if (linkedOrigin) "presence-viewing-linked:$key" else "presence-viewing-phone:$key"

    private fun recordOriginViewing(key: String, linkedOrigin: Boolean) {
        clock.put(originKey(key, linkedOrigin), AutomaticSignalClock.Entry(nowMs()))
    }

    private fun originViewingAt(key: String, linkedOrigin: Boolean): Long? =
        clock.get(originKey(key, linkedOrigin))?.atMs

    /** True when [linkedOrigin]'s counterpart viewed inside the active window. */
    private fun otherOriginViewing(key: String, linkedOrigin: Boolean): Boolean {
        val at = originViewingAt(key, !linkedOrigin) ?: return false
        return nowMs() - at < PresencePolicy.ACTIVE_WINDOW_MS
    }

    /** True when the peer still holds Active from our last accepted VIEWING. */
    private fun peerHoldsActive(key: String): Boolean {
        val last = clock.get("presence-viewing:$key")?.atMs ?: return false
        return nowMs() - last < PresencePolicy.ACTIVE_WINDOW_MS
    }

    /**
     * True when a STOP held since [heldSinceMs] was superseded
     * by a re-enter VIEWING (either origin) after it was held —
     * the cancel normally removes the job, this covers the job
     * already firing when the return landed.
     */
    private fun heldStopSuperseded(key: String, heldSinceMs: Long): Boolean {
        val phoneAt = originViewingAt(key, linkedOrigin = false) ?: 0L
        val linkedAt = originViewingAt(key, linkedOrigin = true) ?: 0L
        return maxOf(phoneAt, linkedAt) > heldSinceMs
    }

    /**
     * Sends one presence packet to [address] (VIEWING when
     * [viewing] is true, STOP when false), from the subscription
     * [subId] (`null` = the system default). [linkedOrigin]
     * marks a linked device's viewing forwarded through the
     * hub: its VIEWING coalesces over the longer linked
     * window (see [isCoalescedViewing]), so devices viewing
     * together collapse into one stream. A STOP is suppressed
     * while the other origin still views (see the origin note
     * above). Returns `true` when the radio accepted the send
     * (or the VIEWING coalesced into one the peer already
     * holds, or the STOP was suppressed as redundant).
     */
    fun sendPresence(
        address: String,
        subId: Int?,
        viewing: Boolean,
        linkedOrigin: Boolean = false,
        stopGrace: Boolean = false,
    ): Boolean = sendPresenceInternal(
        address,
        subId,
        viewing,
        linkedOrigin,
        stopGrace,
        bootAnswer = false,
        heldSinceMs = null,
    )

    /**
     * A boot/status answer STOP ([BootStatusResponder]): sent
     * only when nobody here is viewing the thread — while a
     * VIEWING is live on phone or a linked device the answer
     * would spend a segment telling the peer the opposite of
     * the truth, and clear the coalesce so the next VIEWING
     * pays again.
     */
    fun sendBootAnswerStop(address: String, subId: Int?): Boolean =
        sendPresenceInternal(
            address,
            subId,
            viewing = false,
            linkedOrigin = false,
            stopGrace = false,
            bootAnswer = true,
            heldSinceMs = null,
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

    /**
     * True when this STOP must not go out: superseded by a
     * re-enter, a boot answer while viewing is live, the other
     * origin still viewing, or a duplicate inside the grace.
     */
    private fun stopSuppressed(
        key: String,
        linkedOrigin: Boolean,
        bootAnswer: Boolean,
        heldSinceMs: Long?,
    ): Boolean {
        val superseded = heldSinceMs != null && heldStopSuperseded(key, heldSinceMs)
        val bootWhileViewing = bootAnswer && peerHoldsActive(key)
        val otherViewing = otherOriginViewing(key, linkedOrigin)
        if (otherViewing) clock.remove(originKey(key, linkedOrigin))
        return superseded || bootWhileViewing || otherViewing || isDuplicateStop(key)
    }

    /** True when this VIEWING coalesces into a signal the peer already holds. */
    private fun viewingCoalesced(
        key: String,
        linkedOrigin: Boolean,
        cancelledHeldStop: Boolean,
    ): Boolean {
        // Flap return: the held STOP never went out, so the peer
        // still holds Active inside its window even when the
        // 5-minute coalesce expired during a long idle stare —
        // re-enter is +0, not a fresh VIEWING. Past the active
        // window the peer aged to last-seen and the VIEWING
        // legitimately restores Active.
        val flapReturn = cancelledHeldStop && peerHoldsActive(key)
        return isCoalescedViewing(key, linkedOrigin) || flapReturn
    }

    private fun sendPresenceInternal(
        address: String,
        subId: Int?,
        viewing: Boolean,
        linkedOrigin: Boolean,
        stopGrace: Boolean,
        bootAnswer: Boolean,
        heldSinceMs: Long?,
    ): Boolean {
        if (carrierBlockStore?.isSignalBlocked() == true) return false
        val key = "peer:${address.canonicalPhone()}"
        val cancelledHeldStop = viewing && cancelPendingStop(key)
        if (viewing) recordOriginViewing(key, linkedOrigin)
        val coalescedOrSuppressed = if (viewing) {
            viewingCoalesced(key, linkedOrigin, cancelledHeldStop)
        } else {
            stopSuppressed(key, linkedOrigin, bootAnswer, heldSinceMs)
        }
        if (coalescedOrSuppressed) return true
        if (!viewing && stopGrace) {
            val heldSince = nowMs()
            schedulePendingStop(key) {
                sendPresenceInternal(
                    address,
                    subId,
                    viewing = false,
                    linkedOrigin,
                    stopGrace = false,
                    bootAnswer = false,
                    heldSinceMs = heldSince,
                )
            }
            return true
        }
        if (!viewing) {
            cancelPendingStop(key)
            clearViewing(key)
        }
        val sent = dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = PresencePacket.encode(viewing),
            kind = DataSmsKind.PRESENCE,
        )
        if (viewing && sent) recordViewing(key)
        if (!viewing && sent) recordStop(key)
        return sent
    }

    private fun groupPendingKey(memberAddresses: List<String>): String =
        "group-members:" + memberAddresses.map { it.canonicalPhone() }.sorted().joinToString(",")

    /** Cancels a held group STOP; `true` when one was held. */
    fun cancelPendingGroupStop(memberAddresses: List<String>): Boolean =
        cancelPendingStop(groupPendingKey(memberAddresses))

    /**
     * Holds a group STOP for the flap grace in this singleton,
     * synchronously — the caller's ViewModel may clear before
     * an async send could even schedule it.
     */
    fun scheduleGroupPresenceStop(memberAddresses: List<String>, subId: Int?): Boolean =
        scheduleGroupStop(memberAddresses, subId, linkedOrigin = false)

    /** Linked-origin twin of [scheduleGroupPresenceStop] (desktop/tablet leave). */
    fun scheduleLinkedGroupPresenceStop(memberAddresses: List<String>, subId: Int?): Boolean =
        scheduleGroupStop(memberAddresses, subId, linkedOrigin = true)

    private fun scheduleGroupStop(
        memberAddresses: List<String>,
        subId: Int?,
        linkedOrigin: Boolean,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        val heldSince = nowMs()
        schedulePendingStop(groupPendingKey(memberAddresses)) {
            sendGroupPresenceInternal(
                memberAddresses,
                subId,
                viewing = false,
                linkedOrigin,
                bootAnswer = false,
                heldSinceMs = heldSince,
            )
        }
        return true
    }

    /**
     * Round 72 — sends one group presence packet to every
     * member of the group ([memberAddresses] = the thread's
     * addresses, the other members — never ourselves). The
     * group id is derived from the full member list, so this
     * suspends on the session manager's lookup. Returns `true`
     * when at least one member's send was accepted; `false`
     * when the member list (and so the group id) could not be
     * resolved, or every send failed. Best-effort per member:
     * one member's failure never blocks the rest. The mirror
     * of [TypingIndicatorSender.sendGroupTyping].
     */
    suspend fun sendGroupPresence(
        memberAddresses: List<String>,
        subId: Int?,
        viewing: Boolean,
        linkedOrigin: Boolean = false,
    ): Boolean = sendGroupPresenceInternal(
        memberAddresses,
        subId,
        viewing,
        linkedOrigin,
        bootAnswer = false,
        heldSinceMs = null,
    )

    /** Group twin of [sendBootAnswerStop]. */
    suspend fun sendGroupBootAnswerStop(
        memberAddresses: List<String>,
        subId: Int?,
    ): Boolean = sendGroupPresenceInternal(
        memberAddresses,
        subId,
        viewing = false,
        linkedOrigin = false,
        bootAnswer = true,
        heldSinceMs = null,
    )

    private suspend fun sendGroupPresenceInternal(
        memberAddresses: List<String>,
        subId: Int?,
        viewing: Boolean,
        linkedOrigin: Boolean,
        bootAnswer: Boolean,
        heldSinceMs: Long?,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        val cancelledHeldStop = viewing && cancelPendingGroupStop(memberAddresses)
        val full = runCatching { groupSessions.resolveMemberList(memberAddresses) }.getOrNull()
            ?: return false
        val groupIdHex = E2eGroupWireFormat.deriveGroupIdHex(full)
        val packet = runCatching {
            GroupPresencePacket.encode(groupIdHex, viewing)
        }.getOrNull() ?: return false
        var anySent = false
        for (address in memberAddresses) {
            val sent = sendGroupData(
                address, subId, packet, viewing, groupIdHex, linkedOrigin,
                cancelledHeldStop, bootAnswer, heldSinceMs,
            )
            if (sent) anySent = true
        }
        return anySent
    }

    /** One group presence data SMS on the handshake port; `true` when accepted. */
    private fun sendGroupData(
        address: String,
        subId: Int?,
        data: ByteArray,
        viewing: Boolean,
        groupIdHex: String,
        linkedOrigin: Boolean,
        cancelledHeldStop: Boolean,
        bootAnswer: Boolean,
        heldSinceMs: Long?,
    ): Boolean {
        if (carrierBlockStore?.isSignalBlocked() == true) return false
        val key = "group:$groupIdHex:${address.canonicalPhone()}"
        if (viewing) {
            recordOriginViewing(key, linkedOrigin)
            if (viewingCoalesced(key, linkedOrigin, cancelledHeldStop)) return true
        } else {
            if (stopSuppressed(key, linkedOrigin, bootAnswer, heldSinceMs)) return true
            clearViewing(key)
        }
        val sent = dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = data,
            kind = DataSmsKind.PRESENCE,
        )
        if (viewing && sent) recordViewing(key)
        if (!viewing && sent) recordStop(key)
        return sent
    }
}
