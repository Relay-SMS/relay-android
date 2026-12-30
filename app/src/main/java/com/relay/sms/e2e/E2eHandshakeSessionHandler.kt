/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.repository.ReplyTargetResolver
import com.relay.sms.data.repository.resolveIncomingReply
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.reply.E2eReplyEnvelope
import com.relay.sms.domain.reply.ReplyQuote
import timber.log.Timber
import java.util.Base64
import com.relay.sms.data.local.db.entity.E2ePeerState as StoredPeerState

/**
 * The session-establishment half of [E2eHandshakeHandler], split
 * out in round 74: that class is at Detekt's `LargeClass` ceiling,
 * and this half — the probe / bundle exchange (design §2.3), the
 * key-change event (§4.4), and the retry of kept ciphertext
 * against the current sessions (§4.4 step 3) — is one coherent
 * concern: everything that creates or re-establishes an outbound
 * session.
 *
 * - **Probe received** → record the peer's identity keys, reply with a
 *   bundle (our identity keys + one one-time key), rate-limited to one
 *   bundle per sender per day. A probe from a known peer with
 *   DIFFERENT identity keys is a key-change event (design §4.4): the
 *   verified flag clears and a KEY_CHANGED notice is recorded.
 *   Round 47 — a MANUAL probe (flag bit, [E2eHandshake]) bypasses
 *   the rate limit: the sender's user tapped Retry, and the whole
 *   point of the tap is to get a bundle back now. Automatic probes
 *   are never marked manual, so the limit still guards against
 *   probe spam — and a successful manual bundle send still
 *   consumes the limit, so the next automatic probe is gated.
 * - **Bundle received** → create the outbound session, flip the peer
 *   to ENCRYPTED, record the ACTIVATED notice when the thread's latest
 *   status is not already "activated" ([E2eNoticeStore.recordActivated]
 *   — a re-establishment after an "Encryption ended" notice earns a
 *   fresh one). First reply wins (§2.4 dual-install): a bundle identical
 *   to one already used (same keys + a live current session) is ignored
 *   — but only while already ENCRYPTED (round 70): after a DEACTIVATED
 *   teardown the session survives while the state does not, so the
 *   same bundle is the re-establishment, not a duplicate. A bundle
 *   answering a recent decrypt-failure rescue probe is likewise the
 *   re-establishment (the rescue preserves ENCRYPTED, so the state
 *   alone cannot tell it apart from a duplicate).
 *   A bundle with different keys from a known peer is a key change: the
 *   new session becomes current, the old one stays as a fallback, and kept
 *   ciphertext is retried. Round 48 — the bundle's arrival channel is
 *   recorded ([E2ePeerRepository.recordHandshakeChannel]) and our
 *   media-capability declaration goes out
 *   ([E2eMediaCapabilityManager.announceNow]): the session exists now,
 *   so the declaration has something to advertise.
 *
 * Round 48 — the handshake channel is recorded per peer: a bundle
 * arriving on a channel proves our probe reached them on it, and a
 * probe arriving while not yet ENCRYPTED means our bundle reply goes
 * out on that channel (the session establishment proves it arrived).
 * A probe arriving for an already-ENCRYPTED peer does NOT overwrite
 * it — a later exchange on another channel must not displace the
 * proven one.
 *
 * Built from the handler's own dependencies, so the handler's
 * constructor — and every hand-constructed handler in the tests —
 * is unchanged (the [LastViewedReceiver] precedent).
 */
internal class E2eHandshakeSessionHandler(
    private val peers: E2ePeerRepository,
    private val sessions: dagger.Lazy<E2eSessionStore>,
    private val accountManager: dagger.Lazy<E2eAccountManager>,
    private val crypto: dagger.Lazy<E2eCrypto>,
    private val decryptor: E2eSessionDecryptor,
    private val notices: E2eNoticeStore,
    private val dataSmsSender: E2eDataSmsSender,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val phoneIdentity: PhoneIdentity,
    private val recorder: E2eFailureRecorder,
    private val mediaCapability: E2eMediaCapabilityManager,
    private val groupSessions: E2eGroupSessionManager,
    private val activatedNotifier: com.relay.sms.system.notifications.E2eActivatedNotifier? = null,
    private val autoFallback: E2eAutoFallback? = null,
    private val profileSender: ProfileSender? = null,
    private val signalClock: AutomaticSignalClock? = null,
) {

    suspend fun handleProbe(
        address: String,
        probe: E2eHandshake.HandshakePacket.Probe,
        subId: Int?,
        now: Long,
        channel: HandshakeChannel,
    ): Boolean {
        // Round 42 diagnostic — the inbound path is Timber-only,
        // and Timber is a no-op in release builds, so without this
        // entry a received probe is invisible on device. Fires
        // past the client-mode gate (E2eDataSmsGate) and the decode
        // + blocked checks, so it means "a probe reached the
        // handler". No keys, no payload — the address names the
        // sender, which is the whole question when a handshake
        // fails.
        recorder.recordEvent("e2e-probe-received", "Probe received from $address; replying with a bundle.")
        val peer = peers.getPeer(address)
        val curveB64 = Base64.getEncoder().encodeToString(probe.curveKey)
        val edB64 = Base64.getEncoder().encodeToString(probe.edKey)
        if (keysChanged(peer, curveB64, edB64)) {
            onKeyChanged(address, peer?.verified == true, now)
        }
        peers.recordKeys(address, curveB64, edB64, now)
        // The exchange is in flight — unless we are already ENCRYPTED
        // (a key change keeps the state, §4.4 step 3).
        if (peer?.state != StoredPeerState.ENCRYPTED) {
            peers.setState(address, StoredPeerState.PROBING, now)
            // Round 48 — record the probe's arrival channel: our
            // bundle reply goes out on it, and the session
            // establishment proves it arrived — so the channel is
            // the proven one for our declaration later. Skipped
            // for an already-ENCRYPTED peer (see the class KDoc).
            peers.recordHandshakeChannel(address, channel, now)
        }
        // Rate limit: at most one bundle per sender per day (§2.3).
        // The keys above are recorded regardless — only the reply is
        // gated, so a re-probe tomorrow still finds fresh keys.
        // Round 47 — a MANUAL probe bypasses the limit: the
        // sender's user tapped Retry, and the tap is pointless if
        // the reply is still gated (the retry failed unless both
        // phones reset timing first). Automatic probes are never
        // marked manual, so the limit still guards against probe
        // spam. The limit is still CONSUMED on a successful manual
        // bundle send (recordBundleReply below), so the next
        // automatic probe is still gated.
        val bundleGateReason = when {
            probe.manual && manualBundleCapReached(address, now) ->
                "Manual-flagged bundle reply capped for $address " +
                    "(max $MAX_MANUAL_BUNDLE_REPLIES_PER_DAY per sender per day, " +
                    "one per ${MANUAL_BUNDLE_MIN_SPACING_MS / 60_000} minutes)."
            !probe.manual &&
                !E2eProbePolicy.canReplyWithBundle(peer?.lastBundleReplyAt, now) ->
                "Bundle reply rate-limited for $address (one per sender per day)."
            else -> null
        }
        if (bundleGateReason != null) {
            Timber.i("E2E: bundle reply gated")
            // Without this entry, "probe received but no
            // bundle-sent and no failure" is ambiguous — with it,
            // every outcome is separable.
            recorder.recordEvent("e2e-bundle-rate-limited", bundleGateReason)
            return true
        }
        val account = accountManager.get()
        val oneTimeKey = account.nextOneTimeKey() ?: run {
            // The pool is empty (a previous reply published the batch):
            // top it up and take a key from the fresh batch.
            account.generateOneTimeKeys()
            account.nextOneTimeKey()
        } ?: run {
            // Still empty after the top-up — the pool is exhausted
            // and no bundle can be built. Timber-only here would
            // hide it in release builds: the probe arrived, the
            // rate limit passed, and still no reply went out.
            recorder.recordEvent(
                "e2e-onetime-key-exhausted",
                "No one-time key available for $address after topping up the pool; no bundle sent.",
            )
            return false
        }
        val keys = account.identityKeys()
        val bundle = E2eHandshake.encodeBundle(keys.curve25519, keys.ed25519, oneTimeKey)
        // Round 45 — the bundle reply follows the probe's arrival
        // channel: a probe that arrived by text is answered by text
        // (that channel is proven to reach the prober), a probe by
        // data SMS by data SMS. Same kind tag either way.
        val sent = when (channel) {
            HandshakeChannel.DATA_SMS -> dataSmsSender.sendDataMessage(
                address = address,
                subId = subId,
                port = E2eHandshake.E2E_DATA_SMS_PORT,
                data = bundle,
                kind = DataSmsKind.BUNDLE,
            )
            HandshakeChannel.TEXT_SMS -> dataSmsSender.sendTextMessage(
                address = address,
                subId = subId,
                text = E2eHandshakeSms.encode(bundle),
                kind = DataSmsKind.BUNDLE,
            )
        }
        // Record the reply ONLY after the bundle SMS went out — a
        // failed send must not consume the day's reply.
        if (!sent) return false
        peers.recordBundleReply(address, now)
        if (probe.manual) recordManualBundleReply(address, now)
        // Round 58 — the automatic fallback: a bundle reply means
        // their probe reached us and we answered, so if the session
        // never establishes (their data SMS drop), the fallback
        // fires ~10 seconds from now. Arming is the handler's job
        // because only it knows a bundle reply went out; the worker
        // re-checks the gate at run time before sending anything.
        autoFallback?.schedule(address)
        // Handing a key out published the whole batch: top the pool
        // back up (and re-save the Account pickle).
        account.generateOneTimeKeys()
        Timber.i("E2E: bundle reply sent")
        recorder.recordEvent("e2e-bundle-sent", "Bundle reply sent to $address.")
        return true
    }

    /**
     * Manual-flagged bundle cap (2026-12-17, tightened
     * 2026-12-18): the manual flag bypasses the one-per-day
     * automatic limit (user Retry, rescue, evidence, fallback
     * all carry it — and so does an old build's automatic
     * re-probe bug), which left bundle replies unbounded if
     * manual-flagged probes kept arriving. Kristin idle
     * 2026-12-18: Bundle replies 5 + Profile 5 with no
     * conversation open and her own Probes 0 — a third Relay
     * phone's manual-flagged probes were spending her SMS,
     * one bundle (and a paired profile ack) at a time, up to
     * the old 5/day cap. The receiver cannot tell a genuine
     * user Retry from an automatic manual-flagged probe, so
     * the bound is on replies: at most
     * [MAX_MANUAL_BUNDLE_REPLIES_PER_DAY] per sender per
     * rolling day AND at least [MANUAL_BUNDLE_MIN_SPACING_MS]
     * between manual replies to one sender, persisted in
     * [signalClock] (entry stamp = window start, count =
     * replies in it, atMs = last reply). The first manual
     * reply is always immediate; only repeats wait, so a
     * genuine Retry whose bundle was lost is answered on a
     * later tap instead of drawing a bundle every few
     * minutes. No clock wired (hand-built tests) = no cap,
     * as before.
     */
    private fun manualBundleCapReached(address: String, now: Long): Boolean {
        val entry = signalClock?.get(manualBundleKey(address)) ?: return false
        val capped = now - entry.stamp < MANUAL_BUNDLE_WINDOW_MS &&
            entry.count >= MAX_MANUAL_BUNDLE_REPLIES_PER_DAY
        val tooSoon = now - entry.atMs < MANUAL_BUNDLE_MIN_SPACING_MS
        return capped || tooSoon
    }

    private fun recordManualBundleReply(address: String, now: Long) {
        val clock = signalClock ?: return
        val key = manualBundleKey(address)
        val entry = clock.get(key)
        val inWindow = entry != null && now - entry.stamp < MANUAL_BUNDLE_WINDOW_MS
        clock.put(
            key,
            AutomaticSignalClock.Entry(
                atMs = now,
                count = if (inWindow) entry.count + 1 else 1,
                stamp = if (inWindow) entry.stamp else now,
            ),
        )
    }

    private fun manualBundleKey(address: String): String =
        "bundle-manual:" + address.canonicalPhone()

    suspend fun handleBundle(
        address: String,
        bundle: E2eHandshake.HandshakePacket.Bundle,
        subId: Int?,
        now: Long,
        channel: HandshakeChannel,
    ): Boolean {
        val peer = peers.getPeer(address)
        val wasEncrypted = peer?.state == StoredPeerState.ENCRYPTED
        val curveB64 = Base64.getEncoder().encodeToString(bundle.curveKey)
        val edB64 = Base64.getEncoder().encodeToString(bundle.edKey)
        // Round 48 — the bundle arrived on this channel, so our
        // probe reached them on it: the channel is proven for our
        // outbound handshake packets, and the declaration reuses
        // it. Recorded before the duplicate check: a duplicate
        // bundle is still proof the channel works.
        peers.recordHandshakeChannel(address, channel, now)
        // First reply wins (§2.4 dual-install): a bundle identical to
        // the one that already built our current session is the second
        // install answering the same probe — ignore it. Round 70 —
        // only when we are already ENCRYPTED: a bundle is a redundant
        // duplicate only then. When our state is not ENCRYPTED — e.g.
        // after a DEACTIVATED teardown that kept the session (the
        // teardown writes only the peer row, never the session store)
        // — the bundle is the re-establishment we need, so it falls
        // through to the normal path below instead of being ignored.
        // Rescue window: a bundle answering a recent decrypt-failure
        // rescue probe is likewise the re-establishment, even with
        // the same identity keys and a live (desynced) session — the
        // rescue preserves ENCRYPTED, so without this the fresh
        // bundle was ignored as a duplicate and healing dead-ended.
        val rescueWindow = peer?.lastProbeAt?.let { now - it in 0..RESCUE_BUNDLE_WINDOW_MS }
            ?: false
        val duplicateBundle = wasEncrypted && !rescueWindow &&
            !keysChanged(peer, curveB64, edB64)
        if (duplicateBundle && sessions.get().currentSessionId(address) != null) {
            Timber.i("E2E: duplicate bundle ignored (first reply wins)")
            recorder.recordEvent(
                "e2e-bundle-received",
                "Bundle received from $address; duplicate ignored (first reply wins); " +
                    "session created: no; state flipped to ENCRYPTED: no.",
            )
            return true
        }
        val identityChanged = keysChanged(peer, curveB64, edB64)
        if (identityChanged) {
            onKeyChanged(address, peer?.verified == true, now)
        }
        peers.recordKeys(address, curveB64, edB64, now)
        // The Account must be loaded before creating a session (and a
        // first E2E use creates it here). A throw here used to
        // propagate to the receiver's Timber-only catch — invisible
        // in release builds, and indistinguishable in the log from
        // "no bundle ever arrived". Record it visibly instead.
        val accountError = runCatching { accountManager.get().ensureAccount() }.exceptionOrNull()
        if (accountError is kotlinx.coroutines.CancellationException) throw accountError
        if (accountError != null) {
            recorder.recordEvent(
                "e2e-bundle-received",
                "Bundle received from $address; session created: no; " +
                    "state flipped to ENCRYPTED: no; account load failed.",
            )
            recorder.recordEvent(
                "e2e-account-load-failed",
                "Account load failed for $address " +
                    "(${accountError.javaClass.simpleName}); no session created.",
            )
            return false
        }
        val sessionId = runCatching {
            crypto.get().createOutboundSession(bundle.curveKey, bundle.oneTimeKey)
        }.getOrElse {
            recorder.recordEvent(
                "e2e-bundle-received",
                "Bundle received from $address; session created: no; " +
                    "state flipped to ENCRYPTED: no; session creation failed.",
            )
            recorder.recordEvent(
                "e2e-session-create-failed",
                "Outbound session creation failed for $address " +
                    "(${it.javaClass.simpleName}); peer stays ${peer?.state ?: "unknown"}.",
            )
            // Round 58 — the automatic fallback: their bundle
            // arrived (proof they run Relay — the keys are in the
            // peer row) but no session could be created, so the
            // handshake is stalled with the evidence already in
            // place. Arm the 10-second check: the fallback probe
            // (regular SMS) can restart the exchange where data
            // SMS failed. Not armed on account-load failure (the
            // account itself is broken, so no probe could be sent)
            // or on a duplicate bundle (the session already
            // exists).
            autoFallback?.schedule(address)
            Timber.w(it, "E2E: outbound session creation failed")
            return false
        }
        // The new session becomes current; the old one, if any, stays
        // as a fallback for late messages (§4.2).
        sessions.get().saveNewSession(address, sessionId, now)
        peers.setState(address, StoredPeerState.ENCRYPTED, now)
        recorder.recordEvent(
            "e2e-bundle-received",
            "Bundle received from $address; session created: yes; " +
                "state flipped to ENCRYPTED: ${!wasEncrypted}; duplicate: no.",
        )
        conversationIdForAddress(address)?.let { conversationId ->
            // Round 57 — "[Name] is on Relay!": only a genuinely
            // NEW activation (first establishment, or a
            // re-establishment after DEACTIVATED) earns the popup —
            // [E2eNoticeStore.recordActivated] owns that rule and
            // says so by returning true.
            if (notices.recordActivated(conversationId, now)) {
                activatedNotifier?.notifyActivated(address, conversationId)
            }
        }
        Timber.i("E2E: peer state -> ENCRYPTED (bundle received)")
        retryDecryptFailed(address)
        // A rescue re-establishment (already ENCRYPTED, same
        // identity keys) is not a first connect: the peer
        // already holds our capability declaration and
        // profile, so both announce only when changed /
        // not yet announced — unconditional re-declares here
        // spent Handshake + Profile segments on every rescue
        // (2026-12-17). The same holds for a re-establishment
        // after a DEACTIVATED teardown (Kristin, 2026-12-29:
        // partner sent one plain text from another profile,
        // reconnect cost 5 segments): the teardown flips only
        // the peer state, so the announced/capable flags and
        // the stored identity keys survive, and a bundle with
        // those same keys proves the peer still holds our
        // declaration — announceNow spent one duplicate
        // segment. announceIfNeeded still covers a bit added
        // since the last declaration and the announce-back
        // re-declare. A first establishment (no stored keys)
        // or an identity change (reinstall: their state is
        // wiped) declares and sends in full.
        val knownSameIdentity = peer?.theirCurveKey != null &&
            peer.theirEdKey != null && !identityChanged
        if ((wasEncrypted || knownSameIdentity) && !identityChanged) {
            mediaCapability.announceIfNeeded(address, subId, now)
            runCatching { profileSender?.announceIfChanged(address, subId) }
        } else {
            // Round 48 — the session exists now, so our media
            // capability is worth declaring: the peer learns we can do
            // encrypted media, on the channel this bundle just proved.
            // Best-effort (never throws); a failed send retries on the
            // next thread-open via the announced flag.
            mediaCapability.announceNow(address, subId, now)
            // Profile self-heal: establishment is when a
            // profile saved before this peer was ENCRYPTED (or
            // before their build understood profile packets)
            // finally gets delivered. Best-effort.
            runCatching { profileSender?.sendCurrentProfile(address, subId) }
        }
        return true
    }

    /**
     * Retries every undecryptable placeholder from a peer against the
     * current sessions (design §4.4 step 3): after a re-establishment,
     * kept ciphertext may decrypt after all. Returns the number of
     * placeholders that became readable messages. Called after a bundle
     * establishes a new session, and after a pre-key message does.
     */
    suspend fun retryDecryptFailed(address: String): Int {
        var retried = 0
        // 2026-12-15 — the placeholder row carries the sender
        // address as the SMS delivered it; the retry can be
        // called with the conversation's form of the same
        // number (`+1…` vs plain). Query both forms so a
        // representation drift cannot strand a kept ciphertext
        // that the new session could now read.
        val rows = listOf(address, address.canonicalPhone())
            .distinct()
            .flatMap { messageDao.findDecryptFailed(it) }
            .distinctBy { it.id }
        for (row in rows) {
            val decrypted = decryptKept(row.ciphertext, address) ?: continue
            // Item 7 — a recovered reply resolves its quote like
            // the live path (same body-text matching): the
            // placeholder row gains the id + snapshot, not just
            // the reply text.
            val reply = decrypted.quote?.let { quote ->
                ReplyTargetResolver(messageDao)
                    .resolveIncomingReply(row.conversationId, decrypted.body, row.date, quote)
            }
            messageDao.update(
                row.copy(
                    body = reply?.body ?: decrypted.body,
                    decryptFailed = false,
                    ciphertext = null,
                    replyToMessageId = reply?.replyToMessageId ?: row.replyToMessageId,
                    replyQuoteSender = reply?.replyQuoteSender ?: row.replyQuoteSender,
                    replyQuoteText = reply?.replyQuoteText ?: row.replyQuoteText,
                    e2eMessageId = decrypted.e2eMessageId ?: row.e2eMessageId,
                ),
            )
            messageDao.refreshConversationPreview(row.conversationId)
            retried++
        }
        if (retried > 0) Timber.i("E2E: %d kept ciphertext(s) decrypted on retry", retried)
        // Incident over (2026-12-17): every placeholder
        // recovered, so a future break earns its one
        // automatic rescue again.
        if (rows.isNotEmpty() && retried == rows.size) {
            signalClock?.remove(
                AutomaticSignalClock.RESCUE_INCIDENT_PREFIX + address.canonicalPhone(),
            )
        }
        return retried
    }

    /**
     * A key-change event (§4.4): the peer's identity keys differ from
     * the ones on file (reinstall / new phone). Messages keep flowing
     * (TOFU + notice): the verified flag clears and an in-thread notice
     * records the change. The caller re-establishes the session.
     */
    suspend fun onKeyChanged(address: String, wasVerified: Boolean, now: Long) {
        peers.setVerified(address, false, now)
        val kind = if (wasVerified) {
            E2eNoticeKind.KEY_CHANGED_VERIFIED
        } else {
            E2eNoticeKind.KEY_CHANGED
        }
        conversationIdForAddress(address)?.let { conversationId ->
            notices.record(conversationId, kind, now)
            Timber.i("E2E: peer key changed (conversation=%d, wasVerified=%b)", conversationId, wasVerified)
        }
        // Round 49 — the group half: a GROUP_KEY_CHANGED notice in
        // every group where the member held a sender key. Fires
        // even when no 1:1 conversation exists — a member can be
        // in groups without a 1:1 thread.
        groupSessions.onPeerKeyChanged(address, wasVerified, now)
    }

    /** True when the peer has keys on file and either differs from these. */
    private fun keysChanged(peer: E2ePeerEntity?, curveB64: String, edB64: String): Boolean {
        val storedCurve = peer?.theirCurveKey ?: return false
        val storedEd = peer.theirEdKey ?: return false
        return storedCurve != curveB64 || storedEd != edB64
    }

    /** A kept ciphertext that decrypted on retry: the text, its quote, and its UUID. */
    private data class DecryptedKept(
        val body: String,
        val quote: ReplyQuote?,
        val e2eMessageId: String? = null,
    )

    /** Decrypts one kept ciphertext, or null when it still cannot be read. */
    private suspend fun decryptKept(ciphertext: String?, address: String): DecryptedKept? {
        val payload = if (ciphertext.isNullOrBlank()) {
            null
        } else {
            runCatching {
                E2eWireFormat.parsePayload(Base64.getDecoder().decode(ciphertext))
            }.getOrNull()
        } ?: return null
        // Only text payloads become messages on retry: a kept reaction
        // payload has no placeholder text to restore (reactions fold
        // onto their target on the live path, never as bubbles).
        // Item 7 — a kept reply recovers too: its plaintext is the
        // reply envelope, decoded here so the row stores the reply
        // text (never the raw JSON).
        // 2026-12-15 — a kept IDENTIFIED_TEXT recovers too. It was
        // missing here, so a modern text (the edit/delete UUID
        // envelope is the default send form) that failed to decrypt
        // could NEVER be restored by a re-established session: the
        // placeholder stayed "couldn't be decrypted" forever even
        // after the rescue worked.
        // The 1:1 text shapes only: a kept GROUP ciphertext is
        // sender-key encrypted, not Olm — the group retry does
        // not exist in v1 (design §13.9).
        if (payload.payloadType != E2eWireFormat.PayloadType.TEXT &&
            payload.payloadType != E2eWireFormat.PayloadType.TEXT_REPLY &&
            payload.payloadType != E2eWireFormat.PayloadType.IDENTIFIED_TEXT
        ) {
            return null
        }
        return when (val result = decryptor.decrypt(address, payload)) {
            is E2eSessionDecryptor.Outcome.Decrypted -> {
                val plaintext = result.plaintext.toString(Charsets.UTF_8)
                when (payload.payloadType) {
                    E2eWireFormat.PayloadType.TEXT_REPLY -> {
                        val envelope = E2eReplyEnvelope.decodeBytes(result.plaintext)
                        if (envelope != null) {
                            DecryptedKept(body = envelope.body, quote = envelope.quote)
                        } else {
                            DecryptedKept(body = plaintext, quote = null)
                        }
                    }
                    E2eWireFormat.PayloadType.IDENTIFIED_TEXT -> {
                        // A malformed envelope is dropped, never
                        // displayed as raw JSON (the live path's rule).
                        val identified = E2eMessageMutationCodec.decodeIdentifiedBytes(result.plaintext)
                            ?: return null
                        DecryptedKept(
                            body = identified.body,
                            quote = null,
                            e2eMessageId = identified.id,
                        )
                    }
                    else -> DecryptedKept(body = plaintext, quote = null)
                }
            }
            E2eSessionDecryptor.Outcome.Failed -> null
        }
    }

    /**
     * The 1:1 conversation for an address, for in-thread notices. Exact
     * CSV match first, then the identity fallback for representation
     * drift (`+33` vs `06`) — the same two-step lookup the reaction
     * fold uses. Null when no conversation exists (yet): a notice has
     * nowhere to render, so it is skipped.
     */
    private suspend fun conversationIdForAddress(address: String): Long? {
        conversationDao.findByAddressesCsv(address)?.let { return it.id }
        val ident = phoneIdentity.snapshot()
        return conversationDao.snapshotOneToOneConversations().firstOrNull { conv ->
            val raw = PhoneAddress.list(conv.addressesCsv).firstOrNull()?.raw
            raw != null && ident.matches(raw, address)
        }?.id
    }

    private companion object {
        /**
         * How long after a rescue probe a same-identity bundle is
         * accepted as the re-establishment instead of ignored as a
         * duplicate. Generous against carrier delay; the next
         * decrypt failure re-arms the rescue if it lapses.
         */
        const val RESCUE_BUNDLE_WINDOW_MS: Long = 10 * 60 * 1000L

        /** Manual-flagged bundle replies per sender per day. */
        const val MAX_MANUAL_BUNDLE_REPLIES_PER_DAY: Int = 3

        /** Rolling window for the manual bundle cap. */
        const val MANUAL_BUNDLE_WINDOW_MS: Long = 24 * 60 * 60 * 1000L

        /** Minimum spacing between manual bundle replies to one sender. */
        const val MANUAL_BUNDLE_MIN_SPACING_MS: Long = 30 * 60 * 1000L
    }
}
