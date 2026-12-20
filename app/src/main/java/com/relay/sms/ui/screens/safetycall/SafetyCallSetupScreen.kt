/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.safetycall

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Message
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.relay.sms.R
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.domain.safetycall.SafetyCallConfig
import com.relay.sms.domain.safetycall.SafetyCallTemplate
import com.relay.sms.domain.safetycall.SafetyCallTriggerRecord
import com.relay.sms.system.notifications.CANAL_DU_SAFETY_CALL
import com.relay.sms.system.safety.rememberSafetyMessageTexts
import com.relay.sms.ui.components.BanniereNotificationsCoupees
import com.relay.sms.ui.components.BanniereRoleSmsManquant
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPickerDialog
import com.relay.sms.ui.components.RelayPickerOption
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayPrimaryButton
import com.relay.sms.ui.components.RelayProViewOnlyNotice
import com.relay.sms.ui.components.RelaySectionLabel
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.components.RelaySnackbarHost
import com.relay.sms.ui.components.RelaySwitchRow
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.showError
import com.relay.sms.ui.screens.license.ProLicenseNavigator
import com.relay.sms.ui.screens.license.proFeatureName
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.BrandWarning
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.util.libelleDeDuree
import java.text.DateFormat
import java.util.Date

/**
 * v1.9.0 — Écran de configuration du Safety call.
 *
 * Structure verticale en 4 sections, chacune dans une [Card] M3 distincte
 * pour une coordination visuelle claire :
 *  1. **État** — Switch enable/disable + description du fonctionnement
 *  2. **Durée** — 4 RadioButtons (24h, 48h, 72h, Custom) — Custom ouvre
 *     un dialog d'input numérique en heures
 *  3. **Contacts** — Liste actuelle (avec bouton remove) + bouton "Ajouter"
 *     qui ouvre un dialog avec champs Nom + Téléphone
 *  4. **Message** — 4 RadioButtons templates (Vérification, Urgent, Suivi,
 *     Personnalisé) + champ de saisie si CUSTOM + aperçu rendu du SMS final
 *
 * Bouton **Save** en bas, validé via [SafetyCallSetupViewModel.save]. Les
 * erreurs de validation s'affichent via SnackBar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SafetyCallSetupScreen(
    onBack: () -> Unit,
    viewModel: SafetyCallSetupViewModel = hiltViewModel(),
) {
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    // v1.27.2 — l'etat REELLEMENT enregistre, pour que l'indicateur ne suive pas le brouillon.
    val savedEnabled by viewModel.savedEnabled.collectAsStateWithLifecycle()
    // v1.27.3 — historique des declenchements passes, lu depuis DataStore et non depuis le
    // brouillon : ce sont des faits, pas une saisie.
    val history by viewModel.history.collectAsStateWithLifecycle()
    val snackbarHost = remember { SnackbarHostState() }
    val isPro = rememberIsPro()
    var addContactDialogOpen by remember { mutableStateOf(false) }
    var customDurationDialogOpen by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current

    // v1.28.12 — le retour du sélecteur système ne porte rien d'utile : c'est le `ON_RESUME`
    // de [BanniereRoleSmsManquant] qui relit l'état du rôle et fait disparaître la bannière.
    val lanceurRoleSms = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { }

    /*
     * v1.25.5 — quitter sans enregistrer ne doit plus jeter la saisie en silence.
     *
     * Le parcours qui a fait remonter le défaut : Mode urgence → « gérer les contacts » → Safety
     * call → « Ajouter un contact » → le dialogue, dont le bouton s'appelait « Enregistrer ».
     * Le contact apparaissait dans la liste, donc tout indiquait que c'était acquis. Or seul le
     * bouton du bas écrit sur le disque : le Retour jetait le brouillon, sans un mot.
     *
     * Le libellé du dialogue est corrigé (« Ajouter »), mais renommer ne suffit pas — on prévient
     * aussi avant de perdre quoi que ce soit.
     *
     * `BackHandler` armé seulement une fois la destination `RESUMED` : composé pendant la
     * transition d'arrivée, il capterait la fin du geste parti de l'écran précédent et ouvrirait
     * ce dialogue par-dessus lui. Voir le correctif du Coffre en v1.25.4.
     */
    val navEntryOwner = LocalLifecycleOwner.current
    val navEntryState by navEntryOwner.lifecycle.currentStateAsState()
    val navEntryResumed = navEntryState.isAtLeast(Lifecycle.State.RESUMED)
    var confirmExitOpen by remember { mutableStateOf(false) }
    val requestExit: () -> Unit = {
        if (viewModel.hasUnsavedChanges) confirmExitOpen = true else onBack()
    }
    BackHandler(enabled = navEntryResumed) { requestExit() }

    // v1.27.2 — un message PAR action, résolu à la composition (un `ctx.getString` dans le
    // `collect` ajouterait une instance de `LocalContextGetResourceValueCall` hors baseline).
    val safetyEnabledMsg = stringResource(R.string.safety_call_saved_enabled)
    val safetyDisabledMsg = stringResource(R.string.safety_call_saved_disabled)
    val contactAddedMsg = stringResource(R.string.safety_call_contact_added)
    val contactRemovedMsg = stringResource(R.string.safety_call_contact_removed)
    val disabledNowMsg = stringResource(R.string.safety_call_setup_disabled_now)
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is SafetyCallSetupViewModel.Event.Saved -> {
                    // Nomme l'état enregistré : « Contacts et réglages enregistrés » ne disait
                    // pas si la surveillance courait ou non.
                    snackbarHost.showSnackbar(
                        if (event.enabled) safetyEnabledMsg else safetyDisabledMsg,
                    )
                    onBack()
                }
                // v1.27.2 — l'ajout se confirme. Le dialogue se refermait en silence.
                SafetyCallSetupViewModel.Event.ContactAdded ->
                    snackbarHost.showSnackbar(contactAddedMsg)
                SafetyCallSetupViewModel.Event.ContactRemoved ->
                    snackbarHost.showSnackbar(contactRemovedMsg)
                // v1.27.2 — l'interrupteur a éteint sur-le-champ : on le confirme, sans quitter
                // l'écran (l'utilisateur peut vouloir continuer à modifier).
                SafetyCallSetupViewModel.Event.DisabledImmediately ->
                    snackbarHost.showSnackbar(disabledNowMsg)
                is SafetyCallSetupViewModel.Event.ValidationError -> {
                    val msgRes = when (event.reason) {
                        SafetyCallSetupViewModel.ValidationReason.NoContacts ->
                            R.string.safety_call_setup_save_validation_no_contacts
                        SafetyCallSetupViewModel.ValidationReason.InvalidPhone ->
                            R.string.safety_call_setup_contact_invalid
                        SafetyCallSetupViewModel.ValidationReason.MaxContactsReached ->
                            R.string.safety_call_setup_contact_max_reached
                        SafetyCallSetupViewModel.ValidationReason.EmptyCustomMessage ->
                            R.string.safety_call_setup_save_validation_custom_empty
                        // v1.26.1 (audit M5) — carnet partagé avec le Mode urgence.
                        SafetyCallSetupViewModel.ValidationReason.SharedWithEmergency ->
                            R.string.safety_call_setup_shared_with_emergency
                    }
                    // v1.9.0 — validation = erreur rouge, pas confirmation bleue.
                    snackbarHost.showError(ctx.getString(msgRes))
                }
            }
        }
    }

    // Current Relay design system: grouped tonal segments on the
    // shared surface, like Settings and Encryption.
    val pageBackground = MaterialTheme.colorScheme.surface

    Scaffold(
        containerColor = pageBackground,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.safety_call_setup_title),
                        style = RelayText.ThreadTitle,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = requestExit) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
        snackbarHost = { RelaySnackbarHost(snackbarHost) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp),
        ) {
            // Feedback round 8 — the Settings row shows only the state now;
            // the long description lives here, at the top of the setup screen.
            Text(
                text = stringResource(R.string.settings_safety_call_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 16.dp),
            )
            if (!isPro) {
                RelayProViewOnlyNotice(
                    icon = Icons.Outlined.Shield,
                    title = stringResource(
                        R.string.pro_explain_title,
                        proFeatureName(ProFeature.SAFETY_EMERGENCY),
                    ),
                    body = stringResource(R.string.pro_explain_body),
                    onClick = ProLicenseNavigator.open,
                )
            }
            // v1.28.12 — AVANT tout le reste : sans le rôle d'application SMS par défaut, rien
            // ne partira à l'échéance. L'écran l'ignorait entièrement, et l'utilisateur pouvait
            // armer une protection inerte en croyant être couvert.
            BanniereRoleSmsManquant(
                aLeRole = { viewModel.defaultAppManager.isDefault() },
                onCorriger = {
                    viewModel.defaultAppManager.buildChangeDefaultIntent()
                        ?.let { lanceurRoleSms.launch(it) }
                },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            // v1.28.13 — l'avertissement avant envoi et l'arrêt de la séquence passent par des
            // notifications : sans elles, le Safety call part sans prévenir, et on ne l'arrête plus
            // qu'en rouvrant l'application.
            BanniereNotificationsCoupees(
                message = stringResource(R.string.notifications_off_safety_call),
                canaux = listOf(CANAL_DU_SAFETY_CALL),
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            StatusSection(
                draft = draft,
                savedEnabled = savedEnabled,
                isPro = isPro,
                onToggle = viewModel::setEnabled,
            )
            DurationSection(
                draft = draft,
                enabled = isPro,
                onSelect = viewModel::setTimeoutMs,
                onOpenCustom = { customDurationDialogOpen = true },
            )
            ContactsSection(
                draft = draft,
                enabled = isPro,
                onAdd = { addContactDialogOpen = true },
                onRemove = viewModel::removeContact,
            )
            TemplateSection(
                draft = draft,
                enabled = isPro,
                onSelectTemplate = viewModel::setTemplate,
                onCustomMessageChange = viewModel::setCustomMessage,
            )
            Spacer(Modifier.size(8.dp))
            // v1.27.3 — l'avertissement se lit JUSTE AVANT le geste qui engage. Demande de Patrice
            // le 2026-08-06, après que deux de ses propres tests se soient arrêtés là-dessus.
            // Il garde son fond orange : la teinte est délibérée (avertissement de sécurité, pas
            // un bandeau décoratif) et le texte noir dessus est le seul couple qui passe le
            // seuil AA — voir le KDoc de TimerResetWarning.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                TimerResetWarning()
            }
            Spacer(Modifier.size(8.dp))
            RelayPrimaryButton(
                text = stringResource(R.string.safety_call_setup_save),
                onClick = viewModel::save,
                enabled = isPro,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            // v1.27.3 — l'historique vient APRÈS le bouton d'enregistrement : ce n'est pas un champ
            // du formulaire mais une lecture du passé, et il ne doit pas s'interposer entre la
            // saisie et l'action qui la valide.
            HistorySection(history = history)
            Spacer(Modifier.size(24.dp))
        }
    }

    if (confirmExitOpen) {
        RelayDialog(
            onDismissRequest = { confirmExitOpen = false },
            title = stringResource(R.string.safety_call_setup_unsaved_title),
            content = {
                Text(
                    text = stringResource(R.string.safety_call_setup_unsaved_body),
                    style = RelayText.Preview,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.safety_call_setup_save),
                    onClick = {
                        confirmExitOpen = false
                        // `save` émet `Saved`, dont l'observateur appelle déjà `onBack()`. En cas
                        // d'échec de validation, on reste sur l'écran avec le motif affiché — c'est
                        // voulu : sortir alors reviendrait à perdre la saisie malgré l'avertissement.
                        viewModel.save()
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_discard),
                    onClick = {
                        confirmExitOpen = false
                        onBack()
                    },
                )
            },
        )
    }

    if (addContactDialogOpen) {
        AddContactDialog(
            onDismiss = { addContactDialogOpen = false },
            onConfirm = { name, phone ->
                // v1.25.5 — on ne referme QUE si l'ajout a abouti. Le dialogue se fermait
                // auparavant dans tous les cas : un numéro refusé disparaissait avec lui, et le
                // motif du refus s'affichait dans un bandeau, derrière un dialogue déjà parti.
                if (viewModel.addContact(name, phone)) addContactDialogOpen = false
            },
        )
    }
    if (customDurationDialogOpen) {
        CustomDurationDialog(
            initialHours = (draft.timeoutMs / 3_600_000L).toInt().coerceIn(1, MAX_CUSTOM_HOURS),
            onDismiss = { customDurationDialogOpen = false },
            onConfirm = { hours ->
                viewModel.setTimeoutMs(hours.toLong() * 3_600_000L)
                customDurationDialogOpen = false
            },
        )
    }
}

@Composable
private fun StatusSection(
    draft: SafetyCallConfig,
    savedEnabled: Boolean,
    isPro: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    RelaySectionLabel(text = stringResource(R.string.safety_call_setup_section_status))
    RelaySettingsGroup {
        item {
            RelaySwitchRow(
                icon = Icons.Outlined.Shield,
                title = stringResource(R.string.safety_call_setup_toggle_enable),
                subtitle = stringResource(R.string.safety_call_setup_toggle_desc),
                checked = draft.enabled,
                // Free can view; an already-armed Safety call can
                // always be turned off, never turned on or edited.
                enabled = isPro || savedEnabled,
                onCheckedChange = { value -> if (isPro || !value) onToggle(value) },
            )
        }
        item {
            val activeColor = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) {
                com.relay.sms.ui.theme.BrandSuccessDark
            } else {
                com.relay.sms.ui.theme.BrandSuccessLight
            }
            RelaySettingRow(
                icon = Icons.Outlined.Timer,
                title = stringResource(R.string.safety_call_setup_state_label),
                subtitle = if (draft.enabled != savedEnabled) {
                    stringResource(R.string.safety_call_setup_state_unsaved)
                } else {
                    null
                },
                trailing = {
                    Text(
                        text = if (savedEnabled) {
                            stringResource(R.string.safety_call_setup_state_on)
                        } else {
                            stringResource(R.string.safety_call_setup_state_off)
                        },
                        style = RelayText.MessageBody,
                        fontWeight = FontWeight.SemiBold,
                        color = if (savedEnabled) activeColor else MaterialTheme.colorScheme.error,
                    )
                },
            )
        }
    }
}

/** Libellé de la durée courante : « 24 heures », ou « Personnalisée · 96 heures » hors standard. */
@Composable
private fun durationLabelText(timeoutMs: Long): String {
    val hours = (timeoutMs / 3_600_000L).toInt()
    return when (timeoutMs) {
        SafetyCallConfig.TIMEOUT_24H_MS -> stringResource(R.string.safety_call_setup_duration_24h)
        SafetyCallConfig.TIMEOUT_48H_MS -> stringResource(R.string.safety_call_setup_duration_48h)
        SafetyCallConfig.TIMEOUT_72H_MS -> stringResource(R.string.safety_call_setup_duration_72h)
        // v1.28.12 (mesure sur appareil, S24 en italien) — le PLURIEL, pas la forme
        // abrégée. La puce affichait « 1 h » au milieu de « 24 ore / 48 ore / 72 ore » :
        // traduite, donc invisible à la parité, mais abrégée là où ses voisines ne le
        // sont pas. Un lecteur italien y voit du texte non traduit.
        else -> stringResource(R.string.safety_call_setup_duration_custom) + " · " +
            pluralStringResource(R.plurals.safety_duration_hours, hours, hours)
    }
}

@Composable
private fun DurationSection(
    draft: SafetyCallConfig,
    enabled: Boolean,
    onSelect: (Long) -> Unit,
    onOpenCustom: () -> Unit,
) {
    var pickerOpen by remember { mutableStateOf(false) }
    val current = draft.timeoutMs
    val isStandard = current == SafetyCallConfig.TIMEOUT_24H_MS ||
        current == SafetyCallConfig.TIMEOUT_48H_MS ||
        current == SafetyCallConfig.TIMEOUT_72H_MS
    RelaySectionLabel(text = stringResource(R.string.safety_call_setup_section_duration))
    RelaySettingsGroup {
        item(onClick = if (enabled) ({ pickerOpen = true }) else null) {
            RelaySettingRow(
                icon = Icons.Outlined.Timer,
                title = durationLabelText(current),
                subtitle = stringResource(R.string.safety_call_setup_duration_custom_hint),
                chevron = true,
                modifier = Modifier.alpha(if (enabled) 1f else 0.5f),
            )
        }
    }
    if (pickerOpen && enabled) {
        RelayPickerDialog(
            title = stringResource(R.string.safety_call_setup_section_duration),
            options = listOf(
                RelayPickerOption(
                    label = stringResource(R.string.safety_call_setup_duration_24h),
                    selected = current == SafetyCallConfig.TIMEOUT_24H_MS,
                    onClick = {
                        onSelect(SafetyCallConfig.TIMEOUT_24H_MS)
                        pickerOpen = false
                    },
                ),
                RelayPickerOption(
                    label = stringResource(R.string.safety_call_setup_duration_48h),
                    selected = current == SafetyCallConfig.TIMEOUT_48H_MS,
                    onClick = {
                        onSelect(SafetyCallConfig.TIMEOUT_48H_MS)
                        pickerOpen = false
                    },
                ),
                RelayPickerOption(
                    label = stringResource(R.string.safety_call_setup_duration_72h),
                    selected = current == SafetyCallConfig.TIMEOUT_72H_MS,
                    onClick = {
                        onSelect(SafetyCallConfig.TIMEOUT_72H_MS)
                        pickerOpen = false
                    },
                ),
                RelayPickerOption(
                    label = if (isStandard) {
                        stringResource(R.string.safety_call_setup_duration_custom)
                    } else {
                        durationLabelText(current)
                    },
                    selected = !isStandard,
                    onClick = {
                        pickerOpen = false
                        onOpenCustom()
                    },
                ),
            ),
            onDismiss = { pickerOpen = false },
        )
    }
}

@Composable
private fun ContactsSection(
    draft: SafetyCallConfig,
    enabled: Boolean,
    onAdd: () -> Unit,
    onRemove: (Int) -> Unit,
) {
    RelaySectionLabel(text = stringResource(R.string.safety_call_setup_section_contacts))
    RelaySettingsGroup {
        draft.contacts.forEachIndexed { index, contact ->
            item {
                RelaySettingRow(
                    icon = Icons.Outlined.Contacts,
                    title = contact.sanitizedDisplayName() ?: contact.phoneNumber,
                    subtitle = contact.phoneNumber.takeIf {
                        contact.sanitizedDisplayName() != null
                    },
                    modifier = Modifier.alpha(if (enabled) 1f else 0.5f),
                    trailing = {
                        IconButton(onClick = { onRemove(index) }, enabled = enabled) {
                            Icon(
                                painterResource(R.drawable.ic_trash),
                                contentDescription = stringResource(
                                    R.string.safety_call_setup_remove_contact,
                                ),
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    },
                )
            }
        }
        if (draft.contacts.size < SafetyCallConfig.MAX_CONTACTS) {
            item(onClick = if (enabled) onAdd else null) {
                RelaySettingRow(
                    icon = Icons.Outlined.PersonAdd,
                    title = stringResource(R.string.safety_call_setup_add_contact),
                    chevron = true,
                    modifier = Modifier.alpha(if (enabled) 1f else 0.5f),
                )
            }
        } else {
            item {
                RelaySettingRow(
                    icon = Icons.Outlined.Contacts,
                    title = stringResource(R.string.safety_call_setup_contact_max_reached),
                )
            }
        }
    }
}

@Composable
private fun TemplateSection(
    draft: SafetyCallConfig,
    enabled: Boolean,
    onSelectTemplate: (SafetyCallTemplate) -> Unit,
    onCustomMessageChange: (String) -> Unit,
) {
    RelaySectionLabel(text = stringResource(R.string.safety_call_setup_section_template))
    RelaySettingsGroup {
        item {
            TemplateOption(
                label = stringResource(R.string.safety_call_setup_template_check_in),
                selected = draft.template == SafetyCallTemplate.CHECK_IN,
                enabled = enabled,
                onClick = { onSelectTemplate(SafetyCallTemplate.CHECK_IN) },
            )
        }
        item {
            TemplateOption(
                label = stringResource(R.string.safety_call_setup_template_urgent),
                selected = draft.template == SafetyCallTemplate.URGENT,
                enabled = enabled,
                onClick = { onSelectTemplate(SafetyCallTemplate.URGENT) },
            )
        }
        item {
            TemplateOption(
                label = stringResource(R.string.safety_call_setup_template_follow_up),
                selected = draft.template == SafetyCallTemplate.FOLLOW_UP,
                enabled = enabled,
                onClick = { onSelectTemplate(SafetyCallTemplate.FOLLOW_UP) },
            )
        }
        item {
            TemplateOption(
                label = stringResource(R.string.safety_call_setup_template_custom),
                selected = draft.template == SafetyCallTemplate.CUSTOM,
                enabled = enabled,
                onClick = { onSelectTemplate(SafetyCallTemplate.CUSTOM) },
            )
        }
        if (draft.template == SafetyCallTemplate.CUSTOM) {
            item {
                RelayTextField(
                    value = draft.customMessage,
                    onValueChange = onCustomMessageChange,
                    placeholder = stringResource(R.string.safety_call_setup_template_custom_label),
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    maxLines = 4,
                )
            }
        }
        item {
            RelaySettingRow(
                icon = Icons.AutoMirrored.Outlined.Message,
                title = stringResource(R.string.safety_call_setup_template_preview),
                subtitle = rememberSafetyMessageTexts()
                    .safetyCallBody(draft.template, draft.timeoutMs, draft.customMessage)
                    .ifBlank { "—" },
            )
        }
    }
}

@Composable
private fun TemplateOption(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    RelaySettingRow(
        title = label,
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.5f)
            .selectable(
                selected = selected,
                enabled = enabled,
                onClick = onClick,
                role = Role.RadioButton,
            ),
        trailing = {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                colors = RadioButtonDefaults.colors(selectedColor = brandBlue()),
            )
        },
    )
}

/**
 * v1.27.3 — **le comportement le plus surprenant de la fonction, dit à l'endroit où il compte.**
 *
 * # Pourquoi ce bandeau existe
 *
 * Rien dans l'application n'expliquait que le minuteur repart de zéro à chaque ouverture. Patrice
 * l'a découvert en testant : deux de ses essais du 2026-08-05 se sont arrêtés d'eux-mêmes parce qu'il
 * avait rouvert Relay entre-temps, et il a d'abord cru à un défaut.
 *
 * # Le texte est exact, et sa précision n'est pas cosmétique
 *
 * La remise à zéro exige **deux** conditions, pas une : `repeatOnLifecycle(RESUMED)` **et** un état
 * de verrou `Unlocked`/`Disabled` (`MainActivity.observeRealOpenForSafetyCallReset`). Donc ouvrir et
 * **déverrouiller** — arriver sur l'écran de verrouillage sans entrer son code ne remet rien à zéro.
 *
 * ⚠️ Et surtout : **utiliser le téléphone pour autre chose ne compte pas.** Une formulation du genre
 * « si vous touchez à l'application » laisserait croire qu'il faut cesser de se servir de son
 * téléphone, ce qui rendrait la fonction inutilisable. Sur une fonction de sécurité, un avertissement
 * approximatif est pire que pas d'avertissement.
 *
 * La dernière phrase énonce la conséquence — l'alerte part — parce que c'est elle qui donne son sens
 * à tout le reste.
 */
@Composable
private fun TimerResetWarning() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(BrandWarning, shape = RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        // 🔴 v1.27.3 (relecture Codex du 2026-08-06, SC-UI-1273-02) — **noir, pas blanc.**
        //
        // La première version posait du blanc sur cet orange en s'appuyant sur un contraste de
        // 4,87:1 que j'avais écrit dans le code. **Ce chiffre était faux.** Calcul WCAG refait :
        //
        //   luminance relative de #E65100 .... 0,22708
        //   blanc opaque ..................... 3,79:1   ← sous le seuil AA de 4,5:1
        //   blanc à 85 % composé ............. 3,12:1   ← pire encore
        //   noir opaque ...................... 5,54:1   ← conforme
        //
        // Le titre est en `bodyMedium` et le corps en `bodySmall` : ni l'un ni l'autre n'entre dans
        // la définition du « grand texte », le seuil applicable est donc bien 4,5:1.
        //
        // Et **plus d'opacité sur le corps** : c'est la phrase qui porte la règle complète — ouvrir
        // ET déverrouiller remet le minuteur à zéro, se servir du téléphone pour autre chose ne
        // change rien. La dégrader était exactement le mauvais arbitrage.
        //
        // Le fond orange et l'alias [BrandWarning] sont conservés : la teinte est délibérée, et
        // toucher `BrandBlocked` globalement affecterait d'autres écrans.
        Icon(
            imageVector = Icons.Outlined.WarningAmber,
            contentDescription = null,
            tint = Color.Black,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.size(8.dp))
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.safety_call_reset_warning_title),
                color = Color.Black,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            )
            Spacer(Modifier.size(4.dp))
            Text(
                text = stringResource(R.string.safety_call_reset_warning_body),
                color = Color.Black,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/**
 * v1.27.3 — **historique des déclenchements**, du plus récent au plus ancien.
 *
 * # La question à laquelle cette section répond
 *
 * « Est-ce que ça s'est déjà déclenché, quand, et vers qui ? » — sans réponse jusqu'ici. La
 * notification de fin de séquence ne pouvait pas la porter : elle se balaie, elle ne survit pas au
 * redémarrage, et elle disparaît dès qu'on la tape, y compris sans l'avoir lue.
 *
 * # La garde du mode leurre est en amont, et c'est délibéré
 *
 * Rien ici ne teste `isPanicDecoy`, parce que cet écran n'est **pas atteignable** sous contrainte :
 * la route est dépilée à l'entrée en mode leurre (`AppRoot`) et la section qui y mène est masquée
 * dans les Réglages. Une troisième garde sur l'affichage laisserait croire que l'accès, lui, est
 * ouvert — c'est exactement l'inversion qui a produit le constat P-05.
 *
 * # Ce qui n'est pas affiché
 *
 * Jamais le corps des messages. Un historique qui les conserverait deviendrait, pour qui s'emparerait
 * du téléphone, la description écrite d'un réseau de soutien et de la façon de l'alerter.
 */
@Composable
private fun HistorySection(history: List<SafetyCallTriggerRecord>) {
    // Un seul formateur pour toute la liste, mémorisé : `DateFormat` n'est pas thread-safe, et la
    // composition est mono-thread par définition. Même motif que [ChatFormatters].
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    RelaySectionLabel(text = stringResource(R.string.safety_call_history_title))
    RelaySettingsGroup {
        if (history.isEmpty()) {
            item {
                RelaySettingRow(
                    icon = Icons.Outlined.Timer,
                    title = stringResource(R.string.safety_call_history_empty),
                )
            }
        }
        history.forEach { record ->
            item {
                RelaySettingRow(
                    icon = Icons.Outlined.Timer,
                    title = dateFormat.format(Date(record.triggeredAt)),
                    subtitle = buildString {
                        append(
                            pluralStringResource(
                                R.plurals.safety_call_history_count,
                                record.messagesDelivered,
                                record.messagesDelivered,
                                record.totalMessages,
                            ),
                        )
                        if (record.recipients.isNotEmpty()) {
                            append("\n")
                            append(
                                stringResource(
                                    R.string.safety_call_history_recipients,
                                    record.recipients.joinToString(", "),
                                ),
                            )
                        }
                        if (!record.isComplete) {
                            append("\n")
                            append(stringResource(R.string.safety_call_history_stopped))
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun AddContactDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String?, phone: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.safety_call_setup_add_contact),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RelayTextField(
                    value = name,
                    onValueChange = { name = it.take(40) },
                    placeholder = stringResource(R.string.safety_call_setup_contact_name_label),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                RelayTextField(
                    value = phone,
                    onValueChange = { phone = it.take(20) },
                    placeholder = stringResource(R.string.safety_call_setup_contact_phone_label),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.action_add),
                onClick = { onConfirm(name.ifBlank { null }, phone) },
                confirm = true,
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

/**
 * v1.9.0 — cap absolu de la durée custom saisie en heures.
 * Aligne sur [com.relay.sms.domain.safetycall.SafetyCallConfig.TIMEOUT_MAX_MS]
 * (30 jours = 720 heures). Au-delà, Safety Call perd son sens pratique.
 */
private const val MAX_CUSTOM_HOURS: Int = 720

@Composable
private fun CustomDurationDialog(
    initialHours: Int,
    onDismiss: () -> Unit,
    onConfirm: (hours: Int) -> Unit,
) {
    var value by remember { mutableStateOf(initialHours.toString()) }
    val parsed = value.toIntOrNull()?.coerceIn(1, MAX_CUSTOM_HOURS)
    // v1.9.0 — aperçu auto sous le champ : `"96 h ≈ 4 jours"` dès que ≥ 24h.
    // Aide l'user à se représenter visuellement la durée sans qu'il ait à
    // diviser mentalement par 24.
    val supportingLabel = when {
        parsed == null -> pluralStringResource(R.plurals.safety_duration_hours, 0, 0)
        // v1.28.12 — l'aperçu passe par [libelleDeDuree] et par le format d'heure déjà
        // traduit. Il était écrit ici à la main, en français : un Italien qui saisissait
        // 96 lisait « 96 h ≈ 4 jours ». Même défaut, même jour, même correctif que dans
        // l'écran des réglages — et c'est parce qu'ils étaient écrits deux fois qu'ils
        // ont divergé de leurs traductions deux fois.
        parsed >= 24 -> stringResource(
            R.string.safety_call_setup_duration_approx,
            pluralStringResource(R.plurals.safety_duration_hours, parsed, parsed),
            libelleDeDuree(parsed),
        )
        else -> pluralStringResource(R.plurals.safety_duration_hours, parsed, parsed)
    }
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.safety_call_setup_duration_custom),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RelayTextField(
                    value = value,
                    onValueChange = { input -> value = input.filter { it.isDigit() }.take(3) },
                    placeholder = stringResource(R.string.safety_call_setup_duration_custom),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = supportingLabel,
                    style = RelayText.Timestamp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            RelayPillButton(
                text = stringResource(R.string.action_save),
                onClick = { parsed?.let(onConfirm) },
                enabled = parsed != null,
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
