/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.lostphone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SecurityStore
import com.relay.sms.data.location.LocationResolver
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.lostphone.LostPhoneFix
import com.relay.sms.domain.lostphone.LostPhonePolicy
import com.relay.sms.domain.lostphone.LostPhoneReply
import com.relay.sms.domain.sender.SmsSender
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import timber.log.Timber
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/** Location permission state, for honest setup wording. */
enum class LostPhoneLocationAccess {
    /** Precise + background ("Allow all the time"): a fresh GPS fix can be taken while locked. */
    PRECISE_BACKGROUND,

    /** Precise but while-in-use only: background replies may only get a last-known fix. */
    PRECISE_WHILE_IN_USE,

    /** Approximate only: replies carry a coarse area, stated in the SMS. */
    APPROXIMATE,

    /** No location permission: replies say location is unavailable. */
    NONE,
}

/**
 * Lost phone (Pro) — setup state and the SMS trigger.
 *
 * The trigger runs from `SmsDeliverReceiver` on a cold process: the
 * settings snapshot is read through [AppSettingsSource.hydratedOrNull]
 * (never the unhydrated defaults), the entitlement is the
 * synchronously-published [ProEntitlement], and the phrase verifier
 * comes from [SecurityStore]. A body that cannot be a phrase never
 * pays the PBKDF2 cost ([LostPhonePolicy.couldBePhrase]).
 *
 * On an exact match the receiver writes the carrier text to the
 * system inbox plus a hidden sentinel (no bubble, no notification —
 * the phrase must not sit in the thread list for whoever holds the
 * phone), and this manager sends ONE reply SMS to the sender. The
 * reply goes through [SmsSender], so Diagnostics counts it as the
 * plain SMS segment it is; it creates no thread bubble. Wrong
 * phrases are ordinary texts: stored, notified, never answered.
 *
 * Location comes from [LocationResolver] (Android `LocationManager`
 * only, no Google services): a fresh fix attempt, then the best
 * last-known fix of any age with its age stated in the reply, then a
 * plain unavailable reply. Background precise fixes need
 * `ACCESS_BACKGROUND_LOCATION` on Android 10+; setup says so plainly
 * instead of promising GPS it cannot get.
 */
@Singleton
class LostPhoneManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: AppSettingsSource,
    private val securityStore: SecurityStore,
    private val locationResolver: LocationResolver,
    private val smsSender: SmsSender,
) {

    /** Live setup state (phrase set, last trigger) for the setup screen. */
    val state: Flow<SecurityStore.LostPhoneState> = securityStore.lostPhoneFlow

    fun locationAccess(): LostPhoneLocationAccess {
        val precise = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        val background = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        return when {
            precise && background -> LostPhoneLocationAccess.PRECISE_BACKGROUND
            precise -> LostPhoneLocationAccess.PRECISE_WHILE_IN_USE
            coarse -> LostPhoneLocationAccess.APPROXIMATE
            else -> LostPhoneLocationAccess.NONE
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED

    /** Saves a new phrase verifier. Caller validates strength + confirmation. */
    suspend fun setPhrase(phrase: String) {
        val salt = LostPhonePolicy.newSalt()
        val hash = LostPhonePolicy.hashPhrase(phrase, salt)
        securityStore.setLostPhonePhrase(salt, hash, LostPhonePolicy.PBKDF2_ITERATIONS)
    }

    suspend fun clearPhrase() {
        securityStore.clearLostPhonePhrase()
        setEnabled(false)
    }

    suspend fun setEnabled(enabled: Boolean) {
        settings.update {
            it.copy(security = it.security.copy(lostPhoneEnabled = enabled))
        }
    }

    /**
     * The incoming-SMS branch. Returns true only when [body] is the
     * exact secret phrase AND every gate passes (enabled, Pro, hub,
     * rate limit) — the caller then treats the text as handled
     * (system inbox + hidden sentinel, no bubble/notification) and
     * the reply has been dispatched. Any other outcome returns false
     * and the text flows through the ordinary path untouched.
     *
     * Note the rate-limited exact match also returns false: it is
     * stored as an ordinary text rather than swallowed silently, and
     * no reply goes out. The phrase appearing in the thread in that
     * one case is the honest trade — the alternative is eating a
     * real SMS with no trace.
     */
    suspend fun handleIncoming(address: String, body: String, subId: Int?): Boolean {
        if (!LostPhonePolicy.couldBePhrase(body)) return false
        val snapshot = settings.hydratedOrNull()
        val verifier = securityStore.lostPhoneSnapshot()
        if (snapshot == null || verifier == null || !snapshot.security.lostPhoneEnabled) {
            return false
        }
        val matches = LostPhonePolicy.matches(
            body,
            verifier.salt,
            verifier.hash,
            verifier.iterations,
        )
        val now = System.currentTimeMillis()
        val pastReplies = securityStore.lostPhoneReplyTimes()
        val decision = LostPhonePolicy.decide(
            enabled = snapshot.security.lostPhoneEnabled,
            isPro = ProEntitlement.isPro,
            isClientMode = snapshot.mode == DeviceMode.CLIENT,
            phraseMatches = matches,
            pastReplyTimesMs = pastReplies,
            nowMs = now,
        )
        if (decision != LostPhonePolicy.Decision.REPLY) return false

        val fix = resolveFix()
        val text = LostPhoneReply.format(
            fix = fix,
            nowMs = System.currentTimeMillis(),
            timeLabel = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date()),
            batteryPercent = batteryPercent(),
        )
        // localMessageId -1: no Room row exists for this reply, and
        // SmsSentReceiver ignores negative ids. Diagnostics counts
        // the segment as plain SMS inside SmsSenderImpl.
        val sent = smsSender.send(
            localMessageId = -1L,
            destination = address,
            text = text,
            subId = subId,
        )
        if (sent is Outcome.Failure) {
            Timber.w("LostPhone: reply dispatch failed")
        } else {
            securityStore.recordLostPhoneTrigger(
                atMs = now,
                sender = address,
                replyTimesMs = LostPhonePolicy.pruneReplyTimes(pastReplies, now) + now,
            )
            Timber.i("LostPhone: location reply dispatched")
        }
        return sent !is Outcome.Failure
    }

    private suspend fun resolveFix(): LostPhoneFix? {
        val location = locationResolver.getCurrentLocation(FIX_TIMEOUT_MS)
            ?: locationResolver.lastKnownLocation()
            ?: return null
        return LostPhoneFix(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyMetres = if (location.hasAccuracy()) location.accuracy else null,
            fixTimeMs = location.time,
        )
    }

    private fun batteryPercent(): Int? {
        val manager = context.getSystemService(BatteryManager::class.java) ?: return null
        return manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            .takeIf { it in 0..100 }
    }

    private companion object {
        /** Fresh-fix attempt budget before falling back to last-known. */
        const val FIX_TIMEOUT_MS = 20_000L
    }
}
