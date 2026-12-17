/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.data.stickers.SignalPackMessage
import com.relay.sms.data.stickers.TelegramPackMessage
import com.relay.sms.domain.model.Message
import com.relay.sms.ui.components.BubbleMenu
import com.relay.sms.ui.components.BubbleMenuToggles
import com.relay.sms.ui.components.BubbleReactionOverlay
import com.relay.sms.ui.components.BubbleTimestamp
import com.relay.sms.ui.components.GroupMessageAvatar
import com.relay.sms.ui.components.QuickReactionConfig
import com.relay.sms.ui.components.groupMessageRowStartPadding
import com.relay.sms.ui.components.jumpHighlightRing
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.bubbleIncomingColor
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolveBubbleColors
import kotlinx.coroutines.launch

/**
 * A Signal-origin pack sent Relay-to-Relay: the shared
 * link-pack card ([LinkStickerPackBubble]) installing from
 * Signal's CDN.
 */
@Suppress("LongParameterList")
@Composable
fun SignalStickerPackBubble(
    message: Message,
    pack: SignalPackMessage,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    customBubbleColorArgb: Int?,
    showTimestamp: Boolean,
    showStatus: Boolean,
    repliedToPreview: com.relay.sms.ui.components.ReplyQuotePreview?,
    onQuoteClick: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    viewModel: StickerPackViewModel = hiltViewModel(),
) {
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    LinkStickerPackBubble(
        message = message,
        title = pack.title,
        installKey = pack.link.packId,
        installedInStore = packs.any { it.id == pack.link.packId },
        onInstall = { viewModel.installReceivedSignalLink(pack.link) },
        senderLabel = senderLabel,
        senderAvatar = senderAvatar,
        isIncomingGroup = isIncomingGroup,
        customBubbleColorArgb = customBubbleColorArgb,
        showTimestamp = showTimestamp,
        showStatus = showStatus,
        repliedToPreview = repliedToPreview,
        onQuoteClick = onQuoteClick,
        onDelete = onDelete,
        onReply = onReply,
        onReact = onReact,
        quickReactions = quickReactions,
        onForward = onForward,
        toggles = toggles,
    )
}

/**
 * A Telegram-origin pack sent Relay-to-Relay: the same
 * shared link-pack card, installing through Relay's sticker
 * proxy. The t.me link stays internal; a failed download
 * shows the card's honest failure, never a chunk request.
 */
@Suppress("LongParameterList")
@Composable
fun TelegramStickerPackBubble(
    message: Message,
    pack: TelegramPackMessage,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    customBubbleColorArgb: Int?,
    showTimestamp: Boolean,
    showStatus: Boolean,
    repliedToPreview: com.relay.sms.ui.components.ReplyQuotePreview?,
    onQuoteClick: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    viewModel: StickerPackViewModel = hiltViewModel(),
) {
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    LinkStickerPackBubble(
        message = message,
        title = pack.title,
        installKey = pack.link.setName,
        installedInStore = packs.any { it.telegramSetName == pack.link.setName },
        onInstall = { viewModel.installReceivedTelegramLink(pack.link) },
        senderLabel = senderLabel,
        senderAvatar = senderAvatar,
        isIncomingGroup = isIncomingGroup,
        customBubbleColorArgb = customBubbleColorArgb,
        showTimestamp = showTimestamp,
        showStatus = showStatus,
        repliedToPreview = repliedToPreview,
        onQuoteClick = onQuoteClick,
        onDelete = onDelete,
        onReply = onReply,
        onReact = onReact,
        quickReactions = quickReactions,
        onForward = onForward,
        toggles = toggles,
    )
}

/**
 * A link-origin pack (Signal / Telegram) sent Relay-to-Relay:
 * the same card shape as a custom pack transfer — pack name
 * (generic title for a link-only message) plus, on the
 * receiving side, an "Add Stickers" button that installs
 * inside Relay. The install link stays internal to the
 * caller; it is never rendered, linkified or handed to
 * another app. Tapping the received card installs too;
 * long-press keeps the usual bubble menu.
 */
@Suppress("LongParameterList")
@Composable
private fun LinkStickerPackBubble(
    message: Message,
    title: String?,
    installKey: String,
    installedInStore: Boolean,
    onInstall: suspend () -> Boolean,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    customBubbleColorArgb: Int?,
    showTimestamp: Boolean,
    showStatus: Boolean,
    repliedToPreview: com.relay.sms.ui.components.ReplyQuotePreview?,
    onQuoteClick: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
) {
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    val isOut = message.isOutgoing
    val bubbleColors = resolveBubbleColors(
        isOutgoing = isOut,
        encrypted = message.encrypted,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    val textColor = if (isOut) bubbleColors.text else cs.onSurface
    val shape = RoundedCornerShape(24.dp)
    var installing by remember(message.id, installKey) { mutableStateOf(false) }
    var failed by remember(message.id, installKey) { mutableStateOf(false) }
    var installedHere by remember(message.id, installKey) { mutableStateOf(false) }
    val installed = installedHere || installedInStore
    val canInstall = message.isIncoming && !installed && !installing
    var menuExpanded by remember { mutableStateOf(false) }

    fun install() {
        if (!canInstall) return
        installing = true
        failed = false
        scope.launch {
            val ok = onInstall()
            installing = false
            if (ok) installedHere = true else failed = true
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            ),
        horizontalArrangement = if (isOut) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
            modifier = Modifier.then(jumpHighlightRing(shape)),
        ) {
            if (!senderLabel.isNullOrBlank()) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(
                        start = if (isOut) 0.dp else 4.dp,
                        end = if (isOut) 4.dp else 0.dp,
                        bottom = 2.dp,
                    ),
                )
            }
            BubbleReactionOverlay(
                reactionEmoji = message.reactionEmoji,
                isOutgoing = isOut,
                bubbleColor = bubbleColors.background,
                onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                senderAvatar = senderAvatar,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(min = 200.dp, max = 280.dp)
                        .clip(shape)
                        .background(bubbleColors.background)
                        .combinedClickable(
                            onClick = {
                                if (canInstall) install() else menuExpanded = true
                            },
                            onLongClick = { menuExpanded = true },
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    if (repliedToPreview != null) {
                        com.relay.sms.ui.components.ReplyQuoteCard(
                            preview = repliedToPreview,
                            bubbleColor = bubbleColors.background,
                            textColor = textColor,
                            modifier = Modifier.padding(bottom = 8.dp),
                            onClick = onQuoteClick,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_sticker),
                            contentDescription = stringResource(
                                R.string.sticker_pack_bubble_title,
                            ),
                            tint = textColor,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(Modifier.size(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = title?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.sticker_pack_bubble_title),
                                style = MaterialTheme.typography.bodyMedium,
                                color = textColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!title.isNullOrBlank()) {
                                Text(
                                    text = stringResource(
                                        R.string.sticker_pack_bubble_title,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = textColor.copy(alpha = 0.7f),
                                )
                            }
                        }
                    }
                    if (message.isIncoming) {
                        AddStickersPill(
                            label = stringResource(
                                when {
                                    installed -> R.string.sticker_pack_installed
                                    installing -> R.string.sticker_pack_installing
                                    else -> R.string.sticker_pack_add_stickers
                                },
                            ),
                            contentColor = textColor,
                            enabled = canInstall,
                            onClick = { install() },
                            installing = installing,
                        )
                        if (failed) {
                            Text(
                                text = stringResource(R.string.sticker_pack_offer_failed),
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.7f),
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                    BubbleTimestamp(
                        message = message,
                        showTimestamp = showTimestamp,
                        showStatus = showStatus,
                        textColor = textColor,
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(top = 4.dp),
                    )
                }
            }
            BubbleMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                onCopy = null,
                onForward = onForward,
                onReply = onReply,
                onReact = onReact,
                quickReactions = quickReactions,
                currentReaction = message.reactionEmoji.takeIf { message.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
        }
    }
}

/** The "Add Stickers" pill: the smart-action capsule with the sticker icon. */
@Composable
internal fun AddStickersPill(
    label: String,
    contentColor: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    installing: Boolean = false,
) {
    val pillColor = if (enabled) contentColor else contentColor.copy(alpha = 0.55f)
    Row(
        modifier = Modifier
            .padding(top = 8.dp)
            .clip(CircleShape)
            .border(1.dp, pillColor, CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 15.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (installing) {
            // Thin spinner beside the Installing… words —
            // the default stroke reads fat at this size
            // (Kristin 2026-12-16).
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                color = pillColor,
                strokeWidth = 1.5.dp,
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_sticker),
                contentDescription = null,
                tint = pillColor,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = pillColor,
            maxLines = 1,
        )
    }
}
