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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.licensing.LicenseStore
import com.relay.sms.licensing.TrialActivationClient
import com.relay.sms.licensing.TrialClaimOutcome
import com.relay.sms.ui.components.RelayPrimaryButton
import com.relay.sms.ui.screens.license.rememberEntitlement
import com.relay.sms.ui.screens.onboarding.OnboardingDefaultAppIcon
import com.relay.sms.ui.screens.onboarding.OnboardingGap
import com.relay.sms.ui.screens.onboarding.OnboardingImportIcon
import com.relay.sms.ui.screens.onboarding.OnboardingLayout
import com.relay.sms.ui.screens.onboarding.OnboardingNoInternetIcon
import com.relay.sms.ui.screens.onboarding.OnboardingScaffold
import com.relay.sms.ui.screens.onboarding.OnboardingSecondaryButton
import com.relay.sms.ui.screens.onboarding.OnboardingTrialIcon
import com.relay.sms.ui.screens.onboarding.onboardingColors
import com.relay.sms.ui.theme.RelayMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** First-start setup steps, in order. [Done] reveals the conversation list. */
internal enum class OnboardingStep {
    DefaultSms,
    ImportPrompt,
    CoreSms,
    Importing,
    Contacts,
    ResolvingContacts,

    /**
     * Reserved slot for Kristin's alternate step 3 design. Today it
     * carries only the one-shot notifications permission prompt; her
     * designed screen drops in here without changing the sequence.
     */
    ReservedStep3,
    Trial,
    Done,
}

/**
 * Pure first-start sequence decision (unit-tested), matching Kristin's
 * step mockups: step 1 default SMS -> step 2 import prompt/progress
 * (core SMS bundle, contacts, name/photo resolution folded in) ->
 * reserved step 3 slot (notifications prompt today) -> step 4 trial.
 * Client mode skips to the notifications prompt, then the list: a
 * client inherits the hub license, so no local trial screen.
 */
internal fun onboardingStep(
    mode: DeviceMode,
    setupCompleted: Boolean,
    splashShown: Boolean,
    isDefaultSmsApp: Boolean,
    importStarted: Boolean,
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
            OnboardingStep.ReservedStep3
        }
    !isDefaultSmsApp -> OnboardingStep.DefaultSms
    !importStarted -> OnboardingStep.ImportPrompt
    !coreSmsGranted && !coreSmsAsked -> OnboardingStep.CoreSms
    !importSettled -> OnboardingStep.Importing
    !contactsResolved ->
        if (contactsGranted) {
            OnboardingStep.ResolvingContacts
        } else {
            OnboardingStep.Contacts
        }
    !notificationsGrantedOrNotNeeded && !notificationsAsked ->
        OnboardingStep.ReservedStep3
    else -> OnboardingStep.Trial
}

/**
 * Back-arrow target for a displayed setup step (Kristin
 * 2026-12-25: back on the steps, never the intro). Decision steps
 * only: transient progress/prompt steps (core SMS bundle,
 * importing, resolving contacts, notifications) have no back —
 * they resolve on their own and going back mid-import would only
 * confuse. A null target on an available step means the intro
 * (step 1 back rechecks Get started / client setup, before any
 * setup progress exists to lose). Trial goes back to the import
 * step; its primary action then just returns forward without
 * re-asking permissions or re-importing.
 */
internal fun onboardingBackAvailable(step: OnboardingStep): Boolean =
    when (step) {
        OnboardingStep.DefaultSms, OnboardingStep.ImportPrompt,
        OnboardingStep.Contacts, OnboardingStep.Trial,
        -> true
        OnboardingStep.CoreSms, OnboardingStep.Importing,
        OnboardingStep.ResolvingContacts, OnboardingStep.ReservedStep3,
        OnboardingStep.Done,
        -> false
    }

internal fun onboardingPreviousStep(step: OnboardingStep): OnboardingStep? =
    when (step) {
        OnboardingStep.ImportPrompt -> OnboardingStep.DefaultSms
        OnboardingStep.Contacts, OnboardingStep.Trial ->
            OnboardingStep.ImportPrompt
        else -> null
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
 * First-start setup gate: an overlay in Kristin's onboarding design
 * (shared OnboardingLayout group/gaps) that keeps the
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
    // Back arrow: an earlier decision step shown over the derived
    // step. The derived sequence keeps running underneath; the
    // earlier step's primary action clears this and returns
    // forward instead of repeating its work.
    var backStep by remember { mutableStateOf<OnboardingStep?>(null) }
    var importSettled by remember { mutableStateOf(false) }
    var contactsResolved by remember { mutableStateOf(false) }
    var contactsSettling by remember { mutableStateOf(false) }
    val currentState by rememberUpdatedState(state)
    val trialScope = androidx.compose.runtime.rememberCoroutineScope()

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
        // The Import tap asked contacts first; either answer starts
        // the import (denial proceeds with numbers/initials).
        viewModel.markOnboardingImportStarted()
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
        importStarted = advanced.onboardingImportStarted,
        coreSmsGranted = coreGranted,
        coreSmsAsked = advanced.onboardingCoreSmsAsked,
        importSettled = importSettled,
        contactsGranted = contactsPermissionGranted,
        contactsResolved = contactsResolved,
        notificationsGrantedOrNotNeeded = notificationsOk,
        notificationsAsked = advanced.notificationsPermissionAsked,
    )

    val displayedStep = backStep ?: step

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
            OnboardingStep.ReservedStep3 -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    viewModel.markNotificationsPermissionAsked()
                }
            }
            OnboardingStep.Done -> {
                // Existing users (splash seen, setup flag absent) are
                // marked complete by the repository inference; a fresh
                // install completes only from the trial step actions.
                if (!advanced.onboardingSetupCompleted && advanced.splashShown &&
                    state.settings.mode == DeviceMode.CLIENT
                ) {
                    viewModel.completeOnboardingSetup()
                }
            }
            OnboardingStep.DefaultSms, OnboardingStep.ImportPrompt,
            OnboardingStep.Contacts, OnboardingStep.Trial,
            -> Unit
        }
    }

    if (step == OnboardingStep.Done) return

    val entitlement = rememberEntitlement()
    // Trial claim phase (Kristin 2026-12-23): starting the
    // trial briefly contacts the server with a hashed device
    // ID so reinstall cannot restart it. Offline shows her
    // no-internet screen; Continue without Pro contacts
    // nothing and the trial can start later in Settings.
    var trialPhase by remember { mutableStateOf(TrialPhase.Idle) }
    var trialToLinkedDevices by remember { mutableStateOf(false) }
    fun finishOnboarding(toLinkedDevices: Boolean) {
        viewModel.completeOnboardingSetup()
        if (toLinkedDevices) onOpenLinkedDevices()
    }
    fun attemptTrial(toLinkedDevices: Boolean) {
        trialToLinkedDevices = toLinkedDevices
        if (entitlement.pro || entitlement.trialUsed) {
            finishOnboarding(toLinkedDevices)
            return
        }
        if (trialPhase == TrialPhase.Checking) return
        trialPhase = TrialPhase.Checking
        trialScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                TrialActivationClient.claim(context)
            }
            val nextPhase = applyTrialOutcome(outcome)
            if (nextPhase == null) {
                finishOnboarding(toLinkedDevices)
            } else {
                trialPhase = nextPhase
            }
        }
    }

    // Same centered group + uniform gaps as the intro screen
    // (OnboardingLayout). Step content cross-fades only (Kristin
    // 2026-12-25: no icon slide); the progress segments animate
    // color, so nothing snaps.
    val canGoBack = onboardingBackAvailable(displayedStep) &&
        trialPhase != TrialPhase.Checking
    fun goBack() {
        val previous = onboardingPreviousStep(displayedStep)
        if (previous != null) {
            backStep = previous
        } else {
            // Step 1 back returns to the intro (Get started /
            // client setup); no setup progress exists yet.
            backStep = null
            viewModel.returnToOnboardingIntro()
        }
    }
    androidx.activity.compose.BackHandler(enabled = canGoBack) { goBack() }

    OnboardingScaffold(
        progressStep = when (displayedStep) {
            OnboardingStep.DefaultSms -> 0
            OnboardingStep.Trial -> 2
            else -> 1
        },
        onBack = if (canGoBack) ({ goBack() }) else null,
    ) {
        AnimatedContent(
            targetState = displayedStep,
            transitionSpec = {
                fadeIn(RelayMotion.slowEffects()) togetherWith
                    fadeOut(RelayMotion.slowEffects())
            },
            label = "onboardingStep",
        ) { current ->
            OnboardingStepContent(
                current = current,
                state = state,
                isBackView = backStep != null,
                trialPhase = trialPhase,
                trialToLinkedDevices = trialToLinkedDevices,
                onReturnForward = { backStep = null },
                onSetDefault = onSetDefault,
                onImportPrimary = {
                    if (contactsPermissionGranted) {
                        viewModel.markOnboardingImportStarted()
                        viewModel.requestSyncNow()
                    } else {
                        contactsLauncher.launch(
                            Manifest.permission.READ_CONTACTS,
                        )
                    }
                },
                onContactsPermission = {
                    contactsLauncher.launch(Manifest.permission.READ_CONTACTS)
                },
                onNotNow = { contactsResolved = true },
                onAttempt = { attemptTrial(it) },
                onFinish = { finishOnboarding(it) },
            )
        }
    }
}

/** Step screens shown inside the setup gate scaffold. */
@Composable
private fun OnboardingStepContent(
    current: OnboardingStep,
    state: ConversationsViewModel.UiState,
    isBackView: Boolean,
    trialPhase: TrialPhase,
    trialToLinkedDevices: Boolean,
    onReturnForward: () -> Unit,
    onSetDefault: () -> Unit,
    onImportPrimary: () -> Unit,
    onContactsPermission: () -> Unit,
    onNotNow: () -> Unit,
    onAttempt: (Boolean) -> Unit,
    onFinish: (Boolean) -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        when (current) {
            OnboardingStep.DefaultSms -> {
                // Mockup circle measures 96dp; the 120-unit viewport
                // pads it, so 119dp renders the circle at ~96dp.
                OnboardingDefaultAppIcon(
                    modifier = Modifier.size(119.dp),
                )
                OnboardingGap(OnboardingLayout.iconToTitleGap)
                OnboardingTitle(stringResource(R.string.onboarding_default_title))
                OnboardingGap(OnboardingLayout.titleToDescriptionGap)
                OnboardingDescription(
                    stringResource(R.string.onboarding_default_description),
                )
                OnboardingGap(OnboardingLayout.descriptionToButtonGap)
                RelayPrimaryButton(
                    text = stringResource(R.string.onboarding_default_action),
                    // Viewing this step via back: already
                    // default, so the button just returns
                    // forward (the role intent would be a
                    // no-op "nothing happens").
                    onClick = {
                        if (isBackView) {
                            onReturnForward()
                        } else {
                            onSetDefault()
                        }
                    },
                    modifier = Modifier.height(OnboardingLayout.buttonHeight),
                )
                OnboardingGap(OnboardingLayout.buttonToSubtextGap)
                OnboardingSubtext(
                    stringResource(R.string.onboarding_default_subtext),
                )
            }
            OnboardingStep.ImportPrompt -> {
                OnboardingImportIcon(
                    modifier = Modifier.width(146.dp).height(100.dp),
                )
                OnboardingGap(OnboardingLayout.iconToTitleGap)
                OnboardingTitle(stringResource(R.string.onboarding_import_title))
                OnboardingGap(OnboardingLayout.titleToDescriptionGap)
                OnboardingDescription(
                    stringResource(R.string.onboarding_import_description),
                )
                OnboardingGap(OnboardingLayout.descriptionToButtonGap)
                RelayPrimaryButton(
                    text = stringResource(R.string.onboarding_import_action),
                    onClick = {
                        if (isBackView) {
                            // Back-view: return forward
                            // without re-asking contacts or
                            // re-importing.
                            onReturnForward()
                        } else {
                            onImportPrimary()
                        }
                    },
                    modifier = Modifier.height(OnboardingLayout.buttonHeight),
                )
            }
            OnboardingStep.CoreSms, OnboardingStep.Importing,
            OnboardingStep.ResolvingContacts,
            -> {
                OnboardingImportIcon(
                    modifier = Modifier.width(146.dp).height(100.dp),
                )
                OnboardingGap(OnboardingLayout.iconToTitleGap)
                OnboardingTitle(stringResource(R.string.onboarding_importing_title))
                OnboardingGap(OnboardingLayout.titleToDescriptionGap)
                ImportProgressContent(
                    imported = state.importedCount,
                    total = state.importTotalCount,
                    phase = state.importPhase,
                    onboarding = true,
                )
                OnboardingGap(OnboardingLayout.buttonToSubtextGap)
                OnboardingSubtext(
                    stringResource(R.string.conversations_importing_patient),
                )
            }
            OnboardingStep.Contacts -> {
                OnboardingImportIcon(
                    modifier = Modifier.width(146.dp).height(100.dp),
                )
                OnboardingGap(OnboardingLayout.iconToTitleGap)
                OnboardingTitle(stringResource(R.string.onboarding_import_title))
                OnboardingGap(OnboardingLayout.titleToDescriptionGap)
                OnboardingDescription(
                    stringResource(R.string.conversations_contacts_banner_text),
                )
                OnboardingGap(OnboardingLayout.descriptionToButtonGap)
                RelayPrimaryButton(
                    text = stringResource(
                        R.string.conversations_contacts_banner_action,
                    ),
                    onClick = {
                        onContactsPermission()
                    },
                    modifier = Modifier.height(OnboardingLayout.buttonHeight),
                )
                OnboardingGap(OnboardingLayout.buttonToSubtextGap)
                TextButton(
                    onClick = onNotNow,
                    modifier = Modifier.heightIn(min = 40.dp),
                ) {
                    Text(
                        stringResource(R.string.onboarding_not_now),
                        color = onboardingColors().link,
                    )
                }
            }
            OnboardingStep.ReservedStep3 -> {
                // Reserved for Kristin's alternate step 3 design;
                // today only the notifications prompt runs here.
                OnboardingImportIcon(
                    modifier = Modifier.width(146.dp).height(100.dp),
                )
                OnboardingGap(OnboardingLayout.iconToTitleGap)
                OnboardingTitle(stringResource(R.string.onboarding_setup_title))
                OnboardingGap(OnboardingLayout.titleToDescriptionGap)
                OnboardingDescription(
                    stringResource(R.string.notifications_off_messages),
                )
                OnboardingGap(OnboardingLayout.descriptionToButtonGap)
                CircularProgressIndicator(color = onboardingColors().progressActive)
            }
            OnboardingStep.Trial -> OnboardingTrialStep(
                phase = trialPhase,
                toLinkedDevices = trialToLinkedDevices,
                onAttempt = onAttempt,
                onFinish = onFinish,
            )
            OnboardingStep.Done -> Unit
        }
    }
}

@Composable
private fun OnboardingTrialStep(
    phase: TrialPhase,
    toLinkedDevices: Boolean,
    onAttempt: (Boolean) -> Unit,
    onFinish: (Boolean) -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        when (phase) {
            TrialPhase.NoInternet, TrialPhase.ServerUnavailable -> {
                OnboardingNoInternetIcon(
                    modifier = Modifier.width(180.dp).height(124.dp),
                )
                OnboardingGap(OnboardingLayout.iconToTitleGap)
                OnboardingTitle(
                    stringResource(
                        if (phase == TrialPhase.ServerUnavailable) {
                            R.string.onboarding_trial_server_title
                        } else {
                            R.string.onboarding_no_internet_title
                        },
                    ),
                )
                OnboardingGap(OnboardingLayout.titleToDescriptionGap)
                OnboardingDescription(
                    stringResource(
                        if (phase == TrialPhase.ServerUnavailable) {
                            R.string.onboarding_trial_server_description
                        } else {
                            R.string.onboarding_no_internet_description
                        },
                    ),
                )
                OnboardingGap(OnboardingLayout.descriptionToButtonGap)
                RelayPrimaryButton(
                    text = stringResource(
                        R.string.onboarding_check_connection,
                    ),
                    onClick = {
                        onAttempt(toLinkedDevices)
                    },
                    modifier = Modifier.height(
                        OnboardingLayout.buttonHeight,
                    ),
                )
                Spacer(modifier = Modifier.height(14.dp))
                OnboardingSecondaryButton(
                    text = stringResource(
                        R.string.onboarding_continue_without_pro,
                    ),
                    onClick = {
                        onFinish(toLinkedDevices)
                    },
                )
                OnboardingGap(OnboardingLayout.buttonToSubtextGap)
                OnboardingSubtext(
                    stringResource(
                        R.string.onboarding_no_internet_subtext,
                    ),
                )
            }
            TrialPhase.AlreadyUsed -> {
                OnboardingTrialIcon(
                    modifier = Modifier.width(168.dp).height(110.dp),
                )
                OnboardingGap(OnboardingLayout.iconToTitleGap)
                OnboardingTitle(
                    stringResource(
                        R.string.onboarding_trial_used_title,
                    ),
                )
                OnboardingGap(OnboardingLayout.titleToDescriptionGap)
                OnboardingDescription(
                    stringResource(
                        R.string.onboarding_trial_used_description,
                    ),
                )
                OnboardingGap(OnboardingLayout.descriptionToButtonGap)
                RelayPrimaryButton(
                    text = stringResource(
                        R.string.onboarding_start_messaging,
                    ),
                    onClick = {
                        onFinish(toLinkedDevices)
                    },
                    modifier = Modifier.height(
                        OnboardingLayout.buttonHeight,
                    ),
                )
                Spacer(modifier = Modifier.height(14.dp))
                OnboardingSecondaryButton(
                    text = stringResource(
                        R.string.onboarding_connect_device,
                    ),
                    onClick = { onFinish(true) },
                )
                OnboardingGap(OnboardingLayout.buttonToSubtextGap)
                OnboardingSubtext(
                    stringResource(
                        R.string.onboarding_trial_subtext,
                    ),
                )
            }
            TrialPhase.Idle, TrialPhase.Checking -> {
                OnboardingTrialIcon(
                    modifier = Modifier.width(168.dp).height(110.dp),
                )
                OnboardingGap(OnboardingLayout.iconToTitleGap)
                OnboardingTitle(
                    stringResource(R.string.onboarding_trial_title),
                )
                OnboardingGap(OnboardingLayout.titleToDescriptionGap)
                OnboardingDescription(
                    stringResource(
                        R.string.onboarding_trial_description,
                    ),
                )
                OnboardingGap(OnboardingLayout.descriptionToButtonGap)
                RelayPrimaryButton(
                    text = stringResource(
                        R.string.onboarding_start_messaging,
                    ),
                    onClick = { onAttempt(false) },
                    enabled = phase != TrialPhase.Checking,
                    modifier = Modifier.height(
                        OnboardingLayout.buttonHeight,
                    ),
                )
                Spacer(modifier = Modifier.height(14.dp))
                OnboardingSecondaryButton(
                    text = stringResource(
                        R.string.onboarding_connect_device,
                    ),
                    onClick = { onAttempt(true) },
                )
                OnboardingGap(OnboardingLayout.buttonToSubtextGap)
                if (phase == TrialPhase.Checking) {
                    CircularProgressIndicator(
                        color = onboardingColors().progressActive,
                    )
                } else {
                    OnboardingSubtext(
                        stringResource(
                            R.string.onboarding_trial_subtext,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun OnboardingTitle(text: String) {
    // Kristin 2026-12-24: light-mode titles are #1F2328, dark-mode
    // titles white, and the size matches her "Make" reference
    // (measured against the old 32sp title in her screenshot), not
    // the old headline size.
    Text(
        text = text,
        style = MaterialTheme.typography.headlineLarge.copy(
            fontWeight = FontWeight.Bold,
            fontSize = 22.sp,
            lineHeight = 28.sp,
        ),
        color = onboardingColors().title,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun OnboardingDescription(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge.copy(
            fontSize = 17.sp,
            lineHeight = 25.sp,
        ),
        color = onboardingColors().description,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 12.dp),
    )
}

@Composable
private fun OnboardingSubtext(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium.copy(
            fontSize = 14.sp,
            lineHeight = 19.sp,
        ),
        color = onboardingColors().subtext,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = 24.dp),
    )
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

/** Trial claim UI phase on the onboarding trial step. */
private enum class TrialPhase {
    Idle, Checking, NoInternet, ServerUnavailable, AlreadyUsed
}

/** Applies a trial claim verdict; null phase means finish onboarding. */
private fun applyTrialOutcome(outcome: TrialClaimOutcome): TrialPhase? =
    when (outcome) {
        is TrialClaimOutcome.Active -> {
            LicenseStore.applyServerTrial(outcome.expiresAtMs)
            null
        }
        TrialClaimOutcome.AlreadyUsed -> {
            LicenseStore.markTrialAlreadyUsed()
            TrialPhase.AlreadyUsed
        }
        TrialClaimOutcome.Offline -> TrialPhase.NoInternet
        TrialClaimOutcome.ServerUnavailable ->
            TrialPhase.ServerUnavailable
    }

/** Import only once setup resolved on the hub phone. */
internal fun canImportAfterOnboarding(
    isDefaultSmsApp: Boolean,
    mode: com.relay.sms.domain.settings.DeviceMode,
    splashShown: Boolean,
    onboardingSetupCompleted: Boolean,
): Boolean = isDefaultSmsApp &&
    mode != com.relay.sms.domain.settings.DeviceMode.CLIENT &&
    splashShown &&
    onboardingSetupCompleted

internal fun requestSyncIfCanImport(
    canImport: Boolean,
    requestSync: () -> Unit,
) {
    if (canImport) requestSync()
}

internal fun requestSyncIfContactsJustGranted(
    grantedNow: Boolean,
    wasGranted: Boolean,
    requestSync: () -> Unit,
) {
    if (grantedNow && !wasGranted) requestSync()
}
