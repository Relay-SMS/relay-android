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

    private fun cancelPendingStop(key: String) {
        pendingStops.remove(key)?.cancel()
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
    }

    /**
     * Sends one presence packet to [address] (VIEWING when
     * [viewing] is true, STOP when false), from the subscription
     * [subId] (`null` = the system default). [linkedOrigin]
     * marks a linked device's viewing forwarded through the
     * hub: its VIEWING coalesces over the longer linked
     * window (see [isCoalescedViewing]), so devices viewing
     * together collapse into one stream. A STOP always sends
     * and clears, whatever the origin. Returns `true` when
     * the radio accepted the send (or the VIEWING coalesced
     * into one the peer already holds).
     */
    fun sendPresence(
        address: String,
        subId: Int?,
        viewing: Boolean,
        linkedOrigin: Boolean = false,
        stopGrace: Boolean = false,
    ): Boolean {
        if (carrierBlockStore?.isSignalBlocked() == true) return false
        val key = "peer:${address.canonicalPhone()}"
        if (viewing) cancelPendingStop(key)
        val coalesced = if (viewing) {
            isCoalescedViewing(key, linkedOrigin)
        } else {
            isDuplicateStop(key)
        }
        if (coalesced) return true
        if (!viewing && stopGrace) {
            schedulePendingStop(key) {
                sendPresence(address, subId, viewing = false, linkedOrigin = linkedOrigin)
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

    /** Cancels a held group STOP (quick return to the group). */
    fun cancelPendingGroupStop(memberAddresses: List<String>) {
        cancelPendingStop(groupPendingKey(memberAddresses))
    }

    /**
     * Holds a group STOP for the flap grace in this singleton,
     * synchronously — the caller's ViewModel may clear before
     * an async send could even schedule it.
     */
    fun scheduleGroupPresenceStop(memberAddresses: List<String>, subId: Int?): Boolean {
        if (memberAddresses.isEmpty()) return false
        schedulePendingStop(groupPendingKey(memberAddresses)) {
            sendGroupPresence(memberAddresses, subId, viewing = false)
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
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        if (viewing) cancelPendingGroupStop(memberAddresses)
        val full = runCatching { groupSessions.resolveMemberList(memberAddresses) }.getOrNull()
            ?: return false
        val groupIdHex = E2eGroupWireFormat.deriveGroupIdHex(full)
        val packet = runCatching {
            GroupPresencePacket.encode(groupIdHex, viewing)
        }.getOrNull() ?: return false
        var anySent = false
        for (address in memberAddresses) {
            if (sendGroupData(address, subId, packet, viewing, groupIdHex, linkedOrigin)) {
                anySent = true
            }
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
    ): Boolean {
        if (carrierBlockStore?.isSignalBlocked() == true) return false
        val key = "group:$groupIdHex:${address.canonicalPhone()}"
        if (viewing && isCoalescedViewing(key, linkedOrigin)) return true
        if (!viewing && isDuplicateStop(key)) return true
        if (!viewing) clearViewing(key)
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
