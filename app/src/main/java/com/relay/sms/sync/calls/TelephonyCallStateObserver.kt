/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.calls

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import timber.log.Timber
import java.util.concurrent.FutureTask
import javax.inject.Inject

/**
 * The real [CallStateObserver]: a [PhoneStateListener] on the
 * phone's [TelephonyManager], translating callbacks through the
 * pure [CallStateMapper] into [CallEvent]s.
 *
 * ## Why PhoneStateListener, not TelephonyCallback
 *
 * The modern API, `TelephonyCallback` (API 31+), has NO number
 * callback — its `CallStateListener` reports only the state
 * (ringing / off-hook / idle). The incoming number is the whole
 * point of the `incoming_call` frame, and the only API that
 * delivers it is `PhoneStateListener.onCallStateChanged(state,
 * incomingNumber)`. A version-gated hybrid (TelephonyCallback
 * for the state on 31+, PhoneStateListener for the number) would
 * register two listeners and reconcile two event streams for
 * zero benefit: `PhoneStateListener` is deprecated in API 31
 * but still functional on every API level, including the
 * current one. So one listener throughout, with the deprecation
 * suppressed here and justified in this comment — the same
 * pattern as the existing `@Suppress("DEPRECATION")` uses in
 * `MainActivity` and `IncomingSubId`.
 *
 * Lint: the `Deprecated` check is warning-severity and the
 * build does not treat warnings as errors (`warningsAsErrors =
 * false` in `app/build.gradle.kts`), so the suppressed use
 * cannot fail CI's blocking `lintDebug`.
 *
 * ## Permissions
 *
 * Listening needs READ_PHONE_STATE (requested at cold start in
 * `MainActivity`, as a critical SMS permission — the observer
 * reuses that granted state; if it was denied, [start] is a
 * no-op). The NUMBER needs READ_CALL_LOG on top: since Android 9
 * the platform passes an empty number to listeners that lack it
 * (Android 9 behavior changes, "Restrict access to phone
 * numbers"). Without it the observer still reports every
 * transition — just with an empty number. The observer never
 * asks for either permission itself: it runs in the background
 * service, which cannot show a dialog; the Linked devices
 * screen owns the prompts.
 *
 * ## Lifecycle
 *
 * [start] is idempotent; [stop] unregisters and resets the
 * mapper, so a restart never replays a stale call. Both are
 * fail-soft (`runCatching` around the platform calls): a
 * listener failure must never break the server start, and a
 * phone without telephony (a Wi-Fi-only tablet in hub mode)
 * simply produces no events.
 */
@Suppress("DEPRECATION")
@SuppressLint("Deprecated")
class TelephonyCallStateObserver @Inject constructor(
    @ApplicationContext private val context: Context,
) : CallStateObserver {

    private val telephonyManager: TelephonyManager? = runCatching {
        context.getSystemService<TelephonyManager>()
    }.getOrNull()

    private val mapper = CallStateMapper()

    private val _events = MutableSharedFlow<CallEvent>(extraBufferCapacity = 16)

    override val events: SharedFlow<CallEvent> = _events.asSharedFlow()

    private var startCount = 0
    private var listening = false

    /**
     * The platform callback, shared by every construction path
     * ([buildListener]): translates the raw state int to the
     * mapper's enum (an unknown int is ignored — a future
     * platform state must not invent an event), feeds the mapper,
     * and emits the transition, if any. `tryEmit`, never a
     * suspending send: this runs on the telephony callback
     * thread, which must never block.
     */
    private fun handleCallStateChanged(state: Int, incomingNumber: String?) {
        val telephonyState = when (state) {
            TelephonyManager.CALL_STATE_IDLE -> TelephonyState.IDLE
            TelephonyManager.CALL_STATE_RINGING -> TelephonyState.RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> TelephonyState.OFFHOOK
            else -> return
        }
        val event = mapper.onState(
            telephonyState,
            incomingNumber.orEmpty(),
            System.currentTimeMillis(),
        ) ?: return
        // Counts only: numbers never reach the log.
        Timber.d("TelephonyCallStateObserver: %s", event::class.simpleName)
        _events.tryEmit(event)
    }

    /**
     * Round 69 — builds the platform listener so its callbacks
     * land on the MAIN thread, on every API level.
     *
     * The no-arg `PhoneStateListener()` constructor takes
     * `Looper.myLooper()`, which is null on a thread without a
     * looper — and this observer is constructed through the E2E
     * handler's dependency graph on the IO dispatcher (the
     * data-SMS gate resolves it there), so the no-arg form threw
     * `NullPointerException` in `Handler.<init>` and killed
     * EVERY inbound data SMS / fragment before the handler ever
     * ran (the partner's phone dropped all of Kristin's
     * messages, presence and typing).
     *
     * There is no `PhoneStateListener(Looper)` constructor — the
     * single-arg form takes an `Executor` (API 31+). So:
     * - API 31+: the `Executor` constructor, fed the main
     *   executor. It needs no looper at all, so construction
     *   succeeds on any thread and callbacks land on the main
     *   thread.
     * - API < 31: only the no-arg constructor exists, so the
     *   listener is built ON the main thread: directly when
     *   already there, otherwise by posting the construction to
     *   the main handler and waiting for it (one main-thread
     *   round-trip, once, at singleton construction; the main
     *   thread is never waiting on this thread, so it cannot
     *   deadlock). The main looper always exists, so the
     *   construction succeeds.
     *
     * Callbacks on the main thread are safe — the body only ever
     * `tryEmit`s (see [handleCallStateChanged]).
     */
    private fun buildListener(): PhoneStateListener {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return object : PhoneStateListener(mainExecutor) {
                override fun onCallStateChanged(state: Int, incomingNumber: String?) =
                    handleCallStateChanged(state, incomingNumber)
            }
        }
        val create = {
            object : PhoneStateListener() {
                override fun onCallStateChanged(state: Int, incomingNumber: String?) =
                    handleCallStateChanged(state, incomingNumber)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) return create()
        val task = FutureTask<PhoneStateListener>(create)
        Handler(Looper.getMainLooper()).post(task)
        return task.get()
    }

    private val mainExecutor = ContextCompat.getMainExecutor(context)

    private val listener: PhoneStateListener = buildListener()

    override fun start() {
        // Refcounted: the call-notice recorder holds it for the
        // process lifetime; the sync server starts/stops its own
        // hold and must never kill recording.
        startCount++
        if (listening) return
        val manager = telephonyManager
        if (manager == null) {
            Timber.d("TelephonyCallStateObserver: no telephony on this device — no call events")
            return
        }
        // Checked at start time, not at construction: the user can
        // grant the permission in Settings while the app runs, and
        // the next server start must pick it up.
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Timber.i(
                "TelephonyCallStateObserver: READ_PHONE_STATE not granted — call events off",
            )
            return
        }
        runCatching {
            manager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        }.onSuccess {
            listening = true
        }.onFailure { t ->
            Timber.w(t, "TelephonyCallStateObserver: listen failed — call events off")
        }
    }

    override fun stop() {
        if (startCount == 0) return
        startCount--
        if (startCount > 0) return
        listening = false
        runCatching {
            telephonyManager?.listen(listener, PhoneStateListener.LISTEN_NONE)
        }.onFailure { t ->
            Timber.w(t, "TelephonyCallStateObserver: unlisten failed")
        }
        mapper.reset()
    }
}
