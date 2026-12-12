/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import androidx.compose.foundation.focusable
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import com.relay.sms.R
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPickerDialog
import com.relay.sms.ui.components.RelayPickerOption
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.showError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

/**
 * Which Settings dialogs are open. Held by [SettingsScreen] and passed
 * to the dialog composables below, split out of the screen so neither
 * the screen nor any dialog group crosses the Detekt LongMethod /
 * CyclomaticComplexMethod thresholds (CI, 2026-12-12).
 */
class SettingsDialogState {
    var lockModePickerOpen by mutableStateOf(false)
    var autoLockDelayPickerOpen by mutableStateOf(false)
    var textScalePickerOpen by mutableStateOf(false)
    var previewLinesPickerOpen by mutableStateOf(false)
    var lockClearConfirmOpen by mutableStateOf(false)
    var autoDeletePickerOpen by mutableStateOf(false)
    var autoDeletePurgeConfirmOpen by mutableStateOf(false)
    var pinSetupOpen by mutableStateOf(false)
    var panicCodeSetupOpen by mutableStateOf(false)
    var panicCodeClearConfirmOpen by mutableStateOf(false)
    var previewModePickerOpen by mutableStateOf(false)
    var notifStylePickerOpen by mutableStateOf(false)
    var reactionFormatPickerOpen by mutableStateOf(false)
    var defaultRegionPickerOpen by mutableStateOf(false)
    var mapsProviderPickerOpen by mutableStateOf(false)
    var sendDelayPickerOpen by mutableStateOf(false)
    var showPurgeBlockedConfirm by mutableStateOf(false)
    var vaultPinSetupOpen by mutableStateOf(false)
    var vaultPinDisableOpen by mutableStateOf(false)
    var vaultPinForgetConfirmOpen by mutableStateOf(false)
    var vaultPinForceConfirm by mutableStateOf<Int?>(null)
}

@Composable
fun SettingsAppearanceSecurityDialogs(
    dialogs: SettingsDialogState,
    state: AppSettings,
    viewModel: SettingsViewModel,
) {
    if (dialogs.textScalePickerOpen) {
        TextScalePickerDialog(
            current = state.appearance.textScale,
            onPick = { scale ->
                dialogs.textScalePickerOpen = false
                viewModel.update { it.copy(appearance = it.appearance.copy(textScale = scale)) }
            },
            onDismiss = { dialogs.textScalePickerOpen = false },
        )
    }

    // Display-settings sync — the preview-lines picker: 1 or 2
    // lines under each conversation in the list. The pick goes
    // through the display write-back in client mode (see
    // [SettingsViewModel.setDisplaySetting]), not the plain
    // local write.
    if (dialogs.previewLinesPickerOpen) {
        PreviewLinesPickerDialog(
            current = state.conversations.previewLines.coerceIn(1, 2),
            onSelect = { lines ->
                dialogs.previewLinesPickerOpen = false
                viewModel.setDisplaySetting(
                    SyncProtocol.SetDisplaySetting.SETTING_PREVIEW_LINES,
                    JsonPrimitive(lines),
                )
            },
            onDismiss = { dialogs.previewLinesPickerOpen = false },
        )
    }

    // v1.26.1 (audit F4) — sélecteur du délai de verrouillage automatique.
    if (dialogs.autoLockDelayPickerOpen) {
        AutoLockDelayPickerDialog(
            current = state.security.autoLockDelay,
            onPick = { delay ->
                dialogs.autoLockDelayPickerOpen = false
                viewModel.update { it.copy(security = it.security.copy(autoLockDelay = delay)) }
            },
            onDismiss = { dialogs.autoLockDelayPickerOpen = false },
        )
    }
    if (dialogs.lockModePickerOpen) {
        val biometricCtx = androidx.compose.ui.platform.LocalContext.current
        // v1.26.0 — libelle resolu ICI, dans la composition, et non via `Context.getString`
        // au fond d'une coroutine : lint le refuse (LocalContextGetResourceValueCall), et il
        // a raison — un changement de langue ne serait pas repercute sur un texte lu hors
        // composition.
        val biometricUnavailableMsg = stringResource(R.string.lock_biometric_unavailable)
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        LockModePickerDialog(
            currentMode = state.security.lockMode,
            onPick = { mode ->
                dialogs.lockModePickerOpen = false
                when (mode) {
                    // v1.25.3 (audit M23) — un simple tap sur « Aucun » supprimait le PIN et
                    // désarmait le verrouillage, sans retour possible. Le geste est aussi
                    // destructif que le retrait du PIN du coffre : même confirmation. No-op
                    // silencieux si le verrou est déjà désactivé — rien à confirmer.
                    com.relay.sms.domain.settings.LockMode.OFF ->
                        if (state.security.lockMode != com.relay.sms.domain.settings.LockMode.OFF) {
                            dialogs.lockClearConfirmOpen = true
                        }
                    com.relay.sms.domain.settings.LockMode.PIN -> {
                        // PIN-only: opens the 2-field setup. If already on BIOMETRIC, this also
                        // strips the biometric flag back down.
                        if (state.security.lockMode == com.relay.sms.domain.settings.LockMode.BIOMETRIC) {
                            viewModel.disableBiometric()
                        } else {
                            dialogs.pinSetupOpen = true
                        }
                    }
                    com.relay.sms.domain.settings.LockMode.BIOMETRIC -> {
                        // Biometric requires a PIN as fallback. If none yet → run PIN setup first;
                        // the post-PIN flow will flip to BIOMETRIC. Otherwise just promote in place.
                        if (state.security.lockMode == com.relay.sms.domain.settings.LockMode.OFF) {
                            dialogs.pinSetupOpen = true
                            // We rely on the user re-picking BIOMETRIC after setting the PIN —
                            // safer than auto-switching behind a successful PIN setup.
                        } else {
                            scope.launch {
                                // v1.25.3 (audit H2) — vérifier la Classe 3 AVANT d'armer. Sans
                                // ce garde, on laissait activer un déverrouillage biométrique que
                                // LockScreen refuserait ensuite de déclencher : le réglage
                                // affichait « Biométrie » pour quelque chose qui ne se produisait
                                // jamais.
                                val ok = com.relay.sms.ui.security.StrongBiometrics
                                    .isAvailable(biometricCtx) && viewModel.enableBiometricOverPin()
                                if (!ok) {
                                    android.widget.Toast.makeText(
                                        biometricCtx,
                                        biometricUnavailableMsg,
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        }
                    }
                    else -> Unit
                }
            },
            onDismiss = { dialogs.lockModePickerOpen = false },
        )
    }

    if (dialogs.autoDeletePickerOpen) {
        AutoDeleteDialog(
            current = state.security.autoDeleteOlderThanDays,
            onSelect = { days ->
                // Persist mais on NE ferme PAS le dialog : l'utilisateur peut vouloir
                // enchaîner sur "Effacer maintenant" avec la nouvelle profondeur.
                viewModel.update { it.copy(security = it.security.copy(autoDeleteOlderThanDays = days)) }
            },
            onPurgeNow = { /* delegated to confirm dialog */ },
            onRequestConfirm = { dialogs.autoDeletePurgeConfirmOpen = true },
            onDismiss = { dialogs.autoDeletePickerOpen = false },
        )
    }

    if (dialogs.autoDeletePurgeConfirmOpen) {
        val days = state.security.autoDeleteOlderThanDays ?: 0
        if (days > 0) {
            PurgeNowConfirmDialog(
                days = days,
                countLoader = { viewModel.countHistoryToPurge(days) },
                onConfirm = {
                    viewModel.purgeHistoryNow(days)
                    dialogs.autoDeletePurgeConfirmOpen = false
                    dialogs.autoDeletePickerOpen = false
                },
                onDismiss = { dialogs.autoDeletePurgeConfirmOpen = false },
            )
        } else {
            // Cas sentinelle : `days = 0` ne devrait pas arriver car le bouton est
            // disabled, mais on ferme proprement si on y est tombé via une race.
            dialogs.autoDeletePurgeConfirmOpen = false
        }
    }

    if (dialogs.pinSetupOpen) {
        PinSetupDialog(
            onConfirm = { pin ->
                viewModel.setPin(pin)
                dialogs.pinSetupOpen = false
            },
            onDismiss = { dialogs.pinSetupOpen = false },
        )
    }

    // v1.26.0 — meme dialogue que le PIN principal, titre different. Le refus d'un code
    // identique au PIN est traite dans [AppLockManager.setPanicCode] et remonte par un evenement.
    if (dialogs.panicCodeSetupOpen) {
        PinSetupDialog(
            titleRes = R.string.settings_panic_code,
            onConfirm = { code ->
                viewModel.setPanicCode(code)
                dialogs.panicCodeSetupOpen = false
            },
            onDismiss = { dialogs.panicCodeSetupOpen = false },
        )
    }

    if (dialogs.panicCodeClearConfirmOpen) {
        RelayDialog(
            onDismissRequest = { dialogs.panicCodeClearConfirmOpen = false },
            title = stringResource(R.string.settings_panic_code_clear_title),
            content = { Text(stringResource(R.string.settings_panic_code_clear_body)) },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.settings_panic_code_clear_action),
                    onClick = {
                        viewModel.clearPanicCode()
                        dialogs.panicCodeClearConfirmOpen = false
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { dialogs.panicCodeClearConfirmOpen = false },
                )
            },
        )
    }
}

@Composable
fun SettingsNotificationSendingDialogs(
    dialogs: SettingsDialogState,
    state: AppSettings,
    viewModel: SettingsViewModel,
) {
    if (dialogs.previewModePickerOpen) {
        PreviewModePickerDialog(
            current = state.notifications.previewMode,
            onSelect = { mode ->
                viewModel.update {
                    it.copy(notifications = it.notifications.copy(previewMode = mode))
                }
                dialogs.previewModePickerOpen = false
            },
            onDismiss = { dialogs.previewModePickerOpen = false },
        )
    }

    if (dialogs.notifStylePickerOpen) {
        NotificationStylePickerDialog(
            current = state.notifications.style,
            onSelect = { style ->
                viewModel.update {
                    it.copy(notifications = it.notifications.copy(style = style))
                }
                dialogs.notifStylePickerOpen = false
            },
            onDismiss = { dialogs.notifStylePickerOpen = false },
        )
    }

    // v1.8.0 — Dialog de confirmation : Purger les conversations bloquées.
    // Action IRRÉVERSIBLE → autofocus Cancel critique + couleur error pour
    // éviter qu'un user clique "OK" par réflexe et perde ses conv.
    if (dialogs.showPurgeBlockedConfirm) {
        val cancelFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { cancelFocus.requestFocus() }
        RelayDialog(
            onDismissRequest = { dialogs.showPurgeBlockedConfirm = false },
            title = stringResource(R.string.settings_purge_blocked_confirm_title),
            content = { Text(stringResource(R.string.settings_purge_blocked_confirm_body)) },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.action_delete),
                    onClick = {
                        viewModel.purgeBlockedConversations()
                        dialogs.showPurgeBlockedConfirm = false
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { dialogs.showPurgeBlockedConfirm = false },
                    modifier = Modifier
                        .focusRequester(cancelFocus)
                        .focusable(),
                )
            },
        )
    }

    if (dialogs.reactionFormatPickerOpen) {
        ReactionFormatPickerDialog(
            current = state.sending.reactionFormat,
            onSelect = { fmt ->
                viewModel.update {
                    // v1.8.0 (bug 5 fix) — synchronise le legacy `reactionEmojiOnly`
                    // au passage pour qu'un downgrade éventuel vers v1.7.x retrouve
                    // un état cohérent (EMOJI_ONLY → true, autres → false).
                    val legacyEmojiOnly = fmt == com.relay.sms.domain.model.ReactionFormat.EMOJI_ONLY
                    it.copy(
                        sending = it.sending.copy(
                            reactionFormat = fmt,
                            reactionEmojiOnly = legacyEmojiOnly,
                        ),
                    )
                }
                dialogs.reactionFormatPickerOpen = false
            },
            onDismiss = { dialogs.reactionFormatPickerOpen = false },
        )
    }

    if (dialogs.defaultRegionPickerOpen) {
        DefaultRegionPickerDialog(
            current = state.sending.defaultRegionIso,
            onSelect = { iso ->
                viewModel.update { it.copy(sending = it.sending.copy(defaultRegionIso = iso)) }
                dialogs.defaultRegionPickerOpen = false
            },
            onDismiss = { dialogs.defaultRegionPickerOpen = false },
        )
    }

    if (dialogs.sendDelayPickerOpen) {
        // Round 62 — the delay picker, inlined here (it is used
        // exactly once): a separate function would put this file
        // over Detekt's TooManyFunctions threshold.
        RelayPickerDialog(
            title = stringResource(R.string.settings_send_delay_title),
            options = listOf(0, 3, 5, 10).map { seconds ->
                RelayPickerOption(
                    label = if (seconds == 0) {
                        stringResource(R.string.settings_send_delay_off)
                    } else {
                        stringResource(R.string.settings_send_delay_seconds, seconds)
                    },
                    hint = if (seconds == 0) {
                        stringResource(R.string.settings_send_delay_hint)
                    } else {
                        null
                    },
                    selected = state.sending.sendDelaySeconds == seconds,
                    onClick = {
                        viewModel.update {
                            it.copy(sending = it.sending.copy(sendDelaySeconds = seconds))
                        }
                        dialogs.sendDelayPickerOpen = false
                    },
                )
            },
            onDismiss = { dialogs.sendDelayPickerOpen = false },
        )
    }

    if (dialogs.mapsProviderPickerOpen) {
        MapsProviderPickerDialog(
            current = state.smartActions.mapsProvider,
            onSelect = { provider ->
                viewModel.update {
                    it.copy(
                        smartActions = it.smartActions.copy(
                            mapsProvider = provider,
                            mapsProviderAsked = true,
                            // Round 57 — the sync write marker: a
                            // local pick stamps "now", so a later
                            // desktop pick (or an earlier one) wins
                            // by the marker, not by arrival order.
                            mapsProviderUpdatedAt = System.currentTimeMillis(),
                        ),
                    )
                }
                dialogs.mapsProviderPickerOpen = false
            },
            onDismiss = { dialogs.mapsProviderPickerOpen = false },
        )
    }
}

@Composable
fun SettingsVaultPinDialogs(
    dialogs: SettingsDialogState,
    state: AppSettings,
    viewModel: SettingsViewModel,
    snackbarHost: SnackbarHostState,
    rootScope: CoroutineScope,
) {
    // Lint — snackbar labels hoisted into composition
    // (LocalContextGetResourceValueCall), like the event
    // collector below.
    val vaultPinSavedMsg = stringResource(R.string.settings_vault_pin_saved)
    val vaultPinClearedMsg = stringResource(R.string.settings_vault_pin_cleared)
    // v1.13.0 — Dialog setup PIN/pass coffre : saisie + confirmation.
    // v1.27.10 — le MEME dialogue sert au remplacement, avec un champ « PIN actuel » en tete
    // des lors qu'un PIN est deja en place. Un seul aller-retour, donc aucune autorisation a
    // faire vivre entre deux dialogues — c'est ce report d'etat qui aurait recree la faille.
    if (dialogs.vaultPinSetupOpen) {
        VaultPinSetupDialog(
            appPinHint = state.security.lockMode == com.relay.sms.domain.settings.LockMode.PIN ||
                state.security.lockMode == com.relay.sms.domain.settings.LockMode.BIOMETRIC,
            requireCurrent = state.security.vaultPinEnabled,
            onSubmit = { current, newPin -> viewModel.submitVaultPin(current, newPin) },
            probeLockout = { viewModel.vaultLockoutRemainingMs() },
            onSaved = {
                dialogs.vaultPinSetupOpen = false
                rootScope.launch {
                    snackbarHost.showSnackbar(vaultPinSavedMsg)
                }
            },
            onDismiss = { dialogs.vaultPinSetupOpen = false },
        )
    }

    // v1.25.3 (audit M23) — Dialog confirmation désactivation du verrou de l'app. Même patron
    // que le retrait du PIN du coffre juste en dessous : confirm rouge destructif, Annuler autofocus.
    if (dialogs.lockClearConfirmOpen) {
        val cancelFocus = remember { FocusRequester() }
        // `runCatching` comme dans `DestructiveConfirmDialog` : `requestFocus()` jette si le nœud
        // n'est pas encore attaché, et perdre l'autofocus vaut mieux que planter les Réglages.
        LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
        RelayDialog(
            onDismissRequest = { dialogs.lockClearConfirmOpen = false },
            title = stringResource(R.string.settings_lock_clear_confirm_title),
            content = { Text(stringResource(R.string.settings_lock_clear_confirm_body)) },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.settings_lock_clear_confirm_action),
                    onClick = {
                        viewModel.clearLock()
                        dialogs.lockClearConfirmOpen = false
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { dialogs.lockClearConfirmOpen = false },
                    modifier = Modifier.focusRequester(cancelFocus).focusable(),
                )
            },
        )
    }

    // v1.13.0 — retrait du PIN/pass coffre (l'utilisateur desactive le toggle).
    //
    // v1.27.10 (revue externe GitLab !38458) — c'etait une SIMPLE confirmation. Retirer le
    // second facteur ne demandait donc que le premier, et quiconque connaissait le PIN
    // d'application ouvrait le coffre en deux tapes. Le PIN en place est desormais exige, sous
    // la meme temporisation que l'entree dans le coffre.
    if (dialogs.vaultPinDisableOpen) {
        com.relay.sms.ui.components.PinEntryDialog(
            title = stringResource(R.string.settings_vault_pin_clear_confirm_title),
            description = stringResource(R.string.settings_vault_pin_clear_confirm_body),
            confirmLabel = stringResource(R.string.action_disable),
            onVerify = { candidate -> viewModel.disableVaultPin(candidate) },
            probeLockout = { viewModel.vaultLockoutRemainingMs() },
            onVerified = {
                dialogs.vaultPinDisableOpen = false
                rootScope.launch {
                    snackbarHost.showSnackbar(vaultPinClearedMsg)
                }
            },
            onCancel = { dialogs.vaultPinDisableOpen = false },
        )
    }

    // v1.27.10 — porte de sortie « PIN du coffre oublie ». Elle EXISTE, parce qu'un secret
    // irrecuperable sans issue est un piege ; elle est DESTRUCTIVE, parce qu'une issue gratuite
    // serait le contournement qu'on vient de fermer. Le contenu du coffre part avec le PIN.
    if (dialogs.vaultPinForgetConfirmOpen) {
        val cancelFocus = remember { FocusRequester() }
        // Même garde que les autres confirmations destructives de l'écran.
        LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
        RelayDialog(
            onDismissRequest = { dialogs.vaultPinForgetConfirmOpen = false },
            title = stringResource(R.string.settings_vault_pin_forgot_confirm_title),
            content = { Text(stringResource(R.string.settings_vault_pin_forgot_confirm_body)) },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.settings_vault_pin_forgot_confirm_action),
                    onClick = {
                        viewModel.forgetVaultPinAndPurge()
                        dialogs.vaultPinForgetConfirmOpen = false
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { dialogs.vaultPinForgetConfirmOpen = false },
                    modifier = Modifier.focusRequester(cancelFocus).focusable(),
                )
            },
        )
    }

    // v1.28.2 — la sortie de secours de la sortie de secours.
    //
    // Elle n'existe que parce que le refus prudent de la v1.28.1 pouvait devenir une IMPASSE :
    // une liaison durablement fausse — un `telephony_uri` restaure d'un autre telephone — fait
    // echouer le garde d'identite a chaque essai, a l'identique, et l'utilisateur qui a oublie
    // son PIN n'avait plus d'issue. Une porte de sortie qui ne s'ouvre jamais n'en est pas une.
    //
    // Elle ne s'affiche qu'au SECOND echec, et elle dit ce qu'elle coute avant d'agir : le
    // consentement doit etre eclaire, sinon ce n'est pas un consentement.
    val resteAuTelephone = dialogs.vaultPinForceConfirm
    if (resteAuTelephone != null) {
        val cancelFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { cancelFocus.requestFocus() } }
        RelayDialog(
            onDismissRequest = { dialogs.vaultPinForceConfirm = null },
            title = stringResource(R.string.settings_vault_pin_force_title),
            content = {
                Text(
                    stringResource(R.string.settings_vault_pin_force_body, resteAuTelephone),
                )
            },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.settings_vault_pin_force_action),
                    onClick = {
                        viewModel.forgetVaultPinAndPurge(force = true)
                        dialogs.vaultPinForceConfirm = null
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { dialogs.vaultPinForceConfirm = null },
                    modifier = Modifier.focusRequester(cancelFocus).focusable(),
                )
            },
        )
    }
}

@Composable
fun SettingsEventCollector(
    dialogs: SettingsDialogState,
    viewModel: SettingsViewModel,
    snackbarHost: SnackbarHostState,
) {
    // v1.26.0 — libelles du code panique resolus dans la composition, pas via
    // `Context.getString` depuis le collecteur d'evenements : lint le refuse a juste titre
    // (LocalContextGetResourceValueCall), un changement de langue ne serait pas repercute.
    val panicSavedMsg = stringResource(R.string.settings_panic_code_saved)
    val panicRemovedMsg = stringResource(R.string.settings_panic_code_removed)
    val panicSameAsPinMsg = stringResource(R.string.settings_panic_code_same_as_pin)
    val panicNoPinMsg = stringResource(R.string.settings_panic_code_no_pin)
    // v1.26.1 (audit C3) — hissé dans la composition comme ses voisins : un
    // `ctx.getString` dans le collecteur d'événements déclencherait
    // `LocalContextGetResourceValueCall`.
    val pinSameAsPanicMsg = stringResource(R.string.settings_pin_same_as_panic_code)
    // v1.28.3 (F07) — resolue au niveau COMPOSABLE, comme sa voisine ci-dessus : un `Context`
    // capture dans une lambda non composable ne suit pas les changements de configuration.
    val lockDowngradeRefusedMsg = stringResource(R.string.settings_lock_downgrade_vault_refused)
    val lockDowngradeUnverifiableMsg = stringResource(R.string.settings_lock_downgrade_vault_unverifiable)
    // v1.28.3 — idem : gabarit resolu au niveau composable, formate a l'emission.
    val vaultPurgeLocalFailureFmt = stringResource(R.string.settings_vault_pin_forgot_local_failure)
    // Round 55 CI lint fix — idem : gabarits resolus au niveau
    // composable, formates a l'emission (un `ctx.getString` dans le
    // collecteur d'evenements declencherait LocalContextGetResourceValueCall).
    val vaultPinForgotDoneFmt = stringResource(R.string.settings_vault_pin_forgot_done)
    val vaultPinForgotIncompleteFmt = stringResource(R.string.settings_vault_pin_forgot_incomplete)
    // Lint — the purge/residue templates hoisted the same way;
    // formatted at emission, never ctx.getString in the collector.
    val purgeBlockedResultFmt = stringResource(R.string.settings_purge_blocked_result)
    val purgeBlockedNoneMsg = stringResource(R.string.settings_purge_blocked_none)
    val autoDeletePurgeDoneFmt = stringResource(R.string.settings_auto_delete_purge_done)
    val vaultPinForgotResidueFmt = stringResource(R.string.settings_vault_pin_forgot_residue)
    LaunchedEffect(Unit) {
        viewModel.events.collect { e ->
            when (e) {
                // v1.28.3 (F07) — refus d'abaisser le verrouillage : la biometrie est le seul
                // second facteur du Coffre, qui n'est pas vide. En rouge, parce que c'est un
                // refus et non une confirmation, et nomme, parce qu'un geste sans effet ni
                // explication se repete.
                is SettingsViewModel.Event.LockDowngradeRefusedVault ->
                    snackbarHost.showError(lockDowngradeRefusedMsg)
                is SettingsViewModel.Event.LockDowngradeUnverifiable ->
                    snackbarHost.showError(lockDowngradeUnverifiableMsg)
                is SettingsViewModel.Event.BlockedPurged -> {
                    val msg = if (e.count > 0) {
                        purgeBlockedResultFmt.format(e.count)
                    } else {
                        purgeBlockedNoneMsg
                    }
                    snackbarHost.showSnackbar(msg)
                }
                is SettingsViewModel.Event.HistoryPurged -> {
                    snackbarHost.showSnackbar(
                        autoDeletePurgeDoneFmt.format(e.count),
                    )
                }
                SettingsViewModel.Event.PanicCodeSet -> {
                    snackbarHost.showSnackbar(panicSavedMsg)
                }
                SettingsViewModel.Event.PanicCodeCleared -> {
                    snackbarHost.showSnackbar(panicRemovedMsg)
                }
                // v1.26.0 — les deux refus enfermeraient l'utilisateur en mode leurre sans issue,
                // d'ou une erreur explicite plutot qu'un echec muet. Voir
                // [com.relay.sms.security.AppLockManager.setPanicCode].
                is SettingsViewModel.Event.PanicCodeRejected -> {
                    val msg = when (e.outcome) {
                        com.relay.sms.security.AppLockManager.PanicCodeOutcome.SameAsPin ->
                            panicSameAsPinMsg
                        com.relay.sms.security.AppLockManager.PanicCodeOutcome.NoPrimaryPin ->
                            panicNoPinMsg
                        com.relay.sms.security.AppLockManager.PanicCodeOutcome.Ok ->
                            panicSavedMsg
                    }
                    snackbarHost.showError(msg)
                }
                // v1.26.1 (audit C3) — refus symetrique du precedent : le PIN propose est le
                // code panique. Voir [com.relay.sms.security.AppLockManager.setPin].
                SettingsViewModel.Event.PinRejectedSameAsPanicCode -> {
                    snackbarHost.showError(pinSameAsPanicMsg)
                }
                // v1.27.10 — porte de sortie « PIN du coffre oublie » : le compte rend le
                // caractere destructif de l'operation constatable, pas seulement annonce.
                is SettingsViewModel.Event.VaultPurged -> {
                    snackbarHost.showSnackbar(
                        vaultPinForgotDoneFmt.format(e.count),
                    )
                }
                // v1.27.11 (revue externe GitLab !38458, constat 2) — la purge a échoué, le PIN
                // reste donc en place. `showError` et non `showSnackbar` : l'utilisateur croit
                // avoir ouvert son coffre, il faut qu'il apprenne le contraire ici et pas
                // devant un dialogue de PIN qu'il n'attendait plus.
                is SettingsViewModel.Event.VaultPurgeIncomplete -> {
                    snackbarHost.showError(
                        vaultPinForgotIncompleteFmt.format(e.deleted, e.left),
                    )
                }
                // v1.28.2 — second echec : celui-la ne se levera pas tout seul. On ouvre la
                // sortie assumee plutot que de laisser l'utilisateur enferme dehors de son
                // propre coffre. Un dialogue, et non un message : il doit choisir, pas subir.
                is SettingsViewModel.Event.VaultPurgeStuck -> {
                    dialogs.vaultPinForceConfirm = e.left
                }
                // v1.28.3 (audit du 2026-09-09) — echec LOCAL : pas de sortie forcee, et on le
                // dit au lieu de rouvrir un dialogue qui ne mene nulle part.
                is SettingsViewModel.Event.VaultPurgeStuckLocal -> {
                    snackbarHost.showError(vaultPurgeLocalFailureFmt.format(e.deleted, e.left))
                }
                // Le coffre est ouvert, mais des copies systeme restent sur le telephone. C'est
                // la contrepartie acceptee, et elle se dit — `showError` pour qu'elle se voie.
                is SettingsViewModel.Event.VaultPurgedWithResidue -> {
                    snackbarHost.showError(
                        vaultPinForgotResidueFmt.format(e.deleted, e.left),
                    )
                }
                // Feedback round 6 — `ResyncRequested` and `DataWiped` are
                // not handled here anymore: they are emitted by the Advanced
                // screen's actions and collected there (see [AdvancedScreen]).
                else -> Unit
            }
        }
    }
}
