/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.mms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.CarrierConfigManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import com.relay.sms.core.mms.MmsSizePolicy
import com.relay.sms.domain.mms.MmsPayloadBudgetProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads the SENDING subscription's carrier-configured MMS maximum
 * from Android and turns it into Relay's plain-MMS payload budget
 * ([MmsSizePolicy]).
 *
 * Sources, in order:
 * 1. `SmsManager.getCarrierConfigValues()` for the subscription —
 *    the MMS-only config bundle Android maintains for SMS apps,
 *    keyed by [SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE]
 *    (`maxMessageSize`, bytes; Android's own 300 KiB default is
 *    treated as unknown by [MmsSizePolicy], not as a factual
 *    carrier number).
 * 2. `CarrierConfigManager.getConfigForSubId()` with
 *    [CarrierConfigManager.KEY_MMS_MAX_MESSAGE_SIZE_INT], only when
 *    `READ_PHONE_STATE` is already granted — Relay never asks for a
 *    permission just to size an MMS.
 *
 * Every failure (no telephony feature, SIM-less tablet, denied
 * permission, empty bundle, implausible value) returns the
 * conservative fallback budget. Nothing here touches the network
 * or any Google service; carrier config is on-device telephony
 * data. Results cache per subscription for a minute so staging a
 * multi-photo send does not repeat binder calls, while a SIM or
 * carrier-config change is picked up promptly.
 */
object CarrierMmsLimit {

    private const val CACHE_TTL_MS: Long = 60_000L

    private data class Cached(val budgetBytes: Long, val atMs: Long)

    private val cache = mutableMapOf<Int, Cached>()

    /**
     * Plain-MMS total payload budget (text + attachments) for sends
     * on [subId], or the default SMS subscription when [subId] is
     * null/invalid. Never throws.
     */
    @Synchronized
    fun payloadBudgetBytes(context: Context, subId: Int? = null): Long {
        val effectiveSubId = subId
            ?.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
            ?: runCatching { SubscriptionManager.getDefaultSmsSubscriptionId() }
                .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val now = System.currentTimeMillis()
        cache[effectiveSubId]
            ?.takeIf { now - it.atMs < CACHE_TTL_MS }
            ?.let { return it.budgetBytes }
        val carrierMax = carrierMaxBytes(context, effectiveSubId)
        val budget = MmsSizePolicy.payloadBudgetBytes(carrierMax)
        cache[effectiveSubId] = Cached(budget, now)
        Timber.i(
            "CarrierMmsLimit: sub=%d carrierMax=%s budget=%d",
            effectiveSubId,
            carrierMax?.toString() ?: "unknown",
            budget,
        )
        return budget
    }

    /** The carrier-configured MMS maximum in bytes, or null. */
    private fun carrierMaxBytes(context: Context, subId: Int): Long? =
        smsManagerCarrierMax(context, subId)
            ?: carrierConfigManagerMax(context, subId)

    private fun smsManagerCarrierMax(context: Context, subId: Int): Long? =
        runCatching {
            if (!context.packageManager.hasSystemFeature(
                    PackageManager.FEATURE_TELEPHONY_MESSAGING,
                )
            ) {
                return@runCatching null
            }
            val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            } ?: return@runCatching null
            val manager = when {
                subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID -> base
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    runCatching { base.createForSubscriptionId(subId) }
                        .getOrNull() ?: base
                else -> runCatching {
                    @Suppress("DEPRECATION")
                    SmsManager.getSmsManagerForSubscriptionId(subId)
                }.getOrNull() ?: base
            }
            manager.carrierConfigValues
                ?.takeIf { it.containsKey(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE) }
                ?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE)
                ?.toLong()
                ?.takeIf { it > 0L }
        }.getOrNull()

    private fun carrierConfigManagerMax(context: Context, subId: Int): Long? =
        runCatching {
            if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                return@runCatching null
            }
            if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return@runCatching null
            }
            val manager = context.getSystemService(CarrierConfigManager::class.java)
                ?: return@runCatching null
            manager.getConfigForSubId(subId)
                ?.takeIf {
                    it.containsKey(CarrierConfigManager.KEY_MMS_MAX_MESSAGE_SIZE_INT)
                }
                ?.getInt(CarrierConfigManager.KEY_MMS_MAX_MESSAGE_SIZE_INT)
                ?.toLong()
                ?.takeIf { it > 0L }
        }.getOrNull()
}

/** Hilt-bound [MmsPayloadBudgetProvider]. */
@Singleton
class CarrierMmsLimitProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : MmsPayloadBudgetProvider {
    override fun payloadBudgetBytes(subId: Int?): Long =
        CarrierMmsLimit.payloadBudgetBytes(context, subId)
}
