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
import com.relay.sms.ui.components.RelayGroupScope
import com.relay.sms.ui.components.RelayPickerDialog
import com.relay.sms.ui.components.RelayPickerOption
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * Relay messaging diagnostics (Kristin's mockup, 2026-12-15):
 * Settings → Sending → Diagnostics. The dark 2×2 card first —
 * grand-total SMS segments sent, encrypted messages sent,
 * average encrypted segments per message, MMS messages sent —
 * then the audit breakdown (plain / encrypted message /
 * automatic — itself broken down by signal kind, indented
 * under its total — / media-key segments) and the cycle the
 * counts cover. Local only; semantics in
 * [com.relay.sms.data.carrier.EncryptedSmsCounter].
 */
@Composable
fun MessagingDiagnosticsContent(
    viewModel: EncryptedSmsCounterViewModel = hiltViewModel(),
) {
    val snapshot by viewModel.snapshot.collectAsStateWithLifecycle()
    val battery by viewModel.batterySnapshot.collectAsStateWithLifecycle()
    var resetDayPickerOpen by remember { mutableStateOf(false) }
    // Live counts while the screen is open (2026-12-16):
    // Kristin watched the automatic total climb between
    // visits and had to leave and re-enter to see it move.
    // Poll the local counter once a second — a memory read
    // on this device only, no SMS, no signal of any kind —
    // and stop when the screen leaves composition.
    LaunchedEffect(Unit) {
        while (true) {
            viewModel.refresh()
            delay(1_000L)
        }
    }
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
    val dateTimeFormat = remember(locale) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(locale)
    }
    val average = String.format(locale, "%.1f", snapshot.averageSegmentsPerMessage)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // Same 16dp side inset as RelaySettingsGroup below,
            // so the stat card lines up with the breakdown.
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(24.dp))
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
    DiagnosticsBreakdownGroup(
        snapshot = snapshot,
        numberFormat = numberFormat,
        dateFormat = dateFormat,
        onResetDayClick = { resetDayPickerOpen = true },
        onResetClick = { viewModel.reset() },
    )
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
    BatteryDiagnosticsGroups(battery, numberFormat, dateTimeFormat)
    Spacer(Modifier.height(12.dp))
    Text(
        text = stringResource(R.string.diagnostics_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp),
    )
}

/**
 * The audit breakdown under the stat card (see
 * [MessagingDiagnosticsContent]): plain / encrypted
 * message / automatic by signal kind / media-key and
 * encrypted-media rows, the direct-extras measurement,
 * repair activity, and the cycle rows with reset.
 */
@Composable
private fun DiagnosticsBreakdownGroup(
    snapshot: com.relay.sms.data.carrier.EncryptedSmsSnapshot,
    numberFormat: NumberFormat,
    dateFormat: DateTimeFormatter,
    onResetDayClick: () -> Unit,
    onResetClick: () -> Unit,
) {
    Spacer(Modifier.height(16.dp))
    RelaySettingsGroup {
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_plain_segments),
                subtitle = numberFormat.format(snapshot.plainSegments),
            )
        }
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
        // The automatic total broken down by signal kind
        // (2026-12-16), indented under it: which signal is
        // spending the carrier cap, at a glance. Every kind
        // shows, zeroes included, so a kind that never fires
        // is visibly innocent; OTHER (counts from before the
        // breakdown existed) shows only while it holds some.
        for (bucket in com.relay.sms.data.carrier.InternalSignalBucket.entries) {
            val count = snapshot.internalSegments(bucket)
            val hiddenWhenZero =
                bucket == com.relay.sms.data.carrier.InternalSignalBucket.OTHER ||
                    bucket == com.relay.sms.data.carrier.InternalSignalBucket.HANDSHAKE_LEGACY
            if (count == 0L && hiddenWhenZero) {
                continue
            }
            // Handshake & keys aggregate row, then its detailed
            // sub-rows indented one level deeper (2026-12-17:
            // the single 161 row could not name its culprit).
            if (bucket == com.relay.sms.data.carrier.InternalSignalBucket.PROBES) {
                item {
                    RelaySettingRow(
                        title = stringResource(
                            R.string.diagnostics_automatic_handshake_keys,
                        ),
                        subtitle = numberFormat.format(snapshot.handshakeKeySegments),
                        modifier = Modifier.padding(start = 16.dp),
                    )
                }
            }
            item {
                RelaySettingRow(
                    title = stringResource(
                        when (bucket) {
                            com.relay.sms.data.carrier.InternalSignalBucket.PRESENCE ->
                                R.string.diagnostics_automatic_presence
                            com.relay.sms.data.carrier.InternalSignalBucket.TYPING ->
                                R.string.diagnostics_automatic_typing
                            com.relay.sms.data.carrier.InternalSignalBucket.READ_RECEIPTS ->
                                R.string.diagnostics_automatic_read_receipts
                            com.relay.sms.data.carrier.InternalSignalBucket.PROFILE_AVATAR ->
                                R.string.diagnostics_automatic_profile_avatar
                            com.relay.sms.data.carrier.InternalSignalBucket.PROBES ->
                                R.string.diagnostics_automatic_probes
                            com.relay.sms.data.carrier.InternalSignalBucket.BUNDLES ->
                                R.string.diagnostics_automatic_bundles
                            com.relay.sms.data.carrier.InternalSignalBucket.CAPABILITY ->
                                R.string.diagnostics_automatic_capability
                            com.relay.sms.data.carrier.InternalSignalBucket.DIRECT_SETUP ->
                                R.string.diagnostics_automatic_direct_setup
                            com.relay.sms.data.carrier.InternalSignalBucket.GROUP_KEYS ->
                                R.string.diagnostics_automatic_group_keys
                            com.relay.sms.data.carrier.InternalSignalBucket.KEY_REQUESTS ->
                                R.string.diagnostics_automatic_key_requests
                            com.relay.sms.data.carrier.InternalSignalBucket.STATUS_REQUESTS ->
                                R.string.diagnostics_automatic_status_requests
                            com.relay.sms.data.carrier.InternalSignalBucket.HANDSHAKE_LEGACY ->
                                R.string.diagnostics_automatic_handshake_legacy
                            com.relay.sms.data.carrier.InternalSignalBucket.MUTATIONS ->
                                R.string.diagnostics_automatic_mutations
                            com.relay.sms.data.carrier.InternalSignalBucket.OTHER ->
                                R.string.diagnostics_automatic_other
                        },
                    ),
                    subtitle = numberFormat.format(count),
                    modifier = Modifier.padding(
                        start = if (
                            bucket in com.relay.sms.data.carrier
                                .EncryptedSmsSnapshot.HANDSHAKE_BUCKETS
                        ) {
                            32.dp
                        } else {
                            16.dp
                        },
                    ),
                )
            }
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_media_key_segments),
                subtitle = numberFormat.format(snapshot.mediaKeySegments),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_encrypted_media),
                subtitle = numberFormat.format(snapshot.encryptedMediaTotal),
            )
        }
        for (kind in com.relay.sms.data.carrier.EncryptedMediaKind.entries) {
            item {
                RelaySettingRow(
                    title = stringResource(
                        when (kind) {
                            com.relay.sms.data.carrier.EncryptedMediaKind.IMAGE ->
                                R.string.diagnostics_media_images
                            com.relay.sms.data.carrier.EncryptedMediaKind.VIDEO ->
                                R.string.diagnostics_media_videos
                            com.relay.sms.data.carrier.EncryptedMediaKind.GIF ->
                                R.string.diagnostics_media_gifs
                            com.relay.sms.data.carrier.EncryptedMediaKind.STICKER ->
                                R.string.diagnostics_media_stickers
                            com.relay.sms.data.carrier.EncryptedMediaKind.OTHER ->
                                R.string.diagnostics_media_other
                        },
                    ),
                    subtitle = numberFormat.format(
                        snapshot.encryptedMediaSent[kind] ?: 0L,
                    ),
                    modifier = Modifier.padding(start = 16.dp),
                )
            }
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_avatar_mms),
                subtitle = numberFormat.format(snapshot.avatarMmsDispatched),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        // Direct-extras measurement (2026-12-26): what the
        // direct connection cost in setup SMS, what it
        // carried for free, how long it stayed connected,
        // and what the SMS fallback spent or skipped. Setup
        // and fallback segments are attribution subsets of
        // the automatic total above, never additions; every
        // row shows, zeroes included, so an unused direct
        // path is visibly at zero.
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_direct_title),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_direct_setup_segments,
                ),
                subtitle = numberFormat.format(snapshot.directSetupSmsSegments),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_direct_extras_carried,
                ),
                subtitle = numberFormat.format(snapshot.directExtrasCarried),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_direct_mutations_carried,
                ),
                subtitle = numberFormat.format(
                    snapshot.directMutationsCarried,
                ),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_direct_texts_carried,
                ),
                subtitle = numberFormat.format(
                    snapshot.directTextsCarried,
                ),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_direct_reactions_carried,
                ),
                subtitle = numberFormat.format(
                    snapshot.directReactionsCarried,
                ),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_direct_group_carried,
                ),
                subtitle = numberFormat.format(
                    snapshot.directGroupCarried,
                ),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        directMediaRows(snapshot, numberFormat)
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_direct_connected_minutes,
                ),
                subtitle = numberFormat.format(snapshot.directConnectedMinutes),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_fallback_extras_sms_segments,
                ),
                subtitle = numberFormat.format(
                    snapshot.fallbackExtrasSmsSegments,
                ),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(
                    R.string.diagnostics_fallback_extras_suppressed,
                ),
                subtitle = numberFormat.format(
                    snapshot.fallbackExtrasSuppressed,
                ),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        // Missed-encrypted repair activity (2026-12-17):
        // repair is local decrypt only, so the last row must
        // stay 0 — it is shown always, zeroes included, so a
        // repair that ever sends SMS is visible at a glance.
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_repair_runs),
                subtitle = numberFormat.format(snapshot.repairRuns),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_repair_attempted),
                subtitle = numberFormat.format(snapshot.repairAttempted),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_repair_recovered),
                subtitle = numberFormat.format(snapshot.repairRecovered),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_repair_failed),
                subtitle = numberFormat.format(snapshot.repairFailed),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_repair_sms_segments),
                subtitle = numberFormat.format(snapshot.repairSmsSegments),
                modifier = Modifier.padding(start = 16.dp),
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
        item(onClick = onResetDayClick) {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_reset_day),
                subtitle = stringResource(
                    R.string.diagnostics_reset_day_value,
                    snapshot.resetDay,
                ),
                chevron = true,
            )
        }
        item(onClick = onResetClick) {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_reset_now),
                subtitle = stringResource(R.string.diagnostics_reset_now_subtitle),
            )
        }
    }
}

/** Battery + Relay activity groups (see [MessagingDiagnosticsContent]). */
@Composable
private fun BatteryDiagnosticsGroups(
    battery: com.relay.sms.data.carrier.BatterySnapshot,
    numberFormat: NumberFormat,
    dateTimeFormat: DateTimeFormatter,
) {
    // Battery since reset (2026-12-21): device-wide drain
    // first, then Relay-only activity proxies, kept in
    // separate groups so other apps polluting the device
    // total are never read as Relay's own drain.
    Spacer(Modifier.height(16.dp))
    RelaySettingsGroup {
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_battery_title),
                subtitle = battery.currentPercent?.let { percent ->
                    stringResource(
                        if (battery.chargingNow) {
                            R.string.diagnostics_battery_charging
                        } else {
                            R.string.diagnostics_battery_not_charging
                        },
                        percent,
                    )
                } ?: stringResource(R.string.diagnostics_battery_unknown),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_battery_since),
                subtitle = java.time.Instant.ofEpochMilli(battery.measuringSinceMs)
                    .atZone(java.time.ZoneId.systemDefault())
                    .format(dateTimeFormat),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_battery_measured_time),
                subtitle = formatDiagnosticsDuration(battery.measuredMs),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_battery_used),
                subtitle = stringResource(
                    R.string.diagnostics_battery_percent_value,
                    battery.percentUsed,
                ),
            )
        }
        battery.percentPerHour?.let { rate ->
            item {
                RelaySettingRow(
                    title = stringResource(R.string.diagnostics_battery_drain_rate),
                    subtitle = stringResource(
                        R.string.diagnostics_battery_percent_per_hour,
                        rate,
                    ),
                )
            }
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_battery_charge_used),
                subtitle = battery.chargeUsedMah?.let { mah ->
                    stringResource(R.string.diagnostics_battery_mah_value, mah)
                } ?: stringResource(R.string.diagnostics_battery_unknown),
            )
        }
        battery.averageMa?.let { ma ->
            item {
                RelaySettingRow(
                    title = stringResource(
                        R.string.diagnostics_battery_average_current,
                    ),
                    subtitle = stringResource(R.string.diagnostics_battery_ma_value, ma),
                )
            }
        }
        battery.energyUsedMwh?.let { mwh ->
            item {
                RelaySettingRow(
                    title = stringResource(R.string.diagnostics_battery_energy_used),
                    subtitle = stringResource(R.string.diagnostics_battery_mwh_value, mwh),
                )
            }
        }
        battery.averageMw?.let { mw ->
            item {
                RelaySettingRow(
                    title = stringResource(R.string.diagnostics_battery_average_power),
                    subtitle = stringResource(R.string.diagnostics_battery_mw_value, mw),
                )
            }
        }
        if (battery.excludedMs > 0L) {
            item {
                RelaySettingRow(
                    title = stringResource(R.string.diagnostics_battery_excluded),
                    subtitle = formatDiagnosticsDuration(battery.excludedMs),
                )
            }
        }
    }
    Spacer(Modifier.height(16.dp))
    RelaySettingsGroup {
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_relay_activity_title),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_relay_cpu),
                subtitle = formatDiagnosticsDuration(battery.relay.cpuMs),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_relay_foreground),
                subtitle = formatDiagnosticsDuration(battery.relay.foregroundMs),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_relay_sync_service),
                subtitle = formatDiagnosticsDuration(battery.relay.syncServiceMs),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_relay_wakelock),
                subtitle = stringResource(
                    R.string.diagnostics_relay_wakelock_value,
                    formatDiagnosticsDuration(battery.relay.wakeLockHeldMs),
                    battery.relay.wakeLockAcquires,
                ),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_relay_network),
                subtitle = if (
                    battery.relay.networkRxBytes != null &&
                    battery.relay.networkTxBytes != null
                ) {
                    stringResource(
                        R.string.diagnostics_relay_network_value,
                        formatDiagnosticsBytes(battery.relay.networkRxBytes ?: 0L),
                        formatDiagnosticsBytes(battery.relay.networkTxBytes ?: 0L),
                    )
                } else {
                    stringResource(R.string.diagnostics_battery_unknown)
                },
                modifier = Modifier.padding(start = 16.dp),
            )
        }
        item {
            RelaySettingRow(
                title = stringResource(R.string.diagnostics_relay_process_starts),
                subtitle = numberFormat.format(battery.relay.processStarts),
                modifier = Modifier.padding(start = 16.dp),
            )
        }
    }
    Spacer(Modifier.height(12.dp))
    Text(
        text = stringResource(R.string.diagnostics_battery_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp),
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

/** Compact duration for Diagnostics rows: `3h 12m`, `12m 5s`, `5s`. */
private fun formatDiagnosticsDuration(ms: Long): String {
    val totalSeconds = (ms / 1_000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m"
        minutes > 0L -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}

/** Compact byte count for Diagnostics rows: `12.4 MB`, `3.1 KB`, `512 B`. */
private fun formatDiagnosticsBytes(bytes: Long): String = when {
    bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000L -> String.format(Locale.US, "%.1f KB", bytes / 1_000.0)
    else -> "$bytes B"
}

/** Direct-media counters, split out of the breakdown group. */
private fun RelayGroupScope.directMediaRows(
    snapshot: com.relay.sms.data.carrier.EncryptedSmsSnapshot,
    numberFormat: NumberFormat,
) {
    item {
        RelaySettingRow(
            title = stringResource(
                R.string.diagnostics_direct_media_carried,
            ),
            subtitle = numberFormat.format(
                snapshot.directMediaCarried,
            ),
            modifier = Modifier.padding(start = 16.dp),
        )
    }
    item {
        RelaySettingRow(
            title = stringResource(
                R.string.diagnostics_direct_media_bytes_carried,
            ),
            subtitle = numberFormat.format(
                snapshot.directMediaBytesCarried,
            ),
            modifier = Modifier.padding(start = 16.dp),
        )
    }
    item {
        RelaySettingRow(
            title = stringResource(
                R.string.diagnostics_direct_media_fallbacks,
            ),
            subtitle = numberFormat.format(
                snapshot.directMediaFallbacks,
            ),
            modifier = Modifier.padding(start = 16.dp),
        )
    }
}
