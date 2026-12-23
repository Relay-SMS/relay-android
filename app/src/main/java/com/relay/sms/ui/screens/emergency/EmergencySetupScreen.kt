/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.emergency

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Message
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Phone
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.relay.sms.R
import com.relay.sms.domain.emergency.EmergencyTemplate
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.system.emergency.EmergencyNumbers
import com.relay.sms.system.notifications.CANAL_DU_RACCOURCI_D_URGENCE
import com.relay.sms.system.safety.rememberSafetyMessageTexts
import com.relay.sms.ui.components.BanniereNotificationsCoupees
import com.relay.sms.ui.components.BanniereRoleSmsManquant
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayPrimaryButton
import com.relay.sms.ui.components.RelayProViewOnlyNotice
import com.relay.sms.ui.components.RelaySectionLabel
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.components.RelaySnackbarHost
import com.relay.sms.ui.components.RelaySwitchRow
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayWarningCard
import com.relay.sms.ui.components.rememberPermissionLocalisation
import com.relay.sms.ui.screens.license.ProLicenseNavigator
import com.relay.sms.ui.screens.license.proFeatureName
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue

/**
 * v1.10.0 — Écran de configuration du Mode urgence.
 *
 * 3 sections :
 *  1. **Activation** — Switch enable/disable + description
 *  2. **Message** — RadioButtons sur les 3 templates (NEED_HELP / DANGER /
 *     DISCREET) + preview du rendu
 *  3. **Géolocalisation** — Switch inclure les coordonnées (`includeLocation`)
 *     + alerte explicative ("nécessite la permission Localisation")
 *  4. **Contacts** — Lien vers le setup Safety Call (réutilise la même
 *     liste, pas de duplication)
 *
 * Validation au save : aucun champ requis individuellement (tout est
 * optionnel). Si `enabled = true` ET pas de contacts Safety Call, on
 * laisse sauver mais le bouton URGENCE sera grisé jusqu'à la config.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun EmergencySetupScreen(
    onBack: () -> Unit,
    onOpenSafetyCallSetup: () -> Unit,
    viewModel: EmergencyViewModel = hiltViewModel(),
) {
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    // v1.27.2 — etat REELLEMENT ENREGISTRE. Distinct de `draft.enabled`, qui n est qu une
    // intention tant que l activation n a pas ete validee.
    val savedEnabled = viewModel.state.collectAsStateWithLifecycle().value.enabled
    val contactsCount by viewModel.safetyCallContactsCount.collectAsStateWithLifecycle()
    val shortcutEnabled by viewModel.shortcutEnabled.collectAsStateWithLifecycle()
    val localNumberEnabled by viewModel.localNumberEnabled.collectAsStateWithLifecycle()
    val sendIAmOkSms by viewModel.sendIAmOkSms.collectAsStateWithLifecycle()
    // v1.25.5 — la liste elle-même, pour l'afficher au lieu d'un simple compte.
    val emergencyContacts by viewModel.safetyCallContacts.collectAsStateWithLifecycle()
    val snackbarHost = remember { SnackbarHostState() }
    val isPro = rememberIsPro()

    // v1.28.12 — le retour du sélecteur système ne porte rien d'utile : c'est le `ON_RESUME`
    // de [BanniereRoleSmsManquant] qui relit l'état du rôle et fait disparaître la bannière.
    val lanceurRoleSms = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult(),
    ) { }

    // v1.27.2 — AVERTISSEMENT AU RETOUR. Constate sur appareil : « si je fais retour ca m indique
    // rien ». Quitter jetait le brouillon en silence — sur une fonction qui envoie de vrais SMS
    // avec la position, croire l avoir activee alors qu elle ne l est pas est le mauvais sens
    // d echec. Le Safety call previent depuis la v1.25.5 ; celui-ci etait reste en arriere.
    //
    // `BackHandler` arme seulement une fois la destination RESUMED : compose pendant la
    // transition d arrivee, il capterait la fin du geste parti de l ecran precedent et ouvrirait
    // ce dialogue par-dessus lui. Voir le correctif du Coffre en v1.25.4.
    val navEntryOwner = LocalLifecycleOwner.current
    val navEntryState by navEntryOwner.lifecycle.currentStateAsState()
    val navEntryResumed = navEntryState.isAtLeast(Lifecycle.State.RESUMED)
    var confirmExitOpen by remember { mutableStateOf(false) }
    val requestExit: () -> Unit = {
        if (viewModel.hasUnsavedChanges) confirmExitOpen = true else onBack()
    }
    BackHandler(enabled = navEntryResumed) { requestExit() }
    // v1.10.0 audit S1+U2 — prompt permission ACCESS_FINE_LOCATION quand
    // l'user active "Inclure la position". Sans ça, le switch ON sans
    // permission = SMS sans coordonnées en cas d'urgence (faux sentiment
    // de sécurité).
    // v1.28.13 — exacte OU approximative, cf. [rememberPermissionLocalisation].
    val localisation = rememberPermissionLocalisation()
    val locationGranted = localisation.accordee

    // v1.27.2 — résolues à la composition : un `context.getString` dans le `collect` ajouterait
    // une instance de `LocalContextGetResourceValueCall` au-delà de la baseline lint.
    val emergencyEnabledMsg = stringResource(R.string.emergency_saved_enabled)
    val emergencyDisabledMsg = stringResource(R.string.emergency_saved_disabled)
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            // v1.10.0 audit C2 — `when` exhaustif (le compilateur signale
            // tout nouveau case ajouté à Event).
            when (event) {
                // v1.27.2 — l'interrupteur a éteint sur-le-champ. On le confirme sans fermer
                // l'écran : la personne est peut-être en train d'ajuster d'autres réglages, et
                // rien ne reste à valider pour cette action-là.
                is EmergencyViewModel.Event.DisabledImmediately -> {
                    snackbarHost.showSnackbar(emergencyDisabledMsg)
                }
                is EmergencyViewModel.Event.Saved -> {
                    // v1.27.2 — le message nomme ce qui vient de se passer. Il affichait
                    // jusqu'ici le libellé du BOUTON (`action_save`), qui ne disait pas si le
                    // mode urgence venait d'être activé ou éteint.
                    snackbarHost.showSnackbar(
                        if (event.enabled) emergencyEnabledMsg else emergencyDisabledMsg,
                    )
                    onBack()
                }
                is EmergencyViewModel.Event.Triggered -> Unit // vient d'EmergencyScreen
                // v1.27.2 — émis par le bouton « Désactiver » d'[EmergencyScreen], qui gère
                // lui-même son message et son retour. Rien à faire ici.
                EmergencyViewModel.Event.Disabled -> Unit
            }
        }
    }

    if (confirmExitOpen) {
        UnsavedChangesDialog(
            onSave = {
                confirmExitOpen = false
                // `save` emet `Saved`, dont l observateur appelle deja `onBack()`.
                viewModel.save()
            },
            onDiscard = {
                confirmExitOpen = false
                onBack()
            },
            onDismiss = { confirmExitOpen = false },
        )
    }

    val pageBackground = MaterialTheme.colorScheme.surface

    Scaffold(
        containerColor = pageBackground,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.emergency_setup_title),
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
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp),
        ) {
            // Feedback round 8 — the Settings row shows only the state now;
            // the long description lives here, at the top of the setup screen.
            Text(
                text = stringResource(R.string.settings_emergency_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 16.dp),
            )
            Text(
                text = stringResource(R.string.emergency_setup_shortcut_note),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 12.dp),
            )
            if (!isPro) {
                RelayProViewOnlyNotice(
                    icon = Icons.Outlined.WarningAmber,
                    title = stringResource(
                        R.string.pro_explain_title,
                        proFeatureName(ProFeature.SAFETY_EMERGENCY),
                    ),
                    body = stringResource(R.string.pro_explain_body),
                    onClick = ProLicenseNavigator.open,
                )
            }
            // v1.28.12 — AVANT tout le reste : sans le role d'application SMS par defaut, le
            // bouton d'urgence n'enverra rien. Cet ecran l'ignorait entierement.
            BanniereRoleSmsManquant(
                aLeRole = { viewModel.defaultAppManager.isDefault() },
                onCorriger = {
                    viewModel.defaultAppManager.buildChangeDefaultIntent()
                        ?.let { lanceurRoleSms.launch(it) }
                },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            RelaySectionLabel(text = stringResource(R.string.emergency_setup_enable_title))
            RelaySettingsGroup {
                item {
                    RelaySwitchRow(
                        icon = Icons.Outlined.WarningAmber,
                        title = stringResource(R.string.emergency_setup_enable_title),
                        subtitle = stringResource(R.string.emergency_setup_enable_desc),
                        checked = draft.enabled,
                        enabled = isPro || savedEnabled,
                        onCheckedChange = { value ->
                            if (isPro || !value) viewModel.setEnabled(value)
                        },
                    )
                }
                item {
                    RelaySettingRow(
                        icon = Icons.Outlined.WarningAmber,
                        title = stringResource(R.string.safety_call_setup_state_label),
                        subtitle = if (draft.enabled && !savedEnabled) {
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
                                color = if (savedEnabled) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                            )
                        },
                    )
                }
            }

            EmergencyShortcutSection(
                viewModel = viewModel,
                isPro = isPro,
                emergencyOn = savedEnabled || draft.enabled,
                shortcutEnabled = shortcutEnabled,
                localNumberEnabled = localNumberEnabled,
                sendIAmOkSms = sendIAmOkSms,
            )

            RelaySectionLabel(text = stringResource(R.string.emergency_setup_template_title))
            RelaySettingsGroup {
                EmergencyTemplate.entries.forEach { template ->
                    val labelRes = when (template) {
                        EmergencyTemplate.NEED_HELP -> R.string.emergency_setup_template_need_help
                        EmergencyTemplate.DANGER -> R.string.emergency_setup_template_danger
                        EmergencyTemplate.DISCREET -> R.string.emergency_setup_template_discreet
                    }
                    item {
                        RelaySettingRow(
                            icon = Icons.AutoMirrored.Outlined.Message,
                            title = stringResource(labelRes),
                            subtitle = rememberSafetyMessageTexts().emergencyBody(
                                template,
                                if (draft.includeLocation && locationGranted) {
                                    lienDExemple(approximative = !localisation.exacte)
                                } else {
                                    null
                                },
                            ),
                            modifier = Modifier
                                .alpha(if (isPro) 1f else 0.5f)
                                .selectable(
                                    selected = draft.template == template,
                                    enabled = isPro,
                                    onClick = { viewModel.setTemplate(template) },
                                    role = Role.RadioButton,
                                ),
                            trailing = {
                                RadioButton(
                                    selected = draft.template == template,
                                    onClick = null,
                                    enabled = isPro,
                                    colors = RadioButtonDefaults.colors(
                                        selectedColor = brandBlue(),
                                    ),
                                )
                            },
                        )
                    }
                }
            }

            RelaySectionLabel(text = stringResource(R.string.emergency_setup_location_title))
            RelaySettingsGroup {
                item {
                    RelaySwitchRow(
                        icon = Icons.Outlined.LocationOn,
                        title = stringResource(R.string.emergency_setup_location_title),
                        subtitle = stringResource(R.string.emergency_setup_location_desc),
                        checked = draft.includeLocation,
                        enabled = isPro,
                        onCheckedChange = { newValue ->
                            viewModel.setIncludeLocation(newValue)
                            if (newValue && !locationGranted) {
                                localisation.demander()
                            }
                        },
                    )
                }
                if (draft.includeLocation && !locationGranted) {
                    item(containerColor = pageBackground) {
                        RelayWarningCard(
                            icon = Icons.Outlined.LocationOn,
                            title = stringResource(
                                R.string.emergency_location_warning_title,
                            ),
                            body = stringResource(
                                R.string.emergency_location_warning_body,
                            ),
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                } else if (draft.includeLocation && !localisation.exacte) {
                    item(onClick = if (isPro) localisation.demander else null) {
                        RelaySettingRow(
                            icon = Icons.Outlined.LocationOn,
                            title = stringResource(R.string.emergency_location_grant_precise),
                            subtitle = stringResource(R.string.emergency_location_approximate),
                            chevron = true,
                            modifier = Modifier.alpha(if (isPro) 1f else 0.5f),
                        )
                    }
                }
            }

            RelaySectionLabel(text = stringResource(R.string.emergency_setup_contacts_title))
            RelaySettingsGroup {
                item {
                    RelaySettingRow(
                        icon = Icons.Outlined.Contacts,
                        title = if (contactsCount == 0) {
                            stringResource(R.string.emergency_setup_contacts_empty)
                        } else {
                            stringResource(R.string.emergency_setup_contacts_count, contactsCount)
                        },
                    )
                }
                emergencyContacts.forEach { contact ->
                    item {
                        RelaySettingRow(
                            icon = Icons.Outlined.Contacts,
                            title = contact.sanitizedDisplayName() ?: contact.phoneNumber,
                            subtitle = contact.phoneNumber.takeIf {
                                contact.sanitizedDisplayName() != null
                            },
                        )
                    }
                }
                item(onClick = onOpenSafetyCallSetup) {
                    RelaySettingRow(
                        icon = Icons.Outlined.Contacts,
                        title = stringResource(R.string.emergency_setup_contacts_cta),
                        chevron = true,
                    )
                }
            }

            // Bouton de save — bleu de la marque, texte blanc.
            // 24dp above Save, matching the category details screen.
            Spacer(Modifier.height(24.dp))
            RelayPrimaryButton(
                text = stringResource(R.string.action_save),
                onClick = viewModel::save,
                enabled = isPro,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** Dialogue « quitter sans enregistrer » : sauver le brouillon ou le jeter. */
@Composable
private fun UnsavedChangesDialog(
    onSave: () -> Unit,
    onDiscard: () -> Unit,
    onDismiss: () -> Unit,
) {
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.safety_call_setup_unsaved_title),
        content = {
            Text(
                text = stringResource(R.string.emergency_setup_unsaved_body),
                style = RelayText.Preview,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            RelayPillButton(
                text = stringResource(R.string.safety_call_setup_save),
                onClick = onSave,
            )
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.action_discard),
                onClick = onDiscard,
            )
        },
    )
}

/**
 * Lock-screen shortcut + I-am-OK settings, moved here from Security & privacy.
 * Detected-country numbers drive the copy: no hardcoded number in any label.
 * The second-number toggle only exists where the country has a distinct local
 * number (in the US the shortcut already dials the general number, so a second
 * toggle would visibly do nothing).
 */
@Composable
private fun EmergencyShortcutSection(
    viewModel: EmergencyViewModel,
    isPro: Boolean,
    emergencyOn: Boolean,
    shortcutEnabled: Boolean,
    localNumberEnabled: Boolean,
    sendIAmOkSms: Boolean,
) {
    val ctx = LocalContext.current
    val emergencyDials = remember(ctx) { EmergencyNumbers.pour(ctx) }
    val principalDial = EmergencyNumbers.principalDans(emergencyDials)
    val localDial = EmergencyNumbers.raccourciDans(emergencyDials)
    val hasDistinctLocal = localDial.number != principalDial.number
    val notifPermLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { }
    RelaySectionLabel(text = stringResource(R.string.settings_emergency_shortcut_title))
    RelaySettingsGroup {
        item {
            RelaySwitchRow(
                icon = Icons.Outlined.Notifications,
                title = stringResource(R.string.settings_emergency_shortcut_title),
                subtitle = stringResource(
                    R.string.settings_emergency_shortcut_desc,
                    principalDial.number,
                ),
                checked = shortcutEnabled,
                enabled = (isPro || shortcutEnabled) && emergencyOn,
                onCheckedChange = { value ->
                    viewModel.setShortcutEnabled(value)
                    if (value &&
                        android.os.Build.VERSION.SDK_INT >=
                        android.os.Build.VERSION_CODES.TIRAMISU &&
                        androidx.core.content.ContextCompat.checkSelfPermission(
                            ctx,
                            android.Manifest.permission.POST_NOTIFICATIONS,
                        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermLauncher.launch(
                            android.Manifest.permission.POST_NOTIFICATIONS,
                        )
                    }
                },
            )
        }
        if (shortcutEnabled) {
            item {
                BanniereNotificationsCoupees(
                    message = stringResource(
                        R.string.notifications_off_emergency_shortcut,
                    ),
                    canaux = listOf(CANAL_DU_RACCOURCI_D_URGENCE),
                )
            }
            if (hasDistinctLocal) {
                item {
                    RelaySwitchRow(
                        icon = Icons.Outlined.Phone,
                        title = stringResource(
                            R.string.settings_emergency_call_police_title,
                        ),
                        subtitle = stringResource(
                            R.string.settings_emergency_call_police_desc,
                            localDial.number,
                        ),
                        checked = localNumberEnabled,
                        enabled = isPro || localNumberEnabled,
                        onCheckedChange = viewModel::setLocalNumberEnabled,
                    )
                }
            }
        }
        item {
            RelaySwitchRow(
                icon = Icons.Outlined.ChatBubbleOutline,
                title = stringResource(R.string.settings_send_i_am_ok_sms_title),
                subtitle = stringResource(R.string.settings_send_i_am_ok_sms_desc),
                checked = sendIAmOkSms,
                enabled = isPro || !sendIAmOkSms,
                onCheckedChange = viewModel::setSendIAmOkSms,
            )
        }
    }
}
