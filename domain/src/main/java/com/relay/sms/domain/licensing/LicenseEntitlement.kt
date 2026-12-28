/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.licensing

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Barebones licensing — the entitlement model shared by every gate.
 *
 * Exactly these features are Pro (Kristin, 2026-12-11; category
 * organizing widened 2026-12-14): linking / local
 * sync, Vault, organizing categories and smart filters — assigning,
 * creating, renaming, reordering or editing ANY category, built-in
 * or custom, plus custom filter rules (the built-in smart-filter
 * tabs themselves stay free: they show, file and can be selected,
 * and the master Show-categories toggle turns them all on or off;
 * see [CategoryOrganizationPolicy]), PDF export, Safety call /
 * Emergency mode, notes backup / import / export, sticker packs beyond
 * [FREE_STICKER_PACK_LIMIT] installed and creating custom sticker packs
 * (own ZIP / image collection / picked images; Signal and Telegram
 * imports and packs received from Relay users stay free), and
 * recurring scheduled messages (one-time scheduled messages stay free),
 * category delete-after-24-hours (mark read, mute and delete-all stay free;
 * lost-phone location reply by secret-phrase SMS,
 * already-enabled auto-delete keeps running after a lapse),
 * and custom filter rules (built-in spam/basic category filtering
 * stays free; existing rules are kept but disabled after a lapse,
 * delete-only).
 * Everything else — end-to-end encryption, HD media, basic (.smsbk)
 * backup, smart actions, chat colors, basic spam filtering, one-time
 * scheduling — is free and must never be gated; [ProFeature] is the
 * complete list, so a feature not named here cannot be gated by accident.
 *
 * Cloud is a separate add-on tier on top of Pro (multi-device sync over
 * the internet). It is modelled here so the license screen and the sync
 * frame can carry it, but no Cloud service exists yet: the UI shows the
 * Cloud section disabled once Pro is active, and nothing in the app
 * reads [Entitlement.cloud] to enable behaviour.
 */
enum class ProFeature {
    LINKED_DEVICES,
    VAULT,

    // Organizing ANY category (built-in or custom) and authoring
    // custom filter rules; shown to users as "Organizing
    // categories". The enum name predates the 2026-12-14 widening
    // from custom-only and is kept to avoid churn.
    CUSTOM_CATEGORIES,
    PDF_EXPORT,
    SAFETY_EMERGENCY,
    NOTES_BACKUP,
    STICKER_COLLECTIONS,
    RECURRING_SCHEDULED,
    AUTO_DELETE_24H,
    LOST_PHONE,
}

/** How the current entitlement was obtained. */
enum class EntitlementSource {
    NONE,
    TRIAL,
    LICENSE_KEY,
    SYNCED_FROM_PHONE,

    /**
     * A monthly/annual subscription whose cancellation was
     * confirmed by removing the key (Kristin 2026-12-19):
     * the key and activation are gone from this device, but
     * the paid period still runs, so Pro stays until expiry.
     * Re-adding the key (renewing) replaces this grant.
     */
    CANCELLED_SUBSCRIPTION,
}

/**
 * The effective entitlement at a moment in time. [expiresAtMs] is null for
 * a lifetime license (and for the free tier); [trialEndsAtMs] is set while
 * a trial is running or after it ended, so the UI can say which.
 */
data class Entitlement(
    val pro: Boolean = false,
    val cloud: Boolean = false,
    val source: EntitlementSource = EntitlementSource.NONE,
    /** Server plan label (`lifetime` / `annual` / `monthly` /
     *  `lifetime_cloud` / `beta`); null until the server verdict
     *  or a synced grant names it. Display only — [expiresAtMs]
     *  is what evaluation trusts. */
    val plan: String? = null,
    val expiresAtMs: Long? = null,
    val trialEndsAtMs: Long? = null,
    val trialUsed: Boolean = false,
    /**
     * Why the server last refused this device's key claim
     * (superseded / replaced / revoked / refunded / expired),
     * or null. The key grants nothing while set; only a
     * successful re-activation claim clears it. A trial or a
     * grant synced from the hub is a separate grant and is
     * not cancelled by it.
     */
    val keyBlockedReason: String? = null,
    /**
     * Monthly/annual renewal was cancelled, but the paid
     * period is still running (Kristin 2026-12-19). Pro
     * remains active until [expiresAtMs]. The key may still
     * be installed (a legacy state, renewed by opening this
     * screen after renewing on the website) or may already
     * have been removed to confirm the cancellation, in
     * which case the source is
     * [EntitlementSource.CANCELLED_SUBSCRIPTION] and
     * renewing means re-adding the key.
     */
    val cancelAtPeriodEnd: Boolean = false,
) {
    /** True while the free trial is the thing granting Pro. */
    val onTrial: Boolean get() = pro && source == EntitlementSource.TRIAL

    /**
     * True when an activated license (rather than Free or the trial)
     * grants Pro. A trial synced from the hub arrives as a synced
     * grant whose plan is [PLAN_TRIAL], so the plan is checked too.
     * Beta licenses count as activated here; the entitlement does
     * not distinguish them from paid licenses.
     */
    val hasActivatedLicense: Boolean
        get() = pro && !onTrial && plan != PLAN_TRIAL

    /** Whether [feature] may be used. Every [ProFeature] needs Pro. */
    fun canUse(feature: ProFeature): Boolean = when (feature) {
        ProFeature.LINKED_DEVICES, ProFeature.VAULT,
        ProFeature.CUSTOM_CATEGORIES, ProFeature.PDF_EXPORT,
        ProFeature.SAFETY_EMERGENCY, ProFeature.NOTES_BACKUP,
        ProFeature.STICKER_COLLECTIONS, ProFeature.RECURRING_SCHEDULED,
        ProFeature.AUTO_DELETE_24H, ProFeature.LOST_PHONE,
        -> pro
    }

    companion object {
        /** The free tier: no Pro, no Cloud. */
        val FREE = Entitlement()
    }
}

/**
 * Sticker packs usable on Free. More may stay installed (a
 * lapse never deletes a pack) behind the drawer's
 * too-many-packs overlay; Pro is unlimited. Creating a
 * custom pack needs Pro at any count — see
 * [com.relay.sms.domain.stickers.StickerPackAccessPolicy].
 */
const val FREE_STICKER_PACK_LIMIT: Int = 3

/** Length of the free Pro trial, in days. */
const val TRIAL_DAYS: Long = 7L

/** Length of the free Pro trial, in milliseconds. */
const val TRIAL_LENGTH_MS: Long = TRIAL_DAYS * 24L * 60L * 60L * 1000L

/**
 * The raw facts the app persists, before evaluation: a verified license
 * key's claims, the trial start, and an entitlement synced from the hub
 * phone. Kept separate from [Entitlement] so expiry is always evaluated
 * against the current time, never frozen at activation.
 */
data class LicenseFacts(
    /** Tier from a verified key: "pro" or "cloud"; null = no key. */
    val keyTier: String? = null,
    /** Key expiry in epoch ms; null with a key = lifetime. */
    val keyExpiresAtMs: Long? = null,
    /** Plan the server named for the installed key; display only. */
    val keyPlan: String? = null,
    /** When the trial was started (epoch ms); null = never started. */
    val trialStartedAtMs: Long? = null,
    /** Pro synced from the hub phone, and when that grant expires. */
    val syncedPro: Boolean = false,
    val syncedCloud: Boolean = false,
    val syncedExpiresAtMs: Long? = null,
    /** Plan named by the hub's synced grant; display only. */
    val syncedPlan: String? = null,
    /**
     * The hub phone's trial state, synced to linked devices
     * (Kristin 2026-12-12): the hub phone is the main trial
     * identity; desktop/tablet inherit it and never mint a
     * separate trial. [syncedTrialUsed] stays true after the
     * hub trial ends, so a linked device shows "Go Pro" /
     * "Upgrade now", never a fresh "Try Pro free".
     */
    val syncedTrialUsed: Boolean = false,
    val syncedTrialEndsAtMs: Long? = null,
    /**
     * Server refusal persisted for the installed key (see
     * [Entitlement.keyBlockedReason]). Persisted, so a
     * superseded / revoked key cannot grant Pro again just
     * by restarting or staying offline.
     */
    val keyBlockedReason: String? = null,
    /**
     * How long the server last confirmed this key's claim
     * runs (its record expiry, plus the 7-day grace when the
     * server said so). Only ever extends a verified key —
     * a renewal the presented key predates, or the grace
     * window after expiry — never grants on its own.
     */
    val keyServerValidUntilMs: Long? = null,
    /** Server said renewal is cancelled for the installed key. */
    val keyCancelAtPeriodEnd: Boolean = false,
    /** Hub said its paid grant is cancelled at period end. */
    val syncedCancelAtPeriodEnd: Boolean = false,
    /**
     * Retained cancelled-subscription grant (Kristin
     * 2026-12-19): the server confirmed, on the Remove
     * round, that a monthly/annual cancellation applies
     * and the paid period runs to [cancelledGrantExpiresAtMs].
     * Independent of any installed key — the key and its
     * activation were removed to confirm the cancellation,
     * yet Pro (and Cloud, when [cancelledGrantTier] is
     * [TIER_CLOUD]) stays until expiry. Null plan / expiry
     * = no such grant. A normal remove, a refund, or a
     * blocked verdict never creates one.
     */
    val cancelledGrantPlan: String? = null,
    val cancelledGrantTier: String? = null,
    val cancelledGrantExpiresAtMs: Long? = null,
    /**
     * The largest wall-clock time ever observed. Evaluation never uses a
     * time before this, so winding the device clock back cannot stretch
     * a trial or a subscription.
     */
    val maxSeenMs: Long = 0L,
) {
    /** When the trial ends, or null if it was never started. */
    val trialEndsAtMs: Long? get() = trialStartedAtMs?.plus(TRIAL_LENGTH_MS)
}

/**
 * Evaluates [facts] at [nowMs] into the effective [Entitlement]. Pure, so
 * the trial / expiry / clock-rollback rules are unit-tested directly.
 *
 * Precedence: a valid key wins, then a retained cancelled
 * grant, then a synced grant, then the trial. The retained
 * grant outranks a synced one because it is this hub's own
 * server-confirmed state, while a synced grant on a hub can
 * only be stale from a former client-mode life.
 * Cloud requires Pro — a cloud key grants both (the add-on includes Pro),
 * and a synced cloud flag without pro is ignored rather than trusted.
 */
fun evaluateEntitlement(facts: LicenseFacts, nowMs: Long): Entitlement {
    val now = maxOf(nowMs, facts.maxSeenMs)
    val trialEnds = facts.trialEndsAtMs ?: facts.syncedTrialEndsAtMs
    val trialUsed = facts.trialStartedAtMs != null || facts.syncedTrialUsed
    val keyExpiresAtMs = when {
        facts.keyTier == null -> null
        facts.keyExpiresAtMs == null -> null
        else -> maxOf(facts.keyExpiresAtMs, facts.keyServerValidUntilMs ?: 0L)
    }
    val keyValid = facts.keyTier != null && facts.keyBlockedReason == null &&
        (keyExpiresAtMs == null || now < keyExpiresAtMs)
    val cancelledGrantPlanValid =
        facts.cancelledGrantPlan == "monthly" ||
            facts.cancelledGrantPlan == "annual"
    val cancelledGrantValid = cancelledGrantPlanValid &&
        facts.cancelledGrantExpiresAtMs != null &&
        now < facts.cancelledGrantExpiresAtMs
    val syncedValid = facts.syncedPro &&
        (facts.syncedExpiresAtMs == null || now < facts.syncedExpiresAtMs)
    return when {
        keyValid -> Entitlement(
            pro = true,
            cloud = facts.keyTier == TIER_CLOUD,
            source = EntitlementSource.LICENSE_KEY,
            plan = facts.keyPlan,
            expiresAtMs = keyExpiresAtMs,
            trialEndsAtMs = trialEnds,
            trialUsed = trialUsed,
            keyBlockedReason = facts.keyBlockedReason,
            cancelAtPeriodEnd = facts.keyCancelAtPeriodEnd &&
                (facts.keyPlan == "monthly" || facts.keyPlan == "annual") &&
                keyExpiresAtMs != null,
        )
        cancelledGrantValid -> Entitlement(
            pro = true,
            cloud = facts.cancelledGrantTier == TIER_CLOUD,
            source = EntitlementSource.CANCELLED_SUBSCRIPTION,
            plan = facts.cancelledGrantPlan,
            expiresAtMs = facts.cancelledGrantExpiresAtMs,
            trialEndsAtMs = trialEnds,
            trialUsed = trialUsed,
            keyBlockedReason = facts.keyBlockedReason,
            cancelAtPeriodEnd = true,
        )
        syncedValid -> Entitlement(
            pro = true,
            cloud = facts.syncedCloud,
            source = EntitlementSource.SYNCED_FROM_PHONE,
            plan = facts.syncedPlan,
            expiresAtMs = facts.syncedExpiresAtMs,
            trialEndsAtMs = trialEnds,
            trialUsed = trialUsed,
            keyBlockedReason = facts.keyBlockedReason,
            cancelAtPeriodEnd = facts.syncedCancelAtPeriodEnd &&
                (facts.syncedPlan == "monthly" || facts.syncedPlan == "annual") &&
                facts.syncedExpiresAtMs != null,
        )
        trialEnds != null && now < trialEnds -> Entitlement(
            pro = true,
            cloud = false,
            source = EntitlementSource.TRIAL,
            plan = PLAN_TRIAL,
            expiresAtMs = trialEnds,
            trialEndsAtMs = trialEnds,
            trialUsed = true,
            keyBlockedReason = facts.keyBlockedReason,
        )
        else -> Entitlement(
            trialEndsAtMs = trialEnds,
            trialUsed = trialUsed,
            keyBlockedReason = facts.keyBlockedReason,
        )
    }
}

/** Plan labels the server may name; anything else is not shown. */
val LICENSE_PLANS: Set<String> = setOf(
    "lifetime",
    "annual",
    "monthly",
    "lifetime_cloud",
    "beta",
    "trial",
)

/** The trial's plan label. */
const val PLAN_TRIAL: String = "trial"

/** License-key tier claim for Relay Pro (local sync included). */
const val TIER_PRO: String = "pro"

/** License-key tier claim for the Cloud add-on (includes Pro). */
const val TIER_CLOUD: String = "cloud"

/**
 * Process-wide holder for the effective entitlement, so the data layer's
 * existing paid-gate hook (`CustomCategoryRepository
 * .isCustomCategoriesAllowed`) and any other non-UI gate read the same
 * truth the UI shows. The app's license store is the only writer; it
 * publishes on init and on every change (activation, removal, trial,
 * synced grant). Defaults to free until the store loads — the store is
 * initialised in `Application.onCreate`, before any gate is consulted.
 */
object ProEntitlement {
    private val mutable = MutableStateFlow(Entitlement.FREE)

    /** The current entitlement, for Compose and other collectors. */
    val state: StateFlow<Entitlement> = mutable.asStateFlow()

    /** The current entitlement, synchronously. */
    val current: Entitlement get() = mutable.value

    /** Whether Pro is active right now. */
    val isPro: Boolean get() = mutable.value.pro

    /** Publishes a freshly evaluated entitlement. App store only. */
    fun publish(entitlement: Entitlement) {
        mutable.value = entitlement
    }
}
