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
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.purge.MS_PER_DAY
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The saved-contacts auto-probe sweep (Kristin, 2026-12-05): while
 * "Find Relay contacts automatically" is ON, Relay gradually checks
 * the saved contacts the user has actually talked to recently —
 * 1:1 conversations active in the last [RECENT_WINDOW_MS] — instead
 * of only probing on thread open / send. Temporary numbers never
 * qualify: the address must be a real phone number AND a saved
 * contact, so short codes, one-time senders, and unsaved numbers
 * are skipped. Vault conversations are excluded.
 *
 * Rate limiting is threefold: one probe per sweep run, runs
 * staggered minutes apart by the worker chain, and every probe
 * still passes the ordinary automatic gates (discovery toggle,
 * 3-per-30-days budget with 24-hour spacing, blocked/invalid,
 * already-ENCRYPTED) inside [E2eProbeManager.probeForSweep] — so a
 * connected contact is never probed again and the sweep stops
 * once everyone recent is connected or budget-gated. Data SMS
 * only: the sweep never sends a visible `RLYH:` text to a contact
 * who may not run Relay. Hub only; a linked device never probes.
 */
@Singleton
class AutoProbeSweep @Inject constructor(
    private val conversationDao: ConversationDao,
    private val contacts: ContactRepository,
    private val probeManager: E2eProbeManager,
    private val settings: AppSettingsSource,
) {

    /** What the worker chain should do after one sweep run. */
    sealed interface Outcome {
        /** Nothing left to check; the chain stops. */
        data object Done : Outcome

        /** Run again after [delayMinutes] (stagger / recheck). */
        data class Next(val delayMinutes: Long) : Outcome
    }

    /**
     * One sweep step: probes at most ONE eligible contact (the
     * most recently active one the gates accept). Per-peer gate
     * refusals (already connected, budget, blocked) move on to the
     * next candidate in the same run — no SMS was sent for them.
     */
    suspend fun runOnce(now: Long = System.currentTimeMillis()): Outcome {
        val snapshot = settings.hydratedOrNull()
        val enabled = snapshot != null &&
            snapshot.mode == DeviceMode.HUB &&
            snapshot.encryption.autoDiscoverRelayContacts
        if (!enabled || snapshot == null) return Outcome.Done
        val own = snapshot.sending.userMsisdn
            ?.takeIf { it.isNotBlank() }
            ?.canonicalPhone()
        val candidates = candidateAddresses(
            conversationDao.snapshotAllNonVault(),
            now,
            own,
        )
        var sawCandidate = false
        var outcome: Outcome? = null
        var index = 0
        while (outcome == null && index < candidates.size) {
            val address = candidates[index]
            index++
            // Saved contacts only — an unsaved/temporary number is
            // never probed, however recent the conversation.
            if (contacts.lookupByPhone(address) != null) {
                sawCandidate = true
                val result = probeManager.probeForSweep(address, snapshot.sending.defaultSubId)
                outcome = when (result) {
                    is ProbeResult.Sent -> Outcome.Next(STAGGER_MINUTES)
                    is ProbeResult.Gated ->
                        if (result.reason == ProbeGate.DiscoveryOff) Outcome.Done else null
                    ProbeResult.SendFailed -> Outcome.Next(RETRY_MINUTES)
                }
            }
        }
        // Candidates exist but every one is connected or
        // budget-gated: recheck in a day (a peer may connect, a
        // budget window may open, a conversation may go recent).
        // No candidates at all: stop until the next kick.
        return outcome
            ?: if (sawCandidate) Outcome.Next(RECHECK_MINUTES) else Outcome.Done
    }

    companion object {
        /** Conversations active within this window qualify. */
        const val RECENT_WINDOW_MS: Long = 30 * MS_PER_DAY

        /** Minutes between sweep probes while candidates remain. */
        const val STAGGER_MINUTES: Long = 3L

        /** Minutes before retrying after a radio refusal. */
        const val RETRY_MINUTES: Long = 30L

        /** Minutes before rechecking an all-gated candidate set. */
        const val RECHECK_MINUTES: Long = 24 * 60L

        /**
         * The sweep's candidate addresses from [conversations]:
         * non-vault 1:1 conversations active within
         * [RECENT_WINDOW_MS] of [now], real phone numbers only,
         * never our own number, deduped by canonical form, most
         * recently active first. Saved-contact filtering happens
         * in [runOnce] (it needs the contacts provider).
         */
        fun candidateAddresses(
            conversations: List<ConversationEntity>,
            now: Long,
            ownCanonical: String?,
        ): List<String> = conversations
            .filter { !it.inVault && now - it.lastMessageAt in 0..RECENT_WINDOW_MS }
            .sortedByDescending { it.lastMessageAt }
            .mapNotNull { conversation ->
                PhoneAddress.list(conversation.addressesCsv)
                    .map { it.raw }
                    .singleOrNull()
            }
            .filter { E2eProbePolicy.isProbeableAddress(it) }
            .filter { ownCanonical == null || it.canonicalPhone() != ownCanonical }
            .distinctBy { it.canonicalPhone() }
    }
}
