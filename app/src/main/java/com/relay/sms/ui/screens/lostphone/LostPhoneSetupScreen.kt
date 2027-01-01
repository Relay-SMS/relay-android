/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.lostphone

import android.Manifest
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberPermissionState
import com.relay.sms.R
import com.relay.sms.domain.lostphone.LostPhonePolicy
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.settings.MapsProvider
import com.relay.sms.lostphone.LostPhoneLocationAccess
import com.relay.sms.lostphone.LostPhoneManager
import com.relay.sms.system.settings.ouvrirLaFicheDeLApplication
import com.relay.sms.ui.components.MapProviderSheet
import com.relay.sms.ui.components.RelayDestructivePillButton
import com.relay.sms.ui.components.RelayHint
import com.relay.sms.ui.components.RelayPrimaryButton
import com.relay.sms.ui.components.RelayProViewOnlyNotice
import com.relay.sms.ui.components.RelaySectionLabel
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.components.RelaySwitchRow
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.rememberPermissionLocalisation
import com.relay.sms.ui.components.shouldShowMapProviderSheet
import com.relay.sms.ui.screens.license.rememberIsPro
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

data class LostPhoneUiState(
    val enabled: Boolean = false,
    val isClientMode: Boolean = false,
    val phraseSet: Boolean = false,
    val lastTriggeredAtMs: Long = 0L,
    val lastSender: String? = null,
    val lastAttemptAtMs: Long = 0L,
    val lastAttemptOutcome: String? = null,
    /** Settings flow has emitted (prompt never flashes pre-hydration). */
    val loaded: Boolean = false,
    val mapsProvider: MapsProvider = MapsProvider.SYSTEM_DEFAULT,
    val mapsProviderAsked: Boolean = false,
)

/**
 * Lost Phone setup maps prompt gate (Kristin, 2026-12-31):
 * prompt once at setup entry when no provider was ever
 * chosen; Free view-only and client mode never prompt
 * (canEdit false), an already-set-up phone is not "trying
 * to set up", and dismissal marks asked so it never
 * re-prompts. Dismiss keeps system default, setup proceeds.
 */
internal fun shouldPromptLostPhoneMaps(
    loaded: Boolean,
    canEdit: Boolean,
    phraseSet: Boolean,
    provider: MapsProvider,
    mapsProviderAsked: Boolean,
): Boolean = loaded && canEdit && !phraseSet &&
    shouldShowMapProviderSheet(provider, mapsProviderAsked)

@HiltViewModel
class LostPhoneViewModel @Inject constructor(
    private val settings: AppSettingsSource,
    private val manager: LostPhoneManager,
) : ViewModel() {

    val state: StateFlow<LostPhoneUiState> = combine(
        settings.flow,
        manager.state,
    ) { appSettings, lost ->
        LostPhoneUiState(
            enabled = appSettings.security.lostPhoneEnabled,
            isClientMode = appSettings.mode == DeviceMode.CLIENT,
            phraseSet = lost.phraseSet,
            lastTriggeredAtMs = lost.lastTriggeredAtMs,
            lastSender = lost.lastSender,
            lastAttemptAtMs = lost.lastAttemptAtMs,
            lastAttemptOutcome = lost.lastAttemptOutcome,
            loaded = true,
            mapsProvider = appSettings.smartActions.mapsProvider,
            mapsProviderAsked = appSettings.smartActions.mapsProviderAsked,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LostPhoneUiState())

    /** One-shot snackbar message resource, cleared after showing. */
    val message = MutableStateFlow<Int?>(null)

    fun locationAccess(): LostPhoneLocationAccess = manager.locationAccess()

    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch {
            manager.setEnabled(enabled)
            message.value = if (enabled) {
                R.string.lost_phone_saved_on
            } else {
                R.string.lost_phone_saved_off
            }
        }
    }

    fun savePhrase(phrase: String, enableAfter: Boolean) {
        viewModelScope.launch {
            manager.savePhrase(phrase, enableAfter)
            message.value = R.string.lost_phone_phrase_saved
        }
    }

    fun removePhrase() {
        viewModelScope.launch { manager.clearPhrase() }
    }

    /** Setup maps prompt choice: same Appearance setting + sync marker. */
    fun setMapsProvider(provider: MapsProvider) {
        viewModelScope.launch {
            settings.update {
                it.copy(
                    smartActions = it.smartActions.copy(
                        mapsProvider = provider,
                        mapsProviderAsked = true,
                        mapsProviderUpdatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    /** Prompt dismissed: keep system default, never re-prompt. */
    fun markMapsProviderAsked() {
        viewModelScope.launch {
            settings.update {
                it.copy(
                    smartActions = it.smartActions.copy(
                        mapsProviderAsked = true,
                    ),
                )
            }
        }
    }
}

/**
 * Lost phone (Pro) setup — secret phrase, enable toggle, and honest
 * location-permission state.
 *
 * Free users see the whole screen view-only with the Pro notice
 * (Kristin 2026-12-20 pattern for Safety/Emergency): nothing here can
 * enable or save a phrase without Pro, and the trigger itself checks
 * the entitlement again on every text, so a lapse disables an armed
 * phone. Client mode explains the hub owns this. The phrase is typed
 * twice before saving; Relay stores only its salted hash.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun LostPhoneSetupScreen(
    onBack: () -> Unit,
    onOpenProLicense: () -> Unit,
    viewModel: LostPhoneViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val isPro = rememberIsPro()
    val snackbar = remember { SnackbarHostState() }
    val messageRes by viewModel.message.collectAsStateWithLifecycle()
    val messageText = messageRes?.let { stringResource(it) }
    LaunchedEffect(messageText) {
        if (messageText != null) {
            snackbar.showSnackbar(messageText)
            viewModel.message.value = null
        }
    }

    // Permission state is re-read on every resume: the user may have
    // just changed it in Android Settings.
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var resumeTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycleState) {
        if (lifecycleState == Lifecycle.State.RESUMED) resumeTick++
    }
    val access = remember(resumeTick, state) { viewModel.locationAccess() }
    val context = LocalContext.current
    val localisation = rememberPermissionLocalisation { resumeTick++ }
    val backgroundPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        rememberPermissionState(Manifest.permission.ACCESS_BACKGROUND_LOCATION) {
            resumeTick++
        }
    } else {
        null
    }

    var editingPhrase by remember { mutableStateOf(false) }
    var phrase by remember { mutableStateOf("") }
    var phraseConfirm by remember { mutableStateOf("") }
    var phraseError by remember { mutableStateOf<Int?>(null) }
    val canEdit = isPro && !state.isClientMode
    LostPhoneMapsPrompt(state, canEdit, viewModel)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_lost_phone_title)) },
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
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp),
        ) {
            Text(
                text = stringResource(R.string.lost_phone_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 16.dp),
            )
            Spacer(Modifier.height(16.dp))

            if (!isPro) {
                RelayProViewOnlyNotice(
                    icon = Icons.Outlined.LocationOn,
                    title = stringResource(R.string.settings_lost_phone_title),
                    body = stringResource(R.string.lost_phone_desc),
                    onClick = onOpenProLicense,
                )
                Spacer(Modifier.height(16.dp))
            }
            if (state.isClientMode) {
                Text(
                    text = stringResource(R.string.lost_phone_client_mode),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
                Spacer(Modifier.height(16.dp))
            }

            RelaySettingsGroup {
                item {
                    RelaySwitchRow(
                        icon = Icons.Outlined.LocationOn,
                        title = stringResource(R.string.lost_phone_enable),
                        checked = state.enabled && state.phraseSet,
                        onCheckedChange = { wanted ->
                            if (wanted && !state.phraseSet) {
                                editingPhrase = true
                            } else {
                                viewModel.setEnabled(wanted)
                            }
                        },
                        enabled = canEdit,
                    )
                }
            }
            RelaySectionLabel(text = stringResource(R.string.lost_phone_phrase_title))
            RelayHint(
                text = stringResource(
                    if (state.phraseSet) {
                        R.string.lost_phone_phrase_set
                    } else {
                        R.string.lost_phone_phrase_none
                    },
                ),
            )
            RelayHint(text = stringResource(R.string.lost_phone_phrase_guidance))
            Spacer(Modifier.height(12.dp))

            if (editingPhrase || !state.phraseSet) {
                RelayTextField(
                    value = phrase,
                    onValueChange = {
                        phrase = it
                        phraseError = null
                    },
                    placeholder = stringResource(R.string.lost_phone_phrase_hint),
                    enabled = canEdit,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                RelayTextField(
                    value = phraseConfirm,
                    onValueChange = {
                        phraseConfirm = it
                        phraseError = null
                    },
                    placeholder = stringResource(R.string.lost_phone_phrase_confirm_hint),
                    enabled = canEdit,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .fillMaxWidth(),
                )
                phraseError?.let { error ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(error),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 32.dp),
                    )
                }
                Spacer(Modifier.height(12.dp))
                RelayTextButton(
                    text = stringResource(R.string.lost_phone_generate),
                    onClick = {
                        val generated = LostPhonePolicy.generatePhrase()
                        phrase = generated
                        phraseConfirm = generated
                        phraseError = null
                    },
                    enabled = canEdit,
                    modifier = Modifier.padding(start = 16.dp),
                )
                Spacer(Modifier.height(8.dp))
                RelayPrimaryButton(
                    text = stringResource(R.string.lost_phone_save_phrase),
                    onClick = {
                        val problem = LostPhonePolicy.phraseProblem(phrase)
                        phraseError = when {
                            problem == LostPhonePolicy.PhraseProblem.TOO_FEW_WORDS ->
                                R.string.lost_phone_phrase_too_few_words
                            problem == LostPhonePolicy.PhraseProblem.TOO_SHORT ->
                                R.string.lost_phone_phrase_too_short
                            problem == LostPhonePolicy.PhraseProblem.TOO_LONG ->
                                R.string.lost_phone_phrase_too_long
                            problem == LostPhonePolicy.PhraseProblem.REPEATED_WORD ->
                                R.string.lost_phone_phrase_repeated
                            LostPhonePolicy.normalize(phrase) !=
                                LostPhonePolicy.normalize(phraseConfirm) ->
                                R.string.lost_phone_phrase_mismatch
                            else -> null
                        }
                        if (phraseError == null) {
                            viewModel.savePhrase(phrase, enableAfter = !state.enabled)
                            editingPhrase = false
                            phrase = ""
                            phraseConfirm = ""
                        }
                    },
                    enabled = canEdit,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            } else {
                RelayPrimaryButton(
                    text = stringResource(R.string.lost_phone_change_phrase),
                    onClick = { editingPhrase = true },
                    enabled = canEdit,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Spacer(Modifier.height(16.dp))
                // Full-length delete like Categories: 53dp,
                // 17sp Medium, same 16dp inset as Change above
                // (Kristin 2026-12-31: white text got lost).
                RelayDestructivePillButton(
                    text = stringResource(R.string.lost_phone_remove_phrase),
                    onClick = { viewModel.removePhrase() },
                    enabled = canEdit,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            RelaySectionLabel(text = stringResource(R.string.lost_phone_location_title))
            RelaySettingsGroup {
                item {
                    RelaySettingRow(
                        icon = Icons.Outlined.LocationOn,
                        title = stringResource(R.string.lost_phone_location_title),
                        subtitle = stringResource(
                            when (access) {
                                LostPhoneLocationAccess.PRECISE_BACKGROUND ->
                                    R.string.lost_phone_location_precise_background
                                LostPhoneLocationAccess.PRECISE_WHILE_IN_USE ->
                                    R.string.lost_phone_location_precise_while_in_use
                                LostPhoneLocationAccess.APPROXIMATE ->
                                    R.string.lost_phone_location_approximate
                                LostPhoneLocationAccess.NONE ->
                                    R.string.lost_phone_location_none
                            },
                        ),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            when (access) {
                LostPhoneLocationAccess.NONE,
                LostPhoneLocationAccess.APPROXIMATE,
                -> RelayPrimaryButton(
                    text = stringResource(R.string.lost_phone_location_allow),
                    onClick = { localisation.demander() },
                    enabled = canEdit,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                LostPhoneLocationAccess.PRECISE_WHILE_IN_USE -> {
                    RelayPrimaryButton(
                        text = stringResource(R.string.lost_phone_location_allow),
                        onClick = {
                            // Android 11+ sends "Allow all the time" to
                            // Settings; the permission request opens
                            // that page, and the button below is the
                            // direct route if it does not.
                            backgroundPermission?.launchPermissionRequest()
                                ?: ouvrirLaFicheDeLApplication(context)
                        },
                        enabled = canEdit,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    RelayTextButton(
                        text = stringResource(R.string.lost_phone_location_open_settings),
                        onClick = { ouvrirLaFicheDeLApplication(context) },
                        enabled = canEdit,
                        modifier = Modifier.padding(start = 16.dp),
                    )
                }
                LostPhoneLocationAccess.PRECISE_BACKGROUND -> Unit
            }
            Spacer(Modifier.height(16.dp))

            RelayHint(
                text = if (state.lastTriggeredAtMs > 0L) {
                    stringResource(
                        R.string.lost_phone_last_triggered,
                        DateFormat.getDateTimeInstance(
                            DateFormat.MEDIUM,
                            DateFormat.SHORT,
                        ).format(Date(state.lastTriggeredAtMs)),
                        state.lastSender.orEmpty(),
                    )
                } else {
                    stringResource(R.string.lost_phone_never_triggered)
                },
            )
            // Last matched-phrase outcome: the difference between
            // "the phrase never arrived/matched" and "it matched but
            // a gate said no" is otherwise invisible (2026-12-28).
            if (state.lastAttemptAtMs > 0L) {
                val attemptTime = DateFormat.getDateTimeInstance(
                    DateFormat.MEDIUM,
                    DateFormat.SHORT,
                ).format(Date(state.lastAttemptAtMs))
                RelayHint(
                    text = stringResource(
                        lostPhoneAttemptOutcomeRes(state.lastAttemptOutcome),
                        attemptTime,
                    ),
                )
            }
            RelayHint(text = stringResource(R.string.lost_phone_rate_note))
        }
    }
}

/** String resource for a recorded Lost Phone attempt outcome. */
private fun lostPhoneAttemptOutcomeRes(outcome: String?): Int = when (outcome) {
    "REPLIED" -> R.string.lost_phone_attempt_replied
    "REPLIED_LOCATION_UNAVAILABLE" ->
        R.string.lost_phone_attempt_replied_unavailable
    "SEND_FAILED" -> R.string.lost_phone_attempt_send_failed
    "RATE_LIMITED" -> R.string.lost_phone_attempt_rate_limited
    "ALREADY_REPLIED_RECENTLY" ->
        R.string.lost_phone_attempt_already_replied
    "NOT_PRO" -> R.string.lost_phone_attempt_not_pro
    "CLIENT_MODE" -> R.string.lost_phone_attempt_client
    else -> R.string.lost_phone_attempt_disabled
}

/** Setup-entry maps prompt; dismiss keeps system default. */
@Composable
private fun LostPhoneMapsPrompt(
    state: LostPhoneUiState,
    canEdit: Boolean,
    viewModel: LostPhoneViewModel,
) {
    var dismissed by remember { mutableStateOf(false) }
    if (dismissed || !shouldPromptLostPhoneMaps(
            loaded = state.loaded,
            canEdit = canEdit,
            phraseSet = state.phraseSet,
            provider = state.mapsProvider,
            mapsProviderAsked = state.mapsProviderAsked,
        )
    ) {
        return
    }
    MapProviderSheet(
        current = state.mapsProvider,
        onSelect = { provider ->
            dismissed = true
            viewModel.setMapsProvider(provider)
        },
        onDismiss = {
            dismissed = true
            viewModel.markMapsProviderAsked()
        },
    )
}
