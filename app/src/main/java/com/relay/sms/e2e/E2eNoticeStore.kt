/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.db.dao.E2eNoticeDao
import com.relay.sms.data.local.db.entity.E2eNoticeEntity
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-thread E2E notice storage (design §6.4).
 *
 * Notices are centered system rows, not bubbles: "Messages are now end-to-end
 * encrypted.", "NAME's security code changed. …". The row stores the KIND, not its
 * wording — the wording lives in string resources, so a notice renders in the
 * user's current language. Notices are never sent to the peer
 * and never backed up — but they DO sync to the user's own
 * linked devices over the encrypted device link (round 42), so a
 * desktop thread shows the same system rows as the phone thread.
 *
 * The ACTIVATED notice shows whenever the thread's latest E2E status is
 * not already "activated": on first establishment, and on
 * re-establishment after an "Encryption ended" (DEACTIVATED) notice —
 * but not on a re-establishment with the same keys while the thread
 * already shows the encryption as active (a key change gets its own
 * KEY_CHANGED notice instead). [recordActivated] owns that rule;
 * [recordOnce] stays the generic once-per-conversation guard for kinds
 * that never repeat.
 */
@Singleton
class E2eNoticeStore @Inject constructor(
    private val noticeDao: E2eNoticeDao,
) {

    /**
     * Records a notice, returning its row id. [subject] is the
     * canonical address of the member the notice is about (round
     * 49 — the group key-change / deactivation notices name their
     * member); null for notices about the thread itself.
     */
    suspend fun record(
        conversationId: Long,
        kind: E2eNoticeKind,
        now: Long = System.currentTimeMillis(),
        subject: String? = null,
    ): Long =
        noticeDao.insert(
            E2eNoticeEntity(conversationId = conversationId, kind = kind, date = now, subject = subject),
        )

    /**
     * Records the ACTIVATED notice when the thread's latest E2E status is
     * not already "activated" (round 47): on first establishment, and on
     * re-establishment after a DEACTIVATED notice — but not on a
     * re-establishment while the thread already shows the encryption as
     * active. Returns true when the notice was recorded.
     *
     * The old rule ([recordOnce]) suppressed every ACTIVATED after the
     * first, so after a teardown + re-establishment the thread's latest
     * pill still said "Encryption ended" while encryption was working
     * (device-proven 2026-11-23). The duplicate-bundle guard
     * ([E2eHandshakeHandler] first-reply-wins) already keeps a
     * re-processed bundle from reaching this, so no second guard is
     * needed here. Positions in the date-ordered list decide, not the
     * dates themselves — the render order is the thread's story.
     */
    suspend fun recordActivated(
        conversationId: Long,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val notices = noticesForConversation(conversationId)
        val lastActivated = notices.indexOfLast { it.kind == E2eNoticeKind.ACTIVATED }
        val lastDeactivated = notices.indexOfLast { it.kind == E2eNoticeKind.DEACTIVATED }
        if (lastActivated >= 0 && lastActivated > lastDeactivated) return false
        record(conversationId, E2eNoticeKind.ACTIVATED, now)
        return true
    }

    /**
     * Thread-open backfill (round 48): repairs the notice story for a
     * conversation that re-established encryption under round 46, when
     * [recordActivated] was still [recordOnce] and refused a second
     * ACTIVATED. Round 47's [recordActivated] only runs on a NEW
     * bundle / encrypted-message receipt, so such a conversation kept
     * "Encryption ended" as its latest pill while encryption was
     * working — nothing ever recorded the second activation.
     *
     * Inserts one ACTIVATED notice — dated at the peer's [E2ePeerEntity.updatedAt]
     * (the latest ENCRYPTED flip, which is after the DEACTIVATED notice,
     * so the new pill sorts below it) — when and only when the peer is
     * ENCRYPTED and the conversation's latest notice is DEACTIVATED.
     * Returns true when the notice was recorded.
     *
     * Self-limiting: after the insert the latest notice is ACTIVATED,
     * so a later thread open finds nothing to repair. A peer that is
     * not ENCRYPTED never gets an ACTIVATED pill from here, and a
     * conversation with no notices at all is left alone — a fresh
     * ENCRYPTED conversation gets its ACTIVATED from the normal bundle
     * path ([recordActivated]); this only repairs the
     * DEACTIVATED-then-ENCRYPTED sequence. A missing or zero
     * [E2ePeerEntity.updatedAt] (should not happen for an ENCRYPTED
     * peer) falls back to [now].
     *
     * The caller passes the peer row it already read
     * ([E2ePeerRepository.getPeer]) — this store owns notices, not
     * peers — and calls this once per thread open (see
     * ThreadViewModel's `init`): one latest-notice query plus the
     * conditional insert, never on every message or recomposition.
     */
    suspend fun backfillActivatedIfNeeded(
        conversationId: Long,
        peer: E2ePeerEntity?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (peer == null || peer.state != E2ePeerState.ENCRYPTED) return false
        val latest = noticeDao.latestNotice(conversationId) ?: return false
        if (latest.kind != E2eNoticeKind.DEACTIVATED) return false
        val date = peer.updatedAt.takeIf { it > 0 } ?: now
        record(conversationId, E2eNoticeKind.ACTIVATED, date)
        return true
    }

    /**
     * Carrier blocking (2026-12-11): records the CARRIER_BLOCKED
     * pill unless the conversation already has one inside
     * [CARRIER_BLOCKED_DEDUPE_MS]. Carriers send the blocking
     * notice in bursts (four in the device report) and again on
     * every send attempt while the block lasts — the thread gets
     * ONE pill per episode, not one per notice. Returns true
     * when the pill was recorded.
     */
    suspend fun recordCarrierBlocked(
        conversationId: Long,
        now: Long = System.currentTimeMillis(),
        blockedUntil: Long = 0L,
        automaticBlockedUntil: Long = 0L,
        carrierNoticeBody: String? = null,
    ): Boolean {
        val latest = noticesForConversation(conversationId)
            .lastOrNull { it.kind == E2eNoticeKind.CARRIER_BLOCKED }
        // The subject carries both cooldown ends plus the
        // carrier's own notice verbatim
        // ("hdUntil|automaticUntil|body", epoch ms; body last
        // so pipes inside it survive a limited split) so the
        // thread — and linked tablet/desktop, which sync this
        // notice over the device link — shows the carrier's
        // words small and system-style with Relay's
        // explanation under them (Kristin 2026-12-29), plus
        // the same composer warning and expiries. The PEER is
        // never notified: the carrier notice may only reach
        // the sender, and telling the peer would add traffic
        // during the cooldown.
        val subject = if (blockedUntil > 0 || automaticBlockedUntil > 0) {
            val body = carrierNoticeBody?.trim().orEmpty()
            if (body.isEmpty()) {
                "$blockedUntil|$automaticBlockedUntil"
            } else {
                "$blockedUntil|$automaticBlockedUntil|$body"
            }
        } else {
            null
        }
        if (latest != null && now - latest.date < CARRIER_BLOCKED_DEDUPE_MS) {
            if (subject != null && subject != latest.subject) {
                noticeDao.updateSubject(latest.id, subject)
            }
            return false
        }
        record(conversationId, E2eNoticeKind.CARRIER_BLOCKED, now, subject)
        return true
    }

    /**
     * Direct-failure pill (no-internet, peer-offline,
     * and the two media variants): records unless the
     * conversation already has a pill OF THE SAME KIND
     * inside [DIRECT_CONNECT_FAILED_DEDUPE_MS]. A kind
     * change inside the window records immediately —
     * "no internet on your phone" becoming "they may
     * be offline" (or the reverse) is new information,
     * never silently swallowed — and the new kind then
     * dedupes against itself for its own window.
     * Returns true when recorded.
     */
    suspend fun recordDirectFailure(
        conversationId: Long,
        kind: E2eNoticeKind,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val latestSameKind = noticesForConversation(conversationId)
            .lastOrNull { it.kind == kind }
        val dedupeMs = if (
            kind == E2eNoticeKind.DIRECT_PEER_OFFLINE ||
            kind == E2eNoticeKind.DIRECT_NO_INTERNET
        ) {
            DIRECT_THREAD_FAILED_DEDUPE_MS
        } else {
            DIRECT_CONNECT_FAILED_DEDUPE_MS
        }
        if (latestSameKind != null &&
            now - latestSameKind.date < dedupeMs
        ) {
            return false
        }
        record(conversationId, kind, now)
        return true
    }

    /**
     * Records a notice only when the conversation has none of this kind yet.
     * Returns true when the notice was recorded, false when one already existed.
     */
    suspend fun recordOnce(
        conversationId: Long,
        kind: E2eNoticeKind,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (hasNotice(conversationId, kind)) return false
        record(conversationId, kind, now)
        return true
    }

    /** Whether the conversation already has a notice of this kind. */
    suspend fun hasNotice(conversationId: Long, kind: E2eNoticeKind): Boolean =
        noticeDao.countByKind(conversationId, kind) > 0

    /** Every notice in a conversation, oldest first (the thread merge order). */
    suspend fun noticesForConversation(conversationId: Long): List<E2eNoticeEntity> =
        noticeDao.noticesForConversation(conversationId)

    /**
     * Live view of a conversation's notices, oldest first (the thread
     * merge order). The thread UI collects it: a notice recorded while
     * the thread is open appears without reopening the thread.
     */
    fun observeNotices(conversationId: Long): Flow<List<E2eNoticeEntity>> =
        noticeDao.observeForConversation(conversationId)

    /**
     * E2E sync (round 42) — every notice, oldest first: the
     * device-link snapshot source (the in-thread notice set).
     * One-shot, for the snapshot paths.
     */
    suspend fun allNotices(): List<E2eNoticeEntity> {
        pruneExpiredCarrierBlocked()
        return noticeDao.allNotices()
    }

    /**
     * Carrier-blocked pills are temporary: once both cooldown
     * gates have lifted the pill is deleted, not left in the
     * thread as history. The deletion syncs to tablet/desktop
     * through the full-set notice sync. Returns rows deleted.
     */
    suspend fun pruneExpiredCarrierBlocked(
        now: Long = System.currentTimeMillis(),
    ): Int {
        val expired = noticeDao.allNotices()
            .filter { isCarrierBlockedExpired(it, now) }
            .map { it.id }
        if (expired.isEmpty()) return 0
        return noticeDao.deleteByIds(expired)
    }

    /**
     * Deletes every carrier-blocked pill/banner notice now,
     * regardless of the expiry stamped in its subject. Called
     * when the carrier episode ends early — manual Carrier-safe
     * off, delivery/read proof, or the quiet-grace recovery —
     * because the thread banner and desktop/tablet pill key
     * off these rows, not the live [com.relay.sms.system
     * .carrier.CarrierBlockStore] pause. Without this, signals
     * could be flowing again while the banner still claimed
     * they were paused until the original 24-hour expiry
     * (Kristin, 2026-12-15). The deletion syncs to linked
     * devices through the full-set notice sync. A fresh
     * carrier notice records a new pill and re-enters cooldown
     * normally. Returns rows deleted.
     */
    suspend fun clearCarrierBlocked(): Int {
        val ids = noticeDao.allNotices()
            .filter { it.kind == E2eNoticeKind.CARRIER_BLOCKED }
            .map { it.id }
        if (ids.isEmpty()) return 0
        return noticeDao.deleteByIds(ids)
    }

    /**
     * E2E sync (round 42) — the live version of [allNotices]:
     * re-emits whenever any `e2e_notices` row changes, so a
     * notice recorded while a desktop is linked re-sends the full
     * set to every linked device.
     */
    fun observeAllNotices(): Flow<List<E2eNoticeEntity>> =
        noticeDao.observeAll().map { notices ->
            val now = System.currentTimeMillis()
            notices.filterNot { isCarrierBlockedExpired(it, now) }
        }

    /**
     * Gap 3 — replaces the whole notice set with the hub's full
     * set ([E2eNoticeEntity] rows built by the client sync engine
     * from the `e2e_notices` frame — hub notice ids verbatim, hub
     * conversation ids resolved to local rows). The hub is the
     * source of truth, so an empty list clears every notice; a
     * notice recorded on the hub while the tablet is linked
     * re-sends the full set, and this replace lands it. The tablet
     * never records notices itself (no crypto runs in client mode).
     */
    suspend fun replaceAll(notices: List<E2eNoticeEntity>) {
        noticeDao.replaceAll(notices)
    }

    /** Deletes a conversation's notices (conversation deleted). */
    suspend fun deleteForConversation(conversationId: Long): Int =
        noticeDao.deleteForConversation(conversationId)

    companion object {
        /**
         * One CARRIER_BLOCKED pill per conversation per this
         * window: long enough that a block lasting hours (and
         * the notice burst on every retry inside it) stays one
         * pill, short enough that a fresh episode tomorrow is
         * announced again.
         */
        const val CARRIER_BLOCKED_DEDUPE_MS: Long = 6L * 60 * 60 * 1000

        /** One direct-connect-failed pill per conversation per window. */
        const val DIRECT_CONNECT_FAILED_DEDUPE_MS: Long = 6L * 60 * 60 * 1000

        /**
         * Thread/manual-attempt pills dedupe for less than
         * the 30-minute failure cooldown (Kristin
         * 2027-01-01: a morning peer-offline pill silently
         * swallowed the 12:53 exhausted attempt's pill
         * under the 6-hour window, so Details said Failed
         * with no thread message). Attempts that actually
         * ran are at least a cooldown apart, so each
         * exhausted attempt leaves exactly one pill;
         * repeats inside one attempt still dedupe. Media
         * variants keep the 6-hour window above: chunk
         * fallbacks can repeat inside one cooldown.
         */
        const val DIRECT_THREAD_FAILED_DEDUPE_MS: Long = 25L * 60 * 1000

        /** Legacy carrier pills carry no expiry; 24h is the longest gate. */
        const val CARRIER_BLOCKED_LEGACY_TTL_MS: Long = 24L * 60 * 60 * 1000

        /** When both carrier gates lift for [notice], or 0 if unknown. */
        fun carrierBlockedUntil(notice: E2eNoticeEntity): Long {
            if (notice.kind != E2eNoticeKind.CARRIER_BLOCKED) return 0L
            val parts = notice.subject?.split('|').orEmpty()
            return maxOf(
                parts.getOrNull(0)?.toLongOrNull() ?: 0L,
                parts.getOrNull(1)?.toLongOrNull() ?: 0L,
            )
        }

        /** The carrier's verbatim notice from the subject, if carried. */
        fun carrierNoticeBody(subject: String?): String? =
            subject?.split('|', limit = 3)?.getOrNull(2)
                ?.trim()?.takeIf { it.isNotEmpty() }

        fun isCarrierBlockedExpired(notice: E2eNoticeEntity, now: Long): Boolean =
            isCarrierBlockedExpired(notice.kind, notice.date, notice.subject, now)

        fun isCarrierBlockedExpired(
            kind: E2eNoticeKind,
            date: Long,
            subject: String?,
            now: Long,
        ): Boolean {
            if (kind != E2eNoticeKind.CARRIER_BLOCKED) return false
            val parts = subject?.split('|').orEmpty()
            val until = maxOf(
                parts.getOrNull(0)?.toLongOrNull() ?: 0L,
                parts.getOrNull(1)?.toLongOrNull() ?: 0L,
            )
            return if (until > 0) {
                until <= now
            } else {
                date + CARRIER_BLOCKED_LEGACY_TTL_MS <= now
            }
        }
    }
}
