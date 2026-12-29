/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import android.content.Context
import android.content.SharedPreferences
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.LicenseFacts
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.licensing.TRIAL_LENGTH_MS
import com.relay.sms.domain.licensing.evaluateEntitlement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.MessageDigest
import java.util.UUID

/**
 * The device's license state: a verified key's claims, the trial start,
 * and the entitlement synced from the hub phone (tablet / client mode).
 *
 * Deliberately a plain object over its own SharedPreferences file, not
 * part of `AppSettings`: the license must not ride the settings sync or
 * a settings backup, and gates in every layer need it synchronously.
 * [init] runs in `Application.onCreate`; every mutation re-evaluates and
 * publishes to [ProEntitlement], which is what the UI and the data
 * layer's paid-gate hook read.
 *
 * The raw key text is stored so the license screen can show that a key
 * is installed (masked) and remove it; the claims are re-derived from it
 * on load, so a tampered preferences file cannot grant Pro — the
 * signature is checked again every launch against the embedded kid-1
 * backend public key (see [LicenseKey]).
 *
 * Trial identity (Kristin 2026-12-12): the hub phone is the
 * main identity. Desktop/tablet inherit the hub trial over
 * the device link (`trial_used` / `trial_ends_at_ms` in the
 * `license_entitlement` frame) and never mint a separate
 * trial. The trial itself is server-checked once per device
 * (Kristin 2026-12-23, see TrialActivation): the phone sends
 * only a hash of its Android ID, so uninstalling/reinstalling
 * restores the remaining days or answers already-used, never
 * a fresh 7 days. No connection means no trial yet — the
 * user continues Free and can start it later in Settings.
 */
private const val KEY_PENDING_REMOVE_ID = "pending_remove_id"
private const val KEY_PENDING_REMOVE_ACTION = "pending_remove_action"
private const val KEY_PENDING_REMOVE_EXPIRES =
    "pending_remove_expires_at_ms"
private const val KEY_PENDING_REMOVE_KEY_HASH =
    "pending_remove_key_hash"

private const val PREFS_NAME = "relay_license"
private const val KEY_KEY = "license_key"
private const val KEY_TRIAL_STARTED = "trial_started_at_ms"
private const val KEY_SYNCED_PRO = "synced_pro"
private const val KEY_SYNCED_CLOUD = "synced_cloud"
private const val KEY_SYNCED_EXPIRES = "synced_expires_at_ms"
private const val KEY_MAX_SEEN = "max_seen_ms"
private const val KEY_SYNCED_TRIAL_USED = "synced_trial_used"
private const val KEY_SYNCED_TRIAL_ENDS = "synced_trial_ends_at_ms"
private const val KEY_ACTIVATION_ID = "activation_id"
private const val KEY_BLOCKED_REASON = "key_blocked_reason"
private const val KEY_BLOCKED_KEY_HASH = "key_blocked_key_hash"
private const val KEY_CLAIM_PENDING = "claim_pending"
private const val KEY_LAST_ATTEMPT = "activation_last_attempt_ms"
private const val KEY_LAST_CHECK = "activation_last_check_ms"
private const val KEY_SERVER_VALID_UNTIL = "key_server_valid_until_ms"
private const val KEY_PLAN = "key_plan"
private const val KEY_SYNCED_PLAN = "synced_plan"
private const val KEY_CANCEL_AT_PERIOD_END = "key_cancel_at_period_end"
private const val KEY_SYNCED_CANCEL_AT_PERIOD_END =
    "synced_cancel_at_period_end"
private const val KEY_SYNC_VERSION = "key_sync_version"
private const val KEY_PENDING_CHANGE_ID = "pending_change_id"
private const val KEY_PENDING_CHANGE_ACTION = "pending_change_action"
private const val KEY_PENDING_CHANGE_KEY_HASH = "pending_change_key_hash"
private const val KEY_CANCELLED_GRANT_PLAN = "cancelled_grant_plan"
private const val KEY_CANCELLED_GRANT_TIER = "cancelled_grant_tier"
private const val KEY_CANCELLED_GRANT_EXPIRES =
    "cancelled_grant_expires_at_ms"
private const val GRACE_MS: Long = 7L * 24 * 60 * 60 * 1000

@Suppress("TooManyFunctions", "LargeClass")
object LicenseStore {

    private var prefs: SharedPreferences? = null
    private var facts: LicenseFacts = LicenseFacts()
    private var installedKey: String? = null
    private var activationId: String? = null
    private var claimPending: Boolean = false
    private var lastAttemptMs: Long = 0L
    private var lastCheckMs: Long = 0L

    // The last server `sync_version` applied for the
    // installed key (Kristin 2026-12-18); null until a check
    // names one. Sent back on the next round so the server
    // knows whether this phone has seen the latest change.
    private var syncVersionStored: Long? = null

    // The persisted block, keyed to the refused key's hash so
    // removing and re-adding the same key offline cannot
    // unblock it; only a successful claim clears it.
    private var blockedReasonStored: String? = null
    private var blockedKeyHash: String? = null

    // A two-phase change this phone has seen and applied
    // but whose explicit ack has not landed yet. Persisted
    // so a restart / lost ack retries instead of stranding
    // this phone under an intent the server then times out.
    // A pending cancellation / refund is never stored here:
    // only the Remove round confirms those (Kristin
    // 2026-12-19), so a check that merely sees one owes
    // the server nothing.
    private var pendingChangeStored: PendingLicenseChange? = null
    private var pendingChangeKeyHash: String? = null

    // A website cancellation/refund waiting for Remove on
    // this phone (24-hour window, Kristin 2026-12-22). Learned
    // only at existing explicit check moments and persisted
    // for display; it owes no ack and causes no server contact.
    private var pendingRemoveStored: PendingLicenseChange? = null
    private var pendingRemoveKeyHash: String? = null
    private val pendingRemoveFlow =
        MutableStateFlow<PendingLicenseChange?>(null)

    /** Pending website cancel/refund Remove confirms, if any. */
    val pendingRemoveChange: StateFlow<PendingLicenseChange?>
        get() = pendingRemoveFlow

    /** The effective entitlement (the same flow the gates read). */
    val entitlement: StateFlow<Entitlement> get() = ProEntitlement.state

    /** Loads the persisted facts and publishes the entitlement. */
    fun init(context: Context) {
        val store = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = store
        installedKey = store.getString(KEY_KEY, null)
        activationId = store.getString(KEY_ACTIVATION_ID, null)
        claimPending = store.getBoolean(KEY_CLAIM_PENDING, false)
        lastAttemptMs = store.getLong(KEY_LAST_ATTEMPT, 0L)
        lastCheckMs = store.getLong(KEY_LAST_CHECK, 0L)
        syncVersionStored = store.getLong(KEY_SYNC_VERSION, -1L)
            .takeIf { it >= 0L && installedKey != null }
        blockedReasonStored = store.getString(KEY_BLOCKED_REASON, null)
            ?.takeIf { it in BLOCKED_REASONS }
        blockedKeyHash = store.getString(KEY_BLOCKED_KEY_HASH, null)
            ?: installedKey?.takeIf { blockedReasonStored != null }
                ?.let { keyHash(it) }
        pendingChangeKeyHash = store.getString(KEY_PENDING_CHANGE_KEY_HASH, null)
        pendingChangeStored = store.getString(KEY_PENDING_CHANGE_ID, null)
            ?.let { id ->
                store.getString(KEY_PENDING_CHANGE_ACTION, null)?.let { action ->
                    PendingLicenseChange(id, action, action == "refund")
                }
            }?.takeIf {
                installedKey != null &&
                    keyHash(installedKey!!) == pendingChangeKeyHash &&
                    // A cancel / refund ack persisted by an
                    // older build is dropped, never retried:
                    // only Remove confirms those now.
                    !isRemoveConfirmedAction(it.action)
            }
        pendingRemoveKeyHash =
            store.getString(KEY_PENDING_REMOVE_KEY_HASH, null)
        pendingRemoveStored = loadPendingRemove(
            store,
            installedKey?.let { keyHash(it) },
            pendingRemoveKeyHash,
        )
        val keyCancelled = installedKey != null &&
            store.getBoolean(KEY_CANCEL_AT_PERIOD_END, false)
        val syncedCancelled =
            store.getBoolean(KEY_SYNCED_CANCEL_AT_PERIOD_END, false)
        val claims = installedKey
            ?.let { LicenseKey.verify(it) as? LicenseKey.Result.Valid }
            ?.claims
        facts = LicenseFacts(
            keyTier = claims?.tier,
            keyExpiresAtMs = claims?.expiresAtMs,
            keyPlan = store.getString(KEY_PLAN, null)
                ?.takeIf { installedKey != null },
            trialStartedAtMs = store.getLong(KEY_TRIAL_STARTED, 0L)
                .takeIf { it > 0L },
            syncedPro = store.getBoolean(KEY_SYNCED_PRO, false),
            syncedCloud = store.getBoolean(KEY_SYNCED_CLOUD, false),
            syncedExpiresAtMs = store.getLong(KEY_SYNCED_EXPIRES, 0L)
                .takeIf { it > 0L },
            syncedPlan = store.getString(KEY_SYNCED_PLAN, null),
            syncedTrialUsed = store.getBoolean(KEY_SYNCED_TRIAL_USED, false),
            syncedTrialEndsAtMs = store.getLong(KEY_SYNCED_TRIAL_ENDS, 0L)
                .takeIf { it > 0L },
            // A block only ever applies to the key it refused.
            keyBlockedReason = blockedReasonStored
                ?.takeIf { installedKey != null && keyHash(installedKey!!) == blockedKeyHash },
            keyServerValidUntilMs = store.getLong(KEY_SERVER_VALID_UNTIL, 0L)
                .takeIf { it > 0L },
            keyCancelAtPeriodEnd = keyCancelled,
            syncedCancelAtPeriodEnd = syncedCancelled,
            cancelledGrantPlan = store.getString(
                KEY_CANCELLED_GRANT_PLAN,
                null,
            )?.takeIf { it == "monthly" || it == "annual" },
            cancelledGrantTier = store.getString(
                KEY_CANCELLED_GRANT_TIER,
                null,
            )?.takeIf {
                it == com.relay.sms.domain.licensing.TIER_PRO ||
                    it == com.relay.sms.domain.licensing.TIER_CLOUD
            },
            cancelledGrantExpiresAtMs = store.getLong(
                KEY_CANCELLED_GRANT_EXPIRES,
                0L,
            ).takeIf { it > 0L },
            maxSeenMs = store.getLong(KEY_MAX_SEEN, 0L),
        )
        publish()
    }

    /** The installed key, masked for display; null when none is stored. */
    fun maskedKey(): String? = installedKey?.let { maskedKeyFor(it) }

    /** [key] masked for display (last 4 only), e.g. the deep-link confirm. */
    fun maskedKeyFor(key: String): String =
        if (key.length <= 8) "••••" else "••••" + key.takeLast(4)

    /**
     * Verifies and, if genuine, installs [key]. Returns the verification
     * result either way so the screen can explain a refusal. A genuine
     * but expired key is installed too — the entitlement simply grants
     * nothing and the status line says expired.
     *
     * Installing marks the server claim pending: the caller
     * ([LicenseActivationSync]) claims immediately when online,
     * and an offline install is claimed opportunistically
     * later. Re-entering the SAME key the server blocked does
     * not clear the block locally — only a successful claim
     * does — so a superseded phone cannot unblock itself by
     * staying offline. A different key starts unblocked.
     * A legacy `RLY-…` key installs as [LicenseKey.Result.NeedsServer]:
     * stored, granting nothing, until the claim exchanges it
     * for a signed key.
     */
    fun activate(key: String): LicenseKey.Result {
        val trimmed = key.trim()
        val result = LicenseKey.verify(trimmed)
        val claims = (result as? LicenseKey.Result.Valid)?.claims
        if (claims == null && !LicenseKey.isServerKey(trimmed)) return result
        val sameKey = trimmed == installedKey
        installedKey = trimmed
        claimPending = true
        // Re-adding a key over a retained cancelled grant is
        // the renew path (Kristin 2026-12-19). The grant is
        // kept as a fallback until the claim answers — then
        // it clears either way (renewed: cancel false; still
        // cancelled: the key carries the cancelled state). Until
        // that verdict, the card keeps showing the cancelled
        // plan rather than claiming auto-renewal the server
        // has not confirmed.
        val retainedGrant = facts.cancelledGrantPlan != null &&
            facts.cancelledGrantExpiresAtMs != null
        facts = facts.copy(
            keyTier = claims?.tier,
            keyExpiresAtMs = claims?.expiresAtMs,
            // A different key's plan is unknown until its claim
            // answers; the same key keeps the plan it had, and
            // a renew re-add keeps the cancelled plan's label.
            keyPlan = facts.keyPlan.takeIf { sameKey }
                ?: facts.cancelledGrantPlan.takeIf { retainedGrant },
            // The block survives removal + re-adding the same
            // key; a different key starts unblocked (the stored
            // block still waits if the refused key returns).
            keyBlockedReason = blockedReasonStored
                .takeIf { keyHash(trimmed) == blockedKeyHash },
            keyServerValidUntilMs = facts.keyServerValidUntilMs.takeIf { sameKey },
            keyCancelAtPeriodEnd = (facts.keyCancelAtPeriodEnd && sameKey) ||
                retainedGrant,
        )
        val editor = prefs?.edit()
            ?.putString(KEY_KEY, installedKey)
            ?.putBoolean(KEY_CLAIM_PENDING, true)
        if (!sameKey) {
            pendingChangeStored = null
            pendingChangeKeyHash = null
            pendingRemoveStored = null
            pendingRemoveKeyHash = null
            editor?.remove(KEY_PENDING_CHANGE_ID)
            editor?.remove(KEY_PENDING_CHANGE_ACTION)
            editor?.remove(KEY_PENDING_CHANGE_KEY_HASH)
            editor?.remove(KEY_PENDING_REMOVE_ID)
            editor?.remove(KEY_PENDING_REMOVE_ACTION)
            editor?.remove(KEY_PENDING_REMOVE_EXPIRES)
            editor?.remove(KEY_PENDING_REMOVE_KEY_HASH)
            // A different key's record version is unknown
            // until its own claim answers.
            syncVersionStored = null
            editor?.remove(KEY_SERVER_VALID_UNTIL)
            editor?.remove(KEY_SYNC_VERSION)
            // Persist the seeded cancelled plan (renew
            // re-add) so a restart before the claim verdict
            // does not lose it; otherwise clear both.
            if (facts.keyPlan != null) {
                editor?.putString(KEY_PLAN, facts.keyPlan)
            } else {
                editor?.remove(KEY_PLAN)
            }
            editor?.putBoolean(
                KEY_CANCEL_AT_PERIOD_END,
                facts.keyCancelAtPeriodEnd,
            )
        }
        editor?.apply()
        publish()
        return if (claims != null) result else LicenseKey.Result.NeedsServer
    }

    /**
     * Removes the installed key locally after the server
     * acknowledged the Remove round (Kristin 2026-12-18 —
     * no silent offline removal), applying that round's
     * verdict (Kristin 2026-12-19): when it confirms a
     * monthly/annual cancellation — a pending cancellation
     * just applied, or an already-cancelled record — the
     * key and activation are gone but the paid period is
     * retained as a cancelled grant, so Pro stays until
     * expiry and the hub syncs that grant to linked
     * devices. A normal remove, a refund, or a blocked
     * verdict retains nothing and clears any earlier grant.
     * [clearSyncedGrant] is set on the hub, where a synced
     * grant can only be stale from a former client-mode
     * life and must not resurrect Pro after removal; a
     * linked device removing a legacy key keeps the grant
     * its hub sent. Returns false when no key was installed
     * (or a different key replaced it mid-flight).
     */
    fun removeKeyAfterRelease(
        outcome: ActivationOutcome,
        forKey: String,
        clearSyncedGrant: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (installedKey != forKey) return false
        val grant = cancelledGrantFromRemove(
            outcome = outcome,
            nowMs = nowMs,
            fallbackPlan = facts.keyPlan,
            fallbackTier = facts.keyTier,
            fallbackExpiresAtMs = maxOf(
                facts.keyExpiresAtMs ?: 0L,
                facts.keyServerValidUntilMs ?: 0L,
            ).takeIf { it > 0L },
            fallbackCancelAtPeriodEnd = facts.keyCancelAtPeriodEnd,
        )
        removeKeyInternal(
            grant = grant,
            clearSyncedGrant = clearSyncedGrant,
        )
        return true
    }

    /**
     * Removes the installed key locally with no server
     * verdict: a server-rejected legacy key being dropped.
     * A retained cancelled grant survives that drop (the
     * wrong key was never the grant's source); every other
     * removal goes through [removeKeyAfterRelease]. Returns
     * the removed key and this install's activation id;
     * null when no key was installed.
     */
    fun removeKey(): Pair<String, String?>? {
        val removed = installedKey ?: return null
        val grant = facts.cancelledGrantPlan?.let { plan ->
            facts.cancelledGrantExpiresAtMs?.let { expires ->
                CancelledSubscriptionGrant(
                    plan = plan,
                    tier = facts.cancelledGrantTier
                        ?: com.relay.sms.domain.licensing.TIER_PRO,
                    expiresAtMs = expires,
                )
            }
        }
        removeKeyInternal(grant = grant, clearSyncedGrant = false)
        return removed to activationId
    }

    private fun removeKeyInternal(
        grant: CancelledSubscriptionGrant?,
        clearSyncedGrant: Boolean,
    ) {
        installedKey = null
        claimPending = false
        lastCheckMs = 0L
        syncVersionStored = null
        pendingChangeStored = null
        pendingChangeKeyHash = null
        pendingRemoveStored = null
        pendingRemoveKeyHash = null
        facts = facts.copy(
            keyTier = null,
            keyExpiresAtMs = null,
            keyPlan = null,
            keyBlockedReason = null,
            keyServerValidUntilMs = null,
            keyCancelAtPeriodEnd = false,
            cancelledGrantPlan = grant?.plan,
            cancelledGrantTier = grant?.tier,
            cancelledGrantExpiresAtMs = grant?.expiresAtMs,
            syncedPro = if (clearSyncedGrant) false else facts.syncedPro,
            syncedCloud = if (clearSyncedGrant) false else facts.syncedCloud,
            syncedExpiresAtMs = if (clearSyncedGrant) {
                null
            } else {
                facts.syncedExpiresAtMs
            },
            syncedPlan = if (clearSyncedGrant) null else facts.syncedPlan,
            syncedCancelAtPeriodEnd = if (clearSyncedGrant) {
                false
            } else {
                facts.syncedCancelAtPeriodEnd
            },
        )
        // The stored block is kept, keyed to this key's hash:
        // re-adding the same key must not unblock it offline.
        val editor = prefs?.edit()
            ?.remove(KEY_KEY)
            ?.remove(KEY_PLAN)
            ?.remove(KEY_SERVER_VALID_UNTIL)
            ?.remove(KEY_CANCEL_AT_PERIOD_END)
            ?.remove(KEY_SYNC_VERSION)
            ?.remove(KEY_PENDING_CHANGE_ID)
            ?.remove(KEY_PENDING_CHANGE_ACTION)
            ?.remove(KEY_PENDING_CHANGE_KEY_HASH)
            ?.remove(KEY_PENDING_REMOVE_ID)
            ?.remove(KEY_PENDING_REMOVE_ACTION)
            ?.remove(KEY_PENDING_REMOVE_EXPIRES)
            ?.remove(KEY_PENDING_REMOVE_KEY_HASH)
            ?.putBoolean(KEY_CLAIM_PENDING, false)
            ?.putLong(KEY_LAST_CHECK, 0L)
        if (grant == null) {
            editor?.remove(KEY_CANCELLED_GRANT_PLAN)
            editor?.remove(KEY_CANCELLED_GRANT_TIER)
            editor?.remove(KEY_CANCELLED_GRANT_EXPIRES)
        } else {
            editor?.putString(KEY_CANCELLED_GRANT_PLAN, grant.plan)
            editor?.putString(KEY_CANCELLED_GRANT_TIER, grant.tier)
            editor?.putLong(KEY_CANCELLED_GRANT_EXPIRES, grant.expiresAtMs)
        }
        if (clearSyncedGrant) {
            editor?.putBoolean(KEY_SYNCED_PRO, false)
            editor?.putBoolean(KEY_SYNCED_CLOUD, false)
            editor?.putLong(KEY_SYNCED_EXPIRES, 0L)
            editor?.remove(KEY_SYNCED_PLAN)
            editor?.putBoolean(KEY_SYNCED_CANCEL_AT_PERIOD_END, false)
        }
        editor?.apply()
        publish()
    }

    /** The installed key itself, for the activation request. */
    fun installedKey(): String? = installedKey

    /** Why the server blocked the installed key, or null. */
    val blockedReason: String? get() = facts.keyBlockedReason

    /** True while an install still owes the server its claim. */
    fun claimPending(): Boolean = claimPending && installedKey != null

    /** When the server was last contacted / last answered. */
    fun lastAttemptMs(): Long = lastAttemptMs
    fun lastCheckMs(): Long = lastCheckMs

    /**
     * Prepared change still owing this phone's explicit ack.
     * Never a cancellation or refund: only Remove confirms
     * those, so they are not stored as acks owed at all.
     */
    val pendingChangeAck: PendingLicenseChange?
        get() = pendingChangeStored?.takeIf {
            installedKey != null &&
                keyHash(installedKey!!) == pendingChangeKeyHash &&
                !isRemoveConfirmedAction(it.action)
        }

    /** The last applied server `sync_version`, or null. */
    val syncVersion: Long? get() = syncVersionStored

    /**
     * This install's random activation id, generated once and
     * persisted. Only ever minted on the hub (the caller
     * checks the mode first): a linked device must not claim,
     * so it never needs one.
     */
    fun activationId(): String {
        activationId?.let { return it }
        val generated = UUID.randomUUID().toString()
        activationId = generated
        prefs?.edit()?.putString(KEY_ACTIVATION_ID, generated)?.apply()
        return generated
    }

    /** Records a contact attempt, for the retry throttle. */
    fun markAttempt(nowMs: Long = System.currentTimeMillis()) {
        lastAttemptMs = nowMs
        prefs?.edit()?.putLong(KEY_LAST_ATTEMPT, nowMs)?.apply()
    }

    /** The claimed branch of [applyActivationOutcome]. */
    private fun applyClaimedOutcome(
        outcome: ActivationOutcome.Claimed,
        forKey: String,
        nowMs: Long,
    ) {
        val refreshedKey = outcome.refreshedKey?.trim()
        val refreshed = refreshedKey
            ?.let { LicenseKey.verify(it) as? LicenseKey.Result.Valid }
        // A legacy key the server accepted but could not
        // exchange for a signed key yet grants nothing
        // and stays pending, so a later round picks the
        // signed key up.
        val exchanged = refreshed != null || facts.keyTier != null
        // Store the refreshed key when the license
        // changed — an upgrade / plan change / renewal
        // on the site (plan, tier or expiry moved, or
        // `sync_version` advanced) — never churn the
        // installed key on a routine check that
        // changed nothing (Kristin 2026-12-18).
        if (refreshed != null && refreshedKey != null &&
            shouldStoreRefreshedKey(
                currentTier = facts.keyTier,
                currentExpiresAtMs = facts.keyExpiresAtMs,
                currentPlan = facts.keyPlan,
                storedSyncVersion = syncVersionStored,
                outcome = outcome,
                refreshedTier = refreshed.claims.tier,
                refreshedExpiresAtMs = refreshed.claims.expiresAtMs,
            )
        ) {
            installedKey = refreshedKey
            facts = facts.copy(
                keyTier = refreshed.claims.tier,
                keyExpiresAtMs = refreshed.claims.expiresAtMs,
            )
        }
        // The applied record version only ever moves
        // forward; an older answer never rewinds it.
        outcome.syncVersion?.let { serverVersion ->
            if (syncVersionStored == null || serverVersion > syncVersionStored!!) {
                syncVersionStored = serverVersion
            }
        }
        val validUntil = outcome.serverExpiresAtMs?.let { expires ->
            if (outcome.grace) expires + GRACE_MS else expires
        }
        claimPending = !exchanged
        lastCheckMs = nowMs
        // Two-phase change: record the ack we owe —
        // except a pending cancellation or refund,
        // which only the Remove round confirms
        // (Kristin 2026-12-19). Merely seeing one on
        // a Pro-screen check / claim round stores no
        // ack and deactivates nothing: the website
        // instructs Settings → Relay Pro → Remove,
        // and that explicit removal is the
        // confirmation. Every other prepared action
        // acks as before; one that requires
        // deactivation turns Pro off HERE first, and
        // only the explicit ack that follows lets
        // the server finalize it. An expired /
        // cancelled result undoes that deactivation.
        val result = outcome.changeResult
        if (result != null &&
            pendingChangeStored?.id == result.id
        ) {
            pendingChangeStored = null
            pendingChangeKeyHash = null
        }
        outcome.pendingChange
            ?.takeIf { !isRemoveConfirmedAction(it.action) }
            ?.let { pending ->
                pendingChangeStored = pending
                // Hash the key now installed (a refreshed
                // key may have just replaced forKey
                // above), or the ack lookup would never
                // match it.
                pendingChangeKeyHash =
                    keyHash(installedKey ?: forKey)
            }
        // Pending cancel/refund: display state only. Store it
        // so Relay Pro can say Remove confirms it; clear it
        // when the server names no pending change or a result
        // for it. No ack is owed and nothing deactivates here.
        val pendingRemove = outcome.pendingChange
            ?.takeIf { isRemoveConfirmedAction(it.action) }
        if (pendingRemove != null) {
            pendingRemoveStored = pendingRemove
            pendingRemoveKeyHash = keyHash(installedKey ?: forKey)
        } else if (outcome.pendingChange == null ||
            !isRemoveConfirmedAction(outcome.pendingChange.action) ||
            result?.id == pendingRemoveStored?.id
        ) {
            pendingRemoveStored = null
            pendingRemoveKeyHash = null
        }
        val deactivatedForRefund =
            pendingChangeStored?.requiresDeactivation == true &&
                !isRemoveConfirmedAction(
                    pendingChangeStored?.action,
                )
        if (deactivatedForRefund) {
            blockedReasonStored = "refunded"
            blockedKeyHash = keyHash(forKey)
        } else if (blockedKeyHash == keyHash(forKey)) {
            blockedReasonStored = null
            blockedKeyHash = null
        }
        val clearCancelledGrant =
            exchanged || outcome.cancelAtPeriodEnd == false
        facts = facts.copy(
            keyBlockedReason = if (deactivatedForRefund) "refunded" else null,
            keyServerValidUntilMs = if (deactivatedForRefund) null else validUntil,
            keyPlan = outcome.plan ?: facts.keyPlan,
            // A cancelled renewal keeps Pro until
            // expiry. Renewing names false and clears
            // the cancelled state; still cancelled
            // names true and the cancelled card shows
            // with the key installed; an older server's
            // silence keeps the last known state.
            keyCancelAtPeriodEnd = if (deactivatedForRefund) {
                false
            } else {
                outcome.cancelAtPeriodEnd
                    ?: facts.keyCancelAtPeriodEnd
            },
            // A successful claim makes the key the
            // grant again, so a retained cancelled
            // grant clears — renewed (cancel false
            // clears it outright) or still cancelled
            // (cancel true, the key carries the
            // cancelled state). Kept only while a legacy
            // key still has no signed claims of its
            // own to grant with and the server has
            // not said the cancellation is off.
            cancelledGrantPlan = facts.cancelledGrantPlan
                .takeUnless { clearCancelledGrant },
            cancelledGrantTier = facts.cancelledGrantTier
                .takeUnless { clearCancelledGrant },
            cancelledGrantExpiresAtMs = facts.cancelledGrantExpiresAtMs
                .takeUnless { clearCancelledGrant },
        )
        val editor = prefs?.edit()
            ?.putString(KEY_KEY, installedKey)
        if (blockedReasonStored == null) {
            editor?.remove(KEY_BLOCKED_REASON)
            editor?.remove(KEY_BLOCKED_KEY_HASH)
        } else {
            editor?.putString(KEY_BLOCKED_REASON, blockedReasonStored)
            editor?.putString(KEY_BLOCKED_KEY_HASH, blockedKeyHash)
        }
        if (pendingChangeStored == null) {
            editor?.remove(KEY_PENDING_CHANGE_ID)
            editor?.remove(KEY_PENDING_CHANGE_ACTION)
            editor?.remove(KEY_PENDING_CHANGE_KEY_HASH)
        } else {
            editor?.putString(
                KEY_PENDING_CHANGE_ID,
                pendingChangeStored!!.id,
            )
            editor?.putString(
                KEY_PENDING_CHANGE_ACTION,
                pendingChangeStored!!.action,
            )
            editor?.putString(
                KEY_PENDING_CHANGE_KEY_HASH,
                pendingChangeKeyHash,
            )
        }
        persistPendingRemove(
            editor,
            pendingRemoveStored,
            pendingRemoveKeyHash,
        )
        if (facts.keyPlan != null) {
            editor?.putString(KEY_PLAN, facts.keyPlan)
        }
        if (facts.cancelledGrantPlan == null) {
            editor?.remove(KEY_CANCELLED_GRANT_PLAN)
            editor?.remove(KEY_CANCELLED_GRANT_TIER)
            editor?.remove(KEY_CANCELLED_GRANT_EXPIRES)
        }
        editor
            ?.putBoolean(
                KEY_CANCEL_AT_PERIOD_END,
                facts.keyCancelAtPeriodEnd,
            )
            ?.putBoolean(KEY_CLAIM_PENDING, claimPending)
            ?.putLong(KEY_LAST_CHECK, nowMs)
            ?.putLong(KEY_SERVER_VALID_UNTIL, validUntil ?: 0L)
            ?.putLong(KEY_SYNC_VERSION, syncVersionStored ?: -1L)
            ?.apply()
    }

    /**
     * Applies one server verdict for [forKey]. Ignored when
     * the key changed underneath the request (removed or
     * replaced while it was in flight) — a stale verdict must
     * never block or unblock a different key.
     */
    fun applyActivationOutcome(
        outcome: ActivationOutcome,
        forKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (installedKey != forKey) return
        when (outcome) {
            is ActivationOutcome.Claimed ->
                applyClaimedOutcome(outcome, forKey, nowMs)
            is ActivationOutcome.Blocked -> {
                // Refunded / revoked / superseded: Pro turns
                // off here at once, and the publish below is
                // what pushes the free grant to linked
                // devices over the hub frame (LicenseSync
                // collects every entitlement change).
                claimPending = false
                lastCheckMs = nowMs
                if (outcome.changeResult != null &&
                    pendingChangeStored?.id == outcome.changeResult.id
                ) {
                    pendingChangeStored = null
                    pendingChangeKeyHash = null
                }
                outcome.syncVersion?.let { serverVersion ->
                    if (syncVersionStored == null ||
                        serverVersion > syncVersionStored!!
                    ) {
                        syncVersionStored = serverVersion
                    }
                }
                blockedReasonStored = outcome.reason
                blockedKeyHash = keyHash(forKey)
                pendingRemoveStored = null
                pendingRemoveKeyHash = null
                facts = facts.copy(
                    keyBlockedReason = outcome.reason,
                    keyServerValidUntilMs = null,
                    keyCancelAtPeriodEnd = false,
                    // A refund / revoked / superseded verdict
                    // retains no paid period: any retained
                    // cancelled grant clears with it.
                    cancelledGrantPlan = null,
                    cancelledGrantTier = null,
                    cancelledGrantExpiresAtMs = null,
                )
                prefs?.edit()
                    ?.putString(KEY_BLOCKED_REASON, outcome.reason)
                    ?.putString(KEY_BLOCKED_KEY_HASH, blockedKeyHash)
                    ?.remove(KEY_SERVER_VALID_UNTIL)
                    ?.remove(KEY_CANCEL_AT_PERIOD_END)
                    ?.remove(KEY_CANCELLED_GRANT_PLAN)
                    ?.remove(KEY_CANCELLED_GRANT_TIER)
                    ?.remove(KEY_CANCELLED_GRANT_EXPIRES)
                    ?.remove(KEY_PENDING_CHANGE_ID)
                    ?.remove(KEY_PENDING_CHANGE_ACTION)
                    ?.remove(KEY_PENDING_CHANGE_KEY_HASH)
                    ?.remove(KEY_PENDING_REMOVE_ID)
                    ?.remove(KEY_PENDING_REMOVE_ACTION)
                    ?.remove(KEY_PENDING_REMOVE_EXPIRES)
                    ?.remove(KEY_PENDING_REMOVE_KEY_HASH)
                    ?.putLong(KEY_SYNC_VERSION, syncVersionStored ?: -1L)
                    ?.putBoolean(KEY_CLAIM_PENDING, false)
                    ?.putLong(KEY_LAST_CHECK, nowMs)
                    ?.apply()
            }
            is ActivationOutcome.Rejected -> {
                // Not a block. A legacy key with no offline
                // claims that the server does not know is
                // simply wrong: drop it rather than showing it
                // installed forever. A signed key keeps working
                // offline and is not re-claimed until re-entered.
                if (facts.keyTier == null) {
                    removeKey()
                    return
                }
                claimPending = false
                lastCheckMs = nowMs
                prefs?.edit()
                    ?.putBoolean(KEY_CLAIM_PENDING, false)
                    ?.putLong(KEY_LAST_CHECK, nowMs)
                    ?.apply()
            }
            ActivationOutcome.Unavailable -> Unit
        }
        publish()
    }

    /** Server-claimed trial ending at [expiresAtMs]; start derived
     * from the end, so reinstall restores remaining days only. */
    fun applyServerTrial(expiresAtMs: Long) {
        val startedAtMs = expiresAtMs - TRIAL_LENGTH_MS
        val current = facts.trialStartedAtMs
        if (current != null && current <= startedAtMs) return
        facts = facts.copy(trialStartedAtMs = startedAtMs)
        prefs?.edit()?.putLong(KEY_TRIAL_STARTED, startedAtMs)?.apply()
        publish()
    }

    /** Server says trial already used: record it, offer it no more. */
    fun markTrialAlreadyUsed(nowMs: Long = System.currentTimeMillis()) {
        if (facts.trialStartedAtMs != null) return
        val startedAtMs = nowMs - TRIAL_LENGTH_MS - 1L
        facts = facts.copy(trialStartedAtMs = startedAtMs)
        prefs?.edit()?.putLong(KEY_TRIAL_STARTED, startedAtMs)?.apply()
        publish()
    }

    /** Local trial start; production claims via TrialActivation. */
    fun startTrial(nowMs: Long = System.currentTimeMillis()): Boolean {
        // The hub trial identity wins: a linked device that
        // inherited a used hub trial never starts its own.
        if (facts.trialStartedAtMs != null || facts.syncedTrialUsed) {
            return false
        }
        facts = facts.copy(trialStartedAtMs = nowMs)
        prefs?.edit()?.putLong(KEY_TRIAL_STARTED, nowMs)?.apply()
        publish()
        return true
    }

    /**
     * Applies the entitlement synced from the hub phone over the device
     * link (`license_entitlement` frame). The phone is the source of
     * truth for a linked device; a free grant clears a previous one.
     */
    fun applySynced(
        pro: Boolean,
        cloud: Boolean,
        expiresAtMs: Long?,
        trialUsed: Boolean? = null,
        trialEndsAtMs: Long? = null,
        plan: String? = null,
        grantSource: String? = null,
        cancelAtPeriodEnd: Boolean? = null,
    ) {
        facts = facts.copy(
            syncedPro = pro,
            syncedCloud = cloud && pro,
            syncedExpiresAtMs = expiresAtMs,
            // A named grant source is a current hub speaking
            // plainly: its plan (or its absence) replaces ours.
            // An older hub omits both, so its silence keeps the
            // last-known plan instead of erasing the label.
            syncedPlan = when {
                !pro -> null
                grantSource != null -> plan
                else -> plan ?: facts.syncedPlan
            },
            // Trial identity is sticky: once the hub trial is
            // used it never un-uses, even if a later frame
            // (older hub) omits it.
            syncedTrialUsed = facts.syncedTrialUsed || trialUsed == true,
            syncedTrialEndsAtMs = trialEndsAtMs ?: facts.syncedTrialEndsAtMs,
            // A current hub names this every frame. An older
            // hub omits it: keep the last state only while the
            // same paid subscription grant is still running.
            syncedCancelAtPeriodEnd = when {
                !pro -> false
                cancelAtPeriodEnd != null -> cancelAtPeriodEnd
                grantSource == "trial" -> false
                else -> facts.syncedCancelAtPeriodEnd
            },
            // The hub is the source of truth for a linked
            // device: its free or renewed (not cancelled)
            // grant clears any retained cancelled grant this
            // device recorded in a former hub life, so it
            // cannot outlive the hub's word. A cancelled
            // synced grant needs no local copy — the frame
            // itself carries plan, expiry and the flag.
            cancelledGrantPlan = if (!pro || cancelAtPeriodEnd == false) {
                null
            } else {
                facts.cancelledGrantPlan
            },
            cancelledGrantTier = if (!pro || cancelAtPeriodEnd == false) {
                null
            } else {
                facts.cancelledGrantTier
            },
            cancelledGrantExpiresAtMs = if (
                !pro || cancelAtPeriodEnd == false
            ) {
                null
            } else {
                facts.cancelledGrantExpiresAtMs
            },
        )
        val editor = prefs?.edit()
            ?.putBoolean(KEY_SYNCED_PRO, pro)
            ?.putBoolean(KEY_SYNCED_CLOUD, cloud && pro)
            ?.putLong(KEY_SYNCED_EXPIRES, expiresAtMs ?: 0L)
            ?.putString(KEY_SYNCED_PLAN, facts.syncedPlan)
            ?.putBoolean(KEY_SYNCED_TRIAL_USED, facts.syncedTrialUsed)
            ?.putLong(KEY_SYNCED_TRIAL_ENDS, facts.syncedTrialEndsAtMs ?: 0L)
            ?.putBoolean(
                KEY_SYNCED_CANCEL_AT_PERIOD_END,
                facts.syncedCancelAtPeriodEnd,
            )
        if (facts.cancelledGrantPlan == null) {
            editor?.remove(KEY_CANCELLED_GRANT_PLAN)
            editor?.remove(KEY_CANCELLED_GRANT_TIER)
            editor?.remove(KEY_CANCELLED_GRANT_EXPIRES)
        }
        editor?.apply()
        publish()
    }

    /**
     * Re-evaluates against the clock (call on resume / screen entry).
     * No-op before [init]: publishing the default facts would
     * clobber a live entitlement with FREE.
     */
    fun refresh() {
        if (prefs == null) return
        publish()
    }

    private fun publish() {
        val now = System.currentTimeMillis()
        if (now > facts.maxSeenMs) {
            facts = facts.copy(maxSeenMs = now)
            prefs?.edit()?.putLong(KEY_MAX_SEEN, now)?.apply()
        }
        pendingRemoveFlow.value = pendingRemoveStored?.takeIf {
            installedKey != null &&
                keyHash(installedKey!!) == pendingRemoveKeyHash &&
                (it.expiresAtMs == null || it.expiresAtMs > now)
        }
        ProEntitlement.publish(evaluateEntitlement(facts, now))
    }

    /** SHA-256 of a key, hex — identifies it without storing it twice. */
    private fun keyHash(key: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/** Persisted pending cancel/refund (display only, 24h window). */
private fun loadPendingRemove(
    store: SharedPreferences,
    installedKeyHash: String?,
    pendingKeyHash: String?,
): PendingLicenseChange? =
    store.getString(KEY_PENDING_REMOVE_ID, null)?.let { id ->
        store.getString(KEY_PENDING_REMOVE_ACTION, null)
            ?.let { action ->
                PendingLicenseChange(
                    id = id,
                    action = action,
                    requiresDeactivation = true,
                    expiresAtMs = store.getLong(
                        KEY_PENDING_REMOVE_EXPIRES,
                        0L,
                    ).takeIf { it > 0L },
                )
            }
    }?.takeIf {
        installedKeyHash != null &&
            installedKeyHash == pendingKeyHash &&
            isRemoveConfirmedAction(it.action) &&
            (
                it.expiresAtMs == null ||
                    it.expiresAtMs > System.currentTimeMillis()
                )
    }

private fun persistPendingRemove(
    editor: SharedPreferences.Editor?,
    pending: PendingLicenseChange?,
    pendingKeyHash: String?,
) {
    if (pending == null) {
        editor?.remove(KEY_PENDING_REMOVE_ID)
        editor?.remove(KEY_PENDING_REMOVE_ACTION)
        editor?.remove(KEY_PENDING_REMOVE_EXPIRES)
        editor?.remove(KEY_PENDING_REMOVE_KEY_HASH)
    } else {
        editor?.putString(KEY_PENDING_REMOVE_ID, pending.id)
        editor?.putString(KEY_PENDING_REMOVE_ACTION, pending.action)
        editor?.putLong(
            KEY_PENDING_REMOVE_EXPIRES,
            pending.expiresAtMs ?: 0L,
        )
        editor?.putString(KEY_PENDING_REMOVE_KEY_HASH, pendingKeyHash)
    }
}
