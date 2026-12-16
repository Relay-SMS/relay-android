/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.ui.components.RelayPickerDialog
import com.relay.sms.ui.components.RelayPickerOption
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import java.text.NumberFormat
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Relay messaging diagnostics (Kristin's mockup, 2026-12-15):
 * Settings → Sending → Diagnostics. The dark 2×2 card first —
 * SMS segments sent, encrypted messages sent, average segments
 * per message, MMS messages sent — then the audit breakdown
 * (message / automatic / media-key segments) and the month the
 * counts cover. Local only; semantics in
 * [com.relay.sms.data.carrier.EncryptedSmsCounter].
 */
@Composable
fun MessagingDiagnosticsContent(
    viewModel: EncryptedSmsCounterViewModel = hiltViewModel(),
) {
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    var resetDayPickerOpen by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { viewModel.refresh() }
    // Observable locale from the configuration, not Locale.getDefault():
    // lint NonObservableLocale, and the formatters must follow an in-app
    // language change. Same pattern as rememberChatFormatters.
    val locales = LocalConfiguration.current.locales
    val locale = remember(locales) {
        if (locales.isEmpty) Locale.getDefault() else locales.get(0)
    }
    val dateFormat = remember(locale) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    }
    val numberFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val average = String.format(locale, "%.1f", snapshot.averageSegmentsPerMessage)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(20.dp),
    ) {
        Text(
            text = stringResource(R.string.diagnostics_title),
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(20.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            DiagnosticsStat(
                value = numberFormat.format(snapshot.totalSegments),
                label = stringResource(R.string.diagnostics_sms_segments),
                modifier = Modifier.weight(1f),
            )
            DiagnosticsStat(
                value = numberFormat.format(snapshot.encryptedMessagesSent),
                label = stringResource(R.string.diagnostics_encrypted_messages),
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(20.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            DiagnosticsStat(
                value = average,
                label = stringResource(R.string.diagnostics_average_segments),
                modifier = Modifier.weight(1f),
            )
            DiagnosticsStat(
                value = numberFormat.format(snapshot.mmsDispatched),
                label = stringResource(R.string.diagnostics_mms_messages),
                modifier = Modifier.weight(1f),
            )
        }
    }
    Spacer(Modifier.height(16.dp))
    RelaySettingsGroup {
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_message_segments),
                subtitle = numberFormat.format(snapshot.userMessageSegments),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_automatic_segments),
                subtitle = numberFormat.format(snapshot.internalSegments),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_media_key_segments),
                subtitle = numberFormat.format(snapshot.mediaKeySegments),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_cycle_started),
                subtitle = snapshot.cycleStart.format(dateFormat),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_next_reset),
                subtitle = snapshot.nextReset.format(dateFormat),
            )
        }
        item(onClick = { resetDayPickerOpen = true }) {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_reset_day),
                subtitle = stringResource(
                    R.string.diagnostics_reset_day_value,
                    snapshot.resetDay,
                ),
                chevron = true,
            )
        }
        item(onClick = { viewModel.reset() }) {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_reset_now),
                subtitle = stringResource(R.string.diagnostics_reset_now_subtitle),
            )
        }
    }
    if (resetDayPickerOpen) {
        RelayPickerDialog(
            title = stringResource(R.string.diagnostics_reset_day),
            options = (1..31).map { day ->
                RelayPickerOption(
                    label = stringResource(R.string.diagnostics_reset_day_value, day),
                    selected = snapshot.resetDay == day,
                    onClick = {
                        viewModel.setResetDay(day)
                        resetDayPickerOpen = false
                    },
                )
            },
            onDismiss = { resetDayPickerOpen = false },
        )
    }
    Spacer(Modifier.height(12.dp))
    Text(
        text = stringResource(R.string.diagnostics_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

/** One big number over its label, as in Kristin's mockup. */
@Composable
private fun DiagnosticsStat(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = value,
            style = MaterialTheme.typography.headlineMedium.copy(
                fontSize = 28.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
