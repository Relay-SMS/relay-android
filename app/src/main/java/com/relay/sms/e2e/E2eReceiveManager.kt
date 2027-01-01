/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import com.relay.sms.R
import com.relay.sms.core.ext.stripInvisibleChars
import com.relay.sms.core.result.runCatchingCancellable
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.sms.TelephonyReader
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import com.relay.sms.domain.reaction.IncomingReactionDecoder
import com.relay.sms.domain.reply.E2eReplyEnvelope
import com.relay.sms.domain.reply.ReplyQuote
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.lostphone.LostPhoneManager
import com.relay.sms.system.notifications.IncomingMessageNotifier
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import com.relay.sms.data.local.db.entity.E2ePeerState as StoredPeerState

/**
 * The ciphertext receive path (design §3.5).
 *
 * [SmsDeliverReceiver][com.relay.sms.system.receiver.SmsDeliverReceiver]
 * hands every `RLY1:` fragment here instead of inserting it as a message.
 * Fragments are stored in [E2eFragmentStore] (the store is 0-based, the
 * wire format 1-based — the index is converted on the way in); when the
 * final fragment of a set arrives, the set is reassembled, base64-decoded
 * and decrypted:
 *
 * - **Success** → ONE message is inserted with the decrypted body and
 *   `encrypted = 1`, and the fragment rows are deleted. A pre-key
 *   message also flips the peer to ENCRYPTED, records the ACTIVATED
 *   notice when the thread's latest status is not already "activated",
 *   and retries kept ciphertext. A REACTION payload
 *   folds onto its target like a plain tapback instead of becoming a
 *   bubble.
 * - **Failure** (no session, wrong session, corrupt payload) → a
 *   placeholder row (`encrypted = 1`, `decrypt_failed = 1`, ciphertext
 *   kept for a later retry), rendered as "This message couldn't be
 *   decrypted." — raw base64 is never shown — plus a rate-limited
 *   re-probe, since an undecryptable message usually means the peer
 *   reinstalled.
 *
 * A completed set is handled at most once per process lifetime
 * ([processedSets]): a sender retry re-sends the full set with the same
 * message id, and without the guard a re-sent set would insert a
 * duplicate message. Recovery after a failure does not need re-sent
 * fragments — the placeholder keeps the ciphertext and the retry path
 * re-decrypts it once a new session exists.
 *
 * Round 41 — the plain-text fallback ([onPlainSmsReceived]) lives
 * here too, though it is not ciphertext: a plain SMS text from a
 * peer marked ENCRYPTED means they lost Relay (an encrypted peer
 * never sends plain via Relay), so the peer drops to UNKNOWN, the
 * verified flag clears, a re-probe goes out, and the thread gets
 * an "Encryption ended" notice. Only the plain-SMS path calls it —
 * RLY1 fragments route to [handleFragment] and MMS never reaches
 * this receiver — so neither can trigger it.
 *
 * Round 48 — a pre-key message that establishes a NEW inbound
 * session also sends our media-capability declaration
 * ([E2eMediaCapabilityManager.announceNow]): this side answered
 * the probe with a bundle, so its session only exists once the
 * peer's first encrypted message arrives — without this hook the
 * bundle-replier side would never declare. A MEDIA_KEY payload
 * ([E2eMediaKeyMessage]) is the receiver half of media
 * encryption: the key is parsed and stored ([E2eMediaKeyStore])
 * and nothing else happens — no message, no notification, no
 * notice, no re-probe. The ciphertext MMS part (which may
 * already have arrived, or may arrive later) decrypts against
 * the stored key on view; a malformed key JSON is dropped
 * silently (a malformed key is not a message).
 *
 * Round 71 — the "nothing else" above gains one exception:
 * the key-arrival caption restore ([E2eMediaCaptionRestorer]
 * via [restoreCaption]) writes a decrypted caption into an
 * already-arrived MMS's body + preview and re-posts its
 * notification when it is still unread.
 *
 * Round 49 — group messages (message type GROUP, payload
 * GROUP_TEXT / GROUP_REACTION) branch BEFORE the Olm decryptor:
 * they are sender-key encrypted, not Olm-encrypted, and the
 * pairing rule ([E2eWireFormat.isValidPairing]) guarantees a
 * GROUP message never reaches the decryptor. The group session
 * manager ([E2eGroupSessionManager]) decrypts (the sender's
 * sender key), resolves the group conversation from the key
 * row's member list, and records the group activation; a group
 * reaction folds onto its target like a 1:1 reaction (the fold
 * already searches group conversations). An undecryptable group
 * message becomes a placeholder in the group conversation when
 * it resolves (the base64 is kept, like a 1:1 placeholder — the
 * kept-envelope retry does not cover groups in v1, see design
 * §13.9) plus a key request to the sender. SENDER_KEY and
 * GROUP_KEY_REQUEST payloads are the control-message halves of
 * the group protocol: they travel over the pairwise session, so
 * they decrypt here like any 1:1 payload, then hand off to the
 * group session manager — silently, like media keys.
 *
 * Round 67 — two changes:
 * - Decrypt failures are SILENT everywhere now: the live path
 *   used to notify ("This message couldn't be decrypted.") for
 *   every genuinely new fragment that failed to decrypt, but
 *   the message is unrecoverable either way (a stale session
 *   after a reinstall) and the re-probe already fires — the
 *   popup was pure noise. The placeholder bubble still renders
 *   in the thread, the re-probe still fires, and the unread
 *   badge is untouched (decrypt-failed placeholders still count
 *   as unread). The round-63 `suppressDecryptFailureNotification`
 *   flag is gone with the notification itself.
 *
 * Round 68 — the badge half of that sentence is reversed: a
 * placeholder is content the user cannot read, so it no longer
 * counts as unread — [insertPlaceholder] and
 * [handleUndecryptableGroupMessage] insert read, with no unread
 * bump. A one-shot startup pass marks the placeholders already
 * on the phone read (see [com.relay.sms.system.startup
 * .StartupMigrations]) and recomputes the counts.
 * - A MEDIA_KEY_REQUEST payload ([E2eMediaKeyRequestMessage])
 *   is the 1:1 media-key recovery half: it decrypts here like
 *   any 1:1 payload, then hands off to
 *   [E2eMediaKeyRequester], which re-sends the sender's retained
 *   key for the requested file — silently, like a media key.
 *
 * Chunk recovery — a CHUNK_REQUEST payload
 * ([E2eChunkRequestMessage]) is the missing-chunk recovery
 * half: it decrypts here like any 1:1 payload, then hands off
 * to [E2eChunkRequestHandler], which re-sends the named chunks
 * of the retained transfer — silently, like a media key. A
 * malformed request is dropped here; it is not a message.
 *
 * Edit/delete — an IDENTIFIED_TEXT / GROUP_IDENTIFIED_TEXT
 * payload is an ordinary text whose plaintext is the strict
 * UUID envelope ([E2eMessageMutationCodec]); it inserts like a
 * text, stores the UUID on the row, and applies any mutation
 * that arrived before it before notifying. A MESSAGE_EDIT /
 * MESSAGE_DELETE (or group form) payload is one authenticated
 * mutation: it hands off to [E2eMessageMutationApplier] —
 * silently, like a media key — which edits or erases the named
 * row, or stores the mutation pending when the original has
 * not arrived yet. A malformed envelope is dropped here; it is
 * never displayed as message text.
 *
 * Error-log rules (§8.3): message ids (6 hex chars, meaningless alone)
 * and error classes only — never plaintext, ciphertext, or addresses.
 */
@Singleton
@Suppress("LongParameterList")
class E2eReceiveManager @Inject constructor(
    private val fragments: E2eFragmentStore,
    private val peers: E2ePeerRepository,
    private val decryptor: E2eSessionDecryptor,
    private val notices: E2eNoticeStore,
    private val mirror: ConversationMirror,
    private val messageDao: MessageDao,
    // Round 67 — the peer-activity deps (typing + presence):
    // the 1:1 conversation lookup the receive path resolves
    // through AND the presence manager that stamps last-seen
    // on receipt. Grouped so this constructor stays under
    // Detekt's LongParameterList threshold (the presence
    // manager pushed it to 20). Hilt provides the real deps;
    // a hand-constructed manager in a test passes a built
    // deps (or nulls inside it) and the signals drop the same
    // way typing does — presence is best-effort.
    private val activityDeps: PeerActivityDeps,
    private val notifier: IncomingMessageNotifier,
    private val probeManager: E2eProbeManager,
    private val handshakeHandler: E2eHandshakeHandler,
    private val mediaCapability: E2eMediaCapabilityManager,
    // Round 48 — the received-media-key store (the MEDIA_KEY
    // payload branch stores here; the MMS part decrypts against
    // it on view).
    private val mediaKeys: E2eMediaKeyStore,
    // Round 49 — the group session manager (group decrypt, key
    // distribution / requests, group notices, conversation
    // resolution).
    private val groupSessions: E2eGroupSessionManager,
    @ApplicationContext private val context: Context,
    // Round 57 — "[Name] is on Relay!" notification, fired when the
    // first encrypted message on a new session records a genuinely
    // new ACTIVATED notice (see [insertDecryptedText] and
    // [handleDecryptedReaction]). Nullable with a null default so
    // the existing manager tests — which construct the manager by
    // hand — keep compiling untouched; Hilt always provides the
    // real notifier.
    private val activatedNotifier: com.relay.sms.system.notifications.E2eActivatedNotifier? = null,
    // Round 59 — the client-mode gate for the RLY1: fragment path
    // (the handshake-SMS branch got its gate in round 45; this
    // path never did). Nullable with null defaults, same reason
    // as [activatedNotifier]; Hilt always provides the real
    // settings + recorder. A null settings fails OPEN (hub
    // behavior), like the other gates' unreadable-store path.
    private val settings: AppSettingsSource? = null,
    private val recorder: E2eFailureRecorder? = null,
    // Round 67 — the 1:1 media-key request responder (the
    // MEDIA_KEY_REQUEST payload branch hands off here).
    // Nullable with a null default, same reason as
    // [activatedNotifier]; Hilt always provides the real
    // requester. A null requester drops requests silently.
    private val mediaKeyRequester: E2eMediaKeyRequester? = null,
    // Round 71 — the key-arrival caption restore (the MMS-first
    // order: the part arrived with an empty body and a
    // media-label preview, and the key landing now decrypts its
    // caption — see [E2eMediaCaptionRestorer]). Nullable with a
    // null default, same reason as [activatedNotifier]; Hilt
    // always provides the real restorer. A null restorer skips
    // the restore; the thread still shows the caption live.
    private val captionRestorer: E2eMediaCaptionRestorer? = null,
    private val groupLeaveManager: E2eGroupLeaveManager? = null,
    // Disappearing-messages setting sync (flags2 bit 7):
    // the DISAPPEARING_SETTING / GROUP_DISAPPEARING_SETTING
    // branches hand off here. Nullable with a null default,
    // same reason as [groupLeaveManager]; Hilt provides the
    // real manager. A null manager drops setting packets
    // silently (never a placeholder, never a bubble).
    private val disappearingSettingManager: DisappearingSettingManager? = null,
    // Direct-extras WebRTC signaling (flags3 bit 0): the
    // WEBRTC_SIGNAL branch hands the decrypted compact
    // offer/answer here. Lazy because the direct manager
    // depends back on the send/handshake managers. Nullable
    // with a null default, same reason as
    // [disappearingSettingManager]; Hilt provides the real
    // manager. A null manager drops signals silently.
    private val directExtrasManager: dagger.Lazy<
        com.relay.sms.direct.DirectExtrasManager,
        >? = null,
    // Direct text (Slice 1): the plaintext provider-row
    // writer and the blocked check for texts arriving over
    // the direct channel. Nullable with null defaults, same
    // reason as [activatedNotifier]; Hilt provides both. A
    // null reader skips the provider row (the Room insert
    // still acks); a null blocked repo fails open, like the
    // other receive gates.
    private val telephonyReader: TelephonyReader? = null,
    private val blockedRepo: BlockedNumberRepository? = null,
    // Lost phone (Pro) — the secret-phrase trigger on a decrypted
    // 1:1 text. Texting the phrase from another Relay phone arrives
    // encrypted, never as the plain SMS the trigger was specified
    // around, so without this hook it rendered as an ordinary
    // bubble and never fired. Lazy (the manager reaches settings +
    // the security store) and nullable with a null default, same
    // reason as [activatedNotifier]; Hilt provides the real
    // manager. A null manager inserts the text as before.
    private val lostPhoneManager: dagger.Lazy<LostPhoneManager>? = null,
    // Chunk recovery — the missing-chunk responder rides in
    // [activityDeps] (it was this constructor's 20th parameter;
    // see PeerActivityDeps.chunkRequestHandler).
) {
    /** Plaintext system storage toggle; absent = ON. */
    private suspend fun plaintextSystemStorage(): Boolean =
        // Fail closed: settings present but unreadable keeps
        // fragments; only hand-built tests (no settings) read
        // as the default ON.
        settings?.hydratedOrNull()?.encryption?.plaintextSystemStorage
            ?: (settings == null)

    /**
     * Readable storage allowed for [conversationId]: toggle
     * ON and the conversation is NOT in the Vault (Kristin,
     * 2026-12-29 — Vault threads keep ciphertext fragments
     * or, direct-carried, no provider row, whatever the
     * toggle says). A Vault lookup failure suppresses:
     * privacy fails closed.
     */
    private suspend fun readableStorageAllowed(
        conversationId: Long?,
    ): Boolean {
        if (!plaintextSystemStorage()) return false
        if (conversationId == null) return false
        return runCatching {
            messageDao.isConversationInVault(conversationId)
        }.getOrNull() != true
    }

    /**
     * Plaintext storage ON for an SMS-carried text: rewrite
     * the completing fragment row to readable text and drop
     * the set's other fragment rows. OFF — or a Vault
     * conversation — leaves fragments.
     */
    private suspend fun applyPlaintextStorage(
        address: String,
        telephonyUri: String?,
        fragmentMessageId: String?,
        plaintext: String,
        conversationId: Long?,
    ) {
        if (!readableStorageAllowed(conversationId)) return
        telephonyReader?.replaceFragmentWithPlaintext(
            telephonyUri,
            address,
            fragmentMessageId,
            plaintext,
        )
    }

    private val processedLock = Any()
    private val processedSets = LinkedHashSet<Pair<String, String>>()

    /**
     * Round 63 — sets that DECRYPTED successfully. Separate from
     * [processedSets]: a set is processed the moment it reassembles
     * (so a re-sent set never double-inserts), but it only counts
     * as recovered when the decrypt succeeded — a placeholder-only
     * handling must never report the message as recovered.
     */
    private val recoveredSets = LinkedHashSet<Pair<String, String>>()

    /**
     * Handles one received fragment. [telephonyUri] is the system-inbox
     * row the receiver just wrote for this fragment SMS; the decrypted
     * message links to the completing fragment's row.
     *
     * Round 67 — decrypt failures are silent on EVERY path now:
     * a failure inserts its placeholder and fires the re-probe,
     * but never notifies (the message is unrecoverable either
     * way, so the popup was pure noise). The round-63
     * `suppressDecryptFailureNotification` flag — which silenced
     * only the repair-fed failures — is gone with the
     * notification itself; the repair and the live receiver call
     * this the same way.
     *
     * Round 70 — [fromRepair]: a repair-fed decrypt failure
     * mints NO placeholder at all. The repair re-feeds old
     * fragment sets on every cold start until its once-flag is
     * set, and a stale session (or an already-delivered
     * ratchet) makes those sets undecryptable — a bubble for a
     * message that never arrived. The live receiver passes
     * `false` (unchanged: a genuinely new undecryptable
     * message still gets its placeholder).
     *
     * 2026-12-17 — a repair-fed failure also fires NO rescue
     * re-probe, mirroring the group key-request rule below.
     * The repair re-runs on every resume while a keyless
     * pending media row exists, and a failed set mints no
     * placeholder, so it is never mirrored and re-fed on
     * every pass: each pass sent one rescue probe per peer
     * (the 60-second throttle was the only bound), hundreds
     * of automatic SMS a day with no thread open. A stale
     * session still heals on the next genuinely new
     * undecryptable message or the thread-open rescue; old
     * sets surfacing in the background never emit traffic.
     */
    suspend fun handleFragment(
        address: String,
        fragment: E2eWireFormat.Fragment,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
        fromRepair: Boolean = false,
    ) {
        // Round 59 — client mode drops RLY1: fragments before any
        // state changes: a linked device must never hold an E2E
        // identity, and the default-SMS role can linger after a
        // switch to client mode, so SMS_DELIVER still fires and
        // fragments still arrive. Same gate shape as
        // [E2eHandshakeSmsGate] and [E2eDataSmsGate]
        // (`hydratedOrNull`, never `state.value` — a cold process
        // has not hydrated yet and the default would read as hub
        // mode). The receiver already wrote the fragment SMS to
        // the inbox, like the handshake branch — only the handling
        // is swallowed. Recorded, not silent: a drop the receiver
        // never sees is otherwise invisible in release builds.
        if ((settings?.hydratedOrNull() ?: AppSettings()).mode == DeviceMode.CLIENT) {
            recorder?.recordEvent(
                "e2e-fragment-client-mode",
                "RLY1 fragment from $address swallowed in client mode; no identity provisioned.",
            )
            return
        }
        handleFragmentHub(address, fragment, telephonyUri, dateMs, subId, now, fromRepair)
    }

    /**
     * The hub-mode half of [handleFragment]: stores, reassembles,
     * decrypts and inserts one fragment set. Split out in round 59
     * so the client-mode gate above keeps [handleFragment] under
     * Detekt's ReturnCount limit (the gate is the fifth return).
     */
    private suspend fun handleFragmentHub(
        address: String,
        fragment: E2eWireFormat.Fragment,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
        now: Long,
        fromRepair: Boolean,
    ) {
        // The fragment store is 0-based; the wire format is 1-based.
        fragments.insert(address, fragment.messageId, fragment.index - 1, fragment.total, fragment.chunk, now)
        val base64 = fragments.reassemble(address, fragment.messageId) ?: return
        // A re-sent set (same sender + id) is dropped: the message was
        // already handled. Marked BEFORE decrypting so a duplicate
        // arriving mid-handling cannot double-insert.
        if (!markProcessed(address to fragment.messageId)) {
            fragments.deleteSet(address, fragment.messageId)
            return
        }
        fragments.deleteSet(address, fragment.messageId)
        val payload = decodePayload(base64)
        if (payload == null) {
            Timber.i("E2E: fragment set %s is not a valid payload", fragment.messageId)
            // Round 70 — repair-fed: no placeholder (see
            // [handleFragment]). 2026-12-17 — and no rescue
            // re-probe either: repair-fed old sets must never
            // emit automatic traffic on app open/resume.
            if (!fromRepair) {
                insertPlaceholder(address, base64, telephonyUri, dateMs, subId)
                reprobeIfFresh(address, subId, dateMs, now)
            }
            return
        }
        // Round 49 — a group message is sender-key encrypted, not
        // Olm-encrypted: it branches before the decryptor (which
        // rejects GROUP outright). The pairing rule guarantees a
        // GROUP message only ever carries a group payload.
        if (payload.message.type == OlmMessageType.GROUP) {
            handleGroupMessage(
                address,
                fragment.messageId,
                payload,
                base64,
                telephonyUri,
                dateMs,
                subId,
                now,
                fromRepair,
            )
            return
        }
        when (val result = decryptor.decrypt(address, payload)) {
            is E2eSessionDecryptor.Outcome.Decrypted -> {
                // Round 63 — a set counts as recovered only when it
                // decrypted (see [isSetProcessed]): a placeholder
                // must never flip it, however it was handled.
                markRecovered(address to fragment.messageId)
                val plaintext = result.plaintext.toString(Charsets.UTF_8)
                if (result.newSession) {
                    // A rescue re-establishment (the peer was
                    // already ENCRYPTED before this pre-key
                    // message) is not a first connect: capability
                    // and profile announce only when changed /
                    // not yet announced, never unconditionally
                    // (2026-12-17 automatic-traffic audit).
                    val wasEncrypted =
                        peers.getPeer(address)?.state == StoredPeerState.ENCRYPTED
                    peers.setState(address, StoredPeerState.ENCRYPTED, now)
                    // Zero-SMS repair (2026-12-17, Kristin): a
                    // repair-fed set decrypts and inserts
                    // locally only — no capability declaration,
                    // no profile announce. The next live
                    // contact point announces as usual.
                    if (fromRepair) {
                        Unit
                    } else if (wasEncrypted) {
                        mediaCapability.announceIfNeeded(address, subId, now)
                        runCatching {
                            activityDeps.profileSender?.announceIfChanged(address, subId)
                        }
                    } else {
                        // Round 48 — this side's session exists now
                        // (it answered the probe with a bundle, so its
                        // session only starts here): declare our media
                        // capability on the channel the exchange
                        // proved. Best-effort (never throws).
                        mediaCapability.announceNow(address, subId, now)
                        runCatching {
                            activityDeps.profileSender?.sendCurrentProfile(address, subId)
                        }
                    }
                } else if (peers.getPeer(address)?.state != StoredPeerState.ENCRYPTED) {
                    // Round 70 — self-heal: a decrypt that succeeds
                    // on an EXISTING session is cryptographic proof
                    // the peer runs Relay and the session works, so
                    // a peer row that says otherwise (PROBING after
                    // a manual retry, UNKNOWN after a torn-down
                    // state) is a desync, not the truth — flip it
                    // back to ENCRYPTED instead of waiting for the
                    // user to tap retry. Same setState path as the
                    // new-session branch, nothing extra: no notice
                    // (the ACTIVATED one fires only on a genuinely
                    // new session) and no media-capability
                    // re-announce (the session this decrypt used
                    // already proved it). Does NOT help a peer that
                    // sends plain — no encrypted message arrives to
                    // heal on; the bundle-dedup fix is what restores
                    // that case. Profile only when changed /
                    // never announced to this peer — the session
                    // already existed, so an unchanged profile
                    // is already held (2026-12-17).
                    peers.setState(address, StoredPeerState.ENCRYPTED, now)
                    if (!fromRepair) {
                        runCatching {
                            activityDeps.profileSender?.announceIfChanged(address, subId)
                        }
                    }
                } else if (!fromRepair) {
                    // Existing session, already ENCRYPTED: a
                    // capability bit added since our last
                    // declaration (compact binary) still needs
                    // one re-declare, or the peer never declares
                    // back and media keys stay 2 segments
                    // (Kristin 2026-12-22). announceIfNeeded is
                    // a no-op once every bit is announced.
                    mediaCapability.announceIfNeeded(address, subId, now)
                }
                dispatchDecryptedPayload(
                    address,
                    payload,
                    result,
                    plaintext,
                    telephonyUri,
                    dateMs,
                    subId,
                    now,
                    fromRepair,
                    fragment.messageId,
                )
                if (result.newSession) {
                    handshakeHandler.retryDecryptFailed(address)
                }
            }
            E2eSessionDecryptor.Outcome.Failed -> {
                Timber.i("E2E: fragment set %s could not be decrypted", fragment.messageId)
                // Round 70 — repair-fed: no placeholder (see
                // [handleFragment]), and no rescue re-probe.
                // 2026-12-15 — internal payloads (reaction, media
                // key, sender key, requests, mutations) mint no
                // placeholder either: they have no bubble of
                // their own, and the phantom row became the
                // conversation preview's "couldn't be decrypted"
                // for a message that was never a text. A failed
                // TEXT still shows in the thread.
                if (!fromRepair &&
                    DecryptFailureRecoveryPolicy.showsPlaceholder(payload.payloadType)
                ) {
                    insertPlaceholder(address, base64, telephonyUri, dateMs, subId)
                }
                // 2026-12-17 — repair-fed failures never
                // re-probe (see [handleFragment]): the repair
                // re-feeds the same unmirrored old sets on
                // every resume, and one rescue probe per peer
                // per pass was hundreds of automatic SMS a
                // day. Live failures rescue only when fresh.
                if (!fromRepair) {
                    reprobeIfFresh(address, subId, dateMs, now)
                }
            }
        }
    }

    /**
     * One decrypted 1:1 payload, dispatched by type: texts
     * insert, internal payloads (reactions, keys, requests,
     * mutations, settings, direct-extras signalling) hand
     * off silently to their managers. Split out of
     * [handleFragmentHub] so the fragment pipeline and the
     * payload dispatch each stay readable — the session
     * decrypt above is the authentication for every branch.
     */
    private suspend fun dispatchDecryptedPayload(
        address: String,
        payload: E2eWireFormat.DecodedPayload,
        result: E2eSessionDecryptor.Outcome.Decrypted,
        plaintext: String,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
        now: Long,
        fromRepair: Boolean,
        fragmentMessageId: String? = null,
    ) {
        when (payload.payloadType) {
            E2eWireFormat.PayloadType.TEXT ->
                insertDecryptedText(
                    address,
                    plaintext,
                    telephonyUri,
                    dateMs,
                    subId,
                    result.newSession,
                    now,
                    fragmentMessageId = fragmentMessageId,
                )
            // Item 7 — a 1:1 reply: the plaintext is the
            // reply envelope, not the body. A malformed
            // envelope falls back to the raw plaintext (a
            // visible body is better than a lost message).
            E2eWireFormat.PayloadType.TEXT_REPLY -> {
                val envelope = E2eReplyEnvelope.decodeBytes(result.plaintext)
                if (envelope != null) {
                    insertDecryptedText(
                        address,
                        envelope.body,
                        telephonyUri,
                        dateMs,
                        subId,
                        result.newSession,
                        now,
                        replyQuote = envelope.quote,
                        e2eMessageId = envelope.e2eMessageId,
                        fragmentMessageId = fragmentMessageId,
                    )
                } else {
                    insertDecryptedText(
                        address,
                        plaintext,
                        telephonyUri,
                        dateMs,
                        subId,
                        result.newSession,
                        now,
                    )
                }
            }
            // Edit/delete — an identified text: the
            // plaintext is the strict UUID envelope, not
            // the body. A malformed envelope is dropped
            // (never displayed as raw JSON); a valid one
            // inserts like a text and stores its UUID.
            E2eWireFormat.PayloadType.IDENTIFIED_TEXT -> {
                val identified = E2eMessageMutationCodec.decodeIdentifiedBytes(result.plaintext)
                if (identified != null) {
                    insertDecryptedText(
                        address,
                        identified.body,
                        telephonyUri,
                        dateMs,
                        subId,
                        result.newSession,
                        now,
                        e2eMessageId = identified.id,
                        fragmentMessageId = fragmentMessageId,
                    )
                } else {
                    Timber.i("E2E: malformed identified text dropped")
                }
            }
            // Edit/delete — one authenticated mutation:
            // hand off to the applier, silently. The
            // session decrypt above is the authentication;
            // the applier checks the target row itself.
            E2eWireFormat.PayloadType.MESSAGE_EDIT ->
                handleReceivedMutation(address, result.plaintext, isDelete = false, now)
            E2eWireFormat.PayloadType.MESSAGE_DELETE ->
                handleReceivedMutation(address, result.plaintext, isDelete = true, now)
            E2eWireFormat.PayloadType.REACTION ->
                handleDecryptedReaction(address, plaintext, telephonyUri, dateMs, subId, result.newSession, now)
            // Round 48 — a media key message: store the
            // key, nothing else. This branch is
            // functionally required: without it a key
            // message would decrypt and fall through
            // silently, and its part would stay pending.
            E2eWireFormat.PayloadType.MEDIA_KEY ->
                handleDecryptedMediaKey(result.plaintext, now)
            // Round 49 — a sender-key distribution or a
            // key request: hand off to the group session
            // manager, silently, like a media key. A
            // malformed distribution / request is dropped
            // there — it is not a message.
            E2eWireFormat.PayloadType.SENDER_KEY ->
                groupSessions.onSenderKeyReceivedBytes(
                    address,
                    result.plaintext,
                    subId,
                    now,
                    announceBack = !fromRepair,
                )
            // Request payloads are never ANSWERED from
            // repair (zero SMS): the requester re-asks
            // on its next live message.
            E2eWireFormat.PayloadType.GROUP_KEY_REQUEST ->
                if (!fromRepair) {
                    groupSessions.onKeyRequestReceivedBytes(address, result.plaintext, subId, now)
                }
            E2eWireFormat.PayloadType.GROUP_LEAVE -> if (fromRepair) {
                // Applying a leave rotates + distributes
                // a fresh sender key (SMS) — never from
                // repair. The live re-send applies it.
                Unit
            } else {
                val manager = groupLeaveManager
                val handled = manager?.onLeaveReceivedBytes(address, result.plaintext, subId, now)
                if (handled != true) {
                    manager?.onRejoinReceivedBytes(address, result.plaintext, subId, now)
                }
                handled
            }
            // Round 67 — a 1:1 media-key request: hand off
            // to the requester, silently, like a media key.
            // A malformed request or an unknown file id is
            // dropped there — it is not a message.
            E2eWireFormat.PayloadType.MEDIA_KEY_REQUEST ->
                if (!fromRepair) {
                    mediaKeyRequester?.onMediaKeyRequestReceived(address, plaintext, subId, now)
                }
            // Chunk recovery — a missing-chunk request:
            // decode + hand off to the responder,
            // silently, like a media key. A malformed
            // request is dropped here — it is not a
            // message.
            E2eWireFormat.PayloadType.CHUNK_REQUEST ->
                if (!fromRepair) {
                    handleChunkRequest(address, result.plaintext, subId, now)
                }
            // Disappearing setting (flags2 bit 7): one
            // authenticated timer change, applied
            // last-writer-wins by the manager —
            // silently, like a mutation. Safe from
            // repair (local-only, idempotent, no
            // traffic emitted), so no fromRepair gate.
            E2eWireFormat.PayloadType.DISAPPEARING_SETTING ->
                handleReceivedDisappearingSetting(address, result.plaintext, now)
            // Direct-extras signaling (flags3 bit 0):
            // one authenticated compact offer/answer.
            // Never from repair — a stale offer must
            // not resurrect a connection or spend an
            // answer SMS.
            E2eWireFormat.PayloadType.WEBRTC_SIGNAL ->
                if (!fromRepair) {
                    directExtrasManager?.get()?.onSignal(
                        address,
                        result.plaintext,
                        subId ?: -1,
                    )
                }
            // Round 49 — GROUP payloads never reach the
            // 1:1 decryptor: GROUP messages branch off
            // above (handleGroupMessage). Listed so the
            // `when` stays exhaustive.
            E2eWireFormat.PayloadType.GROUP_TEXT,
            E2eWireFormat.PayloadType.GROUP_REACTION,
            E2eWireFormat.PayloadType.GROUP_MEDIA_KEY,
            E2eWireFormat.PayloadType.GROUP_TEXT_REPLY,
            E2eWireFormat.PayloadType.GROUP_IDENTIFIED_TEXT,
            E2eWireFormat.PayloadType.GROUP_MESSAGE_EDIT,
            E2eWireFormat.PayloadType.GROUP_MESSAGE_DELETE,
            E2eWireFormat.PayloadType.GROUP_DISAPPEARING_SETTING,
            -> Unit
        }
        // Readable Android storage ON (Kristin 2026-12-30):
        // internal payloads (direct setup, keys, reactions,
        // mutations) are not messages — their ciphertext
        // fragment rows in the system inbox are the garbled
        // texts another SMS app showed beside the readable
        // direct texts. Drop them once handled; toggle OFF
        // keeps fragments exactly as before.
        if (payload.payloadType !in TEXT_PAYLOAD_TYPES) {
            runCatching {
                if (plaintextSystemStorage()) {
                    telephonyReader?.deleteFragmentRows(
                        address,
                        fragmentMessageId,
                    )
                }
            }.onFailure {
                Timber.w(it, "E2E: control fragment cleanup failed")
            }
        }
    }

    /**
     * Rescue re-probe for a LIVE decrypt failure, freshness
     * gated like the group key request (2026-12-13 app-open
     * pings): only a genuinely new message (sent within a
     * day) may emit a rescue probe. An old undecryptable set
     * surfacing late — carrier redelivery, a restored inbox —
     * must not emit traffic on app open; its placeholder
     * still shows, and the thread-open rescue
     * ([E2eProbeManager.recoverDecryptFailedOnThreadOpen])
     * heals the session when the user actually opens the
     * thread. Repair-fed failures never reach here.
     */
    private fun reprobeIfFresh(address: String, subId: Int?, dateMs: Long, now: Long) {
        if (dateMs > 0 && now - dateMs in -3_600_000L..86_400_000L) {
            probeManager.reprobeAfterDecryptFailure(address, subId)
        }
    }

    /**
     * Round 41 — peer-deleted-Relay fallback: called by the plain-SMS
     * path for every inbound SMS text (after the message is stored).
     * A plain text from a peer marked ENCRYPTED means they lost Relay,
     * so the peer drops to UNKNOWN — NOT NotRelay, which would block
     * the re-probe — the verified flag clears (as on a key change), a
     * re-probe goes out (E2E resumes if they reinstall), and the
     * thread gets a DEACTIVATED notice mirroring the ACTIVATED one.
     *
     * The state gate is the dedupe: the first plain text flips the
     * peer to UNKNOWN, so later texts from the same peer return
     * early — one notice, one re-probe per ENCRYPTED→UNKNOWN
     * transition, which is why the notice uses [E2eNoticeStore.record]
     * rather than `recordOnce` (a peer who cycles delete → reinstall
     * → delete deserves a fresh notice each time). MMS and encrypted
     * messages never reach this method (separate receivers / the
     * fragment path), so they can never trigger it.
     *
     * Round 46 — grace guard, re-anchored in round 47: a plain text does
     * NOT fire the fallback while the peer may not have flipped to
     * encrypted sending yet. The peer flips only when OUR first
     * encrypted (pre-key) message reaches them — and that send can land
     * arbitrarily long after OUR flip (we may not text them for hours),
     * so the round-46 window, measured from our establishment
     * ([E2ePeerEntity.updatedAt][com.relay.sms.data.local.db.entity.E2ePeerEntity.updatedAt]),
     * fired on a plain reply sent minutes after our first encrypted
     * message (seen on device 2026-11-23: a plain reply minutes after
     * our first encrypted message tore down a session established
     * about an hour earlier). The guard now
     * measures from our first OUTGOING encrypted message on this
     * session (read from the message table — no new column): a plain
     * text within [DEACTIVATED_GRACE_MS] of that send is expected, not
     * proof the peer lost Relay. When we never sent encrypted on this
     * session, the peer cannot have flipped yet, so the fallback waits
     * [DEACTIVATED_NEVER_SENT_MS] — past that the exchange is stale,
     * and downgrading restarts it via the re-probe. The `updatedAt`
     * filter is still an approximation (other writes bump it too), and
     * it fails safe: a bumped `updatedAt` only ever DELAYS a genuine
     * DEACTIVATED, never fires a false one.
     *
     * Round 48 — consecutive-plain override: the grace guard cannot
     * tell a race from a genuine peer switch on timing alone (seen on
     * device 2026-11-23: the peer switched default SMS apps, but the
     * first encrypted send was minutes earlier, so every plain reply
     * fell inside the window and the conversation stayed ENCRYPTED —
     * outgoing stayed encrypted and unreadable to the peer). So a
     * streak of [DEACTIVATED_CONSECUTIVE_PLAIN_THRESHOLD] plain SMS
     * from the peer, with no encrypted message from them in between,
     * fires the fallback even inside the grace window: a race
     * produces at most 1-2 in-flight plain replies (messages the
     * peer sent before processing our encrypted message), while a
     * genuine switch produces an ongoing plain stream — 3 is the
     * smallest count that separates the two. The streak is derived
     * from the message table (plain incoming SMS since the last
     * encrypted incoming message on this session), so it survives
     * restarts and needs no new column. The override applies only
     * to the grace window: when we never sent encrypted, the peer
     * cannot have flipped at all, so the 24-hour backstop governs
     * regardless of the count.
     *
     * Round 70 — flap guard: a successful decrypt of an EXISTING
     * session never refreshed the grace guard's clock
     * (`peer.updatedAt` is only written when `setState(ENCRYPTED)`
     * runs on a NEW session), so after the NPE window the peer
     * row carried a days-old clock while the session was live —
     * and the next plain SMS fired DEACTIVATED within a minute
     * of the peer decrypting our encrypted message (blue for a
     * second, then green). Before firing, the fallback now
     * checks whether an encrypted message from this peer arrived
     * recently ([MessageDao.newestEncryptedIncomingDate]): one
     * inside [DEACTIVATED_GRACE_MS] proves the session is live
     * and the plain SMS is a race / out-of-order delivery, so
     * the fallback does not fire. Deliberately NOT fixed by
     * bumping `updatedAt` on every decrypt — [E2eNoticeStore]
     * uses it as the ACTIVATED notice date. The peer row is
     * also re-read immediately before the flip, so a handshake
     * that landed between the first read and the flip cannot be
     * clobbered by a decision computed from the stale row.
     */
    suspend fun onPlainSmsReceived(
        address: String,
        conversationId: Long,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
        /**
         * Last-seen on receipt: the just-stored message's send
         * time (the receiver's SMS timestamp). Null when the
         * caller does not know it — the receipt time ([now]) is
         * used instead. Passed by SmsDeliverReceiver; direct
         * callers (tests) leave it null.
         */
        messageDateMs: Long? = null,
        /** Body of the plain text, for the Lost Phone reply exemption. */
        body: String? = null,
    ) {
        // Last-seen on receipt — FIRST, before the ENCRYPTED gate
        // below: every plain text proves its sender was active,
        // encrypted peer or not, so every plain text stamps (see
        // [PresenceManager.onMessageReceived]). The fallback below
        // still only fires for ENCRYPTED peers.
        activityDeps.presenceManager?.onMessageReceived(
            conversationId,
            sentAtMs = messageDateMs ?: now,
            nowMs = now,
        )
        activityDeps.typingManager?.onMessageReceived(conversationId, address)
        // Lost Phone reply exemption: a machine-sent location
        // reply arriving plain (encrypted route unavailable on
        // the lost phone) is not the peer leaving Relay.
        val lostPhoneReply = body != null &&
            com.relay.sms.domain.lostphone.LostPhoneReply.isReply(body)
        val peer = peers.getPeer(address)
        if (lostPhoneReply || peer?.state != StoredPeerState.ENCRYPTED) return
        // Round 47 — the peer could only have flipped after our first
        // encrypted (pre-key) message reached them, so the grace
        // window runs from that send, not from our establishment.
        val firstEncryptedSentAt =
            messageDao.firstOutgoingEncryptedSince(conversationId, peer.updatedAt)
        if (firstEncryptedSentAt != null) {
            if (now - firstEncryptedSentAt < DEACTIVATED_GRACE_MS) {
                // Round 48 — consecutive-plain override: inside the
                // grace window, 3 plain SMS in a row still fire the
                // fallback. A race produces at most 1-2 in-flight
                // plain replies; a peer who switched default SMS apps
                // sends an ongoing plain stream. The count is derived
                // from the message table and includes the plain text
                // that just arrived — it was stored before this call
                // — and any encrypted message from the peer resets
                // it. The query only runs inside the window: past it
                // the fallback fires regardless.
                val consecutivePlain =
                    messageDao.countPlainIncomingSinceLastEncrypted(conversationId, peer.updatedAt)
                if (consecutivePlain < DEACTIVATED_CONSECUTIVE_PLAIN_THRESHOLD) return
            }
        } else if (now - peer.updatedAt < DEACTIVATED_NEVER_SENT_MS) {
            // We never sent encrypted on this session: the peer cannot
            // have flipped yet, so their plain messages are expected.
            // The backstop bounds the wait — past it the exchange is
            // stale and downgrading restarts it via the re-probe.
            return
        }
        // Round 70 — flap guard: the grace checks above read the
        // peer row's clock, which a successful decrypt of an
        // EXISTING session never refreshes — so a live session can
        // look days stale. An encrypted message from this peer
        // inside the grace window proves the session is live
        // right now, and this plain SMS is a race / out-of-order
        // delivery, not a switch: do not fire. Checked here, after
        // every grace path, so it vetoes every route to a flip —
        // including the consecutive-plain override above.
        // Round 70 — secondary hardening, same veto: re-read the
        // peer row before flipping, so a handshake that landed
        // between the first read and this flip (a new session, a
        // fresh updatedAt) is not clobbered by a decision computed
        // from the stale row. Placed before the first side effect
        // (the group notices below) so a vetoed flip leaves
        // nothing behind. A changed row — or a row that vanished
        // — vetoes. (One return covers both vetoes: Detekt caps
        // this function at 4 returns.)
        val newestEncryptedIncoming = messageDao.newestEncryptedIncomingDate(conversationId)
        val freshPeer = peers.getPeer(address)
        if (now - newestEncryptedIncoming < DEACTIVATED_GRACE_MS ||
            freshPeer?.state != StoredPeerState.ENCRYPTED ||
            freshPeer.updatedAt != peer.updatedAt
        ) {
            return
        }
        // Round 49 — BEFORE the peer flips: the group
        // deactivation notices need the groups as they were (the
        // state check reads "was this group encrypted?"), and
        // after the flip every group with this member reads plain.
        groupSessions.onPeerLeftRelay(address, now)
        peers.setState(address, StoredPeerState.UNKNOWN, now)
        peers.setVerified(address, false, now)
        notices.record(conversationId, E2eNoticeKind.DEACTIVATED, now)
        probeManager.reprobeAfterPeerLeft(address, subId)
    }

    private fun decodePayload(base64: String): E2eWireFormat.DecodedPayload? {
        val bytes = runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
            ?: return null
        return runCatching { E2eWireFormat.parsePayload(bytes) }.getOrNull()
    }

    /**
     * Lost phone (Pro): the exact secret phrase is a command,
     * not a conversation — same contract as the plain-SMS
     * branch in SmsDeliverReceiver. Checked BEFORE the insert
     * so a matched phrase gets no bubble, no notification, and
     * no readable plaintext provider row; the manager replies
     * by plain SMS (or records which gate blocked it) and the
     * sentinel marks the fragment set handled so repair never
     * re-feeds it. A non-match (or a failed check) inserts
     * exactly as before: wrong phrases are ordinary texts.
     */
    private suspend fun lostPhoneDecryptedTextHandled(
        address: String,
        plaintext: String,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
    ): Boolean {
        val handled = runCatchingCancellable {
            lostPhoneManager?.get()?.handleIncoming(address, plaintext, subId)
        }.onFailure { Timber.w(it, "LostPhone: decrypted-text trigger check failed") }
            .getOrNull() == true
        if (handled) {
            runCatchingCancellable {
                mirror.upsertReactionSentinel(address, telephonyUri, dateMs)
            }.onFailure { Timber.w(it, "LostPhone: sentinel write failed") }
            // The phrase was a message: it ends the sender's
            // typing episode like any text. Without this the
            // dots lingered until expiry (Kristin, 2026-12-30),
            // since the consumed phrase never reaches the
            // insert path that clears typing.
            val conversationId = activityDeps.conversationRepo
                ?.findOneToOneConversationId(address)
            if (conversationId != null) {
                activityDeps.typingManager?.onMessageReceived(conversationId, address)
                activityDeps.presenceManager?.onMessageReceived(
                    conversationId,
                    sentAtMs = dateMs,
                    nowMs = System.currentTimeMillis(),
                )
            }
        }
        return handled
    }

    private suspend fun insertDecryptedText(
        address: String,
        plaintext: String,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
        newSession: Boolean,
        now: Long,
        /**
         * Item 7 — the explicit reply snapshot (the decrypted
         * `TEXT_REPLY` envelope): the stored body is [plaintext]
         * (the reply text alone) and the quote rides the row.
         * Null for an ordinary text.
         */
        replyQuote: ReplyQuote? = null,
        /**
         * Edit/delete — the stable UUID an identified text (or
         * identified reply) carried. Null for a legacy text.
         */
        e2eMessageId: String? = null,
        /**
         * Direct text (Slice 1): the text arrived over the
         * direct channel, so no carrier SMS exists and the
         * plaintext system-provider row is written here
         * (linked by telephonyUri) — transferring to another
         * SMS app then keeps the message like a plain SMS,
         * where the encrypted-SMS path leaves ciphertext
         * fragment rows in the provider instead. The return
         * value is the ack verdict: `true` only after the
         * durable insert (or a scoped-UUID dedupe hit).
         */
        directText: Boolean = false,
        fragmentMessageId: String? = null,
    ): Boolean {
        // Lost phone (Pro) first: a matched phrase is a command,
        // not a bubble — see [lostPhoneDecryptedTextHandled].
        // Returning true also acks a direct-carried phrase, so
        // the sender spends no SMS fallback on it.
        if (lostPhoneDecryptedTextHandled(address, plaintext, telephonyUri, dateMs, subId)) {
            return true
        }
        val insert = mirror.upsertIncomingSmsResult(
            address = address,
            body = plaintext,
            date = dateMs,
            telephonyUri = telephonyUri,
            subId = subId,
            encrypted = true,
            replyQuote = replyQuote,
            e2eMessageId = e2eMessageId,
        )
        val msgId = insert.id
        if (msgId <= 0L) return false
        // Vault suppression: readable provider storage never
        // applies to a Vault conversation, toggle or not.
        val conversationId = runCatching {
            messageDao.findById(msgId)?.conversationId
        }.getOrNull()
        val readableStorage = readableStorageAllowed(conversationId)
        // Exactly-once: this UUID already landed (direct copy
        // vs late SMS fallback, either order). No second
        // bubble, unread bump, or notification — and no
        // provider row either: when SMS won, the provider
        // already holds its fragment rows, like today. The
        // ack still goes out: the message IS durably here.
        if (insert.duplicate) {
            // Late SMS copy of a direct text: with readable
            // storage allowed, its fragment rows are redundant
            // beside the readable row — drop them. In the
            // Vault there is no readable row, so the fragments
            // are the only provider copy and stay.
            if (!directText && readableStorage) {
                telephonyReader?.deleteFragmentRows(
                    address,
                    fragmentMessageId,
                )
            }
            return true
        }
        if (!directText) {
            applyPlaintextStorage(
                address,
                telephonyUri,
                fragmentMessageId,
                plaintext,
                conversationId,
            )
        }
        // The Room row is in and will notify below, but if the
        // transfer copy could not be written, refuse the ack so
        // the sender's one SMS fallback leaves provider rows
        // (fragments) rather than nothing. The fallback copy
        // dedupes on the UUID, so the thread still shows the
        // text exactly once.
        val providerRowFailed = directText && readableStorage &&
            !writeDirectProviderRow(msgId, address, plaintext, dateMs, subId)
        if (providerRowFailed) {
            Timber.w("E2E: direct text provider row failed; ack withheld")
        }
        notifyInsertedText(address, plaintext, msgId, dateMs, newSession, now, e2eMessageId)
        return !providerRowFailed
    }

    /**
     * The plaintext system-inbox row for a direct-carried
     * text, linked onto the Room row so the telephony import
     * dedupes by URI instead of importing a plain duplicate
     * (the import also links-and-skips a row it catches in
     * the insert-to-link window). `false` when the provider
     * refused the insert; a link failure after a successful
     * insert still answers `true` — the row exists for
     * transfer, and the import's link-and-skip heals the
     * missing URI on its next pass.
     */
    private suspend fun writeDirectProviderRow(
        msgId: Long,
        address: String,
        plaintext: String,
        dateMs: Long,
        subId: Int?,
    ): Boolean {
        val reader = telephonyReader ?: return true
        val uri = runCatching {
            reader.insertInboxSms(address, plaintext, dateMs, subId)
        }.getOrNull() ?: return false
        runCatching { messageDao.setTelephonyUri(msgId, uri.toString()) }
            .onFailure { Timber.w(it, "E2E: direct text provider link failed") }
        return true
    }

    /** Presence/typing stamps, activation notice, pending mutation, notification. */
    @Suppress("LongParameterList")
    private suspend fun notifyInsertedText(
        address: String,
        plaintext: String,
        msgId: Long,
        dateMs: Long,
        newSession: Boolean,
        now: Long,
        e2eMessageId: String?,
    ) {
        val conversationId = activityDeps.conversationRepo?.findMessageForResend(msgId)?.conversationId
            ?: return
        // Last-seen on receipt: the sender was active when they
        // sent this message — stamp their last-seen with the
        // message time (see [PresenceManager.onMessageReceived]).
        // A reply that fell through to a bubble lands here too,
        // so it stamps the same way.
        activityDeps.presenceManager?.onMessageReceived(conversationId, sentAtMs = dateMs, nowMs = now)
        activityDeps.typingManager?.onMessageReceived(conversationId, address)
        if (newSession) {
            // Round 57 — "[Name] is on Relay!": only a genuinely
            // NEW activation earns the popup (see the bundle path in
            // E2eHandshakeHandler — same rule, same guard).
            if (notices.recordActivated(conversationId, now)) {
                activatedNotifier?.notifyActivated(address, conversationId)
            }
        }
        // Edit/delete — a mutation may have arrived before this
        // original: apply it now, before notifying, so a message
        // deleted before it landed never notifies and an edited
        // one notifies with its edited body.
        val outcome = if (e2eMessageId != null) {
            activityDeps.mutationApplier?.get()?.onOriginalInserted(
                msgId,
                E2eMessageMutationApplier.scopeOneToOne(address),
                address,
            )
        } else {
            null
        }
        if (outcome?.deleted == true) return
        notifier.notifyIncoming(
            address = address,
            body = outcome?.body ?: plaintext,
            messageId = msgId,
            conversationId = conversationId,
        )
    }

    /**
     * Edit/delete — one authenticated 1:1 mutation: strict-decode
     * the envelope and hand it to the applier. A malformed
     * envelope is dropped; it is not a message. The conversation
     * may not exist yet (the mutation beat the original AND the
     * thread) — the applier then stores it pending by scope.
     */
    /**
     * Edit/delete that arrived over the direct channel:
     * the DTLS session (fingerprint exchanged inside the
     * Olm-encrypted signal) is the authentication, and
     * the same applier runs as for the SMS path, so a
     * same-revision replay after an ack timeout plus SMS
     * fallback is idempotent. Returns `true` only when
     * the mutation decoded and was handed to the
     * applier, which is what the direct ack claims.
     */
    suspend fun onDirectMutation(
        address: String,
        plaintext: ByteArray,
        isDelete: Boolean,
    ): Boolean = handleReceivedMutation(
        address,
        plaintext,
        isDelete,
        System.currentTimeMillis(),
    )

    /**
     * One 1:1 reaction that arrived over the direct
     * channel (Kristin, 2027-01-01): the DTLS session
     * (fingerprint exchanged inside the Olm-encrypted
     * signal) is the authentication, and the tapback
     * folds through the same [handleDecryptedReaction]
     * path as a decrypted SMS reaction — same target
     * matching, same notification, same sync to linked
     * devices. Returns `true` only when the reaction
     * decoded and folded (or was already folded, the
     * dedupe hit), which is what the direct ack claims;
     * `false` (client mode, direct turned off, peer not
     * ENCRYPTED, undecodable tapback, no target matched)
     * withholds the ack and the sender falls back to the
     * encrypted SMS packet exactly once, whose
     * fall-through then preserves the body as a message
     * exactly as today. A blocked sender's reaction is
     * dropped and acked, like a direct text: withholding
     * the ack would only spend the sender's SMS to reach
     * the same drop.
     */
    @Suppress("ReturnCount")
    suspend fun onDirectReaction(
        address: String,
        reaction: com.relay.sms.direct.DirectReactionCodec.Reaction,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val appSettings = settings?.hydratedOrNull() ?: AppSettings()
        if (appSettings.mode == DeviceMode.CLIENT ||
            !appSettings.encryption.directExtras
        ) {
            return false
        }
        if (runCatching { blockedRepo?.isBlocked(address) }.getOrNull() == true) {
            return true
        }
        if (runCatching { peers.state(address) }.getOrNull() != StoredPeerState.ENCRYPTED) {
            return false
        }
        val dateMs = reaction.sentAtMs.coerceIn(
            now - DIRECT_TEXT_MAX_AGE_MS,
            now + DIRECT_TEXT_MAX_SKEW_MS,
        )
        return handleDecryptedReaction(
            address = address,
            plaintext = reaction.tapbackBody,
            telephonyUri = null,
            dateMs = dateMs,
            subId = null,
            newSession = false,
            now = now,
            direct = true,
        )
    }

    /**
     * One encrypted group fragment set that arrived over a
     * member's direct channel (Kristin 2027-01-01, Relay
     * direct groups): the SAME sender-key fragments the SMS
     * path carries, fed through the same [handleFragment]
     * reassembly/decrypt/insert pipeline — group
     * authentication, dedupe on the fragment message id,
     * notification and linked-device sync are unchanged.
     * Returns `true` only when the set decrypted (recovered,
     * including a dedupe hit on an earlier SMS/direct copy),
     * which is what the direct ack claims; `false` (client
     * mode, direct off, peer not ENCRYPTED, malformed or
     * mixed fragment set, decrypt failure) withholds the
     * ack and the sender falls back to the encrypted SMS
     * fragments exactly once for this member. A blocked
     * sender's set is dropped and acked, like a direct text.
     */
    @Suppress("ReturnCount")
    suspend fun onDirectGroupFragments(
        address: String,
        group: com.relay.sms.direct.DirectGroupCodec.GroupFragments,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val appSettings = settings?.hydratedOrNull() ?: AppSettings()
        if (appSettings.mode == DeviceMode.CLIENT ||
            !appSettings.encryption.directExtras
        ) {
            return false
        }
        if (runCatching { blockedRepo?.isBlocked(address) }.getOrNull() == true) {
            return true
        }
        if (runCatching { peers.state(address) }.getOrNull() != StoredPeerState.ENCRYPTED) {
            return false
        }
        val parsed = group.fragments.map { E2eWireFormat.parseFragment(it) }
        if (parsed.any { it == null }) return false
        val fragments = parsed.filterNotNull()
        val messageId = fragments.first().messageId
        val total = fragments.first().total
        val completeSet = fragments.size == total &&
            fragments.all { it.messageId == messageId && it.total == total } &&
            fragments.map { it.index }.toSet() == (1..total).toSet()
        if (!completeSet) return false
        for (fragment in fragments) {
            handleFragment(
                address = address,
                fragment = fragment,
                telephonyUri = null,
                dateMs = now,
                subId = null,
                now = now,
            )
        }
        return isSetProcessed(address, messageId)
    }

    /**
     * One 1:1 text that arrived over the direct channel
     * (Slice 1): the DTLS session (fingerprint exchanged
     * inside the Olm-encrypted signal) is the authentication,
     * and the envelope inserts through the same
     * [insertDecryptedText] path as a decrypted SMS text —
     * same row shape, same disappearing-timer snapshot from
     * the insert trigger, same pending-mutation apply, same
     * notification — plus the plaintext provider row a
     * direct-carried text needs for SMS-app transfer.
     * Returns `true` only after the durable insert or a
     * scoped-UUID dedupe hit, which is what the direct ack
     * claims; `false` (client mode, direct turned off, peer
     * not ENCRYPTED, malformed or unidentified envelope)
     * withholds the ack and the sender falls back to the
     * encrypted SMS fragments exactly once. A blocked
     * sender's text is dropped and acked: the discard is
     * this phone's choice, and withholding the ack would
     * only spend the sender's SMS to reach the same drop.
     * Carrier-safe mode accepts: riding an already-open
     * channel spends no SMS.
     */
    @Suppress("ReturnCount")
    suspend fun onDirectText(
        address: String,
        text: com.relay.sms.direct.DirectTextCodec.Text,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val appSettings = settings?.hydratedOrNull() ?: AppSettings()
        if (appSettings.mode == DeviceMode.CLIENT ||
            !appSettings.encryption.directExtras
        ) {
            return false
        }
        if (runCatching { blockedRepo?.isBlocked(address) }.getOrNull() == true) {
            return true
        }
        if (runCatching { peers.state(address) }.getOrNull() != StoredPeerState.ENCRYPTED) {
            return false
        }
        // The sender's date is the row date (ordering +
        // disappearing), clamped against a skewed peer clock:
        // a live channel cannot carry a day-old text, and a
        // future date would pin the thread preview ahead.
        val dateMs = text.sentAtMs.coerceIn(now - DIRECT_TEXT_MAX_AGE_MS, now + DIRECT_TEXT_MAX_SKEW_MS)
        return when (text.kind) {
            com.relay.sms.direct.DirectTextCodec.Kind.IDENTIFIED -> {
                val identified = E2eMessageMutationCodec
                    .decodeIdentifiedBytes(text.payload) ?: return false
                insertDecryptedText(
                    address = address,
                    plaintext = identified.body,
                    telephonyUri = null,
                    dateMs = dateMs,
                    subId = null,
                    newSession = false,
                    now = now,
                    e2eMessageId = identified.id,
                    directText = true,
                )
            }
            com.relay.sms.direct.DirectTextCodec.Kind.REPLY -> {
                val envelope = E2eReplyEnvelope.decodeBytes(text.payload)
                    ?: return false
                // No UUID, no dedupe key: withhold the ack and
                // let the SMS path carry it as a legacy reply.
                val e2eMessageId = envelope.e2eMessageId ?: return false
                insertDecryptedText(
                    address = address,
                    plaintext = envelope.body,
                    telephonyUri = null,
                    dateMs = dateMs,
                    subId = null,
                    newSession = false,
                    now = now,
                    replyQuote = envelope.quote,
                    e2eMessageId = e2eMessageId,
                    directText = true,
                )
            }
        }
    }

    private suspend fun handleReceivedMutation(
        address: String,
        plaintext: ByteArray,
        isDelete: Boolean,
        now: Long,
    ): Boolean {
        val mutation = E2eMessageMutationCodec.decodeMutationBytes(plaintext, isDelete)
        if (mutation == null) {
            Timber.i("E2E: malformed edit/delete mutation dropped")
            return false
        }
        val conversationId = activityDeps.conversationRepo
            ?.findOneToOneConversationId(address)
        val applier = activityDeps.mutationApplier?.get() ?: return false
        applier.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeOneToOne(address),
            senderAddress = address,
            mutation = mutation,
            isDelete = isDelete,
            conversationId = conversationId,
            now = now,
        )
        return true
    }

    /**
     * Disappearing setting, 1:1: resolve the sender's thread
     * (read-only — a setting packet alone must not conjure a
     * thread; an encrypted peer's thread exists in practice)
     * and hand off to the manager's LWW apply. No thread, no
     * manager, or a malformed packet drops silently.
     */
    private suspend fun handleReceivedDisappearingSetting(
        address: String,
        plaintext: ByteArray,
        now: Long,
    ) {
        val manager = disappearingSettingManager ?: return
        val conversationId = activityDeps.conversationRepo
            ?.findOneToOneConversationId(address) ?: return
        manager.onSettingReceived(address, conversationId, plaintext, now)
    }

    /** Disappearing setting, group form: resolve the group thread, then LWW-apply. */
    private suspend fun handleReceivedGroupDisappearingSetting(
        address: String,
        decrypted: GroupDecrypted,
        now: Long,
    ) {
        val manager = disappearingSettingManager ?: return
        val conversationId = groupSessions
            .conversationIdForGroup(decrypted.groupId, decrypted.members) ?: return
        manager.onSettingReceived(address, conversationId, decrypted.plaintextBytes, now)
    }

    /**
     * Round 49 — a group message (GROUP_TEXT / GROUP_REACTION):
     * decrypt with the sender's sender key, then insert or fold.
     * An undecryptable message becomes a placeholder + a key
     * request (see [handleUndecryptableGroupMessage]).
     *
     * Round 54 — a group media key (GROUP_MEDIA_KEY): decrypt
     * with the sender's sender key, then decode the plaintext as
     * a [E2eMediaKeyMessage] and store it — nothing else (no
     * message, no notification, no notice, exactly like the 1:1
     * MEDIA_KEY branch). An undecryptable media key sends a key
     * request but inserts NO placeholder: there is no message to
     * show, the MMS part itself carries the visible state
     * (pending → failed).
     */
    private suspend fun handleGroupMessage(
        address: String,
        messageId: String,
        payload: E2eWireFormat.DecodedPayload,
        base64: String,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
        now: Long,
        fromRepair: Boolean,
    ) {
        val envelope = E2eGroupWireFormat.parseEnvelope(payload.message.bytes)
        if (envelope != null && groupSessions.isTombstoned(envelope.groupIdHex)) return
        val decrypted = groupSessions.decryptGroupMessage(address, payload.message.bytes)
        if (decrypted == null) {
            handleUndecryptableGroupMessage(
                address,
                payload,
                base64,
                telephonyUri,
                dateMs,
                subId,
                now,
                // Repair-fed group failure: no placeholder AND no
                // key request (2026-12-13). Re-feeding old sets in
                // the background must never emit visible RLY1
                // fragments to a peer who may not be in Relay /
                // not default; a genuinely new live message still
                // triggers one request. A GROUP_MEDIA_KEY never
                // had a placeholder.
                // Edit/delete — a group mutation, like a media
                // key, has no bubble of its own: no placeholder.
                // 2026-12-15 — the visible-text rule
                // ([DecryptFailureRecoveryPolicy.showsPlaceholder]):
                // a group reaction / media key / mutation has no
                // bubble, so it mints no placeholder either.
                withPlaceholder =
                DecryptFailureRecoveryPolicy.showsPlaceholder(payload.payloadType) &&
                    !fromRepair,
                // Freshness too (2026-12-13 app-open pings): only
                // a genuinely new message (sent within a day)
                // may ask for a key. An old undecryptable set
                // surfacing late — import, repair, carrier
                // redelivery — must not emit a request on app
                // open; the next fresh group message will.
                allowKeyRequest = !fromRepair &&
                    dateMs > 0 && now - dateMs in -3_600_000L..86_400_000L,
            )
            return
        }
        // Round 63 — a group set counts as recovered only when it
        // decrypted (see [isSetProcessed]).
        markRecovered(address to messageId)
        when (payload.payloadType) {
            E2eWireFormat.PayloadType.GROUP_TEXT ->
                insertDecryptedGroupText(
                    address,
                    decrypted.plaintext,
                    decrypted.groupId,
                    decrypted.members,
                    telephonyUri,
                    dateMs,
                    subId,
                    now,
                    fragmentMessageId = messageId,
                )
            // Item 7 — a group reply: the plaintext is the reply
            // envelope. A malformed envelope falls back to the raw
            // plaintext, like the 1:1 path above.
            E2eWireFormat.PayloadType.GROUP_TEXT_REPLY -> {
                val envelope = E2eReplyEnvelope.decodeBytes(decrypted.plaintextBytes)
                if (envelope != null) {
                    insertDecryptedGroupText(
                        address,
                        envelope.body,
                        decrypted.groupId,
                        decrypted.members,
                        telephonyUri,
                        dateMs,
                        subId,
                        now,
                        replyQuote = envelope.quote,
                        e2eMessageId = envelope.e2eMessageId,
                        fragmentMessageId = messageId,
                    )
                } else {
                    insertDecryptedGroupText(
                        address,
                        decrypted.plaintext,
                        decrypted.groupId,
                        decrypted.members,
                        telephonyUri,
                        dateMs,
                        subId,
                        now,
                        fragmentMessageId = messageId,
                    )
                }
            }
            // Edit/delete — a group identified text: the strict
            // UUID envelope under the sender key. Malformed is
            // dropped, never displayed as raw JSON.
            E2eWireFormat.PayloadType.GROUP_IDENTIFIED_TEXT -> {
                val identified = E2eMessageMutationCodec.decodeIdentifiedBytes(decrypted.plaintextBytes)
                if (identified != null) {
                    insertDecryptedGroupText(
                        address,
                        identified.body,
                        decrypted.groupId,
                        decrypted.members,
                        telephonyUri,
                        dateMs,
                        subId,
                        now,
                        e2eMessageId = identified.id,
                        fragmentMessageId = messageId,
                    )
                } else {
                    Timber.i("E2E: malformed group identified text dropped")
                }
            }
            // Edit/delete — one authenticated group mutation:
            // the sender-key decrypt above is the authentication;
            // the applier checks the target row itself.
            E2eWireFormat.PayloadType.GROUP_MESSAGE_EDIT ->
                handleReceivedGroupMutation(address, decrypted, isDelete = false, now)
            E2eWireFormat.PayloadType.GROUP_MESSAGE_DELETE ->
                handleReceivedGroupMutation(address, decrypted, isDelete = true, now)
            // Disappearing setting, group form: the sender-key
            // decrypt above is the authentication; the manager
            // applies it last-writer-wins. Safe from repair,
            // like the 1:1 form.
            E2eWireFormat.PayloadType.GROUP_DISAPPEARING_SETTING ->
                handleReceivedGroupDisappearingSetting(address, decrypted, now)
            E2eWireFormat.PayloadType.GROUP_REACTION ->
                handleDecryptedReaction(
                    address,
                    decrypted.plaintext,
                    telephonyUri,
                    dateMs,
                    subId,
                    newSession = false,
                    now = now,
                    group = decrypted,
                )
            // Round 54 — a group media key: store the key, nothing
            // else. The ciphertext MMS part — which may already
            // have arrived (pending, waiting for this key) or may
            // arrive later (the key waits) — decrypts against it
            // on view. A malformed key JSON is dropped silently,
            // as in [handleDecryptedMediaKey]: a malformed key is
            // not a message, and the part stays pending until its
            // key arrives (or the 24-hour prune fails it).
            E2eWireFormat.PayloadType.GROUP_MEDIA_KEY ->
                handleDecryptedGroupMediaKey(decrypted.plaintextBytes, now)
            // 1:1 payloads never arrive with a GROUP message
            // type — wire pairing (E2eWireFormat.isValidPairing)
            // rejects them at parse time. Listed so the `when`
            // stays exhaustive.
            E2eWireFormat.PayloadType.TEXT,
            E2eWireFormat.PayloadType.TEXT_REPLY,
            E2eWireFormat.PayloadType.REACTION,
            E2eWireFormat.PayloadType.MEDIA_KEY,
            E2eWireFormat.PayloadType.SENDER_KEY,
            E2eWireFormat.PayloadType.GROUP_KEY_REQUEST,
            E2eWireFormat.PayloadType.MEDIA_KEY_REQUEST,
            E2eWireFormat.PayloadType.CHUNK_REQUEST,
            E2eWireFormat.PayloadType.IDENTIFIED_TEXT,
            E2eWireFormat.PayloadType.MESSAGE_EDIT,
            E2eWireFormat.PayloadType.MESSAGE_DELETE,
            E2eWireFormat.PayloadType.GROUP_LEAVE,
            E2eWireFormat.PayloadType.DISAPPEARING_SETTING,
            E2eWireFormat.PayloadType.WEBRTC_SIGNAL,
            -> Unit
        }
        // Readable storage ON: group internal payloads leave
        // no garbled fragment rows either (see the 1:1
        // dispatch cleanup).
        if (payload.payloadType !in GROUP_TEXT_PAYLOAD_TYPES) {
            runCatching {
                if (plaintextSystemStorage()) {
                    telephonyReader?.deleteFragmentRows(address, messageId)
                }
            }.onFailure {
                Timber.w(it, "E2E: group control fragment cleanup failed")
            }
        }
    }

    /** Round 54 — a decrypted group media key: decode + store, nothing else. */
    private suspend fun handleDecryptedGroupMediaKey(plaintext: ByteArray, now: Long) {
        val keys = decodeMediaKeys(plaintext)
        if (keys.isEmpty()) {
            Timber.i("E2E: malformed group media key message dropped")
            return
        }
        val key = keys.first()
        // Thumbnail file BEFORE the key row: storing the key
        // re-emits the thread/sync flows, and that emission must
        // already see the preview file — the other order left
        // the receiving card grey until the next chunk arrived
        // (Kristin 2026-12-06).
        captionRestorer?.storeChunkThumbnail(key)
        keys.forEach { mediaKeys.store(it, now) }
        // Round 71 — the key-arrival caption restore: a group
        // MMS that arrived before its key gets its caption
        // restored into the body + preview now (see
        // [restoreCaption]).
        restoreCaption(key.id)
    }

    /**
     * Round 49 — a decrypted group text: insert into the group
     * conversation (resolved from the key row's member list),
     * record the group activation (once per conversation), and
     * notify like a 1:1 message. When the conversation cannot
     * resolve (our own number is unknown and no stored group
     * matches), the message is dropped — a group message has no
     * 1:1 conversation to fall back to, and showing it in the
     * sender's 1:1 thread would misattribute it.
     */
    private suspend fun insertDecryptedGroupText(
        address: String,
        plaintext: String,
        groupId: String,
        members: List<String>,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
        now: Long,
        /**
         * Item 7 — the explicit reply snapshot (the decrypted
         * `GROUP_TEXT_REPLY` envelope), like [insertDecryptedText].
         */
        replyQuote: ReplyQuote? = null,
        /** Edit/delete — the stable UUID, like [insertDecryptedText]. */
        e2eMessageId: String? = null,
        fragmentMessageId: String? = null,
    ) {
        val conversationId = groupSessions.conversationIdForGroup(groupId, members) ?: return
        val msgId = mirror.upsertIncomingGroupSms(
            conversationId = conversationId,
            senderAddress = address,
            body = plaintext,
            date = dateMs,
            telephonyUri = telephonyUri,
            subId = subId,
            encrypted = true,
            replyQuote = replyQuote,
            e2eMessageId = e2eMessageId,
        )
        applyPlaintextStorage(
            address,
            telephonyUri,
            fragmentMessageId,
            plaintext,
            conversationId,
        )
        // Last-seen on receipt, group half: the sender is a group
        // member — stamp that member's last-seen with the message
        // time (persisted per member — see
        // [PresenceManager.onGroupMessageReceived]).
        activityDeps.presenceManager?.onGroupMessageReceived(
            conversationId,
            address,
            sentAtMs = dateMs,
            nowMs = now,
        )
        activityDeps.typingManager?.onMessageReceived(conversationId, address)
        groupSessions.recordGroupActivated(conversationId, now)
        // Edit/delete — apply a mutation that arrived before
        // this original before notifying (see [insertDecryptedText]).
        val outcome = if (e2eMessageId != null) {
            activityDeps.mutationApplier?.get()?.onOriginalInserted(
                msgId,
                E2eMessageMutationApplier.scopeGroup(groupId),
                address,
            )
        } else {
            null
        }
        if (outcome?.deleted == true) return
        notifier.notifyIncoming(
            address = address,
            body = outcome?.body ?: plaintext,
            messageId = msgId,
            conversationId = conversationId,
        )
    }

    /**
     * Edit/delete — one authenticated group mutation: strict-decode
     * the envelope and hand it to the applier, scoped by group id
     * and the sender-key-authenticated sender. A malformed
     * envelope is dropped; it is not a message.
     */
    private suspend fun handleReceivedGroupMutation(
        address: String,
        decrypted: GroupDecrypted,
        isDelete: Boolean,
        now: Long,
    ) {
        val mutation = E2eMessageMutationCodec.decodeMutationBytes(decrypted.plaintextBytes, isDelete)
        if (mutation == null) {
            Timber.i("E2E: malformed group edit/delete mutation dropped")
            return
        }
        val conversationId = groupSessions.conversationIdForGroup(
            decrypted.groupId,
            decrypted.members,
        )
        activityDeps.mutationApplier?.get()?.applyReceived(
            scopeKey = E2eMessageMutationApplier.scopeGroup(decrypted.groupId),
            senderAddress = address,
            mutation = mutation,
            isDelete = isDelete,
            conversationId = conversationId,
            now = now,
        )
    }

    /**
     * Round 49 — an undecryptable group message (unknown sender
     * key, or an AEAD open failure): a placeholder in the group
     * conversation when it resolves from the group id alone, plus
     * a key request to the sender (rate-limited). When the
     * conversation cannot resolve, no placeholder is written —
     * there is no thread to show it in — but the key request
     * still goes out, so the NEXT message from that sender
     * decrypts. The base64 is kept on the placeholder like a 1:1
     * placeholder, but the kept-envelope retry does not cover
     * groups in v1 (design §13.9): this message stays a
     * placeholder even after the key arrives.
     *
     * Round 54 — [withPlaceholder] is false for an undecryptable
     * GROUP_MEDIA_KEY: a key message has no bubble to show, and
     * the MMS part itself carries the visible state — so the key
     * request goes out but nothing is inserted and nothing is
     * notified. The v1 limitation stands: the request recovers
     * the sender key for FUTURE messages only; this file stays
     * pending until the 24-hour prune fails it (design §13.7).
     *
     * Repair-fed failures ([fromRepair] at the caller) pass
     * [allowKeyRequest] false: background repair of old sets
     * sends nothing. Only a live undecryptable message asks.
     */
    private suspend fun handleUndecryptableGroupMessage(
        address: String,
        payload: E2eWireFormat.DecodedPayload,
        base64: String,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
        now: Long,
        withPlaceholder: Boolean = true,
        allowKeyRequest: Boolean = true,
    ) {
        val envelope = E2eGroupWireFormat.parseEnvelope(payload.message.bytes)
        if (envelope != null && groupSessions.isTombstoned(envelope.groupIdHex)) return
        if (envelope == null) {
            Timber.i("E2E: group message with a malformed envelope dropped")
            return
        }
        val conversationId = groupSessions.conversationIdForGroup(envelope.groupIdHex, members = null)
        if (withPlaceholder && conversationId != null) {
            val msgId = mirror.upsertIncomingGroupSms(
                conversationId = conversationId,
                senderAddress = address,
                body = "",
                date = dateMs,
                telephonyUri = telephonyUri,
                subId = subId,
                encrypted = true,
                // Round 68 — a placeholder is content the user
                // cannot read: it inserts read, with no unread bump.
                read = true,
            )
            messageDao.markDecryptFailed(msgId, base64)
            // Round 67 — no notification: a decrypt failure is
            // silent on every path now (the placeholder still
            // renders, the key request below still goes out).
        }
        if (allowKeyRequest) groupSessions.requestSenderKey(envelope.groupIdHex, address, subId, now)
    }

    /**
     * An encrypted reaction: the plaintext is the tapback string (design
     * §3.2 — "the existing reaction payload, encrypted"). Fold it onto
     * its target like a plain tapback; when no target matches, store the
     * decrypted body verbatim (the plain path's fall-through) so nothing
     * is silently lost. Round 49 — [group] is the decrypted group
     * message for a GROUP_REACTION: the fall-through inserts into
     * the GROUP conversation (never the 1:1), and a folded group
     * reaction records the group activation instead of the 1:1 one.
     *
     * Relay direct groups (2027-01-01) — the fold itself is now
     * SCOPED to the decrypted group conversation
     * ([ConversationMirror.applyIncomingReaction]'s
     * `onlyConversationId`). Unscoped, it searched the reactor's
     * 1:1 thread first: on phones where that thread held the same
     * quoted text (or any message, for a no-preview reaction) the
     * badge landed there — notification posted, group thread
     * showing no reaction — while other phones folded onto the
     * group target. The fragment-set dedupe then dropped the SMS
     * copy, so nothing ever corrected the misfold. A group whose
     * conversation cannot resolve does not fold at all (never the
     * 1:1); the fall-through below drops it with the group text
     * path's same resolution.
     */
    private suspend fun handleDecryptedReaction(
        address: String,
        plaintext: String,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
        newSession: Boolean,
        now: Long,
        group: GroupDecrypted? = null,
        direct: Boolean = false,
    ): Boolean {
        val decoded = IncomingReactionDecoder.decode(plaintext)
        // The decrypted group names its conversation: resolve it
        // once and scope the fold to it (see the header note). A
        // group reaction whose conversation does not resolve must
        // not fall back to the unscoped 1:1-first search.
        val groupConversationId = group?.let {
            groupSessions.conversationIdForGroup(it.groupId, it.members)
        }
        val applied = decoded?.let {
            if (group != null && groupConversationId == null) {
                null
            } else {
                runCatching {
                    mirror.applyIncomingReaction(
                        address = address,
                        emoji = it.emoji,
                        bodyPrefix = it.previewPrefix,
                        kind = it.kind,
                        wasTruncated = it.wasTruncated,
                        isRemoval = it.isRemoval,
                        targetsImage = it.targetsImage,
                        targetMedia = it.targetMedia,
                        reactionDateMs = dateMs,
                        onlyConversationId = groupConversationId,
                    )
                }.getOrNull()
            }
        }
        if (decoded == null || applied == null) {
            // Direct: no fold, no ack — the sender's one SMS
            // fallback carries it and that path's fall-through
            // below preserves the body. Inserting here AND
            // acking would strand a bubble the SMS path would
            // have folded; inserting without acking would
            // duplicate it when the fallback lands.
            if (direct) return false
            // No fold: the decrypted body becomes a message, as on the
            // plain path when a tapback matches nothing — in the group
            // conversation for a group reaction, never the 1:1.
            if (group != null) {
                insertDecryptedGroupText(
                    address,
                    plaintext,
                    group.groupId,
                    group.members,
                    telephonyUri,
                    dateMs,
                    subId,
                    now,
                )
            } else {
                insertDecryptedText(address, plaintext, telephonyUri, dateMs, subId, newSession, now)
            }
            return false
        }
        // Round 68 — the folded reaction's poison-pill sentinel,
        // mirroring the plain path (SmsDeliverReceiver): without
        // it the repair's URI-based dedup cannot recognise this
        // folded E2E reaction as handled, and re-feeds +
        // re-notifies it on every repair run. For a GROUP
        // reaction the sentinel lands in the sender's 1:1
        // conversation (the sentinel derives it from the sender
        // address), but the dedup check is URI-global so it still
        // works — and the sentinel is hidden + read, so it never
        // badges or shows. Runs for removals too, like the plain
        // path; a null/blank URI is a no-op inside the mirror.
        mirror.upsertReactionSentinel(address, telephonyUri, dateMs)
        if (group != null) {
            groupSessions.recordGroupActivated(applied.conversationId, now)
        } else if (newSession) {
            // Round 57 — "[Name] is on Relay!": only a genuinely
            // NEW activation earns the popup (see [insertDecryptedText]).
            if (notices.recordActivated(applied.conversationId, now)) {
                activatedNotifier?.notifyActivated(address, applied.conversationId)
            }
        }
        // A removal only clears the badge — nothing to notify about.
        // Round 70 — same for a re-fold: the repair re-fed a fragment
        // set whose reaction was already folded (before round 68, so
        // it carries no sentinel), and the badge is already on the
        // target — nothing new to announce. The sentinel above is
        // still written, so the next repair run skips the set.
        if (decoded.isRemoval || applied.wasAlreadyPresent) return true
        // Otherwise notify like the plain reaction path does.
        val targetPreview = applied.targetBody.stripInvisibleChars().trim().take(80)
        val notifBody = if (targetPreview.isEmpty()) {
            context.getString(R.string.reaction_notif_body_no_preview, decoded.emoji)
        } else {
            context.getString(
                R.string.reaction_notif_body_with_preview,
                decoded.emoji,
                targetPreview,
            )
        }
        notifier.notifyIncoming(
            address = address,
            body = notifBody,
            messageId = applied.targetMessageId,
            conversationId = applied.conversationId,
        )
        return true
    }

    /**
     * Round 48 — an encrypted media key message: the plaintext is
     * the key JSON ([E2eMediaKeyMessage.decode]). On success the
     * key is stored; the ciphertext MMS part — which may already
     * have arrived (pending, waiting for this key) or may arrive
     * later (the key waits) — decrypts against it on view.
     * Pending is derived (encrypted + not failed + no key row),
     * so nothing is written to the message table here, EXCEPT
     * the round-71 caption restore ([restoreCaption]): when the
     * part already arrived, its decrypted caption is written
     * into the body + preview. The thread's key Flow re-emits
     * and the pending row flips to the decrypted bubble, and
     * the sync engine re-pushes the conversation on the store's
     * arrival signal.
     *
     * A malformed key is dropped SILENTLY: no placeholder, no
     * notification, no re-probe — a malformed key is not a
     * message, and the part stays pending until its key arrives
     * (or the 24-hour prune fails it). Only the error class is
     * logged — never key bytes. Note the asymmetry with the text
     * path: a key message whose SESSION decrypt fails never
     * reaches this method (it becomes a placeholder + re-probe
     * like any undecryptable payload — we cannot even tell it
     * was a key message). Only a successfully-decrypted but
     * malformed key skips the re-probe.
     */
    /**
     * Direct media: the key payload rode the BEGIN header
     * instead of an Olm SMS. The payload bytes are the same
     * plaintext a decrypted key message carries, so the
     * store path is identical. Returns false on a malformed
     * payload so the receiver can refuse the op and the
     * sender falls back to key SMS + MMS.
     */
    suspend fun onDirectMediaKey(payload: ByteArray): Boolean {
        if (decodeMediaKeys(payload).isEmpty()) return false
        handleDecryptedMediaKey(payload, System.currentTimeMillis())
        return true
    }

    private suspend fun handleDecryptedMediaKey(plaintext: ByteArray, now: Long) {
        val keys = decodeMediaKeys(plaintext)
        if (keys.isEmpty()) {
            Timber.i("E2E: malformed media key message dropped")
            return
        }
        val key = keys.first()
        // Thumbnail file BEFORE the key row: storing the key
        // re-emits the thread/sync flows, and that emission must
        // already see the preview file — the other order left
        // the receiving card grey until the next chunk arrived
        // (Kristin 2026-12-06).
        captionRestorer?.storeChunkThumbnail(key)
        keys.forEach { mediaKeys.store(it, now) }
        // Round 71 — the key-arrival caption restore: an MMS
        // that arrived before its key gets its caption restored
        // into the body + preview now (see [restoreCaption]).
        restoreCaption(key.id)
    }

    /** Binary v4, v1/v3 single key, or v2 transfer envelope expanded. */
    private fun decodeMediaKeys(plaintext: ByteArray): List<E2eMediaKeyMessage.MediaKey> {
        E2eMediaKeyMessage.decodeBinary(plaintext)?.let { return listOf(it) }
        E2eMediaKeyMessage.decodeTransferBinary(plaintext)?.let {
            return E2eMediaKeyMessage.expandTransfer(it)
        }
        val text = plaintext.toString(Charsets.UTF_8)
        return E2eMediaKeyMessage.decodeTransfer(text)
            ?.let { E2eMediaKeyMessage.expandTransfer(it) }
            ?: listOfNotNull(E2eMediaKeyMessage.decode(text))
    }

    /**
     * Chunk recovery — a decrypted missing-chunk request:
     * decode strictly ([E2eChunkRequestMessage.decode] — caps
     * and allowlists included) and hand off to the responder.
     * A malformed request is dropped silently, like a malformed
     * media key: no placeholder, no notification, no re-probe.
     */
    private suspend fun handleChunkRequest(
        address: String,
        plaintext: ByteArray,
        subId: Int?,
        now: Long,
    ) {
        // The v2 shape of this payload is a transfer cancel
        // (see E2eChunkCancelMessage); older builds decode it
        // as malformed and drop it silently, like here.
        val cancel = E2eChunkCancelMessage.decodeBytes(plaintext)
        if (cancel != null) {
            activityDeps.chunkRequestHandler?.get()?.onChunkCancel(
                address,
                cancel,
                now,
            )
            return
        }
        val request = E2eChunkRequestMessage.decodeBytes(plaintext)
        if (request == null) {
            Timber.i("E2E: malformed chunk request dropped")
            return
        }
        with(E2eChunkRequestMessage) {
            activityDeps.chunkRequestHandler?.get()?.onChunkRequest(
                address,
                request.toChunkRequest(),
                subId,
                now,
            )
        }
    }

    /**
     * Round 71 — the key-arrival caption restore, shared by the
     * 1:1 and group media-key branches. The restorer writes the
     * decrypted caption into the already-arrived message's body
     * and, when it is still the newest, the conversation
     * preview. When the message is still unread, the
     * notification is re-posted with the caption: same
     * conversation tag and message id, so it updates the
     * notification the MMS arrival posted with the media label
     * in place instead of stacking a second one. A message the
     * user already read gets its body + preview restored but
     * no notification — reopening the shade for a read message
     * would be noise. Never throws: a restore or notify
     * failure leaves the thread's live caption as the fallback.
     */
    private suspend fun restoreCaption(fileId: String) {
        val restorer = captionRestorer ?: return
        // Caption restore first; when there is no caption to
        // restore, the key-arrival notice still posts the one
        // notification the MMS ingest suppressed while the key
        // was pending (HD chunk or plain encrypted media alike).
        val restored = runCatchingCancellable { restorer.restoreForFileId(fileId) }
            .getOrNull()
            ?: runCatchingCancellable { restorer.noticeForFileId(fileId) }.getOrNull()
            ?: return
        if (!restored.wasUnread) return
        val decision = runCatchingCancellable {
            activityDeps.chunkGate?.decisionForMessage(restored.conversationId, restored.messageId)
        }.getOrNull()
        if (
            decision is
            com.relay.sms.system.notifications.ChunkNotificationGate.Decision.Suppress
        ) {
            return
        }
        runCatchingCancellable {
            notifier.notifyIncoming(
                address = restored.address,
                body = restored.caption,
                messageId = restored.messageId,
                conversationId = restored.conversationId,
            )
        }.onFailure { Timber.w(it, "E2E: caption restore notification failed") }
    }

    /**
     * The undecryptable placeholder (design §3.5, §6.5): an empty-bodied
     * row with `encrypted = 1` / `decrypt_failed = 1` and the raw base64
     * kept for a later retry. The thread renders it as "This message
     * couldn't be decrypted." — the ciphertext is never shown.
     *
     * Round 67 — the placeholder is silent: no notification on any
     * path (live or repair-fed).
     *
     * Round 68 — the placeholder is also read on insert, with no
     * unread bump: it is content the user cannot read, so it must
     * never badge. Placeholders already on the phone are cleared
     * by a one-shot startup pass (see [com.relay.sms.system.startup
     * .StartupMigrations]).
     */
    private suspend fun insertPlaceholder(
        address: String,
        base64Ciphertext: String,
        telephonyUri: String?,
        dateMs: Long,
        subId: Int?,
    ) {
        val msgId = mirror.upsertIncomingSmsResult(
            address = address,
            body = "",
            date = dateMs,
            telephonyUri = telephonyUri,
            subId = subId,
            encrypted = true,
            read = true,
        ).id
        messageDao.markDecryptFailed(msgId, base64Ciphertext)
    }

    /** Records a set as handled; `false` when it was already handled. Bounded, oldest-first eviction. */
    private fun markProcessed(key: Pair<String, String>): Boolean = synchronized(processedLock) {
        val added = processedSets.add(key)
        if (processedSets.size > MAX_PROCESSED_SETS) {
            processedSets.remove(processedSets.first())
        }
        added
    }

    /** Records a set as successfully decrypted. Bounded, oldest-first eviction, same cap. */
    private fun markRecovered(key: Pair<String, String>) = synchronized(processedLock) {
        recoveredSets.add(key)
        if (recoveredSets.size > MAX_PROCESSED_SETS) {
            recoveredSets.remove(recoveredSets.first())
        }
    }

    /**
     * Round 62 — whether this (sender, message id) set was already
     * handled (reassembled, whether it then decrypted or became a
     * placeholder). Read-only query for [MissedEncryptedRepair]'s
     * recovered-count: the repair feeds a set through
     * [handleFragment] and counts it once this flips. In-memory
     * only, like [processedSets] itself — a set handled in an
     * earlier process is recognised by its mirrored telephony URI
     * instead (see the repair).
     *
     * Round 63 — the meaning narrowed: this now flips ONLY on a
     * successful decrypt. A placeholder-only handling leaves it
     * false, so the repair can no longer report an undecryptable
     * set as recovered. Duplicate suppression still uses
     * [processedSets] and is unaffected: a re-sent set that
     * decrypted the first time still reads true here, and one
     * that became a placeholder the first time still reads false.
     */
    fun isSetProcessed(address: String, messageId: String): Boolean = synchronized(processedLock) {
        address to messageId in recoveredSets
    }

    companion object {
        /** Payload types that insert a visible text bubble. */
        private val TEXT_PAYLOAD_TYPES = setOf(
            E2eWireFormat.PayloadType.TEXT,
            E2eWireFormat.PayloadType.TEXT_REPLY,
            E2eWireFormat.PayloadType.IDENTIFIED_TEXT,
        )

        /** Group payload types that insert a visible text bubble. */
        private val GROUP_TEXT_PAYLOAD_TYPES = setOf(
            E2eWireFormat.PayloadType.GROUP_TEXT,
            E2eWireFormat.PayloadType.GROUP_TEXT_REPLY,
            E2eWireFormat.PayloadType.GROUP_IDENTIFIED_TEXT,
        )

        /** Completed sets remembered as handled (duplicate suppression for sender retries). */
        const val MAX_PROCESSED_SETS = 256

        /** Direct text: oldest sender date accepted as the row date. */
        const val DIRECT_TEXT_MAX_AGE_MS = 24 * 60 * 60 * 1000L

        /** Direct text: furthest future sender date accepted as the row date. */
        const val DIRECT_TEXT_MAX_SKEW_MS = 60 * 60 * 1000L

        /**
         * Round 46 — DEACTIVATED grace window (1 hour), re-anchored in
         * round 47: a plain SMS arriving within this window of OUR
         * FIRST encrypted send to the peer does not fire the peer-left
         * fallback — the peer may simply not have flipped to ENCRYPTED
         * yet (it needs our pre-key message first).
         */
        const val DEACTIVATED_GRACE_MS = 60 * 60 * 1000L

        /**
         * Round 47 — DEACTIVATED backstop (24 hours): when no
         * encrypted message ever went out on this session, the peer
         * cannot have flipped to encrypted sending yet, so the
         * peer-left fallback waits this long after the establishment
         * before firing. Past it the exchange is stale — downgrading
         * restarts it via the re-probe, and our next messages go out
         * plain (readable) instead of as fragments the peer cannot
         * read.
         */
        const val DEACTIVATED_NEVER_SENT_MS = 24 * DEACTIVATED_GRACE_MS

        /**
         * Round 48 — consecutive-plain override threshold: this many
         * plain SMS in a row from an ENCRYPTED peer (no encrypted
         * message from them in between) fires the peer-left fallback
         * even inside the grace window. A race produces at most 1-2
         * in-flight plain replies; a genuine switch produces an
         * ongoing plain stream — 3 is the smallest count that
         * separates the two. Derived from the message table, so it
         * survives restarts.
         */
        const val DEACTIVATED_CONSECUTIVE_PLAIN_THRESHOLD = 3
    }
}
