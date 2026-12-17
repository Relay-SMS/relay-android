/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.announcements

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import com.relay.sms.ui.components.GlassBarBackground
import com.relay.sms.ui.components.GlassBarEdge
import com.relay.sms.ui.components.SmartActionPill
import com.relay.sms.ui.screens.about.HELP_URL
import com.relay.sms.ui.theme.ConversationBackground
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.LocalGlassBarsEnabled
import com.relay.sms.ui.theme.LocalMessageTextFactor
import com.relay.sms.ui.theme.RelayText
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

    val dark = isDarkSurface(MaterialTheme.colorScheme.surface)
    val ground = if (dark) OfficialDarkBackground else OfficialLightBackground
    val glassEnabled = LocalGlassBarsEnabled.current
    val density = LocalDensity.current
    var headerHeightPx by remember { mutableStateOf(0) }
    val listState = rememberLazyListState()
    LaunchedEffect(announcements.size) {
        if (announcements.isNotEmpty()) {
            // The intro card is item 0, so the newest
            // announcement sits at index == announcements.size.
            listState.scrollToItem(announcements.size)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ground),
    ) {
        RelayOfficialPattern(dark = dark)
        if (glassEnabled) {
            // Same floating treatment as a normal thread: the
            // list runs full-screen under the transparent header
            // and footer, and GlassBarBackground feathers the
            // pattern/cards out at both edges. Content padding
            // keeps the first/last card clear at rest; scrolling
            // carries them under the subtle gradients.
            val headerHeight = with(density) { headerHeightPx.toDp() }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    top = headerHeight,
                    bottom = 56.dp,
                ),
            ) {
                item(key = "official-intro") {
                    RelayOfficialIntroCard()
                }
                items(announcements, key = { it.id }) { announcement ->
                    AnnouncementBubble(announcement)
                }
                item(key = "bottom-space") {
                    Spacer(Modifier.height(28.dp))
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .onSizeChanged { headerHeightPx = it.height },
            ) {
                GlassBarBackground(
                    background = ConversationBackground(colorArgb = ground.toArgb()),
                    edge = GlassBarEdge.TOP,
                    modifier = Modifier.matchParentSize(),
                )
                Box(modifier = Modifier.statusBarsPadding()) {
                    RelayAnnouncementsHeader(
                        onBack = onBack,
                        onOpenDetails = { detailsOpen = true },
                    )
                }
            }
            // No composer here, but the footer gets the same
            // super-subtle bottom feather as a thread: cards
            // dissolve into the pattern instead of cutting off
            // at the navigation bar.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                GlassBarBackground(
                    background = ConversationBackground(colorArgb = ground.toArgb()),
                    edge = GlassBarEdge.BOTTOM,
                    modifier = Modifier.matchParentSize(),
                )
            }
        } else {
            // Glass bars off: keep the previous solid cut-off —
            // header above the list, list clipped at both edges.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                RelayAnnouncementsHeader(
                    onBack = onBack,
                    onOpenDetails = { detailsOpen = true },
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    item(key = "official-intro") {
                        RelayOfficialIntroCard()
                    }
                    items(announcements, key = { it.id }) { announcement ->
                        AnnouncementBubble(announcement)
                    }
                    item(key = "bottom-space") {
                        Spacer(Modifier.height(28.dp))
                    }
                }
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
            RelayAnnouncementAvatar(size = 34.dp)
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
 * Kristin's exact Relay Official mockup (2026-12-15): the intro
 * card and announcement card sit centered and narrow over the
 * tiled Relay-mark pattern, the avatar overlapping the intro
 * card's top edge, a dark "News and Announcements" pill, and a
 * Help center pill inside the welcome card. Dark mode is her
 * spec exactly: #3D3D3D background, pattern at 9% opacity tiled
 * at 13% of its 1600px source (208dp), #282828 cards. Light mode
 * mirrors it with a pale ground, white cards and the pattern in
 * dark ink at the same opacity.
 */
private val OfficialDarkBackground = Color(0xFF3D3D3D)
private val OfficialLightBackground = Color(0xFFECECEC)
private val OfficialDarkCard = Color(0xFF282828)
private val OfficialDarkPill = Color(0xFF1B1B1B)

private fun isDarkSurface(surface: Color): Boolean =
    0.2126f * surface.red + 0.7152f * surface.green + 0.0722f * surface.blue < 0.5f

@Composable
private fun officialCardColor(): Color =
    if (isDarkSurface(MaterialTheme.colorScheme.surface)) {
        OfficialDarkCard
    } else {
        Color.White
    }

@Composable
private fun RelayOfficialIntroCard() {
    val cs = MaterialTheme.colorScheme
    val dark = isDarkSurface(cs.surface)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .padding(top = 26.dp)
                // Same width as every announcement bubble below
                // (Kristin 2026-12-16): all Official bubbles
                // share one width.
                .fillMaxWidth(0.745f)
                .widthIn(max = 540.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(officialCardColor())
                // Side/bottom padding is the incoming bubble's
                // exact 16dp/12dp; only the top keeps extra
                // clearance for the overlapping avatar.
                .padding(horizontal = 16.dp)
                .padding(top = 38.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.announcements_name),
                style = RelayText.ThreadTitle.copy(fontSize = 19.sp, lineHeight = 23.sp),
                color = cs.onSurface,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(9.dp))
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (dark) OfficialDarkPill else cs.surfaceVariant)
                    .padding(horizontal = 14.dp, vertical = 5.dp),
            ) {
                Text(
                    text = stringResource(R.string.announcements_subtitle),
                    style = RelayText.Timestamp.copy(
                        fontSize = 13.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = cs.primary,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(15.dp))
            Text(
                text = stringResource(R.string.announcements_read_only),
                style = RelayText.Preview.copy(lineHeight = 21.sp),
                color = cs.onSurface,
                textAlign = TextAlign.Center,
            )
        }
        RelayAnnouncementAvatar(size = 52.dp, markScale = 1.35f)
    }
}

@Composable
private fun AnnouncementBubble(announcement: RelayAnnouncement) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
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
    // The welcome entry renders Kristin's mockup copy with the
    // Help center pill; older seeded copies of that entry still
    // carry the pre-mockup wording (with the support email), so
    // the display text is normalised here rather than reseeded.
    val isWelcome = announcement.id == "relay-1.0.0"
    val body = if (isWelcome) WELCOME_BODY else announcement.body
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.745f)
                .widthIn(max = 540.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(officialCardColor())
                // The incoming text bubble's exact padding
                // (MessageBubble: 16dp horizontal, 12dp vertical).
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                text = announcement.title,
                style = RelayText.MessageBody
                    .copy(fontWeight = FontWeight.SemiBold, lineHeight = 22.sp)
                    .scaledBy(textFactor),
                color = cs.onSurface,
            )
            Spacer(Modifier.height(9.dp))
            Text(
                text = body,
                style = RelayText.MessageBody.copy(lineHeight = 23.sp).scaledBy(textFactor),
                color = cs.onSurface,
            )
            if (isWelcome) {
                // Exactly a smart-action pill, sitting where one
                // sits in a normal bubble: under the text, left
                // aligned, 12dp below the body.
                SmartActionPill(
                    icon = Icons.AutoMirrored.Outlined.HelpOutline,
                    labelRes = R.string.about_help_center,
                    contentColor = cs.onSurface,
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(HELP_URL)),
                            )
                        }
                    },
                    modifier = Modifier
                        .padding(top = 12.dp)
                        .align(Alignment.Start),
                )
            }
            // A line below the pill, bottom-right, in the exact
            // normal bubble-timestamp treatment: BubbleMeta at
            // full body colour inside FixedTypeSize, 12dp above.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                contentAlignment = Alignment.CenterEnd,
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

private const val WELCOME_BODY =
    "This is the official Relay chat, where major Relay news and " +
        "announcements will appear — a major new feature, an " +
        "important improvement, or a significant announcement. " +
        "Never routine fixes, and never advertising.\n\n" +
        "Announcements are built into the app itself, so nothing " +
        "is downloaded and nothing about you is sent. You can't " +
        "reply here, but you can mute, categorise, block or " +
        "delete this conversation like any other. For help, " +
        "visit our:"

/**
 * The supplied relay-news-back-pattern artwork, drawn as vector
 * shapes so it ships in code (no binary asset): 24 Relay-mark
 * motifs per 1600px tile at their exact positions, sizes and
 * source alphas, tiled at 13% (208dp) and 9% opacity over the
 * ground colour, per Kristin's Figma spec.
 */
private data class PatternMotif(val x: Float, val y: Float, val size: Float, val alpha: Float)

private val PatternMotifs = listOf(
    PatternMotif(1201f, 63f, 180f, 157f),
    PatternMotif(572f, 122f, 278f, 207f),
    PatternMotif(226f, 126f, 75f, 82f),
    PatternMotif(95f, 148f, 75f, 82f),
    PatternMotif(269f, 322f, 75f, 82f),
    PatternMotif(416f, 371f, 75f, 82f),
    PatternMotif(936f, 398f, 278f, 207f),
    PatternMotif(138f, 423f, 75f, 82f),
    PatternMotif(1345f, 432f, 75f, 82f),
    PatternMotif(308f, 517f, 278f, 207f),
    PatternMotif(705f, 549f, 120f, 120f),
    PatternMotif(120f, 721f, 120f, 120f),
    PatternMotif(904f, 844f, 75f, 82f),
    PatternMotif(1079f, 858f, 120f, 120f),
    PatternMotif(656f, 883f, 180f, 157f),
    PatternMotif(398f, 904f, 120f, 120f),
    PatternMotif(205f, 928f, 75f, 82f),
    PatternMotif(1398f, 1101f, 120f, 120f),
    PatternMotif(81f, 1139f, 75f, 82f),
    PatternMotif(1107f, 1179f, 180f, 157f),
    PatternMotif(674f, 1251f, 180f, 157f),
    PatternMotif(69f, 1276f, 278f, 207f),
    PatternMotif(1387f, 1436f, 120f, 120f),
    PatternMotif(1040f, 1469f, 75f, 82f),
)

@Composable
private fun RelayOfficialPattern(dark: Boolean) {
    val ink = if (dark) Color.White else Color.Black
    Canvas(modifier = Modifier.fillMaxSize()) {
        val tile = 208.dp.toPx()
        val scale = tile / 1600f
        var tileY = 0f
        while (tileY < size.height) {
            var tileX = 0f
            while (tileX < size.width) {
                for (motif in PatternMotifs) {
                    drawPatternMotif(
                        origin = Offset(tileX + motif.x * scale, tileY + motif.y * scale),
                        motifSize = motif.size * scale,
                        color = ink.copy(alpha = motif.alpha / 255f * 0.09f),
                    )
                }
                tileX += tile
            }
            tileY += tile
        }
    }
}

/** One Relay-mark motif: outer ring (even-odd hole) + inner disc. */
private fun DrawScope.drawPatternMotif(origin: Offset, motifSize: Float, color: Color) {
    val inset = motifSize * 0.145f
    val innerSize = motifSize - inset * 2f
    val ring = Path().apply {
        fillType = PathFillType.EvenOdd
        addRelayMark(origin, motifSize)
        addRelayMark(Offset(origin.x + inset, origin.y + inset), innerSize)
    }
    drawPath(ring, color)
    val innerInset = motifSize * 0.185f
    val disc = Path().apply {
        addRelayMark(
            Offset(origin.x + innerInset, origin.y + innerInset),
            motifSize - innerInset * 2f,
        )
    }
    drawPath(disc, color)
}

/**
 * The Relay mark silhouette: a disc whose bottom-left corner is
 * squared off with a small radius — straight left and bottom
 * edges meeting at that corner, arcs everywhere else.
 */
private fun Path.addRelayMark(origin: Offset, markSize: Float) {
    val x = origin.x
    val y = origin.y
    val r = markSize / 2f
    val corner = markSize * 0.09f
    moveTo(x, y + r)
    // Top-left arc into the top edge.
    cubicTo(x, y + r * 0.45f, x + r * 0.45f, y, x + r, y)
    // Top-right arc into the right edge.
    cubicTo(x + markSize - r * 0.45f, y, x + markSize, y + r * 0.45f, x + markSize, y + r)
    // Bottom-right arc into the bottom edge.
    cubicTo(
        x + markSize,
        y + markSize - r * 0.45f,
        x + markSize - r * 0.45f,
        y + markSize,
        x + r,
        y + markSize,
    )
    lineTo(x + corner, y + markSize)
    // Squared bottom-left corner.
    quadraticTo(x, y + markSize, x, y + markSize - corner)
    close()
}
