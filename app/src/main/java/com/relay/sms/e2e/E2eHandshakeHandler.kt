/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.repository.BlockedNumberRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles the handshake data SMS (design §2.3): probes and bundle
 * replies on port [E2eHandshake.E2E_DATA_SMS_PORT], plus the
 * auxiliary data-SMS signals (typing, presence, read receipts,
 * boot status, group name).
 *
 * Round 45 — the same packets can also arrive as regular SMS
 * ([E2eHandshakeSms], one `RLYH:` text each), handled by
 * [handleSms]. A bundle reply follows the probe's arrival channel
 * ([HandshakeChannel]) — a probe that arrived by text is answered
 * by text, a probe by data SMS by data SMS. Symmetric, no extra
 * signalling.
 *
 * This class is the dispatch only: the probe / bundle exchange,
 * the key-change event, and the kept-ciphertext retry live in
 * [E2eHandshakeSessionHandler]; the auxiliary signals live in
 * [E2eHandshakeSignalHandler]. Both are built from this handler's
 * own dependencies, so the constructor — and every
 * hand-constructed handler in the tests — is unchanged (the
 * [LastViewedReceiver] precedent).
 *
 * - **Media-capability declaration received** (round 48) → the peer is
 *   recorded as media-capable, and our own declaration goes back when
 *   we have not announced to them yet (both in
 *   [E2eMediaCapabilityManager.onDeclarationReceived]). No session
 *   work, no notice — the declaration is pure capability signaling.
 *
 * Anything that is not one of our packets (bad magic, version, type,
 * length) is dropped — and the drop is recorded with its reason
 * (`e2e-decode-failed`), so a packet that arrives but fails
 * validation is separable in the log from one that never arrived.
 * Blocked senders are dropped too, like on the SMS path (recorded
 * as `e2e-blocked-sender`).
 *
 * Error-log rules (§8.3): no keys, no payload bytes, no message
 * content — state transitions and conversation ids only. The
 * handshake events (probe received, bundle sent, bundle
 * rate-limited) are recorded in the error log via
 * [E2eFailureRecorder] too — fixed messages only — so the inbound
 * path stays visible in release builds, where Timber is a no-op
 * (round 42 diagnostic). The diagnostic events do carry the
 * sender's address (a phone number already in the user's threads):
 * without it, a log full of "a probe arrived" cannot say from
 * whom, which is the whole question when a third phone cannot
 * complete a handshake. Never a key, a payload byte, or content.
 */
@Singleton
class E2eHandshakeHandler @Inject constructor(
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
    private val blockedRepo: BlockedNumberRepository,
    private val recorder: E2eFailureRecorder,
    private val mediaCapability: E2eMediaCapabilityManager,
    // Round 49 — the group session manager (group key-change notices).
    private val groupSessions: E2eGroupSessionManager,
    // Round 57 — "[Name] is on Relay!" notification, fired when a
    // bundle records a genuinely new ACTIVATED notice (see
    // [handleBundle]). Nullable with a null default so the existing
    // handler tests — which construct the handler by hand — keep
    // compiling untouched; Hilt always provides the real notifier.
    private val activatedNotifier: com.relay.sms.system.notifications.E2eActivatedNotifier? = null,
    // Round 58 — the gated automatic `RLYH:` fallback
    // ([E2eAutoFallback]): armed when a bundle reply is sent (see
    // [handleProbe]) or a bundle arrives without a session (see
    // [handleBundle]). Same nullable-default precedent as the
    // notifier above; Hilt always provides the real fallback.
    private val autoFallback: E2eAutoFallback? = null,
    // Round 67 — the peer-activity dependencies ([PeerActivityDeps]:
    // typing store + 1:1 lookup + typing forward sink + presence
    // store + presence forward sink (round 69)). Grouped so this
    // constructor stays under Detekt's LongParameterList threshold
    // (the presence manager pushed it to 20). Defaults to an empty
    // deps (a hand-constructed handler in a test drops
    // typing/presence the same way the nullable seams did); Hilt
    // provides the real stores in production.
    private val peerActivity: PeerActivityDeps = PeerActivityDeps(null, null, null, null, null),
    // Round 71 — the optional feature stores
    // ([E2eHandlerOptionalStores]): the per-member group read
    // state (round 69), the boot status responder (round 70), and
    // the group-name last-writer-wins state (round 71). Grouped
    // so this constructor stays under Detekt's LongParameterList
    // threshold — the group-name store was the 20th parameter,
    // and 20 already trips the rule at its threshold of 20
    // (round 67 grouped the peer-activity deps for the same
    // reason). Defaults to empty stores (a hand-constructed
    // handler in a test drops the branches the same way the
    // nullable seams did); Hilt provides the real stores in
    // production.
    private val optionalStores: E2eHandlerOptionalStores =
        E2eHandlerOptionalStores(null, null, null),
    // 2026-12-17 — clears the one-rescue incident marker
    // when kept ciphertext recovers. Nullable-default like
    // the other seams; Hilt provides the shared clock.
    private val signalClock: AutomaticSignalClock? = null,
) {
    // The session half ([E2eHandshakeSessionHandler]) and the
    // auxiliary-signal half ([E2eHandshakeSignalHandler]), built
    // from this handler's own dependencies (see the class KDoc).
    private val sessionHandler: E2eHandshakeSessionHandler by lazy {
        E2eHandshakeSessionHandler(
            peers = peers,
            sessions = sessions,
            accountManager = accountManager,
            crypto = crypto,
            decryptor = decryptor,
            notices = notices,
            dataSmsSender = dataSmsSender,
            conversationDao = conversationDao,
            messageDao = messageDao,
            phoneIdentity = phoneIdentity,
            recorder = recorder,
            mediaCapability = mediaCapability,
            groupSessions = groupSessions,
            activatedNotifier = activatedNotifier,
            autoFallback = autoFallback,
            profileSender = optionalStores.profileSender,
            signalClock = signalClock,
        )
    }

    private val signalHandler: E2eHandshakeSignalHandler by lazy {
        E2eHandshakeSignalHandler(
            blockedRepo = blockedRepo,
            recorder = recorder,
            peerActivity = peerActivity,
            groupSessions = groupSessions,
            conversationDao = conversationDao,
            messageDao = messageDao,
            optionalStores = optionalStores,
        )
    }

    /**
     * Handles one received data SMS. Returns `true` when the packet was
     * one of ours (probe, bundle, capability, typing, presence,
     * group presence, read receipt, group read receipt, boot status request,
     * group boot status request, group name, profile, or profile avatar chunk)
     * and was processed; `false` when it was dropped
     * (not our packet, blocked sender, or a failed bundle build).
     * Never throws.
     */
    suspend fun handleDataSms(
        address: String,
        data: ByteArray,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        // Round 67 — presence first: the `0x06` type is unknown to
        // the handshake codec, which would fail it as UNKNOWN_TYPE
        // below — so the presence packet is decoded here, before
        // the handshake decode runs. Presence is data-SMS-only by
        // design (see [PresencePacket]), so the text path
        // ([handleSms]) never sees one.
        // Round 68 — read receipt next, same reason: the `0x07`
        // type is unknown to the handshake codec, and a receipt
        // is data-SMS-only by design (see [ReadReceiptPacket]).
        // Round 69 — group read receipt next, same reason: the
        // `0x08` type is unknown to the handshake codec, and a
        // group receipt is data-SMS-only by design (see
        // [GroupReadReceiptPacket]). Decoded after the 1:1
        // receipt: the three frames are disjoint sizes (7 vs 14
        // vs 30) and types, so at most one matches and the order
        // is only a reading convenience. A single `when` return
        // (Detekt ReturnCount) instead of one early return per
        // packet type.
        // Round 70 — boot status request next, same reason: the
        // `0x09` type is unknown to the handshake codec, and a
        // status request is data-SMS-only by design (see
        // [BootStatusRequestPacket]). Same 7-byte size as the
        // presence frame, but a different type byte, so at most
        // one of the two matches.
        // Round 71 — group boot status request next, same
        // reason: the `0x0A` type is unknown to the handshake
        // codec, and a group status request is data-SMS-only by
        // design (see [GroupBootStatusRequestPacket]). 23 bytes
        // — disjoint from every other frame — so at most one
        // decode matches.
        // Round 71 — group name next, same reason: the `0x0B`
        // type is unknown to the handshake codec, and a group
        // name is data-SMS-only by design (see
        // [GroupNamePacket]). Variable length (31..140 bytes),
        // disjoint from every fixed-size frame by its type byte,
        // so at most one decode matches.
        // Round 72 — group presence next, same reason: the `0x0C`
        // type is unknown to the handshake codec, and a group
        // presence packet is data-SMS-only by design (see
        // [GroupPresencePacket]). 23 bytes — the same size as the
        // group boot status request, but a different type byte,
        // so at most one decode matches.
        // Round 73 — last-viewed next, same reason: the `0x0D`
        // type is unknown to the handshake codec, and a
        // last-viewed packet is data-SMS-only by design (see
        // [LastViewedPacket]). 15 bytes — disjoint from every
        // other frame — so at most one decode matches. The
        // group form (`0x0E`, see [GroupLastViewedPacket]) is
        // 31 bytes, also disjoint.
        // Round 74 — profile next, same reason: the `0x0F`
        // type is unknown to the handshake codec, and a profile
        // is data-SMS-only by design (see [ProfilePacket]).
        // Variable length (24..140 bytes), disjoint from every
        // fixed-size frame by its type byte, so at most one
        // decode matches. The avatar chunks (`0x10`, see
        // [ProfileAvatarChunkPacket]) are 17..140 bytes, also
        // disjoint by type byte.
        val presence = PresencePacket.decodeSignal(data)
        val receipt = ReadReceiptPacket.decodePacket(data)
        val groupReceipt = GroupReadReceiptPacket.decode(data)
        val statusRequest = BootStatusRequestPacket.decode(data)
        val groupStatusRequest = GroupBootStatusRequestPacket.decode(data)
        val groupName = GroupNamePacket.decode(data)
        val groupPresence = GroupPresencePacket.decode(data)
        val lastViewed = LastViewedPacket.decode(data)
        val groupLastViewed = GroupLastViewedPacket.decode(data)
        val profile = ProfilePacket.decode(data)
        val profileAvatarChunk = ProfileAvatarChunkPacket.decode(data)
        val profileRequest = ProfileRequestPacket.decode(data)
        val profileChunkRequest = ProfileAvatarChunkRequestPacket.decode(data)
        val profileSubChunk = ProfileAvatarSubChunkPacket.decode(data)
        val profileAck = ProfileAckPacket.decode(data)
        return when {
            presence != null -> signalHandler.handlePresence(address, presence, now)
            groupPresence != null -> signalHandler.handleGroupPresence(
                address,
                groupPresence.groupIdHex,
                groupPresence.signal,
                now,
            )
            lastViewed != null -> signalHandler.handleLastViewed(address, lastViewed)
            groupLastViewed != null -> signalHandler.handleGroupLastViewed(
                address,
                groupLastViewed.groupIdHex,
                groupLastViewed.viewedAtMs,
            )
            receipt != null -> signalHandler.handleReadReceipt(address, receipt, now)
            groupReceipt != null -> signalHandler.handleGroupReadReceipt(
                address,
                groupReceipt,
                now,
            )
            statusRequest != null -> signalHandler.handleStatusRequest(address, statusRequest)
            groupStatusRequest != null -> signalHandler.handleGroupStatusRequest(address, groupStatusRequest)
            groupName != null -> signalHandler.handleGroupName(address, groupName)
            profile != null -> signalHandler.handleProfile(address, profile, subId)
            profileAvatarChunk != null -> signalHandler.handleProfileAvatarChunk(
                address,
                profileAvatarChunk,
                now,
            )
            profileRequest != null -> signalHandler.handleProfileRequest(
                address,
                profileRequest,
            )
            profileChunkRequest != null -> signalHandler.handleProfileAvatarChunkRequest(
                address,
                profileChunkRequest,
                subId,
            )
            profileSubChunk != null -> signalHandler.handleProfileAvatarSubChunk(
                address,
                profileSubChunk,
                now,
            )
            profileAck != null -> signalHandler.handleProfileAck(address, profileAck)
            else -> when (val result = E2eHandshake.decodeWithReason(data)) {
                is E2eHandshake.DecodeResult.Packet -> handlePacket(
                    address,
                    result.packet,
                    subId,
                    now,
                    HandshakeChannel.DATA_SMS,
                )
                is E2eHandshake.DecodeResult.Failure -> {
                    // A packet that reached the handler but fails
                    // validation is a diagnostic signal, not silence:
                    // bad magic here (vs. no arrival line at all in the
                    // receiver) separates "the bytes are wrong" from
                    // "the bytes never arrived".
                    recorder.recordEvent(
                        "e2e-decode-failed",
                        "Data SMS decode failed from $address: " +
                            "${result.reason.name.lowercase().replace('_', '-')}; " +
                            "${data.size} bytes; type ${typeByteLabel(data)}.",
                    )
                    false
                }
            }
        }
    }

    /**
     * Handles one received handshake SMS (round 45): the `RLYH:`
     * text form of a probe or bundle. Same contract as
     * [handleDataSms], and the same handling — the only difference
     * is the channel: a probe that arrived by text earns its bundle
     * reply by text. Returns `false` for anything that is not a
     * well-formed handshake SMS. Never throws.
     */
    suspend fun handleSms(
        address: String,
        text: String,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val bytes = E2eHandshakeSms.parse(text) ?: return false
        // Plain-SMS avatar repair parts ride probe-sized RLYH:
        // packets (see ProfileAvatarSubChunkPacket); decode
        // them before the handshake codec, which would drop
        // the unknown type like an old build does.
        val subChunk = ProfileAvatarSubChunkPacket.decode(bytes)
        if (subChunk != null) {
            return signalHandler.handleProfileAvatarSubChunk(address, subChunk, now)
        }
        val packet = when (val result = E2eHandshake.decodeWithReason(bytes)) {
            is E2eHandshake.DecodeResult.Packet -> result.packet
            is E2eHandshake.DecodeResult.Failure -> {
                recorder.recordEvent(
                    "e2e-decode-failed",
                    "Handshake SMS decode failed from $address: " +
                        "${result.reason.name.lowercase().replace('_', '-')}; " +
                        "${bytes.size} bytes; type ${typeByteLabel(bytes)}.",
                )
                return false
            }
        }
        return handlePacket(address, packet, subId, now, HandshakeChannel.TEXT_SMS)
    }

    /**
     * The type byte of [bytes] as `0xNN` when the header is
     * readable, `none` otherwise — for decode-failure diagnostics.
     * The byte itself, never any payload byte after the header.
     */
    private fun typeByteLabel(bytes: ByteArray): String =
        if (bytes.size >= 6) "0x%02X".format(bytes[5].toInt() and 0xFF) else "none"

    /**
     * Shared core of [handleDataSms] and [handleSms]: the blocked
     * check, then the probe / bundle handling. The channel only
     * decides how the bundle reply travels (see [handleProbe]) —
     * a bundle is a bundle once decoded, whatever carried it.
     */
    private suspend fun handlePacket(
        address: String,
        packet: E2eHandshake.HandshakePacket,
        subId: Int?,
        now: Long,
        channel: HandshakeChannel,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return false
        }
        // The packet type on receipt: the probe / bundle /
        // capability events below each carry it visibly, so the
        // log can say which kind of packet arrived, not just
        // that something did.
        Timber.i("E2E: handshake packet received (%s) on %s", packetTypeName(packet), channel)
        return when (packet) {
            is E2eHandshake.HandshakePacket.Probe -> sessionHandler.handleProbe(address, packet, subId, now, channel)
            is E2eHandshake.HandshakePacket.Bundle -> sessionHandler.handleBundle(address, packet, subId, now, channel)
            is E2eHandshake.HandshakePacket.Capability -> {
                recorder.recordEvent(
                    "e2e-capability-received",
                    "Capability declaration received from $address; " +
                        "media=${packet.mediaCapable}; " +
                        "groups=${packet.groupCapable}; " +
                        "group media=${packet.groupMediaCapable}; " +
                        "chunk recovery=${packet.chunkRecoveryCapable}; " +
                        "edit/delete=${packet.editDeleteCapable}; " +
                        "media delete=${packet.mediaDeleteCapable}; " +
                        "avatar MMS=${packet.avatarMmsCapable}; " +
                        "group leave=${packet.groupLeaveCapable}; " +
                        "group rejoin=${packet.groupRejoinCapable}; " +
                        "transfer key=${packet.transferKeyCapable}; " +
                        "compact media key=${packet.compactMediaKeyCapable}; " +
                        "compact binary=${packet.compactBinaryCapable}; " +
                        "slim transfer=${packet.slimTransferCapable}; " +
                        "disappearing=${packet.disappearingCapable}; " +
                        "webrtc extras=${packet.webrtcExtrasCapable}; " +
                        "direct text=${packet.directTextCapable}; " +
                        "direct media=${packet.directMediaCapable}; " +
                        "direct media stream v2=${packet.directMediaStreamV2Capable}.",
                )
                mediaCapability.onDeclarationReceived(
                    address,
                    subId,
                    now,
                    declared = DeclaredCapabilities(
                        mediaCapable = packet.mediaCapable,
                        groupCapable = packet.groupCapable,
                        groupMediaCapable = packet.groupMediaCapable,
                        chunkRecoveryCapable = packet.chunkRecoveryCapable,
                        editDeleteCapable = packet.editDeleteCapable,
                        mediaDeleteCapable = packet.mediaDeleteCapable,
                        avatarMmsCapable = packet.avatarMmsCapable,
                        groupLeaveCapable = packet.groupLeaveCapable,
                        groupRejoinCapable = packet.groupRejoinCapable,
                        transferKeyCapable = packet.transferKeyCapable,
                        compactMediaKeyCapable = packet.compactMediaKeyCapable,
                        compactBinaryCapable = packet.compactBinaryCapable,
                        slimTransferCapable = packet.slimTransferCapable,
                        disappearingCapable = packet.disappearingCapable,
                        webrtcExtrasCapable = packet.webrtcExtrasCapable,
                        directTextCapable = packet.directTextCapable,
                        directMediaCapable = packet.directMediaCapable,
                        directMediaStreamV2Capable = packet.directMediaStreamV2Capable,
                    ),
                    announceBackRequested = packet.announceBackRequested,
                    channel = channel,
                )
                true
            }
            is E2eHandshake.HandshakePacket.Typing -> signalHandler.handleTyping(address, packet, now)
            is E2eHandshake.HandshakePacket.GroupTyping -> signalHandler.handleGroupTyping(address, packet, now)
        }
    }

    /** Avatar-MMS part intercepted by the MMS receiver (see signal handler). */
    suspend fun handleProfileAvatarMms(
        address: String,
        updatedAtMs: Long,
        avatarHashHex: String,
        bytes: ByteArray,
        subId: Int? = null,
    ): Boolean = signalHandler.handleProfileAvatarMms(
        address,
        updatedAtMs,
        avatarHashHex,
        bytes,
        subId,
    )

    /** Short name for a decoded packet, for the receipt log line. */
    private fun packetTypeName(packet: E2eHandshake.HandshakePacket): String =
        when (packet) {
            is E2eHandshake.HandshakePacket.Probe -> "probe"
            is E2eHandshake.HandshakePacket.Bundle -> "bundle"
            is E2eHandshake.HandshakePacket.Capability -> "capability"
            is E2eHandshake.HandshakePacket.Typing -> "typing"
            is E2eHandshake.HandshakePacket.GroupTyping -> "group typing"
        }

    /**
     * Retries every undecryptable placeholder from a peer against the
     * current sessions (design §4.4 step 3): after a re-establishment,
     * kept ciphertext may decrypt after all. Returns the number of
     * placeholders that became readable messages. Called after a bundle
     * establishes a new session, and after a pre-key message does.
     */
    suspend fun retryDecryptFailed(address: String): Int =
        sessionHandler.retryDecryptFailed(address)
}
