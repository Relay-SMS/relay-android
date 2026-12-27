/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 68 — read receipts (Relay-to-Relay, data SMS): the
 * send side. One 14-byte packet ([ReadReceiptPacket.encode])
 * as a data SMS on the handshake port, via the same sender the
 * probes use — invisible, never stored, no new permission.
 * The send is synchronous and returns the radio's verdict,
 * like a probe send: the caller (the thread ViewModel) owns
 * the gating (its own toggle, 1:1, live E2E session) and the
 * dedup (one receipt per "read up to" watermark), and decides
 * when to call.
 *
 * 1:1 only, and only to a peer with a live E2E session (the
 * caller checks [E2ePeerState.ENCRYPTED]): a read receipt is a
 * Relay-to-Relay signal, and a peer without a session has not
 * proven to run Relay yet — a receipt frame to a non-Relay
 * phone would be silently dropped by its OS, but there is no
 * reason to spend the segment finding that out. The toggle
 * gates the send in the caller, next to the session check.
 *
 * Round 69 — groups: [sendGroupReadReceipt] sends the group
 * frame ([GroupReadReceiptPacket.encode], 30 bytes — the group
 * id plus the timestamp) to every member of the group, so the
 * receivers know WHICH group and WHO read (the sender is the
 * data-SMS origin address). Same gate as 1:1, on the group
 * being encrypted ([GroupEncryptionState.Encrypted]) — the
 * caller checks. The group id needs the full member list
 * (thread + ourselves), which is a suspend lookup
 * ([E2eGroupSessionManager.resolveMemberList]), so the group
 * send is suspend while the 1:1 send stays synchronous — the
 * same split as the typing sender ([TypingIndicatorSender
 * .sendGroupTyping]). One data SMS per member per receipt.
 */
@Singleton
class ReadReceiptSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
    private val groupSessions: E2eGroupSessionManager,
    // Carrier blocking (2026-12-11): no automatic signal into
    // a carrier block. Nullable with a null default so
    // hand-constructed tests keep compiling; Hilt provides
    // the real store.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
    // Persisted automatic-signal clocks (2026-12-17): the
    // duplicate-receipt dedupe must survive a process
    // restart, or the first thread entry after an unlock
    // re-sends a receipt the peer already holds. Nullable
    // for hand-built tests (in-memory clock).
    signalClock: AutomaticSignalClock? = null,
    // Direct extras (WebRTC 1:1): read receipts prefer the
    // data channel and pause instead of SMS when the peer is
    // direct-capable, direct is down, and SMS fallback extras
    // are off. Lazy + nullable for hand-constructed tests.
    private val directExtras:
    dagger.Lazy<com.relay.sms.direct.DirectExtrasManager>? = null,
) {

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    /**
     * Clock seam for the dedupe window's tests. A var, not a
     * constructor parameter: Hilt cannot bind `() -> Long`
     * (same shape as [PresenceSender.nowMs]).
     */
    internal var nowMs: () -> Long = System::currentTimeMillis

    // Duplicate-receipt dedupe (2026-12-15 SMS-cap audit): the
    // ViewModel watermark resets with every fresh thread
    // ViewModel, so reopening a thread re-sent the same receipt
    // (one data SMS per member in a group) every time, and the
    // phone + desktop + tablet could each send it. This sender
    // is the one path every caller shares (thread, hub sync,
    // boot answer), so the last accepted watermark per
    // (signal, address) lives here — persisted in [clock]
    // since 2026-12-17 ("read-receipt:<key>", stamp =
    // watermark), so a restart does not re-arm it: a repeat
    // at or below it is answered `true` without spending a
    // segment, forever (2026-12-18: the old 10-minute window
    // let re-opening a thread later re-send the same receipt
    // — enter VIEWING + receipt + leave STOP, 3 segments for
    // already-read mail). A genuinely newer watermark always
    // goes out at once. The one re-send that remains is the
    // boot answer, where the peer explicitly asked after a
    // restart: it passes `force`, never the thread paths.

    /** True when [readUpToMs] was already receipted to [key]. */
    private fun isDuplicate(key: String, readUpToMs: Long): Boolean {
        val previous = clock.get("read-receipt:$key") ?: return false
        return readUpToMs <= previous.stamp
    }

    /** Records an accepted receipt for [key]. */
    private fun recordSent(key: String, readUpToMs: Long) {
        val previous = clock.get("read-receipt:$key")
        if (previous == null || readUpToMs >= previous.stamp) {
            clock.put(
                "read-receipt:$key",
                AutomaticSignalClock.Entry(nowMs(), stamp = readUpToMs),
            )
        }
    }

    /**
     * Sends one read receipt to [address] — "everything dated
     * at or before [readUpToMs] has been read" — from the
     * subscription [subId] (`null` = the system default).
     * Returns `true` when the radio accepted the send.
     */
    fun sendReadReceipt(
        address: String,
        subId: Int?,
        readUpToMs: Long,
        force: Boolean = false,
        e2eMessageId: String? = null,
    ): Boolean {
        val key = "peer:${address.canonicalPhone()}"
        // An ID receipt dedupes on the message, not the
        // watermark: a legacy watermark receipt for the same
        // message may already have gone out and failed to mark
        // anything (carrier-second vs exact-millis mismatch),
        // and the permanent watermark dedupe must not suppress
        // the ID form that actually lands.
        val idKey = e2eMessageId?.let { "$key:id:$it" }
        if (!force && idKey != null && clock.get("read-receipt:$idKey") != null) return true
        if (!force && idKey == null && isDuplicate(key, readUpToMs)) return true
        val sent = sendData(address, subId, ReadReceiptPacket.encode(readUpToMs, e2eMessageId))
        if (sent) {
            recordSent(key, readUpToMs)
            if (idKey != null) recordSent(idKey, readUpToMs)
        }
        return sent
    }

    /**
     * Round 69 — sends one group read receipt to every member
     * of the group ([memberAddresses] = the thread's addresses,
     * the other members — never ourselves). The group id is
     * derived from the full member list, so this suspends on
     * the session manager's lookup. Returns `true` when at
     * least one member's send was accepted; `false` when the
     * member list (and so the group id) could not be resolved,
     * or every send failed. Best-effort per member: one
     * member's failure never blocks the rest.
     */
    suspend fun sendGroupReadReceipt(
        memberAddresses: List<String>,
        subId: Int?,
        readUpToMs: Long,
        force: Boolean = false,
        e2eMessageId: String? = null,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        val full = runCatching { groupSessions.resolveMemberList(memberAddresses) }.getOrNull()
            ?: return false
        val packet = runCatching {
            GroupReadReceiptPacket.encode(E2eGroupWireFormat.deriveGroupIdHex(full), readUpToMs, e2eMessageId)
        }.getOrNull() ?: return false
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(full)
        var anySent = false
        for (address in memberAddresses) {
            val key = "group:$groupId:${address.canonicalPhone()}"
            val idKey = e2eMessageId?.let { "$key:id:$it" }
            val duplicate = if (idKey != null) {
                clock.get("read-receipt:$idKey") != null
            } else {
                isDuplicate(key, readUpToMs)
            }
            if (!force && duplicate) {
                anySent = true
            } else if (sendData(address, subId, packet)) {
                recordSent(key, readUpToMs)
                if (idKey != null) recordSent(idKey, readUpToMs)
                anySent = true
            }
        }
        return anySent
    }

    /** One data SMS on the handshake port, under the read-receipt kind; `true` when accepted. */
    private fun sendData(address: String, subId: Int?, data: ByteArray): Boolean {
        // 1:1 receipts only (group packet type differs):
        // direct/paused never touches the carrier. A paused
        // receipt is recorded as sent by the caller and the
        // direct manager resyncs the latest claim on connect.
        if (com.relay.sms.direct.DirectExtrasPolicy.isDirectPacket(data)) {
            when (directExtras?.get()?.route(address, data, subId ?: -1)) {
                com.relay.sms.direct.DirectExtrasPolicy.Route.DIRECT,
                com.relay.sms.direct.DirectExtrasPolicy.Route.PAUSED,
                -> return true
                else -> Unit
            }
        }
        if (carrierBlockStore?.isSignalBlocked() == true) return false
        val sent = dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = data,
            kind = DataSmsKind.READ_RECEIPT,
        )
        if (sent &&
            com.relay.sms.direct.DirectExtrasPolicy.isDirectPacket(data)
        ) {
            directExtras?.get()?.noteFallbackSent(address)
        }
        return sent
    }
}
