/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.domain.scheduler.RecurrenceCadence
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.util.rememberChatFormatters

/**
 * Round 33 — the schedule flow's time step, the desktop popup's radio
 * list on mobile: the four [schedulePresets] as radio rows, plus "Pick
 * a date and time" for the existing DatePicker → TimePicker flow.
 *
 * The panel's Schedule row lands here (after the message step, when
 * the composer draft was empty); the composer's own button keeps its
 * long-press menu, which already offers the same presets. The
 * Schedule button stays disabled until a row is picked — like the
 * desktop popup, which needs a message and a future send time.
 *
 * Preset semantics are the desktop's, exactly: in 1 hour, the next
 * 8 PM (tonight, or tomorrow once 8 PM has passed), the next 9 AM,
 * the next noon — 15-minute dedupe with relative backfill, always
 * four, always in the future (see [schedulePresets]).
 */
@Composable
fun SchedulePresetDialog(
    onPresetSelected: (Long, RecurrenceCadence?) -> Unit,
    onPickCustom: (RecurrenceCadence?) -> Unit,
    onDismiss: () -> Unit,
) {
    val formatters = rememberChatFormatters()
    val todayLabel = stringResource(R.string.date_today)
    val tomorrowLabel = stringResource(R.string.date_tomorrow)
    val inOneHourFormat = stringResource(R.string.schedule_preset_in_1_hour)
    val dayTimeFormat = stringResource(R.string.schedule_preset_day_time)
    // Computed once, when the dialog opens — like the desktop popup
    // and the long-press menu, which recompute per open.
    val now = remember { System.currentTimeMillis() }
    val presets = remember {
        schedulePresets(now).map { preset ->
            preset to presetLabel(
                preset = preset,
                nowMillis = now,
                formatters = formatters,
                todayLabel = todayLabel,
                tomorrowLabel = tomorrowLabel,
                inOneHourFormat = inOneHourFormat,
                dayTimeFormat = dayTimeFormat,
            )
        }
    }
    var selectedPreset by remember { mutableStateOf<Long?>(null) }
    var customSelected by remember { mutableStateOf(false) }
    // Relay Pro — recurring scheduled messages are Pro (one-time
    // scheduling above stays free). Pro users pick a repeat
    // cadence below; free users see the dimmed row with the PRO
    // pill and tapping explains.
    val isPro = rememberIsPro()
    var cadence by remember { mutableStateOf<RecurrenceCadence?>(null) }
    var proExplainOpen by remember { mutableStateOf(false) }
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.schedule_preset_title),
        content = {
            presets.forEach { (preset, label) ->
                SchedulePresetRadioRow(
                    label = label,
                    selected = selectedPreset == preset.epochMillis,
                    onClick = {
                        selectedPreset = preset.epochMillis
                        customSelected = false
                    },
                )
            }
            SchedulePresetRadioRow(
                label = stringResource(R.string.schedule_pick_date_time),
                selected = customSelected,
                onClick = {
                    selectedPreset = null
                    customSelected = true
                },
            )
            if (isPro) {
                Text(
                    text = stringResource(R.string.schedule_repeat_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                )
                SchedulePresetRadioRow(
                    label = stringResource(R.string.schedule_repeat_none),
                    selected = cadence == null,
                    onClick = { cadence = null },
                )
                SchedulePresetRadioRow(
                    label = stringResource(R.string.schedule_repeat_daily),
                    selected = cadence == RecurrenceCadence.DAILY,
                    onClick = { cadence = RecurrenceCadence.DAILY },
                )
                SchedulePresetRadioRow(
                    label = stringResource(R.string.schedule_repeat_weekly),
                    selected = cadence == RecurrenceCadence.WEEKLY,
                    onClick = { cadence = RecurrenceCadence.WEEKLY },
                )
                SchedulePresetRadioRow(
                    label = stringResource(R.string.schedule_repeat_monthly),
                    selected = cadence == RecurrenceCadence.MONTHLY,
                    onClick = { cadence = RecurrenceCadence.MONTHLY },
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { proExplainOpen = true }
                        .padding(vertical = 12.dp)
                        .proDim(false),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = false, onClick = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.pro_feature_recurring_scheduled),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    ProPill()
                }
            }
            if (proExplainOpen) {
                ProExplainDialog(
                    feature = ProFeature.RECURRING_SCHEDULED,
                    onDismiss = { proExplainOpen = false },
                )
            }
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.action_schedule),
                enabled = selectedPreset != null || customSelected,
                onClick = {
                    if (customSelected) {
                        onPickCustom(cadence)
                    } else {
                        selectedPreset?.let { onPresetSelected(it, cadence) }
                    }
                },
                confirm = true,
            )
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss,
            )
        },
    )
}

/** One radio row: the circle + label, the whole row tappable (radio role). */
@Composable
private fun SchedulePresetRadioRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The row owns the tap (selectable above); the button itself
        // is display-only, so TalkBack announces one radio, not two.
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = cs.onSurface,
        )
    }
}
