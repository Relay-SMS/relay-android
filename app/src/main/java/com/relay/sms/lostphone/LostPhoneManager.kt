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
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.relay.sms.core.result.Outcome
import com.relay.sms.core.result.runCatchingCancellable
import com.relay.sms.data.local.datastore.SecurityStore
import com.relay.sms.data.location.LocationResolver
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.lostphone.LostPhoneFix
import com.relay.sms.domain.lostphone.LostPhonePolicy
import com.relay.sms.domain.lostphone.LostPhoneReply
import com.relay.sms.domain.sender.SmsSender
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 * The same check also runs on a decrypted 1:1 Relay text
 * (`E2eReceiveManager.insertDecryptedText`) and a text-only 1:1 MMS
 * (`TraitementMmsRecu`): texting the phrase from another Relay
 * phone — the phone an owner most likely borrows, a partner's —
 * arrives encrypted, never as the plain SMS this feature was
 * specified around, and a sender app or carrier can likewise turn
 * the text into an MMS. Both arrivals used to render the phrase as
 * an ordinary bubble and never trigger, with no status recorded —
 * indistinguishable from a phrase that never arrived (Kristin's
 * tests, 2026-12-28/29: status line never moved). Groups never
 * trigger: the phrase is a 1:1 command.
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
    // Lazy: E2eSendManager's graph reaches back toward receive-side
    // managers; the reply only needs the gate at trigger time.
    private val e2eSendGate: dagger.Lazy<E2eSendGate>? = null,
) {

    /** Serializes matched-phrase handling: duplicate arrivals
     * (direct + SMS fallback, repair re-feed) must not race the
     * rate-limit read or overwrite a REPLIED status. */
    private val triggerMutex = Mutex()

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
        // PBKDF2 is CPU work; the setup screen calls from the main
        // dispatcher and must not pay it there.
        val hash = withContext(Dispatchers.Default) {
            LostPhonePolicy.hashPhrase(phrase, salt)
        }
        securityStore.setLostPhonePhrase(salt, hash, LostPhonePolicy.PBKDF2_ITERATIONS)
    }

    /**
     * Saves a phrase and (when asked) turns the feature on as one
     * sequence. The enable flag is written FIRST: the two live in
     * different stores, so a process death mid-save can leave either
     * half behind — enabled-without-phrase shows as off in setup and
     * a re-save fixes it, while phrase-without-enabled looks set up
     * and silently never triggers.
     *
     * The whole sequence is [NonCancellable]: the setup screen
     * clears its fields and looks saved the moment Save is tapped,
     * while the real save (two DataStore writes around a PBKDF2) is
     * still running in the view-model scope — backing out of the
     * screen in that window used to cancel it, leaving the OLD
     * phrase (or none) armed while the owner believed the new one
     * was set. A save the user asked for finishes.
     */
    suspend fun savePhrase(phrase: String, enableAfter: Boolean) {
        withContext(NonCancellable) {
            if (enableAfter) setEnabled(true)
            setPhrase(phrase)
        }
    }

    suspend fun clearPhrase() {
        withContext(NonCancellable) {
            securityStore.clearLostPhonePhrase()
            setEnabled(false)
        }
    }

    suspend fun setEnabled(enabled: Boolean) {
        withContext(NonCancellable) {
            settings.update {
                it.copy(security = it.security.copy(lostPhoneEnabled = enabled))
            }
        }
    }

    /**
     * The incoming-SMS branch. Returns true when [body] is the exact
     * secret phrase — the caller then treats the text as handled
     * (system inbox + hidden sentinel, no bubble/notification), so
     * the phrase never sits visible in a thread. The location reply
     * goes out only when every gate passes (enabled, Pro, hub, rate
     * limit); a matched phrase blocked by a gate is still hidden and
     * its outcome is recorded for the setup screen, because the
     * alternative — the secret phrase rendered as an ordinary text
     * with no reply and no explanation — is how Kristin’s first test
     * failed silently (2026-12-28). A body that does not match
     * returns false and flows through the ordinary path untouched:
     * wrong phrases are stored, notified, never answered.
     */
    // One early return per gate (pre-filter, no verifier,
    // no match, gate-blocked) is the readable shape here.
    @Suppress("ReturnCount")
    suspend fun handleIncoming(address: String, body: String, subId: Int?): Boolean {
        if (!LostPhonePolicy.couldBePhrase(body)) return false
        val verifier = securityStore.lostPhoneSnapshot() ?: return false
        // PBKDF2 off the caller's thread: the plain receiver already
        // runs on a background scope, the decrypted-text path may not.
        val matches = withContext(Dispatchers.Default) {
            LostPhonePolicy.matches(
                body,
                verifier.salt,
                verifier.hash,
                verifier.iterations,
            )
        }
        if (!matches) return false
        return triggerMutex.withLock { handleMatched(address, subId) }
    }

    private suspend fun handleMatched(address: String, subId: Int?): Boolean {
        // Matched. From here the phrase is handled no matter what:
        // an unreadable settings store or a failed gate read must
        // fail CLOSED (hidden, outcome recorded), never fall back
        // to rendering the secret as an ordinary text. The settings
        // snapshot is therefore read only now — before this, a null
        // snapshot returned false before the match was even checked.
        val now = System.currentTimeMillis()
        val snapshot = runCatchingCancellable { settings.hydratedOrNull() }
            .onFailure { Timber.w(it, "LostPhone: settings read failed") }
            .getOrNull()
        // Re-evaluate the entitlement against the clock: a process
        // that has been alive across a trial/plan boundary must not
        // answer (or refuse) on a stale publish.
        runCatching { com.relay.sms.licensing.LicenseStore.refresh() }
        // An unreadable reply-time list fails closed as rate
        // limited: the rate bound is what stops a leaked phrase
        // flooding the owner, so unknown history must not read as
        // "no replies yet".
        val pastReplies = runCatchingCancellable { securityStore.lostPhoneReplyTimes() }
            .onFailure { Timber.w(it, "LostPhone: reply-times read failed") }
            .getOrNull()
        val gate = if (pastReplies == null) {
            LostPhonePolicy.AttemptOutcome.RATE_LIMITED
        } else {
            LostPhonePolicy.attemptOutcome(
                // Unreadable settings read as disabled, not as the
                // unhydrated defaults: fail closed, recorded below.
                enabled = snapshot?.security?.lostPhoneEnabled ?: false,
                isPro = ProEntitlement.isPro,
                isClientMode = snapshot?.mode == DeviceMode.CLIENT,
                pastReplyTimesMs = pastReplies,
                nowMs = now,
            )
        }
        if (gate != LostPhonePolicy.AttemptOutcome.REPLIED) {
            // A duplicate/second phrase inside the reply interval
            // after a successful reply is not a failure: say so,
            // instead of overwriting REPLIED with RATE_LIMITED
            // (Kristin, 2026-12-30: first trigger 7:05 PM replied,
            // status then read rate limited).
            val lastReply = pastReplies?.maxOrNull()
            val outcome = if (
                gate == LostPhonePolicy.AttemptOutcome.RATE_LIMITED &&
                lastReply != null &&
                now - lastReply in 0 until LostPhonePolicy.MIN_REPLY_INTERVAL_MS
            ) {
                LostPhonePolicy.AttemptOutcome.ALREADY_REPLIED_RECENTLY
            } else {
                gate
            }
            recordAttempt(now, outcome)
            Timber.i("LostPhone: phrase matched, no reply (%s)", outcome)
            return true
        }

        // The reply can wait on a GPS fix far past the broadcast
        // deadline (the receiver releases goAsync after ~7 s); a
        // bounded partial wakelock keeps the CPU — and this
        // coroutine — alive until the reply is dispatched.
        val wakeLock = acquireWakeLock()
        try {
            val fix = runCatching { resolveFix() }
                .onFailure { Timber.w(it, "LostPhone: location resolve failed") }
                .getOrNull()
            val text = LostPhoneReply.format(
                fix = fix,
                nowMs = System.currentTimeMillis(),
                timeLabel = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date()),
                batteryPercent = runCatching { batteryPercent() }.getOrNull(),
                // Owner's Appearance Maps setting shapes the
                // link (Kristin, 2026-12-31); unreadable
                // settings keep the universal geo: link.
                mapsProvider = snapshot?.smartActions?.mapsProvider
                    ?: com.relay.sms.domain.settings.MapsProvider
                        .SYSTEM_DEFAULT,
            )
            // localMessageId -1: no Room row exists for this reply, and
            // SmsSentReceiver ignores negative ids. Diagnostics counts
            // the segment as plain SMS inside SmsSenderImpl.
            // A throwing sender is a failed send, recorded as such
            // below — never an exception escaping to the caller,
            // which would render the matched phrase as a text.
            val sent = runCatching { sendReply(address, text, subId, now) }
                .onFailure { Timber.w(it, "LostPhone: reply send threw") }
                .getOrNull()
            if (sent == null || sent is Outcome.Failure) {
                Timber.w("LostPhone: reply dispatch failed")
                recordAttempt(now, LostPhonePolicy.AttemptOutcome.SEND_FAILED)
            } else {
                runCatching {
                    securityStore.recordLostPhoneTrigger(
                        atMs = now,
                        sender = address,
                        replyTimesMs = LostPhonePolicy.pruneReplyTimes(
                            pastReplies.orEmpty(),
                            now,
                        ) + now,
                    )
                }.onFailure { Timber.w(it, "LostPhone: trigger record failed") }
                recordAttempt(
                    now,
                    if (fix == null) {
                        LostPhonePolicy.AttemptOutcome.REPLIED_LOCATION_UNAVAILABLE
                    } else {
                        LostPhonePolicy.AttemptOutcome.REPLIED
                    },
                )
                Timber.i("LostPhone: location reply dispatched")
            }
        } finally {
            releaseWakeLock(wakeLock)
        }
        return true
    }

    /**
     * Reply transport: encrypted when the sender is an ENCRYPTED
     * Relay peer, plain SMS otherwise. A plain reply to an E2E
     * peer reads as "peer left Relay" on their phone — one plain
     * text on an old session fires their DEACTIVATED fallback
     * (Kristin, 2026-12-30: partner phone reported she no longer
     * uses Relay and the location text was nowhere visible).
     * Encrypted, the reply lands as an ordinary bubble in the
     * thread they sent the phrase from. Plain stays the route
     * for a borrowed non-Relay phone, and the fallback if the
     * encrypted dispatch fails — a location reply that arrives
     * plain beats silence, and the receive side exempts the
     * reply prefix from deactivation.
     */
    private suspend fun sendReply(
        address: String,
        text: String,
        subId: Int?,
        now: Long,
    ): Outcome<Unit> {
        val gate = e2eSendGate?.get()
        if (gate != null) {
            val decision = runCatching { gate.decideSend(address, text) }.getOrNull()
            if (decision is E2eSendGate.Decision.Encrypted) {
                // Negative, unique per trigger: no Room row tracks
                // this reply, and the fragment-set id derives from
                // the local id — a fixed -1 would make every reply
                // dedupe against the first on the peer.
                val encrypted = gate.sendEncrypted(
                    localMessageId = -now,
                    address = address,
                    body = text,
                    date = now,
                    subId = subId,
                    requestDeliveryReport = false,
                )
                if (encrypted is Outcome.Success) return encrypted
                Timber.w("LostPhone: encrypted reply failed, plain fallback")
            }
        }
        return smsSender.send(
            localMessageId = -1L,
            destination = address,
            text = text,
            subId = subId,
        )
    }

    private suspend fun recordAttempt(
        atMs: Long,
        outcome: LostPhonePolicy.AttemptOutcome,
    ) {
        runCatching { securityStore.recordLostPhoneAttempt(atMs, outcome.name) }
            .onFailure { Timber.w(it, "LostPhone: attempt record failed") }
    }

    private fun acquireWakeLock(): PowerManager.WakeLock? = runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            ?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
    }.onFailure { Timber.w(it, "LostPhone: wakelock acquire failed") }
        .getOrNull()

    private fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
        if (wakeLock == null) return
        runCatching { if (wakeLock.isHeld) wakeLock.release() }
            .onFailure { Timber.w(it, "LostPhone: wakelock release failed") }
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
        /**
         * Fresh-fix attempt budget before falling back to last-known.
         * Kept short: the reply rides a broadcast coroutine the
         * system stops protecting after ~7 s, so a long GPS wait is
         * the difference between a reply and silence on a locked
         * phone. A last-known fix with its age stated beats no reply.
         */
        const val FIX_TIMEOUT_MS = 8_000L

        const val WAKE_LOCK_TAG = "Relay:LostPhone"
        const val WAKE_LOCK_TIMEOUT_MS = 30_000L
    }
}
