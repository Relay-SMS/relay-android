/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.license

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.EntitlementSource
import com.relay.sms.domain.licensing.TRIAL_LENGTH_MS
import com.relay.sms.licensing.LicenseKey
import com.relay.sms.licensing.LicenseStore
import com.relay.sms.ui.components.RelayHint
import com.relay.sms.ui.components.RelaySectionLabel
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import kotlin.math.ceil

/**
 * Settings → Relay Pro (above Linked devices): the plan status, what Pro
 * includes, what stays free, the 7-day trial start, license-key entry /
 * removal, and — only once Pro is active — the Relay Cloud section,
 * shown disabled because the Cloud service and its billing backend do
 * not exist yet (launch-safe: nothing here can be bought or enabled).
 *
 * Key activation verifies a signed offline key (see [LicenseKey]); while
 * no backend public key is embedded it answers "not available yet"
 * rather than blaming the key. There is no onboarding and no purchase
 * flow in this barebones version.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelayProScreen(onBack: () -> Unit) {
    val entitlement = rememberEntitlement()
    var keyText by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    val activatedText = stringResource(R.string.pro_key_activated)
    val invalidText = stringResource(R.string.pro_key_invalid)
    val unavailableText = stringResource(R.string.pro_key_unavailable)
    LaunchedEffect(Unit) { LicenseStore.refresh() }
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.pro_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .padding(bottom = 32.dp),
        ) {
            TrialCard(
                entitlement = entitlement,
                onStartTrial = { LicenseStore.startTrial() },
                onUpgrade = {
                    scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
                },
            )
            Spacer(Modifier.height(8.dp))
            RelayHint(statusText(entitlement))
            Spacer(Modifier.height(16.dp))
            RelaySectionLabel(stringResource(R.string.pro_includes_title))
            RelayHint(stringResource(R.string.pro_includes_body))
            Spacer(Modifier.height(16.dp))
            RelaySectionLabel(stringResource(R.string.pro_free_title))
            RelayHint(stringResource(R.string.pro_free_body))
            Spacer(Modifier.height(24.dp))

            RelaySectionLabel(stringResource(R.string.pro_key_label))
            val masked = LicenseStore.maskedKey()
            if (masked != null) {
                RelayHint(stringResource(R.string.pro_key_installed, masked))
                OutlinedButton(
                    onClick = {
                        LicenseStore.removeKey()
                        message = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                ) {
                    Text(stringResource(R.string.pro_key_remove))
                }
                Spacer(Modifier.height(12.dp))
            }
            OutlinedTextField(
                value = keyText,
                onValueChange = { keyText = it },
                label = { Text(stringResource(R.string.pro_key_hint)) },
                singleLine = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    message = when (LicenseStore.activate(keyText)) {
                        is LicenseKey.Result.Valid -> activatedText
                        LicenseKey.Result.VerificationUnavailable -> unavailableText
                        else -> invalidText
                    }
                    if (message == activatedText) keyText = ""
                },
                enabled = keyText.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                Text(stringResource(R.string.pro_key_activate))
            }
            message?.let {
                Spacer(Modifier.height(8.dp))
                RelayHint(it)
            }

            // Cloud is an add-on to Pro: the section appears only once
            // Pro is active, and stays disabled until the Cloud service
            // and billing backend exist.
            if (entitlement.pro) {
                Spacer(Modifier.height(24.dp))
                RelaySectionLabel(stringResource(R.string.pro_cloud_title))
                RelaySettingsGroup {
                    item {
                        RelaySettingRow(
                            icon = Icons.Outlined.Cloud,
                            title = stringResource(R.string.pro_cloud_title),
                            subtitle = stringResource(R.string.pro_cloud_body),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                ) {
                    Text(stringResource(R.string.pro_cloud_button))
                }
            }
        }
    }
}

/**
 * The trial card (Kristin's mockup, 2026-12-12): radius 22dp, 20dp
 * padding. During the trial "Free trial" sits left and the days
 * remaining right, with the progress bar (8dp, full width) 16dp
 * below the description and 16dp above the button. Before any
 * trial the button is "Try Pro free" (only when never trialed);
 * after a used/expired trial it is "Go Pro"; during the trial it
 * is "Upgrade now". The title row carries nothing else, so it
 * never crowds.
 */
@Composable
private fun TrialCard(
    entitlement: Entitlement,
    onStartTrial: () -> Unit,
    onUpgrade: () -> Unit,
) {
    val nowMs = System.currentTimeMillis()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(20.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(
                    if (entitlement.onTrial) R.string.pro_free_trial else R.string.pro_title,
                ),
                style = MaterialTheme.typography.titleLarge,
            )
            when {
                entitlement.onTrial -> Text(
                    text = stringResource(
                        R.string.pro_trial_days_left,
                        trialDaysLeft(entitlement.trialEndsAtMs, nowMs),
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                entitlement.pro -> ProPill()
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.pro_card_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (entitlement.onTrial) {
            Spacer(Modifier.height(16.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.surface),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(trialProgress(entitlement.trialEndsAtMs, nowMs))
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
        }
        val buttonText = when {
            entitlement.onTrial -> R.string.pro_upgrade_now
            !entitlement.pro && !entitlement.trialUsed -> R.string.pro_try_free
            !entitlement.pro -> R.string.pro_go_pro
            else -> null
        }
        if (buttonText != null) {
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    if (!entitlement.pro && !entitlement.trialUsed) onStartTrial() else onUpgrade()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(buttonText))
            }
        }
    }
}

/** Whole days of trial remaining, rounded up; 0 once it has ended. */
internal fun trialDaysLeft(trialEndsAtMs: Long?, nowMs: Long): Int {
    val remaining = (trialEndsAtMs ?: return 0) - nowMs
    if (remaining <= 0) return 0
    return ceil(remaining.toDouble() / (24L * 60L * 60L * 1000L)).toInt()
}

/** Elapsed fraction of the trial, 0f..1f, for the progress bar. */
internal fun trialProgress(trialEndsAtMs: Long?, nowMs: Long): Float {
    val ends = trialEndsAtMs ?: return 0f
    val remaining = (ends - nowMs).coerceIn(0L, TRIAL_LENGTH_MS)
    return 1f - remaining.toFloat() / TRIAL_LENGTH_MS.toFloat()
}

/** The one-line plan status under the Relay Pro title. */
@Composable
private fun statusText(entitlement: Entitlement): String {
    val date = entitlement.expiresAtMs?.let {
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it))
    }
    return when {
        entitlement.onTrial && date != null ->
            stringResource(R.string.pro_status_trial_until, date)
        entitlement.pro && entitlement.source == EntitlementSource.SYNCED_FROM_PHONE ->
            stringResource(R.string.pro_status_synced)
        entitlement.pro && date != null ->
            stringResource(R.string.pro_status_active_until, date)
        entitlement.pro && entitlement.source == EntitlementSource.LICENSE_KEY ->
            stringResource(R.string.pro_status_lifetime)
        entitlement.pro -> stringResource(R.string.pro_status_active)
        LicenseStore.maskedKey() != null -> stringResource(R.string.pro_status_expired)
        entitlement.trialUsed -> stringResource(R.string.pro_status_trial_ended)
        else -> stringResource(R.string.pro_status_free)
    }
}
