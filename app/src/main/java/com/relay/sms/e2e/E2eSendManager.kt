/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.FirstTextMarkerStore
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.sender.SentSmsRecorder
import com.relay.sms.domain.sender.SmsSender
import com.relay.sms.system.carrier.CarrierBlockStore
import timber.log.Timber
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import com.relay.sms.data.local.db.entity.E2ePeerState as StoredPeerState

/**
 * The [E2eSendGate] implementation (design §3.4): encrypt + fragment +
 * dispatch for 1:1 texts to ENCRYPTED peers.
 *
 * - [decideSend] reads the peer state: ENCRYPTED + within the
 *   8,000-character cap → Encrypted; ENCRYPTED + over the cap →
 *   RefuseOverCap (never a silent fall back to plain); anything else →
 *   Plain. A state-read failure fails OPEN to Plain — the mirror write
 *   that follows would fail on the same broken database anyway.
 * - [sendEncrypted] encrypts with the peer's current session, fragments
 *   via [E2eWireFormat], dispatches each fragment as its own
 *   single-part send, and writes the dispatched fragments to the
 *   system sent box in one batch (ciphertext SMS are stored like
 *   any SMS), with per-fragment
 *   sent/delivery intents. The session is re-pickled right after
 *   encrypting: the ratchet advanced, and the stored pickle must not
 *   lag behind the sent message.
 *
 * Retry (design §3.4): a retry re-sends the FULL fragment set with the
 * SAME message id. Re-encrypting would produce different bytes under
 * the same id and mix two ciphertexts into one set at the receiver —
 * so the first send stores the payload base64 on the message row
 * (`messages.ciphertext`, the same column that holds kept ciphertext
 * for undecryptable incoming rows), and a retry re-fragments those
 * exact bytes. When the row holds no ciphertext (an older build's row,
 * or the store failed), the retry re-encrypts under a FRESH id
 * (derived from local id + attempt) so the new set can never mix with
 * the old partial one.
 *
 * Round 48 — media key messages ([sendMediaKey]): the per-file key +
 * metadata for one encrypted MMS attachment, sent as fragments with
 * payload type MEDIA_KEY. They deliberately do NOT reuse
 * [sendEncrypted]: that path is built around a message row (the
 * fragment-set id derives from the row id, the payload base64 is
 * stored on the row, and the fragment sent/delivery intents update
 * the row's status) — and a key message has no row. Wiring its
 * fragments to the MMS row's id would let a key fragment's async
 * sent-failure mark the MMS FAILED (and its delivery report mark it
 * DELIVERED) even when the MMS itself went out fine. Key fragments
 * therefore travel like handshake texts: a random fragment-set id,
 * no ciphertext stored anywhere, and the diagnostic-only sent
 * intent ([E2eDataSmsSender.sendTextMessage]) whose verdict lands
 * in [E2eDataSmsSentReceiver], never in the message-status
 * receivers. The only signal is the radio's synchronous accept —
 * a refusal fails the send, and the caller ([E2eMediaGateImpl])
 * falls back to plain MMS.
 *
 * The session store, account manager, and crypto are taken lazily (see
 * [E2eProbeManager]): resolving them provisions [E2eCrypto] (the
 * first native call loads the crypto library), and this manager is
 * injected into the send use cases — it must be cheap to construct.
 */
@Singleton
class E2eSendManager @Inject constructor(
    private val peers: E2ePeerRepository,
    private val sessions: dagger.Lazy<E2eSessionStore>,
    private val accountManager: dagger.Lazy<E2eAccountManager>,
    private val crypto: dagger.Lazy<E2eCrypto>,
    private val sender: SmsSender,
    private val recorder: SentSmsRecorder,
    private val messageDao: MessageDao,
    private val probeManager: E2eProbeManager,
    private val dataSmsSender: E2eDataSmsSender,
    // First-text marker claims (one per peer per install).
    // Nullable with a null default so the hand-constructed manager
    // tests keep compiling; Hilt always provides the real store.
    private val markerStore: FirstTextMarkerStore? = null,
    // Diagnostic counter (2026-12-15): counts dispatched
    // encrypted messages for the diagnostics average. Nullable
    // default for hand-constructed tests; Hilt provides it.
    private val smsCounter: com.relay.sms.data.carrier.EncryptedSmsCounter? = null,
    // Direct text (Slice 1): the already-open direct channel
    // first, ack or SMS fallback. Lazy both ways (the direct
    // manager holds a lazy reference back here); nullable
    // for hand-built tests, which then always take SMS.
    private val directExtras:
    dagger.Lazy<com.relay.sms.direct.DirectExtrasManager>? = null,
    // Plaintext system storage toggle (2026-12-29): ON
    // leaves a readable provider row for encrypted texts,
    // OFF leaves ciphertext fragments. Nullable for
    // hand-built tests; absent reads as the default, ON.
    private val settings:
    com.relay.sms.domain.settings.AppSettingsSource? = null,
) : E2eSendGate {

    override suspend fun decideSend(address: String, body: String): E2eSendGate.Decision {
        val state = runCatching { peers.state(address) }.getOrNull()
            ?: return E2eSendGate.Decision.Plain
        if (state != StoredPeerState.ENCRYPTED) return E2eSendGate.Decision.Plain
        return if (E2eWireFormat.plaintextExceedsCap(body)) {
            E2eSendGate.Decision.RefuseOverCap
        } else {
            // Edit/delete — the capability rides the decision so
            // the caller only builds an identified envelope for a
            // peer that declared bit 4. A read failure reads as
            // not capable: the legacy payload is always safe.
            val flags = runCatching { peers.laterCapabilityFlags(address) }.getOrNull()
            E2eSendGate.Decision.Encrypted(
                editDeleteCapable = flags?.editDeleteCapable == true,
                mediaDeleteCapable = flags?.mediaDeleteCapable == true,
                compactBinaryCapable = flags?.compactBinaryCapable == true,
                directTextCapable = flags?.directTextCapable == true,
            )
        }
    }

    override suspend fun sendEncrypted(
        localMessageId: Long,
        address: String,
        body: String,
        date: Long,
        subId: Int?,
        requestDeliveryReport: Boolean,
        attempt: Int,
        payloadType: E2ePayloadType,
    ): Outcome<Unit> {
        if (E2eWireFormat.plaintextExceedsCap(body)) {
            return Outcome.Failure(AppError.Validation("message too long to send encrypted"))
        }
        return sendEncryptedInternal(
            localMessageId,
            address,
            body.toByteArray(Charsets.UTF_8),
            date,
            subId,
            requestDeliveryReport,
            attempt,
            payloadType,
        )
    }

    /**
     * Compact binary twin (flags2 bit 3): [body] is a binary
     * identified/reply envelope, not UTF-8 text. The caller
     * already applied the character cap to the visible body;
     * the fragment budget is enforced by the wire encoder.
     */
    override suspend fun sendEncryptedBytes(
        localMessageId: Long,
        address: String,
        body: ByteArray,
        date: Long,
        subId: Int?,
        requestDeliveryReport: Boolean,
        attempt: Int,
        payloadType: E2ePayloadType,
    ): Outcome<Unit> = sendEncryptedInternal(
        localMessageId,
        address,
        body,
        date,
        subId,
        requestDeliveryReport,
        attempt,
        payloadType,
    )

    private suspend fun sendEncryptedInternal(
        localMessageId: Long,
        address: String,
        body: ByteArray,
        date: Long,
        subId: Int?,
        requestDeliveryReport: Boolean,
        attempt: Int,
        payloadType: E2ePayloadType,
    ): Outcome<Unit> {
        val plan = when (
            val resolution = resolvePlan(localMessageId, address, body, attempt, payloadType)
        ) {
            is Resolution.Ready -> resolution.plan
            is Resolution.Failed -> return Outcome.Failure(resolution.error)
        }
        if (plan is Plan.Fresh) {
            // Keep the payload bytes on the row so a retry re-sends the
            // exact same fragment set (see the class KDoc). A failed
            // store is not fatal: the retry then re-encrypts under a
            // fresh id instead.
            runCatching { messageDao.setCiphertext(localMessageId, plan.base64) }
                .onFailure { Timber.w(it, "E2E: could not store outgoing ciphertext") }
        }
        // The dispatched fragments land in the system sent box in
        // ONE batch (the ciphertext SMS are stored like any SMS,
        // design §3.1) instead of a provider insert per fragment.
        // Only radio-accepted fragments are stored — the same set
        // the per-fragment inserts used to leave there.
        val dispatched = ArrayList<String>(plan.fragments.size)
        for ((index, fragment) in plan.fragments.withIndex()) {
            // Carrier-rate pacing (2026-12-11): user text is
            // never delayed (it only makes internal traffic
            // yield after it); edit/delete mutations are
            // internal traffic and take a per-peer slot, so a
            // send/delete testing cycle cannot fire machine
            // bursts at carrier-flagging rates.
            if (payloadType == E2ePayloadType.MESSAGE_EDIT ||
                payloadType == E2ePayloadType.MESSAGE_DELETE
            ) {
                CarrierBlockStore.paceInternalSend(address)
            } else {
                CarrierBlockStore.noteUserSend(address)
            }
            val result = sender.sendFragment(
                localMessageId = localMessageId,
                destination = address,
                text = fragment,
                fragmentIndex = index,
                fragmentTotal = plan.fragments.size,
                subId = subId,
                requestDeliveryReport = requestDeliveryReport,
                attempt = attempt,
            )
            if (result is Outcome.Failure) {
                recorder.insertSentSmsBatch(address, dispatched, date, subId)
                return result
            }
            dispatched += fragment
        }
        // System-storage copy of the dispatched text
        // (2026-12-29): plaintext storage ON leaves one
        // readable sent-box row linked to the Room row so
        // transferring SMS apps keeps the text; OFF (or a
        // non-text payload, or no visible body) keeps the
        // ciphertext fragment rows. A Vault conversation
        // always keeps fragments, toggle or not (Kristin,
        // 2026-12-29). A retry that already linked a
        // plaintext row writes nothing more.
        val storageRow = if (
            payloadType in COUNTED_TEXT_TYPES &&
            readableStorageAllowed(settings, messageDao, localMessageId)
        ) {
            runCatching { messageDao.findById(localMessageId) }.getOrNull()
        } else {
            null
        }
        val visibleBody = storageRow
            ?.takeIf { it.telephonyUri.isNullOrBlank() }
            ?.body
            ?.takeIf { it.isNotBlank() }
        when {
            storageRow != null && !storageRow.telephonyUri.isNullOrBlank() -> Unit
            visibleBody != null -> runCatching {
                val uri = recorder.insertSentSms(
                    address,
                    visibleBody,
                    date,
                    subId = subId,
                )
                if (uri != null) messageDao.setTelephonyUri(localMessageId, uri)
            }.onFailure {
                Timber.w(it, "E2E: plaintext sent-box row failed")
            }
            // Non-text payloads are internal traffic: with
            // readable storage ON they leave no garbled
            // sent-box rows (see recordControlFragments).
            // Text payloads here are toggle-OFF or Vault —
            // fragments stay, exactly as before.
            else -> if (payloadType in COUNTED_TEXT_TYPES) {
                recorder.insertSentSmsBatch(address, dispatched, date, subId)
            } else {
                recorder.recordControlFragments(
                    settings,
                    address,
                    dispatched,
                    date,
                    subId,
                )
            }
        }
        Timber.i("E2E: encrypted send dispatched (%d fragment(s))", plan.fragments.size)
        if (payloadType in COUNTED_TEXT_TYPES) {
            smsCounter?.recordEncryptedMessage()
        }
        return Outcome.Success(Unit)
    }

    /**
     * Direct text (Slice 1): delegates to the direct manager,
     * which rides an already-open channel or refuses without
     * spending anything. On the peer's ack the text is
     * DELIVERED — stronger proof than a carrier delivery
     * report — and the plaintext system-provider row is
     * written and linked, so transferring to another SMS
     * app keeps the message exactly like a plain SMS (the
     * encrypted-SMS path instead leaves ciphertext fragment
     * rows there). A provider-write failure never un-acks
     * the delivery: the Room row is the message, the
     * provider row is its transfer copy. `false` leaves the
     * row PENDING for the caller's one SMS fallback.
     */
    override suspend fun sendDirectText(
        localMessageId: Long,
        address: String,
        plainBody: String,
        envelope: ByteArray,
        isReply: Boolean,
        date: Long,
        subId: Int?,
    ): Boolean {
        val acked = runCatching {
            directExtras?.get()?.sendTextDirect(
                address = address,
                isReply = isReply,
                envelope = envelope,
                sentAtMs = date,
            ) == true
        }.getOrDefault(false)
        if (!acked) return false
        // Plaintext storage OFF — or a Vault conversation:
        // no provider row at all for a direct text — no
        // carrier fragments exist to leave behind, and
        // writing readable text would defeat the toggle
        // (or the Vault).
        if (readableStorageAllowed(settings, messageDao, localMessageId)) {
            runCatching {
                val uri = recorder.insertSentSms(
                    address,
                    plainBody,
                    date,
                    subId = subId,
                )
                if (uri != null) {
                    messageDao.setTelephonyUri(localMessageId, uri)
                }
            }.onFailure {
                Timber.w(it, "E2E: direct text provider row failed")
            }
        }
        // Direct bolt: the ack IS actual direct delivery.
        // Stamp + DELIVERED in ONE update: separate writes
        // could emit Delivered without the bolt between them.
        runCatching {
            messageDao.markViaDirectDelivered(
                localMessageId,
                com.relay.sms.domain.model.MessageStatus.DELIVERED.rawValue,
            )
        }.onFailure {
            Timber.w(it, "E2E: direct bolt stamp failed")
        }
        return true
    }

    /**
     * Reaction direct (Kristin, 2027-01-01): delegates to
     * the direct manager, which rides an already-open
     * channel or refuses without spending anything. On the
     * peer's ack the reaction is folded there and no SMS
     * is spent; `false` leaves the caller's one encrypted
     * SMS fallback. No provider row and no bolt stamp: a
     * reaction has no bubble of its own — its sentinel row
     * stays hidden exactly as on the SMS path.
     */
    override suspend fun sendDirectReaction(
        address: String,
        tapbackBody: String,
        date: Long,
    ): Boolean = runCatching {
        directExtras?.get()?.sendReactionDirect(
            address = address,
            tapbackBody = tapbackBody,
            sentAtMs = date,
        ) == true
    }.getOrDefault(false)

    override suspend fun sendDirectGroupFragments(
        address: String,
        fragments: List<String>,
    ): Boolean = runCatching {
        directExtras?.get()?.sendGroupFragmentsDirect(
            address = address,
            fragments = fragments,
        ) == true
    }.getOrDefault(false)

    override fun probeForSend(address: String, subId: Int?) {
        probeManager.probeForSend(address, subId)
    }

    /**
     * First-text marker claim: only for a peer that is not
     * ENCRYPTED yet (an encrypted peer needs no marker — the
     * session already proves Relay) and an address that could
     * belong to a Relay user (never a short code or alphanumeric
     * sender). The store's check-and-add makes it once per peer
     * per install; a state-read failure answers `false` (send
     * unmarked) rather than risk marking an encrypted peer.
     */
    override suspend fun claimFirstTextMarker(address: String): Boolean {
        val store = markerStore
        val state = if (store != null && E2eProbePolicy.isProbeableAddress(address)) {
            runCatching { peers.state(address) }.getOrNull()
        } else {
            null
        }
        return if (store != null && state != null && state != StoredPeerState.ENCRYPTED) {
            store.claim(address)
        } else {
            false
        }
    }

    override suspend fun releaseFirstTextMarker(address: String) {
        markerStore?.release(address)
    }

    /**
     * Round 48 — sends one media key message ([E2eMediaKeyMessage]:
     * the per-file key + metadata JSON) to a media-capable peer as
     * encrypted fragments with payload type MEDIA_KEY. [keyJson] is
     * the already-encoded JSON plaintext; [date] is the MMS
     * message's timestamp, written on the fragment rows in the
     * system sent box.
     *
     * No message row is involved (see the class KDoc for why): the
     * fragment-set id is random, no ciphertext is stored, and the
     * fragments go out through [E2eDataSmsSender.sendTextMessage]
     * (diagnostic-only sent intent, no row-coupled status updates).
     * A failure anywhere — no session, encrypt failure, a fragment
     * the radio refuses — returns [Outcome.Failure] and the caller
     * falls back to plain MMS; a fragment accepted by the radio is
     * never retried (there is no MMS retry to attach one to, and
     * the key message is idempotent — a re-send would only
     * duplicate the key row on the receiver).
     */
    suspend fun sendMediaKey(
        address: String,
        keyJson: String,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendMediaKey(address, keyJson.toByteArray(Charsets.UTF_8), date, subId)

    suspend fun sendMediaKey(
        address: String,
        keyPayload: ByteArray,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = keyPayload,
        date = date,
        subId = subId,
        payloadType = E2ePayloadType.MEDIA_KEY,
        kind = DataSmsKind.MEDIA_KEY,
        logLabel = "media key",
    )

    /**
     * Round 67 — sends one 1:1 media key request
     * ([E2eMediaKeyRequestMessage]: the file id, as JSON) to the
     * sender of a keyless relay-media part, as encrypted
     * fragments with payload type MEDIA_KEY_REQUEST. [requestJson]
     * is the already-encoded JSON plaintext; [date] is the
     * undecryptable part's timestamp, written on the fragment
     * rows in the system sent box. Same shape as [sendMediaKey]:
     * no message row, random fragment-set id, diagnostic-only
     * sent intent. Fire-and-forget — the caller ignores the
     * result (a failed request just means this part stays
     * pending until the next thread open re-triggers it).
     */
    suspend fun sendMediaKeyRequest(
        address: String,
        requestJson: String,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = requestJson.toByteArray(Charsets.UTF_8),
        date = date,
        subId = subId,
        payloadType = E2ePayloadType.MEDIA_KEY_REQUEST,
        kind = DataSmsKind.MEDIA_KEY_REQUEST,
        logLabel = "media key request",
    )

    /**
     * Chunk recovery — sends one 1:1 missing-chunk request
     * ([E2eChunkRequestMessage]: the transfer id + missing
     * indices, as JSON) to the sender of a stalled chunked
     * transfer, as encrypted fragments with payload type
     * CHUNK_REQUEST. [requestJson] is the already-encoded JSON
     * plaintext; [date] is the request time, written on the
     * fragment rows in the system sent box. Same shape as
     * [sendMediaKeyRequest]: no message row, random
     * fragment-set id, diagnostic-only sent intent.
     * Fire-and-forget — the caller ignores the result (a failed
     * request just means the transfer stays stalled until the
     * next backoff step re-triggers it). The caller gates on
     * the peer's declared chunk-recovery capability: an old
     * build would turn the unknown payload type into an
     * undecryptable placeholder.
     */
    suspend fun sendChunkRequest(
        address: String,
        requestJson: String,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendChunkRequestBytes(
        address,
        requestJson.toByteArray(Charsets.UTF_8),
        date,
        subId,
    )

    /** Compact binary twin of [sendChunkRequest] (flags2 bit 3). */
    suspend fun sendChunkRequestBytes(
        address: String,
        requestJson: ByteArray,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = requestJson,
        date = date,
        subId = subId,
        payloadType = E2ePayloadType.CHUNK_REQUEST,
        kind = DataSmsKind.CHUNK_REQUEST,
        logLabel = "chunk request",
    )

    /**
     * Edit/delete — sends one 1:1 edit/delete mutation
     * ([E2ePayloadType.MESSAGE_EDIT] / [E2ePayloadType
     * .MESSAGE_DELETE]: the strict mutation envelope JSON) to a
     * peer that declared edit/delete capability, as encrypted
     * fragments. Same shape as [sendChunkRequest]: no message
     * row of its own (the mutation names the original row by
     * UUID), random fragment-set id, diagnostic-only sent
     * intent. The caller ([E2eMessageMutationManager]) applies
     * the mutation locally only when this returns success — a
     * radio refusal leaves the local row untouched.
     */
    suspend fun sendMessageMutation(
        address: String,
        mutationJson: String,
        date: Long,
        subId: Int?,
        payloadType: E2ePayloadType,
    ): Outcome<Unit> = sendMessageMutationBytes(
        address,
        mutationJson.toByteArray(Charsets.UTF_8),
        date,
        subId,
        payloadType,
    )

    /** Compact binary twin of [sendMessageMutation] (flags2 bit 3). */
    suspend fun sendMessageMutationBytes(
        address: String,
        mutationJson: ByteArray,
        date: Long,
        subId: Int?,
        payloadType: E2ePayloadType,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = mutationJson,
        date = date,
        subId = subId,
        payloadType = payloadType,
        kind = DataSmsKind.MESSAGE_MUTATION,
        logLabel = "message mutation",
    )

    /**
     * Round 49 — sends one sender-key distribution
     * ([E2eGroupSenderKeyMessage]: our per-group AES key + the
     * member list, as JSON) to one group member as encrypted
     * fragments with payload type SENDER_KEY. [keyJson] is the
     * already-encoded JSON plaintext; [date] is the group
     * message's timestamp, written on the fragment rows in the
     * system sent box. Same shape as [sendMediaKey]: no message
     * row, random fragment-set id, diagnostic-only sent intent.
     * A failure anywhere returns [Outcome.Failure] and the caller
     * retries the distribution on the next group send; the key
     * message is idempotent, so a re-send is safe (first key wins
     * on the receiver).
     */
    suspend fun sendSenderKey(
        address: String,
        keyJson: String,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendSenderKeyBytes(
        address,
        keyJson.toByteArray(Charsets.UTF_8),
        date,
        subId,
    )

    /** Compact binary twin of [sendSenderKey] (flags2 bit 3). */
    suspend fun sendSenderKeyBytes(
        address: String,
        keyJson: ByteArray,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = keyJson,
        date = date,
        subId = subId,
        payloadType = E2ePayloadType.SENDER_KEY,
        kind = DataSmsKind.SENDER_KEY,
        logLabel = "sender key",
    )

    /**
     * Round 49 — sends one group key request
     * ([E2eGroupSenderKeyMessage]: the group id, as JSON) to one
     * group member as encrypted fragments with payload type
     * GROUP_KEY_REQUEST. [requestJson] is the already-encoded JSON
     * plaintext; [date] is the undecryptable message's timestamp,
     * written on the fragment rows in the system sent box. Same
     * shape as [sendMediaKey]: no message row, random
     * fragment-set id, diagnostic-only sent intent. Fire-and-
     * forget — the caller ignores the result (a failed request
     * just means this message stays a placeholder until the next
     * undecryptable message from that sender re-triggers it).
     */
    suspend fun sendGroupKeyRequest(
        address: String,
        requestJson: String,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendGroupKeyRequestBytes(
        address,
        requestJson.toByteArray(Charsets.UTF_8),
        date,
        subId,
    )

    /** Compact binary twin of [sendGroupKeyRequest] (flags2 bit 3). */
    suspend fun sendGroupKeyRequestBytes(
        address: String,
        requestJson: ByteArray,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = requestJson,
        date = date,
        subId = subId,
        payloadType = E2ePayloadType.GROUP_KEY_REQUEST,
        kind = DataSmsKind.GROUP_KEY_REQUEST,
        logLabel = "group key request",
    )

    /** Sends authenticated Group Leave notice 1:1 to a remaining member. */
    suspend fun sendGroupLeave(
        address: String,
        leaveJson: String,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendGroupLeaveBytes(
        address,
        leaveJson.toByteArray(Charsets.UTF_8),
        date,
        subId,
    )

    /** Compact binary twin of [sendGroupLeave] (flags2 bit 3). */
    suspend fun sendGroupLeaveBytes(
        address: String,
        leaveJson: ByteArray,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = leaveJson,
        date = date,
        subId = subId,
        payloadType = E2ePayloadType.GROUP_LEAVE,
        kind = DataSmsKind.GROUP_LEAVE,
        logLabel = "group leave",
    )

    /**
     * Disappearing-messages setting sync (flags2 bit 7) —
     * sends one 1:1 timer change
     * ([com.relay.sms.domain.e2e.DisappearingSettingCodec]
     * compact plaintext) as encrypted fragments with payload
     * type DISAPPEARING_SETTING. Same shape as
     * [sendGroupLeaveBytes]: no message row, random
     * fragment-set id, diagnostic-only sent intent. The
     * caller ([DisappearingSettingManager]) applies the
     * timer locally only when this returns success — a radio
     * refusal leaves the local setting untouched. The caller
     * gates on the peer's declared bit 7.
     */
    suspend fun sendDisappearingSetting(
        address: String,
        payload: ByteArray,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = payload,
        date = date,
        subId = subId,
        payloadType = E2ePayloadType.DISAPPEARING_SETTING,
        kind = DataSmsKind.DISAPPEARING_SETTING,
        logLabel = "disappearing setting",
    )

    /**
     * Direct-extras WebRTC signaling (flags3 bit 0) — sends
     * one compact offer/answer as encrypted fragments with
     * payload type WEBRTC_SIGNAL. Same shape as
     * [sendDisappearingSetting]: no message row, random
     * fragment-set id. The caller
     * ([com.relay.sms.direct.DirectExtrasManager]) gates on
     * the peer's declared flags3 bit 0 and on the user's
     * direct-extras toggle.
     */
    suspend fun sendWebRtcSignal(
        address: String,
        payload: ByteArray,
        subId: Int?,
    ): Outcome<Unit> = sendControlMessage(
        address = address,
        body = payload,
        date = System.currentTimeMillis(),
        subId = subId,
        payloadType = E2ePayloadType.WEBRTC_SIGNAL,
        kind = DataSmsKind.WEBRTC_SIGNAL,
        logLabel = "direct extras signal",
    )

    /**
     * The group form: dispatches one PRE-BUILT
     * GROUP_DISAPPEARING_SETTING fragment set (built by the
     * group session manager under our sender key) to one
     * member. The SAME set goes to every member; the caller
     * applies the timer locally only when every member's
     * dispatch was accepted. Same dispatch shape as
     * [sendGroupMessageMutation].
     */
    suspend fun sendGroupDisappearingSetting(
        address: String,
        fragments: List<String>,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendFragmentSet(
        address = address,
        fragments = fragments,
        date = date,
        subId = subId,
        kind = DataSmsKind.DISAPPEARING_SETTING,
        logLabel = "group disappearing setting",
    )

    /**
     * Round 54 — sends one PRE-BUILT group media key fragment set
     * ([E2eWireFormat.PayloadType.GROUP_MEDIA_KEY], built by the
     * group session manager under the sender's sender key) to one
     * group member. The SAME fragment set goes to every member —
     * the caller fans it out, one call per member — so this method
     * takes fragments, not a body: it never re-encrypts (a second
     * encryption would produce a different set per member and
     * break the one-ciphertext shape). Dispatch mirrors
     * [sendControlMessage] (system sent box + diagnostic-only
     * sent intent, no message row): a fragment the radio refuses
     * fails the send, and the group gate fails the whole MMS
     * visibly instead of going out plain.
     */
    suspend fun sendGroupMediaKey(
        address: String,
        fragments: List<String>,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendFragmentSet(
        address = address,
        fragments = fragments,
        date = date,
        subId = subId,
        kind = DataSmsKind.GROUP_MEDIA_KEY,
        logLabel = "group media key",
    )

    /**
     * Edit/delete — sends one PRE-BUILT group mutation fragment
     * set (GROUP_MESSAGE_EDIT / GROUP_MESSAGE_DELETE, built by
     * the group session manager under our sender key) to one
     * group member. The SAME fragment set goes to every member
     * — the caller fans it out, one call per member, and
     * applies the mutation locally only when every member's
     * dispatch was accepted. Same dispatch shape as
     * [sendGroupMediaKey].
     */
    suspend fun sendGroupMessageMutation(
        address: String,
        fragments: List<String>,
        date: Long,
        subId: Int?,
    ): Outcome<Unit> = sendFragmentSet(
        address = address,
        fragments = fragments,
        date = date,
        subId = subId,
        kind = DataSmsKind.MESSAGE_MUTATION,
        logLabel = "group message mutation",
    )

    /** Dispatches one pre-built fragment set to one member (see [sendGroupMediaKey]). */
    private suspend fun sendFragmentSet(
        address: String,
        fragments: List<String>,
        date: Long,
        subId: Int?,
        kind: DataSmsKind,
        logLabel: String,
    ): Outcome<Unit> {
        val dispatched = ArrayList<String>(fragments.size)
        for (fragment in fragments) {
            // Per-peer internal pacing (2026-12-11): group
            // media keys / mutations are machine traffic.
            CarrierBlockStore.paceInternalSend(address)
            val sent = dataSmsSender.sendTextMessage(
                address = address,
                subId = subId,
                text = fragment,
                kind = kind,
            )
            if (!sent) {
                recorder.recordControlFragments(

                    settings,

                    address,

                    dispatched,

                    date,

                    subId,

                )
                Timber.w("E2E: %s fragment refused by the radio", logLabel)
                return Outcome.Failure(
                    AppError.Telephony("$logLabel message could not be sent"),
                )
            }
            dispatched += fragment
        }
        recorder.recordControlFragments(

            settings,

            address,

            dispatched,

            date,

            subId,

        )
        Timber.i("E2E: %s sent (%d fragment(s))", logLabel, fragments.size)
        return Outcome.Success(Unit)
    }

    /**
     * One row-less control message (a media key, a sender-key
     * distribution, a key request): encrypt under the pairwise
     * session, fragment, store the fragments in the system sent
     * box, and send each through [E2eDataSmsSender.sendTextMessage]
     * with the kind's diagnostic-only sent intent. A failure
     * anywhere — no session, encrypt failure, a fragment the radio
     * refuses — returns [Outcome.Failure]; a fragment accepted by
     * the radio is never retried (control messages are
     * idempotent, and there is no row to attach a retry to).
     */
    private suspend fun sendControlMessage(
        address: String,
        body: ByteArray,
        date: Long,
        subId: Int?,
        payloadType: E2ePayloadType,
        kind: DataSmsKind,
        logLabel: String,
    ): Outcome<Unit> {
        val messageId = E2eWireFormat.generateMessageId()
        val plan = when (
            val resolution = encryptToFragments(
                address = address,
                body = body,
                messageId = messageId,
                payloadType = payloadType,
            )
        ) {
            is Resolution.Ready -> resolution.plan
            is Resolution.Failed -> return Outcome.Failure(resolution.error)
        }
        // One batch sent-box insert for the dispatched fragments
        // (see [sendEncrypted]).
        val dispatched = ArrayList<String>(plan.fragments.size)
        for (fragment in plan.fragments) {
            // Per-peer internal pacing (2026-12-11): media
            // keys are 4 SMS fragments per chunk and were the
            // dominant burst in the carrier-blocking thread.
            CarrierBlockStore.paceInternalSend(address)
            val sent = dataSmsSender.sendTextMessage(
                address = address,
                subId = subId,
                text = fragment,
                kind = kind,
            )
            if (!sent) {
                recorder.recordControlFragments(

                    settings,

                    address,

                    dispatched,

                    date,

                    subId,

                )
                Timber.w("E2E: %s fragment refused by the radio", logLabel)
                return Outcome.Failure(
                    AppError.Telephony("$logLabel message could not be sent"),
                )
            }
            dispatched += fragment
        }
        recorder.recordControlFragments(

            settings,

            address,

            dispatched,

            date,

            subId,

        )
        Timber.i("E2E: %s sent (%d fragment(s))", logLabel, plan.fragments.size)
        return Outcome.Success(Unit)
    }

    /**
     * The fragment set to send: either freshly encrypted ([Plan.Fresh])
     * or re-fragmented from the bytes the first attempt stored
     * ([Plan.Stored]).
     */
    private sealed interface Plan {
        val fragments: List<String>

        /** Freshly encrypted bytes (first attempt, or no stored bytes to reuse). */
        data class Fresh(val base64: String, override val fragments: List<String>) : Plan

        /** Re-fragmented from the stored payload bytes (retry, byte-identical). */
        data class Stored(override val fragments: List<String>) : Plan
    }

    /**
     * What [resolvePlan] found: a fragment set ready to send, or a
     * failure with the error to report. The too-large failure is
     * distinct from the character cap: 8,000 characters of multi-byte
     * text can exceed the fragment budget even inside the cap, and
     * the send must refuse (never fall back to plain) with the right
     * error.
     */
    private sealed interface Resolution {
        data class Ready(val plan: Plan) : Resolution
        data class Failed(val error: AppError) : Resolution
    }

    private suspend fun resolvePlan(
        localMessageId: Long,
        address: String,
        body: ByteArray,
        attempt: Int,
        payloadType: E2ePayloadType,
    ): Resolution {
        // A retry re-sends the stored bytes when the row still holds
        // them — same fragment set, same message id. The stored bytes
        // carry their own payload type (a reaction retry stays a
        // reaction); [payloadType] only applies to a fresh encrypt.
        if (attempt > 0) {
            val stored = runCatching { messageDao.findById(localMessageId)?.ciphertext }
                .getOrNull()
            if (!stored.isNullOrBlank()) {
                val fragments = fragmentStored(stored, messageIdForLocalId(localMessageId, 0))
                if (fragments != null) return Resolution.Ready(Plan.Stored(fragments))
                // Stored bytes that no longer fragment (corrupt row):
                // fall through to a fresh encrypt under a fresh id.
                Timber.w("E2E: stored ciphertext would not re-fragment; re-encrypting")
            }
        }
        return encryptFresh(localMessageId, address, body, attempt, payloadType)
    }

    /**
     * Loads the peer's current session into the crypto instance, or
     * null when there is no usable session. The Account must be loaded
     * BEFORE any session is loaded: the first `ensureAccount` unpickles
     * the stored Account, and the unpickle closes every live session —
     * a session loaded before it would be wiped before it is used.
     */
    private suspend fun loadCurrentSession(address: String): String? {
        val sessionId = sessions.get().currentSessionId(address) ?: return null
        // The Account load throws when crypto is unavailable (the
        // native library failed to load — see UnavailableE2eCrypto):
        // no session can be used then, so the encrypt fails cleanly
        // instead of throwing out of the send path.
        runCatching { accountManager.get().ensureAccount() }
            .onFailure { Timber.w(it, "E2E: cannot load account for encrypt") }
            .getOrNull() ?: return null
        return if (sessions.get().loadSession(address, sessionId)) sessionId else null
    }

    /** Encrypts [body] under the peer's current session and fragments it. */
    private suspend fun encryptFresh(
        localMessageId: Long,
        address: String,
        body: ByteArray,
        attempt: Int,
        payloadType: E2ePayloadType,
    ): Resolution {
        return encryptToFragments(
            address = address,
            body = body,
            messageId = messageIdForLocalId(localMessageId, attempt),
            payloadType = payloadType,
        )
    }

    /**
     * Encrypts [body] under the peer's current session and fragments
     * it under [messageId]. The shared core of [encryptFresh] (row
     * sends, whose id derives from the row) and [sendMediaKey]
     * (key messages, whose id is random — no row exists).
     */
    private suspend fun encryptToFragments(
        address: String,
        body: ByteArray,
        messageId: String,
        payloadType: E2ePayloadType,
    ): Resolution {
        val sessionId = loadCurrentSession(address)
            ?: return Resolution.Failed(
                AppError.Validation("no encryption session for this contact"),
            )
        val encrypted = runCatching {
            crypto.get().encrypt(sessionId, body)
        }.onFailure { Timber.w(it, "E2E: encrypt failed") }.getOrNull()
            ?: return Resolution.Failed(AppError.Validation("couldn't encrypt this message"))
        // The ratchet advanced: re-pickle before the fragments go out,
        // so a crash cannot replay ratchet state.
        sessions.get().refreshSession(address, sessionId)
        val wireType = payloadType.toWire()
        val fragments = runCatching {
            E2eWireFormat.encode(messageId, encrypted, wireType)
        }.getOrNull() ?: return Resolution.Failed(
            AppError.Validation("message too long to send encrypted"),
        )
        val base64 = java.util.Base64.getEncoder().encodeToString(
            E2eWireFormat.encodePayload(encrypted, wireType),
        )
        return Resolution.Ready(Plan.Fresh(base64, fragments))
    }

    /** The domain payload type as a wire payload type (same kinds, same order). */
    private fun E2ePayloadType.toWire(): E2eWireFormat.PayloadType = when (this) {
        E2ePayloadType.TEXT -> E2eWireFormat.PayloadType.TEXT
        E2ePayloadType.REACTION -> E2eWireFormat.PayloadType.REACTION
        E2ePayloadType.MEDIA_KEY -> E2eWireFormat.PayloadType.MEDIA_KEY
        E2ePayloadType.SENDER_KEY -> E2eWireFormat.PayloadType.SENDER_KEY
        E2ePayloadType.GROUP_KEY_REQUEST -> E2eWireFormat.PayloadType.GROUP_KEY_REQUEST
        E2ePayloadType.MEDIA_KEY_REQUEST -> E2eWireFormat.PayloadType.MEDIA_KEY_REQUEST
        E2ePayloadType.TEXT_REPLY -> E2eWireFormat.PayloadType.TEXT_REPLY
        E2ePayloadType.CHUNK_REQUEST -> E2eWireFormat.PayloadType.CHUNK_REQUEST
        E2ePayloadType.IDENTIFIED_TEXT -> E2eWireFormat.PayloadType.IDENTIFIED_TEXT
        // The group forms map to their wire types too, but the
        // wire pairing rule refuses them on a 1:1 (Olm) message —
        // a group payload can only travel under a sender key.
        E2ePayloadType.GROUP_IDENTIFIED_TEXT -> E2eWireFormat.PayloadType.GROUP_IDENTIFIED_TEXT
        E2ePayloadType.MESSAGE_EDIT -> E2eWireFormat.PayloadType.MESSAGE_EDIT
        E2ePayloadType.MESSAGE_DELETE -> E2eWireFormat.PayloadType.MESSAGE_DELETE
        E2ePayloadType.GROUP_MESSAGE_EDIT -> E2eWireFormat.PayloadType.GROUP_MESSAGE_EDIT
        E2ePayloadType.GROUP_MESSAGE_DELETE -> E2eWireFormat.PayloadType.GROUP_MESSAGE_DELETE
        E2ePayloadType.GROUP_LEAVE -> E2eWireFormat.PayloadType.GROUP_LEAVE
        E2ePayloadType.DISAPPEARING_SETTING -> E2eWireFormat.PayloadType.DISAPPEARING_SETTING
        // Group form maps too; the wire pairing rule refuses
        // it on a 1:1 (Olm) message, like the group mutations.
        E2ePayloadType.GROUP_DISAPPEARING_SETTING ->
            E2eWireFormat.PayloadType.GROUP_DISAPPEARING_SETTING
        E2ePayloadType.WEBRTC_SIGNAL -> E2eWireFormat.PayloadType.WEBRTC_SIGNAL
    }

    /**
     * Re-fragments stored payload bytes: decode + parse + re-encode.
     * The round trip is byte-identical (the payload header is a fixed
     * 3-byte prefix), so the fragments match the first attempt's
     * exactly. Null when the stored value is corrupt or over-large.
     */
    private fun fragmentStored(base64: String, messageId: String): List<String>? {
        val bytes = runCatching { java.util.Base64.getDecoder().decode(base64) }.getOrNull()
            ?: return null
        val payload = runCatching { E2eWireFormat.parsePayload(bytes) }.getOrNull()
            ?: return null
        return runCatching {
            E2eWireFormat.encode(messageId, payload.message, payload.payloadType)
        }.getOrNull()
    }

    companion object {
        /** Payload types counted as encrypted messages in diagnostics. */
        private val COUNTED_TEXT_TYPES = setOf(
            E2ePayloadType.TEXT,
            E2ePayloadType.TEXT_REPLY,
            E2ePayloadType.IDENTIFIED_TEXT,
            E2ePayloadType.GROUP_IDENTIFIED_TEXT,
        )

        /**
         * The fragment-set id for a message: the first 6 hex chars of
         * SHA-256 over a domain tag + the Room id + the attempt number.
         * Deterministic, so a retry re-sends the same id (the receiver
         * dedupes by sender + id + index) — and a re-encrypt (no stored
         * bytes) uses a fresh id per attempt, so its set can never mix
         * with the previous attempt's partial set.
         */
        fun messageIdForLocalId(localMessageId: Long, attempt: Int = 0): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update("relay-e2e-msgid-v1".toByteArray(Charsets.UTF_8))
            digest.update(ByteBuffer.allocate(8).putLong(localMessageId).array())
            digest.update(ByteBuffer.allocate(4).putInt(attempt).array())
            return digest.digest()
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                .substring(0, 6)
        }
    }
}

/**
 * Readable provider storage for [localMessageId]: toggle ON
 * and its conversation is NOT in the Vault. Lookup failures
 * suppress — privacy fails closed. Settings absent
 * (hand-built tests) reads as the toggle default, ON, like
 * the receive path. Top-level so the manager stays under
 * its function-count budget.
 */
/**
 * Records dispatched control-payload fragments in the system
 * sent box — unless readable Android storage is ON, when
 * internal payloads (direct setup, keys, mutations) leave no
 * garbled rows for another SMS app (Kristin 2026-12-30).
 * Toggle OFF / unreadable settings keep fragments as before.
 */
private suspend fun SentSmsRecorder.recordControlFragments(
    settings: com.relay.sms.domain.settings.AppSettingsSource?,
    address: String,
    dispatched: List<String>,
    date: Long,
    subId: Int?,
) {
    val readable = settings?.hydratedOrNull()
        ?.encryption?.plaintextSystemStorage == true
    if (!readable) insertSentSmsBatch(address, dispatched, date, subId)
}

private suspend fun readableStorageAllowed(
    settings: com.relay.sms.domain.settings.AppSettingsSource?,
    messageDao: MessageDao,
    localMessageId: Long,
): Boolean {
    val toggle = settings?.hydratedOrNull()
        ?.encryption?.plaintextSystemStorage
        ?: (settings == null)
    if (!toggle) return false
    val conversationId = runCatching {
        messageDao.findById(localMessageId)?.conversationId
    }.getOrNull() ?: return false
    return runCatching {
        messageDao.isConversationInVault(conversationId)
    }.getOrNull() != true
}
