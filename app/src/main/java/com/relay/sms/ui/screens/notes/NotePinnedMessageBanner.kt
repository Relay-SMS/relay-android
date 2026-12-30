/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.model.Note
import com.relay.sms.domain.model.NoteMessage
import com.relay.sms.ui.screens.thread.pinnedPreviewText
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.RelayMotion
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolvePinnedBannerColors
import com.relay.sms.ui.util.ChatFormatters
import java.util.Date

/**
 * Round 63 — the note thread's pinned-entry banner, modeled on the
 * thread's `PinnedMessageBanner` (same measurements: solid brand-blue
 * card, 16dp radius, 12dp side margins, 4dp under the header; sender
 * on the first line and an X at the top-right, then the entry text
 * one line truncated and the "Pinned · date at time" line sharing
 * the second line, bottom-aligned). Tapping the card jumps to the
 * entry; the X removes the pin.
 *
 * Notes differ from threads in one way only: every entry is the
 * user's own, so the sender always reads "You" — no group or
 * contact name resolution. The entry itself does NOT move to the
 * top; the banner is the sticky part.
 */
@Composable
fun NotePinnedMessageBanner(
    message: NoteMessage,
    pinnedAt: Long,
    /** The note's custom bubble colour: wins over the blue, like the entries. */
    customBubbleColorArgb: Int? = null,
    formatters: ChatFormatters,
    onJump: () -> Unit,
    onUnpin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Notes are encrypted, so the banner is the current blue
    // (app-wide dynamic colour included) unless the note has a
    // custom colour — the thread banner's rule.
    val bannerColors = resolvePinnedBannerColors(
        encrypted = true,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
    )
    val bannerContent = bannerColors.text
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(bannerColors.background)
            .clickable(onClick = onJump)
            .semantics { role = Role.Button }
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.chat_you),
                    style = RelayText.MessageBody.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = bannerContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onUnpin)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close_circle_outline),
                        contentDescription = stringResource(R.string.action_unpin),
                        tint = bannerContent,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = pinnedPreviewText(
                        message = message,
                        photoLabel = stringResource(R.string.attach_photo),
                        videoLabel = stringResource(R.string.attach_video),
                        voiceLabel = stringResource(R.string.thread_pinned_voice),
                        fileLabel = stringResource(R.string.thread_pinned_attachment),
                    ),
                    style = RelayText.MessageBody.copy(fontSize = 15.sp),
                    color = bannerContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                FixedTypeSize {
                    Text(
                        text = stringResource(
                            R.string.thread_pinned_label,
                            formatters.shortDateNoYear.format(Date(pinnedAt)),
                            formatters.time.format(Date(pinnedAt)),
                        ),
                        style = RelayText.BubbleMeta,
                        color = bannerContent.copy(alpha = 0.7f),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Round 63 — the banner's slot in the note thread: resolves the
 * pinned entry, owns the pin-jump effect, and floats the banner
 * over the top of the list. Extracted from [NoteThreadScreen] so
 * the screen stays under the Detekt long-method limit (the same
 * split as [NoteThreadDialogs]).
 *
 * The live copy from the loaded window wins when the entry is
 * loaded (so the banner follows text edits); the resolved
 * outside-window copy is the fallback for an old pinned entry.
 * The jump scrolls to the entry once it is in the loaded window
 * (the ViewModel widens the window first when it is outside it).
 * Plain scroll, not animated — the thread's reason. Round 70 —
 * the note list is reversed (index 0 = newest), so the
 * chronological entry index converts through [NoteListIndexing].
 */
@Composable
fun NotePinnedBannerSlot(
    listState: LazyListState,
    messages: List<NoteMessage>,
    pinnedOutsideWindow: NoteMessage?,
    note: Note?,
    viewModel: NoteThreadViewModel,
    formatters: ChatFormatters,
) {
    val pinnedMessageId = note?.pinnedMessageId
    val pinnedMessage = remember(messages, pinnedOutsideWindow, pinnedMessageId) {
        pinnedMessageId?.let { id ->
            messages.find { it.id == id } ?: pinnedOutsideWindow
        }
    }
    val pinnedAt = note?.pinnedMessageAt
    // The last pinned entry is remembered so the banner can animate
    // OUT when it is unpinned: unpinning clears `pinnedMessage`
    // immediately, so without this the exit animation would have
    // nothing to draw (the thread's round-9 fix).
    var lastPinned by remember { mutableStateOf<Pair<NoteMessage, Long>?>(null) }
    if (pinnedMessage != null && pinnedAt != null) {
        lastPinned = pinnedMessage to pinnedAt
    }

    val pinJumpTarget by viewModel.pinJumpTarget.collectAsStateWithLifecycle()
    LaunchedEffect(pinJumpTarget, messages) {
        val target = pinJumpTarget ?: return@LaunchedEffect
        val index = messages.indexOfFirst { it.id == target }
        if (index >= 0) {
            // Round 70 — `index` is chronological; the reversed list
            // needs its LazyColumn index (notes have no leading items).
            listState.scrollToItem(
                NoteListIndexing.lazyIndexForMessage(index, messages.size),
            )
            viewModel.clearPinJumpTarget()
        }
    }

    AnimatedVisibility(
        visible = pinnedMessage != null && pinnedAt != null,
        enter = slideInVertically(RelayMotion.defaultSpatial()) { it } +
            fadeIn(RelayMotion.defaultEffects()),
        exit = slideOutVertically(RelayMotion.defaultSpatial()) { -it } +
            fadeOut(RelayMotion.defaultEffects()),
    ) {
        val pinned = lastPinned ?: return@AnimatedVisibility
        NotePinnedMessageBanner(
            message = pinned.first,
            pinnedAt = pinned.second,
            customBubbleColorArgb = note?.bubbleColorArgb,
            formatters = formatters,
            onJump = { viewModel.jumpToPinnedMessage() },
            onUnpin = { viewModel.togglePinnedMessage(pinned.first.id) },
        )
    }
}
