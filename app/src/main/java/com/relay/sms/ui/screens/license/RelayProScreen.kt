/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.license

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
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
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.EntitlementSource
import com.relay.sms.domain.licensing.PLAN_TRIAL
import com.relay.sms.domain.licensing.TRIAL_LENGTH_MS
import com.relay.sms.licensing.ActivationOutcome
import com.relay.sms.licensing.LicenseActivationSync
import com.relay.sms.licensing.LicenseKey
import com.relay.sms.licensing.LicenseStore
import com.relay.sms.licensing.OTHER_PHONE_REASONS
import com.relay.sms.licensing.PendingLicenseChange
import com.relay.sms.licensing.RemoveKeyResult
import com.relay.sms.licensing.TrialActivationClient
import com.relay.sms.licensing.TrialClaimOutcome
import com.relay.sms.ui.components.QrScannerScreen
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayGroupScope
import com.relay.sms.ui.components.RelayHint
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelaySectionLabel
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
 * Key activation verifies a signed offline key (see [LicenseKey])
 * against the embedded kid-1 backend public key, installs it
 * locally at once, and claims it on the server immediately
 * when online (see [LicenseActivationSync]); offline, the
 * claim is retried opportunistically. A key the server says
 * lives on another phone, or is revoked, explains itself
 * here and grants nothing until re-activated on this phone.
 * Removing the key releases the server claim first and
 * only removes locally after the acknowledgement; offline
 * it prompts to connect and retry instead of removing
 * silently (Kristin 2026-12-18). Remove is also how a
 * website cancellation or refund is confirmed (Kristin
 * 2026-12-19): a confirmed monthly/annual cancellation
 * removes the key and activation but keeps Pro until the
 * paid period ends, with the cancelled card, Manage and
 * Renew, and the key entry / scan below to re-add the key
 * when renewing.
 * There is no onboarding and no purchase flow in this
 * barebones version.
 */
/**
 * Returning to the Pro screen already open -- unlock or
 * app-switch landing back here -- is the same explicit
 * moment as opening it: if the screen was already open
 * when they renewed or changed plan on the website, the
 * open check never re-runs (Kristin 2026-12-19). The
 * first resume is the open itself, already checked by
 * the screen; only later resumes re-check, floored
 * inside. The check never confirms a pending website
 * cancellation or refund — only Remove does.
 */
@Composable
private fun ProScreenLicenseCheck(onClientKnown: (Boolean) -> Unit) {
    LaunchedEffect(Unit) {
        LicenseStore.refresh()
        // Opening the Pro screen is the explicit moment
        // the claim is re-checked (floored inside so
        // repeat opens cannot hammer).
        LicenseActivationSync.onProScreenOpened()
        onClientKnown(!LicenseActivationSync.isHubDevice())
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var resumedOnce = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (resumedOnce) {
                    LicenseActivationSync.onProScreenOpened()
                }
                resumedOnce = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

@Suppress("LongMethod")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelayProScreen(
    onBack: () -> Unit,
    deepLinkKey: String? = null,
    onDeepLinkKeyConsumed: () -> Unit = {},
) {
    val entitlement = rememberEntitlement()
    val pendingRemove by LicenseStore.pendingRemoveChange.collectAsStateWithLifecycle()
    var keyText by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var scannerOpen by remember { mutableStateOf(false) }
    var removeState by remember { mutableStateOf(RemoveUiState.HIDDEN) }
    var scanError by remember { mutableStateOf<String?>(null) }
    // Analyzer decodes frame after frame; only new payloads act.
    var lastScannedText by remember { mutableStateOf<String?>(null) }
    val invalidText = stringResource(R.string.pro_key_invalid)
    val unavailableText = stringResource(R.string.pro_key_unavailable)
    val scanInvalidText = stringResource(R.string.pro_key_scan_invalid)
    val savedOfflineText = stringResource(R.string.pro_key_saved_offline)
    val otherPhoneText = stringResource(R.string.pro_key_other_phone)
    val revokedText = stringResource(R.string.pro_key_revoked)
    val expiredText = stringResource(R.string.pro_status_expired)
    val clientModeText = stringResource(R.string.pro_key_client_mode)
    val removeSupersededText =
        stringResource(R.string.pro_remove_superseded)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // A linked device inherits Pro from the hub phone and
    // never activates a key of its own. Unknown until read;
    // activation waits for the answer rather than guessing.
    var isClient by remember { mutableStateOf<Boolean?>(null) }
    // The server's verdict on a claim, as the message line.
    // Offline (Unavailable) keeps the local message: a signed
    // key already works, a legacy key is saved for later.
    // Successful activation needs no message line under the entry:
    // the activated card itself is the confirmation (Kristin,
    // 2026-12-17). Errors and the saved-offline note still show.
    val claimMessage = { outcome: ActivationOutcome?, offlineText: String? ->
        claimMessageText(
            outcome,
            offlineText,
            otherPhoneText,
            expiredText,
            revokedText,
            invalidText,
        )
    }
    // Shared by the arrow button and the QR scanner: a scanned key
    // activates immediately, no extra tap. The key installs
    // locally first (a signed key works offline at once), then
    // the claim goes to the server immediately when online.
    val activate = { key: String ->
        if (isClient == true) {
            message = clientModeText
        } else {
            when (LicenseStore.activate(key)) {
                is LicenseKey.Result.Valid -> {
                    message = null
                    keyText = ""
                    scope.launch {
                        message = claimMessage(
                            LicenseActivationSync.activateNow(),
                            null,
                        )
                    }
                }
                LicenseKey.Result.NeedsServer -> {
                    message = savedOfflineText
                    keyText = ""
                    scope.launch {
                        message = claimMessage(
                            LicenseActivationSync.activateNow(),
                            savedOfflineText,
                        )
                    }
                }
                LicenseKey.Result.VerificationUnavailable ->
                    message = unavailableText
                else -> message = invalidText
            }
        }
    }
    // Remove key, server first (Kristin 2026-12-18): busy
    // while releasing, prompt only if unreachable.
    val attemptRemove: () -> Unit = {
        removeState = RemoveUiState.BUSY
        scope.launch {
            removeState = when (LicenseActivationSync.removeKeyNow()) {
                RemoveKeyResult.REMOVED, RemoveKeyResult.NO_KEY -> {
                    message = null
                    RemoveUiState.HIDDEN
                }
                RemoveKeyResult.NEEDS_CONNECTION ->
                    RemoveUiState.NEEDS_CONNECTION
                RemoveKeyResult.SUPERSEDED -> {
                    message = removeSupersededText
                    RemoveUiState.HIDDEN
                }
            }
        }
    }
    ProScreenLicenseCheck { isClient = it }
    // Account-page "Add to Relay" deep link (Kristin
    // 2026-12-23): the key arrives from the browser on this
    // phone, but nothing activates until the user confirms
    // here — a stray link tap must never swap the installed
    // license silently. Cancel leaves everything untouched.
    var deepLinkConfirmKey by remember { mutableStateOf<String?>(null) }
    var trialChecking by remember { mutableStateOf(false) }
    // Trial claim could not reach the service: popup, not
    // bottom-of-screen text (Kristin 2026-12-24).
    var trialFailureText by remember { mutableStateOf<String?>(null) }
    val trialNoInternetText = stringResource(R.string.pro_trial_no_internet)
    val trialServerText =
        stringResource(R.string.pro_trial_server_unavailable)
    val trialAlreadyUsedText =
        stringResource(R.string.pro_trial_already_used)
    LaunchedEffect(deepLinkKey) {
        if (!deepLinkKey.isNullOrBlank()) {
            deepLinkConfirmKey = deepLinkKey
            onDeepLinkKeyConsumed()
        }
    }
    val scrollState = rememberScrollState()
    fun startTrialClaim() {
        if (trialChecking) return
        trialChecking = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                TrialActivationClient.claim(context)
            }
            trialChecking = false
            when (outcome) {
                is TrialClaimOutcome.Active -> {
                    LicenseStore.applyServerTrial(outcome.expiresAtMs)
                    trialFailureText = null
                }
                TrialClaimOutcome.AlreadyUsed -> {
                    LicenseStore.markTrialAlreadyUsed()
                    trialFailureText = null
                    message = trialAlreadyUsedText
                }
                TrialClaimOutcome.Offline ->
                    trialFailureText = trialNoInternetText
                TrialClaimOutcome.ServerUnavailable ->
                    trialFailureText = trialServerText
            }
        }
    }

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
            PendingRemoveHint(pendingRemove)
            ProCard(
                entitlement = entitlement,
                maskedKey = LicenseStore.maskedKey(),
                onRemoveKey = { removeState = RemoveUiState.CONFIRM },
                onStartTrial = { startTrialClaim() },
                trialChecking = trialChecking,
                onUpgrade = {
                    scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
                },
                onManage = { openManageAccount(context, entitlement) },
            )

            // License key (Kristin, 2026-12-15): a group of three —
            // a "Scan QR code" row like the Devices "Link a device"
            // row (round icon badge, title, short subtext, chevron)
            // on top, then the manual entry row: the pill input and
            // the blue circle arrow that activates, then Manage
            // (Kristin, 2026-12-19: always shown, even before a
            // license was ever entered here — a new phone still
            // needs the way back to Licenses & orders). Scanning
            // fills and activates with no extra tap; pasting plus
            // the arrow does the same. Input and arrow are 48dp,
            // matching the composer / search pill / send button.
            Text(
                text = stringResource(R.string.pro_key_label),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = 28.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
            )
            if (isClient == true) {
                RelayHint(clientModeText)
                Spacer(Modifier.height(8.dp))
            }
            RelaySettingsGroup {
                item(
                    onClick = {
                        scanError = null
                        lastScannedText = null
                        scannerOpen = true
                    },
                ) {
                    RelaySettingRow(
                        icon = Icons.Outlined.QrCodeScanner,
                        title = stringResource(R.string.pro_key_scan),
                        subtitle = stringResource(R.string.pro_key_scan_subtitle),
                        chevron = true,
                    )
                }
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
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
                }
                manageAccountItem(entitlement) {
                    openManageAccount(context, entitlement)
                }
            }
            message?.let {
                Spacer(Modifier.height(8.dp))
                RelayHint(it)
            }
            trialFailureText?.let { failureText ->
                RelayDialog(
                    onDismissRequest = { trialFailureText = null },
                    title = stringResource(
                        R.string.pro_trial_no_internet_title,
                    ),
                    content = { Text(failureText) },
                    confirmButton = {
                        RelayPillButton(
                            text = stringResource(R.string.action_retry),
                            onClick = {
                                trialFailureText = null
                                startTrialClaim()
                            },
                        )
                    },
                    dismissButton = {
                        RelayTextButton(
                            text = stringResource(R.string.action_cancel),
                            onClick = { trialFailureText = null },
                        )
                    },
                )
            }
            val masked = LicenseStore.maskedKey()
            // The activated card already shows the installed key
            // and its Remove button (Kristin mockup); the rows
            // below remain for a key that is NOT the active grant
            // (blocked / expired), where they explain themselves.
            if (masked != null &&
                entitlement.source != EntitlementSource.LICENSE_KEY
            ) {
                RelayHint(stringResource(R.string.pro_key_installed, masked))
                val blockedReason = entitlement.keyBlockedReason
                if (blockedReason != null) {
                    RelayHint(
                        when {
                            blockedReason in OTHER_PHONE_REASONS -> otherPhoneText
                            blockedReason == "expired" -> expiredText
                            else -> revokedText
                        },
                    )
                }
                if (blockedReason in OTHER_PHONE_REASONS && isClient != true) {
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                message = claimMessage(
                                    LicenseActivationSync.activateNow(),
                                    savedOfflineText,
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .height(48.dp),
                    ) {
                        Text(stringResource(R.string.pro_key_use_this_phone))
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = { removeState = RemoveUiState.CONFIRM },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .height(53.dp),
                ) {
                    Text(
                        text = stringResource(R.string.pro_key_remove),
                        style = RelayText.PrimaryButtonText,
                    )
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
    deepLinkConfirmKey?.let { key ->
        RelayDialog(
            onDismissRequest = { deepLinkConfirmKey = null },
            title = stringResource(R.string.pro_key_deeplink_title),
            content = {
                Text(
                    text = stringResource(
                        R.string.pro_key_deeplink_body,
                        LicenseStore.maskedKeyFor(key),
                    ),
                )
            },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.pro_key_activate),
                    onClick = {
                        deepLinkConfirmKey = null
                        activate(key)
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { deepLinkConfirmKey = null },
                )
            },
        )
    }
    RemoveKeyDialogs(
        state = removeState,
        isSubscription = manageAccountKind(entitlement) == ManageAccountKind.SUBSCRIPTION,
        pendingAction = pendingRemove?.action,
        onDismiss = { removeState = RemoveUiState.HIDDEN },
        onAttemptRemove = attemptRemove,
    )
    if (scannerOpen) {
        LicenseQrScanner(
            scanError = scanError,
            onScanned = { text ->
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
 *
 * Activated paid state (Kristin mockup, 2026-12-17): the same blue
 * card, "Relay Pro" left and the plan right (Lifetime / Annual /
 * Monthly), the installed-key pill (check glyph, #1A3BA6 at 50%
 * fill, white text at 75%), the full-width Remove license key pill,
 * and the active / expiry line centered below. An active
 * auto-renewing subscription has no progress bar or days-left
 * count — Kristin wants it forgettable, not a countdown. A
 * cancelled monthly/annual plan drops the Monthly/Annual
 * label: the header is "Relay Pro" left, days left right on
 * the same line (Kristin 2026-12-22, one line not two), with
 * a progress bar below for the final period, so
 * the user sees what is left for that month (Kristin
 * 2026-12-21); the status line below names the date Pro
 * stays active until. Confirming the cancellation removes
 * the key and activation (Remove, as the website instructs)
 * while Pro stays until expiry; a legacy key still installed
 * shows the same card with its Remove button. The
 * cancelled card also carries a full-width Renew pill (Kristin
 * 2026-12-19) opening Licenses & orders (or Play subscriptions),
 * where renewal resumes. With no local key the pill says the
 * plan is cancelled and active until period end — never that
 * a key is installed on the phone — Renew stays (Manage is
 * the third row of the license-key group below, never a
 * second copy on this card),
 * and there is no Remove button. A linked tablet inherits
 * the same cancelled grant from the hub.
 */
@Composable
private fun ProCard(
    entitlement: Entitlement,
    maskedKey: String?,
    onRemoveKey: () -> Unit,
    onStartTrial: () -> Unit,
    trialChecking: Boolean = false,
    onUpgrade: () -> Unit,
    onManage: () -> Unit,
) {
    val nowMs = System.currentTimeMillis()
    val onCard = onBrandBlue()
    // A hub trial synced to a linked tablet arrives as a synced
    // grant (plan = trial), not source TRIAL — it must keep the
    // trial card, never the activated-license card.
    val trial = entitlement.onTrial ||
        (entitlement.pro && entitlement.plan == PLAN_TRIAL)
    val activated = entitlement.pro && !trial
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
                text = if (trial) {
                    stringResource(R.string.pro_free_trial)
                } else {
                    stringResource(R.string.pro_title)
                },
                color = onCard,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            when {
                trial -> Text(
                    text = stringResource(
                        R.string.pro_trial_days_left,
                        trialDaysLeft(entitlement.trialEndsAtMs, nowMs),
                    ),
                    color = onCard,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                activated && showsRenewButton(entitlement) -> Text(
                    text = stringResource(
                        R.string.pro_trial_days_left,
                        cancelledDaysLeft(
                            entitlement.expiresAtMs,
                            nowMs,
                        ),
                    ),
                    color = onCard,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                activated -> Text(
                    text = planLabel(entitlement),
                    color = onCard,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        if (activated) {
            ActivatedCardBody(
                entitlement = entitlement,
                maskedKey = maskedKey,
                nowMs = nowMs,
                onRemoveKey = onRemoveKey,
                onManage = onManage,
            )
            return@Column
        }
        if (trial) {
            Spacer(Modifier.height(12.dp))
            ProProgressBar(
                progress = trialProgress(entitlement.trialEndsAtMs, nowMs),
            )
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
            trial -> R.string.pro_upgrade_now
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
                enabled = !trialChecking,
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
                    text = if (trialChecking) {
                        stringResource(R.string.pro_trial_checking)
                    } else {
                        stringResource(buttonText)
                    },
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

@Composable
private fun LicenseQrScanner(
    scanError: String?,
    onScanned: (String) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler { onClose() }
    QrScannerScreen(
        title = stringResource(R.string.pro_key_scan_title),
        hint = stringResource(R.string.pro_key_scan_hint),
        scanError = scanError,
        onQrScanned = onScanned,
        onClose = onClose,
    )
}

/** Website cancel/refund waiting for Remove here (24h window). */
@Composable
private fun PendingRemoveHint(pending: PendingLicenseChange?) {
    pending?.let {
        RelayHint(
            stringResource(
                if (it.action == "refund") {
                    R.string.pro_pending_refund_waiting
                } else {
                    R.string.pro_pending_cancel_waiting
                },
            ),
        )
        Spacer(Modifier.height(8.dp))
    }
}

/** Plans that read as Lifetime in the card header. */
private val LIFETIME_PLANS = setOf("lifetime", "lifetime_cloud", "beta")

/**
 * The activated card's top-right plan label. The server names the
 * plan at activation; before that verdict lands (offline signed
 * key) a key with no expiry is lifetime and a key with one is a
 * subscription whose interval is not known yet — never guessed.
 */
@Composable
private fun planLabel(entitlement: Entitlement): String =
    stringResource(
        when {
            entitlement.plan == "annual" -> R.string.pro_plan_annual
            entitlement.plan == "monthly" -> R.string.pro_plan_monthly
            entitlement.plan in LIFETIME_PLANS -> R.string.pro_plan_lifetime
            entitlement.expiresAtMs == null -> R.string.pro_plan_lifetime
            else -> R.string.pro_plan_subscription
        },
    )

/**
 * The activated paid card body (Kristin mockup, 2026-12-17):
 * installed-key pill, full-width Remove pill, Renew pill on a
 * cancelled plan, and the status line. Cancelled monthly/
 * annual also shows days left + progress bar; active
 * auto-renewing plans show neither.
 */
@Composable
private fun ActivatedCardBody(
    entitlement: Entitlement,
    maskedKey: String?,
    nowMs: Long,
    onRemoveKey: () -> Unit,
    onManage: () -> Unit,
) {
    val onCard = onBrandBlue()
    val localKey = entitlement.source == EntitlementSource.LICENSE_KEY &&
        maskedKey != null
    if (showsRenewButton(entitlement)) {
        // Days left sits in the header row (Kristin
        // 2026-12-22); only the bar remains here.
        Spacer(Modifier.height(12.dp))
        ProProgressBar(
            progress = cancelledSubscriptionProgress(
                entitlement.expiresAtMs,
                nowMs,
            ),
        )
    }
    Spacer(Modifier.height(20.dp))
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            // Kristin's pill fill (updated mockup 2026-12-18): darker #1A3BA6 at 85%.
            .background(Color(0xFF1A3BA6).copy(alpha = 0.85f))
            .padding(horizontal = 18.dp),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_check_circle),
            contentDescription = null,
            tint = onCard,
            modifier = Modifier.size(22.dp),
        )
        var pillFontSize by remember(
            maskedKey,
            localKey,
            entitlement.cancelAtPeriodEnd,
        ) { mutableStateOf(13f) }
        Text(
            text = when {
                localKey ->
                    stringResource(R.string.pro_key_installed, maskedKey)
                // Cancelled with no local key (the key was
                // removed to confirm the cancellation, here
                // or on the hub): never claim a key is
                // installed on the phone.
                showsRenewButton(entitlement) ->
                    stringResource(R.string.pro_cancelled_active_pill)
                else ->
                    stringResource(R.string.pro_key_installed_phone)
            },
            // Kristin's exact pill text: white at 75%.
            color = onCard.copy(alpha = 0.75f),
            // One line inside the 48dp pill, auto-fit: shrink
            // until the whole line fits (floor 11sp), ellipsis
            // only beyond that.
            fontSize = pillFontSize.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            onTextLayout = { layout ->
                if (layout.hasVisualOverflow && pillFontSize > 11f) {
                    pillFontSize = (pillFontSize - 1f).coerceAtLeast(11f)
                }
            },
            modifier = Modifier
                .weight(1f)
                .padding(start = 12.dp),
        )
    }
    // No Manage button on the card (Kristin, 2026-12-19):
    // Manage is the third row of the license-key group below,
    // shown in every state — the card copy was a duplicate.
    // Remove stays, full width; Renew below still opens the
    // same Licenses & orders destination.
    if (localKey) {
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onRemoveKey,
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
                text = stringResource(R.string.pro_key_remove),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
    if (showsRenewButton(entitlement)) {
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onManage,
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
                text = stringResource(R.string.pro_renew),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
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

/**
 * A cancelled monthly/annual plan still in its paid period: the
 * blue card keeps the normal activated header, shows days
 * left + progress bar, a Renew pill, and the cancelled
 * status line below it.
 * Renew opens the same destination as Manage (Licenses & orders,
 * or Play subscriptions for Play-bought plans), where renewal
 * resumes and the key/QR is available to re-add below if the key
 * was removed to confirm the cancellation; the button itself
 * never contacts the license server.
 */
internal fun showsRenewButton(entitlement: Entitlement): Boolean =
    entitlement.pro &&
        entitlement.cancelAtPeriodEnd &&
        entitlement.expiresAtMs != null

/**
 * The Manage row, third item of the license-key group under
 * Scan QR / Enter your key, shown in every state (Kristin
 * 2026-12-19): even with no license ever entered here, a new
 * phone needs the way back to Licenses & orders.
 */
private fun RelayGroupScope.manageAccountItem(
    entitlement: Entitlement,
    onManage: () -> Unit,
) {
    item(onClick = onManage) {
        RelaySettingRow(
            icon = Icons.Outlined.PersonOutline,
            title = stringResource(R.string.pro_manage),
            subtitle = stringResource(manageAccountSubtitle(entitlement)),
            chevron = true,
        )
    }
}

/** The server's verdict on a claim, as the message line. */
private fun claimMessageText(
    outcome: ActivationOutcome?,
    offlineText: String?,
    otherPhoneText: String,
    expiredText: String,
    revokedText: String,
    invalidText: String,
): String? = when (outcome) {
    is ActivationOutcome.Claimed -> null
    is ActivationOutcome.Blocked -> when {
        outcome.reason in OTHER_PHONE_REASONS -> otherPhoneText
        outcome.reason == "expired" -> expiredText
        else -> revokedText
    }
    is ActivationOutcome.Rejected -> invalidText
    ActivationOutcome.Unavailable, null -> offlineText
}

/**
 * Remove-key flow states (Kristin 2026-12-18): confirm,
 * then busy while the server release is attempted, then
 * either gone (acknowledged, removed locally) or the
 * connection prompt. The prompt appears only on failure —
 * a successful removal never prompts.
 */
private enum class RemoveUiState { HIDDEN, CONFIRM, BUSY, NEEDS_CONNECTION }

/** The remove-key dialog for [state]; nothing when hidden. */
@Composable
private fun RemoveKeyDialogs(
    state: RemoveUiState,
    isSubscription: Boolean,
    pendingAction: String?,
    onDismiss: () -> Unit,
    onAttemptRemove: () -> Unit,
) {
    when (state) {
        RemoveUiState.HIDDEN -> Unit
        RemoveUiState.CONFIRM, RemoveUiState.BUSY ->
            RemoveKeyConfirmDialog(
                busy = state == RemoveUiState.BUSY,
                isSubscription = isSubscription,
                pendingAction = pendingAction,
                onDismiss = onDismiss,
                onRemove = onAttemptRemove,
            )
        RemoveUiState.NEEDS_CONNECTION ->
            RemoveKeyOfflineDialog(
                onDismiss = onDismiss,
                onRetry = onAttemptRemove,
            )
    }
}

/**
 * Remove-key confirmation: Cancel left, Remove right.
 * A subscription gets the cancellation wording (Kristin
 * 2026-12-19): if cancelling was started on the website,
 * Remove confirms it and Pro stays until period end;
 * otherwise Pro is removed now — no false promise either
 * way. While [busy] the release is in flight: spinner in
 * the body, both buttons disabled, and the dialog cannot
 * be dismissed out from under the attempt.
 */
@Composable
private fun RemoveKeyConfirmDialog(
    busy: Boolean,
    isSubscription: Boolean,
    pendingAction: String?,
    onDismiss: () -> Unit,
    onRemove: () -> Unit,
) {
    RelayDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = stringResource(R.string.pro_remove_confirm_title),
        content = {
            Text(
                stringResource(
                    when (pendingAction) {
                        "cancel" ->
                            R.string.pro_remove_confirm_body_pending_cancel
                        "refund" ->
                            R.string.pro_remove_confirm_body_pending_refund
                        else -> if (isSubscription) {
                            R.string.pro_remove_confirm_body_subscription
                        } else {
                            R.string.pro_remove_confirm_body
                        }
                    },
                ),
            )
            if (busy) {
                Spacer(Modifier.height(16.dp))
                CircularProgressIndicator(
                    modifier = Modifier
                        .size(24.dp)
                        .align(Alignment.CenterHorizontally),
                )
            }
        },
        confirmButton = {
            RelayDestructiveButton(
                text = stringResource(R.string.pro_remove_action),
                onClick = onRemove,
                enabled = !busy,
            )
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss,
                enabled = !busy,
            )
        },
    )
}

/**
 * The server could not be reached, so the key was NOT
 * removed (Kristin 2026-12-18): prompt to turn the
 * internet on / open a connection, Cancel left, Retry
 * right as the primary (blue pill) button.
 */
@Composable
private fun RemoveKeyOfflineDialog(onDismiss: () -> Unit, onRetry: () -> Unit) {
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.pro_remove_offline_title),
        content = {
            Text(stringResource(R.string.pro_remove_offline_body))
        },
        confirmButton = {
            RelayPillButton(
                text = stringResource(R.string.action_retry),
                onClick = onRetry,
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

/** Licenses & orders in the Relay account on the website. */
internal const val ACCOUNT_LICENSES_URL =
    "https://getrelaysms.com/account.html?tab=licenses"

internal enum class ManageAccountKind { SUBSCRIPTION, LIFETIME, TRIAL, FREE }

/** Which account-management copy the current state gets. */
internal fun manageAccountKind(entitlement: Entitlement): ManageAccountKind {
    val trial = entitlement.onTrial ||
        (entitlement.pro && entitlement.plan == PLAN_TRIAL)
    return when {
        trial -> ManageAccountKind.TRIAL
        entitlement.pro && (
            entitlement.plan == "monthly" ||
                entitlement.plan == "annual" ||
                entitlement.expiresAtMs != null
            ) ->
            ManageAccountKind.SUBSCRIPTION
        entitlement.pro -> ManageAccountKind.LIFETIME
        else -> ManageAccountKind.FREE
    }
}

/** Google Play subscription management for Play-bought plans. */
internal const val PLAY_SUBSCRIPTIONS_URL =
    "https://play.google.com/store/account/subscriptions?package=com.relay.sms"

/**
 * Manage routing, same UI either way: a subscription installed
 * from Google Play is managed in Play; F-Droid/website installs
 * (and Lifetime, for the key/QR and 14-day refund) go to the
 * Relay account's Licenses & orders.
 */
internal fun manageAccountUrl(entitlement: Entitlement, playInstalled: Boolean): String =
    if (playInstalled &&
        manageAccountKind(entitlement) == ManageAccountKind.SUBSCRIPTION
    ) {
        PLAY_SUBSCRIPTIONS_URL
    } else {
        ACCOUNT_LICENSES_URL
    }

private fun openManageAccount(context: Context, entitlement: Entitlement) {
    val installer = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.packageManager
                .getInstallSourceInfo(context.packageName)
                .installingPackageName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getInstallerPackageName(context.packageName)
        }
    }.getOrNull()
    val url = manageAccountUrl(entitlement, installer == "com.android.vending")
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
}

private fun manageAccountSubtitle(entitlement: Entitlement): Int =
    when (manageAccountKind(entitlement)) {
        ManageAccountKind.SUBSCRIPTION -> R.string.pro_manage_subscription_subtitle
        ManageAccountKind.LIFETIME -> R.string.pro_manage_lifetime_subtitle
        ManageAccountKind.TRIAL -> R.string.pro_manage_trial_subtitle
        ManageAccountKind.FREE -> R.string.pro_manage_free_subtitle
    }

/** The trial card's 9dp progress bar. */
@Composable
private fun ProProgressBar(progress: Float) {
    val onCard = onBrandBlue()
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(9.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(onCard.copy(alpha = 0.35f)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .height(9.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(onCard),
        )
    }
}

/** Whole days remaining, rounded up; 0 once it has ended. */
internal fun trialDaysLeft(trialEndsAtMs: Long?, nowMs: Long): Int {
    val remaining = (trialEndsAtMs ?: return 0) - nowMs
    if (remaining <= 0) return 0
    return ceil(remaining.toDouble() / (24L * 60L * 60L * 1000L)).toInt()
}

/** Cancelled monthly/annual only: whole days left, rounded up. */
internal fun cancelledDaysLeft(expiresAtMs: Long?, nowMs: Long): Int =
    trialDaysLeft(expiresAtMs, nowMs)

/**
 * Cancelled monthly/annual only: elapsed fraction of the final
 * monthly period (annual cancellation ends at the current
 * monthly cycle end), for the progress bar.
 */
internal fun cancelledSubscriptionProgress(
    expiresAtMs: Long?,
    nowMs: Long,
): Float {
    val ends = expiresAtMs ?: return 0f
    val periodMs = 30L * 24L * 60L * 60L * 1000L
    val remaining = (ends - nowMs).coerceIn(0L, periodMs)
    return 1f - remaining.toFloat() / periodMs.toFloat()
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
        entitlement.pro && entitlement.cancelAtPeriodEnd && date != null ->
            stringResource(R.string.pro_status_cancelled_until, date)
        entitlement.pro && date != null ->
            stringResource(R.string.pro_status_active_until, date)
        entitlement.pro && entitlement.plan in LIFETIME_PLANS ->
            stringResource(R.string.pro_status_lifetime)
        entitlement.pro && entitlement.source == EntitlementSource.SYNCED_FROM_PHONE ->
            stringResource(R.string.pro_status_synced)
        entitlement.pro && entitlement.source == EntitlementSource.LICENSE_KEY ->
            stringResource(R.string.pro_status_lifetime)
        entitlement.pro -> stringResource(R.string.pro_status_active)
        entitlement.keyBlockedReason in OTHER_PHONE_REASONS ->
            stringResource(R.string.pro_status_other_phone)
        entitlement.keyBlockedReason == "revoked" ||
            entitlement.keyBlockedReason == "refunded" ->
            stringResource(R.string.pro_status_revoked)
        LicenseStore.maskedKey() != null -> stringResource(R.string.pro_status_expired)
        entitlement.trialUsed -> stringResource(R.string.pro_status_trial_ended)
        else -> stringResource(R.string.pro_status_free)
    }
}
