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
import com.relay.sms.domain.licensing.evaluateEntitlement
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
 * trial. Local limitation, documented: with no backend yet,
 * uninstalling/wiping the hub phone resets its local trial
 * record. The durable fix is the backend trial claim in
 * `docs/trial-identity.md` — a privacy-preserving claim tied
 * to the phone/license identity, so a wipe cannot reset it
 * once the backend exists.
 */
object LicenseStore {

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

    // A two-phase change this phone has seen (and, for a
    // refund, already deactivated Pro for) but whose explicit
    // ack has not landed yet. Persisted so a restart / lost
    // ack retries instead of stranding a deactivated phone
    // under an intent the server then times out.
    private var pendingChangeStored: PendingLicenseChange? = null
    private var pendingChangeKeyHash: String? = null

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
                    keyHash(installedKey!!) == pendingChangeKeyHash
            }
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
            maxSeenMs = store.getLong(KEY_MAX_SEEN, 0L),
        )
        publish()
    }

    /** The installed key, masked for display; null when none is stored. */
    fun maskedKey(): String? = installedKey?.let { key ->
        if (key.length <= 8) "••••" else "••••" + key.takeLast(4)
    }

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
        facts = facts.copy(
            keyTier = claims?.tier,
            keyExpiresAtMs = claims?.expiresAtMs,
            // A different key's plan is unknown until its claim
            // answers; the same key keeps the plan it had.
            keyPlan = facts.keyPlan.takeIf { sameKey },
            // The block survives removal + re-adding the same
            // key; a different key starts unblocked (the stored
            // block still waits if the refused key returns).
            keyBlockedReason = blockedReasonStored
                .takeIf { keyHash(trimmed) == blockedKeyHash },
            keyServerValidUntilMs = facts.keyServerValidUntilMs.takeIf { sameKey },
            keyCancelAtPeriodEnd = facts.keyCancelAtPeriodEnd && sameKey,
        )
        val editor = prefs?.edit()
            ?.putString(KEY_KEY, installedKey)
            ?.putBoolean(KEY_CLAIM_PENDING, true)
        if (!sameKey) {
            pendingChangeStored = null
            pendingChangeKeyHash = null
            editor?.remove(KEY_PENDING_CHANGE_ID)
            editor?.remove(KEY_PENDING_CHANGE_ACTION)
            editor?.remove(KEY_PENDING_CHANGE_KEY_HASH)
            // A different key's record version is unknown
            // until its own claim answers.
            syncVersionStored = null
            editor?.remove(KEY_SERVER_VALID_UNTIL)
            editor?.remove(KEY_CANCEL_AT_PERIOD_END)
            editor?.remove(KEY_PLAN)
            editor?.remove(KEY_SYNC_VERSION)
        }
        editor?.apply()
        publish()
        return if (claims != null) result else LicenseKey.Result.NeedsServer
    }

    /**
     * Removes the installed key locally. The caller
     * ([LicenseActivationSync]) releases the server claim
     * FIRST and only calls this after the server
     * acknowledges (Kristin 2026-12-18 — no silent offline
     * removal); the one other caller is a server-rejected
     * legacy key being dropped. Returns the removed key and
     * this install's activation id; null when no key was
     * installed. The trial / synced grant and the activation
     * id (per install) are untouched.
     */
    fun removeKey(): Pair<String, String?>? {
        val removed = installedKey ?: return null
        installedKey = null
        claimPending = false
        lastCheckMs = 0L
        syncVersionStored = null
        pendingChangeStored = null
        pendingChangeKeyHash = null
        facts = facts.copy(
            keyTier = null,
            keyExpiresAtMs = null,
            keyPlan = null,
            keyBlockedReason = null,
            keyServerValidUntilMs = null,
            keyCancelAtPeriodEnd = false,
        )
        // The stored block is kept, keyed to this key's hash:
        // re-adding the same key must not unblock it offline.
        prefs?.edit()
            ?.remove(KEY_KEY)
            ?.remove(KEY_PLAN)
            ?.remove(KEY_SERVER_VALID_UNTIL)
            ?.remove(KEY_CANCEL_AT_PERIOD_END)
            ?.remove(KEY_SYNC_VERSION)
            ?.remove(KEY_PENDING_CHANGE_ID)
            ?.remove(KEY_PENDING_CHANGE_ACTION)
            ?.remove(KEY_PENDING_CHANGE_KEY_HASH)
            ?.putBoolean(KEY_CLAIM_PENDING, false)
            ?.putLong(KEY_LAST_CHECK, 0L)
            ?.apply()
        publish()
        return removed to activationId
    }

    /** The installed key itself, for the activation request. */
    fun installedKey(): String? = installedKey

    /** Why the server blocked the installed key, or null. */
    fun blockedReason(): String? = facts.keyBlockedReason

    /** True while an install still owes the server its claim. */
    fun claimPending(): Boolean = claimPending && installedKey != null

    /** When the server was last contacted / last answered. */
    fun lastAttemptMs(): Long = lastAttemptMs
    fun lastCheckMs(): Long = lastCheckMs

    /** Prepared change still owing this phone's explicit ack. */
    val pendingChangeAck: PendingLicenseChange?
        get() = pendingChangeStored?.takeIf {
            installedKey != null &&
                keyHash(installedKey!!) == pendingChangeKeyHash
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
            is ActivationOutcome.Claimed -> {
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
                // Two-phase change: record the ack we owe. A
                // refund deactivates Pro HERE first; only the
                // explicit ack that follows lets the server
                // finalize and send the money. An expired /
                // cancelled result undoes that deactivation.
                val result = outcome.changeResult
                if (result != null &&
                    pendingChangeStored?.id == result.id
                ) {
                    pendingChangeStored = null
                    pendingChangeKeyHash = null
                }
                outcome.pendingChange?.let { pending ->
                    pendingChangeStored = pending
                    // Hash the key now installed (a refreshed key
                    // may have just replaced forKey above), or
                    // the ack lookup would never match it.
                    pendingChangeKeyHash =
                        keyHash(installedKey ?: forKey)
                }
                val deactivatedForRefund =
                    pendingChangeStored?.requiresDeactivation == true
                if (deactivatedForRefund) {
                    blockedReasonStored = "refunded"
                    blockedKeyHash = keyHash(forKey)
                } else if (blockedKeyHash == keyHash(forKey)) {
                    blockedReasonStored = null
                    blockedKeyHash = null
                }
                facts = facts.copy(
                    keyBlockedReason = if (deactivatedForRefund) "refunded" else null,
                    keyServerValidUntilMs = if (deactivatedForRefund) null else validUntil,
                    keyPlan = outcome.plan ?: facts.keyPlan,
                    // A cancelled renewal keeps the key and Pro
                    // until expiry. Renewing names false and
                    // clears the countdown; an older server's
                    // silence keeps the last known state.
                    keyCancelAtPeriodEnd = if (deactivatedForRefund) {
                        false
                    } else {
                        outcome.cancelAtPeriodEnd
                            ?: facts.keyCancelAtPeriodEnd
                    },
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
                if (facts.keyPlan != null) {
                    editor?.putString(KEY_PLAN, facts.keyPlan)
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
                facts = facts.copy(
                    keyBlockedReason = outcome.reason,
                    keyServerValidUntilMs = null,
                    keyCancelAtPeriodEnd = false,
                )
                prefs?.edit()
                    ?.putString(KEY_BLOCKED_REASON, outcome.reason)
                    ?.putString(KEY_BLOCKED_KEY_HASH, blockedKeyHash)
                    ?.remove(KEY_SERVER_VALID_UNTIL)
                    ?.remove(KEY_CANCEL_AT_PERIOD_END)
                    ?.remove(KEY_PENDING_CHANGE_ID)
                    ?.remove(KEY_PENDING_CHANGE_ACTION)
                    ?.remove(KEY_PENDING_CHANGE_KEY_HASH)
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

    /**
     * Starts the free trial if it has never run on this install.
     * Returns true when the trial is now running (or already was).
     */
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
        )
        prefs?.edit()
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
            ?.apply()
        publish()
    }

    /**
     * The grant this device sends to linked devices: its own Pro/Cloud
     * state and when it ends. A trial on the phone grants Pro to linked
     * devices too — the trial is of the whole product.
     */
    fun syncedGrant(): Triple<Boolean, Boolean, Long?> {
        val current = ProEntitlement.current
        return Triple(current.pro, current.cloud, current.expiresAtMs)
    }

    /** This hub's trial identity, for the synced grant frame. */
    fun trialIdentity(): Pair<Boolean, Long?> =
        ProEntitlement.current.trialUsed to
            ProEntitlement.current.trialEndsAtMs

    /** Re-evaluates against the clock (call on resume / screen entry). */
    fun refresh() = publish()

    private fun publish() {
        val now = System.currentTimeMillis()
        if (now > facts.maxSeenMs) {
            facts = facts.copy(maxSeenMs = now)
            prefs?.edit()?.putLong(KEY_MAX_SEEN, now)?.apply()
        }
        ProEntitlement.publish(evaluateEntitlement(facts, now))
    }

    /** SHA-256 of a key, hex — identifies it without storing it twice. */
    private fun keyHash(key: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** The server's post-expiry grace window (7 days). */
    private const val GRACE_MS: Long = 7L * 24 * 60 * 60 * 1000
}
