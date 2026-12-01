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
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.BlockedNumberRepository
import timber.log.Timber
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import com.relay.sms.data.local.db.entity.E2ePeerState as StoredPeerState

/**
 * Handles the handshake data SMS (design §2.3): probes and bundle
 * replies on port [E2eHandshake.E2E_DATA_SMS_PORT].
 *
 * Round 45 — the same packets can also arrive as regular SMS
 * ([E2eHandshakeSms], one `RLYH:` text each), handled by
 * [handleSms]. A bundle reply follows the probe's arrival channel
 * ([HandshakeChannel]) — a probe that arrived by text is answered
 * by text, a probe by data SMS by data SMS. Symmetric, no extra
 * signalling.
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
 *   same bundle is the re-establishment, not a duplicate.
 *   A bundle with different keys from a known peer is a key change: the
 *   new session becomes current, the old one stays as a fallback, and kept
 *   ciphertext is retried. Round 48 — the bundle's arrival channel is
 *   recorded ([E2ePeerRepository.recordHandshakeChannel]) and our
 *   media-capability declaration goes out
 *   ([E2eMediaCapabilityManager.announceNow]): the session exists now,
 *   so the declaration has something to advertise.
 * - **Media-capability declaration received** (round 48) → the peer is
 *   recorded as media-capable, and our own declaration goes back when
 *   we have not announced to them yet (both in
 *   [E2eMediaCapabilityManager.onDeclarationReceived]). No session
 *   work, no notice — the declaration is pure capability signaling.
 *
 * Round 48 — the handshake channel is recorded per peer: a bundle
 * arriving on a channel proves our probe reached them on it, and a
 * probe arriving while not yet ENCRYPTED means our bundle reply goes
 * out on that channel (the session establishment proves it arrived).
 * The media-capability declaration reuses that proven channel
 * ([E2eMediaCapabilityManager]); a probe arriving for an
 * already-ENCRYPTED peer does NOT overwrite it — a later exchange on
 * another channel must not displace the proven one.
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
) {

    /**
     * Handles one received data SMS. Returns `true` when the packet was
     * one of ours (probe, bundle, capability, typing, presence,
     * group presence, read receipt, group read receipt, boot status request,
     * group boot status request, or group name)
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
        val presence = PresencePacket.decode(data)
        val receipt = ReadReceiptPacket.decode(data)
        val groupReceipt = GroupReadReceiptPacket.decode(data)
        val statusRequest = BootStatusRequestPacket.decode(data)
        val groupStatusRequest = GroupBootStatusRequestPacket.decode(data)
        val groupName = GroupNamePacket.decode(data)
        val groupPresence = GroupPresencePacket.decode(data)
        return when {
            presence != null -> handlePresence(address, presence, now)
            groupPresence != null -> handleGroupPresence(
                address,
                groupPresence.groupIdHex,
                groupPresence.viewing,
                now,
            )
            receipt != null -> handleReadReceipt(address, receipt)
            groupReceipt != null -> handleGroupReadReceipt(
                address,
                groupReceipt.groupIdHex,
                groupReceipt.readUpToMs,
            )
            statusRequest != null -> handleStatusRequest(address, statusRequest)
            groupStatusRequest != null -> handleGroupStatusRequest(address, groupStatusRequest)
            groupName != null -> handleGroupName(address, groupName)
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
            is E2eHandshake.HandshakePacket.Probe -> handleProbe(address, packet, subId, now, channel)
            is E2eHandshake.HandshakePacket.Bundle -> handleBundle(address, packet, subId, now, channel)
            is E2eHandshake.HandshakePacket.Capability -> {
                recorder.recordEvent(
                    "e2e-capability-received",
                    "Capability declaration received from $address; " +
                        "media=${packet.mediaCapable}; " +
                        "groups=${packet.groupCapable}; " +
                        "group media=${packet.groupMediaCapable}.",
                )
                mediaCapability.onDeclarationReceived(
                    address,
                    subId,
                    now,
                    mediaCapable = packet.mediaCapable,
                    groupCapable = packet.groupCapable,
                    groupMediaCapable = packet.groupMediaCapable,
                )
                true
            }
            // Round 62 — typing indicator: resolve the sender's
            // 1:1 conversation and hand the state to the typing
            // store, which shows it (thread bubble + list dots)
            // and expires it without a heartbeat. No message, no
            // notification, no notice — a transient presence
            // signal, like a media key. A sender with no 1:1
            // thread (or a group sender — the frame carries no
            // group id) has nothing to show the indicator on, so
            // the packet is dropped silently: not an error, and a
            // log line per heartbeat would spam the error log
            // while the peer types. A null manager / repo (a
            // hand-constructed handler in a test) drops the same
            // way — typing is best-effort.
            is E2eHandshake.HandshakePacket.Typing -> {
                val manager = peerActivity.typingManager
                val repo = peerActivity.conversationRepo
                if (manager != null && repo != null) {
                    val conversationId = runCatching {
                        repo.findOneToOneConversationId(address)
                    }.getOrNull()
                    if (conversationId != null) {
                        manager.onTypingReceived(conversationId, packet.typing, now)
                        // Round 66 — forward the PEER's typing
                        // state to linked devices (best-effort:
                        // never throws into this receive path, and
                        // the display above already landed).
                        forwardTyping(conversationId, address, packet.typing, now)
                    } else {
                        Timber.i("E2E: typing packet from %s has no 1:1 conversation", address)
                    }
                }
                true
            }
            // Round 65 — group typing indicator: resolve the
            // group conversation from the packet's group id and
            // hand the state to the typing store, keyed by the
            // sender (the data-SMS origin address), so the thread
            // can name WHO is typing. Same best-effort rules as
            // the 1:1 branch: no message, no notification, no
            // notice — and a sender whose group has no
            // conversation here is dropped silently, not an
            // error. The group id alone resolves the thread (the
            // member list is null — the stored-key / candidate-id
            // fallback in [E2eGroupSessionManager
            // .conversationIdForGroup] covers a group with no key
            // row yet). A null manager (a hand-constructed
            // handler in a test) drops the same way.
            is E2eHandshake.HandshakePacket.GroupTyping -> {
                val manager = peerActivity.typingManager
                if (manager != null) {
                    val conversationId = runCatching {
                        groupSessions.conversationIdForGroup(packet.groupIdHex, members = null)
                    }.getOrNull()
                    if (conversationId != null) {
                        manager.onGroupTypingReceived(conversationId, address, packet.typing, now)
                        // Round 66 — forward the PEER's typing
                        // state to linked devices (best-effort,
                        // like the 1:1 branch above).
                        forwardTyping(conversationId, address, packet.typing, now)
                    } else {
                        Timber.i(
                            "E2E: group typing packet from %s has no group conversation",
                            address,
                        )
                    }
                }
                true
            }
        }
    }

    /**
     * Round 66 — forwards one resolved PEER typing state to
     * linked devices. Best-effort: a null sink (tests) forwards
     * nothing, and a throwing sink is swallowed — the receive
     * path never sees a throw from here, and the hub's own
     * display already landed before this call.
     */
    private suspend fun forwardTyping(
        conversationId: Long,
        senderAddress: String,
        typing: Boolean,
        now: Long,
    ) {
        val sink = peerActivity.typingSyncSink ?: return
        runCatching { sink.forwardTyping(conversationId, senderAddress, typing, now) }
    }

    /**
     * Round 67 — last active / presence: resolve the sender's
     * 1:1 conversation and hand the viewing state to the presence
     * store, which shows it (thread header "Active now" / "Last
     * seen …") and expires the active mark without a heartbeat.
     * No message, no notification, no notice — a transient
     * presence signal, like typing. A sender with no 1:1 thread
     * has nothing to show the status on, so the packet is dropped
     * silently: not an error, and a log line per heartbeat would
     * spam the error log while the peer views the thread. A null
     * manager / repo (a hand-constructed handler in a test) drops
     * the same way — presence is best-effort. Blocked senders
     * are dropped like every other handshake packet (the blocked
     * check lives here, not in [handlePacket], because presence
     * is decoded before the handshake dispatch). Returns `true`
     * — the packet was ours — even when dropped for lack of a
     * conversation, like the typing branch.
     */
    private suspend fun handlePresence(
        address: String,
        viewing: Boolean,
        now: Long,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return false
        }
        val manager = peerActivity.presenceManager
        val repo = peerActivity.conversationRepo
        if (manager != null && repo != null) {
            val conversationId = runCatching {
                repo.findOneToOneConversationId(address)
            }.getOrNull()
            if (conversationId != null) {
                manager.onPresenceReceived(conversationId, viewing, now)
                // Round 69 — forward the PEER's presence state to
                // linked devices (best-effort: never throws into
                // this receive path, and the display above already
                // landed). The mirror of the typing branches' call
                // to [forwardTyping].
                forwardPresence(conversationId, address, viewing, now)
            } else {
                Timber.i("E2E: presence packet from %s has no 1:1 conversation", address)
            }
        }
        return true
    }

    /**
     * Round 69 — forwards one resolved PEER presence state to
     * linked devices. Best-effort: a null sink (tests) forwards
     * nothing, and a throwing sink is swallowed — the receive
     * path never sees a throw from here, and the hub's own
     * display already landed before this call. The mirror of
     * [forwardTyping].
     */
    private suspend fun forwardPresence(
        conversationId: Long,
        senderAddress: String,
        viewing: Boolean,
        now: Long,
    ) {
        val sink = peerActivity.presenceSyncSink ?: return
        runCatching { sink.forwardPresence(conversationId, senderAddress, viewing, now) }
    }

    /**
     * Round 72 — group presence (Relay-to-Relay): resolve the
     * group conversation from the packet's group id and hand
     * the viewing state to the presence store, keyed by the
     * sender (the data-SMS origin address), so the thread can
     * show WHO is viewing the group. The mirror of the 1:1
     * [handlePresence], with the group resolution the group
     * typing branch uses — and the same best-effort rules: no
     * message, no notification, no notice, and a sender whose
     * group has no conversation here is dropped silently, not
     * an error. The PEER's state is forwarded to linked
     * devices too ([forwardPresence]): the sync `presence`
     * frame already carries the sender, so the tablet and the
     * desktop learn the group member's state from the same
     * frame the 1:1 state rides — no new sync frame. A null
     * manager (a hand-constructed handler in a test) drops the
     * same way. Blocked senders are dropped like every other
     * handshake packet (the blocked check lives here, not in
     * [handlePacket], because the packet is decoded before the
     * handshake dispatch). Returns `true` — the packet was
     * ours — even when dropped for lack of a conversation, like
     * the presence branch.
     */
    private suspend fun handleGroupPresence(
        address: String,
        groupIdHex: String,
        viewing: Boolean,
        now: Long,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return false
        }
        val manager = peerActivity.presenceManager
        if (manager != null) {
            val conversationId = runCatching {
                groupSessions.conversationIdForGroup(groupIdHex, members = null)
            }.getOrNull()
            if (conversationId != null) {
                manager.onGroupPresenceReceived(conversationId, address, viewing, now)
                // Round 72 — forward the PEER's group presence
                // to linked devices (best-effort, like the 1:1
                // branch above).
                forwardPresence(conversationId, address, viewing, now)
            } else {
                Timber.i(
                    "E2E: group presence packet from %s has no group conversation",
                    address,
                )
            }
        }
        return true
    }

    /**
     * Round 68 — read receipts (Relay-to-Relay, 1:1): resolve
     * the sender's 1:1 conversation and stamp `read_at` on its
     * outgoing messages dated at or before the receipt's "read
     * up to" timestamp (see [com.relay.sms.data.local.db.dao
     * .MessageDao.markOutgoingReadUpTo]) — the bubble then shows
     * "Read 2:34 PM" where it showed "Delivered". No message,
     * no notification, no notice — a transient delivery signal,
     * like typing. A sender with no 1:1 thread has nothing to
     * mark, so the packet is dropped silently: not an error.
     * A null repo (a hand-constructed handler in a test) drops
     * the same way — read receipts are best-effort. Blocked
     * senders are dropped like every other handshake packet
     * (the blocked check lives here, not in [handlePacket],
     * because the receipt is decoded before the handshake
     * dispatch). Returns `true` — the packet was ours — even
     * when dropped for lack of a conversation, like the
     * presence branch.
     *
     * Deliberately NOT gated on the read-receipts toggle: the
     * toggle controls whether THIS phone sends receipts, not
     * whether it honours the peer's (see [com.relay.sms.domain
     * .settings.EncryptionSettings.readReceipts]).
     */
    private suspend fun handleReadReceipt(
        address: String,
        readUpToMs: Long,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return false
        }
        val repo = peerActivity.conversationRepo
        if (repo != null) {
            val conversationId = runCatching {
                repo.findOneToOneConversationId(address)
            }.getOrNull()
            if (conversationId != null) {
                runCatching {
                    messageDao.markOutgoingReadUpTo(conversationId, readUpToMs)
                }
            } else {
                Timber.i("E2E: read receipt from %s has no 1:1 conversation", address)
            }
        }
        return true
    }

    /**
     * Round 70 — boot status check (Relay-to-Relay, 1:1): the
     * peer's phone booted and asks "what did I miss while I was
     * off?" — answer through the responder ([E2eHandlerOptionalStores.bootStatusResponder]),
     * which sends back a STOP presence packet and/or a fresh
     * read receipt via the existing senders. No message, no
     * notification, no notice — a transient status signal, like
     * typing. A sender with no 1:1 thread, or no live session,
     * earns silence from the responder, not an error. A null
     * responder (a hand-constructed handler in a test) drops
     * the same way — the boot check is best-effort. Blocked
     * senders are dropped like every other handshake packet
     * (the blocked check lives here, not in [handlePacket],
     * because the request is decoded before the handshake
     * dispatch). Returns `true` — the packet was ours — even
     * when the responder sent nothing, like the presence branch.
     */
    private suspend fun handleStatusRequest(
        address: String,
        request: BootStatusRequestPacket.Decoded,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return false
        }
        optionalStores.bootStatusResponder?.onStatusRequest(address, request)
        return true
    }

    /**
     * Round 71 — boot status check for groups (Relay-to-Relay):
     * a member's phone booted and asks "what did I miss in this
     * group while I was off?" — answer through the responder
     * ([E2eHandlerOptionalStores.bootStatusResponder]), which sends back a STOP presence
     * packet to the requester and/or a fresh group read receipt
     * for the group via the existing senders. No message, no
     * notification, no notice — a transient status signal, like
     * the 1:1 request. A sender whose group does not resolve
     * here, is not encrypted, or does not count the sender as a
     * member earns silence from the responder, not an error. A
     * null responder (a hand-constructed handler in a test)
     * drops the same way — the boot check is best-effort.
     * Blocked senders are dropped like every other handshake
     * packet (the blocked check lives here, not in
     * [handlePacket], because the request is decoded before the
     * handshake dispatch). Returns `true` — the packet was ours
     * — even when the responder sent nothing, like the 1:1
     * branch. No new constructor parameter: the group branch
     * reuses the round-70 responder, so this handler stays at
     * 19 parameters (Detekt's limit is 20).
     */
    private suspend fun handleGroupStatusRequest(
        address: String,
        request: GroupBootStatusRequestPacket.Decoded,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return false
        }
        optionalStores.bootStatusResponder?.onGroupStatusRequest(address, request)
        return true
    }

    /**
     * Round 69 — group read receipts (Relay-to-Relay): resolve
     * the group conversation from the packet's group id and
     * stamp `read_at` on MY outgoing messages in it dated at or
     * before the receipt's "read up to" timestamp (see
     * [com.relay.sms.data.local.db.dao.MessageDao
     * .markOutgoingReadUpTo]) — the bubble then shows "Read
     * 2:34 PM" where it showed "Delivered", once at least one
     * member has read. The stamp is first-read-only per
     * message, so the first member's read time is the one the
     * bubble keeps. The member's own watermark is recorded in
     * the per-member store ([E2eHandlerOptionalStores.groupReadStore]) keyed by the
     * sender's address — that is the who-read half, and a later
     * per-member display reads it from there. No message, no
     * notification, no notice — a transient delivery signal,
     * like the 1:1 receipt. A sender whose group has no
     * conversation here is dropped silently, not an error. A
     * null store (a hand-constructed handler in a test) still
     * stamps `read_at` — only the per-member record is skipped.
     * Blocked senders are dropped like every other handshake
     * packet (the blocked check lives here, not in
     * [handlePacket], because the receipt is decoded before the
     * handshake dispatch). Receiving is deliberately NOT gated
     * on the read-receipts toggle, like the 1:1 receipt: the
     * toggle controls whether THIS phone sends receipts, not
     * whether it honours the peer's. Returns `true` — the
     * packet was ours — even when dropped for lack of a
     * conversation, like the 1:1 branch.
     */
    private suspend fun handleGroupReadReceipt(
        address: String,
        groupIdHex: String,
        readUpToMs: Long,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return false
        }
        val conversationId = runCatching {
            groupSessions.conversationIdForGroup(groupIdHex, members = null)
        }.getOrNull()
        if (conversationId != null) {
            optionalStores.groupReadStore?.let { store ->
                runCatching { store.record(conversationId, address, readUpToMs) }
            }
            runCatching {
                messageDao.markOutgoingReadUpTo(conversationId, readUpToMs)
            }
        } else {
            Timber.i("E2E: group read receipt from %s has no group conversation", address)
        }
        return true
    }

    /**
     * Round 71 — group name sync (Relay-to-Relay): resolve the
     * group conversation from the packet's group id and apply
     * the rename to its `customName` — but only when the rename
     * wins last-writer-wins against the stored record
     * ([E2eHandlerOptionalStores.groupNameStore]): a delayed or re-delivered older
     * packet never rewinds a newer name, and two members
     * renaming at the same millisecond converge on the same
     * winner (the greater sender address). A null store (a
     * hand-constructed handler in a test) applies
     * unconditionally — only the ordering copy is skipped. The
     * conversation-row write is what linked devices see: the
     * sync engine pushes the updated conversation (with the new
     * `custom_name`) to the tablet and the desktop, so no
     * separate forward is needed here. No message, no
     * notification, no notice — a rename is a display change,
     * like a read receipt. A sender whose group has no
     * conversation here is dropped silently, not an error — a
     * rename for a never-messaged group cannot be applied yet,
     * and the next rename retries it. Blocked senders are
     * dropped like every other handshake packet (the blocked
     * check lives here, not in [handlePacket], because the
     * group-name packet is decoded before the handshake
     * dispatch). Receiving is deliberately NOT gated on any
     * toggle or on the group being encrypted: the name syncs
     * for plain SMS/MMS groups too, and anyone can rename.
     * Returns `true` — the packet was ours — even when dropped
     * for lack of a conversation, like the group-receipt
     * branch. The store write and the row write are not one
     * transaction (the same shape as the receipt branch), so a
     * concurrent newer packet landing between them could, in
     * theory, be overwritten by the older row write — the
     * receive path processes data SMS in arrival order, and a
     * rename is user-paced, so the window is negligible.
     */
    private suspend fun handleGroupName(
        address: String,
        packet: GroupNamePacket.Decoded,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return false
        }
        val conversationId = runCatching {
            groupSessions.conversationIdForGroup(packet.groupIdHex, members = null)
        }.getOrNull()
        if (conversationId != null) {
            val sender = address.canonicalPhone()
            val won = optionalStores.groupNameStore?.let { store ->
                runCatching {
                    store.applyIfNewer(packet.groupIdHex, packet.name, packet.updatedAtMs, sender)
                }.getOrNull()
            } ?: true
            if (won) {
                runCatching { conversationDao.setCustomName(conversationId, packet.name) }
            }
        } else {
            Timber.i("E2E: group name packet from %s has no group conversation", address)
        }
        return true
    }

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
    suspend fun retryDecryptFailed(address: String): Int {
        var retried = 0
        for (row in messageDao.findDecryptFailed(address)) {
            val plaintext = decryptKept(row.ciphertext, address) ?: continue
            messageDao.update(
                row.copy(body = plaintext, decryptFailed = false, ciphertext = null),
            )
            messageDao.refreshConversationPreview(row.conversationId)
            retried++
        }
        if (retried > 0) Timber.i("E2E: %d kept ciphertext(s) decrypted on retry", retried)
        return retried
    }

    private suspend fun handleProbe(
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
        if (!probe.manual && !E2eProbePolicy.canReplyWithBundle(peer?.lastBundleReplyAt, now)) {
            Timber.i("E2E: bundle reply rate-limited (one per sender per day)")
            // Without this entry, "probe received but no
            // bundle-sent and no failure" is ambiguous — with it,
            // every outcome is separable.
            recorder.recordEvent(
                "e2e-bundle-rate-limited",
                "Bundle reply rate-limited for $address (one per sender per day).",
            )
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

    private suspend fun handleBundle(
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
        if (wasEncrypted &&
            !keysChanged(peer, curveB64, edB64) &&
            sessions.get().currentSessionId(address) != null
        ) {
            Timber.i("E2E: duplicate bundle ignored (first reply wins)")
            recorder.recordEvent(
                "e2e-bundle-received",
                "Bundle received from $address; duplicate ignored (first reply wins); " +
                    "session created: no; state flipped to ENCRYPTED: no.",
            )
            return true
        }
        if (keysChanged(peer, curveB64, edB64)) {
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
        // Round 48 — the session exists now, so our media
        // capability is worth declaring: the peer learns we can do
        // encrypted media, on the channel this bundle just proved.
        // Best-effort (never throws); a failed send retries on the
        // next thread-open via the announced flag.
        mediaCapability.announceNow(address, subId, now)
        return true
    }

    /**
     * A key-change event (§4.4): the peer's identity keys differ from
     * the ones on file (reinstall / new phone). Messages keep flowing
     * (TOFU + notice): the verified flag clears and an in-thread notice
     * records the change. The caller re-establishes the session.
     */
    private suspend fun onKeyChanged(address: String, wasVerified: Boolean, now: Long) {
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

    /** Decrypts one kept ciphertext, or null when it still cannot be read. */
    private suspend fun decryptKept(ciphertext: String?, address: String): String? {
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
        if (payload.payloadType != E2eWireFormat.PayloadType.TEXT) return null
        return when (val result = decryptor.decrypt(address, payload)) {
            is E2eSessionDecryptor.Outcome.Decrypted ->
                result.plaintext.toString(Charsets.UTF_8)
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
}
