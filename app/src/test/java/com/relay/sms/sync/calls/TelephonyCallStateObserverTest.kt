/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.calls

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Round 69 — the `PhoneStateListener` looper trap: the no-arg
 * `PhoneStateListener()` constructor takes `Looper.myLooper()`,
 * which is null on a thread without a looper — and the observer
 * is constructed through the E2E handler's dependency graph on
 * the IO dispatcher (the data-SMS gate resolves it there), so
 * the no-arg form threw `NullPointerException` in
 * `Handler.<init>` and killed EVERY inbound data SMS / fragment
 * before the handler ever ran (the partner's phone dropped all
 * of Kristin's messages, presence and typing).
 *
 * The fix builds the listener so its callbacks land on the main
 * thread without ever needing a looper on the constructing
 * thread: on API 31+ the `PhoneStateListener(Executor)`
 * constructor takes the main executor (there is no
 * `PhoneStateListener(Looper)` constructor — the single-arg form
 * takes an `Executor`); below API 31 the no-arg listener is
 * built on the main thread itself. Either way the construction
 * succeeds on a thread with no looper.
 *
 * This test constructs the observer on a plain background
 * thread — no looper prepared, like the IO dispatcher — and
 * asserts it does not throw. Before the fix it fails with the
 * `NullPointerException` from `Handler.<init>`; after the fix
 * the listener is built via the main executor and construction
 * succeeds. (It runs at SDK 33, so it exercises the API-31+
 * `Executor` branch; the pre-31 main-thread branch is the same
 * listener behind a different constructor.)
 *
 * CI-ONLY (Robolectric): the local harness compiles with
 * kotlinc and no Robolectric runtime, so this file is
 * compile-checked standalone (`compile-robo-single.sh`) and
 * run by CI's Gradle. Same precedent as `E2eDaoDbTest`.
 *
 * JUnit 4 under Robolectric (the vintage engine runs it).
 */
@RunWith(AndroidJUnit4::class)
@Config(application = android.app.Application::class, sdk = [33])
class TelephonyCallStateObserverTest {

    @Test
    fun `constructing on a thread without a looper does not throw`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val observer = executor.submit(
                Callable { TelephonyCallStateObserver(context) },
            ).get(10, TimeUnit.SECONDS)
            assertThat(observer).isNotNull()
        } finally {
            executor.shutdown()
        }
    }
}
