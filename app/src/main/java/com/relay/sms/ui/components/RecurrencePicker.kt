/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.relay.sms.R
import com.relay.sms.domain.scheduler.RecurrenceCadence
import com.relay.sms.domain.scheduler.RecurrenceSelection
import com.relay.sms.ui.theme.brandBlue
import java.text.DateFormat
import java.text.DateFormatSymbols
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale

/**
 * Relay Pro — the schedule flow's Repeat picker: Does not repeat /
 * Daily / Weekly / Monthly / Custom. Custom opens its own
 * full screen (Kristin 2026-12-14: expanding in place squeezed
 * the unit pills until their labels wrapped) holding every-N
 * days/weeks/months, weekday toggles when weekly (0 = Sunday,
 * the sync contract's numbering and the engine's Sunday-based
 * weeks), and an end: never, on a date (inclusive — the picked
 * day's last moment), or after a total number of occurrences
 * including the first. Those are exactly the fields
 * [com.relay.sms.domain.scheduler.RecurrenceRule] and the sync
 * wire already carry for desktop-authored series, so a custom
 * series authored here syncs to linked devices unchanged. The
 * screen edits a draft: Save commits it, Cancel/back discards
 * it and leaves the previous row selected.
 *
 * Controlled: the caller holds the [RecurrenceSelection] and
 * gates its confirm button on [RecurrenceSelection.isValid]
 * (an emptied or out-of-range number field, or a weekly custom
 * rule with no weekday left, keeps Schedule disabled instead of
 * being silently clamped).
 */
@Composable
fun RecurrencePicker(
    selection: RecurrenceSelection,
    onSelectionChange: (RecurrenceSelection) -> Unit,
) {
    var customScreenOpen by remember { mutableStateOf(false) }
    Text(
        text = stringResource(R.string.schedule_repeat_label),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
    RepeatRadioRow(
        label = stringResource(R.string.schedule_repeat_none),
        selected = selection.cadence == null,
        onClick = { onSelectionChange(selection.copy(cadence = null, custom = false)) },
    )
    RepeatRadioRow(
        label = stringResource(R.string.schedule_repeat_daily),
        selected = !selection.custom && selection.cadence == RecurrenceCadence.DAILY,
        onClick = {
            onSelectionChange(selection.copy(cadence = RecurrenceCadence.DAILY, custom = false))
        },
    )
    RepeatRadioRow(
        label = stringResource(R.string.schedule_repeat_weekly),
        selected = !selection.custom && selection.cadence == RecurrenceCadence.WEEKLY,
        onClick = {
            onSelectionChange(selection.copy(cadence = RecurrenceCadence.WEEKLY, custom = false))
        },
    )
    RepeatRadioRow(
        label = stringResource(R.string.schedule_repeat_monthly),
        selected = !selection.custom && selection.cadence == RecurrenceCadence.MONTHLY,
        onClick = {
            onSelectionChange(selection.copy(cadence = RecurrenceCadence.MONTHLY, custom = false))
        },
    )
    RepeatRadioRow(
        label = stringResource(R.string.schedule_repeat_custom),
        selected = selection.custom,
        onClick = { customScreenOpen = true },
    )
    if (selection.custom && selection.cadence != null) {
        CustomSummary(selection = selection)
    }
    if (customScreenOpen) {
        CustomRepeatScreen(
            initial = selection,
            onCancel = { customScreenOpen = false },
            onSave = { saved ->
                customScreenOpen = false
                onSelectionChange(saved)
            },
        )
    }
}

/**
 * The committed custom rule in one line under the Custom row, so
 * the send-time dialog still says what will repeat without
 * reopening the custom screen: every N units, plus the weekday
 * names when weekly.
 */
@Composable
private fun CustomSummary(selection: RecurrenceSelection) {
    val everyRes = when (selection.cadence) {
        RecurrenceCadence.DAILY -> R.string.scheduled_repeats_every_days
        RecurrenceCadence.MONTHLY -> R.string.scheduled_repeats_every_months
        else -> R.string.scheduled_repeats_every_weeks
    }
    var summary = stringResource(everyRes, selection.interval)
    val symbols = remember { DateFormatSymbols(Locale.getDefault()) }
    val weekdays = selection.weekdays
    if (selection.cadence == RecurrenceCadence.WEEKLY && !weekdays.isNullOrEmpty()) {
        val days = weekdays.sorted().joinToString(", ") { weekday ->
            symbols.shortWeekdays[weekday + 1]
        }
        summary = "$summary · $days"
    }
    Text(
        text = summary,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
    )
}

/**
 * The Custom repeat screen: a full-screen dialog over the
 * send-time dialog, so the interval, unit pills, weekday
 * toggles, and end options each get the full width instead of
 * the send-time dialog's remaining space. Edits a draft seeded
 * from [initial] — first entry defaults to weekly on today's
 * weekday (the weekday toggles are the point of the custom
 * row), re-entry keeps whatever was set before. Save commits
 * the draft (disabled while it is invalid, matching the
 * send-time dialog's Schedule gate); Cancel and back discard.
 */
@Composable
private fun CustomRepeatScreen(
    initial: RecurrenceSelection,
    onCancel: () -> Unit,
    onSave: (RecurrenceSelection) -> Unit,
) {
    var draft by remember {
        mutableStateOf(
            initial.copy(
                cadence = initial.cadence ?: RecurrenceCadence.WEEKLY,
                custom = true,
                weekdays = initial.weekdays ?: setOf(todaySundayZero()),
            ),
        )
    }
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 4.dp, top = 8.dp, end = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onCancel) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                    Text(
                        text = stringResource(R.string.schedule_repeat_custom_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp),
                ) {
                    CustomRecurrenceFields(
                        selection = draft,
                        onSelectionChange = { draft = it },
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RelayTextButton(
                        text = stringResource(R.string.action_cancel),
                        onClick = onCancel,
                    )
                    Spacer(Modifier.width(8.dp))
                    RelayPillButton(
                        text = stringResource(R.string.action_save),
                        enabled = draft.isValid,
                        onClick = { onSave(draft) },
                    )
                }
            }
        }
    }
}

/** Today as a contract weekday (0 = Sunday … 6 = Saturday). */
private fun todaySundayZero(): Int = LocalDate.now().dayOfWeek.value % 7

/** The expanded Custom fields: interval + unit, weekdays, end. */
@Composable
private fun CustomRecurrenceFields(
    selection: RecurrenceSelection,
    onSelectionChange: (RecurrenceSelection) -> Unit,
) {
    Column(modifier = Modifier.padding(top = 12.dp, bottom = 16.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.schedule_repeat_every),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.width(16.dp))
            RecurrenceNumberField(
                value = selection.interval,
                maxDigits = 2,
                onValueChange = { onSelectionChange(selection.copy(interval = it)) },
            )
        }
        Spacer(Modifier.height(16.dp))
        // The unit pills get their own full-width row: sharing the
        // Every row squeezed each pill to a few characters and
        // wrapped Days/Weeks/Months onto three lines.
        UnitPills(
            cadence = selection.cadence ?: RecurrenceCadence.WEEKLY,
            onCadenceChange = { cadence ->
                onSelectionChange(
                    selection.copy(
                        cadence = cadence,
                        weekdays = if (cadence == RecurrenceCadence.WEEKLY &&
                            selection.weekdays.isNullOrEmpty()
                        ) {
                            setOf(todaySundayZero())
                        } else {
                            selection.weekdays
                        },
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (selection.cadence == RecurrenceCadence.WEEKLY) {
            WeekdayToggles(
                weekdays = selection.weekdays.orEmpty(),
                onWeekdaysChange = { onSelectionChange(selection.copy(weekdays = it)) },
            )
        }
        EndsFields(selection = selection, onSelectionChange = onSelectionChange)
    }
}

/** Days / Weeks / Months pill toggle for the custom interval unit. */
@Composable
private fun UnitPills(
    cadence: RecurrenceCadence,
    onCadenceChange: (RecurrenceCadence) -> Unit,
    modifier: Modifier = Modifier,
) {
    val units = listOf(
        RecurrenceCadence.DAILY to R.string.schedule_repeat_unit_days,
        RecurrenceCadence.WEEKLY to R.string.schedule_repeat_unit_weeks,
        RecurrenceCadence.MONTHLY to R.string.schedule_repeat_unit_months,
    )
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        units.forEach { (unit, labelRes) ->
            val selected = cadence == unit
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (selected) {
                            brandBlue()
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                    )
                    .selectable(selected = selected, role = Role.RadioButton) {
                        onCadenceChange(unit)
                    }
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(labelRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (selected) {
                        Color.White
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * The seven weekday circles, Sunday first (the contract's order).
 * The letter is the locale's short weekday's first character; the
 * full weekday name is the accessibility label, so the two T's
 * and two S's stay distinguishable to TalkBack.
 */
@Composable
private fun WeekdayToggles(
    weekdays: Set<Int>,
    onWeekdaysChange: (Set<Int>) -> Unit,
) {
    val symbols = remember { DateFormatSymbols(Locale.getDefault()) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 20.dp),
    ) {
        for (weekday in 0..6) {
            val selected = weekday in weekdays
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(
                            if (selected) {
                                brandBlue()
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                        )
                        .toggleable(
                            value = selected,
                            role = Role.Checkbox,
                        ) {
                            onWeekdaysChange(
                                if (selected) weekdays - weekday else weekdays + weekday,
                            )
                        }
                        .semantics {
                            contentDescription = symbols.weekdays[weekday + 1]
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = symbols.shortWeekdays[weekday + 1].take(1),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (selected) {
                            Color.White
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

/**
 * Never / On date / After N times. The mode is derived from the
 * selection (until set = on date, count set = after), so there
 * is no second state to drift: tapping "On date" opens the date
 * picker and only a confirmed date switches the mode (cancelling
 * leaves the previous end untouched), and tapping "After" seeds
 * a count so the field is never shown empty-but-valid.
 */
@Composable
private fun EndsFields(
    selection: RecurrenceSelection,
    onSelectionChange: (RecurrenceSelection) -> Unit,
) {
    var endDatePickerOpen by remember { mutableStateOf(false) }
    val untilLabel = remember(selection.untilMs) {
        selection.untilMs?.let { until ->
            DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault())
                .format(Date(until))
        }
    }
    Text(
        text = stringResource(R.string.schedule_repeat_ends),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = 28.dp, bottom = 4.dp),
    )
    RepeatRadioRow(
        label = stringResource(R.string.schedule_repeat_ends_never),
        selected = selection.untilMs == null && selection.count == null,
        onClick = { onSelectionChange(selection.copy(untilMs = null, count = null)) },
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .selectable(
                selected = selection.untilMs != null,
                role = Role.RadioButton,
            ) { endDatePickerOpen = true }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selection.untilMs != null, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.schedule_repeat_ends_on),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.weight(1f))
        // The chosen end date (full date), or the pick affordance;
        // tapping it reopens the picker to change the date. One
        // line, right-aligned — sharing the row's leftover width
        // wrapped "Pick end date" onto two lines.
        Text(
            text = untilLabel ?: stringResource(R.string.schedule_repeat_pick_end_date),
            style = MaterialTheme.typography.bodyLarge,
            color = brandBlue(),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable { endDatePickerOpen = true }
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .selectable(
                selected = selection.count != null,
                role = Role.RadioButton,
            ) {
                if (selection.count == null) {
                    onSelectionChange(
                        selection.copy(untilMs = null, count = DEFAULT_END_COUNT),
                    )
                }
            }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selection.count != null, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.schedule_repeat_ends_after),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.width(12.dp))
        RecurrenceNumberField(
            value = selection.count ?: DEFAULT_END_COUNT,
            maxDigits = 4,
            enabled = selection.count != null,
            onValueChange = { onSelectionChange(selection.copy(count = it)) },
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = stringResource(R.string.schedule_repeat_times),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
    if (endDatePickerOpen) {
        EndDatePickerDialog(
            initialUntilMs = selection.untilMs,
            onDismiss = { endDatePickerOpen = false },
            onDatePicked = { untilMs ->
                endDatePickerOpen = false
                onSelectionChange(selection.copy(untilMs = untilMs, count = null))
            },
        )
    }
}

/** The end-date picker, styled like the schedule flow's date step. */
@Composable
private fun EndDatePickerDialog(
    initialUntilMs: Long?,
    onDismiss: () -> Unit,
    onDatePicked: (Long) -> Unit,
) {
    val datePickerState = rememberDatePickerState(
        initialSelectedDateMillis = initialUntilMs ?: System.currentTimeMillis(),
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            RelayPillButton(
                text = stringResource(R.string.action_continue),
                onClick = {
                    val selected = datePickerState.selectedDateMillis
                    if (selected == null) {
                        onDismiss()
                    } else {
                        // The picker reports UTC midnight; the end
                        // date is inclusive, so the series may fire
                        // at any time on that local day.
                        val endDate = Instant.ofEpochMilli(selected)
                            .atZone(ZoneOffset.UTC)
                            .toLocalDate()
                        onDatePicked(
                            endDate.atTime(LocalTime.MAX)
                                .atZone(ZoneId.systemDefault())
                                .toInstant()
                                .toEpochMilli(),
                        )
                    }
                },
            )
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss,
            )
        },
        shape = RoundedCornerShape(28.dp),
        tonalElevation = 0.dp,
        colors = DatePickerDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        DatePicker(
            state = datePickerState,
            colors = DatePickerDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surface,
                selectedDayContainerColor = brandBlue(),
                selectedDayContentColor = Color.White,
                todayDateBorderColor = brandBlue(),
                todayContentColor = brandBlue(),
                selectedYearContainerColor = brandBlue(),
                selectedYearContentColor = Color.White,
            ),
            title = {
                Text(
                    stringResource(R.string.schedule_repeat_pick_end_date),
                    modifier = Modifier.padding(start = 24.dp, top = 16.dp),
                )
            },
        )
    }
}

/**
 * A small numeric field. Empty or zero stays in the selection as
 * 0 — invalid, so the caller's confirm stays disabled — rather
 * than being clamped to a value the user did not type.
 */
@Composable
private fun RecurrenceNumberField(
    value: Int,
    maxDigits: Int,
    onValueChange: (Int) -> Unit,
    enabled: Boolean = true,
) {
    var text by remember(value) { mutableStateOf(if (value == 0) "" else value.toString()) }
    RelayTextField(
        value = text,
        onValueChange = { typed ->
            val digits = typed.filter { it.isDigit() }.take(maxDigits)
            text = digits
            onValueChange(digits.toIntOrNull() ?: 0)
        },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done,
        ),
        modifier = Modifier.width(76.dp),
    )
}

/** One radio row: the circle + label, the whole row tappable (radio role). */
@Composable
private fun RepeatRadioRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The row owns the tap (selectable above); the button itself
        // is display-only, so TalkBack announces one radio, not two.
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** The count seeded when "After … times" is first picked. */
private const val DEFAULT_END_COUNT = 10
