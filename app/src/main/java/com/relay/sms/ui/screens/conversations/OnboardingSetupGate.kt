/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

@file:Suppress("MatchingDeclarationName")

package com.relay.sms.ui.screens.conversations

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.settings.DeviceMode
import kotlinx.coroutines.delay

/** First-start setup steps, in order. [Done] reveals the conversation list. */
internal enum class OnboardingStep {
    DefaultSms,
    CoreSms,
    Importing,
    Contacts,
    ResolvingContacts,
    Notifications,
    Done,
}

/**
 * Pure first-start sequence decision (unit-tested):
 * default SMS -> core SMS bundle once -> import behind setup ->
 * explained contacts -> names/photos resolution -> notifications
 * once -> main list. Client (tablet) mode skips default/contacts:
 * notifications once, then the list. Denials resolve their step
 * (asked flags / [contactsResolved]) and never re-ask.
 */
internal fun onboardingStep(
    mode: DeviceMode,
    setupCompleted: Boolean,
    splashShown: Boolean,
    isDefaultSmsApp: Boolean,
    coreSmsGranted: Boolean,
    coreSmsAsked: Boolean,
    importSettled: Boolean,
    contactsGranted: Boolean,
    contactsResolved: Boolean,
    notificationsGrantedOrNotNeeded: Boolean,
    notificationsAsked: Boolean,
): OnboardingStep = when {
    setupCompleted || !splashShown -> OnboardingStep.Done
    mode == DeviceMode.CLIENT ->
        if (notificationsGrantedOrNotNeeded || notificationsAsked) {
            OnboardingStep.Done
        } else {
            OnboardingStep.Notifications
        }
    !isDefaultSmsApp -> OnboardingStep.DefaultSms
    !coreSmsGranted && !coreSmsAsked -> OnboardingStep.CoreSms
    !importSettled -> OnboardingStep.Importing
    !contactsResolved ->
        if (contactsGranted) {
            OnboardingStep.ResolvingContacts
        } else {
            OnboardingStep.Contacts
        }
    !notificationsGrantedOrNotNeeded && !notificationsAsked ->
        OnboardingStep.Notifications
    else -> OnboardingStep.Done
}

/** Core SMS permissions requested once after becoming default (OEM role-grant fallback). */
internal val CORE_SMS_PERMISSIONS = arrayOf(
    Manifest.permission.READ_SMS,
    Manifest.permission.RECEIVE_SMS,
    Manifest.permission.RECEIVE_MMS,
    Manifest.permission.RECEIVE_WAP_PUSH,
    Manifest.permission.SEND_SMS,
)

/**
 * First-start setup gate: a functional placeholder overlay (final
 * onboarding visuals are Kristin's design, later) that keeps the
 * conversation list covered until the permission sequence
 * resolves, so users never land on numbers without names/avatars.
 * Contacts denial proceeds gracefully: the list reveals with
 * numbers/initials and the existing recovery banner shows.
 *
 * Deferred until feature use (never requested here): camera, mic,
 * files/photos, phone numbers/state, call log, location, Bluetooth.
 */
@Composable
internal fun OnboardingSetupGate(
    state: ConversationsViewModel.UiState,
    contactsPermissionGranted: Boolean,
    onSetDefault: () -> Unit,
    onOpenLinkedDevices: () -> Unit,
    viewModel: ConversationsViewModel,
) {
    val context = LocalContext.current
    val advanced = state.settings.advanced
    var importSettled by remember { mutableStateOf(false) }
    var contactsResolved by remember { mutableStateOf(false) }
    var contactsSettling by remember { mutableStateOf(false) }
    val currentState by rememberUpdatedState(state)

    fun granted(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    val coreGranted = CORE_SMS_PERMISSIONS.all { granted(it) }
    val notificationsOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        granted(Manifest.permission.POST_NOTIFICATIONS)

    val coreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.markOnboardingCoreSmsAsked()
        viewModel.requestSyncNow()
    }
    val contactsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { wasGranted ->
        if (wasGranted) {
            // Names/photos resolve from a fresh sync + photo lookup;
            // the ResolvingContacts step waits for it to settle.
            contactsSettling = true
            viewModel.requestSyncNow()
            viewModel.refreshContactPhotos()
        } else {
            contactsResolved = true
        }
    }
    val notificationsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        viewModel.markNotificationsPermissionAsked()
    }

    val step = onboardingStep(
        mode = state.settings.mode,
        setupCompleted = advanced.onboardingSetupCompleted,
        splashShown = advanced.splashShown,
        isDefaultSmsApp = state.isDefaultSmsApp,
        coreSmsGranted = coreGranted,
        coreSmsAsked = advanced.onboardingCoreSmsAsked,
        importSettled = importSettled,
        contactsGranted = contactsPermissionGranted,
        contactsResolved = contactsResolved,
        notificationsGrantedOrNotNeeded = notificationsOk,
        notificationsAsked = advanced.notificationsPermissionAsked,
    )

    LaunchedEffect(step) {
        when (step) {
            OnboardingStep.CoreSms -> {
                val missing = CORE_SMS_PERMISSIONS.filter { !granted(it) }
                if (missing.isEmpty()) {
                    viewModel.markOnboardingCoreSmsAsked()
                    viewModel.requestSyncNow()
                } else {
                    coreLauncher.launch(missing.toTypedArray())
                }
            }
            OnboardingStep.Importing -> {
                viewModel.requestSyncNow()
                // Grace for the sync to start, then wait for it to
                // finish however long a large import takes. If it
                // never starts (core permission denied), settle.
                delay(IMPORT_START_GRACE_MS)
                while (currentState.isSyncRunning) {
                    delay(IMPORT_POLL_MS)
                }
                importSettled = true
            }
            OnboardingStep.ResolvingContacts -> {
                if (!contactsSettling) {
                    // Contacts were already granted before setup:
                    // one sync + photo refresh, then settle.
                    contactsSettling = true
                    viewModel.requestSyncNow()
                    viewModel.refreshContactPhotos()
                }
                delay(IMPORT_START_GRACE_MS)
                var waited = 0L
                while (currentState.isSyncRunning && waited < CONTACTS_RESOLVE_TIMEOUT_MS) {
                    delay(IMPORT_POLL_MS)
                    waited += IMPORT_POLL_MS
                }
                contactsResolved = true
            }
            OnboardingStep.Notifications -> {
                notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            OnboardingStep.Done -> {
                if (!advanced.onboardingSetupCompleted && advanced.splashShown) {
                    viewModel.completeOnboardingSetup()
                }
            }
            OnboardingStep.DefaultSms, OnboardingStep.Contacts -> Unit
        }
    }

    if (step == OnboardingStep.Done) return

    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.onboarding_setup_title),
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(Modifier.height(16.dp))
            when (step) {
                OnboardingStep.DefaultSms -> {
                    Text(stringResource(R.string.error_not_default_app))
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onSetDefault, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.settings_set_default))
                    }
                    // Tablet path: link to the hub phone instead of
                    // becoming the default SMS app.
                    TextButton(onClick = onOpenLinkedDevices, modifier = Modifier.heightIn(min = 40.dp)) {
                        Text(stringResource(R.string.linked_devices_title))
                    }
                }
                OnboardingStep.Contacts -> {
                    Text(stringResource(R.string.conversations_contacts_banner_text))
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = {
                            contactsLauncher.launch(Manifest.permission.READ_CONTACTS)
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.conversations_contacts_banner_action))
                    }
                    TextButton(onClick = { contactsResolved = true }, modifier = Modifier.heightIn(min = 40.dp)) {
                        Text(stringResource(R.string.onboarding_not_now))
                    }
                }
                OnboardingStep.Notifications -> {
                    Text(stringResource(R.string.notifications_off_messages))
                    Spacer(Modifier.height(16.dp))
                    CircularProgressIndicator()
                }
                else -> {
                    Text(stringResource(R.string.conversations_importing_body))
                    Spacer(Modifier.height(16.dp))
                    // Same HD loader bar as the first-run import
                    // placeholder and HD transfers.
                    ImportProgressContent(
                        imported = state.importedCount,
                        total = state.importTotalCount,
                        phase = state.importPhase,
                    )
                }
            }
        }
    }
}

private const val IMPORT_START_GRACE_MS = 1_500L
private const val IMPORT_POLL_MS = 250L
private const val CONTACTS_RESOLVE_TIMEOUT_MS = 15_000L

/**
 * Recovery banner when setup resolved but a core SMS permission is
 * still missing (denied during setup, or revoked later): no repeated
 * system prompt — the action opens the app settings page.
 */
@Composable
internal fun CoreSmsPermissionBannerIfNeeded(
    state: ConversationsViewModel.UiState,
    archived: Boolean,
    onEnable: () -> Unit,
) {
    val context = LocalContext.current
    val advanced = state.settings.advanced
    val coreGranted = CORE_SMS_PERMISSIONS.all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }
    val show = !archived && state.isDefaultSmsApp &&
        state.settings.mode != DeviceMode.CLIENT &&
        advanced.onboardingSetupCompleted && !coreGranted
    if (!show) return
    Surface(
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.onboarding_core_sms_missing))
            TextButton(onClick = onEnable, modifier = Modifier.heightIn(min = 40.dp)) {
                Text(stringResource(R.string.notifications_off_fix))
            }
        }
    }
}
