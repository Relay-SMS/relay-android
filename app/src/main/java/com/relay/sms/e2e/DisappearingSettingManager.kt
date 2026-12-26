/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.e2e.DisappearingSettingCodec
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.system.scheduler.DisappearingMessagePurgeManager
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Alias so callers need not spell the nested result type. */
typealias DisappearingSettingResult = DisappearingSettingManager.Result

/**
 * Disappearing-messages setting sync (capability flags2
 * bit 7): one encrypted packet per recipient — payload
 * `0x14` 1:1 over the pairwise session, payload `0x15`
 * under the group sender key fanned out per member — each
 * one SMS segment (see [DisappearingSettingCodec]).
 *
 * Send rule (the edit/delete shape): dispatch FIRST, apply
 * locally only when the radio accepted — 1:1 the one send,
 * group EVERY member's send. A refusal (or a partial group
 * failure) leaves the local timer untouched and reports
 * [Result.SendFailed]; members who did receive it applied
 * it, and a retry carries a newer changedAt, so the group
 * converges on the retry. Nothing is ever sent to a peer
 * that did not declare bit 7 — an old build would turn the
 * unknown payload type into an undecryptable placeholder —
 * so a not-capable peer (or one not-capable group member)
 * refuses with [Result.PeerNotCapable] and no local change:
 * the timer simply does not sync until they update. A
 * conversation that is not encrypted refuses with
 * [Result.NotEncrypted], also with no local change (the UI
 * owns any plain/local-only timer behavior).
 *
 * Receive rule: last-writer-wins on the packet's
 * changedAtMs against the conversation's stored
 * disappearingChangedAt / disappearingTimerMs (so a plain
 * local change counts in the same ledger). A change
 * older than the ledger, or the same change again (same
 * changedAt, same timer — a carrier redelivery or a repair
 * re-feed), is dropped: idempotent, and safe from repair
 * (applying is local-only, emits no SMS, and the notice is
 * recorded only on an actual change). An equal changedAt
 * with a DIFFERENT timer (both sides changed in the same
 * millisecond) breaks the tie by sender address: the
 * packet applies only when the sender's canonical address
 * sorts after our own — the side with the larger address
 * keeps its setting and the other side adopts it when our
 * packet lands, so both converge without storing who set
 * it last. A changedAt more than [FUTURE_SKEW_MS] ahead of
 * our clock is rejected outright (a peer clock set far
 * forward must not win every future change); inside the
 * skew it is accepted as-is, LWW key and notice date
 * alike.
 */
@Singleton
class DisappearingSettingManager @Inject constructor(
    private val conversations: ConversationRepository,
    private val peers: E2ePeerRepository,
    private val sendManager: E2eSendManager,
    private val groupSessions: E2eGroupSessionManager,
    private val groupState: E2eGroupStateProvider,
    private val notices: E2eNoticeStore,
    private val blockedRepo: BlockedNumberRepository,
    private val purgeManager: dagger.Lazy<DisappearingMessagePurgeManager>,
) {

    /** Outcome of [setTimerEncrypted]; only [Applied] changed anything locally. */
    sealed interface Result {
        /** Dispatched everywhere and applied locally (+ notice). */
        data object Applied : Result

        /** The conversation is not encrypted; nothing sent, nothing changed. */
        data object NotEncrypted : Result

        /**
         * Encrypted, but the peer (or a group member) never
         * declared flags2 bit 7; nothing sent, nothing
         * changed — their build cannot receive the packet.
         */
        data object PeerNotCapable : Result

        /**
         * A dispatch was refused (radio, blocked, no session,
         * invalid timer, unknown conversation); the local
         * timer is untouched.
         */
        data object SendFailed : Result
    }

    /**
     * Sets the disappearing timer ([timerMs] null = off) on
     * an encrypted conversation and syncs it to the peer /
     * every group member. See the class KDoc for the rules.
     */
    @Suppress("ReturnCount")
    suspend fun setTimerEncrypted(
        conversationId: Long,
        timerMs: Long?,
        now: Long = System.currentTimeMillis(),
    ): Result {
        if (!DisappearingSettingCodec.isValidTimerMs(timerMs)) return Result.SendFailed
        val conversation = runCatching { conversations.findById(conversationId) }
            .getOrNull() ?: return Result.SendFailed
        val thread = conversation.addresses.map { it.normalized.canonicalPhone() }
            .distinct()
        if (thread.isEmpty()) return Result.SendFailed
        val timerSeconds = DisappearingSettingCodec.timerSecondsOf(timerMs)
        val payload = DisappearingSettingCodec.encode(timerSeconds, now)
        val dispatched = if (thread.size == 1) {
            dispatchOneToOne(thread.single(), payload, now)
        } else {
            dispatchGroup(thread, payload, now)
        }
        if (dispatched != Result.Applied) return dispatched
        // Radio accepted everywhere: now — and only now —
        // the local timer moves, with its notice. The notice
        // date is the change time, matching the stored
        // disappearingChangedAt the receive path compares
        // the next packet against.
        conversations.setDisappearingTimer(conversationId, timerMs, now)
        notices.record(
            conversationId,
            E2eNoticeKind.DISAPPEARING_CHANGED,
            now,
            subject = "$timerSeconds|self",
        )
        runCatching { purgeManager.get().refreshSchedule() }
        return Result.Applied
    }

    /**
     * One authenticated setting packet received (the Olm /
     * sender-key decrypt is the authentication; the caller
     * resolved [conversationId] from the sender / group).
     * Applies + notices only on an actual LWW win. Returns
     * whether it applied. Safe from repair: local-only, no
     * traffic emitted, idempotent on re-feed.
     */
    @Suppress("ReturnCount")
    suspend fun onSettingReceived(
        senderAddress: String,
        conversationId: Long,
        plaintext: ByteArray,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val setting = DisappearingSettingCodec.decode(plaintext) ?: run {
            Timber.i("E2E: malformed disappearing setting packet dropped")
            return false
        }
        // A far-future changedAt would win LWW forever;
        // reject it instead of clamping (clamping would
        // invent a change time the sender never claimed and
        // could still outrank a real later change).
        if (setting.changedAtMs > now + FUTURE_SKEW_MS) {
            Timber.i("E2E: disappearing setting from the far future dropped")
            return false
        }
        val conversation = runCatching { conversations.findById(conversationId) }
            .getOrNull() ?: return false
        val currentChangedAt = conversation.disappearingChangedAt
        if (currentChangedAt != null) {
            val currentTimerSeconds =
                DisappearingSettingCodec.timerSecondsOf(conversation.disappearingTimerMs)
            when {
                setting.changedAtMs < currentChangedAt -> return false
                setting.changedAtMs == currentChangedAt -> {
                    // Same change again: idempotent no-op.
                    if (currentTimerSeconds == setting.timerSeconds) return false
                    // Same millisecond, different timer: the
                    // larger canonical address wins (see the
                    // class KDoc). Our own number unknown
                    // cannot break the tie — take the
                    // sender's, so at least this side moves.
                    val own = groupSessions.ownNumber()
                    if (own != null &&
                        senderAddress.canonicalPhone() <= own.canonicalPhone()
                    ) {
                        return false
                    }
                }
            }
        }
        conversations.setDisappearingTimer(
            conversationId,
            setting.timerMs,
            setting.changedAtMs,
        )
        notices.record(
            conversationId,
            E2eNoticeKind.DISAPPEARING_CHANGED,
            setting.changedAtMs,
            subject = "${setting.timerSeconds}|peer",
        )
        runCatching { purgeManager.get().refreshSchedule() }
        return true
    }

    @Suppress("ReturnCount")
    private suspend fun dispatchOneToOne(
        address: String,
        payload: ByteArray,
        now: Long,
    ): Result {
        val state = runCatching { peers.state(address) }.getOrNull()
        if (state != E2ePeerState.ENCRYPTED) return Result.NotEncrypted
        val capable = runCatching {
            peers.laterCapabilityFlags(address).disappearingCapable
        }.getOrDefault(false)
        if (!capable) return Result.PeerNotCapable
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            return Result.SendFailed
        }
        val sent = sendManager.sendDisappearingSetting(address, payload, now, subId = null)
        return if (sent is Outcome.Success) Result.Applied else Result.SendFailed
    }

    @Suppress("ReturnCount")
    private suspend fun dispatchGroup(
        thread: List<String>,
        payload: ByteArray,
        now: Long,
    ): Result {
        val state = runCatching { groupState.groupState(thread) }.getOrNull()
        if (state != GroupEncryptionState.Encrypted) return Result.NotEncrypted
        // Every member must understand the packet; one old
        // build would placeholder it. Refuse plainly instead
        // of syncing a timer only some members hold.
        val allCapable = thread.all { member ->
            runCatching { peers.laterCapabilityFlags(member).disappearingCapable }
                .getOrDefault(false)
        }
        if (!allCapable) return Result.PeerNotCapable
        if (thread.any { runCatching { blockedRepo.isBlocked(it) }.getOrDefault(false) }) {
            return Result.SendFailed
        }
        val encrypted = groupSessions.encryptGroupMessageBytes(
            memberAddresses = thread,
            body = payload,
            subId = null,
            date = now,
            payloadType = E2ePayloadType.GROUP_DISAPPEARING_SETTING,
        )
        val fragments = when (encrypted) {
            is Outcome.Success -> encrypted.value.fragments
            is Outcome.Failure -> return Result.SendFailed
        }
        // One fragment set, fanned out per member (one SMS
        // segment each). Every member is attempted even
        // after a failure, so as many as possible converge;
        // any failure reports SendFailed and the local timer
        // stays untouched (see the class KDoc).
        var failures = 0
        for (member in thread) {
            val sent = sendManager.sendGroupDisappearingSetting(
                address = member,
                fragments = fragments,
                date = now,
                subId = null,
            )
            if (sent is Outcome.Failure) failures++
        }
        if (failures > 0) {
            Timber.w("E2E: group disappearing setting failed for %d member(s)", failures)
            return Result.SendFailed
        }
        return Result.Applied
    }

    private companion object {
        /** How far ahead of our clock a peer's changedAt may be and still win. */
        const val FUTURE_SKEW_MS: Long = 5L * 60L * 1000L
    }
}
