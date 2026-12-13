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
 * Exactly these features are Pro (Kristin, 2026-12-11): linking / local
 * sync, Vault, custom categories and smart filters (including custom
 * rules; the built-in categories stay free), PDF export, Safety call /
 * Emergency mode, notes backup / import / export, sticker collections
 * beyond [FREE_STICKER_PACK_LIMIT] packs and custom sticker uploads, and
 * recurring scheduled messages (one-time scheduled messages stay free),
 * category delete-after-24-hours (mark read, mute and delete-all stay free;
 * already-enabled auto-delete keeps running after a lapse),
 * and custom filter rules (built-in spam/basic category filtering
 * stays free; existing rules keep filing after a lapse).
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
    CUSTOM_CATEGORIES,
    PDF_EXPORT,
    SAFETY_EMERGENCY,
    NOTES_BACKUP,
    STICKER_COLLECTIONS,
    RECURRING_SCHEDULED,
    AUTO_DELETE_24H,
}

/** How the current entitlement was obtained. */
enum class EntitlementSource {
    NONE,
    TRIAL,
    LICENSE_KEY,
    SYNCED_FROM_PHONE,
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
    val expiresAtMs: Long? = null,
    val trialEndsAtMs: Long? = null,
    val trialUsed: Boolean = false,
) {
    /** True while the free trial is the thing granting Pro. */
    val onTrial: Boolean get() = pro && source == EntitlementSource.TRIAL

    /** Whether [feature] may be used. Every [ProFeature] needs Pro. */
    fun canUse(feature: ProFeature): Boolean = when (feature) {
        ProFeature.LINKED_DEVICES, ProFeature.VAULT,
        ProFeature.CUSTOM_CATEGORIES, ProFeature.PDF_EXPORT,
        ProFeature.SAFETY_EMERGENCY, ProFeature.NOTES_BACKUP,
        ProFeature.STICKER_COLLECTIONS, ProFeature.RECURRING_SCHEDULED,
        ProFeature.AUTO_DELETE_24H,
        -> pro
    }

    /**
     * Whether one more sticker pack may be added: free up to
     * [FREE_STICKER_PACK_LIMIT] packs, unlimited with Pro. Existing packs
     * are never removed or hidden when Pro lapses — this only gates
     * adding another one.
     */
    fun canAddStickerPack(currentPackCount: Int): Boolean =
        pro || currentPackCount < FREE_STICKER_PACK_LIMIT

    companion object {
        /** The free tier: no Pro, no Cloud. */
        val FREE = Entitlement()
    }
}

/** Sticker packs a free user may keep; the next one needs Pro. */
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
    /** When the trial was started (epoch ms); null = never started. */
    val trialStartedAtMs: Long? = null,
    /** Pro synced from the hub phone, and when that grant expires. */
    val syncedPro: Boolean = false,
    val syncedCloud: Boolean = false,
    val syncedExpiresAtMs: Long? = null,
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
 * Precedence: a valid key wins, then a synced grant, then the trial.
 * Cloud requires Pro — a cloud key grants both (the add-on includes Pro),
 * and a synced cloud flag without pro is ignored rather than trusted.
 */
fun evaluateEntitlement(facts: LicenseFacts, nowMs: Long): Entitlement {
    val now = maxOf(nowMs, facts.maxSeenMs)
    val trialEnds = facts.trialEndsAtMs ?: facts.syncedTrialEndsAtMs
    val trialUsed = facts.trialStartedAtMs != null || facts.syncedTrialUsed
    val keyValid = facts.keyTier != null &&
        (facts.keyExpiresAtMs == null || now < facts.keyExpiresAtMs)
    if (keyValid) {
        return Entitlement(
            pro = true,
            cloud = facts.keyTier == TIER_CLOUD,
            source = EntitlementSource.LICENSE_KEY,
            expiresAtMs = facts.keyExpiresAtMs,
            trialEndsAtMs = trialEnds,
            trialUsed = trialUsed,
        )
    }
    val syncedValid = facts.syncedPro &&
        (facts.syncedExpiresAtMs == null || now < facts.syncedExpiresAtMs)
    if (syncedValid) {
        return Entitlement(
            pro = true,
            cloud = facts.syncedCloud,
            source = EntitlementSource.SYNCED_FROM_PHONE,
            expiresAtMs = facts.syncedExpiresAtMs,
            trialEndsAtMs = trialEnds,
            trialUsed = trialUsed,
        )
    }
    if (trialEnds != null && now < trialEnds) {
        return Entitlement(
            pro = true,
            cloud = false,
            source = EntitlementSource.TRIAL,
            expiresAtMs = trialEnds,
            trialEndsAtMs = trialEnds,
            trialUsed = true,
        )
    }
    return Entitlement(trialEndsAtMs = trialEnds, trialUsed = trialUsed)
}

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
