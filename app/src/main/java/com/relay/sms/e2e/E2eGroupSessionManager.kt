/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import com.relay.sms.core.crypto.AeadCipher
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.E2eGroupLeaveDao
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.sms.SimSelfNumber
import com.relay.sms.domain.e2e.E2eGroupSendGate
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.e2e.MediaFileInput
import com.relay.sms.domain.mms.MmsAttachment
import com.relay.sms.domain.mms.chunkedTransferMessageId
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.e2e.E2eGroupSenderKeyMessage.SenderKeyDistribution
import com.relay.sms.e2e.E2eGroupSenderKeyStore.StoreResult
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.io.File
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One decrypted group message: the plaintext plus the group it
 * belongs to. The receiver folds it into the group conversation
 * (resolved from [members] — or, when the key row is missing,
 * from [groupId] alone) and records the group activation.
 */
data class GroupDecrypted(
    /** The decrypted body (a group text, or a formatted tapback body for a reaction). */
    val plaintext: String,
    /** The group id (32 hex chars). */
    val groupId: String,
    /** The full member list from the sender's key row (canonical, sorted, including ourselves). */
    val members: List<String>,
    /** The key id the message was encrypted under (16 hex chars). */
    val keyId: String,
    /** Raw decrypted bytes (binary media keys are not UTF-8 text). */
    val plaintextBytes: ByteArray = plaintext.toByteArray(Charsets.UTF_8),
)

/** What one sender-key distribution run did, per member. */
data class DistributionReport(
    /** Members the key reached (the radio accepted the send). */
    val sent: List<String>,
    /** Members the send failed for (retried on the next group send). */
    val failed: List<String>,
    /** Members that already had this key (no re-send). */
    val skipped: List<String>,
)

/**
 * Round 49 — the encrypted-groups orchestrator (design §13):
 * sender-key lifecycle, group encrypt/decrypt, key requests,
 * group notices, and the [E2eGroupSendGate] the domain send path
 * calls. One class, one owner for everything group-E2E: the
 * receive manager routes group payloads here, the handshake
 * handler reports key changes here, and the send path decides
 * through here.
 *
 * The protocol in one paragraph: each member has a per-group
 * sender key (32-byte AES-256-GCM, generated with
 * `SecureRandom`), distributed to the other members over their
 * pairwise vodozemac sessions as an Olm-encrypted JSON message
 * (payload type `0x04` SENDER_KEY — see
 * [E2eGroupSenderKeyMessage]). A group message is the body
 * encrypted with the sender's sender key ([AeadCipher], the
 * round-48 media envelope — no new crypto), wrapped in the group
 * envelope ([E2eGroupWireFormat]: group id + key id in the
 * clear, ciphertext after), and fanned out as `RLY1:` fragments
 * (message type GROUP `0x03`, payload GROUP_TEXT `0x05` or
 * GROUP_REACTION `0x06`) — the SAME fragment set to every
 * member. A changed member list is a different group id, so
 * membership changes re-key by construction: the new group gets
 * fresh keys at generation 1, removed members never receive the
 * new key, and old keys stay stored so in-flight messages under
 * them still decrypt.
 *
 * Failure posture, like the 1:1 path: never send plaintext
 * instead of ciphertext, never refuse a send for a read error
 * ([decideGroupSend] fails open to Plain), and never lose a
 * message for a missing key without asking for it (an
 * undecryptable group message becomes a placeholder + a key
 * request — the receive manager owns the placeholder, this class
 * owns the request).
 */
@Suppress("LargeClass", "TooManyFunctions")
@Singleton
class E2eGroupSessionManager @Inject constructor(
    private val peers: E2ePeerRepository,
    private val groupKeys: E2eGroupSenderKeyStore,
    private val sendManager: E2eSendManager,
    private val aead: AeadCipher,
    private val conversationDao: ConversationDao,
    private val notices: E2eNoticeStore,
    private val settings: AppSettingsSource,
    private val simSelfNumber: SimSelfNumber,
    private val stateProvider: E2eGroupStateProvider,
    private val mirror: ConversationMirror,
    private val preparer: E2eMediaFilePreparer,
    // Round 72 — the sent-key store: a group media key is
    // retained after its fan-out (see [fanOutMediaKeys]) so a
    // member's MEDIA_KEY_REQUEST can be answered with the same
    // key instead of leaving their photo stuck on "Waiting to
    // decrypt…".
    private val mediaKeys: E2eMediaKeyStore,
    private val groupLeaves: E2eGroupLeaveDao,
    private val rejoinManager: Lazy<E2eGroupRejoinManager>,
    // Carrier cooldown: a key request is automatic internal
    // traffic (visible RLY1 fragments if the peer is not in
    // Relay/default), never send into a carrier block.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
    // Persisted key-request bound (2026-12-13 app-open pings):
    // the clock file lives in filesDir so a process restart /
    // app reopen cannot reset the limit and re-ask. Null in
    // hand-built tests (in-memory logic, same bounds).
    @ApplicationContext private val context: Context? = null,
) : E2eGroupSendGate {

    private val keyRequestClock = GroupKeyRequestClock(
        context?.let { File(it.filesDir, "group-key-requests.txt") },
    )

    // ----- Own number + member lists -----

    /**
     * Our own number (canonical), from settings first, then the
     * SIM — the same order as the group-MMS path
     * ([com.relay.sms.data.sms.OwnNumberEnsurerImpl]).
     * Null when neither knows it: the group id cannot be formed
     * from the thread alone, and the stored-distribution fallback
     * ([E2eGroupSenderKeyStore.findMemberListFor]) is the only
     * other source.
     */
    suspend fun ownNumber(): String? {
        val fromSettings = settings.hydratedOrNull()?.sending?.userMsisdn
            ?.takeIf { it.isNotBlank() }?.canonicalPhone()
        if (fromSettings != null) return fromSettings
        return simSelfNumber.ownNumber(null)?.takeIf { it.isNotBlank() }?.canonicalPhone()
    }

    /**
     * The full member list for a group send: the thread's
     * addresses plus ourselves (canonical, sorted). When our own
     * number is unknown, falls back to the stored distribution
     * that holds the thread's addresses plus exactly one more —
     * the minus-one rule, like the group-MMS path. Null when
     * neither source knows the list: the send fails fast with
     * [AppError.OwnNumberMissing].
     */
    suspend fun resolveMemberList(threadAddresses: List<String>): List<String>? {
        val thread = E2eGroupWireFormat.canonicalMembers(threadAddresses)
        val own = ownNumber()
        return if (own != null) {
            E2eGroupWireFormat.canonicalMembers(thread + own)
        } else {
            groupKeys.findMemberListFor(thread)
        }
    }

    /** True when this exact group ended (E2E Leave) or was blocked (plain Leave). */
    suspend fun isGroupEnded(threadAddresses: List<String>): Boolean {
        val thread = E2eGroupWireFormat.canonicalMembers(threadAddresses)
        val members = resolveMemberList(thread)
        if (members != null && groupLeaves.exists(E2eGroupWireFormat.deriveGroupIdHex(members))) {
            return true
        }
        return conversationDao.snapshotGroupConversations().any { conv ->
            (conv.groupLeftAt != null || conv.groupBlockedAt != null) &&
                E2eGroupWireFormat.canonicalMembers(
                    PhoneAddress.list(conv.addressesCsv).map { it.normalized },
                ) == thread
        }
    }

    suspend fun isTombstoned(groupId: String): Boolean = groupLeaves.exists(groupId)

    // ----- Sender-key lifecycle -----

    /**
     * Our current sender key for a group, creating it (generation
     * 1) when we never had one. Null when our own number is
     * unknown — a sender key needs its owner's address, and
     * recipients cannot attribute a key from an unknown sender.
     * (A group's first key is always generation 1: membership
     * changes form a NEW group id, so the same group id never
     * re-keys in v1 — the generation machinery is forward
     * compatibility for rotation, and for peer keys after an
     * identity change.)
     */
    suspend fun ensureOwnKey(members: List<String>, now: Long): SenderKey? {
        val full = E2eGroupWireFormat.canonicalMembers(members)
        val groupId = E2eGroupWireFormat.deriveGroupIdHex(full)
        val own = ownNumber() ?: return null
        groupKeys.ownCurrentKey(groupId, own)?.let { return it }
        return groupKeys.storeOwnKey(
            groupId = groupId,
            ownAddress = own,
            keyId = E2eGroupWireFormat.generateKeyId(),
            key = E2eGroupWireFormat.generateSenderKey(),
            members = full,
            generation = 1,
            // Our own identity key is never compared (the
            // identity-change check applies to peer keys), so
            // own rows record null.
            ownCurveKeyB64 = null,
            now = now,
        )
    }

    /**
     * Distributes our current sender key for a group to every
     * member missing it (the distribution records are the
     * ledger). Best-effort per member: a failed send is recorded
     * in the report and retried on the next group send — one
     * member's radio failure must not block the group's send.
     * Null when our own key cannot be ensured (no own number).
     */
    suspend fun distributeOwnKey(
        members: List<String>,
        subId: Int?,
        now: Long,
    ): DistributionReport? {
        if (groupLeaves.exists(E2eGroupWireFormat.deriveGroupIdHex(members))) return null
        val key = ensureOwnKey(members, now) ?: return null
        return distributeKeyToMembers(key, members, subId, now)
    }

    /** The per-member fan-out of one key: skip the ledgered, send to the rest. */
    private suspend fun distributeKeyToMembers(
        key: SenderKey,
        members: List<String>,
        subId: Int?,
        now: Long,
    ): DistributionReport {
        val sent = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val already = groupKeys.distributedMembers(key.groupId, key.keyId)
            .map { it.canonicalPhone() }.toSet()
        for (member in members.map { it.canonicalPhone() }.distinct()) {
            when {
                member == key.senderAddress -> Unit // Our own address is never distributed to.
                member in already -> skipped += member
                sendKeyToMember(key, member, subId, now) -> sent += member
                else -> failed += member
            }
        }
        return DistributionReport(sent, failed, skipped)
    }

    /**
     * Sends our key to one member (Olm-encrypted JSON, via
     * [E2eSendManager.sendSenderKey]) and records the
     * distribution on success. Returns whether the radio
     * accepted the send.
     */
    private suspend fun sendKeyToMember(
        key: SenderKey,
        member: String,
        subId: Int?,
        now: Long,
    ): Boolean {
        val distribution = SenderKeyDistribution(
            groupId = key.groupId,
            keyId = key.keyId,
            key = key.key,
            members = key.members,
            generation = key.generation,
        )
        // Compact binary distribution (flags2 bit 3) when this
        // member declared it and every address packs; the
        // legacy JSON otherwise. Per-member: the distribution
        // is pairwise, unlike the group fragment set.
        val compactBinary = runCatching {
            peers.laterCapabilityFlags(member).compactBinaryCapable
        }.getOrDefault(false)
        val payload = if (compactBinary) {
            E2eGroupSenderKeyMessage.encodeDistributionBinary(distribution)
                ?: E2eGroupSenderKeyMessage.encodeDistribution(distribution)
                    .toByteArray(UTF_8)
        } else {
            E2eGroupSenderKeyMessage.encodeDistribution(distribution)
                .toByteArray(UTF_8)
        }
        val sent = sendManager.sendSenderKeyBytes(
            member,
            payload,
            now,
            subId,
        ) is Outcome.Success
        if (sent) groupKeys.recordDistribution(key.groupId, member, key.keyId, now)
        return sent
    }

    // ----- The send gate (E2eGroupSendGate) -----

    /**
     * Vault membership for readable-storage suppression: any
     * Vault conversation containing [address] (its 1:1
     * thread or a Vault group) suppresses the readable
     * per-member copy. Lookup failure answers true.
     */
    override suspend fun isVaultRecipient(address: String): Boolean {
        val canonical = address.canonicalPhone()
        if (canonical.isBlank()) return true
        return runCatching {
            conversationDao.listAllIncludingArchived()
                .filter { it.inVault }
                .any { conversation ->
                    conversation.addressesCsv
                        .split(';', ',')
                        .any { it.trim().canonicalPhone() == canonical }
                }
        }.getOrDefault(true)
    }

    /**
     * Whether this group text goes out encrypted, plain, or is
     * refused (over the cap while encrypted). A state-read
     * failure fails OPEN to [E2eGroupSendGate.Decision.Plain] —
     * the mirror of the 1:1 gate: a broken database cannot
     * encrypt anyway, and the send must not be refused for a read
     * error.
     */
    override suspend fun decideGroupSend(
        memberAddresses: List<String>,
        body: String,
    ): E2eGroupSendGate.Decision {
        if (runCatching { isGroupEnded(memberAddresses) }.getOrDefault(false)) {
            // Re-adding a former leaver via Add: the first send
            // initiates the rejoin (notice + fresh keys). Anything
            // else ended stays refused.
            val rejoined = runCatching { rejoinManager.get().initiateRejoinIfEligible(memberAddresses) }
                .getOrDefault(false)
            if (!rejoined) return E2eGroupSendGate.Decision.RefuseEnded
        }
        val state = runCatching { stateProvider.groupState(memberAddresses) }.getOrNull()
        return when {
            state == null -> E2eGroupSendGate.Decision.Plain
            state != GroupEncryptionState.Encrypted -> E2eGroupSendGate.Decision.Plain
            E2eWireFormat.plaintextExceedsCap(body) -> E2eGroupSendGate.Decision.RefuseOverCap
            else -> E2eGroupSendGate.Decision.Encrypted(
                // Edit/delete — only when EVERY member declared
                // bit 4 may the group use an identified envelope;
                // one member without it keeps the legacy payload
                // for the whole group. A read failure reads as
                // not capable: the legacy payload is always safe.
                editDeleteCapable = memberAddresses.all { address ->
                    runCatching {
                        peers.laterCapabilityFlags(address).editDeleteCapable
                    }.getOrDefault(false)
                },
                mediaDeleteCapable = memberAddresses.all { address ->
                    runCatching {
                        peers.laterCapabilityFlags(address).mediaDeleteCapable
                    }.getOrDefault(false)
                },
                // Compact binary — the one fragment set goes to
                // every member, so EVERY member must decode it.
                compactBinaryCapable = memberAddresses.all { address ->
                    runCatching {
                        peers.laterCapabilityFlags(address).compactBinaryCapable
                    }.getOrDefault(false)
                },
            )
        }
    }

    /**
     * Encrypts a group text or reaction: resolves the member
     * list, ensures our sender key, distributes it to the members
     * missing it, encrypts with our sender key, and fragments.
     * The fragment set is THE SAME for every member — the caller
     * fans it out. A failure anywhere returns
     * [Outcome.Failure]: the caller marks the row FAILED, the
     * user can retry, and the plaintext NEVER goes out instead.
     * [AppError.OwnNumberMissing] means our own number is unknown
     * and no stored distribution could supply the member list.
     * MEDIA_KEY is refused by the payload-type mapping below:
     * encrypted media in groups goes through
     * [encryptGroupMediaKey], not this method (design §13.7).
     */
    override suspend fun encryptGroupMessage(
        memberAddresses: List<String>,
        body: String,
        subId: Int?,
        date: Long,
        payloadType: E2ePayloadType,
    ): Outcome<E2eGroupSendGate.EncryptedGroupMessage> = encryptGroupMessageBytes(
        memberAddresses,
        body.toByteArray(UTF_8),
        subId,
        date,
        payloadType,
    )

    /** Compact binary twin (flags2 bit 3): [body] is a binary envelope. */
    @Suppress("ReturnCount")
    override suspend fun encryptGroupMessageBytes(
        memberAddresses: List<String>,
        body: ByteArray,
        subId: Int?,
        date: Long,
        payloadType: E2ePayloadType,
    ): Outcome<E2eGroupSendGate.EncryptedGroupMessage> {
        val members = resolveMemberList(memberAddresses)
            ?: return Outcome.Failure(AppError.OwnNumberMissing)
        if (groupLeaves.exists(E2eGroupWireFormat.deriveGroupIdHex(members))) {
            return Outcome.Failure(AppError.Validation("this group has ended"))
        }
        val key = ensureOwnKey(members, date)
            ?: return Outcome.Failure(AppError.OwnNumberMissing)
        distributeKeyToMembers(key, members, subId, date)
        val groupPayloadType = when (payloadType) {
            E2ePayloadType.TEXT -> E2eWireFormat.PayloadType.GROUP_TEXT
            E2ePayloadType.REACTION -> E2eWireFormat.PayloadType.GROUP_REACTION
            // Item 7 — a group reply encrypts as its own wire
            // type (GROUP_TEXT_REPLY): the plaintext is the reply
            // envelope, not the raw body.
            E2ePayloadType.TEXT_REPLY -> E2eWireFormat.PayloadType.GROUP_TEXT_REPLY
            // Edit/delete — the group identified text and the
            // group mutations encrypt under the sender key like
            // a group text. The caller gates them on every
            // member's bit 4; the 1:1 forms below are refused.
            E2ePayloadType.GROUP_IDENTIFIED_TEXT ->
                E2eWireFormat.PayloadType.GROUP_IDENTIFIED_TEXT
            E2ePayloadType.GROUP_MESSAGE_EDIT -> E2eWireFormat.PayloadType.GROUP_MESSAGE_EDIT
            E2ePayloadType.GROUP_MESSAGE_DELETE ->
                E2eWireFormat.PayloadType.GROUP_MESSAGE_DELETE
            // Disappearing setting — the group timer change
            // encrypts under the sender key like a group text.
            // The caller gates it on every member's flags2
            // bit 7; the 1:1 form below is refused.
            E2ePayloadType.GROUP_DISAPPEARING_SETTING ->
                E2eWireFormat.PayloadType.GROUP_DISAPPEARING_SETTING
            E2ePayloadType.MEDIA_KEY,
            E2ePayloadType.SENDER_KEY,
            E2ePayloadType.GROUP_KEY_REQUEST,
            // Round 67 — a 1:1 media-key request is never a group
            // message either.
            E2ePayloadType.MEDIA_KEY_REQUEST,
            // Chunk recovery — a missing-chunk request is 1:1
            // only, even for a transfer received in a group.
            E2ePayloadType.CHUNK_REQUEST,
            // Edit/delete — the 1:1 identified/mutation forms
            // never travel under a sender key.
            E2ePayloadType.IDENTIFIED_TEXT,
            E2ePayloadType.MESSAGE_EDIT,
            E2ePayloadType.MESSAGE_DELETE,
            E2ePayloadType.GROUP_LEAVE,
            E2ePayloadType.DISAPPEARING_SETTING,
            // Direct extras are 1:1 only in this slice; group
            // signaling would be a mesh design, never sender-key.
            E2ePayloadType.WEBRTC_SIGNAL,
            -> return Outcome.Failure(
                AppError.Validation("this payload type cannot be a group message"),
            )
        }
        return encryptWithKey(key, body, groupPayloadType)
    }

    /**
     * Round 54 — wraps one file's media-key JSON in our sender key
     * for the group (design §13.7): the same envelope + AAD as a
     * group text, payload type `GROUP_MEDIA_KEY (0x08)`, fanned
     * out as ONE identical fragment set to every member. Resolves
     * the member list, ensures our sender key, distributes it to
     * the members missing it (best-effort, as for text), then
     * encrypts. A failure anywhere returns [Outcome.Failure] —
     * the caller fails the send visibly, never plain. This method
     * only BUILDS the fragment set; the caller fans it out (via
     * [E2eSendManager.sendGroupMediaKey]) — the group-media gate
     * ([prepareGroupMediaSend]) does that before returning the
     * ciphertext parts.
     */
    suspend fun encryptGroupMediaKey(
        memberAddresses: List<String>,
        keyJson: String,
        subId: Int?,
        date: Long,
    ): Outcome<E2eGroupSendGate.EncryptedGroupMessage> =
        encryptGroupMediaKey(memberAddresses, keyJson.toByteArray(UTF_8), subId, date)

    suspend fun encryptGroupMediaKey(
        memberAddresses: List<String>,
        keyPayload: ByteArray,
        subId: Int?,
        date: Long,
    ): Outcome<E2eGroupSendGate.EncryptedGroupMessage> {
        val members = resolveMemberList(memberAddresses)
            ?: return Outcome.Failure(AppError.OwnNumberMissing)
        val key = ensureOwnKey(members, date)
            ?: return Outcome.Failure(AppError.OwnNumberMissing)
        distributeKeyToMembers(key, members, subId, date)
        return encryptWithKey(key, keyPayload, E2eWireFormat.PayloadType.GROUP_MEDIA_KEY)
    }

    /**
     * Round 54 — the group-media decision: Encrypted only when
     * the group state is [GroupEncryptionState.Encrypted] (every
     * member ENCRYPTED + group-capable) AND every member declared
     * group-media capability (flags bit 2). A state-read failure
     * fails OPEN to [E2eGroupSendGate.Decision.Plain], like the
     * text gate. The group bit alone is NOT enough: a round-49
     * build is group-capable but never group-media-capable, and
     * a `GROUP_MEDIA_KEY` to it would become a placeholder.
     */
    override suspend fun decideGroupMediaSend(
        memberAddresses: List<String>,
    ): E2eGroupSendGate.Decision {
        if (runCatching { isGroupEnded(memberAddresses) }.getOrDefault(false)) {
            // Re-adding a former leaver via Add: the first send
            // initiates the rejoin (notice + fresh keys). Anything
            // else ended stays refused.
            val rejoined = runCatching { rejoinManager.get().initiateRejoinIfEligible(memberAddresses) }
                .getOrDefault(false)
            if (!rejoined) return E2eGroupSendGate.Decision.RefuseEnded
        }
        val state = runCatching { stateProvider.groupState(memberAddresses) }.getOrNull()
            ?: return E2eGroupSendGate.Decision.Plain
        if (state != GroupEncryptionState.Encrypted) return E2eGroupSendGate.Decision.Plain
        var allMediaCapable = true
        var allEditDeleteCapable = true
        var allMediaDeleteCapable = true
        var allCompactBinaryCapable = true
        for (address in memberAddresses) {
            val flags = runCatching { peers.laterCapabilityFlags(address) }.getOrNull()
            if (flags?.groupMediaCapable != true) allMediaCapable = false
            if (flags?.editDeleteCapable != true) allEditDeleteCapable = false
            if (flags?.mediaDeleteCapable != true) allMediaDeleteCapable = false
            if (flags?.compactBinaryCapable != true) allCompactBinaryCapable = false
        }
        return if (allMediaCapable) {
            E2eGroupSendGate.Decision.Encrypted(
                editDeleteCapable = allEditDeleteCapable,
                mediaDeleteCapable = allMediaDeleteCapable,
                compactBinaryCapable = allCompactBinaryCapable,
            )
        } else {
            E2eGroupSendGate.Decision.Plain
        }
    }

    /**
     * Round 54 — prepares one group MMS (design §13.7): decides,
     * encrypts each file with a fresh per-file key (the shared
     * [E2eMediaFilePreparer] — the same pipeline as 1:1, so
     * images, video and voice ride it), cap-checks the ciphertext
     * total, then sends every `GROUP_MEDIA_KEY` fragment set
     * (one identical set per file, fanned out to every member)
     * BEFORE returning the ciphertext parts. Any failure —
     * undecryptable group, over-cap ciphertext, a key-send the
     * radio refuses — returns [E2eGroupSendGate.GroupMediaPrepareResult.Refuse]:
     * the caller fails the send visibly. There is NO plain
     * fallback on this path (the group discipline), and a Refuse
     * happens before any mirror row exists. Temp files are
     * deleted on every failure path; the caller deletes the
     * returned parts after dispatch.
     *
     * Round 69 — the message's text caption rides the FIRST
     * file's key message, encrypted with that file's key; the
     * caller omits it from the PDU text part. A caption over
     * [E2eMediaKeyMessage.MAX_CAPTION_BYTES] UTF-8 bytes is a
     * Refuse too, before any file is prepared.
     */
    @Suppress("ReturnCount")
    override suspend fun prepareGroupMediaSend(
        memberAddresses: List<String>,
        files: List<MediaFileInput>,
        maxTotalBytes: Long,
        date: Long,
        subId: Int?,
        caption: String?,
        messageId: String?,
    ): E2eGroupSendGate.GroupMediaPrepareResult {
        if (files.isEmpty()) return E2eGroupSendGate.GroupMediaPrepareResult.Plain
        val mediaDecision = decideGroupMediaSend(memberAddresses)
        if (mediaDecision == E2eGroupSendGate.Decision.RefuseEnded) {
            return E2eGroupSendGate.GroupMediaPrepareResult.Refuse("this group has ended")
        }
        if (mediaDecision !is E2eGroupSendGate.Decision.Encrypted) {
            return E2eGroupSendGate.GroupMediaPrepareResult.Plain
        }
        // Round 69 — a caption too long to ride the key message
        // refuses the send visibly (the group discipline: never
        // plain — a plain fallback would leak the caption and
        // the media in the clear).
        val captionBytes = caption?.toByteArray(Charsets.UTF_8)?.size ?: 0
        if (captionBytes > E2eMediaKeyMessage.MAX_CAPTION_BYTES) {
            return E2eGroupSendGate.GroupMediaPrepareResult.Refuse(
                "caption too long to encrypt ($captionBytes bytes)",
            )
        }
        // Media delete-for-everyone — the stable UUID always
        // rides the key messages and stamps our row, like the
        // 1:1 gate: gating the mint on every member having
        // declared bit 5 stranded media sent while a
        // declaration was still in flight on delete-for-me
        // forever. Members that can store the UUID do; older
        // builds ignore the unknown field, and the mutation
        // manager still re-checks bit 5 for every member at
        // delete time before dispatching.
        val mediaMessageId = files.firstNotNullOfOrNull {
            chunkedTransferMessageId(it.file.name)
        } ?: messageId ?: java.util.UUID.randomUUID().toString()
        preparer.pruneStaleCiphertext()
        val dir = preparer.cipherDir()
        val prepared = mutableListOf<PreparedMediaFile>()
        return try {
            val failure = prepareAndSendKeys(
                files,
                dir,
                prepared,
                memberAddresses,
                maxTotalBytes,
                date,
                subId,
                caption,
                mediaMessageId,
            )
            if (failure != null) {
                prepared.forEach { mediaKeys.releaseTransferClaim(it.key.transferId) }
                preparer.deleteAll(prepared)
                failure
            } else {
                E2eGroupSendGate.GroupMediaPrepareResult.Encrypted(
                    messageId = mediaMessageId,
                    attachments = prepared.map {
                        MmsAttachment(
                            file = it.file,
                            mimeType = E2eMediaKeyMessage.MEDIA_PART_MIME,
                            kind = MmsAttachment.Kind.OTHER,
                        )
                    },
                )
            }
        } catch (ce: CancellationException) {
            prepared.forEach { mediaKeys.releaseTransferClaim(it.key.transferId) }
            preparer.deleteAll(prepared)
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "E2E: unexpected group media encryption failure")
            prepared.forEach { mediaKeys.releaseTransferClaim(it.key.transferId) }
            preparer.deleteAll(prepared)
            E2eGroupSendGate.GroupMediaPrepareResult.Refuse("unexpected group media encryption failure")
        }
    }

    /**
     * Encrypts every file, cap-checks the ciphertext total, then
     * fans every key out — `null` on success, the [Refuse] to
     * return on failure (the caller deletes the temp files).
     * Split out of [prepareGroupMediaSend] so neither function
     * trips Detekt's return-count limit.
     */
    private suspend fun prepareAndSendKeys(
        files: List<MediaFileInput>,
        dir: File,
        prepared: MutableList<PreparedMediaFile>,
        memberAddresses: List<String>,
        maxTotalBytes: Long,
        date: Long,
        subId: Int?,
        caption: String?,
        messageId: String?,
    ): E2eGroupSendGate.GroupMediaPrepareResult.Refuse? {
        val allTransferCapable = memberAddresses.all { address ->
            runCatching {
                peers.laterCapabilityFlags(address).transferKeyCapable
            }.getOrDefault(false)
        }
        val allCompactCapable = memberAddresses.all { address ->
            runCatching {
                peers.laterCapabilityFlags(address).compactMediaKeyCapable
            }.getOrDefault(false)
        }
        val allCompactBinaryCapable = memberAddresses.all { address ->
            runCatching {
                peers.laterCapabilityFlags(address).compactBinaryCapable
            }.getOrDefault(false)
        }
        val allSlimTransferCapable = memberAddresses.all { address ->
            runCatching {
                peers.laterCapabilityFlags(address).slimTransferCapable
            }.getOrDefault(false)
        }
        for ((index, input) in files.withIndex()) {
            // Round 69 — the caption belongs to the message,
            // not to a file: only the first file's key message
            // carries it.
            val fileCaption = if (index == 0) caption else null
            val chunk = parseTransferChunk(input.file.name)
            val transfer = mediaKeys.transferContext(
                chunk,
                allTransferCapable,
                scope = memberAddresses.map { it.canonicalPhone() }
                    .distinct().sorted().joinToString(","),
                slim = allSlimTransferCapable && chunk != null &&
                    slimTransferEligible(
                        chunk.transferId,
                        chunk.total,
                        input.mimeType,
                        E2eMediaKeyMessage.chunkName(input.file.name, 1, chunk.total),
                        caption,
                    ),
            )
            when (
                val one = preparer.prepareOne(
                    input,
                    dir,
                    fileCaption,
                    messageId,
                    transfer,
                    compactKey = allCompactCapable,
                    compactBinary = allCompactBinaryCapable,
                    slimTransfer = allSlimTransferCapable,
                )
            ) {
                is E2eMediaFilePreparer.PrepareOneResult.Ok -> prepared += one.file
                is E2eMediaFilePreparer.PrepareOneResult.Failed -> {
                    return E2eGroupSendGate.GroupMediaPrepareResult.Refuse(
                        "encrypted group media failed (${one.reason})",
                    )
                }
            }
        }
        val total = prepared.sumOf { it.file.length() }
        if (total > maxTotalBytes) {
            return E2eGroupSendGate.GroupMediaPrepareResult.Refuse(
                "encrypted attachments exceed the MMS size cap ($total bytes)",
            )
        }
        return fanOutMediaKeys(prepared, memberAddresses, date, subId)
    }

    /**
     * Sends every file's `GROUP_MEDIA_KEY` fragment set (one
     * identical set per file, fanned out to every member) — `null`
     * when every radio accepted, the [Refuse] to return otherwise.
     * Keys go FIRST: every key message accepted by every member's
     * radio before the caller dispatches any part.
     *
     * Round 72 — each key is retained after its fan-out
     * ([E2eMediaKeyStore.storeSent]), so a member's later
     * MEDIA_KEY_REQUEST for the file can be answered with the
     * SAME key: a member whose fragment set was lost — or whose
     * sender key was missing, so the envelope dropped
     * undecryptable — asks for the media key by file id (fired
     * at MMS ingest and on thread render for group parts
     * exactly as for 1:1), and the responder answers from the
     * retained row. Without the retention the request found
     * nothing, and the photo stayed stuck on "Waiting to
     * decrypt…".
     */
    private suspend fun fanOutMediaKeys(
        prepared: List<PreparedMediaFile>,
        memberAddresses: List<String>,
        date: Long,
        subId: Int?,
    ): E2eGroupSendGate.GroupMediaPrepareResult.Refuse? {
        val threadMembers = memberAddresses.map { it.canonicalPhone() }.distinct()
        for (item in prepared) {
            if (item.keyPayload.isEmpty()) {
                mediaKeys.storeSent(item.key)
                continue
            }
            val encrypted = encryptGroupMediaKey(memberAddresses, item.keyPayload, subId, date)
            val fragments = when (encrypted) {
                is Outcome.Success -> encrypted.value.fragments
                is Outcome.Failure -> return refuseFor(encrypted.error)
            }
            for (member in threadMembers) {
                val sent = sendManager.sendGroupMediaKey(member, fragments, date, subId)
                if (sent is Outcome.Failure) {
                    return E2eGroupSendGate.GroupMediaPrepareResult.Refuse(
                        "the group media key could not be sent",
                    )
                }
            }
            // Round 72 — retain the key we just sent, like the
            // 1:1 gate ([E2eMediaGateImpl]): only after every
            // member's radio accepted the key message. A refused
            // send has no encrypted part to ask about, and the
            // first-wins store makes a duplicate retain a no-op.
            mediaKeys.storeSent(item.key)
        }
        return null
    }

    /** Maps an [AppError] from the key wrap onto a visible Refuse (own-number stays named). */
    private fun refuseFor(error: AppError): E2eGroupSendGate.GroupMediaPrepareResult.Refuse {
        val message = if (error == AppError.OwnNumberMissing) {
            "own number unknown — group media cannot be encrypted"
        } else {
            "the group media key could not be encrypted"
        }
        return E2eGroupSendGate.GroupMediaPrepareResult.Refuse(message)
    }

    /** The encrypt + fragment half of [encryptGroupMessage] and [encryptGroupMediaKey]. */
    private fun encryptWithKey(
        key: SenderKey,
        plaintext: ByteArray,
        groupPayloadType: E2eWireFormat.PayloadType,
    ): Outcome<E2eGroupSendGate.EncryptedGroupMessage> {
        val aad = E2eGroupWireFormat.aadFor(key.groupId, key.senderAddress, key.keyId)
        val ciphertext = when (
            val encrypted = aead.encryptRaw(key.key, plaintext, aad)
        ) {
            is Outcome.Success -> encrypted.value
            is Outcome.Failure -> return Outcome.Failure(encrypted.error)
        }
        // The ids come from a validated stored key, so the
        // envelope always builds — but encodeEnvelope returns
        // null on malformed ids, and a null here must fail the
        // send, never crash it.
        val envelope = E2eGroupWireFormat.encodeEnvelope(key.groupId, key.keyId, ciphertext)
            ?: return Outcome.Failure(AppError.Validation("could not build the group envelope"))
        val fragments = E2eWireFormat.encode(
            E2eWireFormat.generateMessageId(),
            EncryptedMessage(OlmMessageType.GROUP, envelope),
            groupPayloadType,
        )
        return Outcome.Success(E2eGroupSendGate.EncryptedGroupMessage(fragments, key.groupId))
    }

    // ----- Receive path -----

    /**
     * Decrypts one group message envelope (the bytes after the
     * `RLY1:` header, from [E2eWireFormat.parsePayload]). Null
     * when the envelope is malformed, the sender's key for this
     * (group, key id) is unknown, or the AEAD open fails — the
     * caller then shows a placeholder and asks for the key (see
     * [requestSenderKey]). The member list comes from the key
     * row: the conversation resolves from it, not from the
     * envelope (which carries no addresses).
     */
    suspend fun decryptGroupMessage(
        senderAddress: String,
        envelopeBytes: ByteArray,
    ): GroupDecrypted? {
        val envelope = E2eGroupWireFormat.parseEnvelope(envelopeBytes)
        if (envelope == null || groupLeaves.exists(envelope.groupIdHex)) return null
        val sender = senderAddress.canonicalPhone()
        val key = groupKeys.keyFor(envelope.groupIdHex, sender, envelope.keyIdHex) ?: return null
        val aad = E2eGroupWireFormat.aadFor(envelope.groupIdHex, sender, envelope.keyIdHex)
        val plain = when (val decrypted = aead.decryptRaw(key.key, envelope.aeadBlob, aad)) {
            is Outcome.Success -> decrypted.value
            is Outcome.Failure -> return null
        }
        return GroupDecrypted(
            plaintext = String(plain, UTF_8),
            plaintextBytes = plain,
            groupId = envelope.groupIdHex,
            members = key.members,
            keyId = envelope.keyIdHex,
        )
    }

    /**
     * Asks the sender to re-distribute their key for a group —
     * the recovery path when a group message arrives under an
     * unknown key (the distribution was lost, or we were added
     * after it went out). Rate-limited to one request per
     * (group, sender) per DAY, matching the responder's own
     * one-re-send-per-day limit — asking hourly (the old limit)
     * only repeated visible RLY1 fragments at a peer who was
     * not in Relay / not default and could not answer
     * (2026-12-13, 10:04 + 11:21). Carrier cooldown /
     * Carrier-safe also suppress it entirely.
     */
    suspend fun requestSenderKey(groupId: String, senderAddress: String, subId: Int?, now: Long) {
        if (carrierBlockStore?.isAutomaticBlocked() == true) return
        if (settings.hydratedOrNull()?.sending?.carrierSafeMode == true) return
        if (groupLeaves.exists(groupId)) return
        val sender = senderAddress.canonicalPhone()
        if (!keyRequestClock.tryAcquire(groupId, sender, now)) return
        val compactBinary = runCatching {
            peers.laterCapabilityFlags(sender).compactBinaryCapable
        }.getOrDefault(false)
        val payload = if (compactBinary) {
            E2eGroupSenderKeyMessage.encodeKeyRequestBinary(groupId)
                ?: E2eGroupSenderKeyMessage.encodeKeyRequest(groupId)
                    .toByteArray(UTF_8)
        } else {
            E2eGroupSenderKeyMessage.encodeKeyRequest(groupId)
                .toByteArray(UTF_8)
        }
        sendManager.sendGroupKeyRequestBytes(
            sender,
            payload,
            now,
            subId,
        )
    }

    /**
     * Handles a received sender-key distribution (payload type
     * `0x04`, after Olm decryption). Validates the sender is a
     * member of the distributed list, and — when our own number
     * is known — that we are in it too; a distribution from a
     * non-member, or for a group we are not in, is dropped (a
     * stale or forged list must not route messages into the
     * wrong conversation). Returns whether the key was stored.
     * When the distribution becomes the sender's current key, we
     * announce our own key back to the sender when they lack a
     * record for it (they just joined, or just reinstalled — they
     * may not have our key yet).
     */
    suspend fun onSenderKeyReceived(
        senderAddress: String,
        plaintext: String,
        subId: Int?,
        now: Long,
        announceBack: Boolean = true,
    ): Boolean = onSenderKeyReceivedBytes(
        senderAddress,
        plaintext.toByteArray(UTF_8),
        subId,
        now,
        announceBack,
    )

    suspend fun onSenderKeyReceivedBytes(
        senderAddress: String,
        plaintext: ByteArray,
        subId: Int?,
        now: Long,
        // Zero-SMS repair (2026-12-17): a repair-fed
        // distribution is stored only; announcing our key
        // back would spend SMS from a background pass.
        announceBack: Boolean = true,
    ): Boolean {
        val distribution = E2eGroupSenderKeyMessage.decodeDistributionBytes(plaintext)
        if (distribution == null || groupLeaves.exists(distribution.groupId)) return false
        val sender = senderAddress.canonicalPhone()
        val own = ownNumber()
        val membershipOk = sender in distribution.members &&
            (own == null || own in distribution.members)
        if (!membershipOk) return false
        val peerCurveKey = runCatching { peers.getPeer(sender) }.getOrNull()?.theirCurveKey
        val stored = groupKeys.storePeerKey(distribution, sender, peerCurveKey, now)
        if (stored !is StoreResult.Stored) return false
        if (announceBack && stored.isCurrent) announceBackIfNeeded(distribution.members, sender, subId, now)
        return true
    }

    /** Sends our current key to a member that lacks a distribution record for it. */
    private suspend fun announceBackIfNeeded(
        members: List<String>,
        sender: String,
        subId: Int?,
        now: Long,
    ) {
        val ownKey = ensureOwnKey(members, now) ?: return
        if (sender.canonicalPhone() in groupKeys.distributedMembers(ownKey.groupId, ownKey.keyId)
                .map { it.canonicalPhone() }
        ) {
            return
        }
        sendKeyToMember(ownKey, sender, subId, now)
    }

    /**
     * Handles a received key request (payload type `0x07`, after
     * Olm decryption): re-sends our CURRENT key for the group to
     * the requester. Silent unless every check passes — an
     * unknown group, a requester who is not a member, or a
     * re-send inside the 24-hour window is ignored. The window
     * is the distribution record: a re-send refreshes it, so a
     * requester cannot make us re-send more than once a day.
     */
    suspend fun onKeyRequestReceived(
        senderAddress: String,
        plaintext: String,
        subId: Int?,
        now: Long,
    ) = onKeyRequestReceivedBytes(senderAddress, plaintext.toByteArray(UTF_8), subId, now)

    suspend fun onKeyRequestReceivedBytes(
        senderAddress: String,
        plaintext: ByteArray,
        subId: Int?,
        now: Long,
    ) {
        val groupId = E2eGroupSenderKeyMessage.decodeKeyRequestBytes(plaintext) ?: return
        maybeResendKey(groupId, senderAddress.canonicalPhone(), subId, now)
    }

    private suspend fun maybeResendKey(groupId: String, requester: String, subId: Int?, now: Long) {
        val own = if (groupLeaves.exists(groupId)) null else ownNumber()
        if (own == null) return
        val key = groupKeys.ownCurrentKey(groupId, own) ?: return
        if (requester !in key.members) return
        val lastSent = groupKeys.distributionAt(groupId, requester, key.keyId)
        if (lastSent != null && now - lastSent < KEY_RESEND_INTERVAL_MS) return
        sendKeyToMember(key, requester, subId, now)
    }

    // ----- Notices -----

    /**
     * Records the "Messages are now end-to-end encrypted" notice
     * for a group — once per conversation, on the FIRST encrypted
     * message sent or received. Groups have no single
     * establishment event (members join at different times), so
     * the first encrypted message IS the event. Returns whether
     * this call recorded it (false when it was already there).
     */
    suspend fun recordGroupActivated(conversationId: Long, now: Long): Boolean =
        notices.recordOnce(conversationId, E2eNoticeKind.GROUP_ACTIVATED, now)

    /**
     * The send-side half of the group activation notice (the
     * gate's [E2eGroupSendGate.recordGroupActivated]): the send
     * path calls this after an encrypted group send dispatches,
     * with the thread's addresses — the conversation resolves
     * from the full member list (ourselves included, via the own
     * number). Best-effort: a failure to resolve or record is
     * logged and swallowed — the notice is cosmetic, and the
     * receive path records it on the first encrypted reply.
     */
    override suspend fun recordGroupActivated(memberAddresses: List<String>, now: Long) {
        runCatching {
            val own = ownNumber() ?: return@runCatching
            val full = E2eGroupWireFormat.canonicalMembers(memberAddresses + own)
            val conversationId = resolveConversationId(full) ?: return@runCatching
            recordGroupActivated(conversationId, now)
        }.onFailure { Timber.w(it, "E2E: could not record the group activation notice") }
    }

    /**
     * Fires on a member's identity-key change (the handshake
     * handler calls this after the 1:1 notice): a
     * GROUP_KEY_CHANGED notice in every group conversation where
     * the member held a sender key — GROUP_KEY_CHANGED_VERIFIED
     * when the member was verified (the user must re-verify them
     * before trusting the new key). Only groups with the member's
     * key get the notice: a group that was never encrypted has no
     * key to change.
     */
    suspend fun onPeerKeyChanged(address: String, wasVerified: Boolean, now: Long) {
        val canonical = address.canonicalPhone()
        val kind = if (wasVerified) {
            E2eNoticeKind.GROUP_KEY_CHANGED_VERIFIED
        } else {
            E2eNoticeKind.GROUP_KEY_CHANGED
        }
        for (groupId in groupKeys.groupIdsForSender(canonical)) {
            val conversationId = conversationIdForGroup(groupId, members = null) ?: continue
            notices.record(conversationId, kind, now, subject = canonical)
        }
    }

    /**
     * Fires when a member is about to flip to NOT_RELAY (a plain
     * SMS arrived from them) — the caller MUST call this BEFORE
     * the peer flips, so the state check below still sees the
     * group as it was. A GROUP_DEACTIVATED notice lands in every
     * group that WAS encrypted and contains the member: the group
     * drops to plain, and the thread must say why.
     */
    suspend fun onPeerLeftRelay(address: String, now: Long) {
        val canonical = address.canonicalPhone()
        for (groupId in groupKeys.groupIdsForSender(canonical)) {
            val conversationId = conversationIdForGroup(groupId, members = null)
            if (conversationId != null && wasGroupEncrypted(conversationId)) {
                notices.record(conversationId, E2eNoticeKind.GROUP_DEACTIVATED, now, subject = canonical)
            }
        }
    }

    /** Whether this conversation's group is currently ENCRYPTED (read from its stored addresses). */
    private suspend fun wasGroupEncrypted(conversationId: Long): Boolean {
        val conversation = conversationDao.findById(conversationId) ?: return false
        val thread = PhoneAddress.list(conversation.addressesCsv)
            .map { it.normalized.canonicalPhone() }
        return runCatching { stateProvider.groupState(thread) }.getOrNull() ==
            GroupEncryptionState.Encrypted
    }

    // ----- Conversation resolution -----

    /**
     * The conversation for a group: from the member list when
     * known (a decrypted message's key row), from the stored key
     * rows when only the group id is known (a notice path), or
     * from a candidate-id scan of the group conversations when no
     * key row exists yet (an undecryptable message's placeholder).
     * Null when the group matches no conversation and cannot be
     * created (our own number is unknown — creation needs the
     * thread addresses, which need ourselves removed).
     */
    suspend fun conversationIdForGroup(groupId: String, members: List<String>?): Long? {
        val known = members ?: groupKeys.membersForGroup(groupId)
        return if (known != null) {
            resolveConversationId(known)
        } else {
            findConversationIdForGroupId(groupId)
        }
    }

    /**
     * Resolves a conversation from a full member list: the
     * minus-one match first (no creation — a stray distribution
     * must not create a thread), then find-or-create from the
     * thread addresses when our own number is known.
     */
    suspend fun resolveConversationId(members: List<String>): Long? {
        val found = mirror.findGroupConversationId(members.map { PhoneAddress.of(it) })
        if (found != null) return found
        val own = ownNumber() ?: return null
        val thread = members.filter { it != own }
        return mirror.ensureGroupConversation(thread.map { PhoneAddress.of(it) })
    }

    /**
     * Finds a group conversation by its group id alone: computes
     * the candidate id for every stored group conversation (thread
     * addresses + ourselves) and matches. The fallback for an
     * undecryptable message, where no key row (and no member
     * list) exists yet. Null when our own number is unknown —
     * without it, no candidate id can be formed.
     */
    suspend fun findConversationIdForGroupId(groupId: String): Long? {
        val own = ownNumber() ?: return null
        for (conversation in conversationDao.snapshotGroupConversations()) {
            val thread = PhoneAddress.list(conversation.addressesCsv)
                .map { it.normalized.canonicalPhone() }
            val full = E2eGroupWireFormat.canonicalMembers(thread + own)
            if (E2eGroupWireFormat.deriveGroupIdHex(full) == groupId) return conversation.id
        }
        return null
    }

    companion object {
        private val UTF_8 = StandardCharsets.UTF_8

        /** Requester-side key-request limit lives in [GroupKeyRequestClock] (persisted). */

        /** Responder-side key re-send limit: one re-send per member per day (persisted). */
        const val KEY_RESEND_INTERVAL_MS: Long = 86_400_000L
    }
}
