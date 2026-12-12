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
 * signature is checked again every launch. While no backend public key
 * is embedded (see [LicenseKey]) no key verifies, so nothing here can
 * grant Pro except the trial or a synced grant from the phone.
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

    private var prefs: SharedPreferences? = null
    private var facts: LicenseFacts = LicenseFacts()
    private var installedKey: String? = null

    /** The effective entitlement (the same flow the gates read). */
    val entitlement: StateFlow<Entitlement> get() = ProEntitlement.state

    /** Loads the persisted facts and publishes the entitlement. */
    fun init(context: Context) {
        val store = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = store
        installedKey = store.getString(KEY_KEY, null)
        val claims = installedKey
            ?.let { LicenseKey.verify(it) as? LicenseKey.Result.Valid }
            ?.claims
        facts = LicenseFacts(
            keyTier = claims?.tier,
            keyExpiresAtMs = claims?.expiresAtMs,
            trialStartedAtMs = store.getLong(KEY_TRIAL_STARTED, 0L)
                .takeIf { it > 0L },
            syncedPro = store.getBoolean(KEY_SYNCED_PRO, false),
            syncedCloud = store.getBoolean(KEY_SYNCED_CLOUD, false),
            syncedExpiresAtMs = store.getLong(KEY_SYNCED_EXPIRES, 0L)
                .takeIf { it > 0L },
            syncedTrialUsed = store.getBoolean(KEY_SYNCED_TRIAL_USED, false),
            syncedTrialEndsAtMs = store.getLong(KEY_SYNCED_TRIAL_ENDS, 0L)
                .takeIf { it > 0L },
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
     */
    fun activate(key: String): LicenseKey.Result {
        val result = LicenseKey.verify(key)
        if (result is LicenseKey.Result.Valid) {
            installedKey = key.trim()
            facts = facts.copy(
                keyTier = result.claims.tier,
                keyExpiresAtMs = result.claims.expiresAtMs,
            )
            prefs?.edit()?.putString(KEY_KEY, installedKey)?.apply()
            publish()
        }
        return result
    }

    /** Removes the installed key. The trial / synced grant are untouched. */
    fun removeKey() {
        installedKey = null
        facts = facts.copy(keyTier = null, keyExpiresAtMs = null)
        prefs?.edit()?.remove(KEY_KEY)?.apply()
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
    ) {
        facts = facts.copy(
            syncedPro = pro,
            syncedCloud = cloud && pro,
            syncedExpiresAtMs = expiresAtMs,
            // Trial identity is sticky: once the hub trial is
            // used it never un-uses, even if a later frame
            // (older hub) omits it.
            syncedTrialUsed = facts.syncedTrialUsed || trialUsed == true,
            syncedTrialEndsAtMs = trialEndsAtMs ?: facts.syncedTrialEndsAtMs,
        )
        prefs?.edit()
            ?.putBoolean(KEY_SYNCED_PRO, pro)
            ?.putBoolean(KEY_SYNCED_CLOUD, cloud && pro)
            ?.putLong(KEY_SYNCED_EXPIRES, expiresAtMs ?: 0L)
            ?.putBoolean(KEY_SYNCED_TRIAL_USED, facts.syncedTrialUsed)
            ?.putLong(KEY_SYNCED_TRIAL_ENDS, facts.syncedTrialEndsAtMs ?: 0L)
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
}
