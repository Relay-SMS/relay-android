/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.sms.TelephonyReader
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.model.MessageDirection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 62 — one-shot repair for encrypted messages that arrived
 * while another app was the default SMS app.
 *
 * The mechanism: decryption only happens LIVE
 * (`SmsDeliverReceiver.handleE2eFragment` →
 * [E2eReceiveManager.handleFragment]), and only when Relay is the
 * default SMS app. While another app is default, the peer's
 * ciphertext fragments still land in the system inbox (a real SMS
 * on the air) — where the other app shows them garbled, which is
 * expected ciphertext-as-plain-text, not a bug — and the bulk
 * import deliberately skips `RLY1:` bodies so gibberish never
 * surfaces as a bubble. Switching back to Relay therefore showed
 * nothing for that message: no live receiver had ever seen it,
 * and the import had skipped it.
 *
 * How it works: one provider walk ([TelephonyReader.readSmsBatched],
 * same as the import) collecting the incoming `RLY1:` rows,
 * grouped by (sender, message id); a set Room already handled is
 * skipped (any of its fragment URIs is mirrored — the live path
 * stores the completing fragment's URI on the plaintext row, or
 * on the placeholder row when decryption failed); every other set
 * WITH A SESSION (or of a kind that needs none — PRE_KEY, GROUP;
 * see the round-63 rules below) is fed through the SAME
 * [E2eReceiveManager.handleFragment] the live receiver uses — same
 * reassembly, same decrypt, same insert, same notification. No crypto
 * logic is duplicated here.
 *
 * Safety rules (each is load-bearing):
 *   - the pass only runs once the import has run (the caller —
 *     [com.relay.sms.system.startup.StartupMigrations] — gates
 *     on `mmsImportCompleted`): on a fresh install there are no
 *     sessions, so every old fragment would decrypt-fail into a
 *     placeholder; the import gate keeps the pass for installs
 *     that actually hold keys. Same empty-database trap as the
 *     round-60 MMS repair's gate.
 *   - the caller also gates on Relay being the default SMS app
 *     and on hub mode: a linked device must never hold an E2E
 *     identity, and the live path drops fragments there anyway.
 *   - [Result.complete] is `false` when any read failed: the
 *     caller only sets its once-flag on a complete pass, so a
 *     failed read retries at the next cold start.
 *
 * Round 63 — the round-62 pass stormed on a fresh install: the
 * import gate above does NOT stop it, because the import
 * completes on a fresh install too, and the old fragments in
 * the system store (from installs whose keys were wiped) all
 * decrypt-failed into a placeholder row plus a notification
 * each. Three fixes, all in this file plus
 * [E2eReceiveManager]:
 *   - SESSION GATE: a set is fed only when its sender has a
 *     stored session ([E2eSessionStore.sessionsCount] — the
 *     store canonicalizes the address, same as the decrypt
 *     path). A NORMAL 1:1 ciphertext with no session cannot
 *     decrypt by definition, so it is skipped entirely: no
 *     placeholder, no notification. Two kinds provably do NOT
 *     need a session, so the gate lets them through without
 *     one — the set is classified from its own reassembled
 *     payload ([E2eWireFormat.assemble] + `parsePayload`,
 *     never crypto): a PRE_KEY message creates its inbound
 *     session on decrypt, and a GROUP message decrypts with
 *     the sender key, not an Olm session. Without the
 *     exception the gate would drop a missed first message
 *     and missed group messages in the very switch-back
 *     scenario this repair exists for. A set whose payload
 *     cannot be classified (incomplete, corrupt) falls back
 *     to the session rule.
 *   - SILENT REPAIR FAILURES: sets are fed with
 *     `suppressDecryptFailureNotification = true`, so a
 *     repair-fed decrypt failure inserts its placeholder
 *     silently — the user cannot act on a stale ciphertext,
 *     and the popup only repeats a loss. The flag defaults
 *     to false and the live path never passes it, so live
 *     failures still notify exactly as before; a
 *     successfully decrypted repair-fed message still
 *     notifies like a live one.
 *   - RECOVERED MEANS DECRYPTED: [Result.repaired] counts
 *     only sets that decrypted ([E2eReceiveManager
 *     .isSetProcessed] now flips on a successful decrypt
 *     only). A placeholder-only handling no longer counts,
 *     and the log below can no longer claim a placeholder
 *     was recovered.
 *   - the walk collects candidates BEFORE feeding any of them:
 *     the skip decision needs the whole set's URIs, and feeding
 *     one fragment of an already-handled set would reassemble it
 *     on the last feed and re-notify. `RLY1:` rows are rare (only
 *     encrypted messages), so holding them is cheap.
 *   - provider reads run outside any Room transaction (the
 *     manager does its own writes per fragment, like the live
 *     receiver).
 *   - an incomplete set (a fragment missing from the provider)
 *     is still stored in the fragment store, where the 24 h TTL
 *     prunes it — it recovers only if the missing fragment
 *     arrives later through the live path.
 *
 * Honest limits (do not engineer around them): unrecoverable if
 * the peer deleted the garbled message in the other app (gone
 * from the system store), or if Relay's data was wiped (keys
 * gone — by design). All fragments of a message must be present
 * for reassembly.
 */
@Singleton
class MissedEncryptedRepair @Inject constructor(
    private val telephonyReader: TelephonyReader,
    private val messageDao: MessageDao,
    private val receiveManager: E2eReceiveManager,
    private val sessions: E2eSessionStore,
    @IoDispatcher private val io: CoroutineDispatcher,
) {

    /** Outcome of one [repair] run. */
    data class Result(
        /** Fragment sets fed through the live path that DECRYPTED (a placeholder-only set does not count). */
        val repaired: Int,
        /** `false` when a provider, Room, or session read failed — the pass must re-run. */
        val complete: Boolean,
    )

    private data class Candidate(
        val address: String,
        val telephonyUri: String,
        val dateMs: Long,
        val subId: Int?,
        val fragment: E2eWireFormat.Fragment,
    )

    suspend fun repair(): Result = withContext(io) {
        val mirrored = runCatching {
            messageDao.listMirroredTelephonyUrisIncludingVault()
        }.getOrNull() ?: return@withContext Result(repaired = 0, complete = false)
        val mirroredSet = mirrored.toHashSet()
        val candidates = ArrayList<Candidate>()
        val walked = runCatching {
            telephonyReader.readSmsBatched(pageSize = 1000) { page ->
                page.forEach { row ->
                    if (row.direction != MessageDirection.INCOMING) return@forEach
                    if (!row.body.startsWith(E2eWireFormat.MAGIC)) return@forEach
                    val fragment = E2eWireFormat.parseFragment(row.body) ?: return@forEach
                    val uri = row.telephonyUri ?: return@forEach
                    candidates += Candidate(row.address, uri, row.date, row.subId, fragment)
                }
            }
        }.isSuccess
        if (!walked) return@withContext Result(repaired = 0, complete = false)
        var repaired = 0
        var skippedNoSession = 0
        // One session lookup per sender, cached for the run: the
        // gate is per peer, not per set. A lookup failure makes
        // the whole pass incomplete (it retries at the next cold
        // start) rather than silently skipping sets that might
        // have decrypted — a failed read must never consume the
        // once-flag, same contract as the provider/Room reads.
        val sessionByAddress = HashMap<String, Boolean>()
        for (rows in candidates.groupBy { it.address to it.fragment.messageId }.values) {
            val sorted = rows.sortedBy { it.fragment.index }
            when (decideFeed(sorted, mirroredSet, sessionByAddress)) {
                FeedDecision.ALREADY_HANDLED -> Unit
                FeedDecision.INCOMPLETE -> return@withContext Result(repaired = 0, complete = false)
                FeedDecision.SKIP_NO_SESSION -> skippedNoSession++
                FeedDecision.FEED -> {
                    val first = sorted.first()
                    sorted.forEach { row ->
                        receiveManager.handleFragment(
                            address = row.address,
                            fragment = row.fragment,
                            telephonyUri = row.telephonyUri,
                            dateMs = row.dateMs,
                            subId = row.subId,
                            suppressDecryptFailureNotification = true,
                        )
                    }
                    if (receiveManager.isSetProcessed(first.address, first.fragment.messageId)) {
                        repaired++
                    }
                }
            }
        }
        if (repaired > 0) {
            Timber.i("missed encrypted repair: recovered %d message(s)", repaired)
        }
        if (skippedNoSession > 0) {
            Timber.i("missed encrypted repair: skipped %d set(s) with no session", skippedNoSession)
        }
        Result(repaired = repaired, complete = true)
    }

    /**
     * Round 63 — whether a candidate set is fed through the live
     * path. The `when` in [repair] dispatches on this instead of
     * the loop carrying two `continue`s (Detekt
     * LoopWithTooManyJumpStatements caps a loop at one jump).
     */
    private enum class FeedDecision {
        /** Already handled (plaintext or placeholder in Room): skip silently. */
        ALREADY_HANDLED,

        /** No session and not recoverable without one: skip, counted for the log. */
        SKIP_NO_SESSION,

        /** A session read failed: the whole pass is incomplete. */
        INCOMPLETE,

        /** Feed the set through [E2eReceiveManager.handleFragment]. */
        FEED,
    }

    private suspend fun decideFeed(
        sorted: List<Candidate>,
        mirroredSet: Set<String>,
        sessionByAddress: HashMap<String, Boolean>,
    ): FeedDecision {
        // Already handled (plaintext or placeholder in Room):
        // the completing fragment's URI is mirrored.
        if (sorted.any { it.telephonyUri in mirroredSet }) return FeedDecision.ALREADY_HANDLED
        val first = sorted.first()
        // Session lookup, cached per sender for the run (see the
        // cache comment in [repair]).
        var hasSession = sessionByAddress[first.address]
        if (hasSession == null) {
            hasSession = runCatching { sessions.sessionsCount(first.address) > 0 }.getOrNull()
                ?: return FeedDecision.INCOMPLETE
            sessionByAddress[first.address] = hasSession
        }
        // Round 63 — no session, no feed: a NORMAL ciphertext
        // from this peer cannot decrypt, and feeding it would
        // only mint another placeholder + notification (the
        // round-62 storm). PRE_KEY and GROUP sets are the two
        // exceptions — they do not need a session (see the
        // class KDoc) — and an unclassifiable set falls back
        // to the session rule.
        return if (!hasSession && !isRecoverableWithoutSession(sorted)) {
            FeedDecision.SKIP_NO_SESSION
        } else {
            FeedDecision.FEED
        }
    }

    /**
     * Round 63 — whether a complete set can decrypt WITHOUT a
     * stored session, from its own reassembled payload alone
     * (wire-format parsing, never crypto): a PRE_KEY message
     * creates its inbound session when it decrypts, and a GROUP
     * message decrypts with the sender key, not an Olm session.
     * Returns false for an incomplete or corrupt set — those fall
     * back to the session rule in [repair].
     */
    private fun isRecoverableWithoutSession(sortedRows: List<Candidate>): Boolean {
        val payload = runCatching {
            E2eWireFormat.parsePayload(E2eWireFormat.assemble(sortedRows.map { it.fragment }))
        }.getOrNull() ?: return false
        return payload.message.type == OlmMessageType.PRE_KEY ||
            payload.message.type == OlmMessageType.GROUP
    }
}
