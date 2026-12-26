/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 70 — boot status check (Relay-to-Relay, data SMS): the
 * send side. On a real device boot, one [BootStatusRequestPacket]
 * goes out to each encrypted 1:1 peer — "what did I miss while I
 * was off?" — and the peer answers with its current presence and
 * read state (see [BootStatusResponder]). The request is a data
 * SMS on the handshake port, via the same sender the probes use
 * — invisible, never stored, no new permission.
 *
 * Triggered ONLY from [com.relay.sms.system.receiver.BootReceiver]
 * on `ACTION_BOOT_COMPLETED`: that broadcast fires once per boot
 * and never on a normal cold start, so a user who just reopens
 * the app sends nothing. The in-memory [requested] flag is the
 * second layer — a duplicate delivery of the broadcast in the
 * same process still sends once. A process restart after boot
 * cannot re-trigger it either: `BOOT_COMPLETED` is not
 * re-delivered, so there is no second call to guard against.
 *
 * 1:1 only, and only to a peer with a live E2E session
 * ([E2ePeerState.ENCRYPTED]) that has a 1:1 conversation here:
 * a status request is a Relay-to-Relay signal, and a peer
 * without a session has not proven to run Relay yet — a request
 * frame to a non-Relay phone would be silently dropped by its
 * OS, but there is no reason to spend the segment finding that
 * out. A peer with a session but no 1:1 thread (a group-only
 * member) is skipped by THIS pass — the group pass below
 * reaches them instead.
 *
 * Round 71 — groups: the same pass, per encrypted group. One
 * [GroupBootStatusRequestPacket] goes out to EACH member of
 * every group whose state is [GroupEncryptionState.Encrypted]
 * (every member ENCRYPTED + group-capable — so a group-only
 * member, skipped by the 1:1 pass above, is reached here, and
 * a group that is still setting up or has a non-Relay member
 * earns nothing). The group id needs the full member list
 * (thread + ourselves), resolved through [E2eGroupSessionManager
 * .resolveMemberList] — a group whose list cannot be resolved
 * (our own number unknown and no stored distribution) is
 * skipped silently. A member in two groups gets one request
 * per group (each asks about a different group), and a member
 * with a 1:1 thread gets both a 1:1 and a group request — the
 * two ask about different threads, so there is no dedup
 * between the passes. Same once-per-boot flag covers both
 * passes: one [requestOnBoot] call sends 1:1 + groups, and a
 * second call sends nothing.
 *
 * Toggle gating: the request's flags carry the requester's own
 * toggles (presence → [BootStatusRequestPacket.FLAG_PRESENCE],
 * read receipts → [BootStatusRequestPacket.FLAG_READ]), so the
 * responder only reports the signals this phone wants. When
 * both toggles are off, no request goes out at all — there is
 * nothing to ask for.
 *
 * Best-effort only: no retry loop, no response timeout, no
 * user-visible error when a peer is unreachable (a peer whose
 * phone is off simply never answers, and the next boot asks
 * again). [requestOnBoot] never throws and returns how many
 * requests the radio accepted, so the boot path can call it
 * without a guard of its own.
 */
@Singleton
class BootStatusRequester @Inject constructor(
    private val peers: E2ePeerRepository,
    private val conversationRepo: ConversationRepository,
    private val dataSmsSender: E2eDataSmsSender,
    private val settings: AppSettingsSource,
    // Round 71 — the group pass: the group conversations, the
    // member list the group id is derived from, and the
    // encryption state that gates the send.
    private val conversationDao: ConversationDao,
    private val groupSessions: E2eGroupSessionManager,
    private val groupStateProvider: E2eGroupStateProvider,
    // Round 73 — the boot-ping fix: the presence manager, so a
    // request can be NOTED there — a STOP arriving inside the
    // window after the note is the answer to THIS request, not
    // a live "stopped viewing" (see [PresenceManager
    // .isBootAnswer]). Required, not nullable: Hilt always
    // provides the real manager in production.
    private val presenceManager: PresenceManager,
    // Blocked peers earn no boot ping (2026-12-08 carrier-block
    // notices). Nullable for hand-built tests; Hilt provides it.
    private val blockedRepo: BlockedNumberRepository? = null,
    // Carrier cooldown: boot/profile pings are automatic
    // traffic and must not draw fresh blocking notices.
    private val carrierBlockStore: com.relay.sms.system.carrier.CarrierBlockStore? = null,
    // Persisted boot fan-out cap (2026-12-17): one status
    // request per peer per day across 1:1 + groups, surviving
    // reboots/process restarts. Nullable for hand-built tests.
    signalClock: AutomaticSignalClock? = null,
) {
    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)
    private val lock = Any()

    /** Set once a boot's requests have gone out (see the class KDoc). Guarded by [lock]. */
    private var requested: Boolean = false

    /**
     * Sends one status request to each encrypted 1:1 peer and
     * to each member of each encrypted group, once per boot. A
     * second call in the same process (a duplicate
     * `BOOT_COMPLETED` delivery) sends nothing and returns 0.
     * Returns how many requests the radio accepted. Never throws.
     */
    suspend fun requestOnBoot(): Int {
        synchronized(lock) {
            if (requested) return 0
            requested = true
        }
        return runCatching { requestAll() }.getOrDefault(0)
    }

    /**
     * The request pass: the flags from this phone's toggles,
     * then the 1:1 pass ([requestOneToOne]) and the group pass
     * ([requestGroups]). A peer whose send the radio refuses
     * still counts as attempted (no retry — best-effort), and a
     * peer whose 1:1 lookup throws is skipped without failing
     * the rest.
     *
     * Presence is never requested at boot (2026-12-12, see
     * [requestAll]): it is a live thread-active signal, and a
     * boot fan-out pinged peers whose Relay was off. Read
     * state stays gated on our read-receipts toggle; with it
     * off, no boot request goes out at all.
     */
    private suspend fun requestAll(): Int {
        val current = settings.hydratedOrNull() ?: AppSettings()
        if (current.sending.carrierSafeMode) return 0
        val encryption = current.encryption
        // Presence is a live, thread-active signal only
        // (2026-12-12): boot is not a thread being viewed, so a
        // boot request never asks for presence — the fan-out to
        // every recent peer is what surfaced as pings on a phone
        // whose Relay was off / not the default SMS app. Read
        // state still refreshes on boot (it reports durable
        // state, not activity); with read receipts off there is
        // nothing left to ask, so no request goes out at all.
        if (!encryption.readReceipts) return 0
        val subId = current.sending.defaultSubId
        return requestOneToOne(
            presenceRequested = false,
            encryption.readReceipts,
            subId,
        ) + requestGroups(
            presenceRequested = false,
            encryption.readReceipts,
            subId,
        )
    }

    /** The 1:1 pass: one request per encrypted peer that has a 1:1 thread. */
    private suspend fun requestOneToOne(
        presenceRequested: Boolean,
        readRequested: Boolean,
        subId: Int?,
    ): Int {
        val packet = BootStatusRequestPacket.encode(
            presenceRequested = presenceRequested,
            readRequested = readRequested,
        )
        // Bound the boot fan-out (2026-12-08): only peers with
        // a live, non-vault 1:1 thread active in the last 30
        // days — a deleted/stale thread must not be pinged on
        // every boot, and each ping can draw a carrier
        // message-blocking notice from a peer who blocked us.
        val cutoff = System.currentTimeMillis() - RECENT_WINDOW_MS
        val recent = runCatching {
            conversationDao.snapshotOneToOneConversations()
                .filter { !it.inVault && it.lastMessageAt >= cutoff }
                .associateBy { it.addressesCsv }
        }.getOrNull()
        val targets = peers.allPeers()
            .filter { it.state == E2ePeerState.ENCRYPTED }
            .mapNotNull { peer ->
                val conversationId = runCatching {
                    conversationRepo.findOneToOneConversationId(peer.address)
                }.getOrNull() ?: return@mapNotNull null
                if (recent != null &&
                    recent.values.none { it.id == conversationId }
                ) {
                    return@mapNotNull null
                }
                peer.address to conversationId
            }
        var sent = 0
        for ((address, conversationId) in targets) {
            if (isBlocked(address) ||
                carrierBlockStore?.isAutomaticBlocked() == true ||
                !claimBootRequest(address)
            ) {
                continue
            }
            if (sendRequest(address, packet, subId)) {
                sent++
                // Round 73 — note the request, so a STOP
                // arriving inside the window reads as this
                // boot's answer, not a live "stopped viewing"
                // (see [PresenceManager.isBootAnswer]).
                presenceManager.noteBootRequested(conversationId)
            }
        }
        return sent
    }

    /**
     * The group pass (round 71): one request per member of
     * each encrypted group. A group whose state read or member
     * list throws is skipped without failing the rest.
     */
    private suspend fun requestGroups(
        presenceRequested: Boolean,
        readRequested: Boolean,
        subId: Int?,
    ): Int {
        val groups = runCatching { conversationDao.snapshotGroupConversations() }.getOrNull()
            ?: return 0
        val cutoff = System.currentTimeMillis() - RECENT_WINDOW_MS
        var sent = 0
        for (group in groups.filter { !it.inVault && it.lastMessageAt >= cutoff }) {
            sent += runCatching {
                requestGroup(group, presenceRequested, readRequested, subId)
            }.getOrDefault(0)
        }
        return sent
    }

    /**
     * One group's requests: the group must be fully encrypted
     * here, and its full member list must resolve (the group id
     * is derived from it). One data SMS per thread member, under
     * the group-request kind. Returns how many the radio accepted.
     */
    private suspend fun requestGroup(
        group: ConversationEntity,
        presenceRequested: Boolean,
        readRequested: Boolean,
        subId: Int?,
    ): Int {
        val thread = PhoneAddress.list(group.addressesCsv).map { it.raw }
        if (runCatching { groupStateProvider.groupState(thread) }.getOrNull() !=
            GroupEncryptionState.Encrypted
        ) {
            return 0
        }
        val full = runCatching { groupSessions.resolveMemberList(thread) }.getOrNull()
            ?: return 0
        val packet = runCatching {
            GroupBootStatusRequestPacket.encode(
                E2eGroupWireFormat.deriveGroupIdHex(full),
                presenceRequested,
                readRequested,
            )
        }.getOrNull() ?: return 0
        var sent = 0
        for (address in thread) {
            if (isBlocked(address) ||
                carrierBlockStore?.isAutomaticBlocked() == true ||
                !claimBootRequest(address)
            ) {
                continue
            }
            if (sendGroupRequest(address, packet, subId)) {
                sent++
                // Round 73 — note the request per member, so a
                // STOP arriving inside the window reads as this
                // boot's answer (see [PresenceManager
                // .isGroupBootAnswer]).
                presenceManager.noteGroupBootRequested(group.id, address)
            }
        }
        return sent
    }

    /**
     * Profile self-heal on thread open. With no stored record
     * ([knownUpdatedAtMs] 0) this is the old status request
     * plus [BootStatusRequestPacket.FLAG_PROFILE] — the one
     * explicit ask that earns a profile in the answer (a
     * plain boot ping never does), and an older peer build
     * ignores the unknown flag and answers with its profile
     * as before. With a stored
     * record it is a [ProfileRequestPacket] carrying what we
     * hold: a lost profile-change burst otherwise left the
     * OLD avatar showing forever, because the stored record
     * looked healthy and nothing ever re-asked. The peer
     * answers in full only when its profile differs (or we
     * lack the thumbnail file). Caller gates on ENCRYPTED +
     * throttle.
     */
    suspend fun requestProfile(
        address: String,
        conversationId: Long,
        knownUpdatedAtMs: Long = 0L,
        knownAvatarHashHex: String? = null,
        hasAvatarFile: Boolean = false,
    ): Boolean {
        val current = settings.hydratedOrNull() ?: AppSettings()
        if (carrierBlockStore?.isAutomaticBlocked() == true ||
            current.sending.carrierSafeMode
        ) {
            return false
        }
        if (knownUpdatedAtMs == 0L) {
            // Presence flag follows the user's presence
            // toggle: extras off must not ask the peer for a
            // presence answer as a side effect of a profile
            // repair (Kristin 2026-12-26, extras off).
            val packet = BootStatusRequestPacket.encode(
                presenceRequested = current.encryption.presenceIndicators,
                readRequested = false,
                profileRequested = true,
            )
            val sent = sendRequest(address, packet, current.sending.defaultSubId)
            if (sent) presenceManager.noteBootRequested(conversationId)
            return sent
        }
        val packet = runCatching {
            ProfileRequestPacket.encode(
                knownUpdatedAtMs,
                knownAvatarHashHex,
                hasAvatarFile,
            )
        }.getOrNull() ?: return false
        return sendRequest(address, packet, current.sending.defaultSubId)
    }

    /** One status-request data SMS on the handshake port; `true` when the radio accepted it. */
    /**
     * One boot status request per peer per day, across the
     * 1:1 and group passes and across reboots (2026-12-17
     * Handshake & keys audit): repeated test reboots fanned
     * out to every recent peer and every group member each
     * time. Read state is durable; a day-old answer is fine.
     */
    private fun claimBootRequest(address: String): Boolean =
        clock.tryAcquire(
            "boot-status:" + address.canonicalPhone(),
            System.currentTimeMillis(),
            BOOT_REQUEST_INTERVAL_MS,
        )

    private fun sendRequest(address: String, packet: ByteArray, subId: Int?): Boolean =
        runCatching {
            dataSmsSender.sendDataMessage(
                address = address,
                subId = subId,
                port = E2eHandshake.E2E_DATA_SMS_PORT,
                data = packet,
                kind = DataSmsKind.BOOT_STATUS_REQUEST,
            )
        }.getOrDefault(false)

    /** One group status-request data SMS on the handshake port; `true` when the radio accepted it. */
    private fun sendGroupRequest(address: String, packet: ByteArray, subId: Int?): Boolean =
        runCatching {
            dataSmsSender.sendDataMessage(
                address = address,
                subId = subId,
                port = E2eHandshake.E2E_DATA_SMS_PORT,
                data = packet,
                kind = DataSmsKind.GROUP_BOOT_STATUS_REQUEST,
            )
        }.getOrDefault(false)

    /** Fail-closed: a blocked-read error skips the automatic ping. */
    private suspend fun isBlocked(address: String): Boolean {
        val repo = blockedRepo ?: return false
        return runCatching { repo.isBlocked(address) }.getOrDefault(true)
    }

    private companion object {
        /** Boot pings only for threads active within this window. */
        const val RECENT_WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1000L

        /** One boot status request per peer per day. */
        const val BOOT_REQUEST_INTERVAL_MS: Long = 24 * 60 * 60 * 1000L
    }
}
