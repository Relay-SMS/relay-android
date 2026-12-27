/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.e2e.ProbeGate
import com.relay.sms.e2e.ProbeResult
import com.relay.sms.sync.SyncProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 74 — the linked device's awaited write-backs to the hub:
 * `set_e2e_verified`, `set_display_setting`, `set_profile`,
 * `retry_e2e_probe`, and (disappearing messages)
 * `set_disappearing_timer`. Split out of [ClientActionSender] when that
 * class crossed Detekt's LargeClass threshold (the profile
 * write-back pushed it over): the four senders share one shape —
 * a dedicated mutex + pending deferred, one frame at a time, up
 * to 20 s, answered by `action_result` — so they live together
 * here with their own completion dispatch ([onActionResult]).
 * [ClientActionSender] keeps thin delegates so callers do not
 * change.
 *
 * The timeouts stay on [ClientActionSender] (the tests read them
 * there); this class references them.
 */
@Singleton
class ClientWritebackSender @Inject constructor(
    private val channel: ClientSyncChannel,
    private val conversationDao: ConversationDao,
) {
    private val mutex = Mutex()

    /** Gap 8 — one `set_e2e_verified` at a time (the frame carries no request id). */
    private val e2eVerifiedMutex = Mutex()
    private var pendingVerified: CompletableDeferred<Outcome<Unit>>? = null

    /** Display-settings sync — one `set_display_setting` at a time (no request id either). */
    private val displaySettingMutex = Mutex()
    private var pendingDisplaySetting: CompletableDeferred<Outcome<Unit>>? = null

    /** Round 74 — profile sync: one `set_profile` at a time (no request id either). */
    private val profileMutex = Mutex()
    private var pendingProfile: CompletableDeferred<Outcome<Unit>>? = null

    private val categoryMutedMutex = Mutex()
    private var pendingCategoryMuted: CompletableDeferred<Outcome<Unit>>? = null

    /** Gap 8 — one `retry_e2e_probe` at a time (the frame carries no request id). */
    private val retryProbeMutex = Mutex()
    private var pendingRetryProbe: CompletableDeferred<Outcome<ProbeResult>>? = null

    /**
     * Disappearing messages — one `set_disappearing_timer` at
     * a time: a second pick waits for the first verdict, then
     * sends its own value, so picks can never cross answers.
     */
    private val disappearingMutex = Mutex()
    private var pendingDisappearing: CompletableDeferred<Outcome<Unit>>? = null

    /**
     * Gap 8 — sends a `set_e2e_verified` for one peer (the
     * verification sheet's "Mark as verified" / "Remove
     * verification"): the peer's normalized address + the flag.
     * Awaited like [ClientActionSender.dial] (one at a time, up to
     * [ClientActionSender.E2E_ACTION_TIMEOUT_MS], answered by `action_result` —
     * see [onActionResult]): success means the hub applied the
     * flag, and the collector's re-send of the full
     * safety-number set is the confirmation the mirrored
     * verified flag follows. A refusal fails with the hub's
     * message (or code); offline fails fast with
     * [AppError.ClientOffline]. A blank address fails without
     * a frame — the sheet always carries one, so this is a
     * caller bug, not a hub refusal.
     */
    suspend fun setE2eVerified(address: String, verified: Boolean): Outcome<Unit> {
        if (address.isBlank()) return Outcome.Failure(AppError.Validation("no address"))
        return e2eVerifiedMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Unit>>()
            mutex.withLock { pendingVerified = deferred }
            val sent = channel.send(
                ClientFrames.encodeSetE2eVerified(SyncProtocol.SetE2eVerified(address, verified)),
            )
            if (!sent) {
                mutex.withLock { if (pendingVerified === deferred) pendingVerified = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(ClientActionSender.E2E_ACTION_TIMEOUT_MS) { deferred.await() }
                ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingVerified === deferred) pendingVerified = null }
            outcome
        }
    }

    /**
     * Display-settings sync — sends a `set_display_setting`
     * for one display value (the Appearance screen's toggle flip
     * or preview-lines pick): the setting key + the value (a
     * boolean for the two toggles, 1 or 2 for `preview_lines`).
     * Awaited like [setE2eVerified] (one at a time, up to
     * [ClientActionSender.DISPLAY_SETTING_TIMEOUT_MS], answered by `action_result`
     * — see [onActionResult]): success means the hub applied the
     * value, and the collector's re-send of the full
     * `display_settings` frame is the confirmation the other
     * linked devices apply. A refusal fails with the hub's
     * message (or code) — the caller reverts its optimistic
     * change; offline fails fast with [AppError.ClientOffline].
     */
    suspend fun setDisplaySetting(value: SyncProtocol.SetDisplaySetting): Outcome<Unit> {
        return displaySettingMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Unit>>()
            mutex.withLock { pendingDisplaySetting = deferred }
            val sent = channel.send(ClientFrames.encodeSetDisplaySetting(value))
            if (!sent) {
                mutex.withLock { if (pendingDisplaySetting === deferred) pendingDisplaySetting = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(ClientActionSender.DISPLAY_SETTING_TIMEOUT_MS) { deferred.await() }
                ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingDisplaySetting === deferred) pendingDisplaySetting = null }
            outcome
        }
    }

    /**
     * Round 74 — profile sync: sends a `set_profile` (the
     * tablet Settings screen's display-name edit, avatar
     * pick, or avatar Remove): the display name (≤ 50 chars)
     * + the avatar tri-state (thumbnail base64 to set,
     * `clear_avatar` to remove, neither to leave unchanged).
     * Awaited like [setDisplaySetting] (one at a
     * time, up to [ClientActionSender.DISPLAY_SETTING_TIMEOUT_MS] — the same
     * budget, the frame is the same size class — answered by
     * `action_result` — see [onActionResult]): success means
     * the hub applied the profile, and the collector's re-send
     * of the full `own_profile` frame is the confirmation the
     * other linked devices apply. A refusal fails with the
     * hub's message (or code) — the caller reverts its
     * optimistic change; offline fails fast with
     * [AppError.ClientOffline].
     */
    suspend fun setProfile(value: SyncProtocol.SetProfile): Outcome<Unit> {
        return profileMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Unit>>()
            mutex.withLock { pendingProfile = deferred }
            val sent = channel.send(ClientFrames.encodeSetProfile(value))
            if (!sent) {
                mutex.withLock { if (pendingProfile === deferred) pendingProfile = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(ClientActionSender.DISPLAY_SETTING_TIMEOUT_MS) { deferred.await() }
                ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingProfile === deferred) pendingProfile = null }
            outcome
        }
    }

    /** Category mute write-back (built-in or `custom:<id>`), awaited like [setDisplaySetting]. */
    suspend fun setCategoryMuted(value: SyncProtocol.SetCategoryMuted): Outcome<Unit> {
        return categoryMutedMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Unit>>()
            mutex.withLock { pendingCategoryMuted = deferred }
            val sent = channel.send(ClientFrames.encodeSetCategoryMuted(value))
            if (!sent) {
                mutex.withLock { if (pendingCategoryMuted === deferred) pendingCategoryMuted = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(ClientActionSender.DISPLAY_SETTING_TIMEOUT_MS) {
                deferred.await()
            } ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingCategoryMuted === deferred) pendingCategoryMuted = null }
            outcome
        }
    }

    /**
     * Gap 8 — sends a `retry_e2e_probe` for the 1:1 thread
     * [localConversationId] (the Details panel's "Retry
     * encryption" / "Send via SMS"): the peer address is the
     * thread's single address ([PhoneAddress.list], the same
     * resolution the hub's own probe manager uses), and
     * [method] is [SyncProtocol.RetryE2eProbe.METHOD_STANDARD]
     * (data SMS) or [SyncProtocol.RetryE2eProbe.METHOD_ALTERNATE]
     * (one `RLYH:` text). Awaited like [ClientActionSender.dial] (one at a time,
     * up to [ClientActionSender.E2E_ACTION_TIMEOUT_MS], answered by
     * `action_result` — see [onActionResult]): the answer maps
     * to the hub path's own [ProbeResult], so the thread shows
     * the same snackbar either way — [ProbeResult.Sent] (with
     * `budgetExhausted` when the probe spent the last budget
     * slot), [ProbeResult.Gated] per refusal code, or
     * [ProbeResult.SendFailed]. A conversation that is not 1:1
     * (or is gone) fails locally without a frame — the hub
     * would refuse it the same way, and the thread never offers
     * the retry there. Offline fails fast with
     * [AppError.ClientOffline].
     */
    suspend fun retryE2eProbe(localConversationId: Long, method: String): Outcome<ProbeResult> {
        val conversation = conversationDao.findById(localConversationId)
            ?: return Outcome.Failure(
                AppError.Validation(SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION),
            )
        val addresses = PhoneAddress.list(conversation.addressesCsv)
        val address = addresses.map { it.raw }.singleOrNull()
            ?: return Outcome.Failure(
                AppError.Validation(
                    if (addresses.size > 1) {
                        SyncProtocol.MessageFailed.NOT_ONE_TO_ONE
                    } else {
                        SyncProtocol.MessageFailed.INVALID_ADDRESS
                    },
                ),
            )
        return retryProbeMutex.withLock {
            val deferred = CompletableDeferred<Outcome<ProbeResult>>()
            mutex.withLock { pendingRetryProbe = deferred }
            val sent = channel.send(
                ClientFrames.encodeRetryE2eProbe(SyncProtocol.RetryE2eProbe(address, method)),
            )
            if (!sent) {
                mutex.withLock { if (pendingRetryProbe === deferred) pendingRetryProbe = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(ClientActionSender.E2E_ACTION_TIMEOUT_MS) { deferred.await() }
                ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingRetryProbe === deferred) pendingRetryProbe = null }
            outcome
        }
    }

    /**
     * Disappearing messages — sends `set_disappearing_timer`
     * ([timerMs] `0` = off) for [localConversationId] and
     * awaits the hub's `action_result` (one pick at a time, up
     * to [ClientActionSender.DISAPPEARING_TIMEOUT_MS] — an
     * encrypted group pick dispatches one SMS per member on
     * the hub before it can answer). Nothing is applied
     * locally first: the hub runs the phone UI's own path,
     * and on success its `conversation_updated` carries the
     * new timer back. A refusal fails with the hub's code in
     * [AppError.Validation] (`peer_not_capable` /
     * `send_failed` / …), so the thread shows the same
     * dialogs the phone shows. Offline fails fast with
     * [AppError.ClientOffline].
     */
    suspend fun setDisappearingTimer(
        localConversationId: Long,
        timerMs: Long,
    ): Outcome<Unit> {
        val hubId = conversationDao.findById(localConversationId)?.hubConversationId
            ?: return Outcome.Failure(
                AppError.Validation("conversation is not synced with the phone"),
            )
        return disappearingMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Unit>>()
            mutex.withLock { pendingDisappearing = deferred }
            val sent = channel.send(
                ClientFrames.encodeSetDisappearingTimer(
                    SyncProtocol.SetDisappearingTimer(hubId.toString(), timerMs),
                ),
            )
            if (!sent) {
                mutex.withLock {
                    if (pendingDisappearing === deferred) pendingDisappearing = null
                }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(ClientActionSender.DISAPPEARING_TIMEOUT_MS) {
                deferred.await()
            } ?: Outcome.Failure(AppError.Network())
            mutex.withLock {
                if (pendingDisappearing === deferred) pendingDisappearing = null
            }
            outcome
        }
    }

    /**
     * Routes an `action_result` to one of this sender's pending
     * writes; true when the action was one of this sender's
     * (the caller falls through to its own dispatch otherwise).
     * The completions are the ones
     * [ClientActionSender.onActionResult] used to hold inline.
     */
    suspend fun onActionResult(result: SyncProtocol.ActionResult): Boolean {
        when (result.action) {
            // Gap 8 — the `set_e2e_verified` answer: the pending
            // verify completes (success, or the hub's message /
            // code as the failure — the sheet leaves its flag
            // as-is on refusal and the user can tap again).
            ACTION_SET_E2E_VERIFIED -> {
                completePending(
                    { pendingVerified?.also { pendingVerified = null } },
                    if (result.ok) {
                        Outcome.Success(Unit)
                    } else {
                        Outcome.Failure(
                            AppError.Validation(result.message ?: result.code ?: "set failed"),
                        )
                    },
                )
            }
            // Display-settings sync — the `set_display_setting`
            // answer: the pending write completes (success, or
            // the hub's message / code as the failure — the
            // caller reverts its optimistic change on refusal
            // and the user can tap again).
            ACTION_SET_DISPLAY_SETTING -> {
                completePending(
                    { pendingDisplaySetting?.also { pendingDisplaySetting = null } },
                    if (result.ok) {
                        Outcome.Success(Unit)
                    } else {
                        Outcome.Failure(
                            AppError.Validation(result.message ?: result.code ?: "set failed"),
                        )
                    },
                )
            }
            // Round 74 — profile sync: the `set_profile`
            // answer: the pending write completes (success, or
            // the hub's message / code as the failure — the
            // caller reverts its optimistic change on refusal
            // and the user can tap again).
            ACTION_SET_CATEGORY_MUTED -> {
                completePending(
                    { pendingCategoryMuted?.also { pendingCategoryMuted = null } },
                    if (result.ok) {
                        Outcome.Success(Unit)
                    } else {
                        Outcome.Failure(
                            AppError.Validation(result.message ?: result.code ?: "set failed"),
                        )
                    },
                )
            }
            ACTION_SET_PROFILE -> {
                completePending(
                    { pendingProfile?.also { pendingProfile = null } },
                    if (result.ok) {
                        Outcome.Success(Unit)
                    } else {
                        Outcome.Failure(
                            AppError.Validation(result.message ?: result.code ?: "set failed"),
                        )
                    },
                )
            }
            // Gap 8 — the `retry_e2e_probe` answer: the pending
            // retry completes with the hub path's own
            // [ProbeResult] (see [probeResultFor]).
            ACTION_RETRY_E2E_PROBE -> completePending(
                { pendingRetryProbe?.also { pendingRetryProbe = null } },
                Outcome.Success(probeResultFor(result)),
            )
            // Disappearing messages — the
            // `set_disappearing_timer` answer: the pending pick
            // completes, a refusal carrying the hub's code (not
            // its message), so the thread can tell "everyone
            // must update" from a plain send failure.
            ACTION_SET_DISAPPEARING_TIMER -> {
                completePending(
                    { pendingDisappearing?.also { pendingDisappearing = null } },
                    if (result.ok) {
                        Outcome.Success(Unit)
                    } else {
                        Outcome.Failure(
                            AppError.Validation(
                                result.code ?: result.message ?: "send_failed",
                            ),
                        )
                    },
                )
            }
            else -> return false
        }
        return true
    }

    /**
     * Gap 8 — maps a `retry_e2e_probe` answer to the hub path's
     * own [ProbeResult] (the thread's snackbar mapping already
     * covers every case): `ok: true` is a send (with
     * `budgetExhausted` when the probe spent the last budget
     * slot); `ok: false` is a [ProbeResult.Gated] per refusal
     * code, or [ProbeResult.SendFailed] for a send refusal or
     * a code this client does not know.
     */
    private fun probeResultFor(result: SyncProtocol.ActionResult): ProbeResult {
        if (result.ok) return ProbeResult.Sent(budgetExhausted = result.budgetExhausted == true)
        return when (result.code) {
            SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION ->
                ProbeResult.Gated(ProbeGate.NoConversation)
            SyncProtocol.MessageFailed.NOT_ONE_TO_ONE ->
                ProbeResult.Gated(ProbeGate.NotOneToOne)
            SyncProtocol.MessageFailed.INVALID_ADDRESS ->
                ProbeResult.Gated(ProbeGate.InvalidAddress)
            SyncProtocol.MessageFailed.BLOCKED -> ProbeResult.Gated(ProbeGate.Blocked)
            SyncProtocol.MessageFailed.ALREADY_ENCRYPTED ->
                ProbeResult.Gated(ProbeGate.AlreadyEncrypted)
            SyncProtocol.MessageFailed.RATE_LIMITED ->
                ProbeResult.Gated(ProbeGate.BudgetExhausted)
            SyncProtocol.MessageFailed.DISCOVERY_OFF ->
                ProbeResult.Gated(ProbeGate.DiscoveryOff)
            else -> ProbeResult.SendFailed
        }
    }

    /**
     * The session ended (disconnect, revocation): a write-back
     * in flight can never answer — fail all four pending writes
     * with [AppError.ClientOffline], the same failure the
     * caller would have seen had the frame never gone out.
     */
    suspend fun onSessionEnded() {
        completePending(
            { pendingVerified?.also { pendingVerified = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        completePending(
            { pendingDisplaySetting?.also { pendingDisplaySetting = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        completePending(
            { pendingProfile?.also { pendingProfile = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        completePending(
            { pendingCategoryMuted?.also { pendingCategoryMuted = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        completePending(
            { pendingRetryProbe?.also { pendingRetryProbe = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        completePending(
            { pendingDisappearing?.also { pendingDisappearing = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
    }

    /**
     * Completes a pending single-flight awaited send with its
     * answer: [take] atomically takes and clears the pending
     * deferred under [mutex] (null = already timed out or ended —
     * a no-op). One helper for all four (a verify, a display
     * write, a profile write and a retry may be in flight
     * together, but each frame type has at most one pending);
     * a refusal is just an [Outcome.Failure] here.
     */
    private suspend fun <T> completePending(
        take: () -> CompletableDeferred<Outcome<T>>?,
        outcome: Outcome<T>,
    ) {
        val deferred = mutex.withLock { take() } ?: return
        deferred.complete(outcome)
    }

    companion object {
        private const val ACTION_SET_E2E_VERIFIED = "set_e2e_verified"
        private const val ACTION_SET_DISPLAY_SETTING = "set_display_setting"
        private const val ACTION_SET_PROFILE = "set_profile"
        private const val ACTION_SET_CATEGORY_MUTED = "set_category_muted"
        private const val ACTION_RETRY_E2E_PROBE = "retry_e2e_probe"
        private const val ACTION_SET_DISAPPEARING_TIMER = "set_disappearing_timer"
    }
}
