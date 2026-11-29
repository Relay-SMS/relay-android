/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import androidx.annotation.StringRes
import com.relay.sms.R
import com.relay.sms.domain.settings.VerificationCodeRetention

/**
 * Round 64 — the segmented-control label for a verification-code
 * retention, as a string resource. The mapping lives on the UI side
 * (the domain enum must not import app `R`). Kept in its own file
 * because [SettingsScreen] sits at Detekt's TooManyFunctions file
 * threshold (35) and this helper would be the 35th function there.
 */
@StringRes
internal fun verificationCodeRetentionLabel(
    retention: VerificationCodeRetention,
): Int = when (retention) {
    VerificationCodeRetention.KEEP ->
        R.string.settings_verification_codes_keep
    VerificationCodeRetention.MIN_15 ->
        R.string.settings_verification_codes_15min
    VerificationCodeRetention.HOUR_1 ->
        R.string.settings_verification_codes_1hour
    VerificationCodeRetention.HOURS_24 ->
        R.string.settings_verification_codes_24hours
}
