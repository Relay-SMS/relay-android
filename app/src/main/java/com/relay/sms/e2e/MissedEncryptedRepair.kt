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
 * is fed through the SAME [E2eReceiveManager.handleFragment] the
 * live receiver uses — same reassembly, same decrypt, same insert,
 * same notification. No crypto logic is duplicated here.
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
    @IoDispatcher private val io: CoroutineDispatcher,
) {

    /** Outcome of one [repair] run. */
    data class Result(
        /** Fragment sets fed through the live path and handled (plaintext or placeholder). */
        val repaired: Int,
        /** `false` when a provider or Room read failed — the pass must re-run. */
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
        candidates
            .groupBy { it.address to it.fragment.messageId }
            .values
            .forEach { rows ->
                // Already handled (plaintext or placeholder in Room):
                // the completing fragment's URI is mirrored.
                if (rows.any { it.telephonyUri in mirroredSet }) return@forEach
                rows.sortedBy { it.fragment.index }.forEach { row ->
                    receiveManager.handleFragment(
                        address = row.address,
                        fragment = row.fragment,
                        telephonyUri = row.telephonyUri,
                        dateMs = row.dateMs,
                        subId = row.subId,
                    )
                }
                val first = rows.first()
                if (receiveManager.isSetProcessed(first.address, first.fragment.messageId)) {
                    repaired++
                }
            }
        if (repaired > 0) {
            Timber.i("missed encrypted repair: recovered %d message(s)", repaired)
        }
        Result(repaired = repaired, complete = true)
    }
}
