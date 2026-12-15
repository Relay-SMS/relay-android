/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.announcements

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.announcements.RelayAnnouncementsSummary
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.RelaySettingsGroup
import com.relay.sms.ui.components.RelaySwitchRow
import com.relay.sms.ui.screens.about.HELP_URL
import com.relay.sms.ui.screens.details.DetailsPanelShell
import com.relay.sms.ui.screens.details.muteIconFor
import com.relay.sms.ui.theme.RelayText

/**
 * Relay Official's details panel: the conversation details panel's
 * shell and grouped-row treatment, with NO media tabs (there is no
 * media) and no members/encryption/schedule/export rows. The
 * avatar block names it ("Relay Official" over "News and
 * Announcements"), then one settings group: Help Center (the same
 * help-first destination as About's Help Center row — no
 * support-email row), the Mute switch (the normal details mute
 * row), Block/Unblock, and Delete.
 */
@Composable
internal fun RelayOfficialDetailsPanel(
    summary: RelayAnnouncementsSummary?,
    onSetMuted: (Boolean) -> Unit,
    onSetBlocked: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    DetailsPanelShell(onDismiss = onDismiss) { onClose ->
        RelayOfficialDetailsContent(
            summary = summary,
            onSetMuted = onSetMuted,
            onSetBlocked = onSetBlocked,
            onDelete = onDelete,
            onClose = onClose,
        )
    }
}

@Composable
private fun RelayOfficialDetailsContent(
    summary: RelayAnnouncementsSummary?,
    onSetMuted: (Boolean) -> Unit,
    onSetBlocked: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onClose: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val isWide = LocalConfiguration.current.screenWidthDp >= TABLET_MIN_WIDTH_DP
    val muted = summary?.muted == true
    val blocked = summary?.blocked == true
    // Background outside the bar paddings, like the conversation
    // panel: the surface extends full-height behind the bars.
    Column(
        modifier = Modifier
            .background(cs.surface)
            .statusBarsPadding()
            .navigationBarsPadding()
            .then(
                if (isWide) Modifier.width(PANEL_WIDTH_DP.dp) else Modifier.fillMaxWidth(),
            )
            .fillMaxHeight(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .padding(start = 4.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onClose)
                    .semantics { role = Role.Button },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    tint = cs.onSurface,
                    modifier = Modifier.size(24.dp),
                )
            }
            Text(
                text = stringResource(R.string.details_panel_title),
                style = RelayText.ThreadTitle,
                color = cs.onSurface,
            )
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            item(key = "avatar") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 24.dp, bottom = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    RelayAnnouncementAvatar(size = 96.dp)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.announcements_name),
                        style = RelayText.ThreadTitle,
                        color = cs.onSurface,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 32.dp),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.announcements_subtitle),
                        style = RelayText.Preview,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 32.dp),
                    )
                }
            }
            item(key = "actions") {
                Column(modifier = Modifier.padding(top = 16.dp)) {
                    RelaySettingsGroup {
                        item(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse(HELP_URL),
                                        ),
                                    )
                                }
                            },
                        ) {
                            RelaySettingRow(
                                icon = Icons.Outlined.HelpOutline,
                                title = stringResource(R.string.about_help_center),
                                subtitle = HELP_URL,
                                chevron = true,
                            )
                        }
                        item {
                            RelaySwitchRow(
                                icon = muteIconFor(muted),
                                title = stringResource(R.string.action_mute),
                                checked = muted,
                                onCheckedChange = { onSetMuted(it) },
                            )
                        }
                        item(onClick = { onSetBlocked(!blocked) }) {
                            RelaySettingRow(
                                iconPainter = painterResource(R.drawable.ic_block),
                                title = stringResource(
                                    if (blocked) {
                                        R.string.action_unblock
                                    } else {
                                        R.string.action_block
                                    },
                                ),
                            )
                        }
                        item(onClick = onDelete) {
                            RelaySettingRow(
                                iconPainter = painterResource(R.drawable.ic_trash),
                                title = stringResource(R.string.action_delete),
                            )
                        }
                    }
                }
            }
            item(key = "bottom-spacing") {
                Spacer(Modifier.height(32.dp))
            }
        }
    }
}

// The conversation details panel's geometry (its own constants are
// private to that file): side panel from the tablet width up.
private const val TABLET_MIN_WIDTH_DP = 600
private const val PANEL_WIDTH_DP = 315
