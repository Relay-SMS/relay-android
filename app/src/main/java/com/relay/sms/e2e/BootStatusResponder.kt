/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.LastViewedStore
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 70 — boot status check (Relay-to-Relay, data SMS): the
 * answer side. When a peer's phone boots, it asks "what did I
 * miss while I was off?" ([BootStatusRequestPacket]); this phone
 * answers with its current status, reusing the existing response
 * packets — no new response packet types:
 *
 * - Presence: a STOP ([PresencePacket.encode] with
 *   `viewing = false`) via [PresenceSender]. The requester's
 *   [PresenceManager] does NOT stamp last-seen from a boot
 *   answer STOP (round 73 — see [PresenceManager.isBootAnswer]):
 *   the STOP only clears "Active now", because this phone was
 *   not viewing — stamping the arrival time would overwrite
 *   the peer's real last-seen with the time of the answer.
 *   STOP (never VIEWING): this handler has no access to whether
 *   our user is viewing the thread right now — the viewing
 *   state lives in the thread ViewModel — so the honest answer
 *   is "reachable now, not viewing". The real last-seen rides
 *   the last-viewed frame below.
 * - Last viewed: a 0x0D frame ([LastViewedPacket]) via
 *   [LastViewedSender], right after the STOP, carrying the
 *   persisted last time our user viewed this thread
 *   ([LastViewedStore]) — the requester records the REPORTED
 *   time as last-seen, never the arrival time. A thread our
 *   user never viewed sends no frame: there is nothing to
 *   report, and the requester's "don't stamp" protection
 *   keeps the existing last-seen. Same presence gate as the
 *   STOP (the frame IS presence information).
 * - Read state: a fresh 0x07 receipt ([ReadReceiptSender]) whose
 *   "read up to" is the newest INCOMING message in the 1:1
 *   thread that has actually been marked read
 *   ([MessageDao.newestReadIncomingDate]). Deliberately NOT
 *   `max(now, newest incoming)`, the thread ViewModel's formula:
 *   that formula is valid there because the receipt goes out at
 *   mark-read time, when the user IS looking — here the user may
 *   never have opened the thread, so `now` would mark messages
 *   read that were never seen. The read flag is the truth; when
 *   nothing has been read yet, no receipt goes out at all.
 *
 * Toggle gating (both sides): a signal is reported only when the
 * request asked for it AND this phone's matching toggle is on —
 * presence needs
 * [com.relay.sms.domain.settings.EncryptionSettings.presenceIndicators],
 * read state needs
 * [com.relay.sms.domain.settings.EncryptionSettings.readReceipts].
 * Receiving the responses on the requester's side follows the
 * existing rules unchanged (presence receive is never gated —
 * round 72, sending-only; receipt receive is deliberately not
 * gated, like every other receipt — see [E2eHandshakeHandler]).
 *
 * The answer only goes to an encrypted 1:1 peer with a 1:1
 * conversation here: the requester only sends to such peers, and
 * this is the defence in depth (a request from a peer whose
 * session lapsed, or whose thread was deleted since, earns
 * silence, not a signal to a stranger). Blocked senders are
 * dropped by the caller ([E2eHandshakeHandler]), like every
 * other handshake packet.
 *
 * Round 71 — groups ([onGroupStatusRequest]): the same answer
 * for a group request ([GroupBootStatusRequestPacket]). The
 * group must resolve to a conversation here AND be fully
 * encrypted ([GroupEncryptionState.Encrypted]) AND the
 * requester must be one of its members — a request about a
 * group the requester is not in earns silence, not the group's
 * read state (a Relay peer who is not a member must not learn
 * how far the group has read). The responses reuse the
 * existing packets too, with one deliberate asymmetry:
 * - Read state: a fresh 0x08 GROUP receipt
 *   ([ReadReceiptSender.sendGroupReadReceipt]) for the group,
 *   with the same "newest READ incoming date" rule as 1:1 —
 *   now over the GROUP conversation — fanned out to every
 *   member, so each member's requester-side handler stamps
 *   the read state (and the per-member store) for the group.
 *   The receipt goes to every member, not just the requester:
 *   the group frame carries no single destination, and every
 *   member learning the read state is exactly what the live
 *   group receipt does.
 * - Presence: a 1:1 STOP to the requester ([PresenceSender]),
 *   the same packet as the 1:1 answer — it clears "Active now"
 *   on the requester's 1:1 thread for this member when one
 *   exists (and stamps nothing — round 73), and is dropped
 *   silently for a group-only member, exactly like a 1:1 STOP
 *   from a peer with no thread. Round
 *   72 — AND a group STOP ([PresenceSender.sendGroupPresence],
 *   the 0x0C frame) to every member: the requester's GROUP
 *   thread shows this member as last-seen there too. Same
 *   "reachable now, not viewing" honesty as the 1:1 STOP — a
 *   boot answer never claims viewing.
 *   Round 73 — AND a group last-viewed frame
 *   ([GroupLastViewedPacket], the 0x0E frame) to every member,
 *   carrying the persisted last time our user viewed the group
 *   thread — the same reported-time rule as the 1:1 frame, per
 *   member. The 1:1 STOP above still goes out too (it stamps
 *   nothing, but it clears "Active now" on the 1:1 thread).
 *
 * Best-effort: a failed send is swallowed — the requester asked
 * once and will ask again on its next boot, so there is nothing
 * to retry here. [onStatusRequest] and [onGroupStatusRequest]
 * never throw; each returns `true` when at least one response
 * packet was accepted by the radio, `false` otherwise (no
 * thread, no session, both signals suppressed, nothing read
 * yet, or every send refused).
 */
@Singleton
class BootStatusResponder @Inject constructor(
    private val presenceSender: PresenceSender,
    private val readReceiptSender: ReadReceiptSender,
    private val conversationRepo: ConversationRepository,
    private val peers: E2ePeerRepository,
    private val messageDao: MessageDao,
    private val settings: AppSettingsSource,
    // Round 71 — the group answer: resolving a group id to its
    // conversation, and the encryption state that gates the answer.
    private val groupSessions: E2eGroupSessionManager,
    private val groupStateProvider: E2eGroupStateProvider,
    // Round 73 — the boot-ping fix: the persisted "last viewed
    // this thread" timestamps ([lastViewedStore]) and the
    // sender for the 0x0D / 0x0E frames ([lastViewedSender]).
    private val lastViewedStore: LastViewedStore,
    private val lastViewedSender: LastViewedSender,
    // Round 74 — the profile answer. Nullable with null
    // defaults so the existing responder tests — which
    // construct the responder by hand — keep compiling
    // untouched; Hilt always provides the real sender and
    // repository. The profile goes out ONLY when asked for:
    // the boot answer carries it solely when the request sets
    // [BootStatusRequestPacket.FLAG_PROFILE] (the explicit
    // thread-open self-heal), and [onProfileRequest] answers
    // only on a stamp/hash mismatch or a missing thumbnail
    // file. A name/avatar travels when it changes or when
    // requested — never on every boot (2026-12-08: boot
    // answers re-sent the profile to every peer, feeding the
    // carrier message-blocking flood).
    private val profileSender: ProfileSender? = null,
    private val ownProfileRepository: com.relay.sms.profile.OwnProfileRepository? = null,
    // Persisted automatic-signal clocks (2026-12-17 unlock
    // +8): responder-side caps. The requester throttles its
    // asks, but its clock was in memory, so a peer restart
    // could re-ask and draw a full answer (STOP + last
    // viewed + receipt, group fan-out) every time. One
    // answer per requester per interval, persisted.
    // Nullable for hand-built tests (in-memory clock).
    signalClock: AutomaticSignalClock? = null,
) {

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    /**
     * Answers one status request from [address]: a STOP presence
     * packet and/or a fresh read receipt, per the request's flags
     * and this phone's toggles (see the class KDoc). Returns
     * `true` when at least one response packet was accepted by
     * the radio. Never throws.
     */
    suspend fun onStatusRequest(
        address: String,
        request: BootStatusRequestPacket.Decoded,
    ): Boolean = runCatching { answer(address, request) }.getOrDefault(false)

    /**
     * Answers one GROUP status request from [address]: a STOP
     * presence packet to the requester and/or a fresh group read
     * receipt for the group, per the request's flags and this
     * phone's toggles (see the class KDoc). Returns `true` when
     * at least one response packet was accepted by the radio.
     * Never throws.
     */
    suspend fun onGroupStatusRequest(
        address: String,
        request: GroupBootStatusRequestPacket.Decoded,
    ): Boolean = runCatching { answerGroup(address, request) }.getOrDefault(false)

    /**
     * Answers one profile refresh request from [address]
     * ([ProfileRequestPacket], sent on thread open): our
     * current profile goes back in full — packet plus avatar
     * chunks — when it differs from what the requester
     * holds, or when the requester lacks the thumbnail file.
     * When stamp and hash match and the file is held, NOTHING
     * goes back: the requester already has the current
     * name/avatar, and a re-confirm packet per thread open is
     * exactly the automatic traffic that fed carrier
     * message blocking (2026-12-08). ENCRYPTED peers only,
     * like every profile send; no 1:1 thread is required, so
     * a group-only member refreshes too. Never throws.
     */
    suspend fun onProfileRequest(
        address: String,
        request: ProfileRequestPacket.Decoded,
    ): Boolean = runCatching {
        if (peers.state(address) != E2ePeerState.ENCRYPTED) return@runCatching false
        val sender = profileSender ?: return@runCatching false
        val repository = ownProfileRepository ?: return@runCatching false
        val current = repository.snapshot()
        // Last-writer-wins deadlock repair: the requester
        // holds a record stamped at/after ours whose content
        // differs (or simply stamped after ours) — every
        // resend at our stamp would be rejected forever and
        // the OLD avatar would keep showing there. Re-stamp
        // our profile past theirs, persist it, and send in
        // full so the resend actually lands.
        val target = restampTarget(
            nowMs = System.currentTimeMillis(),
            oursMs = current.updatedAtMs,
            knownMs = request.knownUpdatedAtMs,
            ourHashHex = current.avatarHashHex,
            knownHashHex = request.knownAvatarHashHex,
        )
        val snapshot = if (target != null) {
            repository.restamp(current, target)
        } else {
            current
        }
        val unchanged = target == null &&
            snapshot.updatedAtMs == request.knownUpdatedAtMs &&
            snapshot.avatarHashHex == request.knownAvatarHashHex
        val chunksNeeded = !unchanged ||
            (snapshot.avatarHashHex != null && !request.hasAvatarFile)
        // Match + file held: silence (see the KDoc above).
        if (unchanged && !chunksNeeded) return@runCatching false
        // Responder cap (2026-12-17): at most one profile
        // answer per requester per interval, persisted — a
        // requester whose throttle reset on restart must not
        // draw packet + avatar chunks on every unlock.
        // Claimed only when an answer will actually go out:
        // an unchanged-match ask above earns silence and
        // must not burn the cap a real mismatch needs.
        if (!clock.tryAcquire(
                "profile-answer:${address.canonicalPhone()}",
                System.currentTimeMillis(),
                PROFILE_ANSWER_INTERVAL_MS,
            )
        ) {
            return@runCatching false
        }
        val subId = (settings.hydratedOrNull() ?: AppSettings()).sending.defaultSubId
        // Async: a paced chunk burst must not hold the
        // data-SMS receiver's goAsync broadcast open. Force
        // the chunks past the 6-hour burst dedupe when the
        // requester lacks the thumbnail file: a wholly lost
        // burst (every chunk dropped, no reassembly started)
        // otherwise earned packet-only answers for hours and
        // the avatar never landed. The requester's own
        // 5-minute request throttle bounds this.
        sender.sendProfileAsync(
            address,
            subId,
            snapshot,
            includeChunks = chunksNeeded,
            forceChunks = chunksNeeded && !request.hasAvatarFile,
        )
        true
    }.getOrDefault(false)

    /**
     * The answer pass: session + thread checks, then one
     * response packet per requested-and-enabled signal. A signal
     * whose send the radio refuses still leaves the other one
     * to go out — the two signals are independent.
     */
    private suspend fun answer(address: String, request: BootStatusRequestPacket.Decoded): Boolean {
        if (peers.state(address) != E2ePeerState.ENCRYPTED) return false
        val conversationId = runCatching {
            conversationRepo.findOneToOneConversationId(address)
        }.getOrNull() ?: return false
        val current = settings.hydratedOrNull() ?: AppSettings()
        // Nothing requested-and-enabled: silence, and no cap
        // burned on an answer that sends nothing.
        val presenceWanted = request.presenceRequested &&
            current.encryption.presenceIndicators
        val readWanted = request.readRequested && current.encryption.readReceipts
        val profileWanted = request.profileRequested && profileSender != null &&
            ownProfileRepository != null
        val willAnswer = presenceWanted || readWanted || profileWanted
        // Responder cap (2026-12-17): one boot answer per
        // requester per interval, persisted. A profile-flag
        // request (thread-open self-heal) has its own key so
        // a recent plain boot answer cannot starve it.
        val capKey = if (request.profileRequested) {
            "boot-profile-answer:${address.canonicalPhone()}"
        } else {
            "boot-answer:${address.canonicalPhone()}"
        }
        val capClaimed = willAnswer && clock.tryAcquire(
            capKey,
            System.currentTimeMillis(),
            BOOT_ANSWER_INTERVAL_MS,
        )
        if (!capClaimed) {
            return false
        }
        val subId = current.sending.defaultSubId
        var answered = false
        if (request.presenceRequested && current.encryption.presenceIndicators) {
            // Viewing live on phone/linked device (2026-12-18):
            // the peer already holds Active — a STOP + last-viewed
            // answer would spend 2 segments saying the opposite.
            val viewingHeld = runCatching {
                presenceSender.isPeerViewingHeld(address)
            }.getOrDefault(false)
            val sent = !viewingHeld && runCatching {
                presenceSender.sendBootAnswerStop(address, subId)
            }.getOrDefault(false)
            if (sent || viewingHeld) answered = true
            // Round 73 — the last-viewed frame, right after the
            // STOP: the persisted last time our user viewed this
            // thread, so the requester records the REPORTED time
            // as last-seen instead of stamping the arrival time.
            // A thread never viewed sends no frame (a failed
            // store read reads the same way — nothing to report).
            val viewedAtMs = if (viewingHeld) {
                null
            } else {
                runCatching {
                    lastViewedStore.snapshot()[conversationId]
                }.getOrNull()
            }
            if (viewedAtMs != null) {
                val frameSent = runCatching {
                    lastViewedSender.sendLastViewed(address, subId, viewedAtMs)
                }.getOrDefault(false)
                if (frameSent) answered = true
            }
        }
        if (request.readRequested && current.encryption.readReceipts) {
            val readUpTo = runCatching {
                messageDao.newestReadIncomingDate(conversationId)
            }.getOrDefault(0L)
            if (readUpTo > 0L) {
                val messageId = runCatching {
                    messageDao.newestReadableIncomingUpTo(conversationId, readUpTo)
                        ?.e2eMessageId
                }.getOrNull()
                val sent = runCatching {
                    readReceiptSender.sendReadReceipt(
                        address,
                        subId,
                        readUpTo,
                        force = true,
                        e2eMessageId = messageId,
                    )
                }.getOrDefault(false)
                if (sent) answered = true
            }
        }
        // Our profile ONLY when the request asked for it
        // (FLAG_PROFILE — the explicit thread-open self-heal
        // with no stored record). A plain boot ping earns
        // presence/read state, never a profile packet: the
        // name/avatar already travelled when it changed, and
        // a mismatch is repaired by the profile request.
        // Best-effort — a refused profile send never fails
        // the rest of the answer.
        val profileSent = if (!request.profileRequested) {
            false
        } else {
            runCatching {
                val sender = profileSender
                val repository = ownProfileRepository
                if (sender != null && repository != null) {
                    sender.sendProfileAsync(
                        address,
                        subId,
                        repository.snapshot(),
                        includeChunks = false,
                    )
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
        }
        if (profileSent) answered = true
        return answered
    }

    /**
     * The group answer pass: resolve the group ([groupTarget]),
     * then one response packet per requested-and-enabled signal
     * — the same two-signal shape as [answer], with the group
     * receipt in place of the 1:1 receipt. A signal whose send
     * the radio refuses still leaves the other one to go out.
     */
    private suspend fun answerGroup(
        address: String,
        request: GroupBootStatusRequestPacket.Decoded,
    ): Boolean {
        val target = groupTarget(address, request.groupIdHex) ?: return false
        val current = settings.hydratedOrNull() ?: AppSettings()
        val presenceWanted = request.presenceRequested &&
            current.encryption.presenceIndicators
        val readWanted = request.readRequested && current.encryption.readReceipts
        val willAnswer = presenceWanted || readWanted
        if (!willAnswer) return false
        // Responder cap (2026-12-17): the group answer fans
        // out to every member, so it is capped hardest — one
        // per (requester, group) per interval, persisted.
        // Claimed only when an answer will actually go out.
        val groupCapClaimed = clock.tryAcquire(
            "boot-group-answer:${address.canonicalPhone()}:${request.groupIdHex}",
            System.currentTimeMillis(),
            BOOT_ANSWER_INTERVAL_MS,
        )
        if (!groupCapClaimed) {
            return false
        }
        val subId = current.sending.defaultSubId
        var answered = false
        if (request.presenceRequested && current.encryption.presenceIndicators) {
            val viewingHeld = runCatching {
                presenceSender.isPeerViewingHeld(address)
            }.getOrDefault(false)
            val sent = !viewingHeld && runCatching {
                presenceSender.sendBootAnswerStop(address, subId)
            }.getOrDefault(false)
            if (sent || viewingHeld) answered = true
            // Round 72 — the group half: a group STOP to every
            // member, so the requester's group thread shows this
            // member as last-seen there too (the 1:1 STOP above
            // only stamps the 1:1 thread). Best-effort like the
            // 1:1 send: a refused group send still leaves the
            // other signals to go out.
            val groupViewingHeld = runCatching {
                presenceSender.isGroupViewingHeld(request.groupIdHex, target.members)
            }.getOrDefault(false)
            val groupSent = !groupViewingHeld && runCatching {
                presenceSender.sendGroupBootAnswerStop(target.members, subId)
            }.getOrDefault(false)
            if (groupSent || groupViewingHeld) answered = true
            // Round 73 — the group last-viewed frame, right after
            // the group STOP: the persisted last time our user
            // viewed this group thread, fanned out to every
            // member like the group STOP. A group never viewed
            // sends no frame (a failed store read reads the
            // same way — nothing to report).
            val viewedAtMs = if (groupViewingHeld) {
                null
            } else {
                runCatching {
                    lastViewedStore.snapshot()[target.conversationId]
                }.getOrNull()
            }
            if (viewedAtMs != null) {
                val frameSent = runCatching {
                    lastViewedSender.sendGroupLastViewed(
                        target.members,
                        subId,
                        request.groupIdHex,
                        viewedAtMs,
                    )
                }.getOrDefault(false)
                if (frameSent) answered = true
            }
        }
        if (request.readRequested && current.encryption.readReceipts) {
            val readUpTo = runCatching {
                messageDao.newestReadIncomingDate(target.conversationId)
            }.getOrDefault(0L)
            if (readUpTo > 0L) {
                val messageId = runCatching {
                    messageDao.newestReadableIncomingUpTo(target.conversationId, readUpTo)
                        ?.e2eMessageId
                }.getOrNull()
                val sent = runCatching {
                    readReceiptSender.sendGroupReadReceipt(
                        target.members,
                        subId,
                        readUpTo,
                        force = true,
                        e2eMessageId = messageId,
                    )
                }.getOrDefault(false)
                if (sent) answered = true
            }
        }
        // No profile on a group boot answer: a name/avatar
        // travels when it changes (the edit fan-out covers
        // group members) or when explicitly requested (the
        // thread-open profile request), never per boot.
        return answered
    }

    /**
     * The group a status request asks about: the requester must
     * hold a live session, the group id must resolve to a
     * conversation here, the requester must be one of its
     * members, and the group must be fully encrypted — anything
     * else earns silence (see the class KDoc). Null when any
     * check fails; a lookup that throws reads as a failed check.
     */
    private suspend fun groupTarget(address: String, groupIdHex: String): GroupTarget? {
        if (peers.state(address) != E2ePeerState.ENCRYPTED) return null
        val conversationId = runCatching {
            groupSessions.conversationIdForGroup(groupIdHex, members = null)
        }.getOrNull() ?: return null
        val conversation = runCatching {
            conversationRepo.findById(conversationId)
        }.getOrNull() ?: return null
        val members = conversation.addresses.map { it.raw }
        val requesterIsMember = address.canonicalPhone() in members.map { it.canonicalPhone() }
        val encrypted = runCatching {
            groupStateProvider.groupState(members)
        }.getOrNull() == GroupEncryptionState.Encrypted
        return if (requesterIsMember && encrypted) GroupTarget(conversationId, members) else null
    }

    /** A resolved group status target: where to read, and who the receipt fans out to. */
    private data class GroupTarget(
        /** The group conversation id (for the read watermark). */
        val conversationId: Long,
        /** The thread's member addresses (the receipt's fan-out list). */
        val members: List<String>,
    )

    internal companion object {
        /** One boot/group answer per requester per hour (2026-12-17). */
        const val BOOT_ANSWER_INTERVAL_MS: Long = 60 * 60 * 1000L

        /** One profile answer per requester per five minutes (2026-12-17). */
        const val PROFILE_ANSWER_INTERVAL_MS: Long = 5 * 60 * 1000L

        /** Furthest future a peer stamp may pull our own stamp: one week. */
        const val MAX_RESTAMP_FUTURE_MS: Long = 7L * 24 * 60 * 60 * 1000

        /**
         * The stamp our profile must move to so a resend wins
         * against the requester's record, or null when no
         * restamp is needed / sane. Needed when the known
         * stamp is after ours, or equal with a different
         * avatar hash (the tie would be hash-broken against
         * us, possibly forever). The target is
         * max(now, known + 1). A known stamp more than
         * [MAX_RESTAMP_FUTURE_MS] ahead of now is ignored for
         * restamping — a wildly wrong peer clock must not
         * poison our stamp years into the future; the plain
         * resend still goes out. Pure.
         */
        fun restampTarget(
            nowMs: Long,
            oursMs: Long,
            knownMs: Long,
            ourHashHex: String?,
            knownHashHex: String?,
        ): Long? {
            val deadlocked = knownMs > oursMs ||
                (knownMs == oursMs && knownHashHex != ourHashHex)
            if (!deadlocked) return null
            if (knownMs > nowMs + MAX_RESTAMP_FUTURE_MS) return null
            if (knownMs == Long.MAX_VALUE) return null
            return maxOf(nowMs, knownMs + 1)
        }
    }
}
