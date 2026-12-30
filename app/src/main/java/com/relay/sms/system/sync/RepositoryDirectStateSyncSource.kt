/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.direct.DirectExtrasManager
import com.relay.sms.direct.DirectExtrasPolicy
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.sync.ActionResult
import com.relay.sms.sync.DirectStateSyncSource
import com.relay.sms.sync.SyncProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Direct-state sync (2026-12-29) — the hub implementation of
 * [DirectStateSyncSource]: the direct manager's per-peer
 * diagnostic snapshot, gated to encrypted 1:1 peers with a
 * known conversation, mapped to `direct_state` frames. The
 * mirror of [RepositoryE2eSyncSource]'s presence snapshot,
 * in its own file so that class takes no new constructor
 * parameter (it is at the parameter cap in spirit, and its
 * hand-built test harness would all need the manager).
 *
 * The manager is a [dagger.Lazy]: the sync server reaches
 * this source, and the manager's own collaborators reach
 * back toward the server's forwarders — an eager manager
 * would be a Dagger dependency cycle, the same reason the
 * scheduled/chat-background forwarders take the server
 * lazily.
 *
 * Known peers are the ENCRYPTED peer rows: a peer still
 * being checked (PROBING / UNKNOWN) or proven not on Relay
 * (NOT_RELAY) has no direct state, exactly the phone
 * Details row's gate. Groups never appear — the conversation
 * resolution reads the 1:1 snapshot only. The direct toggle
 * rides inside every frame, so turning it off answers each
 * known peer with `direct_enabled: false` instead of
 * silence. Client mode answers an empty set: the hub phone
 * owns the channel, and this device's local snapshot would
 * read "not connected" even while the hub is connected.
 */
@Singleton
class RepositoryDirectStateSyncSource @Inject constructor(
    private val directManager: dagger.Lazy<DirectExtrasManager>,
    private val peerRepository: E2ePeerRepository,
    private val conversationDao: ConversationDao,
    private val settings: AppSettingsSource,
) : DirectStateSyncSource {

    override suspend fun directStates(): List<SyncProtocol.DirectState> =
        resolve(
            peers = peerRepository.allPeers(),
            diagnostics = directManager.get().diagnostics.value,
            appSettings = settings.state.value,
        )

    override fun observeDirectStates(): Flow<List<SyncProtocol.DirectState>> =
        combine(
            directManager.get().diagnostics,
            peerRepository.observeAllPeers(),
            settings.state,
        ) { diagnostics, peers, appSettings ->
            Triple(diagnostics, peers, appSettings)
        }.map { (diagnostics, peers, appSettings) ->
            resolve(peers, diagnostics, appSettings)
        }.distinctUntilChanged()

    override suspend fun retryDirect(
        conversationId: Long,
        address: String,
    ): ActionResult {
        val canonical = address.canonicalPhone()
        val refusal = retryRefusal(conversationId, canonical)
        if (refusal == null) {
            // The phone's own manual path: one offer at most,
            // the 30-second manual floor and the blocked /
            // capable / already-connecting guards all still
            // apply inside.
            directManager.get().retryDirect(canonical)
        }
        return refusal ?: ActionResult(ok = true)
    }

    /** Why a `direct_retry` must not run, or null when it may. */
    private suspend fun retryRefusal(
        conversationId: Long,
        canonical: String,
    ): ActionResult? {
        val conversation = if (canonical.isEmpty()) {
            null
        } else {
            conversationDao.findById(conversationId)
        }
        val addresses = conversation?.let {
            PhoneAddress.list(it.addressesCsv)
        }.orEmpty()
        val appSettings = settings.state.value
        return when {
            canonical.isEmpty() -> refusal(
                SyncProtocol.MessageFailed.INVALID_ADDRESS,
                "That number can't use a direct connection.",
            )
            conversation == null -> refusal(
                SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                "Conversation not found.",
            )
            addresses.size != 1 -> refusal(
                SyncProtocol.MessageFailed.NOT_ONE_TO_ONE,
                "Direct connection is only for one-to-one conversations.",
            )
            addresses.first().raw.canonicalPhone() != canonical -> refusal(
                SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                "Conversation not found.",
            )
            peerRepository.state(canonical) != E2ePeerState.ENCRYPTED ->
                refusal(
                    NOT_ENCRYPTED,
                    "This conversation isn't encrypted yet.",
                )
            appSettings.mode == DeviceMode.CLIENT -> refusal(
                SyncProtocol.MessageFailed.INVALID_REQUEST,
                "Direct connection is owned by the hub phone.",
            )
            !appSettings.encryption.directExtras -> refusal(
                SyncProtocol.MessageFailed.INVALID_REQUEST,
                "Direct connection is turned off on your phone.",
            )
            appSettings.sending.carrierSafeMode -> refusal(
                SyncProtocol.MessageFailed.INVALID_REQUEST,
                "Carrier-safe mode is on, so automatic extras are paused.",
            )
            else -> null
        }
    }

    /**
     * The full known-peer set as wire frames. A peer with no
     * diagnostic entry yet (never attempted this process)
     * reads through [DirectExtrasManager.diagnosticStatus],
     * which publishes the default disconnected snapshot — so
     * the snapshot names every encrypted 1:1 peer, not only
     * the ones with a live attempt.
     */
    private suspend fun resolve(
        peers: List<com.relay.sms.data.local.db.entity.E2ePeerEntity>,
        diagnostics: Map<String, DirectExtrasManager.DiagnosticStatus>,
        appSettings: AppSettings,
    ): List<SyncProtocol.DirectState> {
        if (appSettings.mode == DeviceMode.CLIENT) return emptyList()
        val encrypted = peers
            .filter { it.state == E2ePeerState.ENCRYPTED }
            .map { it.address.canonicalPhone() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (encrypted.isEmpty()) return emptyList()
        val conversationByAddress = mutableMapOf<String, Long>()
        for (conversation in conversationDao.snapshotOneToOneConversations()) {
            val raw = PhoneAddress.list(conversation.addressesCsv)
                .singleOrNull()?.raw ?: continue
            conversationByAddress.putIfAbsent(raw.canonicalPhone(), conversation.id)
        }
        val nowMs = System.currentTimeMillis()
        return encrypted.mapNotNull { canonical ->
            val conversationId = conversationByAddress[canonical]
                ?: return@mapNotNull null
            val status = diagnostics[canonical]
                ?: directManager.get().diagnosticStatus(canonical)
            directStateFrame(
                conversationId = conversationId,
                address = canonical,
                status = status,
                directEnabled = appSettings.encryption.directExtras,
                nowMs = nowMs,
            )
        }
    }

    private fun refusal(code: String, message: String): ActionResult =
        ActionResult(ok = false, code = code, message = message)

    private companion object {
        /** `direct_retry` for a peer that is not ENCRYPTED yet. */
        const val NOT_ENCRYPTED = "not_encrypted"
    }
}

/**
 * One peer's diagnostic snapshot → its `direct_state` frame.
 * Pure, so it is unit-tested. DISCONNECTED and FAILED both
 * read as `not_connected`; while their retry-after bound is
 * still ahead they read as `reconnecting` instead, with the
 * remaining whole seconds rounded up so the last partial
 * second never reads as zero — the same mapping the phone
 * Details row's subtitle uses, in wire form. The toggle off
 * always reads `not_connected` with `direct_enabled: false`,
 * whatever the last channel state was, so a receiver hides
 * the row instead of keeping a stale connected frame.
 */
internal fun directStateFrame(
    conversationId: Long,
    address: String,
    status: DirectExtrasManager.DiagnosticStatus,
    directEnabled: Boolean,
    nowMs: Long,
): SyncProtocol.DirectState {
    val (state, retryAfterSeconds) = when {
        !directEnabled -> SyncProtocol.DirectState.NOT_CONNECTED to null
        status.state == DirectExtrasPolicy.ConnectionState.CONNECTED ->
            SyncProtocol.DirectState.CONNECTED to null
        status.state == DirectExtrasPolicy.ConnectionState.CONNECTING ->
            SyncProtocol.DirectState.CONNECTING to null
        status.retryAfterMs > nowMs ->
            SyncProtocol.DirectState.RECONNECTING to
                ((status.retryAfterMs - nowMs + 999L) / 1_000L).coerceAtLeast(1L)
        else -> SyncProtocol.DirectState.NOT_CONNECTED to null
    }
    return SyncProtocol.DirectState(
        conversationId = conversationId.toString(),
        address = address,
        state = state,
        retryAfterSeconds = retryAfterSeconds,
        directEnabled = directEnabled,
    )
}
