/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.relay.sms.R
import kotlin.math.abs

/**
 * Disappearing messages — the durations the Details picker offers,
 * in display order. `null` is Off (no timer); every other value is
 * the timer in milliseconds, matching
 * `Conversation.disappearingTimerMs`.
 */
val DISAPPEARING_DURATIONS_MS: List<Long?> = listOf(
    null,
    30_000L,
    60_000L,
    300_000L,
    1_800_000L,
    3_600_000L,
    21_600_000L,
    43_200_000L,
    86_400_000L,
    604_800_000L,
    2_419_200_000L,
)

/**
 * The label for a disappearing-messages timer: Off for `null`, the
 * matching duration otherwise. A timer outside
 * [DISAPPEARING_DURATIONS_MS] (set by a peer on another version)
 * reads as the closest offered duration — the subtitle and the
 * in-thread notice only ever name a duration, and the closest
 * label is nearer the truth than Off.
 */
@StringRes
fun disappearingDurationLabelRes(timerMs: Long?): Int = when (timerMs) {
    null -> R.string.details_disappearing_off
    30_000L -> R.string.details_disappearing_30_seconds
    60_000L -> R.string.details_disappearing_1_minute
    300_000L -> R.string.details_disappearing_5_minutes
    1_800_000L -> R.string.details_disappearing_30_minutes
    3_600_000L -> R.string.details_disappearing_1_hour
    21_600_000L -> R.string.details_disappearing_6_hours
    43_200_000L -> R.string.details_disappearing_12_hours
    86_400_000L -> R.string.details_disappearing_1_day
    604_800_000L -> R.string.details_disappearing_1_week
    2_419_200_000L -> R.string.details_disappearing_4_weeks
    else -> disappearingDurationLabelRes(
        DISAPPEARING_DURATIONS_MS
            .filterNotNull()
            .minByOrNull { abs(it - timerMs) },
    )
}

/**
 * Whether picking [timerMs] needs the not-encrypted warning first:
 * turning a timer ON in a conversation that is not encrypted only
 * deletes on this device, so the user confirms that before it
 * applies. Turning Off never warns (it only stops local deletion),
 * and an encrypted conversation applies to both sides, so it never
 * warns either.
 */
fun disappearingWarningNeeded(timerMs: Long?, encrypted: Boolean): Boolean =
    timerMs != null && !encrypted

/**
 * The disappearing-messages duration picker: Off plus the offered
 * durations as radio rows, the current timer selected. Picking a
 * row fires [onPick] and the caller closes the dialog (and runs
 * the warning / apply flow); dismissing changes nothing.
 */
@Composable
fun DisappearingMessagesDialog(
    currentTimerMs: Long?,
    onPick: (Long?) -> Unit,
    onDismiss: () -> Unit,
) {
    RelayPickerDialog(
        title = stringResource(R.string.details_disappearing_picker_title),
        options = DISAPPEARING_DURATIONS_MS.map { durationMs ->
            RelayPickerOption(
                label = stringResource(disappearingDurationLabelRes(durationMs)),
                selected = durationMs == currentTimerMs,
                onClick = { onPick(durationMs) },
            )
        },
        onDismiss = onDismiss,
    )
}
