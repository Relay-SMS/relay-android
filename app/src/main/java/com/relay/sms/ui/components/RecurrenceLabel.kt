/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import com.relay.sms.R
import com.relay.sms.domain.scheduler.RecurrenceCadence
import com.relay.sms.domain.scheduler.RecurrenceRule
import java.text.DateFormat
import java.text.DateFormatSymbols
import java.util.Date
import java.util.Locale

/**
 * Relay Pro — the repeat label for a scheduled row ("Repeats
 * daily"), or null for a one-time schedule. Shared by the
 * Scheduled screen and the thread's inline scheduled bubble so
 * both name the series the same way.
 *
 * A custom rule names its whole shape — interval, weekly
 * weekdays, and its end (until a full date, or occurrences
 * left) — so a series authored on a linked desktop, or through
 * the custom picker here, never reads as a plain cadence.
 */
@Composable
fun recurrenceLabel(rule: RecurrenceRule?): String? {
    if (rule == null) return null
    val base = if (rule.interval > 1) {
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
    val symbols = remember { DateFormatSymbols(Locale.getDefault()) }
    val weekdays = rule.weekdays?.takeIf { it.isNotEmpty() }?.let { days ->
        days.sorted().joinToString(", ") { symbols.shortWeekdays[it + 1] }
    }
    val untilDate = remember(rule.untilMs) {
        rule.untilMs?.let { untilMs ->
            DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault())
                .format(Date(untilMs))
        }
    }
    val until = untilDate?.let { date ->
        stringResource(R.string.scheduled_repeats_until, date)
    }
    val left = rule.count?.let { count ->
        stringResource(R.string.scheduled_repeats_left, count)
    }
    return listOfNotNull(base, weekdays, until, left).joinToString(" · ")
}
