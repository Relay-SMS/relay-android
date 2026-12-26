/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.about

import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.QuestionAnswer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.components.RelayHint
import com.relay.sms.ui.components.RelaySectionLabel
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.theme.RelayMotion
import com.relay.sms.ui.theme.brandBlue

/**
 * Help screen, reached from Settings ("Help", right above "About").
 *
 * Kristin 2026-12-15 — no longer one massive scroll of expanded
 * recipes: a search pill and topic pills (the home category-pill
 * style) stay fixed at the top, recipes are grouped by topic as
 * collapsed rows, and tapping a row expands its numbered steps
 * inline. Searching matches titles and step text and expands the
 * matches, so the answer is visible without another tap. A
 * "Still need help?" group at the bottom funnels to the online
 * Help Center first, then Support (help-first, no email row).
 *
 * v1.26.1 (audit C4) — `isPanicDecoy` is passed without a default, on
 * purpose: a `false` default would be a permissive fallback, and this
 * screen must never name the vault or the emergency mode in a decoy
 * session. The compiler therefore requires every future entry point to
 * decide explicitly, as on [AboutScreen].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HelpScreen(onBack: () -> Unit, isPanicDecoy: Boolean) {
    val recipes = helpRecipes(isPanicDecoy)
    var query by remember { mutableStateOf("") }
    var topic by remember { mutableStateOf<HelpTopic?>(null) }
    var expandedTitle by remember { mutableStateOf<String?>(null) }
    val trimmed = query.trim()
    val visible = recipes.filter { recipe ->
        val matchesTopic = topic == null || recipe.topic == topic
        val matchesQuery = trimmed.isEmpty() ||
            recipe.title.contains(trimmed, ignoreCase = true) ||
            recipe.steps.any { it.contains(trimmed, ignoreCase = true) }
        matchesTopic && matchesQuery
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.help_title)) },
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
                .padding(padding),
        ) {
            HelpSearchPill(query = query, onQueryChange = { query = it })
            HelpTopicRow(
                selected = topic,
                onSelect = { topic = it },
            )
            // Kristin 2026-12-16 — a tapped topic has no section label
            // above its recipes, so without this gap the first card
            // touched the topic pills.
            if (topic != null || trimmed.isNotEmpty()) Spacer(Modifier.height(16.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 32.dp),
            ) {
                if (visible.isEmpty()) {
                    RelayHint(
                        text = stringResource(R.string.help_no_results, trimmed),
                        modifier = Modifier.padding(top = 16.dp),
                    )
                } else if (topic == null && trimmed.isEmpty()) {
                    // Browsing: one section per topic, in topic order.
                    HelpTopic.entries.forEach { entry ->
                        val inTopic = visible.filter { it.topic == entry }
                        if (inTopic.isNotEmpty()) {
                            RelaySectionLabel(text = stringResource(entry.labelRes))
                            HelpRecipeGroup(
                                recipes = inTopic,
                                expandedTitle = expandedTitle,
                                autoExpand = false,
                                onToggle = { title ->
                                    expandedTitle = if (expandedTitle == title) null else title
                                },
                            )
                        }
                    }
                } else {
                    HelpRecipeGroup(
                        recipes = visible,
                        expandedTitle = expandedTitle,
                        autoExpand = trimmed.isNotEmpty(),
                        onToggle = { title ->
                            expandedTitle = if (expandedTitle == title) null else title
                        },
                    )
                }
                StillNeedHelp()
            }
        }
    }
}

/** The same 48dp search pill as the conversation list / Vault / Scheduled. */
@Composable
private fun HelpSearchPill(query: String, onQueryChange: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    val closeLabel = stringResource(R.string.action_close)
    RelayTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp)
            .height(48.dp),
        placeholder = stringResource(R.string.help_search_hint),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        cornerRadius = 24.dp,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
        leadingIcon = {
            Icon(
                painter = painterResource(R.drawable.ic_search),
                contentDescription = stringResource(R.string.help_search_hint),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable(onClick = { onQueryChange("") })
                        .semantics {
                            contentDescription = closeLabel
                            role = Role.Button
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close_circle_outline),
                        contentDescription = null,
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        },
    )
}

/**
 * Topic navigation: the home category pills (48dp row, grey
 * `surfaceContainerHigh` unselected, brand blue selected, 24dp
 * corners, no outline), horizontally scrollable. Tapping the
 * selected topic again, or All, clears the filter.
 */
@Composable
private fun HelpTopicRow(selected: HelpTopic?, onSelect: (HelpTopic?) -> Unit) {
    LazyRow(
        modifier = Modifier.height(48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "all") {
            HelpTopicPill(
                label = stringResource(R.string.category_all),
                selected = selected == null,
                onClick = { onSelect(null) },
            )
        }
        items(HelpTopic.entries, key = { it.name }) { entry ->
            HelpTopicPill(
                label = stringResource(entry.labelRes),
                selected = selected == entry,
                onClick = { onSelect(if (selected == entry) null else entry) },
            )
        }
    }
}

@Composable
private fun HelpTopicPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(24.dp))
            .background(if (selected) brandBlue() else cs.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Color.White else cs.onSurface,
        )
    }
}

/** One topic's (or one search's) recipes as collapsed, expandable rows. */
@Composable
private fun HelpRecipeGroup(
    recipes: List<HelpRecipe>,
    expandedTitle: String?,
    autoExpand: Boolean,
    onToggle: (String) -> Unit,
) {
    RelaySettingsGroup {
        recipes.forEach { recipe ->
            item {
                HelpRecipeRow(
                    recipe = recipe,
                    expanded = autoExpand || expandedTitle == recipe.title,
                    onToggle = { onToggle(recipe.title) },
                )
            }
        }
    }
}

/**
 * One recipe: title row with a down chevron; expanded, the numbered
 * steps sit under it (number in a 40dp [secondaryContainer] circle,
 * the same badge the Settings rows use for their icons).
 */
@Composable
private fun HelpRecipeRow(recipe: HelpRecipe, expanded: Boolean, onToggle: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .semantics { selected = expanded }
                .padding(16.dp),
        ) {
            Text(
                text = recipe.title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Icon(
                Icons.Outlined.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(24.dp)
                    .rotate(if (expanded) 180f else 0f),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(RelayMotion.defaultSpatial()) +
                androidx.compose.animation.fadeIn(RelayMotion.defaultEffects()),
            exit = shrinkVertically(RelayMotion.defaultSpatial()) +
                androidx.compose.animation.fadeOut(RelayMotion.defaultEffects()),
        ) {
            Column(modifier = Modifier.padding(bottom = 8.dp)) {
                recipe.steps.forEachIndexed { i, step ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                        ) {
                            Text(
                                text = "${i + 1}",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        Text(
                            text = step,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 16.dp),
                        )
                    }
                }
            }
        }
    }
}

/** Help-first funnel at the bottom: Help Center, then Support. No email row. */
@Composable
private fun StillNeedHelp() {
    val context = LocalContext.current
    RelaySectionLabel(text = stringResource(R.string.help_still_title))
    RelaySettingsGroup {
        item(onClick = { openHelpUrl(context, HELP_CENTER_URL) }) {
            RelaySettingRow(
                icon = Icons.Outlined.HelpOutline,
                title = stringResource(R.string.about_help_center),
                subtitle = stringResource(R.string.help_still_center_subtitle),
                chevron = true,
            )
        }
        item(onClick = { openHelpUrl(context, SUPPORT_URL) }) {
            RelaySettingRow(
                icon = Icons.Outlined.QuestionAnswer,
                title = stringResource(R.string.about_support),
                subtitle = stringResource(R.string.help_still_support_subtitle),
                chevron = true,
            )
        }
    }
}

private fun openHelpUrl(context: android.content.Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
}

private const val HELP_CENTER_URL = "https://getrelaysms.com/help"
private const val SUPPORT_URL = "https://getrelaysms.com/support"

/** Help topics, in the order their sections and pills appear. */
private enum class HelpTopic(@StringRes val labelRes: Int) {
    GETTING_STARTED(R.string.help_topic_getting_started),
    MESSAGING(R.string.help_topic_messaging),
    MEDIA(R.string.help_topic_media),
    PRIVACY(R.string.help_topic_privacy),
    ORGANIZE(R.string.help_topic_organize),
    DEVICES_BACKUP(R.string.help_topic_devices_backup),
    PRO_FEATURES(R.string.help_topic_pro_features),
}

// ─────────────────────────────────────────────────────────────────────────────
//  Static data — moved verbatim from AboutScreen (feedback round 5)
// ─────────────────────────────────────────────────────────────────────────────

private data class HelpRecipe(
    val title: String,
    val steps: List<String>,
    val topic: HelpTopic,
    val sensitive: Boolean = false,
)

/**
 * v1.27.13 (audit de coherence) — **meme filtre que les fonctions d'About**,
 * qui manquait ici quand l'aide vivait encore dans [AboutScreen].
 *
 * L'audit C4 de la v1.26.1 avait retire du bloc « Fonctionnalites » les entrees qui nomment le
 * coffre et le mode urgence, parce que cet ecran etait le dernier a decrire en clair ce que tout
 * le reste du mode leurre s'emploie a nier. Le bloc « Aide », vingt lignes plus bas dans le meme
 * fichier, n'avait pas ete traite : en session leurre, il affichait encore une fiche intitulee
 * « Mettre une conversation au coffre » avec son mode d'emploi complet, jusqu'a
 * « Reglages -> Securite pour configurer le coffre ».
 *
 * Une correction qui ne traite qu'une des deux listes d'un meme ecran laisse le defaut entier :
 * ce n'est pas la liste qui trahissait, c'est le sujet.
 */
@Composable
private fun helpRecipes(isPanicDecoy: Boolean): List<HelpRecipe> = listOf(
    HelpRecipe(
        title = stringResource(R.string.about_help_default_title),
        steps = listOf(
            stringResource(R.string.about_help_default_step1),
            stringResource(R.string.about_help_default_step2),
        ),
        topic = HelpTopic.GETTING_STARTED,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_encryption_title),
        steps = listOf(
            stringResource(R.string.about_help_encryption_step1),
            stringResource(R.string.about_help_encryption_step2),
            stringResource(R.string.about_help_encryption_step3),
            stringResource(R.string.about_help_encryption_step4),
        ),
        topic = HelpTopic.PRIVACY,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_stickers_title),
        steps = listOf(
            stringResource(R.string.about_help_stickers_step1),
            stringResource(R.string.about_help_stickers_step2),
            stringResource(R.string.about_help_stickers_step3),
            stringResource(R.string.about_help_stickers_step4),
        ),
        topic = HelpTopic.MEDIA,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_hd_title),
        steps = listOf(
            stringResource(R.string.about_help_hd_step1),
            stringResource(R.string.about_help_hd_step2),
            stringResource(R.string.about_help_hd_step3),
        ),
        topic = HelpTopic.MEDIA,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_edit_delete_title),
        steps = listOf(
            stringResource(R.string.about_help_edit_delete_step1),
            stringResource(R.string.about_help_edit_delete_step2),
            stringResource(R.string.about_help_edit_delete_step3),
        ),
        topic = HelpTopic.MESSAGING,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_presence_title),
        steps = listOf(
            stringResource(R.string.about_help_presence_step1),
            stringResource(R.string.about_help_presence_step2),
            stringResource(R.string.about_help_presence_step3),
        ),
        topic = HelpTopic.MESSAGING,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_linked_title),
        steps = listOf(
            stringResource(R.string.about_help_linked_step1),
            stringResource(R.string.about_help_linked_step2),
            stringResource(R.string.about_help_linked_step3),
        ),
        topic = HelpTopic.DEVICES_BACKUP,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_voice_title),
        steps = listOf(
            stringResource(R.string.about_help_voice_step1),
            stringResource(R.string.about_help_voice_step2),
            stringResource(R.string.about_help_voice_step3),
        ),
        topic = HelpTopic.MESSAGING,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_vault_title),
        steps = listOf(
            stringResource(R.string.about_help_vault_step1),
            stringResource(R.string.about_help_vault_step2),
            stringResource(R.string.about_help_vault_step3),
        ),
        topic = HelpTopic.PRIVACY,
        sensitive = true,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_block_title),
        steps = listOf(
            stringResource(R.string.about_help_block_step1),
            stringResource(R.string.about_help_block_step2),
            stringResource(R.string.about_help_block_step3),
        ),
        topic = HelpTopic.PRIVACY,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_translate_title),
        steps = listOf(
            stringResource(R.string.about_help_translate_step1),
            stringResource(R.string.about_help_translate_step2),
            stringResource(R.string.about_help_translate_step3),
            stringResource(R.string.about_help_translate_step4),
        ),
        topic = HelpTopic.MESSAGING,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_emergency_title),
        steps = listOf(
            stringResource(R.string.about_help_emergency_step1),
            stringResource(R.string.about_help_emergency_step2),
            stringResource(R.string.about_help_emergency_step3),
            stringResource(R.string.about_help_emergency_step4),
        ),
        topic = HelpTopic.PRIVACY,
        sensitive = true,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_update_title),
        steps = listOf(
            stringResource(R.string.about_help_update_step1),
            stringResource(R.string.about_help_update_step2),
            stringResource(R.string.about_help_update_step3),
        ),
        topic = HelpTopic.GETTING_STARTED,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_schedule_title),
        steps = listOf(
            stringResource(R.string.about_help_schedule_step1),
            stringResource(R.string.about_help_schedule_step2),
            stringResource(R.string.about_help_schedule_step3),
            stringResource(R.string.about_help_schedule_step4),
        ),
        topic = HelpTopic.MESSAGING,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_categories_title),
        steps = listOf(
            stringResource(R.string.about_help_categories_step1),
            stringResource(R.string.about_help_categories_step2),
            stringResource(R.string.about_help_categories_step3),
        ),
        topic = HelpTopic.ORGANIZE,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_pin_title),
        steps = listOf(
            stringResource(R.string.about_help_pin_step1),
            stringResource(R.string.about_help_pin_step2),
            stringResource(R.string.about_help_pin_step3),
            stringResource(R.string.about_help_pin_step4),
        ),
        topic = HelpTopic.MESSAGING,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_reactions_title),
        steps = listOf(
            stringResource(R.string.about_help_reactions_step1),
            stringResource(R.string.about_help_reactions_step2),
            stringResource(R.string.about_help_reactions_step3),
            stringResource(R.string.about_help_reactions_step4),
        ),
        topic = HelpTopic.MESSAGING,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_group_title),
        steps = listOf(
            stringResource(R.string.about_help_group_step1),
            stringResource(R.string.about_help_group_step2),
            stringResource(R.string.about_help_group_step3),
            stringResource(R.string.about_help_group_step4),
        ),
        topic = HelpTopic.MESSAGING,
    ),
    // Kristin 2026-12-15 — topics that were missing from in-app help:
    // search, archive/mute, backup, GIFs, Pro/license, carrier trouble.
    HelpRecipe(
        title = stringResource(R.string.about_help_search_title),
        steps = listOf(
            stringResource(R.string.about_help_search_step1),
            stringResource(R.string.about_help_search_step2),
            stringResource(R.string.about_help_search_step3),
        ),
        topic = HelpTopic.ORGANIZE,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_archive_title),
        steps = listOf(
            stringResource(R.string.about_help_archive_step1),
            stringResource(R.string.about_help_archive_step2),
            stringResource(R.string.about_help_archive_step3),
        ),
        topic = HelpTopic.ORGANIZE,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_backup_title),
        steps = listOf(
            stringResource(R.string.about_help_backup_step1),
            stringResource(R.string.about_help_backup_step2),
            stringResource(R.string.about_help_backup_step3),
        ),
        topic = HelpTopic.DEVICES_BACKUP,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_gif_title),
        steps = listOf(
            stringResource(R.string.about_help_gif_step1),
            stringResource(R.string.about_help_gif_step2),
            stringResource(R.string.about_help_gif_step3),
        ),
        topic = HelpTopic.MEDIA,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_pro_title),
        steps = listOf(
            stringResource(R.string.about_help_pro_step1),
            stringResource(R.string.about_help_pro_step2),
            stringResource(R.string.about_help_pro_step3),
            stringResource(R.string.about_help_pro_step4),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
    HelpRecipe(
        title = stringResource(R.string.about_help_carrier_title),
        steps = listOf(
            stringResource(R.string.about_help_carrier_step1),
            stringResource(R.string.about_help_carrier_step2),
            stringResource(R.string.about_help_carrier_step3),
        ),
        topic = HelpTopic.GETTING_STARTED,
    ),
    // Kristin 2026-12-16 — Pro feature recipes live in their own
    // list below so this catalogue stays readable.
) + proHelpRecipes() + listOf(
    // Round 56 — RCS is outside what Relay can receive: no public Android
    // API for third-party apps. Same wording as the README note, split
    // into the recipe's steps. Round 69 — moved to the bottom: it is a
    // platform limitation, not a feature to find.
    HelpRecipe(
        title = stringResource(R.string.about_help_rcs_title),
        steps = listOf(
            stringResource(R.string.about_help_rcs_step1),
            stringResource(R.string.about_help_rcs_step2),
            stringResource(R.string.about_help_rcs_step3),
        ),
        topic = HelpTopic.MESSAGING,
    ),
).filterNot { isPanicDecoy && it.sensitive }

/**
 * One recipe per current Pro feature, in the same order as the mobile
 * Pro screen's Features list. Boundaries are explained positively and
 * exactly as settled: what stays free is named beside what Pro adds,
 * and downgrade keeps user data. Safety/Vault stay sensitive so a
 * panic-decoy session never names them.
 */
@Composable
private fun proHelpRecipes(): List<HelpRecipe> = listOf(
    // Kristin 2026-12-16 — one recipe per current Pro feature, in the
    // same order as the mobile Pro screen's Features list. Boundaries
    // are explained positively and exactly as settled: what stays free
    // is named beside what Pro adds, and downgrade keeps user data.
    HelpRecipe(
        title = stringResource(R.string.help_pro_linked_title),
        steps = listOf(
            stringResource(R.string.help_pro_linked_step1),
            stringResource(R.string.help_pro_linked_step2),
            stringResource(R.string.help_pro_linked_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_categories_title),
        steps = listOf(
            stringResource(R.string.help_pro_categories_step1),
            stringResource(R.string.help_pro_categories_step2),
            stringResource(R.string.help_pro_categories_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_filters_title),
        steps = listOf(
            stringResource(R.string.help_pro_filters_step1),
            stringResource(R.string.help_pro_filters_step2),
            stringResource(R.string.help_pro_filters_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_pdf_title),
        steps = listOf(
            stringResource(R.string.help_pro_pdf_step1),
            stringResource(R.string.help_pro_pdf_step2),
            stringResource(R.string.help_pro_pdf_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_safety_title),
        steps = listOf(
            stringResource(R.string.help_pro_safety_step1),
            stringResource(R.string.help_pro_safety_step2),
            stringResource(R.string.help_pro_safety_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
        sensitive = true,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_vault_title),
        steps = listOf(
            stringResource(R.string.help_pro_vault_step1),
            stringResource(R.string.help_pro_vault_step2),
            stringResource(R.string.help_pro_vault_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
        sensitive = true,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_notes_title),
        steps = listOf(
            stringResource(R.string.help_pro_notes_step1),
            stringResource(R.string.help_pro_notes_step2),
            stringResource(R.string.help_pro_notes_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_stickers_title),
        steps = listOf(
            stringResource(R.string.help_pro_stickers_step1),
            stringResource(R.string.help_pro_stickers_step2),
            stringResource(R.string.help_pro_stickers_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_uploads_title),
        steps = listOf(
            stringResource(R.string.help_pro_uploads_step1),
            stringResource(R.string.help_pro_uploads_step2),
            stringResource(R.string.help_pro_uploads_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
    HelpRecipe(
        title = stringResource(R.string.help_pro_recurring_title),
        steps = listOf(
            stringResource(R.string.help_pro_recurring_step1),
            stringResource(R.string.help_pro_recurring_step2),
            stringResource(R.string.help_pro_recurring_step3),
        ),
        topic = HelpTopic.PRO_FEATURES,
    ),
)
