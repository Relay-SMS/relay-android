/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.db.entity.E2ePeerState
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
 * member) is skipped too: the responder would have nothing to
 * report it on, so the segment would be wasted. Groups are a
 * follow-up, not this item.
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
) {
    private val lock = Any()

    /** Set once a boot's requests have gone out (see the class KDoc). Guarded by [lock]. */
    private var requested: Boolean = false

    /**
     * Sends one status request to each encrypted 1:1 peer, once
     * per boot. A second call in the same process (a duplicate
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
     * The request pass: the flags from this phone's toggles, then
     * one data SMS per encrypted peer that has a 1:1 thread. A
     * peer whose send the radio refuses still counts as attempted
     * (no retry — best-effort), and a peer whose 1:1 lookup
     * throws is skipped without failing the rest.
     */
    private suspend fun requestAll(): Int {
        val current = settings.hydratedOrNull() ?: AppSettings()
        val encryption = current.encryption
        if (!encryption.presenceIndicators && !encryption.readReceipts) return 0
        val packet = BootStatusRequestPacket.encode(
            presenceRequested = encryption.presenceIndicators,
            readRequested = encryption.readReceipts,
        )
        val subId = current.sending.defaultSubId
        val addresses = peers.allPeers()
            .filter { it.state == E2ePeerState.ENCRYPTED }
            .mapNotNull { peer ->
                runCatching {
                    conversationRepo.findOneToOneConversationId(peer.address)
                }.getOrNull()?.let { peer.address }
            }
        var sent = 0
        for (address in addresses) {
            if (sendRequest(address, packet, subId)) sent++
        }
        return sent
    }

    /** One status-request data SMS on the handshake port; `true` when the radio accepted it. */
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
}
