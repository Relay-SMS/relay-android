/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.DataStorePeerProfileStore
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.repository.BlockedNumberRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * The auxiliary-signal half of [E2eHandshakeHandler], split out in
 * round 74: that class is at Detekt's `LargeClass` ceiling, and this
 * half — presence, group presence, read receipts (1:1 and group),
 * boot status requests (1:1 and group), group-name sync, and the
 * typing indicators — is one coherent concern: transient signals
 * that update a store and never a message, a notification, or a
 * notice. Best-effort throughout: a sender with no conversation
 * here is dropped silently, not an error, and a null manager /
 * repo / store (a hand-constructed handler in a test) drops the
 * same way. Blocked senders are dropped like every other
 * handshake packet (the blocked check lives here, not in
 * [E2eHandshakeHandler.handlePacket], because these packets are
 * decoded before the handshake dispatch). Every branch returns
 * `true` — the packet was ours — even when dropped for lack of a
 * conversation, like the typing branch.
 *
 * Built from the handler's own dependencies, so the handler's
 * constructor — and every hand-constructed handler in the tests —
 * is unchanged (the [LastViewedReceiver] precedent).
 */
internal class E2eHandshakeSignalHandler(
    private val blockedRepo: BlockedNumberRepository,
    private val recorder: E2eFailureRecorder,
    private val peerActivity: PeerActivityDeps,
    private val groupSessions: E2eGroupSessionManager,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val optionalStores: E2eHandlerOptionalStores,
) {

    /**
     * Round 62 — typing indicator: resolve the sender's
     * 1:1 conversation and hand the state to the typing
     * store, which shows it (thread bubble + list dots)
     * and expires it without a heartbeat. No message, no
     * notification, no notice — a transient presence
     * signal, like a media key. A sender with no 1:1
     * thread (or a group sender — the frame carries no
     * group id) has nothing to show the indicator on, so
     * the packet is dropped silently: not an error, and a
     * log line per heartbeat would spam the error log
     * while the peer types. A null manager / repo (a
     * hand-constructed handler in a test) drops the same
     * way — typing is best-effort.
     */
    suspend fun handleTyping(
        address: String,
        packet: E2eHandshake.HandshakePacket.Typing,
        now: Long,
    ): Boolean {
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
        return true
    }

    /**
     * Round 65 — group typing indicator: resolve the
     * group conversation from the packet's group id and
     * hand the state to the typing store, keyed by the
     * sender (the data-SMS origin address), so the thread
     * can name WHO is typing. Same best-effort rules as
     * the 1:1 branch: no message, no notification, no
     * notice — and a sender whose group has no
     * conversation here is dropped silently, not an
     * error. The group id alone resolves the thread (the
     * member list is null — the stored-key / candidate-id
     * fallback in [E2eGroupSessionManager
     * .conversationIdForGroup] covers a group with no key
     * row yet). A null manager (a hand-constructed
     * handler in a test) drops the same way.
     */
    suspend fun handleGroupTyping(
        address: String,
        packet: E2eHandshake.HandshakePacket.GroupTyping,
        now: Long,
    ): Boolean {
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
        return true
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
    suspend fun handlePresence(
        address: String,
        signal: PresenceSignal,
        now: Long,
    ): Boolean {
        val viewing = signal.viewing
        if (isBlocked(address)) return false
        val manager = peerActivity.presenceManager
        val repo = peerActivity.conversationRepo
        if (manager != null && repo != null) {
            val conversationId = runCatching {
                repo.findOneToOneConversationId(address)
            }.getOrNull()
            if (conversationId != null) {
                // Round 73 — a STOP answering OUR boot request is
                // not a live "stopped viewing": clear the active
                // mark, but stamp NOTHING (see [PresenceManager
                // .isBootAnswer]) — and forward NOTHING either:
                // linked devices learn the corrected value from
                // the next `presence_snapshot`, and forwarding
                // this STOP would stamp the arrival time there.
                val bootAnswer = !viewing && manager.isBootAnswer(conversationId, now)
                manager.onPresenceReceived(
                    conversationId,
                    viewing,
                    now,
                    !bootAnswer,
                    signal.state,
                )
                // The state packet's read claim marks our
                // outgoing read like a receipt — including a
                // boot-answer-shaped away packet, whose claim
                // (if any) is still the peer's honest watermark.
                markReadFromPresence(conversationId, signal, now, groupSender = null)
                if (!bootAnswer) {
                    // Forward the PEER's state + claim to linked
                    // devices (best-effort; display already landed).
                    forwardPresence(conversationId, address, signal, now)
                }
            } else {
                Timber.i("E2E: presence packet from %s has no 1:1 conversation", address)
            }
        }
        return true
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
    suspend fun handleGroupPresence(
        address: String,
        groupIdHex: String,
        signal: PresenceSignal,
        now: Long,
    ): Boolean {
        val viewing = signal.viewing
        if (isBlocked(address)) return false
        val manager = peerActivity.presenceManager
        if (manager != null) {
            val conversationId = runCatching {
                groupSessions.conversationIdForGroup(groupIdHex, members = null)
            }.getOrNull()
            if (conversationId != null) {
                // Round 73 — a STOP answering OUR boot request is
                // not a live "stopped viewing": clear the active
                // mark, but stamp NOTHING (see [PresenceManager
                // .isGroupBootAnswer]) — and forward NOTHING
                // either, for the same reason as the 1:1 branch
                // above.
                val bootAnswer = !viewing &&
                    manager.isGroupBootAnswer(conversationId, address, now)
                manager.onGroupPresenceReceived(
                    conversationId,
                    address,
                    viewing,
                    now,
                    !bootAnswer,
                    signal.state,
                )
                markReadFromPresence(conversationId, signal, now, groupSender = address)
                if (!bootAnswer) {
                    forwardPresence(conversationId, address, signal, now)
                }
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
     * The outgoing-date cutoff a receipt actually covers.
     * V2 names the newest readable message: mark up to that
     * exact row in this conversation (its date is our own
     * send time, so the match is exact). Legacy watermark-only
     * receipts get the carrier-second tolerance: the reader's
     * incoming date is truncated to whole seconds while our
     * outgoing date carries millis, so the covered message
     * sits up to 999ms past the watermark — without this,
     * `date <= watermark` missed it and Read never showed
     * (Kristin 2026-12-18). An unknown ID (message deleted
     * here) falls back to the same tolerance.
     */
    private suspend fun resolveReceiptCutoff(
        conversationId: Long,
        readUpToMs: Long,
        e2eMessageId: String?,
    ): Long {
        if (e2eMessageId != null) {
            val row = runCatching { messageDao.findByE2eMessageId(e2eMessageId) }
                .getOrNull()
                ?.firstOrNull { it.conversationId == conversationId && it.direction == MessageDirection.OUTGOING }
            if (row != null) return row.date
        }
        return readUpToMs + LEGACY_RECEIPT_TOLERANCE_MS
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
    suspend fun handleReadReceipt(
        address: String,
        receipt: ReadReceiptPacket.Decoded,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val readUpToMs = receipt.readUpToMs
        if (isBlocked(address)) return false
        val repo = peerActivity.conversationRepo
        if (repo != null) {
            val conversationId = runCatching {
                repo.findOneToOneConversationId(address)
            }.getOrNull()
            if (conversationId != null) {
                val cutoffMs = resolveReceiptCutoff(
                    conversationId,
                    readUpToMs,
                    receipt.e2eMessageId,
                )
                runCatching {
                    messageDao.markOutgoingReadUpTo(conversationId, cutoffMs, now)
                }
                // Carrier recovery proof: the peer read an
                // outgoing message dated after the carrier
                // notice, so the line demonstrably works —
                // end the cooldown and its banner now instead
                // of waiting out the 24-hour expiry. A receipt
                // covering only pre-notice messages proves
                // nothing (recoveryDue checks the watermark).
                runCatching {
                    optionalStores.carrierRecovery
                        ?.check(deliveredMessageAt = readUpToMs)
                }
            } else {
                Timber.i("E2E: read receipt from %s has no 1:1 conversation", address)
            }
        }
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
    suspend fun handleGroupReadReceipt(
        address: String,
        receipt: GroupReadReceiptPacket.Decoded,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val groupIdHex = receipt.groupIdHex
        val readUpToMs = receipt.readUpToMs
        if (isBlocked(address)) return false
        val conversationId = runCatching {
            groupSessions.conversationIdForGroup(groupIdHex, members = null)
        }.getOrNull()
        if (conversationId != null) {
            optionalStores.groupReadStore?.let { store ->
                runCatching { store.record(conversationId, address, readUpToMs) }
            }
            val cutoffMs = resolveReceiptCutoff(
                conversationId,
                readUpToMs,
                receipt.e2eMessageId,
            )
            runCatching {
                messageDao.markOutgoingReadUpTo(conversationId, cutoffMs, now)
            }
            // Same carrier recovery proof as the 1:1 receipt.
            runCatching {
                optionalStores.carrierRecovery
                    ?.check(deliveredMessageAt = readUpToMs)
            }
        } else {
            Timber.i("E2E: group read receipt from %s has no group conversation", address)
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
    suspend fun handleStatusRequest(
        address: String,
        request: BootStatusRequestPacket.Decoded,
    ): Boolean {
        if (isBlocked(address)) return false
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
    suspend fun handleGroupStatusRequest(
        address: String,
        request: GroupBootStatusRequestPacket.Decoded,
    ): Boolean {
        if (isBlocked(address)) return false
        optionalStores.bootStatusResponder?.onGroupStatusRequest(address, request)
        return true
    }

    /**
     * Profile refresh request ([ProfileRequestPacket], sent
     * on thread open): answer through the responder, which
     * re-sends our profile in full only when it differs from
     * what the requester holds. Blocked senders are dropped
     * like every other handshake packet. Returns `true` —
     * the packet was ours — even when nothing was sent.
     */
    suspend fun handleProfileRequest(
        address: String,
        request: ProfileRequestPacket.Decoded,
    ): Boolean {
        if (isBlocked(address)) return false
        optionalStores.bootStatusResponder?.onProfileRequest(address, request)
        return true
    }

    /**
     * Missing-chunk repair request
     * ([ProfileAvatarChunkRequestPacket]): the peer's avatar
     * reassembly is incomplete and it named the missing
     * chunks — re-send only those through the profile
     * sender (ENCRYPTED + hash gates live there). Blocked
     * senders are dropped like every other handshake packet.
     */
    suspend fun handleProfileAvatarChunkRequest(
        address: String,
        request: ProfileAvatarChunkRequestPacket.Decoded,
        subId: Int?,
    ): Boolean {
        if (isBlocked(address)) return false
        optionalStores.profileSender?.resendMissingChunksAsync(address, subId, request)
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
    suspend fun handleGroupName(
        address: String,
        packet: GroupNamePacket.Decoded,
    ): Boolean {
        if (isBlocked(address)) return false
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

    /** One 1:1 last-viewed frame: delegate to the receiver built below. */
    suspend fun handleLastViewed(address: String, viewedAtMs: Long): Boolean =
        lastViewedReceiver().handleLastViewed(address, viewedAtMs)

    /**
     * Round 74 — one profile packet (type `0x0F`): the sender's
     * display name, write time, and avatar hash. The record is
     * applied last-writer-wins to the peer profile store (see
     * [PeerProfileStore.applyIfNewer]) — a delayed older packet
     * never rewinds a newer profile. A no-avatar profile that
     * wins deletes the previous thumbnail (the store does
     * that); an avatar profile's thumbnail arrives separately
     * as chunks (see [handleProfileAvatarChunk]) and is stored
     * only when its hash matches this packet's hash. No
     * conversation is needed: the profile is kept by address,
     * so a thread that appears later already shows the pushed
     * name. Best-effort throughout: a null store (a
     * hand-constructed handler in a test) drops the packet the
     * same way. Blocked senders are dropped like every other
     * signal branch. Returns `true` — the packet was ours —
     * even when dropped.
     */
    suspend fun handleProfile(
        address: String,
        packet: ProfilePacket.Decoded,
        subId: Int? = null,
    ): Boolean {
        if (isBlocked(address)) return false
        // Absence is not a clear (Kristin 2026-12-18): an
        // empty packet without the deliberate-clear flag came
        // from a sender whose profile was lost/unreadable (or
        // an older build minting now-stamped empties). It must
        // never win last-writer-wins, clear the held profile,
        // or draw an ack — acking each one spent a Profile
        // segment per establishment. Ignored entirely; the
        // sender re-saving a name/avatar heals the held copy.
        if (packet.displayName == null && packet.avatarHashHex == null &&
            !packet.deliberateClear
        ) {
            recorder.recordEvent(
                "avatar-profile-received",
                "Profile received; ignored empty packet without " +
                    "deliberate-clear flag; no apply, no ack.",
            )
            return true
        }
        val store = optionalStores.peerProfileStore ?: return true
        val sender = address.canonicalPhone()
        // Serialized with chunk completion: profile and
        // chunks race on a multi-thread dispatcher, and the
        // orphan buffer lost thumbnails to that race.
        var packetWon = false
        profileMutex.withLock {
            val won = runCatching {
                store.applyIfNewer(
                    sender,
                    packet.displayName,
                    packet.updatedAtMs,
                    packet.avatarHashHex,
                )
            }.getOrDefault(false)
            packetWon = won
            // PII-free diagnostic: whether the packet won
            // last-writer-wins and whether it carried an
            // avatar (a winning no-avatar packet is the
            // stale-avatar clear) — never address/name/hash.
            Timber.i(
                "E2E: profile received won=%s avatar=%s name=%s",
                won,
                packet.avatarHashHex != null,
                packet.displayName != null,
            )
            // Chunks can complete before this packet lands
            // (data SMS order is not guaranteed): a buffered
            // thumbnail matching this profile is stored now.
            // Only when this packet actually won (or is the
            // stored record): a stale packet must never
            // overwrite a newer avatar, and an expired
            // buffer entry is dropped, not applied.
            // Only the packet this thumbnail belongs to (or
            // expiry) removes it: an older delayed packet must
            // not evict a newer buffered thumbnail.
            val pending = pendingAvatars.takeMatching(
                sender,
                packet.updatedAtMs,
                packet.avatarHashHex,
                System.currentTimeMillis(),
            )
            if (won && pending != null) {
                runCatching { store.saveAvatar(sender, pending.bytes) }
            }
        }
        // Ack when this profile is fully held: the record is
        // the stored one and (no avatar, or the thumbnail file
        // is present and hash-verified). The sender retries
        // until this lands, so acking early would strand a
        // missing thumbnail; acking never is the old bug.
        val held = runCatching { store.flow.first()[sender] }.getOrNull()
        val complete = held != null &&
            held.updatedAtMs == packet.updatedAtMs &&
            held.avatarHashHex == packet.avatarHashHex &&
            (
                packet.avatarHashHex == null ||
                    store.avatarFile(sender, packet.avatarHashHex) != null
                )
        if (complete) {
            optionalStores.profileSender?.sendProfileAck(
                address,
                subId,
                packet.updatedAtMs,
                packet.avatarHashHex,
            )
        }
        // Missing-chunk repair: the sender repeats this
        // packet after its chunk burst, so a profile packet
        // landing while a matching reassembly is incomplete
        // and no thumbnail file is stored means chunks were
        // dropped — ask for exactly the missing indices.
        // The scheduler also arms one bounded delayed retry:
        // this repeat packet can land before repair chunks,
        // and spacing refusal alone used to strand the avatar
        // until the sender's five-minute ack retry.
        val hash = packet.avatarHashHex
        var missingCount = -1
        var repairAsked = false
        if (hash != null && store.avatarFile(sender, hash) == null) {
            val missing = avatarReassembler.missingIndices(sender, packet.updatedAtMs)
            if (missing != null) {
                missingCount = missing.second.size
                repairAsked = chunkRepairScheduler.observe(
                    key = "$sender|$hash|${packet.updatedAtMs}",
                    attempt = AvatarChunkRepairScheduler.Attempt(
                        missing = {
                            avatarReassembler.missingIndices(sender, packet.updatedAtMs)
                        },
                        isComplete = {
                            store.avatarFile(sender, hash) != null
                        },
                        send = { currentMissing ->
                            optionalStores.profileSender?.sendAvatarChunkRequest(
                                address = address,
                                subId = subId,
                                updatedAtMs = packet.updatedAtMs,
                                avatarHashHex = hash,
                                chunkCount = currentMissing.first,
                                missingIndices = currentMissing.second,
                            ) == true
                        },
                    ),
                )
            }
        } else if (hash != null) {
            chunkRepairScheduler.cancel("$sender|$hash|${packet.updatedAtMs}")
        }
        // Stranded-thumbnail self-heal: the packet is held
        // (or lost last-writer-wins to a future-stamped
        // record) but no thumbnail file and NO reassembly in
        // flight — every chunk was dropped, or completed
        // before the packet and expired from the pending
        // buffer. The missing-chunk ask above cannot fire
        // (nothing to name), so the old avatar showed forever
        // (2026-12-09). Ask for the profile in full instead:
        // the sender re-stamps past our record if needed and
        // forces the chunks past its burst dedupe.
        // Throttled per peer; the sender's ack-retry packets
        // re-trigger this until it lands.
        val stranded = hash != null && !complete && missingCount < 0 &&
            store.avatarFile(sender, hash) == null
        val heldDiffers = held != null &&
            (
                held.updatedAtMs != packet.updatedAtMs ||
                    held.avatarHashHex != packet.avatarHashHex
                )
        val lostLww = !packetWon && heldDiffers
        if ((stranded || lostLww) && profileHealDue(sender)) {
            optionalStores.profileSender?.sendProfileRequest(
                address = address,
                subId = subId,
                knownUpdatedAtMs = held?.updatedAtMs ?: packet.updatedAtMs,
                knownAvatarHashHex = held?.avatarHashHex,
                hasAvatarFile = held?.avatarHashHex?.let {
                    store.avatarFile(sender, it) != null
                } ?: false,
            )
        }
        // PII-free avatar diagnostic (exportable error log):
        // separates "name packet landed, chunks missing" from
        // "profile lost last-writer-wins" from "complete, acked".
        // Counts/states only — no address, name, hash, or bytes.
        recorder.recordEvent(
            "avatar-profile-received",
            "Profile received; won=$packetWon; avatar=${hash != null}; " +
                "complete=$complete; missingChunks=$missingCount; " +
                "repairAsked=$repairAsked.",
        )
        return true
    }

    /**
     * Round 74 — one avatar-thumbnail chunk (type `0x10`).
     * The chunk joins the sender's in-flight reassembly (see
     * [ProfileAvatarReassembler]); when the last missing chunk
     * arrives, the reassembled bytes are validated (magic
     * bytes + size cap) and their hash is compared against
     * the stored profile record — a thumbnail whose hash does
     * not match the profile packet is dropped (it belongs to
     * a superseded profile, or is corrupt), never stored.
     * A validated, matching thumbnail is stored as the peer's
     * avatar file. Blocked senders are dropped like every
     * other signal branch. Returns `true` — the packet was
     * ours — even when dropped or incomplete.
     */
    suspend fun handleProfileAvatarChunk(
        address: String,
        chunk: ProfileAvatarChunkPacket.Decoded,
        now: Long,
    ): Boolean {
        if (isBlocked(address)) return false
        storeAvatarChunk(address, chunk, now)
        return true
    }

    /**
     * One plain-SMS repair sub-chunk part
     * ([ProfileAvatarSubChunkPacket]): parts reassemble into a
     * whole chunk, which then takes the exact data-SMS chunk
     * path above. Blocked senders dropped like every branch.
     */
    suspend fun handleProfileAvatarSubChunk(
        address: String,
        part: ProfileAvatarSubChunkPacket.Decoded,
        now: Long,
    ): Boolean {
        if (isBlocked(address)) return false
        val chunk = subChunkReassembler.addPart(
            address.canonicalPhone(),
            part,
            now,
        ) ?: return true
        storeAvatarChunk(address, chunk, now)
        return true
    }

    /** Validates and stores one reassembled thumbnail; drops it silently when stale or invalid. */
    private suspend fun storeAvatarChunk(
        address: String,
        chunk: ProfileAvatarChunkPacket.Decoded,
        now: Long,
    ) {
        val store = optionalStores.peerProfileStore ?: return
        val sender = address.canonicalPhone()
        val reassembled = runCatching {
            avatarReassembler.addChunk(sender, chunk, now)
        }.getOrNull() ?: return
        if (!ProfileAvatarCodec.isValidImageBytes(reassembled) ||
            reassembled.size > DataStorePeerProfileStore.MAX_AVATAR_BYTES
        ) {
            recorder.recordEvent(
                "avatar-chunks-complete",
                "Avatar chunks complete; stored=false; reason=invalid-image; " +
                    "bytes=${reassembled.size}.",
            )
            return
        }
        val hash = ProfileAvatarCodec.avatarHashHex(reassembled)
        // The thumbnail belongs to the profile whose write time
        // it carries: a hash that matches no stored record (or
        // a record with a different timestamp) is stale — the
        // profile packet for it never arrived, or a newer
        // profile already won. Never store an orphan thumbnail.
        profileMutex.withLock {
            // Re-read under the lock: a newer profile (or a
            // no-avatar delete) may have landed while the
            // chunks reassembled.
            val current = runCatching { store.flow.first()[sender] }.getOrNull()
            if (current == null || current.updatedAtMs != chunk.updatedAtMs ||
                current.avatarHashHex != hash
            ) {
                // The profile packet may simply not have
                // landed yet — buffer briefly (see
                // [handleProfile]), unless this thumbnail is
                // already superseded by the stored record or
                // by a newer buffered one: a late-finishing
                // old burst must never evict the new face.
                recorder.recordEvent(
                    "avatar-chunks-complete",
                    "Avatar chunks complete; stored=false; reason=awaiting-profile; " +
                        "bytes=${reassembled.size}.",
                )
                pendingAvatars.offer(
                    sender,
                    ProfilePendingAvatarBuffer.Entry(
                        chunk.updatedAtMs,
                        hash,
                        reassembled,
                        now,
                    ),
                    storedUpdatedAtMs = current?.updatedAtMs,
                    nowMs = now,
                )
                return
            }
            val saved = runCatching { store.saveAvatar(sender, reassembled) }
                .getOrNull()
            recorder.recordEvent(
                "avatar-chunks-complete",
                "Avatar chunks complete; stored=${saved != null}; bytes=${reassembled.size}.",
            )
            if (saved != null) {
                chunkRepairScheduler.cancel("$sender|$hash|${chunk.updatedAtMs}")
                optionalStores.profileSender?.sendProfileAck(
                    address,
                    null,
                    chunk.updatedAtMs,
                    hash,
                )
            }
        }
    }

    /**
     * One avatar-MMS part (whole thumbnail, intercepted by
     * the MMS receiver before any bubble/notification):
     * validate bytes against the filename hash, then store
     * when the held profile record matches stamp+hash —
     * acking like a completed chunk burst — or buffer in
     * the pending-avatar buffer when the profile packet has
     * not landed yet. A superseded stamp never overwrites
     * the newer face; the previous avatar stays displayed
     * until this store lands (keep-old-until-complete).
     * Blocked senders dropped. Always true: the part was
     * ours, even when invalid/stale.
     */
    suspend fun handleProfileAvatarMms(
        address: String,
        updatedAtMs: Long,
        avatarHashHex: String,
        bytes: ByteArray,
        subId: Int? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (isBlocked(address)) return true
        val valid = ProfileAvatarCodec.isValidImageBytes(bytes) &&
            bytes.size <= DataStorePeerProfileStore.MAX_AVATAR_BYTES &&
            ProfileAvatarCodec.avatarHashHex(bytes) == avatarHashHex
        if (!valid) {
            recorder.recordEvent(
                "avatar-mms-received",
                "Avatar MMS received; stored=false; reason=invalid; bytes=${bytes.size}.",
            )
            return true
        }
        val store = optionalStores.peerProfileStore ?: return true
        val sender = address.canonicalPhone()
        profileMutex.withLock {
            val current = runCatching { store.flow.first()[sender] }.getOrNull()
            if (current == null || current.updatedAtMs != updatedAtMs ||
                current.avatarHashHex != avatarHashHex
            ) {
                recorder.recordEvent(
                    "avatar-mms-received",
                    "Avatar MMS received; stored=false; reason=awaiting-profile; " +
                        "bytes=${bytes.size}.",
                )
                pendingAvatars.offer(
                    sender,
                    ProfilePendingAvatarBuffer.Entry(updatedAtMs, avatarHashHex, bytes, now),
                    storedUpdatedAtMs = current?.updatedAtMs,
                    nowMs = now,
                )
            } else {
                val saved = runCatching { store.saveAvatar(sender, bytes) }.getOrNull()
                recorder.recordEvent(
                    "avatar-mms-received",
                    "Avatar MMS received; stored=${saved != null}; bytes=${bytes.size}.",
                )
                if (saved != null) {
                    chunkRepairScheduler.cancel("$sender|$avatarHashHex|$updatedAtMs")
                    optionalStores.profileSender?.sendProfileAck(
                        address,
                        subId,
                        updatedAtMs,
                        avatarHashHex,
                    )
                }
            }
        }
        return true
    }

    /** Profile ack from [address]: clears the sender-side retry. */
    fun handleProfileAck(address: String, ack: ProfileAckPacket.Decoded): Boolean {
        optionalStores.profileSender?.onProfileAck(address, ack)
        return true
    }

    /** Completed thumbnails awaiting their profile packet (see its ordering rules). */
    private val pendingAvatars = ProfilePendingAvatarBuffer()

    /** Serializes profile packets against chunk completion. */
    private val profileMutex = Mutex()

    /** The chunk reassembler for in-flight avatar thumbnails (one instance per handler). */
    private val avatarReassembler = ProfileAvatarReassembler()

    /** Plain-SMS repair parts back into whole chunks. */
    private val subChunkReassembler = ProfileAvatarSubChunkReassembler()

    /** Bounded delayed missing-chunk repair retries. */
    private val chunkRepairScheduler = AvatarChunkRepairScheduler(recorder)

    /** Last stranded-profile heal request per canonical peer (throttle). */
    private val profileHealAtMs = mutableMapOf<String, Long>()

    private companion object {
        /** Minimum spacing between stranded-profile heal requests to one peer. */
        const val PROFILE_HEAL_MIN_INTERVAL_MS: Long = 5 * 60 * 1000L

        /** Carrier timestamps truncate to whole seconds; see [resolveReceiptCutoff]. */
        const val LEGACY_RECEIPT_TOLERANCE_MS: Long = 999L
    }

    /** True (and stamps the throttle) when a heal request may go to [sender]. */
    private fun profileHealDue(sender: String): Boolean {
        val now = System.currentTimeMillis()
        return synchronized(profileHealAtMs) {
            val last = profileHealAtMs[sender] ?: 0L
            if (now - last < PROFILE_HEAL_MIN_INTERVAL_MS) {
                false
            } else {
                profileHealAtMs[sender] = now
                true
            }
        }
    }

    /** One group last-viewed frame: delegate to the receiver built below. */
    suspend fun handleGroupLastViewed(
        address: String,
        groupIdHex: String,
        viewedAtMs: Long,
    ): Boolean =
        lastViewedReceiver().handleGroupLastViewed(address, groupIdHex, viewedAtMs)

    /** The blocked-sender drop, shared by every signal branch (see [LastViewedReceiver]). */
    private suspend fun isBlocked(address: String): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                "e2e-blocked-sender",
                "Handshake packet dropped: sender $address is blocked.",
            )
            return true
        }
        return false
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
        signal: PresenceSignal,
        now: Long,
    ) {
        val sink = peerActivity.presenceSyncSink ?: return
        runCatching { sink.forwardPresence(conversationId, senderAddress, signal, now) }
    }

    /**
     * A presence state packet's read claim, applied like a
     * read receipt: outgoing messages up to the resolved
     * watermark/UUID are marked read, the per-member group
     * store records who read, and a claim covering a
     * post-notice message is carrier-recovery proof. No claim
     * (readUpTo 0 — read receipts off, boot answer, legacy
     * packet) marks nothing.
     */
    private suspend fun markReadFromPresence(
        conversationId: Long,
        signal: PresenceSignal,
        now: Long,
        groupSender: String?,
    ) {
        if (signal.readUpToMs <= 0L) return
        if (groupSender != null) {
            optionalStores.groupReadStore?.let { store ->
                runCatching { store.record(conversationId, groupSender, signal.readUpToMs) }
            }
        }
        val cutoffMs = resolveReceiptCutoff(
            conversationId,
            signal.readUpToMs,
            signal.e2eMessageId,
        )
        runCatching {
            messageDao.markOutgoingReadUpTo(conversationId, cutoffMs, now)
        }
        runCatching {
            optionalStores.carrierRecovery
                ?.check(deliveredMessageAt = signal.readUpToMs)
        }
    }

    /**
     * Round 73 — the last-viewed receiver (see [LastViewedReceiver]):
     * built from this handler's own dependencies, so no
     * constructor change — the hand-constructed handlers in
     * tests keep compiling untouched.
     */
    private fun lastViewedReceiver(): LastViewedReceiver =
        LastViewedReceiver(blockedRepo, peerActivity, groupSessions, recorder)
}
