/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work is
 * copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.mms.RelayAvatarFilename
import com.relay.sms.domain.mms.MmsDispatcher
import com.relay.sms.profile.OwnProfileRepository

/**
 * Kristin 2026-12-09 — the avatar-MMS fast path, split out of
 * [ProfileSender] (which is at Detekt's LargeClass ceiling):
 * one bounded invisible MMS carrying the whole thumbnail to a
 * peer that declared capability bit 6, instead of the SMS
 * chunk burst. Bounded to one attempt per peer + hash + stamp
 * inside [dedupeWindowMs]: a later ask inside the window (the
 * receiver still missing the thumbnail, so the MMS was lost
 * downstream) returns false and the caller falls back to SMS
 * chunks, as does a synchronous dispatch failure. The ack +
 * missing-chunk repair + stranded-profile heal remain the SMS
 * fallback net either way, and the old avatar stays displayed
 * until the new thumbnail is stored whole.
 *
 * The attempt record is persisted ([AutomaticSignalClock],
 * 2026-12-17 unlock +8): in memory it re-armed on every
 * process restart, so the first profile send after an unlock
 * re-attempted the MMS (and its profile packet) for an
 * unchanged avatar instead of falling back silently.
 */
internal class AvatarMmsAttempt(
    private val peerRepository: E2ePeerRepository,
    private val dispatcher: MmsDispatcher,
    private val recorder: E2eFailureRecorder?,
    private val dedupeWindowMs: Long,
    private val nowMs: () -> Long,
    private val clock: AutomaticSignalClock =
        AutomaticSignalClock(null as java.io.File?),
) {

    /** One bounded attempt; true when the MMS was dispatched. */
    suspend fun trySend(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
        force: Boolean = false,
    ): Boolean {
        val capable = runCatching {
            peerRepository.laterCapabilityFlags(address).avatarMmsCapable
        }.getOrDefault(false)
        val ready = if (capable) {
            snapshot.thumbnailBytes?.let { thumb ->
                snapshot.avatarHashHex?.let { thumb to it }
            }
        } else {
            null
        } ?: return false
        val (thumbnail, hash) = ready
        val canonical = address.canonicalPhone()
        val now = nowMs()
        // One attempt per peer + hash + stamp inside the
        // window, persisted: tryAcquire records the attempt
        // before dispatch, exactly like the in-memory record
        // it replaces — a failed dispatch still counts as the
        // attempt, and the caller falls back to SMS chunks.
        val attemptKey = "avatar-mms:$canonical:$hash:${snapshot.updatedAtMs}"
        // Permanent per peer+hash+stamp (state prefix, never
        // pruned): the old 6-hour window re-sent the same
        // unchanged avatar MMS whenever any later profile
        // send landed after it expired. Only an explicit
        // mismatch request (force: peer lacks the file)
        // re-attempts, bounded by the responder cap.
        if (!force && clock.get(attemptKey) != null) {
            recorder?.recordEvent(
                "avatar-mms-fallback",
                "Avatar MMS already attempted for this profile; SMS fallback.",
            )
            return false
        }
        if (force) {
            clock.put(attemptKey, AutomaticSignalClock.Entry(now))
        } else if (!clock.tryAcquire(attemptKey, now, dedupeWindowMs)) {
            recorder?.recordEvent(
                "avatar-mms-fallback",
                "Avatar MMS already attempted for this profile; SMS fallback.",
            )
            return false
        }
        val outcome = runCatching {
            dispatcher.sendInvisibleMms(
                recipient = address,
                fileName = RelayAvatarFilename.fileNameFor(hash, snapshot.updatedAtMs),
                mimeType = "application/octet-stream",
                bytes = thumbnail,
                subId = subId,
            )
        }.getOrNull()
        val sent = outcome is Outcome.Success
        recorder?.recordEvent(
            if (sent) "avatar-mms-sent" else "avatar-mms-failed",
            "Avatar MMS ${if (sent) "dispatched" else "failed; SMS fallback"}; " +
                "thumbnailBytes=${thumbnail.size}.",
        )
        return sent
    }
}
