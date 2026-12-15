/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.announcements

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.announcements.RelayAnnouncement
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.LocalMessageTextFactor
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.bubbleIncomingColor
import com.relay.sms.ui.theme.scaledBy
import com.relay.sms.ui.util.daySeparatorLabel
import com.relay.sms.ui.util.rememberChatFormatters

/**
 * Relay Official: the built-in announcements as incoming bubbles,
 * view-only — there is NO composer, because there is nobody to
 * reply to. The header names it ("Relay Official" over "News and
 * Announcements"); tapping the header (or the ⋮) opens the details
 * panel (support email, Mute, Block/Unblock, Delete — no media
 * tabs, there is no media). This is a system conversation, not an
 * SMS thread: no call button, no encryption state, no presence.
 */
@Composable
fun RelayAnnouncementsScreen(
    onBack: () -> Unit,
    viewModel: RelayAnnouncementsViewModel = hiltViewModel(),
) {
    val announcements by viewModel.announcements.collectAsStateWithLifecycle()
    val summary by viewModel.summary.collectAsStateWithLifecycle()
    var detailsOpen by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.markAllRead() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        RelayAnnouncementsHeader(
            onBack = onBack,
            onOpenDetails = { detailsOpen = true },
        )
        val listState = rememberLazyListState()
        LaunchedEffect(announcements.size) {
            if (announcements.isNotEmpty()) {
                // The intro card is item 0, so the newest
                // announcement sits at index == announcements.size.
                listState.scrollToItem(announcements.size)
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        ) {
            item(key = "official-intro") {
                RelayOfficialIntroCard()
            }
            items(announcements, key = { it.id }) { announcement ->
                AnnouncementBubble(announcement)
            }
            item(key = "bottom-space") {
                Spacer(Modifier.height(20.dp))
            }
        }
    }

    if (detailsOpen) {
        RelayOfficialDetailsPanel(
            summary = summary,
            onSetMuted = viewModel::setMuted,
            onSetBlocked = viewModel::setBlocked,
            onDelete = {
                detailsOpen = false
                pendingDelete = true
            },
            onDismiss = { detailsOpen = false },
        )
    }

    if (pendingDelete) {
        RelayAnnouncementDeleteDialog(
            onDismiss = { pendingDelete = false },
            onConfirm = {
                pendingDelete = false
                viewModel.deleteConversation()
                onBack()
            },
        )
    }
}

@Composable
private fun RelayAnnouncementsHeader(
    onBack: () -> Unit,
    onOpenDetails: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_back),
                contentDescription = stringResource(R.string.action_back),
                tint = cs.onSurface,
            )
        }
        // The avatar + name/subtitle open details, like tapping a
        // normal thread's header identity.
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onOpenDetails)
                .semantics { role = Role.Button }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RelayAnnouncementAvatar(size = 36.dp)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.announcements_name),
                    style = RelayText.ThreadTitle,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.announcements_subtitle),
                    style = RelayText.Preview,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .clickable(onClick = onOpenDetails)
                .semantics { role = Role.Button },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_more_vert_tall),
                contentDescription = stringResource(R.string.action_more),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
    }
}

/**
 * The centered intro card at the top of the thread (Kristin
 * 2026-12-14, from her reference screenshot): avatar, name, the
 * "News and Announcements" pill, and what this conversation is —
 * the read-only note lives here now instead of under the last
 * announcement, so it is the first thing read, not the last.
 * Kristin 2026-12-15: the first cut was huge — avatar, name and
 * body text all step down a size from that version.
 */
@Composable
private fun RelayOfficialIntroCard() {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp, start = 24.dp, end = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(bubbleIncomingColor(cs))
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            RelayAnnouncementAvatar(size = 56.dp)
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.announcements_name),
                style = RelayText.ThreadTitle.copy(fontSize = 20.sp, lineHeight = 24.sp),
                color = cs.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(cs.surface)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    text = stringResource(R.string.announcements_subtitle),
                    style = RelayText.Timestamp.copy(fontWeight = FontWeight.SemiBold),
                    color = cs.primary,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.announcements_read_only),
                style = RelayText.Preview,
                color = cs.onSurface,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun AnnouncementBubble(announcement: RelayAnnouncement) {
    val cs = MaterialTheme.colorScheme
    val formatters = rememberChatFormatters()
    val textFactor = LocalMessageTextFactor.current
    val todayLabel = stringResource(R.string.date_today)
    val yesterdayLabel = stringResource(R.string.date_yesterday)
    val dateLabel = remember(announcement.publishedAt, todayLabel, yesterdayLabel) {
        formatters.daySeparatorLabel(
            announcement.publishedAt,
            todayLabel = todayLabel,
            yesterdayLabel = yesterdayLabel,
        )
    }
    // The BUBBLE is centered like the intro card (Kristin
    // 2026-12-14), but inside it reads exactly like a real text
    // bubble (Kristin 2026-12-15): title and body left-aligned,
    // not centered, with wider left/right padding (24dp, matching
    // her reference) than a normal bubble's 16dp. Corners stay
    // MessageBubble's solo incoming shape: 24dp, 6dp tail at the
    // bottom-start. The date sits bottom-right inside the bubble
    // in the real bubble timestamp style — BubbleMeta at full
    // text colour inside FixedTypeSize, exactly as
    // BubbleTimestamp renders an incoming message's time — not
    // the larger, greyer Timestamp style this first shipped with.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .clip(
                    RoundedCornerShape(
                        topStart = 24.dp,
                        topEnd = 24.dp,
                        bottomEnd = 24.dp,
                        bottomStart = 6.dp,
                    ),
                )
                .background(bubbleIncomingColor(cs))
                .padding(horizontal = 24.dp, vertical = 12.dp),
        ) {
            Column {
                Text(
                    text = announcement.title,
                    style = RelayText.MessageBody
                        .copy(fontWeight = FontWeight.SemiBold)
                        .scaledBy(textFactor),
                    color = cs.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = announcement.body,
                    style = RelayText.MessageBody.scaledBy(textFactor),
                    color = cs.onSurface,
                )
                Row(
                    modifier = Modifier
                        .padding(top = 12.dp)
                        .align(Alignment.End),
                ) {
                    FixedTypeSize {
                        Text(
                            text = dateLabel,
                            style = RelayText.BubbleMeta,
                            color = cs.onSurface,
                        )
                    }
                }
            }
        }
    }
}
