/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.relay.sms.R
import com.relay.sms.domain.scheduler.RecurrenceCadence
import com.relay.sms.domain.scheduler.RecurrenceRule

/**
 * Relay Pro — the repeat label for a scheduled row ("Repeats
 * daily"), or null for a one-time schedule. Shared by the
 * Scheduled screen and the thread's inline scheduled bubble so
 * both name the series the same way.
 */
@Composable
fun recurrenceLabel(rule: RecurrenceRule?): String? {
    if (rule == null) return null
    // A desktop-authored interval rule must not read as plain
    // daily/weekly/monthly on the phone.
    return if (rule.interval > 1) {
        stringResource(
            when (rule.cadence) {
                RecurrenceCadence.DAILY -> R.string.scheduled_repeats_every_days
                RecurrenceCadence.WEEKLY -> R.string.scheduled_repeats_every_weeks
                RecurrenceCadence.MONTHLY -> R.string.scheduled_repeats_every_months
            },
            rule.interval,
        )
    } else {
        stringResource(
            when (rule.cadence) {
                RecurrenceCadence.DAILY -> R.string.scheduled_repeats_daily
                RecurrenceCadence.WEEKLY -> R.string.scheduled_repeats_weekly
                RecurrenceCadence.MONTHLY -> R.string.scheduled_repeats_monthly
            },
        )
    }
}
