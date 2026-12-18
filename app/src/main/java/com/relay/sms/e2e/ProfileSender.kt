/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.mms.MmsDispatcher
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.profile.OwnProfileRepository
import com.relay.sms.system.carrier.CarrierBlockStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 74 — profile sync (Relay-to-Relay, data SMS): the send
 * side. One [ProfilePacket] (type `0x0F` — the display name,
 * the write time, and the avatar hash) as a data SMS on the
 * handshake port, via the same sender the probes use —
 * invisible, never stored, no new permission. When the sender
 * has an avatar thumbnail, its chunks follow
 * ([ProfileAvatarChunkPacket], type `0x10` — one data SMS per
 * chunk, at most ~30 for a 96 px thumbnail).
 *
 * Gate: ENCRYPTED peers only. A profile is personal data, and
 * a peer that has not proven to run Relay (no session) gets
 * nothing — unlike the group name, which syncs to plain
 * groups too. Plain (non-encrypted) peers are SKIPPED, not
 * sent to: the channel supports it (a data SMS to any number
 * is invisible either way), but sending a name in the clear
 * to a phone that never proved to run Relay spends a segment
 * to tell a stranger our display name, and the avatar chunks
 * would spend ~30. The name and avatar reach a plain peer
 * only after the handshake completes and they become
 * ENCRYPTED — the next profile push (or their explicit
 * profile request) delivers it then.
 *
 * Triggers (the profile is pushed when it changes and when a
 * peer is discovered / connected):
 * - on change: [SettingsViewModel] calls [sendToAllEncrypted]
 *   after every profile save (name or avatar), and the hub
 *   calls it after applying a linked device's `set_profile`
 *   write-back;
 * - on explicit request: [BootStatusResponder] answers a
 *   profile request (stamp/hash mismatch or missing
 *   thumbnail) and a status request carrying FLAG_PROFILE
 *   (thread-open self-heal with no stored record) — never
 *   a plain boot ping (2026-12-08);
 * - on session establishment / rescue: [sendCurrentProfile]
 *   from the bundle-received and first-decrypt paths, so a
 *   profile saved before the peer was ENCRYPTED (or before
 *   their build understood profile packets) self-heals
 *   instead of waiting for an edit or a reboot;
 * - on group join / rename: the group-name sender's
 *   callers pass the member list through [sendToGroupMembers]
 *   when the group is encrypted.
 *
 * The send is best-effort, returning the radio's verdict
 * like a probe send. The radio calls run on IO: a profile
 * save happens on the main thread, and ~30 chunk sends there
 * froze the UI (ANR) — chunk order is preserved by sending
 * sequentially inside the one IO block: the local profile
 * already landed before this runs, so a refused send only
 * loses the sync (the next change retries it — there is no
 * heartbeat to re-send, unlike typing). One data SMS per
 * peer for the name packet, plus one per avatar chunk.
 */
@Singleton
class ProfileSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
    private val peerRepository: E2ePeerRepository,
    private val ownProfileRepository: OwnProfileRepository,
    // Recent-conversation lookup for the edit fan-out (chunk
    // bursts only to peers talked to in the last 30 days).
    // Nullable with a null default so hand-constructed
    // senders in tests keep compiling; Hilt provides the DAO.
    private val conversationDao: ConversationDao? = null,
    // PII-free avatar diagnostics in the exportable error log
    // (counts/states only — never address, name, hash, or bytes).
    private val recorder: E2eFailureRecorder? = null,
    // Blocked peers earn no automatic profile sends
    // (2026-12-08 carrier-block notices). Nullable for
    // hand-built tests; Hilt provides it.
    private val blockedRepo: BlockedNumberRepository? = null,
    // Avatar-MMS fast path (one invisible MMS carrying the
    // whole thumbnail) for peers that declared bit 6. NoOp
    // default keeps hand-built test senders on SMS chunks;
    // Hilt provides the real dispatcher.
    private val avatarMmsDispatcher: MmsDispatcher = MmsDispatcher.NoOp,
    // Carrier blocking (2026-12-11): no profile/avatar burst
    // into a carrier block. Nullable for hand-built tests;
    // Hilt provides it.
    private val carrierBlockStore: CarrierBlockStore? = null,
    // Manual Carrier-safe (no carrier episode) pauses profile
    // traffic too. Nullable for hand-built tests.
    private val settings: com.relay.sms.domain.settings.AppSettingsSource? = null,
    // Persisted automatic-signal clocks (2026-12-17 unlock
    // +8): announce/burst/repair dedupe must survive a
    // process restart, or every unlock re-sends them.
    // Nullable for hand-built tests (in-memory clock).
    signalClock: AutomaticSignalClock? = null,
) {

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    /**
     * Serializes avatar chunk bursts across every trigger
     * (edit fan-out, profile-request answer, thread-open
     * announce, missing-chunk repair): two bursts racing
     * each other double the data-SMS rate exactly when the
     * carrier is already dropping chunks.
     */
    private val burstMutex = Mutex()

    // Last chunk burst per canonical peer + avatar hash lives
    // in the persisted [clock] ("profile-burst:<peer>:<hash>",
    // stamp = profile stamp) — see [sendChunksAndRepeat].

    /** The bounded avatar-MMS fast path (see [AvatarMmsAttempt]). */
    private val avatarMmsAttempt = AvatarMmsAttempt(
        peerRepository = peerRepository,
        dispatcher = avatarMmsDispatcher,
        recorder = recorder,
        dedupeWindowMs = BURST_DEDUPE_MS,
        nowMs = { nowMs() },
        clock = clock,
    )

    // Last missing-chunk repair send per canonical peer lives
    // in the persisted [clock] ("profile-repair:<peer>"), and
    // the last identical repair request answered beside it
    // ("profile-repair-req:<peer>:<hash>:<indices>") — in
    // memory both re-armed on restart, so a repeated ask
    // after an unlock drew a second repair burst.

    /**
     * Spacing between plain-SMS repair parts. Slow on purpose
     * (Kristin: up to ~5 minutes acceptable): a typical repair
     * is 15–21 parts, so this lands it in about 1–2 minutes
     * without a burst carriers throttle. Internal var so tests
     * can zero it.
     */
    internal var repairPacingMs: Long = REPAIR_PACING_MS

    // Last profile stamp announced per canonical peer lives
    // in the persisted [clock] ("profile-announce:<peer>",
    // stamp = profile stamp) — see [announceIfChanged].

    /** Profiles sent but not yet acknowledged, per canonical peer. */
    private val pendingAckByPeer = mutableMapOf<String, PendingAck>()

    /** Scheduled ack-retry jobs, per canonical peer. */
    private val retryJobs = mutableMapOf<String, Job>()

    /** In-flight plain-SMS repair job + its profile stamp, per canonical peer. */
    private val repairJobs = mutableMapOf<String, Pair<Job, Long>>()

    /** Newest profile stamp each peer has acked holding, per canonical peer. */
    private val ackedStampByPeer = mutableMapOf<String, Long>()

    /** Retry scheduler scope; internal so tests can substitute. */
    internal var retryScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Clock seam for ack-retry tests. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** Backoff before each ack retry; internal so tests can zero it. */
    internal var ackRetryDelaysMs: List<Long> = ACK_RETRY_DELAYS_MS

    /**
     * Spacing between chunk data SMS in one burst. A burst
     * fired back-to-back is what carriers and the telephony
     * outgoing queue drop — the name packet (one segment)
     * landed while the avatar (dozens) never did. Internal
     * var so tests can zero it.
     */
    internal var chunkPacingMs: Long = CHUNK_PACING_MS

    /**
     * Sends the CURRENT profile to [address] when that peer is
     * ENCRYPTED — the self-heal trigger for session
     * establishment / rescue. A profile saved before the peer
     * became ENCRYPTED (or before the peer's build understood
     * profile packets) was never delivered, and no edit or
     * reboot may ever come to retry it; establishment is the
     * moment both sides prove Relay, so the profile goes out
     * then. An EMPTY profile (no name, no avatar) still
     * sends: it is the clear that removes a stale avatar the
     * peer stored from an earlier install or a removed photo
     * — skipping it left the old face showing forever when
     * the removal announce was lost and the session later
     * re-established. A never-edited profile stamps 0, which
     * would lose last-writer-wins against that stale record,
     * so the clear is stamped now (the owner having no
     * avatar is the current truth either way).
     */
    suspend fun sendCurrentProfile(address: String, subId: Int?): Boolean {
        val state = runCatching { peerRepository.state(address) }.getOrNull()
        if (state != E2ePeerState.ENCRYPTED) return false
        val snapshot = runCatching { ownProfileRepository.snapshot() }.getOrNull()
            ?: return false
        // Already announced to / acked by this peer at this
        // stamp: establishment/rescue is not a change, and an
        // unchanged profile must not re-send packet + avatar
        // MMS (Kristin 2026-12-17, MMS 9->10 with no edit).
        // First connect has neither record and sends in full;
        // an explicit mismatch request uses sendProfile.
        val canonical = address.canonicalPhone()
        val announced = clock.get(
            AutomaticSignalClock.PROFILE_ANNOUNCE_PREFIX + canonical,
        )?.stamp
        val alreadyHeld = announced == snapshot.updatedAtMs ||
            ackedStamp(canonical) >= snapshot.updatedAtMs
        if (snapshot.updatedAtMs != 0L && alreadyHeld) {
            return false
        }
        val sendable = if (snapshot.updatedAtMs == 0L) {
            snapshot.copy(updatedAtMs = System.currentTimeMillis())
        } else {
            snapshot
        }
        val sent = sendProfile(address, subId, sendable)
        if (sent && snapshot.updatedAtMs == 0L) {
            // The now-stamp above is a wire-only clear stamp,
            // never persisted — [sendProfile] recorded it as
            // the announced stamp, but the stored profile
            // still reads 0, so thread entry would compare
            // now != 0 and re-announce the same empty profile
            // forever. Record the stored stamp (0) instead:
            // announced-once, silent until a real edit stamps
            // the profile past 0.
            recordAnnounced(address, 0L)
        }
        return sent
    }

    /**
     * Records [stamp] as the profile stamp last sent to
     * [address] (persisted clock), so [announceIfChanged]
     * stays silent until the profile actually changes —
     * however the profile reached the peer (thread-entry
     * announce, session establishment/rescue, explicit
     * request answer, edit fan-out). Kristin 2026-12-17: no
     * announcing unless a recent change; before this, only
     * the thread-entry announce recorded the stamp, so every
     * other send earned one duplicate re-announce on the
     * next thread entry.
     */
    private fun recordAnnounced(address: String, stamp: Long) {
        clock.put(
            AutomaticSignalClock.PROFILE_ANNOUNCE_PREFIX +
                address.canonicalPhone(),
            AutomaticSignalClock.Entry(nowMs(), stamp = stamp),
        )
    }

    /**
     * Sends our profile to [address] (the name packet, then
     * the avatar chunks when [snapshot] carries a thumbnail),
     * from the subscription [subId] (`null` = the system
     * default). Returns `true` when the name packet was
     * accepted (the chunks are best-effort after it). The
     * caller checks the ENCRYPTED gate — see
     * [sendToAllEncrypted] / [sendToGroupMembers].
     */
    suspend fun sendProfile(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
        includeChunks: Boolean = true,
        forceChunks: Boolean = false,
    ): Boolean {
        if (isBlocked(address) || carrierPaused()) {
            return false
        }
        // Hard stop (Kristin 2026-12-08): no active
        // conversation (deleted / never started) = no
        // automatic profile packets at all. A new 1:1 or
        // group conversation resumes it automatically.
        if (!hasActiveConversation(address)) {
            return false
        }
        val packet = encodePacket(snapshot) ?: return false
        // Off the main thread: SmsManager.sendDataMessage can
        // block, and the avatar chunks multiply that by ~30.
        return withContext(Dispatchers.IO) {
            if (!sendPacket(address, subId, packet)) return@withContext false
            // The packet landed: this peer now holds this
            // stamp, so no later thread entry re-announces it
            // unchanged. Recorded before the chunk burst — a
            // lost burst is repaired by the peer's explicit
            // request, never by a duplicate announce.
            recordAnnounced(address, snapshot.updatedAtMs)
            if (shouldSendAvatarChunks(includeChunks, snapshot)) {
                sendAvatarAndRepeat(address, subId, snapshot, packet, forceChunks)
            }
            registerPendingAck(address, subId, snapshot)
            true
        }
    }

    /**
     * Fire-and-forget [sendProfile] for data-SMS receiver paths:
     * a paced avatar burst takes ~10 s and must never hold the
     * receiver's goAsync broadcast open (60 s ANR 2026-12-07).
     */
    fun sendProfileAsync(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
        includeChunks: Boolean = true,
        forceChunks: Boolean = false,
    ) {
        retryScope.launch {
            runCatching {
                sendProfile(address, subId, snapshot, includeChunks, forceChunks)
            }
        }
    }

    /** Fire-and-forget [resendMissingChunks]; see [sendProfileAsync]. */
    fun resendMissingChunksAsync(
        address: String,
        subId: Int?,
        request: ProfileAvatarChunkRequestPacket.Decoded,
    ) {
        val canonical = address.canonicalPhone()
        val job = retryScope.launch {
            runCatching { resendMissingChunks(address, subId, request) }
        }
        synchronized(repairJobs) {
            repairJobs[canonical] = job to request.updatedAtMs
        }
        job.invokeOnCompletion {
            synchronized(repairJobs) {
                if (repairJobs[canonical]?.first == job) repairJobs.remove(canonical)
            }
        }
    }

    /**
     * Records [snapshot] as awaiting [address]'s ack and arms
     * the retry backoff. A newer profile replaces the pending
     * entry; the same profile re-sent keeps its attempt count
     * (the retry loop owns increments).
     */
    private fun registerPendingAck(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
    ) {
        val canonical = address.canonicalPhone()
        // Peer already acked this stamp: no pending entry, no
        // retry loop re-sending an unchanged profile.
        if (ackedStamp(canonical) >= snapshot.updatedAtMs &&
            snapshot.updatedAtMs != 0L
        ) {
            return
        }
        synchronized(pendingAckByPeer) {
            val existing = pendingAckByPeer[canonical]
            // Persisted pending record: a restart must not
            // reset the attempt count and restart the retry
            // cycle for the same unchanged profile.
            val persisted = clock.get("profile-pending:$canonical")
            val attempts = when {
                existing != null &&
                    existing.updatedAtMs == snapshot.updatedAtMs &&
                    existing.avatarHashHex == snapshot.avatarHashHex ->
                    existing.attempts
                persisted != null && persisted.stamp == snapshot.updatedAtMs ->
                    persisted.count.coerceAtLeast(1)
                else -> 1
            }
            pendingAckByPeer[canonical] = PendingAck(
                updatedAtMs = snapshot.updatedAtMs,
                avatarHashHex = snapshot.avatarHashHex,
                subId = subId,
                attempts = attempts,
                lastSentAtMs = nowMs(),
            )
        }
        clock.put(
            "profile-pending:$canonical",
            AutomaticSignalClock.Entry(
                nowMs(),
                count = pendingAttempt(address),
                stamp = snapshot.updatedAtMs,
            ),
        )
        recorder?.recordEvent(
            "avatar-profile-send",
            "Profile sent; attempt=${pendingAttempt(address)}; " +
                "avatar=${snapshot.avatarHashHex != null}; " +
                "thumbnailBytes=${snapshot.thumbnailBytes?.size ?: 0}.",
        )
        scheduleAckRetry(address)
    }

    private fun pendingAttempt(address: String): Int =
        synchronized(pendingAckByPeer) {
            pendingAckByPeer[address.canonicalPhone()]?.attempts ?: 0
        }

    /** Arms one delayed retry for [address]'s pending profile, replacing any prior job. */
    private fun scheduleAckRetry(address: String) {
        val canonical = address.canonicalPhone()
        val pending = synchronized(pendingAckByPeer) { pendingAckByPeer[canonical] }
            ?: return
        if (pending.attempts > ackRetryDelaysMs.size) return
        val delayMs = ackRetryDelaysMs[pending.attempts - 1]
        synchronized(retryJobs) {
            retryJobs.remove(canonical)?.cancel()
            retryJobs[canonical] = retryScope.launch {
                delay(delayMs)
                retryPendingAck(address)
            }
        }
    }

    /**
     * One ack retry: re-send the CURRENT profile in full
     * (chunks forced past the burst dedupe) when it is still
     * the pending one. A superseded pending entry is dropped —
     * the newer profile's own send registered its own ack.
     * Attempts are bounded; after the last, the pending entry
     * is dropped and the next edit/thread/list trigger starts
     * a fresh cycle.
     */
    internal suspend fun retryPendingAck(address: String) {
        val canonical = address.canonicalPhone()
        val pending = synchronized(pendingAckByPeer) { pendingAckByPeer[canonical] }
            ?: clock.get("profile-pending:$canonical")?.let { entry ->
                PendingAck(entry.stamp, null, null, entry.count, entry.atMs)
            } ?: return
        if (ackedStamp(canonical) >= pending.updatedAtMs &&
            pending.updatedAtMs != 0L
        ) {
            synchronized(pendingAckByPeer) { pendingAckByPeer.remove(canonical) }
            clock.remove("profile-pending:$canonical")
            return
        }
        val snapshot = runCatching { ownProfileRepository.snapshot() }.getOrNull()
        val hashMatches = pending.avatarHashHex == null ||
            snapshot?.avatarHashHex == pending.avatarHashHex
        val stillCurrent = snapshot != null &&
            snapshot.updatedAtMs == pending.updatedAtMs && hashMatches
        if (!stillCurrent || snapshot == null) {
            synchronized(pendingAckByPeer) { pendingAckByPeer.remove(canonical) }
            clock.remove("profile-pending:$canonical")
            return
        }
        synchronized(pendingAckByPeer) {
            pendingAckByPeer[canonical] =
                pending.copy(attempts = pending.attempts + 1, lastSentAtMs = nowMs())
        }
        val state = runCatching { peerRepository.state(address) }.getOrNull()
        if (state == E2ePeerState.ENCRYPTED) {
            // Retries are ALWAYS packet-only, never a chunk
            // re-burst: repeated full bursts flooded the peer
            // (99+ blank notifications and carrier message
            // blocking, 2026-12-07). The receiver's
            // missing-chunk repair asks for exactly the chunks
            // it lacks; a wholly lost burst is re-asked via its
            // profile request, gated by the burst dedupe below.
            recorder?.recordEvent(
                "avatar-profile-retry",
                "Profile ack retry; attempt=${pending.attempts + 1}; chunks=false.",
            )
            sendProfile(
                address,
                pending.subId,
                snapshot,
                includeChunks = false,
            )
        }
    }

    /**
     * The receiver's ack landed: [address] holds the profile
     * at [ack]'s stamp/hash, so its pending retry is done. An
     * ack for a newer stamp also clears an older pending entry.
     */
    fun onProfileAck(address: String, ack: ProfileAckPacket.Decoded) {
        val canonical = address.canonicalPhone()
        val cleared = synchronized(pendingAckByPeer) {
            val pending = pendingAckByPeer[canonical]
            if (pending != null && ack.updatedAtMs >= pending.updatedAtMs) {
                pendingAckByPeer.remove(canonical)
                true
            } else {
                false
            }
        }
        if (ack.updatedAtMs >= (clock.get("profile-pending:$canonical")?.stamp ?: Long.MAX_VALUE)) {
            clock.remove("profile-pending:$canonical")
        }
        // A stale ack must not cancel the live retry job.
        if (cleared) {
            synchronized(retryJobs) { retryJobs.remove(canonical)?.cancel() }
        }
        // The peer holds this profile: stop pacing out plain-SMS
        // repair parts for it. Without this the repair ran to
        // completion minutes after the avatar completed and was
        // acked (~25 needless texts, 2026-12-09 logs), holding
        // the burst mutex the whole time.
        synchronized(ackedStampByPeer) {
            val known = ackedStampByPeer[canonical] ?: 0L
            if (ack.updatedAtMs > known) ackedStampByPeer[canonical] = ack.updatedAtMs
        }
        // Persisted too (2026-12-17): in memory alone, a
        // restart forgot the ack and a repeated repair ask
        // paced out parts for an avatar the peer already
        // holds whole. State, not a clock — exempt from the
        // clock file's retention pruning.
        if (ack.updatedAtMs > persistedAckedStamp(canonical)) {
            clock.put(
                "profile-acked:$canonical",
                AutomaticSignalClock.Entry(nowMs(), stamp = ack.updatedAtMs),
            )
        }
        synchronized(repairJobs) {
            val repair = repairJobs[canonical]
            if (repair != null && ack.updatedAtMs >= repair.second) {
                repairJobs.remove(canonical)
                repair.first.cancel()
            }
        }
        recorder?.recordEvent(
            "avatar-profile-ack",
            "Profile ack received; clearedPending=$cleared; avatar=${ack.avatarHashHex != null}.",
        )
    }

    /** The persisted acked stamp for [canonical], 0 when none. */
    private fun persistedAckedStamp(canonical: String): Long =
        clock.get("profile-acked:$canonical")?.stamp ?: 0L

    /**
     * Newest stamp [canonical] has acked holding, memory and
     * persisted record together — the repair paths stop at
     * it, including after a restart forgot the ack.
     */
    private fun ackedStamp(canonical: String): Long = maxOf(
        synchronized(ackedStampByPeer) { ackedStampByPeer[canonical] ?: 0L },
        persistedAckedStamp(canonical),
    )

    /**
     * Sends one profile ack to [address] (the receiver half).
     * Deduped per peer + stamp + hash inside
     * [ACK_DEDUPE_MS], persisted: every complete profile
     * packet used to earn an ack, so a peer re-announcing an
     * unchanged profile on thread entry / app switch drew
     * one Profile segment back each time (2026-12-17 +2).
     * The window sits under the sender's first ack-retry
     * interval (5 minutes), so a genuinely lost ack is
     * still answered on the retry packet.
     */
    fun sendProfileAck(
        address: String,
        subId: Int?,
        updatedAtMs: Long,
        avatarHashHex: String?,
    ): Boolean {
        val packet = runCatching {
            ProfileAckPacket.encode(updatedAtMs, avatarHashHex)
        }.getOrNull() ?: return false
        val ackKey = "profile-ack:${address.canonicalPhone()}:" +
            "$updatedAtMs:${avatarHashHex ?: "none"}"
        if (!clock.tryAcquire(ackKey, nowMs(), ACK_DEDUPE_MS)) return false
        return dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = packet,
            kind = DataSmsKind.PROFILE,
        )
    }

    /** Whether [address] has an unacknowledged profile at [updatedAtMs]. */
    internal fun hasPendingAck(address: String, updatedAtMs: Long): Boolean =
        synchronized(pendingAckByPeer) {
            pendingAckByPeer[address.canonicalPhone()]?.updatedAtMs == updatedAtMs
        }

    /** The profile packet bytes for [snapshot], or null when it cannot encode. */
    private fun encodePacket(snapshot: OwnProfileRepository.Snapshot): ByteArray? =
        runCatching {
            ProfilePacket.encode(
                snapshot.displayName,
                snapshot.updatedAtMs,
                snapshot.avatarHashHex,
            )
        }.getOrNull()

    /** One profile packet data SMS; true when the radio accepted it. */
    private fun sendPacket(address: String, subId: Int?, packet: ByteArray): Boolean =
        dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = packet,
            kind = DataSmsKind.PROFILE,
        )

    /**
     * Avatar transfer for [address]: ONE invisible MMS with
     * the whole thumbnail when the peer declared avatar-MMS
     * capability (bit 6), else the SMS chunk burst. Bounded:
     * at most one MMS attempt per peer+avatar per
     * [BURST_DEDUPE_MS] — a profile-request answer inside
     * that window (the receiver still missing the thumbnail,
     * so the MMS was lost/refused downstream) falls back to
     * SMS chunks instead of re-sending MMS, and a synchronous
     * dispatch failure falls back to chunks immediately. The
     * existing ack + missing-chunk repair + stranded-profile
     * heal are the SMS fallback net either way; the old
     * avatar stays displayed until the new thumbnail is
     * stored whole (keep-old-until-complete).
     */
    private suspend fun sendAvatarAndRepeat(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
        packet: ByteArray,
        force: Boolean = false,
    ) {
        if (tryAvatarMms(address, subId, snapshot)) {
            // No repeat profile packet (Kristin, 2026-12-15):
            // 1 SMS + 1 MMS. The first packet normally lands
            // before the MMS; if it is lost, the receiver's
            // pending-avatar buffer holds the thumbnail for
            // 10 minutes and the 5-minute ack retry re-sends
            // the packet alone, well inside that window.
            return
        }
        // Avatar SMS fallback off (default, Kristin
        // 2026-12-15): no SMS chunk burst. The profile packet
        // already went out; the peer keeps its old avatar
        // until an MMS lands or the user opts in.
        // An explicit mismatch request (force: peer lacks
        // the file) still heals via chunks — never a second
        // avatar MMS for the same profile.
        if (!avatarSmsFallbackEnabled() && !force) return
        sendChunksAndRepeat(address, subId, snapshot, packet, force)
    }

    /** One bounded avatar-MMS attempt; true when dispatched. */
    private suspend fun tryAvatarMms(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
        force: Boolean = false,
    ): Boolean = avatarMmsAttempt.trySend(address, subId, snapshot, force)

    /**
     * The avatar chunk burst for [address], then the profile
     * packet again: if the first packet was lost, the
     * completed thumbnail sits in the receiver's orphan
     * buffer and this repeat is what lets it land instead of
     * expiring. One extra segment.
     */
    private suspend fun sendChunksAndRepeat(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
        packet: ByteArray,
        force: Boolean = false,
    ) {
        val thumbnail = snapshot.thumbnailBytes ?: return
        val hash = snapshot.avatarHashHex ?: return
        burstMutex.withLock {
            // Coalesce duplicate bursts: the edit fan-out, a
            // thread-open announce, and the peer's own
            // profile request can all fire for the same
            // avatar within a minute — each extra burst is
            // pure rate-limit pressure. A genuinely lost
            // burst is repaired by the peer's missing-chunk
            // request (or its next profile request, whose
            // throttle outlasts this window).
            val canonical = address.canonicalPhone()
            val now = System.currentTimeMillis()
            val burstKey = "profile-burst:$canonical:$hash"
            val last = clock.get(burstKey)
                ?.let { Triple(hash, it.stamp, it.atMs) }
            if (!force && isDuplicateBurst(last, hash, now)) {
                return
            }
            clock.put(
                burstKey,
                AutomaticSignalClock.Entry(now, stamp = snapshot.updatedAtMs),
            )
            sendThumbnailChunks(address, subId, snapshot.updatedAtMs, thumbnail, null)
            sendPacket(address, subId, packet)
        }
    }

    /**
     * Sends our profile to every ENCRYPTED 1:1 peer. Best
     * effort per peer: one peer's failure never blocks the
     * rest. Returns `true` when at least one peer's name
     * packet was accepted. The profile-change trigger.
     *
     * Two phases: the small profile packet goes to EVERY
     * peer first, then the avatar chunk bursts — but bursts
     * only to peers talked to in the last
     * [RECENT_PEER_WINDOW_MS] (Kristin's scope). Bursting to
     * every encrypted peer back-to-back was the failure:
     * with several test peers the edit fired well over a
     * hundred rapid data SMS, carriers and the telephony
     * queue dropped chunks, and the all-or-nothing transfer
     * never completed for anyone — while the one-packet
     * name announce landed instantly. A peer outside the
     * window still learns the new name/hash from the
     * announce packet and pulls the thumbnail with its own
     * profile request on thread/list open (one burst, to
     * one peer). With no conversation DAO (tests) every
     * announced peer is treated as recent.
     */
    suspend fun sendToAllEncrypted(
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
    ): Boolean {
        val addresses = runCatching { peerRepository.encryptedAddresses() }.getOrNull()
            ?: return false
        val packet = encodePacket(snapshot) ?: return false
        val recent = recentPeerCanonicals()
        return withContext(Dispatchers.IO) {
            // Packet too, not just chunks: a deleted/stale
            // thread's peer must not be pinged on every
            // profile edit (2026-12-08 carrier-block notices).
            // They re-pull the profile on next thread open.
            // Blocked and carrier-blocked peers earn no fan-out
            // either (2026-12-11): this path sends the packet
            // directly, bypassing [sendProfile]'s gates, so the
            // same two checks filter the target list here.
            // One send per peer, however many groups or
            // conversations contain them and however their
            // number is formatted (Kristin, 2026-12-15):
            // canonical dedupe before any fan-out.
            val unblocked = addresses
                .distinctBy { it.canonicalPhone() }
                .filter { !isBlocked(it) && !carrierPaused() }
            val targets = if (recent == null) {
                unblocked
            } else {
                unblocked.filter { it.canonicalPhone() in recent }
            }
            val announced = targets.filter { address ->
                runCatching { sendPacket(address, subId, packet) }.getOrDefault(false)
            }
            if (shouldSendAvatarChunks(includeChunks = true, snapshot)) {
                for (address in announced) {
                    if (recent != null && address.canonicalPhone() !in recent) continue
                    runCatching {
                        sendAvatarAndRepeat(address, subId, snapshot, packet)
                    }
                }
            }
            // This path bypasses [sendProfile] for the packet,
            // so record the announced stamp here too — else
            // the next thread entry re-announces the edit the
            // peer just received.
            announced.forEach {
                recordAnnounced(it, snapshot.updatedAtMs)
                registerPendingAck(it, subId, snapshot)
            }
            announced.isNotEmpty()
        }
    }

    /**
     * Canonical addresses of 1:1 peers with a conversation
     * active within [RECENT_PEER_WINDOW_MS], or null when
     * the lookup is unavailable (no DAO / read failure) —
     * null reads as "everyone recent", the old behavior.
     */
    private suspend fun recentPeerCanonicals(): Set<String>? {
        val dao = conversationDao ?: return null
        val cutoff = System.currentTimeMillis() - RECENT_PEER_WINDOW_MS
        return runCatching {
            val oneToOne = dao.snapshotOneToOneConversations()
                .filter { !it.inVault && it.lastMessageAt >= cutoff }
                .map { it.addressesCsv.canonicalPhone() }
            val groupMembers = dao.snapshotGroupConversations()
                .filter { !it.inVault && it.lastMessageAt >= cutoff }
                .flatMap { it.addressesCsv.split(';', ',') }
                .map { it.trim().canonicalPhone() }
            (oneToOne + groupMembers).toSet()
        }.getOrNull()
    }

    /**
     * Sends our profile to every member of an encrypted group
     * ([memberAddresses] = the thread's addresses, the other
     * members — never ourselves). Each member is gated on
     * ENCRYPTED individually ([E2ePeerRepository.state]) — a
     * member whose handshake has not completed yet is skipped
     * and picks the profile up on the next push. Returns `true`
     * when at least one member's name packet was accepted.
     *
     * Round 74 — no caller wires this yet, deliberately: every
     * member it would reach already has an ENCRYPTED peer row,
     * and [sendToAllEncrypted] (the profile-change trigger)
     * already covers every ENCRYPTED row — so
     * a group member with a session gets the profile without a
     * group-specific send. This stays as the hook for a future
     * group-establishment trigger (send the profile when a
     * group session first establishes, before the next
     * profile change or explicit request).
     */
    suspend fun sendToGroupMembers(
        memberAddresses: List<String>,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        var anySent = false
        // One send per peer even if listed in several groups.
        for (address in memberAddresses.distinctBy { it.canonicalPhone() }) {
            val state = runCatching { peerRepository.state(address) }.getOrNull()
            if (state != E2ePeerState.ENCRYPTED) continue
            if (sendProfile(address, subId, snapshot)) anySent = true
        }
        return anySent
    }

    private fun shouldSendAvatarChunks(
        includeChunks: Boolean,
        snapshot: OwnProfileRepository.Snapshot,
    ): Boolean = includeChunks &&
        snapshot.avatarHashHex != null &&
        snapshot.thumbnailBytes?.isNotEmpty() == true

    /**
     * One thumbnail, chunked, one data SMS per chunk, paced
     * by [chunkPacingMs] — a rapid-fire burst is dropped by
     * carriers and the telephony queue, and the transfer is
     * all-or-nothing, so one dropped chunk loses the whole
     * avatar. [onlyIndices] restricts the send to those
     * chunk indices (the missing-chunk repair); null sends
     * every chunk. Best-effort: a refused chunk is skipped
     * (the receiver's repair request covers it).
     */
    private suspend fun sendThumbnailChunks(
        address: String,
        subId: Int?,
        updatedAtMs: Long,
        thumbnail: ByteArray,
        onlyIndices: List<Int>?,
    ) {
        val chunks = runCatching { ProfileAvatarChunkPacket.chunk(thumbnail) }.getOrNull()
            ?: return
        val indices = onlyIndices?.filter { it in chunks.indices }
            ?: chunks.indices.toList()
        for ((position, index) in indices.withIndex()) {
            if (position > 0 && chunkPacingMs > 0) delay(chunkPacingMs)
            val packet = runCatching {
                ProfileAvatarChunkPacket.encode(updatedAtMs, index, chunks.size, chunks[index])
            }.getOrNull() ?: return
            dataSmsSender.sendDataMessage(
                address = address,
                subId = subId,
                port = E2eHandshake.E2E_DATA_SMS_PORT,
                data = packet,
                kind = DataSmsKind.PROFILE_AVATAR,
            )
        }
    }

    /**
     * Announce-on-enter (Kristin's proposal): entering a
     * Relay conversation sends our current profile — packet
     * plus avatar chunks — when it changed since the last
     * announce to this peer (persisted clock, so a
     * restart does not re-announce). Unchanged
     * announces nothing: the peer's own profile request
     * (fired on their thread/list open) covers a thumbnail
     * file they are missing. ENCRYPTED peers only, via
     * [sendCurrentProfile]'s gate.
     */
    suspend fun announceIfChanged(address: String, subId: Int?): Boolean {
        val snapshot = runCatching { ownProfileRepository.snapshot() }.getOrNull()
            ?: return false
        val canonical = address.canonicalPhone()
        val last = clock.get(
            AutomaticSignalClock.PROFILE_ANNOUNCE_PREFIX + canonical,
        )
        // No announce record for an already-encrypted peer
        // whose profile is NOT a recent change: the record
        // system is newer than the connection, so absence
        // proves nothing changed — seed silently instead of
        // sending packet + avatar MMS for an unchanged
        // profile (Kristin 2026-12-17). A recent edit with
        // no record (fan-out missed this peer) still
        // announces; first connect sends via
        // sendCurrentProfile; mismatch via explicit request.
        if (last == null && snapshot.updatedAtMs != 0L &&
            nowMs() - snapshot.updatedAtMs > RECENT_CHANGE_MS
        ) {
            recordAnnounced(address, snapshot.updatedAtMs)
            return false
        }
        if (snapshot.updatedAtMs != 0L &&
            ackedStamp(canonical) >= snapshot.updatedAtMs
        ) {
            recordAnnounced(address, snapshot.updatedAtMs)
            return false
        }
        // Entry existence + equal stamp = already announced,
        // including a never-edited profile at stamp 0: no
        // entry means never announced, an entry stamped 0
        // means the empty profile already went out. Excluding
        // 0 here re-announced an empty profile on EVERY
        // thread entry.
        val sent = if (last != null && last.stamp == snapshot.updatedAtMs) {
            // Announce-once must not strand a lost burst: an
            // unacknowledged profile re-sends on re-enter once
            // the first retry interval has passed.
            val pending = synchronized(pendingAckByPeer) { pendingAckByPeer[canonical] }
            // Bounded like the scheduled cycle: once the ack
            // retries are exhausted, re-entering the thread
            // must not mint another packet every entry for a
            // peer whose ack never lands (inactive Relay).
            val retryDue = pending != null &&
                pending.updatedAtMs == snapshot.updatedAtMs &&
                pending.attempts <= ACK_RETRY_DELAYS_MS.size &&
                nowMs() - pending.lastSentAtMs >= ACK_RETRY_DELAYS_MS.first()
            val state = if (retryDue) {
                runCatching { peerRepository.state(address) }.getOrNull()
            } else {
                null
            }
            if (retryDue && state == E2ePeerState.ENCRYPTED) {
                // Packet-only, through the bounded retry path
                // so the attempt count actually increments:
                // a direct sendProfile here kept attempts at
                // 1 forever, so every re-entry past 5 minutes
                // minted another packet for a peer whose ack
                // never lands.
                retryPendingAck(address)
                true
            } else {
                false
            }
        } else {
            // [sendCurrentProfile] records the announced
            // stamp itself (the stored stamp, 0 included).
            sendCurrentProfile(address, subId)
        }
        return sent
    }

    /**
     * The receiver half of missing-chunk repair: ask
     * [address] to re-send only [missingIndices] of the
     * thumbnail identified by [avatarHashHex] /
     * [updatedAtMs]. One small data SMS; the answer is the
     * missing chunks plus the repeat profile packet.
     */
    fun sendAvatarChunkRequest(
        address: String,
        subId: Int?,
        updatedAtMs: Long,
        avatarHashHex: String,
        chunkCount: Int,
        missingIndices: List<Int>,
    ): Boolean {
        // Carrier-safe: no automatic profile traffic while
        // paused. (User-blocked is gated by callers.)
        if (carrierPausedSync()) return false
        val packet = runCatching {
            ProfileAvatarChunkRequestPacket.encode(
                updatedAtMs,
                avatarHashHex,
                chunkCount,
                missingIndices,
            )
        }.getOrNull() ?: return false
        // Persisted ask dedupe (2026-12-17): the scheduler's
        // spacing/budget are in memory, so a restart plus a
        // repeat profile packet re-asked for the same missing
        // indices at once. The window sits under the
        // scheduler's 65 s retry spacing, so its bounded
        // retry still goes out; a changed index set (progress)
        // is a different key and asks immediately.
        val askKey = "avatar-repair-ask:${address.canonicalPhone()}:" +
            "$updatedAtMs:$avatarHashHex:${missingIndices.joinToString(",")}"
        if (!clock.tryAcquire(askKey, nowMs(), REPAIR_ASK_DEDUPE_MS)) {
            return false
        }
        return dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = packet,
            kind = DataSmsKind.PROFILE_AVATAR,
        )
    }

    /**
     * Ask [address] to re-send its profile in full
     * ([ProfileRequestPacket] carrying what we hold). The
     * receiver-side self-heal for a profile packet whose
     * thumbnail never landed and left no reassembly to
     * repair from, or which lost last-writer-wins against a
     * future-stamped stored record: the sender answers with
     * packet + forced chunks (re-stamping past our record
     * when needed). Throttled here, persisted: the caller's
     * throttle is in memory, so a restart plus a repeat
     * stranded packet re-asked at once (2026-12-17).
     */
    fun sendProfileRequest(
        address: String,
        subId: Int?,
        knownUpdatedAtMs: Long,
        knownAvatarHashHex: String?,
        hasAvatarFile: Boolean,
    ): Boolean {
        // Carrier-safe: no automatic profile traffic while
        // paused. (User-blocked is gated by callers.)
        if (carrierPausedSync()) return false
        val packet = runCatching {
            ProfileRequestPacket.encode(
                knownUpdatedAtMs,
                knownAvatarHashHex,
                hasAvatarFile,
            )
        }.getOrNull() ?: return false
        val healKey = "profile-heal:${address.canonicalPhone()}"
        if (!clock.tryAcquire(healKey, nowMs(), PROFILE_HEAL_MIN_INTERVAL_MS)) {
            return false
        }
        return dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = packet,
            kind = DataSmsKind.BOOT_STATUS_REQUEST,
        )
    }

    /**
     * The sender half of missing-chunk repair: re-send only
     * the chunks [request] names, paced and serialized like
     * a burst, then the repeat profile packet (the
     * receiver's next burst-end marker). ENCRYPTED peers
     * only, and only when our current thumbnail is the one
     * being assembled (hash match) — a superseded avatar is
     * never resurrected; the newer profile's own announce
     * covers it. Chunk packets carry the REQUEST's
     * timestamp so they join the receiver's in-flight
     * reassembly even if our stamp moved since.
     */
    suspend fun resendMissingChunks(
        address: String,
        subId: Int?,
        request: ProfileAvatarChunkRequestPacket.Decoded,
    ): Boolean {
        // Blocked / carrier-blocked (2026-12-11): no repair
        // burst. The request handler already drops blocked
        // senders; this is the same gate at the send funnel,
        // folded into the state read (a blocked sender reads
        // as not-encrypted and refuses below).
        // Avatar SMS fallback off: no SMS repair parts either.
        if (!avatarSmsFallbackEnabled()) return false
        val senderBlocked = isBlocked(address) || carrierPaused()
        val state = if (senderBlocked) null else runCatching { peerRepository.state(address) }.getOrNull()
        val snapshot = if (state == E2ePeerState.ENCRYPTED) {
            runCatching { ownProfileRepository.snapshot() }.getOrNull()
        } else {
            null
        }
        val thumbnail = snapshot?.thumbnailBytes
        // A count mismatch would reset the receiver's
        // reassembly instead of completing it.
        val chunkCount = thumbnail?.let {
            (it.size + ProfileAvatarChunkPacket.MAX_CHUNK_BYTES - 1) /
                ProfileAvatarChunkPacket.MAX_CHUNK_BYTES
        }
        val packet = snapshot?.takeIf {
            it.avatarHashHex == request.avatarHashHex && chunkCount == request.chunkCount
        }?.let { encodePacket(it) }
        if (thumbnail == null || packet == null) {
            recorder?.recordEvent(
                "avatar-repair-refused",
                "Avatar repair refused; reason=" +
                    when {
                        state != E2ePeerState.ENCRYPTED -> "not-encrypted"
                        thumbnail == null -> "no-thumbnail"
                        else -> "hash-or-count-mismatch"
                    } +
                    "; missingChunks=${request.missingIndices.size}.",
            )
            return false
        }
        // Repair rate limit: at most one missing-only repair
        // send per peer per window, however often the receiver
        // re-asks. The window must stay SHORTER than the
        // receiver's re-ask spacing: at 10 minutes the receiver
        // burned its three asks (20 s apart) while every answer
        // was rate-limited here, the 6-hour burst dedupe blocked
        // a full re-burst, and the avatar never completed
        // (2026-12-07 logs: missingChunks=4, repairAsked=true,
        // no chunk packets sent). Missing-only paced chunks are
        // bounded by the receiver's ask cap; carrier blocking
        // came from repeated FULL bursts, never from repair.
        val canonical = address.canonicalPhone()
        val now = nowMs()
        val lastRepair = clock.get("profile-repair:$canonical")?.atMs
        val rateLimited = lastRepair != null && now - lastRepair < REPAIR_MIN_INTERVAL_MS
        // Plain-SMS repair parts take minutes to pace out; the
        // receiver re-asks every 65 s meanwhile. An identical
        // request inside the dedupe window is the same repair
        // still landing, not a new one — answering it again
        // would double the plain-SMS count for nothing. A
        // changed index set (progress) always answers. The
        // identical-request record is persisted (2026-12-17):
        // in memory, a restart forgot it and the receiver's
        // next re-ask drew a second repair burst.
        val requestKey = "profile-repair-req:$canonical:" +
            "${request.avatarHashHex}:${request.missingIndices.joinToString(",")}"
        val lastIdentical = clock.get(requestKey)?.atMs
        val duplicate = lastIdentical != null &&
            now - lastIdentical < REPAIR_DEDUPE_MS
        if (rateLimited || duplicate) {
            recorder?.recordEvent(
                "avatar-repair-refused",
                "Avatar repair refused; reason=" +
                    (if (rateLimited) "rate-limited" else "duplicate-request") +
                    "; missingChunks=${request.missingIndices.size}.",
            )
            return false
        }
        clock.put("profile-repair:$canonical", AutomaticSignalClock.Entry(now))
        clock.put(requestKey, AutomaticSignalClock.Entry(now))
        return withContext(Dispatchers.IO) {
            burstMutex.withLock {
                sendRepairPartsPlainSms(
                    address,
                    subId,
                    request.updatedAtMs,
                    thumbnail,
                    request.missingIndices,
                )
                // Acked complete while pacing: no trailing packet.
                val acked = ackedStamp(canonical)
                if (acked < request.updatedAtMs &&
                    sendPacket(address, subId, packet)
                ) {
                    // Same rule as every profile packet send:
                    // the peer holds this stamp now, so thread
                    // entry must not re-announce it unchanged.
                    snapshot?.let { recordAnnounced(address, it.updatedAtMs) }
                }
            }
            recorder?.recordEvent(
                "avatar-repair-sent",
                "Avatar repair sent; missingChunks=${request.missingIndices.size}; " +
                    "channel=plain-sms.",
            )
            true
        }
    }

    /**
     * The missing chunks as plain-SMS sub-chunk parts
     * ([ProfileAvatarSubChunkPacket]), paced by
     * [repairPacingMs]. Only the named indices, never the
     * whole thumbnail; each part is one single-segment
     * `RLYH:` text, hidden in Relay on new and old builds.
     */
    private suspend fun sendRepairPartsPlainSms(
        address: String,
        subId: Int?,
        updatedAtMs: Long,
        thumbnail: ByteArray,
        missingIndices: List<Int>,
    ) {
        val chunks = runCatching { ProfileAvatarChunkPacket.chunk(thumbnail) }.getOrNull()
            ?: return
        var first = true
        for (index in missingIndices.filter { it in chunks.indices }) {
            val parts = runCatching {
                ProfileAvatarSubChunkPacket.encodeParts(
                    updatedAtMs,
                    index,
                    chunks.size,
                    chunks[index],
                )
            }.getOrNull() ?: continue
            for (part in parts) {
                // Acked complete mid-repair: stop. The job
                // cancel in onProfileAck covers the async path;
                // this check covers a synchronous caller (and
                // the persisted ack covers a restart).
                val acked = ackedStamp(address.canonicalPhone())
                if (acked >= updatedAtMs) return
                if (!first && repairPacingMs > 0) delay(repairPacingMs)
                first = false
                dataSmsSender.sendTextMessage(
                    address = address,
                    subId = subId,
                    text = E2eHandshakeSms.encode(part),
                    kind = DataSmsKind.PROFILE_AVATAR,
                )
            }
        }
    }

    companion object {
        /** Spacing between avatar chunk data SMS in one burst. */
        const val CHUNK_PACING_MS: Long = 1_000L

        /** Spacing between plain-SMS repair parts (slow, bounded). */
        const val REPAIR_PACING_MS: Long = 5_000L

        /** Identical repair requests inside this window are duplicates. */
        const val REPAIR_DEDUPE_MS: Long = 4 * 60 * 1000L

        /**
         * One ack per peer + profile stamp + hash inside this
         * window — under the first ack-retry interval (5 m),
         * so a lost ack still earns one on the retry packet.
         */
        const val ACK_DEDUPE_MS: Long = 4 * 60 * 1000L

        /** One stranded-profile heal ask per peer inside this window. */
        const val PROFILE_HEAL_MIN_INTERVAL_MS: Long = 5 * 60 * 1000L

        /** One missing-chunk repair ask per identical request inside this window. */
        const val REPAIR_ASK_DEDUPE_MS: Long = 60_000L

        /**
         * A profile edit this young counts as a recent change
         * for the no-record seed in [announceIfChanged]: an
         * edit fan-out that missed a peer heals on thread
         * entry inside this window. Older than this, absence
         * of a record seeds silently — the peer either holds
         * the profile already (the common case: the record
         * system is newer than the connection) or pulls it
         * with its own profile request. 30 days here meant a
         * week-old unchanged avatar still sent packet +
         * avatar MMS on first thread entry after the record
         * system shipped (Kristin 2026-12-17).
         */
        const val RECENT_CHANGE_MS: Long = 48L * 60 * 60 * 1000

        /** Duplicate-burst coalescing window per peer + avatar. */
        const val BURST_DEDUPE_MS: Long = 6 * 60 * 60 * 1000L

        /** Ack-retry backoff (packet-only): 5 m, 30 m, 2 h, then the cycle ends. */
        val ACK_RETRY_DELAYS_MS: List<Long> =
            listOf(300_000L, 1_800_000L, 7_200_000L)

        /**
         * Minimum spacing between missing-chunk repair sends to
         * one peer. Shorter than the receiver's re-ask spacing
         * (65 s) so an ask is never answered with silence.
         */
        const val REPAIR_MIN_INTERVAL_MS: Long = 60_000L

        /** Edit fan-out chunk bursts go only to peers talked to within this window. */
        const val RECENT_PEER_WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1000L
    }

    /** Fail-closed: a blocked-read error skips the automatic send. */
    private suspend fun isBlocked(address: String): Boolean {
        val repo = blockedRepo ?: return false
        return runCatching { repo.isBlocked(address) }.getOrDefault(true)
    }

    /**
     * Whether a non-vault 1:1 or group conversation with
     * [address] exists. No DAO (tests) reads as active; a
     * failed read is fail-closed for automatic sends.
     */
    private suspend fun hasActiveConversation(address: String): Boolean {
        val dao = conversationDao ?: return true
        val canonical = address.canonicalPhone()
        return runCatching {
            dao.snapshotOneToOneConversations().any {
                !it.inVault && it.addressesCsv.canonicalPhone() == canonical
            } || dao.snapshotGroupConversations().any { group ->
                !group.inVault && group.addressesCsv.split(';', ',')
                    .any { it.trim().canonicalPhone() == canonical }
            }
        }.getOrDefault(false)
    }

    /**
     * Carrier-safe gate shared by the profile funnels: the
     * timed automatic pause OR manual Carrier-safe mode.
     * Profile/avatar is automatic traffic; HD/media the user
     * sends is never gated by either.
     */
    private suspend fun carrierPaused(): Boolean =
        carrierBlockStore?.isAutomaticBlocked() == true ||
            settings?.hydratedOrNull()?.sending?.carrierSafeMode == true

    /**
     * Whether avatar SMS chunks/repair parts may be sent
     * (Encryption settings, off by default). No settings
     * source (hand-built tests) reads as enabled, preserving
     * the pre-toggle test behavior; Hilt provides settings.
     */
    private suspend fun avatarSmsFallbackEnabled(): Boolean =
        settings?.hydratedOrNull()?.encryption?.avatarSmsFallback ?: true

    /** Non-suspend twin for the synchronous request senders. */
    private fun carrierPausedSync(): Boolean =
        carrierBlockStore?.isAutomaticBlocked() == true ||
            settings?.state?.value?.sending?.carrierSafeMode == true
}

/** Whether [last] burst already sent this exact avatar recently. */
private fun isDuplicateBurst(
    last: Triple<String, Long, Long>?,
    hash: String,
    nowMs: Long,
): Boolean =
    last != null &&
        last.first == hash &&
        nowMs - last.third < ProfileSender.BURST_DEDUPE_MS

/** One sent profile awaiting the peer's acknowledgment. */
private data class PendingAck(
    val updatedAtMs: Long,
    val avatarHashHex: String?,
    val subId: Int?,
    val attempts: Int,
    val lastSentAtMs: Long,
)
