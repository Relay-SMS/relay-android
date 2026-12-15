/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.license

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.EntitlementSource
import com.relay.sms.domain.licensing.TRIAL_LENGTH_MS
import com.relay.sms.licensing.LicenseKey
import com.relay.sms.licensing.LicenseStore
import com.relay.sms.ui.components.QrScannerScreen
import com.relay.sms.ui.components.RelayHint
import com.relay.sms.ui.components.RelaySectionLabel
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue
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
    var scannerOpen by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    // The analyzer decodes the same code frame after frame; only a
    // new payload is acted on, so an invalid code shows its error
    // once and pointing at a different code still works.
    var lastScannedText by remember { mutableStateOf<String?>(null) }
    val activatedText = stringResource(R.string.pro_key_activated)
    val invalidText = stringResource(R.string.pro_key_invalid)
    val unavailableText = stringResource(R.string.pro_key_unavailable)
    val scanInvalidText = stringResource(R.string.pro_key_scan_invalid)
    // Shared by the arrow button and the QR scanner: a scanned key
    // activates immediately, no extra tap.
    val activate = { key: String ->
        message = when (LicenseStore.activate(key)) {
            is LicenseKey.Result.Valid -> activatedText
            LicenseKey.Result.VerificationUnavailable -> unavailableText
            else -> invalidText
        }
        if (message == activatedText) keyText = ""
    }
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
                // Without imePadding the column kept the full screen
                // height and the keyboard covered the license-key
                // field at the bottom (Kristin, free mode). Shrinking
                // the scroll viewport by the IME height lets the
                // focused field scroll above the keyboard.
                .imePadding()
                .verticalScroll(scrollState)
                .padding(bottom = 32.dp),
        ) {
            ProCard(
                entitlement = entitlement,
                onStartTrial = { LicenseStore.startTrial() },
                onUpgrade = {
                    scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
                },
            )

            // License key (Kristin mockup 2026-12-14): label, then a
            // rounded container holding the pill input and the blue
            // circle arrow that activates — the arrow replaces the
            // old full-width Activate button. Input and arrow are
            // 48dp, matching the composer / search pill / send button.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 28.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
            ) {
                Text(
                    text = stringResource(R.string.pro_key_label),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                // Scan instead of typing/pasting: opens the shared
                // QR scanner; a scanned key activates right away.
                OutlinedButton(
                    onClick = {
                        scanError = null
                        lastScannedText = null
                        scannerOpen = true
                    },
                    modifier = Modifier.height(40.dp),
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                ) {
                    Icon(
                        Icons.Outlined.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.pro_key_scan),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 16.dp, vertical = 22.dp),
            ) {
                RelayTextField(
                    value = keyText,
                    onValueChange = { keyText = it },
                    placeholder = stringResource(R.string.pro_key_hint),
                    singleLine = true,
                    cornerRadius = 24.dp,
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 0.dp),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = { if (keyText.isNotBlank()) activate(keyText) },
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                )
                Spacer(Modifier.width(16.dp))
                val activateLabel = stringResource(R.string.pro_key_activate)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .alpha(if (keyText.isNotBlank()) 1f else 0.38f)
                        .clip(CircleShape)
                        .background(brandBlue())
                        .clickable(enabled = keyText.isNotBlank()) { activate(keyText) }
                        .semantics {
                            contentDescription = activateLabel
                            role = Role.Button
                        },
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = onBrandBlue(),
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            message?.let {
                Spacer(Modifier.height(8.dp))
                RelayHint(it)
            }
            val masked = LicenseStore.maskedKey()
            if (masked != null) {
                RelayHint(stringResource(R.string.pro_key_installed, masked))
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = {
                        LicenseStore.removeKey()
                        message = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .height(48.dp),
                ) {
                    Text(stringResource(R.string.pro_key_remove))
                }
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
                    item {
                        OutlinedButton(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                                .height(48.dp),
                        ) {
                            Text(stringResource(R.string.pro_cloud_button))
                        }
                    }
                }
            }
        }
    }
    if (scannerOpen) {
        BackHandler { scannerOpen = false }
        QrScannerScreen(
            title = stringResource(R.string.pro_key_scan_title),
            hint = stringResource(R.string.pro_key_scan_hint),
            scanError = scanError,
            onQrScanned = { text ->
                if (text != lastScannedText) {
                    lastScannedText = text
                    val key = LicenseKey.extractFromQrText(text)
                    if (key == null) {
                        scanError = scanInvalidText
                    } else {
                        scannerOpen = false
                        scanError = null
                        keyText = key
                        activate(key)
                    }
                }
            },
            onClose = { scannerOpen = false },
        )
    }
}

/**
 * The Pro card, matching Kristin's mockup exactly (2026-12-14,
 * Relay_pro.jpg, measured at 390px wide): brand-blue card with
 * 16dp side margins and 24dp corners, 28dp horizontal / 24dp
 * vertical padding, "Free trial" left / days remaining right, the
 * 9dp progress bar under that row, the bold headline, the muted
 * subtitle, the collapsed "Features" row (Kristin's supplied
 * arrow-down-circle glyph), then the white 48dp Upgrade pill
 * (composer/search height) and the trial-end line centered at the
 * bottom inside the card. Tapping Features slides the feature list
 * (13dp solid-check glyphs on 20dp rows) open above the Upgrade
 * button; it starts collapsed every time this screen is entered.
 * Other states keep the same shell so the page never changes shape.
 */
@Composable
private fun ProCard(
    entitlement: Entitlement,
    onStartTrial: () -> Unit,
    onUpgrade: () -> Unit,
) {
    val nowMs = System.currentTimeMillis()
    val onCard = onBrandBlue()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(brandBlue())
            .padding(horizontal = 28.dp, vertical = 24.dp),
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
                color = onCard,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            when {
                entitlement.onTrial -> Text(
                    text = stringResource(
                        R.string.pro_trial_days_left,
                        trialDaysLeft(entitlement.trialEndsAtMs, nowMs),
                    ),
                    color = onCard,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                entitlement.pro -> ProPill()
            }
        }
        if (entitlement.onTrial) {
            Spacer(Modifier.height(12.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(9.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(onCard.copy(alpha = 0.35f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(trialProgress(entitlement.trialEndsAtMs, nowMs))
                        .height(9.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(onCard),
                )
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.pro_card_headline),
            color = onCard,
            fontSize = 16.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.pro_card_subtitle),
            color = onCard.copy(alpha = 0.65f),
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )
        Spacer(Modifier.height(16.dp))
        val features = listOf(
            R.string.pro_include_linked_unlimited,
            R.string.pro_include_categories_delete,
            R.string.pro_include_filters,
            R.string.pro_include_pdf,
            R.string.pro_include_safety_emergency,
            R.string.pro_include_vault,
            R.string.pro_include_notes,
            R.string.pro_include_stickers,
            R.string.pro_include_uploads_packs,
            R.string.pro_include_recurring,
        )
        // Plain remember, deliberately not saveable: leaving the
        // screen destroys this composition, so Features is collapsed
        // again on return (Kristin).
        var featuresExpanded by remember { mutableStateOf(false) }
        val arrowRotation by animateFloatAsState(
            targetValue = if (featuresExpanded) 180f else 0f,
            animationSpec = tween(durationMillis = 300),
            label = "proFeaturesArrow",
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = featuresExpanded,
                    role = Role.Button,
                    onValueChange = { featuresExpanded = it },
                )
                .padding(vertical = 4.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_down_circle),
                contentDescription = null,
                tint = onCard,
                modifier = Modifier
                    .size(18.dp)
                    .rotate(arrowRotation),
            )
            Text(
                text = stringResource(R.string.pro_features),
                color = onCard,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        AnimatedVisibility(
            visible = featuresExpanded,
            enter = expandVertically(
                animationSpec = tween(durationMillis = 300),
                expandFrom = Alignment.Top,
            ) + fadeIn(animationSpec = tween(durationMillis = 300)),
            exit = shrinkVertically(
                animationSpec = tween(durationMillis = 300),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(animationSpec = tween(durationMillis = 300)),
        ) {
            Column {
                Spacer(Modifier.height(12.dp))
                features.forEach { res ->
                    Row(
                        // Top, not center: a wrapped feature ("Custom
                        // categories & delete after 24 / hrs" at a large
                        // font size) centered the check between its two
                        // lines. The icon's top padding centers it on the
                        // first line instead.
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier
                            .fillMaxWidth()
                            // Min, not fixed: a fixed 20dp row clipped
                            // descenders (the g in categories/messaging)
                            // against the next row.
                            .heightIn(min = 20.dp),
                    ) {
                        // Kristin's check-solid glyph (the existing
                        // ic_check_circle is the same disc-and-check path),
                        // 13dp as supplied, white on the blue card.
                        Icon(
                            painter = painterResource(R.drawable.ic_check_circle),
                            contentDescription = null,
                            tint = onCard,
                            modifier = Modifier
                                .padding(top = 3.dp)
                                .size(13.dp),
                        )
                        Text(
                            text = stringResource(res),
                            color = onCard,
                            // No font padding: the platform's extra
                            // ascent/descent padding pushed descenders
                            // past the line box and clipped them. Trim
                            // None + Center: the default style trims the
                            // extra leading off the first and last lines,
                            // so a wrapped feature's second line sat a
                            // full line-height below the first while
                            // separate rows sat closer — the gap above
                            // "hours" looked too big, worse at larger
                            // font sizes. Untrimmed, every line box is
                            // the same 18sp and baseline spacing is
                            // uniform wrapped or not; the row's 20dp
                            // minimum keeps the item rhythm.
                            style = TextStyle(
                                fontSize = 14.sp,
                                lineHeight = 18.sp,
                                platformStyle = PlatformTextStyle(
                                    includeFontPadding = false,
                                ),
                                lineHeightStyle = LineHeightStyle(
                                    alignment = LineHeightStyle.Alignment.Center,
                                    trim = LineHeightStyle.Trim.None,
                                ),
                            ),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
        val buttonText = when {
            entitlement.onTrial -> R.string.pro_upgrade_now
            !entitlement.pro && !entitlement.trialUsed -> R.string.pro_try_free
            !entitlement.pro -> R.string.pro_go_pro
            else -> null
        }
        if (buttonText != null) {
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = {
                    if (!entitlement.pro && !entitlement.trialUsed) onStartTrial() else onUpgrade()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = onCard,
                    contentColor = brandBlue(),
                ),
            ) {
                Text(
                    text = stringResource(buttonText),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = statusText(entitlement),
            modifier = Modifier.fillMaxWidth(),
            color = onCard.copy(alpha = 0.65f),
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
        )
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
