/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.carrier.EncryptedSmsCounter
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
 *   - [Result.complete] is `false` when a provider or Room
 *     read failed: the caller only sets its once-flag on a
 *     complete pass, so a failed read retries at the next cold
 *     start. Round 70 — a per-sender SESSION lookup failure no
 *     longer aborts the pass: it skips only that sender's sets
 *     (see [decideFeed]), so one bad sender cannot block the
 *     once-flag for everyone.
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
 *   - SILENT REPAIR FAILURES: a repair-fed decrypt failure
 *     inserts its placeholder silently — the user cannot act
 *     on a stale ciphertext, and the popup only repeats a loss.
 *     Round 67 made decrypt failures silent on EVERY path
 *     (live and repair-fed alike), so there is no flag to pass
 *     anymore; a successfully decrypted repair-fed message still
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
 * Round 70 — two changes:
 *   - REPAIR-FED FAILURES MINT NO PLACEHOLDER: the sets are fed
 *     with `fromRepair = true` (see [E2eReceiveManager
 *     .handleFragment]), so a decrypt failure creates no row
 *     (and, since 2026-12-17, fires no rescue re-probe either:
 *     background repair never emits automatic traffic) — the old sets are re-fed on every cold
 *     start until the once-flag is set, and a stale session
 *     made each re-feed mint another bubble for a message that
 *     never arrived.
 *   - A per-sender session-lookup failure skips only that
 *     sender's sets instead of aborting the whole pass (the old
 *     INCOMPLETE), so one bad sender no longer blocks the
 *     once-flag for everyone. The address is logged, and the
 *     provider/Room reads still abort the pass when they fail.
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
    // Persisted per-set repair-attempt clocks (2026-12-17):
    // a set whose repair feed failed mints no placeholder, so
    // it is never mirrored and was re-fed on every pass —
    // every resume while a keyless pending media row existed.
    // Nullable for hand-built tests (in-memory clock); Hilt
    // provides the shared persisted instance.
    signalClock: AutomaticSignalClock? = null,
    // Diagnostics repair stats (2026-12-17): every pass
    // records runs/attempted/recovered/failed and the SMS
    // segments dispatched while it fed its sets (must stay
    // 0 — repair is local decrypt only). Nullable for
    // hand-built tests; Hilt provides the shared counter.
    private val smsCounter: EncryptedSmsCounter? = null,
) {

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    /** Outcome of one [repair] run. */
    data class Result(
        /** Fragment sets fed through the live path that DECRYPTED (a placeholder-only set does not count). */
        val repaired: Int,
        /**
         * `false` when a provider or Room read failed — the pass
         * must re-run. Round 70: a per-sender session-lookup
         * failure no longer makes the pass incomplete (that
         * sender's sets are skipped instead).
         */
        val complete: Boolean,
    )

    private data class Candidate(
        val address: String,
        val telephonyUri: String,
        val dateMs: Long,
        val subId: Int?,
        val fragment: E2eWireFormat.Fragment,
    )

    suspend fun repair(afterTelephonyId: Long? = null): Result = withContext(io) {
        val mirrored = runCatching {
            messageDao.listMirroredTelephonyUrisIncludingVault()
        }.onFailure {
            // Round 70 — log the cause: an incomplete pass
            // re-runs at the next cold start, and a silent
            // failure here used to look like "nothing to repair".
            Timber.w(it, "missed encrypted repair: mirrored-uri read failed, pass incomplete")
        }.getOrNull() ?: return@withContext incompleteResult()
        val mirroredSet = mirrored.toHashSet()
        val candidates = ArrayList<Candidate>()
        val walked = runCatching {
            telephonyReader.readSmsBatched(pageSize = 1000) { page ->
                page.forEach { row ->
                    if (row.direction != MessageDirection.INCOMING) return@forEach
                    if (!row.body.startsWith(E2eWireFormat.MAGIC)) return@forEach
                    val fragment = E2eWireFormat.parseFragment(row.body) ?: return@forEach
                    val uri = row.telephonyUri ?: return@forEach
                    // Strict switch-back rule (Kristin,
                    // 2026-12-17): only provider rows that
                    // landed after Relay lost the default role
                    // are new. Historical RLY1 sets are never
                    // re-attempted merely because Relay became
                    // default again.
                    val telephonyId = uri.substringAfterLast('/').toLongOrNull()
                    if (afterTelephonyId != null &&
                        (telephonyId == null || telephonyId <= afterTelephonyId)
                    ) {
                        return@forEach
                    }
                    candidates += Candidate(row.address, uri, row.date, row.subId, fragment)
                }
            }
        }.onFailure {
            Timber.w(it, "missed encrypted repair: provider walk failed, pass incomplete")
        }.isSuccess
        if (!walked) return@withContext incompleteResult()
        var repaired = 0
        var fed = 0
        var skippedNoSession = 0
        var skippedLookupFailed = 0
        // One session lookup per sender, cached for the run: the
        // gate is per peer, not per set. Round 70 — a lookup
        // failure skips only THAT sender's sets (see
        // [decideFeed]): one bad sender no longer blocks the
        // once-flag for everyone, and the pass still completes.
        // A failed provider/Room read still aborts the whole
        // pass (above) — those must never consume the once-flag.
        val sessionByAddress = HashMap<String, Boolean>()
        for (rows in candidates.groupBy { it.address to it.fragment.messageId }.values) {
            val sorted = rows.sortedBy { it.fragment.index }
            val decision = decideFeed(sorted, mirroredSet, sessionByAddress)
            // One repair decision per set, ever. Stamp skips
            // as well as feeds: no-session and lookup-failed
            // sets previously had no stamp, so every pass
            // recounted the same historical sets as attempted
            // and failed (1,015 attempts, 0 recovered).
            if (decision != FeedDecision.ALREADY_HANDLED &&
                decision != FeedDecision.SKIP_ALREADY_ATTEMPTED
            ) {
                clock.put(
                    repairAttemptKey(sorted.first()),
                    AutomaticSignalClock.Entry(System.currentTimeMillis()),
                )
            }
            when (decision) {
                FeedDecision.ALREADY_HANDLED -> Unit
                FeedDecision.SKIP_NO_SESSION -> skippedNoSession++
                FeedDecision.SKIP_LOOKUP_FAILED -> skippedLookupFailed++
                FeedDecision.SKIP_ALREADY_ATTEMPTED -> Unit
                FeedDecision.FEED -> {
                    fed++
                    val first = sorted.first()
                    smsCounter?.beginRepairFeed()
                    try {
                        sorted.forEach { row ->
                            receiveManager.handleFragment(
                                address = row.address,
                                fragment = row.fragment,
                                telephonyUri = row.telephonyUri,
                                dateMs = row.dateMs,
                                subId = row.subId,
                                fromRepair = true,
                            )
                        }
                    } finally {
                        smsCounter?.endRepairFeed()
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
        if (skippedLookupFailed > 0) {
            Timber.i(
                "missed encrypted repair: skipped %d set(s) whose session lookup failed",
                skippedLookupFailed,
            )
        }
        // Attempted means actually fed to decrypt. Sets
        // skipped for no session / lookup failure were never
        // attempted; counting them made historical sets read
        // as 1,015 failed repairs. A pass with nothing new
        // fed is not a Diagnostics repair run at all.
        if (fed > 0) {
            smsCounter?.recordRepairRun(
                attempted = fed.toLong(),
                recovered = repaired.toLong(),
                failed = (fed - repaired).toLong(),
                smsSegments = 0L,
            )
        }
        Result(repaired = repaired, complete = true)
    }

    /** A failed read attempted nothing and records no run. */
    private fun incompleteResult(): Result =
        Result(repaired = 0, complete = false)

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

        /**
         * Round 70 — a session read failed for this sender: skip
         * only this sender's sets, counted for the log. The pass
         * still completes (the once-flag is set) — one bad sender
         * no longer blocks every other sender's repair, and the
         * failure is logged with the address in [decideFeed]
         * instead of silently aborting the pass.
         */
        SKIP_LOOKUP_FAILED,

        /** Feed the set through [E2eReceiveManager.handleFragment]. */
        FEED,

        /** This set already had its one repair decision. */
        SKIP_ALREADY_ATTEMPTED,
    }

    private fun repairAttemptKey(first: Candidate): String =
        "repair-set:${first.address.canonicalPhone()}:${first.fragment.messageId}"

    private suspend fun decideFeed(
        sorted: List<Candidate>,
        mirroredSet: Set<String>,
        sessionByAddress: HashMap<String, Boolean>,
    ): FeedDecision {
        // Already handled (plaintext or placeholder in Room):
        // the completing fragment's URI is mirrored.
        if (sorted.any { it.telephonyUri in mirroredSet }) return FeedDecision.ALREADY_HANDLED
        val first = sorted.first()
        // 2026-12-17 — a set whose repair feed already failed
        // within the day is not re-fed: it mints no placeholder,
        // so it is never mirrored, and re-feeding it on every
        // pass (every resume while a keyless pending media row
        // exists) re-ran the decrypt — and, before the
        // repair-fed re-probe was removed, sent a rescue probe
        // per peer per pass. A session that heals later is
        // picked up by the next day's pass or the thread-open
        // kept-ciphertext retry.
        if (clock.get(repairAttemptKey(first)) != null) {
            return FeedDecision.SKIP_ALREADY_ATTEMPTED
        }
        // Session lookup, cached per sender for the run (see the
        // cache comment in [repair]).
        var hasSession = sessionByAddress[first.address]
        if (hasSession == null) {
            // Round 70 — a per-sender lookup failure skips only
            // this sender's sets instead of aborting the pass:
            // one bad sender must not block the once-flag for
            // everyone. The address is logged so a persistently
            // failing sender is visible instead of silent.
            hasSession = runCatching { sessions.sessionsCount(first.address) > 0 }
                .onFailure {
                    Timber.w(
                        it,
                        "missed encrypted repair: session lookup failed for %s, skipping that sender",
                        first.address,
                    )
                }
                .getOrNull() ?: return FeedDecision.SKIP_LOOKUP_FAILED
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
