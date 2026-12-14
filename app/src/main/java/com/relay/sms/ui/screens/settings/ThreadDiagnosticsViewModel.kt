/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import androidx.lifecycle.ViewModel
import com.relay.sms.diagnostics.ThreadOpenDiagnostics
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/**
 * The thread-diagnostics on/off switch (Settings → Advanced).
 * Default OFF; while on, thread opens record timing/count
 * lines into the local ring shown under the Error log. The
 * flag is read live by every writer, so flipping it takes
 * effect at once.
 */
@HiltViewModel
class ThreadDiagnosticsViewModel @Inject constructor(
    private val diagnostics: ThreadOpenDiagnostics,
) : ViewModel() {

    /** Whether thread diagnostics are on. */
    val enabled: StateFlow<Boolean> = diagnostics.enabledFlow

    fun setEnabled(value: Boolean) {
        if (value == diagnostics.enabled) return
        diagnostics.setEnabled(value)
    }
}
