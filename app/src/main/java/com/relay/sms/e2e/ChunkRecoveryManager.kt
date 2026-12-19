/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Receiver-side stall detection for chunked transfers: when an
 * incoming HD/sticker transfer sits incomplete with no new chunk
 * for [STALL_MS], ask the sender to re-send the missing parts
 * (payload type `0x0C` CHUNK_REQUEST, see
 * [E2eChunkRequestMessage]) instead of leaving the receiving
 * card stuck at 95% forever.
 *
 * Triggered automatically, never by a tap: the receiving card
 * re-checks periodically while it is on screen (see
 * [com.relay.sms.stickers.StickerPackBubble]) and a background
 * scan ([ChunkRecoveryScanner]) re-checks every five minutes
 * while an incomplete transfer exists, reporting stalled
 * transfers whose thread is not open. The five minutes is the
 * scan cadence only — the stall and backoff gates below still
 * govern how often a request actually goes out. All gates must
 * pass:
 *
 * - hub mode asks directly; a linked (client-mode) device has
 *   no pairwise session or radio of its own, so it writes back
 *   to the hub, which recomputes the transfer and re-gates;
 * - the transfer is incomplete — chunks missing, or present
 *   chunks whose media keys never arrived ([keyMissingFileIds],
 *   supplied by the caller: present-but-keyless counts as
 *   missing-key, never as a missing index, because its bytes
 *   DID arrive);
 * - no progress for [STALL_MS] (the caller supplies the last
 *   chunk's arrival time);
 * - the thread is encrypted and the peer is ENCRYPTED — a plain
 *   transfer has no pairwise session to ask over;
 * - the peer declared chunk-recovery capability (handshake
 *   flags bit 3). An older build never declares it, and the
 *   new payload type would turn into an undecryptable
 *   placeholder there, so it is never sent one.
 *
 * Backoff per transfer, persisted ([AutomaticSignalClock]): the first request goes out
 * as soon as the stall is seen, then the gaps grow
 * 3 → 10 → 30 → 60 minutes and stay hourly, capped at
 * [MAX_REQUESTS] requests per transfer. New progress (more
 * chunks present than at the last request) resets the clock —
 * the transfer is moving again, and a later stall starts the
 * schedule fresh. A completed transfer clears its clock. A
 * restart used to re-arm the clock (persisted since
 * 2026-12-17, so it no longer does); one extra request was
 * harmless (the responder rate-limits its re-sends too).
 *
 * When keys are owed, the chunk request carries the key flag
 * AND each keyless file id is also asked for through the
 * existing media-key request ([E2eMediaKeyRequester], its own
 * one-per-hour limit): the chunk request names the transfer,
 * the media-key request names the exact file id the responder
 * retained the key under.
 *
 * Best-effort and never throws: a recovery trigger must not
 * crash the thread render.
 */
@Singleton
class ChunkRecoveryManager @Inject constructor(
    private val peers: E2ePeerRepository,
    private val sendManager: E2eSendManager,
    private val mediaKeyRequester: E2eMediaKeyRequester,
    private val settings: AppSettingsSource,
    // HD-send recovery write-back sender for client mode, or null
    // in tests. Lazy: the sender graph must not cycle back here.
    private val clientActionSender:
    dagger.Lazy<com.relay.sms.sync.client.ClientActionSender>? = null,
    // Cancelled-transfer tombstones: a cancelled transfer is
    // never asked for again, and sendChunkCancel notifies the
    // peer. Null in tests that do not exercise cancel.
    private val cancelStore: HdTransferCancelStore? = null,
    // Carrier blocking / user-blocked (2026-12-11): never ask
    // a blocked sender for missing chunks — the ask is
    // automatic traffic, and the answer is a chunk burst.
    // Nullable for hand-built tests; Hilt provides both.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
    private val blockedRepo:
    com.relay.sms.domain.repository.BlockedNumberRepository? = null,
    // Persisted automatic-signal clocks (2026-12-17 unlock
    // +8): the request backoff must survive a process
    // restart, or every unlock re-asks for missing chunks.
    // Nullable for hand-built tests (in-memory clock).
    signalClock: AutomaticSignalClock? = null,
) {

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    // (canonical sender, transfer id, kind, ext) → persisted
    // clock entry ("chunk-req:<sender>:<tid>:<kind>:<ext>",
    // count = requests, stamp = present count). Claiming a
    // slot is synchronized on [claimLock]: renders can race
    // on several threads, and a claim must be atomic or one
    // stall would fire duplicate requests.
    private val claimLock = Any()

    private fun clockKeyOf(parts: List<String>): String =
        "chunk-req:" + parts.joinToString(":")

    /**
     * Reports one incoming transfer's state (from its receiving
     * card or the background scan) and sends a missing-chunk
     * request when it is stalled and every gate passes (see the
     * class KDoc).
     * [kind]/[ext] are the wire tags
     * ([E2eChunkRequestMessage.KIND_MEDIA] /
     * [E2eChunkRequestMessage.KIND_STICKER] and the chunk wire
     * name's extension); [presentIndices] are the 1-based
     * indices already here; [lastChunkAtMs] is the newest
     * chunk's arrival time. Returns true when a chunk request
     * went out on this call.
     */
    @Suppress("LongParameterList")
    suspend fun onTransferRendered(
        sender: String,
        tid: String,
        kind: String,
        ext: String,
        total: Int,
        presentIndices: Collection<Int>,
        lastChunkAtMs: Long,
        keyMissingFileIds: List<String> = emptyList(),
        encrypted: Boolean,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
        conversationId: Long? = null,
    ): Boolean {
        return runCatching {
            // Client mode never asks directly: no pairwise
            // session or radio on a linked device, and its rows
            // may be stale hub copies. Unreadable settings fail
            // closed too — recovery is best-effort and the next
            // re-check re-asks, so skipping beats sending from
            // the wrong device. `hydratedOrNull`, never
            // `state.value`: a cold process has not hydrated yet
            // and the default
            // would read as hub mode.
            val mode = settings.hydratedOrNull()?.mode
            if (mode == null) return@runCatching false
            // A cancelled transfer stays cancelled: no recovery
            // request (hub or write-back) ever revives it.
            if (cancelStore?.isCancelled(tid) == true) {
                return@runCatching false
            }
            val present = presentIndices.filter { it in 1..total }.distinct()
            val clockKey = listOf(sender.canonicalPhone(), tid.lowercase(), kind, ext.lowercase())
            if (mode == DeviceMode.CLIENT) {
                // HD-send recovery write-back: the tablet has no
                // session/radio, so it asks the hub to request the
                // missing pieces. The hub recomputes state and
                // re-gates stall/backoff. The same local backoff
                // clock throttles write-backs, so the card's
                // periodic re-check cannot spam the hub; offline,
                // a later re-check or scan re-asks.
                val clientSender = clientActionSender?.get()
                val canWriteBack = listOf(
                    clientSender != null,
                    conversationId != null,
                    encrypted,
                    now - lastChunkAtMs >= STALL_MS,
                ).all { it }
                if (canWriteBack && clientSender != null && conversationId != null) {
                    if (claimRequestSlot(clockKey, present.size, now)) {
                        clientSender.requestChunkRecovery(conversationId, tid)
                        return@runCatching true
                    }
                }
                return@runCatching false
            }
            val missing = (1..total).filter { it !in present }
            val keyMissing = keyMissingFileIds
                .filter(E2eMediaKeyMessage::isValidFileId)
                .distinct()
            if (missing.isEmpty() && keyMissing.isEmpty()) {
                clock.remove(clockKeyOf(clockKey))
                return@runCatching false
            }
            if (!encrypted || now - lastChunkAtMs < STALL_MS) return@runCatching false
            val request = E2eChunkRequestMessage.Request(
                tid = tid.lowercase(),
                kind = kind,
                ext = ext.lowercase(),
                total = total,
                missing = missing,
                key = keyMissing.isNotEmpty(),
            )
            if (!E2eChunkRequestMessage.isValid(request)) return@runCatching false
            // Blocked / carrier-blocked sender (2026-12-11):
            // no ask, and no request slot claimed — the first
            // re-check after the pause/unblock asks at once.
            if (carrierBlockStore?.isBlocked(sender, now) == true ||
                settings.hydratedOrNull()?.sending?.carrierSafeMode == true
            ) {
                return@runCatching false
            }
            val userBlocked = blockedRepo?.let { repo ->
                runCatching { repo.isBlocked(sender) }.getOrDefault(true)
            } == true
            if (userBlocked) return@runCatching false
            if (peers.state(sender) != E2ePeerState.ENCRYPTED) return@runCatching false
            val flags = peers.laterCapabilityFlags(sender)
            if (!flags.chunkRecoveryCapable) return@runCatching false
            if (!claimRequestSlot(clockKey, present.size, now)) return@runCatching false
            for (fileId in keyMissing) {
                mediaKeyRequester.requestMediaKey(sender, fileId, subId, now)
            }
            // Compact binary request (flags2 bit 3): ~16 bytes
            // instead of the JSON form's ~92 — one segment.
            val payload = if (flags.compactBinaryCapable) {
                E2eChunkRequestMessage.encodeBinary(request)
            } else {
                E2eChunkRequestMessage.encode(request).toByteArray(Charsets.UTF_8)
            }
            val sent = sendManager.sendChunkRequestBytes(
                sender.canonicalPhone(),
                payload,
                now,
                subId,
            )
            sent is Outcome.Success
        }.onFailure { Timber.w(it, "E2E: chunk recovery request failed") }
            .getOrDefault(false)
    }

    /**
     * Tells each address in [addresses] that transfer [tid]
     * was cancelled here, so the other side stops too (see
     * [E2eChunkCancelMessage] — the v2 shape of the chunk
     * request payload, silently dropped by older builds).
     * Same gates as a chunk request: encrypted peer that
     * declared chunk-recovery capability, hub mode only (a
     * linked device routes its cancel through the hub, which
     * calls this). Fire-and-forget, never throws; returns how
     * many peers were notified.
     */
    suspend fun sendChunkCancel(
        addresses: List<String>,
        tid: String,
        kind: String,
        ext: String,
        total: Int,
        now: Long = System.currentTimeMillis(),
    ): Int {
        val cancel = E2eChunkCancelMessage.Cancel(
            tid = tid.lowercase(),
            kind = kind,
            ext = ext.lowercase(),
            total = total,
        )
        if (!E2eChunkCancelMessage.isValid(cancel)) return 0
        if (settings.hydratedOrNull()?.mode == DeviceMode.CLIENT) return 0
        var notified = 0
        for (address in addresses.distinctBy { it.canonicalPhone() }) {
            val sent = runCatching {
                if (peers.state(address) != E2ePeerState.ENCRYPTED) {
                    return@runCatching false
                }
                val flags = peers.laterCapabilityFlags(address)
                if (!flags.chunkRecoveryCapable) {
                    return@runCatching false
                }
                val payload = if (flags.compactBinaryCapable) {
                    E2eChunkCancelMessage.encodeBinary(cancel)
                } else {
                    E2eChunkCancelMessage.encode(cancel).toByteArray(Charsets.UTF_8)
                }
                sendManager.sendChunkRequestBytes(
                    address.canonicalPhone(),
                    payload,
                    now,
                    null,
                ) is Outcome.Success
            }.getOrDefault(false)
            if (sent) notified++
        }
        return notified
    }

    /** True when [tid] carries a cancel tombstone. */
    fun isTransferCancelled(tid: String): Boolean =
        cancelStore?.isCancelled(tid) == true

    /**
     * Claims this transfer's next request slot under the
     * backoff schedule, recording the claim before any send so
     * concurrent renders cannot double-fire. Progress since the
     * last request resets the schedule. A claimed slot is kept
     * even when the send then fails — the backoff governs
     * retries, not the render rate.
     */
    private fun claimRequestSlot(clockKey: List<String>, presentCount: Int, now: Long): Boolean =
        synchronized(claimLock) {
            val key = clockKeyOf(clockKey)
            val entry = clock.get(key)
                ?.takeIf { presentCount <= it.stamp }
            if (entry == null) {
                clock.put(
                    key,
                    AutomaticSignalClock.Entry(now, 1, presentCount.toLong()),
                )
                return@synchronized true
            }
            if (entry.count >= MAX_REQUESTS) return@synchronized false
            val gap = BACKOFF_MS.getOrElse(entry.count - 1) { BACKOFF_MS.last() }
            if (now - entry.atMs < gap) return@synchronized false
            clock.put(
                key,
                AutomaticSignalClock.Entry(
                    now,
                    entry.count + 1,
                    presentCount.toLong(),
                ),
            )
            true
        }

    companion object {
        /** No new chunk for this long = stalled. */
        const val STALL_MS: Long = 3 * 60_000L

        /** Requests per transfer, ever (per progress epoch). */
        const val MAX_REQUESTS: Int = 12

        /** Gaps after the 1st, 2nd, 3rd, 4th… request; hourly after. */
        val BACKOFF_MS: List<Long> = listOf(
            3 * 60_000L,
            10 * 60_000L,
            30 * 60_000L,
            60 * 60_000L,
        )
    }
}
