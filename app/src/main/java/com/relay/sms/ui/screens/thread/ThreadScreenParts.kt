/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

import android.Manifest
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.rememberPermissionState
import com.relay.sms.R
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.stickers.SignalPackMessage
import com.relay.sms.data.stickers.TelegramPackMessage
import com.relay.sms.data.stickers.parseSignalPackMessage
import com.relay.sms.data.stickers.parseTelegramPackMessage
import com.relay.sms.data.voice.VoicePlaybackController
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.smartactions.SmartAction
import com.relay.sms.e2e.E2eNoticesForItem
import com.relay.sms.stickers.SignalStickerPackBubble
import com.relay.sms.stickers.StickerPackBubble
import com.relay.sms.stickers.StickerPackTransferUi
import com.relay.sms.stickers.TelegramStickerPackBubble
import com.relay.sms.ui.components.AudioMessageBubble
import com.relay.sms.ui.components.BubbleMenuToggles
import com.relay.sms.ui.components.BurstPosition
import com.relay.sms.ui.components.E2eDecryptFailedRow
import com.relay.sms.ui.components.E2eNoticeRow
import com.relay.sms.ui.components.EmojiPickerButton
import com.relay.sms.ui.components.GlassBarBackground
import com.relay.sms.ui.components.GlassBarEdge
import com.relay.sms.ui.components.GroupMessageAvatar
import com.relay.sms.ui.components.ImageGroupStackBubble
import com.relay.sms.ui.components.LocalJumpHighlightAlpha
import com.relay.sms.ui.components.MessageBubble
import com.relay.sms.ui.components.RelayAvatar
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.ReplyQuotePreview
import com.relay.sms.ui.components.ScheduleMenuActions
import com.relay.sms.ui.components.SchedulePresetMenu
import com.relay.sms.ui.components.SearchHighlight
import com.relay.sms.ui.components.imageGroupReveal
import com.relay.sms.ui.components.resolveQuoteTap
import com.relay.sms.ui.components.toggleReaction
import com.relay.sms.ui.theme.BrandDanger
import com.relay.sms.ui.theme.ConversationBackground
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.MessageTextSize
import com.relay.sms.ui.theme.RelayMotion
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.brandBluePressed
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolveComposerButtonColors
import com.relay.sms.ui.theme.resolvePinnedBannerColors
import com.relay.sms.ui.util.daySeparatorLabel
import com.relay.sms.ui.util.rememberSimLabeler
import kotlinx.coroutines.delay
import java.io.File
import java.util.Date
import kotlin.math.max

/**
 * Feedback round 5 — pinned-message banner, measured off
 * `02___Thread_Pinned.png` (390x844, 1x): a solid coloured card
 * (plain SMS green, encrypted blue, custom colour over both)
 * (16dp radius, 12dp side margins, 4dp under the header, ~63dp tall)
 * with the sender on the first line ("You" for your own messages) and an
 * X at the top-right, then the message text (one line, truncated) and the
 * "Pinned · date at time" line (pin date, white at 70%) sharing the second
 * line, bottom-aligned. Tapping the card jumps to the message (loading the
 * window around it first when it is outside the loaded window); the X
 * removes the pin.
 *
 * Feedback round 6 — the card FLOATS over the top of the message list
 * (an overlay inside the list's Box, not a row above it), so there is no
 * background band around it — the first message peeks out from behind it,
 * like the design. The sender is 13sp (smaller than the 15sp preview,
 * measured from the design), the date has no year ("11/8"), and the X's
 * right edge aligns with the vertical plane where the "M" in "PM" ends.
 */
@Composable
internal fun PinnedMessageBanner(
    message: Message,
    pinnedAt: Long,
    isGroup: Boolean,
    title: String,
    memberNames: Map<String, String>,
    formatters: com.relay.sms.ui.util.ChatFormatters,
    canUnpin: Boolean,
    /**
     * Per-conversation custom bubble colour (or the pinned
     * message's gradient slice): wins over the plain-green /
     * encrypted-blue banner rule, like the bubbles.
     */
    customBubbleColorArgb: Int? = null,
    onJump: () -> Unit,
    onUnpin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Kristin 2026-12-29 — the banner follows the pinned message:
    // plain SMS green, encrypted the current blue (brand or the
    // app-wide dynamic colour), custom colour over both.
    val bannerColors = resolvePinnedBannerColors(
        encrypted = message.encrypted,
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
            // Feedback round 7 — more air below the message text and date:
            // the sender row's 32dp X box made the top read roomier than
            // the bottom (~16dp vs ~11.5dp of visible blue). 12dp below
            // evens them out.
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = pinnedSenderLabel(
                        message = message,
                        isGroup = isGroup,
                        title = title,
                        memberNames = memberNames,
                        youLabel = stringResource(R.string.chat_you),
                    ),
                    // Feedback round 6 — sender 15sp -> 13sp, smaller than
                    // the 15sp preview (measured from the Figma design).
                    style = RelayText.MessageBody.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = bannerContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (canUnpin) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onUnpin)
                            .semantics { role = Role.Button },
                        // Feedback round 6 — the glyph hugs the box's right
                        // edge, so its right side aligns with the vertical
                        // plane where the "M" in "PM" ends on the line below.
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
                // Feedback round 7 — FixedTypeSize, like the bubble
                // timestamps: without it the date followed the system font
                // scale and rendered larger than the 12sp bubble times.
                FixedTypeSize {
                    Text(
                        text = stringResource(
                            R.string.thread_pinned_label,
                            // Feedback round 6 — no year: "11/8" instead of
                            // "11/8/26" (see ChatFormatters.shortDateNoYear).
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
 * Relay UI refresh — thread header: 64dp, floating over the thread
 * background (no solid surface — the glass behind it is
 * [GlassBarBackground]). Back chevron (24dp,
 * on-surface) + 37dp avatar + name; the search, call and ⋮ glyphs are 24dp
 * on-surface-variant, and the ⋮ uses `ic_more_vert_tall` so its DRAWN height
 * (19.4dp) matches the search and call glyphs. The 36dp hit areas leave the
 * ⋮ centre 27dp from the edge, like the home screen. Tapping the avatar,
 * the name, the number, or the active status (round 67 presence) opens
 * the details side panel — the whole middle area is one click target —
 * as does the ⋮. The back arrow, search and call stay separate actions.
 */
@Composable
internal fun ThreadHeader(
    title: String,
    subtitleNumber: String?,
    /**
     * Round 67 — last active / presence: the peer's activity
     * status ("Active now" / "Last seen …"), shown INSTEAD of the
     * phone number on a Relay-to-Relay conversation. Null
     * everywhere else — the number shows as today. The status
     * sits inside the same tappable name area, so tapping it
     * opens the Details panel like tapping the name or number.
     */
    presenceStatus: PresenceStatus? = null,
    /**
     * Round 71 — the members line under a NAMED group's title
     * ("Mark, Michelle, (467) 46..."): shown INSTEAD of the number
     * (groups have none) when the group has a chosen name. Null
     * everywhere else — the header renders as today.
     */
    groupMembersLine: String? = null,
    isGroup: Boolean,
    avatarUri: String?,
    /** Shown when a custom [avatarUri] fails to load. */
    avatarFallbackUri: String? = null,
    /** Feedback round 10 — 1-to-1 thread with a non-contact: grey person avatar. */
    isUnknownContact: Boolean = false,
    canCall: Boolean,
    onBack: () -> Unit,
    onCall: () -> Unit,
    onDetails: () -> Unit,
    /**
     * Round 71 — item 12: in a group thread, tapping the NAME
     * renames the group. Null everywhere else (1:1 threads) —
     * the name area then stays part of the Details tap, as today.
     */
    onTitleClick: (() -> Unit)? = null,
    /** Feedback round 5 — opens the in-conversation search pill. */
    onSearchClick: () -> Unit,
    /** The ⋮ opens the details side panel directly (no overflow menu). */
    onMoreClick: () -> Unit,
    /**
     * Live per-thread SMS segment pill (debug aid), shown
     * top right before the search/call/⋮ icons. Empty by
     * default; the pill itself renders nothing when it has
     * no count (a note, or an old hub in client mode).
     */
    smsSegmentPill: @Composable () -> Unit = {},
    /**
     * Round 72 — the gradient behind the header: the thread's
     * custom background (null = the default theme background),
     * for the floating header's gradient feather (see
     * [GlassBarBackground] — the same treatment whether or not
     * a background image is set). The header itself paints no
     * surface any more — it floats over the background.
     */
    background: ConversationBackground? = null,
) {
    val cs = MaterialTheme.colorScheme
    // Round 72 — floating header: no solid surface — the
    // gradient feather sits behind the row, over the thread's
    // full-screen background.
    Box {
        GlassBarBackground(
            background = background,
            edge = GlassBarEdge.TOP,
            modifier = Modifier.matchParentSize(),
        )
        Column(modifier = Modifier.statusBarsPadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // Round 4 — 56dp -> 64dp: the header was still cramped after round 3
                    // (44dp -> 56dp). Same elements and order; the extra height is pure
                    // breathing room.
                    // Feedback round 6 — end padding 4dp -> 9dp, so the ⋮ sits 27dp
                    // from the edge like the home screen's (see ConversationsScreen).
                    .height(64.dp)
                    .padding(start = 4.dp, end = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onBack)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    // Feedback round 7 — on-surface, 24dp, like the Settings
                    // back arrow (was brand blue, 22dp).
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = cs.onSurface,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onDetails)
                        .semantics { role = Role.Button },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RelayAvatar(
                        label = title,
                        // Feedback round 6 — 32dp -> 37dp: 5px taller, as measured
                        // in Figma. The initials keep their fixed size, so the
                        // bigger circle gives them the same breathing room the
                        // 48dp home avatars already have.
                        size = 37.dp,
                        customUri = avatarUri,
                        fallbackUri = avatarFallbackUri,
                        isGroup = isGroup,
                        isUnknownContact = isUnknownContact,
                    )
                    // Feedback round 5 — avatar-to-text gap 8dp -> 16dp, matching
                    // the pinned-thread screenshot (measured 17dp; 16dp is the
                    // standard step, within 1px).
                    Spacer(Modifier.width(16.dp))
                    // Round 71 — item 12: in a group thread the NAME
                    // itself renames the group (the avatar keeps
                    // opening Details, like the ⋮) — [onTitleClick]
                    // is null everywhere else, and the Column stays
                    // plain text then, inside the Details tap.
                    Column(
                        modifier = Modifier.weight(1f).then(
                            if (onTitleClick != null) {
                                Modifier.clickable(onClick = onTitleClick)
                                    .semantics { role = Role.Button }
                            } else {
                                Modifier
                            },
                        ),
                    ) {
                        Text(
                            text = title,
                            style = RelayText.ThreadTitle,
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // Round 67 — presence replaces the number under
                        // the name on a Relay-to-Relay conversation (the
                        // dot + "Active now" / "Last seen …", same 12sp
                        // as the number); the number shows otherwise.
                        if (presenceStatus != null) {
                            PresenceSubtitle(status = presenceStatus)
                        } else if (groupMembersLine != null) {
                            // Round 71 — a named group shows its members
                            // under the name, same 12sp as the number,
                            // truncated with an ellipsis like the title.
                            Text(
                                text = groupMembersLine,
                                style = RelayText.Timestamp.copy(fontSize = 12.sp),
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (subtitleNumber != null) {
                            Text(
                                text = subtitleNumber,
                                // Feedback round 5 — 13sp -> 12sp, matching the
                                // pinned-thread screenshot (number band ~7px tall).
                                style = RelayText.Timestamp.copy(fontSize = 12.sp),
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                // Feedback round 5 — header icon order matches the Figma thread:
                // search (magnifier), call, ⋮. The magnifier opens the
                // in-conversation search pill. Same icon and tint as the
                // conversations list search (`ic_search`, on-surface-variant like
                // the ⋮ next to it — feedback round 7: the thread used on-surface,
                // darker than the home header).
                Spacer(Modifier.width(8.dp))
                smsSegmentPill()
                Box(
                    modifier = Modifier
                        // Feedback round 5 — 44dp -> 36dp, matching the
                        // pinned-thread screenshot (icon centres ~33-36dp apart).
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onSearchClick)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_search),
                        contentDescription = stringResource(R.string.thread_search_hint),
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
                if (canCall) {
                    // Feedback round 6 — 5dp between the search and the call
                    // icon, so the magnifier sits a touch further left.
                    Spacer(Modifier.width(5.dp))
                    // The outlined call icon (`ic_call_outline`, outline
                    // handset), like the desktop thread header. Tinted
                    // on-surface-variant at the call site, like the search
                    // magnifier and the ⋮ next to it. The call action
                    // itself is unchanged. The 22dp size is kept: the
                    // outline glyph fills its 19x19 viewBox, so it
                    // renders at the same ~50px as the search and ⋮
                    // glyphs. The 36dp touch box is unchanged.
                    Box(
                        modifier = Modifier
                            // Feedback round 5 — 44dp -> 36dp, as the search box.
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onCall)
                            .semantics { role = Role.Button },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_call_outline),
                            contentDescription = stringResource(R.string.action_call),
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        // Feedback round 5 — 44dp -> 36dp, as the search box.
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onMoreClick)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    // Feedback round 7 — `ic_more_vert_tall` instead of Material
                    // MoreVert: the drawn glyph is 19.4dp tall, matching the
                    // search and call glyphs (MoreVert drew at 16dp). Tinted
                    // on-surface-variant like the home header's ⋮.
                    Icon(
                        painter = painterResource(R.drawable.ic_more_vert_tall),
                        contentDescription = stringResource(R.string.action_more),
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}

/**
 * Feedback round 5 — the in-conversation search pill that replaces the
 * thread header while searching, matching the conversations list search
 * pill (round 4): a full-width pill (48dp high, fully rounded), "Search in
 * this conversation" placeholder, no magnifier inside, and Kristin's
 * close-circle icon at the right end — tapping it closes the pill. The
 * match count ("2 of 5", or "No results") and the up/down jump controls sit
 * to the right of the pill; the keyboard's search key jumps to the next
 * match. Matches stay in place in the thread with highlighting — nothing is
 * hidden — so the user keeps the conversation context around a match.
 */
@Composable
internal fun ThreadSearchHeader(
    query: String,
    onQueryChange: (String) -> Unit,
    /** "2 of 5", "No results", or null while the query is still blank. */
    matchLabel: String?,
    canNavigate: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    focusRequester: FocusRequester,
    /**
     * Round 72 — the gradient behind the search header, like
     * the thread header's (see [ThreadHeader]): the thread's
     * custom background, or null for the default theme
     * background.
     */
    background: ConversationBackground? = null,
) {
    val cs = MaterialTheme.colorScheme
    // Hoisted: stringResource is @Composable and cannot run inside .semantics {}.
    val closeLabel = stringResource(R.string.action_close)
    // Round 72 — floating header: no solid surface — the
    // gradient feather sits behind the row, over the thread's
    // full-screen background.
    Box {
        GlassBarBackground(
            background = background,
            edge = GlassBarEdge.TOP,
            modifier = Modifier.matchParentSize(),
        )
        Column(modifier = Modifier.statusBarsPadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RelayTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.weight(1f).height(48.dp),
                    placeholder = stringResource(R.string.thread_search_hint),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                        onSearch = { onNext() },
                    ),
                    cornerRadius = 24.dp,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                    focusRequester = focusRequester,
                    trailingIcon = {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onClose)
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
                    },
                )
                matchLabel?.let { label ->
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
                IconButton(onClick = onPrevious, enabled = canNavigate) {
                    Icon(
                        Icons.Outlined.KeyboardArrowUp,
                        contentDescription = stringResource(R.string.thread_search_previous),
                        tint = cs.onSurface,
                        modifier = Modifier.size(24.dp),
                    )
                }
                IconButton(onClick = onNext, enabled = canNavigate) {
                    Icon(
                        Icons.Outlined.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.thread_search_next),
                        tint = cs.onSurface,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun DestructiveConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    /**
     * v1.25.3 — teinte du bouton de confirmation. Rouge par défaut (suppression, geste sans
     * retour) ; l'appelant passe [com.relay.sms.ui.theme.BrandBlocked] pour un blocage, qui
     * se défait d'un tap et ne mérite donc pas le même signal.
     */
    confirmColor: Color = BrandDanger,
) {
    // v1.2.5: revert to the solid BrandDanger fill — the Material 3 `errorContainer` token
    // resolves to a pastel pink in the light scheme, which the user explicitly didn't want
    // for a destructive confirm. Strong red + white text matches the brand identity used by
    // the delete button on conversation rows and the snackbar background.
    val cancelFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { cancelFocus.requestFocus() }
    }
    RelayDialog(
        onDismissRequest = onDismiss,
        title = title,
        content = { Text(message) },
        confirmButton = {
            FilledTonalButton(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = 40.dp),
                // 🔴 v1.27.4 — LE LIBELLÉ SUIT LA TEINTE, il n'est plus blanc par principe.
                //
                // Ce bouton sert DEUX teintes : le rouge [BrandDanger] par défaut, et l'orange
                // [com.relay.sms.ui.theme.BrandBlocked] pour un blocage. Blanc convenait au
                // rouge (**4,96:1**) et pas à l'orange (**3,79:1**, sous le seuil AA de 4,5:1) —
                // mais forcer le noir aurait fait tomber le rouge à **4,23:1**. Un seul premier plan
                // écrit en dur ne pouvait pas être juste pour les deux : c'est le jumeau
                // asymétrique, et il était ici invisible parce que les deux appelants partagent
                // cette ligne. Voir [com.relay.sms.ui.theme.onBrandContainer].
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = confirmColor,
                    contentColor = com.relay.sms.ui.theme.onBrandContainer(confirmColor),
                ),
                shape = RoundedCornerShape(50),
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss,
                modifier = Modifier.focusRequester(cancelFocus),
            )
        },
    )
}

// ─────────────────────────────────────────────────────────────────────────────
//  Composer bar — three modes
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Round 62 — delayed sending: the banner above the composer while a
 * send waits out its delay window. Counts down once a second from
 * the fire instant (the ViewModel clears the state at fire time, so
 * the banner disappearing on its own is only the fallback) and
 * offers Cancel, which restores the text to the composer. Keyed on
 * the scheduled id: a second delayed send restarts the countdown
 * from its own window.
 */
@Composable
internal fun DelayedSendBanner(
    delayed: ThreadViewModel.DelayedSend,
    onCancel: () -> Unit,
) {
    var remainingSeconds by remember(delayed.id) {
        mutableStateOf(
            ((delayed.fireAtMillis - System.currentTimeMillis()) / 1000L)
                .coerceAtLeast(0L).toInt(),
        )
    }
    LaunchedEffect(delayed.id) {
        while (true) {
            val remaining = ((delayed.fireAtMillis - System.currentTimeMillis()) / 1000L)
                .coerceAtLeast(0L).toInt()
            remainingSeconds = remaining
            if (remaining <= 0) break
            kotlinx.coroutines.delay(1000L)
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Icon(
            Icons.Outlined.Timer,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.thread_delayed_send_countdown, remainingSeconds),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        RelayTextButton(
            text = stringResource(R.string.action_cancel),
            onClick = onCancel,
        )
    }
}

/**
 * Round 13 — the composer's attachment actions, bundled like [ScheduleMenuActions]
 * so [ComposerBar] stays within the parameter-count limit: the + opens the
 * attachment sheet, the camera captures directly (TakePicture).
 */
internal data class ComposerAttachmentActions(
    val onAttachClick: () -> Unit,
    val onCameraClick: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Suppress("LongParameterList")
@Composable
internal fun ComposerBar(
    focusRequester: FocusRequester,
    voice: ThreadViewModel.VoiceState,
    playback: VoicePlaybackController.PlaybackState,
    draft: String,
    /** E2E edit/delete — the composer is editing a sent message:
     * [draft] carries the edit text, the circle is Save, and the
     * mic/attach/camera/schedule affordances step aside. */
    editMode: Boolean = false,
    isSendingVoice: Boolean,
    /** v1.26.1 (audit H7) — envoi texte/media en cours : desactive le bouton Envoyer. */
    isSending: Boolean,
    /** v1.3.4 M1 audit fix — flag pour basculer mic → send button quand des PJ sont stagées. */
    hasPendingAttachments: Boolean,
    /** E2E — this 1:1 thread encrypts: the placeholder reads "Relay
     * message", the send button shows the encrypted-send glyph, and
     * the composer buttons are blue (round 48 — green when plain). */
    isEncrypted: Boolean = false,
    /** Direct extras — the 1:1 data channel is actually connected
     * right now (Kristin 2026-12-29): an encrypted composer's
     * placeholder reads "Relay direct" instead of "Relay message".
     * Connecting/interrupted/disconnected all read "Relay message";
     * the header stays about the person, no "· Direct" there. */
    isDirectConnected: Boolean = false,
    onDraftChanged: (String) -> Unit,
    onSendText: () -> Unit,
    /** Round 13 — long-press the send button to schedule (see [ComposingRow]). */
    scheduleMenuActions: ScheduleMenuActions,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onTogglePreview: () -> Unit,
    onSeekPreview: (Int) -> Unit,
    onDiscardDraft: () -> Unit,
    onSendVoice: () -> Unit,
    /** Round 13 — attachment actions, bundled (see [ComposerAttachmentActions]). */
    attachmentActions: ComposerAttachmentActions,
    /** Round 13 — picker: the composer button (last-used tab icon + tap). */
    emojiPickerButton: EmojiPickerButton,
    /** Round 14 — the picker is open below the composer: the composer drops its own
     * navigation-bar padding (the panel carries it) and the text field closing the
     * panel on focus is wired through [onTextFieldFocused]. */
    pickerOpen: Boolean,
    onTextFieldFocused: () -> Unit,
    onMicPermissionDenied: () -> Unit,
    /** Pasted clipboard images stage as attachments (tablet/phone parity with desktop paste). */
    onPasteImages: (List<Uri>) -> Unit,
) {
    val haptic = LocalHapticFeedback.current

    val micPermission = rememberPermissionState(Manifest.permission.RECORD_AUDIO) { granted ->
        if (!granted) onMicPermissionDenied()
        // Note: we do NOT auto-start recording here. The user must press-and-hold again — this
        // avoids surprising them with a recording that begins the moment they tap "Allow".
    }
    val permissionGranted = micPermission.status == PermissionStatus.Granted

    // Round 20 — no `imePadding` here: it lives on the bottom-bar Column
    // in `ThreadScreen` so the keyboard lifts composer + picker as one
    // unit (on the composer alone it shoved the composer to the top of the
    // screen and pushed the panel behind the keyboard).
    Column(
        modifier = Modifier.fillMaxWidth()
            .then(if (pickerOpen) Modifier else Modifier.navigationBarsPadding()),
    ) {
        when (voice) {
            // Idle and Recording share the same row layout — switching between them must NOT
            // remove the mic button from the composition tree, otherwise its pointer-input
            // would be cancelled mid-gesture and the push-to-talk release event would be lost.
            ThreadViewModel.VoiceState.Idle,
            is ThreadViewModel.VoiceState.Recording,
            -> ComposingRow(
                focusRequester = focusRequester,
                isRecording = voice is ThreadViewModel.VoiceState.Recording,
                elapsedMs = (voice as? ThreadViewModel.VoiceState.Recording)?.elapsedMs ?: 0L,
                amplitude = (voice as? ThreadViewModel.VoiceState.Recording)?.amplitude ?: 0,
                draft = draft,
                editMode = editMode,
                permissionGranted = permissionGranted,
                hasPendingAttachments = hasPendingAttachments,
                isSending = isSending,
                isEncrypted = isEncrypted,
                isDirectConnected = isDirectConnected,
                onDraftChanged = onDraftChanged,
                onSendText = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onSendText()
                },
                scheduleMenuActions = scheduleMenuActions,
                onRequestPermission = { micPermission.launchPermissionRequest() },
                onPressStart = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onStartRecording()
                },
                onReleaseStop = onStopRecording,
                onReleaseCancel = onCancelRecording,
                onCancelHintCrossed = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) },
                onAttachClick = attachmentActions.onAttachClick,
                onCameraClick = attachmentActions.onCameraClick,
                emojiButtonIconRes = emojiPickerButton.iconRes,
                onEmojiButtonClick = emojiPickerButton.onClick,
                pickerOpen = pickerOpen,
                onTextFieldFocused = onTextFieldFocused,
                onPasteImages = onPasteImages,
            )

            is ThreadViewModel.VoiceState.Reviewing -> ReviewingMode(
                durationMs = voice.durationMs,
                playback = playback,
                isSending = isSendingVoice,
                isEncrypted = isEncrypted,
                onTogglePlay = onTogglePreview,
                onSeek = onSeekPreview,
                onDiscard = onDiscardDraft,
                onSend = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onSendVoice()
                },
            )
        }
    }
}

/**
 * Idle/Recording row. Push-to-talk gesture lives on the mic button: press-down starts the
 * recording, release stops it, dragging left past [CANCEL_THRESHOLD_DP] discards instead. The
 * mic stays in the composition tree across the Idle↔Recording transition so the in-flight
 * pointer gesture is never interrupted.
 *
 * Relay UI refresh: the composer is a filled pill (`surfaceVariant`, 24dp radius, min
 * 48dp, grows to 5 lines) with Kristin's smiley leading and her camera + add-circle
 * inside trailing; the send affordance is a 48dp circle with a white paper-airplane
 * send icon, shown only when there is text (or staged attachments), and a mic glyph when the
 * composer is empty. Round 48 — the circles are the theme blue when the thread encrypts,
 * the plain green (`#3BA803`) when it does not. The mic circle is the same 48dp height as the pill, so the row
 * reads as one aligned unit. Round 4: the camera opens the camera directly
 * ([onCameraClick]), only the + opens the attachment sheet ([onAttachClick]).
 * Feedback round 6 — reverted to the 48dp pill: the 36dp version read cramped
 * and the mic did not match the pill height.
 */

/** U+FE0F — variation selector 16, trailing a base emoji (❤️). */
internal const val BACKSPACE_VARIATION_SELECTOR = 0xFE0F

/** U+200D — zero-width joiner, the glue in ZWJ sequences. */
internal const val BACKSPACE_ZERO_WIDTH_JOINER = 0x200D

/** U+20E3 — combining enclosing keycap (1️⃣). */
internal const val BACKSPACE_KEYCAP = 0x20E3

/** Skin-tone modifiers U+1F3FB–U+1F3FF. */
internal val BACKSPACE_SKIN_TONES = 0x1F3FB..0x1F3FF

/** Regional indicators U+1F1E6–U+1F1FF — flags are pairs of these. */
internal val BACKSPACE_REGIONAL_INDICATORS = 0x1F1E6..0x1F1FF

/**
 * Round 15 — [text] with its last grapheme cluster removed: one VISIBLE
 * character, so a backspace tap deletes a whole emoji instead of leaving
 * half of it behind. Hand-rolled on purpose: `BreakIterator` splits ZWJ
 * sequences and skin tones on the JDK (verified: 👩‍❤️‍👨 lost only its
 * last man), and its behaviour varies by device ICU version, so the
 * cluster is walked back by hand — trailing VS16 / tone modifiers, then
 * the ZWJ chain (each component may carry its own modifiers), then a
 * flag pair or keycap base. Empty text stays empty.
 */
internal fun dropLastGrapheme(text: String): String {
    if (text.isEmpty()) return text
    var start = text.offsetByCodePoints(text.length, -1)
    var codePoint = text.codePointAt(start)
    // Keycap first: U+20E3 sits after its base (and VS16), so step back
    // onto the VS16 and let the modifier loop below consume it.
    if (codePoint == BACKSPACE_KEYCAP && start > 0) {
        start = text.offsetByCodePoints(start, -1)
        codePoint = text.codePointAt(start)
    }
    // Trailing VS16 / tone modifiers belong to the char before them.
    while (codePoint == BACKSPACE_VARIATION_SELECTOR || codePoint in BACKSPACE_SKIN_TONES) {
        if (start == 0) return ""
        start = text.offsetByCodePoints(start, -1)
        codePoint = text.codePointAt(start)
    }
    // ZWJ chain: while a joiner precedes the cluster, extend back over the
    // joiner and the component before it (which may carry modifiers too).
    while (start > 0 && text.codePointBefore(start) == BACKSPACE_ZERO_WIDTH_JOINER) {
        start = text.offsetByCodePoints(start, -1)
        if (start == 0) break
        start = text.offsetByCodePoints(start, -1)
        codePoint = text.codePointAt(start)
        while (codePoint == BACKSPACE_VARIATION_SELECTOR || codePoint in BACKSPACE_SKIN_TONES) {
            if (start == 0) break
            start = text.offsetByCodePoints(start, -1)
            codePoint = text.codePointAt(start)
        }
    }
    // Regional-indicator flag pair: a lone RI takes the one before it.
    if (codePoint in BACKSPACE_REGIONAL_INDICATORS &&
        start > 0 && text.codePointBefore(start) in BACKSPACE_REGIONAL_INDICATORS
    ) {
        start = text.offsetByCodePoints(start, -1)
    }
    return text.substring(0, start)
}

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongParameterList")
@Composable
internal fun ComposingRow(
    focusRequester: FocusRequester,
    isRecording: Boolean,
    elapsedMs: Long,
    amplitude: Int,
    draft: String,
    /** E2E edit/delete — see [ComposerBar]. */
    editMode: Boolean = false,
    permissionGranted: Boolean,
    /** v1.3.4 M1 — quand `true`, force l'affichage du bouton Send au lieu du mic même
     *  si `draft.isBlank()` (l'user a juste empilé des PJ et veut les envoyer sans texte). */
    hasPendingAttachments: Boolean,
    /** v1.26.1 (audit H7) — envoi en cours : le bouton Envoyer est désactivé le temps du vol. */
    isSending: Boolean,
    /** E2E — this 1:1 thread encrypts: the placeholder reads "Relay
     * message", the send button shows the encrypted-send glyph, and
     * the composer buttons are blue (round 48 — green when plain). */
    isEncrypted: Boolean = false,
    /** Direct extras — the 1:1 data channel is actually connected
     * right now (Kristin 2026-12-29): an encrypted composer's
     * placeholder reads "Relay direct" instead of "Relay message".
     * Connecting/interrupted/disconnected all read "Relay message";
     * the header stays about the person, no "· Direct" there. */
    isDirectConnected: Boolean = false,
    onDraftChanged: (String) -> Unit,
    onSendText: () -> Unit,
    /** Round 13 — long-press the send button to schedule (see below). */
    scheduleMenuActions: ScheduleMenuActions,
    onRequestPermission: () -> Unit,
    onPressStart: () -> Unit,
    onReleaseStop: () -> Unit,
    onReleaseCancel: () -> Unit,
    onCancelHintCrossed: () -> Unit,
    onAttachClick: () -> Unit,
    /** Round 4 — camera icon: direct capture (TakePicture), not the sheet. */
    onCameraClick: () -> Unit,
    /** Round 13 — picker: the composer icon shows the last-used tab. */
    emojiButtonIconRes: Int,
    /** Round 13 — picker: tapping the composer icon opens the panel. */
    onEmojiButtonClick: () -> Unit,
    /** Round 15 — the picker is open below the composer: tapping the composer
     * icon closes it AND focuses the text field, so the keyboard pops up and
     * the user can type or delete straight away. */
    pickerOpen: Boolean,
    /** Round 14 — the text field gained focus (keyboard coming up): the caller
     * closes the picker so the two never stack. */
    onTextFieldFocused: () -> Unit,
    onPasteImages: (List<Uri>) -> Unit,
) {
    // v1.3.4 M1 — afficher le Mic seulement si pas de PJ stagées ; sinon l'utilisateur
    // doit pouvoir envoyer les PJ via le bouton Send même sans texte.
    // E2E edit/delete — no mic while editing, even on a blank
    // edit text: the circle stays Save (disabled by the blank
    // guard in the ViewModel's save).
    val showMic = !editMode && (isRecording || (draft.isBlank() && !hasPendingAttachments))
    // Round 13 — long-press schedule menu on the send button. Opens only when
    // there is something to schedule (draft non-blank or attachments pending —
    // the same gate as the header's Schedule action); a tap still sends immediately.
    val canSchedule = !editMode && (draft.isNotBlank() || hasPendingAttachments)
    var scheduleMenuOpen by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current

    // Round 13 — the leading icon shows the last-used picker tab (smile, GIF or
    // sticker) and opens the picker panel to that tab. It used to put the focus on
    // the field and open the keyboard (the system keyboard's own emoji key); the
    // panel replaces that now.
    val composerFocus = focusRequester

    // Kristin 2026-12-30 — Relay direct choreography (border sweep,
    // placeholder glide, send/mic pulse) on the transition into
    // direct only; see DirectComposerAnimation.kt. Direct requires
    // the encrypted 1:1 placeholder, so plain/group threads never
    // animate (their isDirectConnected is always false anyway).
    val directComposer = isEncrypted && isDirectConnected
    val directAnimation = rememberDirectComposerAnimation(directComposer)

    // Live cancel hint: true once the finger has dragged past the cancel threshold while pressing.
    var cancelHinted by remember { mutableStateOf(false) }
    // Reset the hint when leaving Recording (release/cancel finished).
    LaunchedEffect(isRecording) { if (!isRecording) cancelHinted = false }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (isRecording) {
                    RecordingStrip(
                        elapsedMs = elapsedMs,
                        amplitude = amplitude,
                        cancelHinted = cancelHinted,
                    )
                } else {
                    // Le texte saisi suit la taille du texte des messages, comme les bulles.
                    MessageTextSize {
                        RelayTextField(
                            value = draft,
                            onValueChange = onDraftChanged,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .onFocusChanged { if (it.hasFocus) onTextFieldFocused() },
                            // E2E — an encrypted 1:1 thread reads "Relay
                            // message", or "Relay direct" while the
                            // direct channel is actually connected;
                            // every other thread reads "Message".
                            // Groups never set isDirectConnected, so
                            // an encrypted group keeps "Relay message".
                            placeholder = stringResource(
                                when {
                                    isEncrypted && isDirectConnected ->
                                        R.string.thread_compose_placeholder_direct

                                    isEncrypted ->
                                        R.string.thread_compose_placeholder_encrypted

                                    else -> R.string.thread_compose_placeholder
                                },
                            ),
                            // Kristin 2026-12-30 — the placeholder
                            // glides "Relay message" -> "Relay
                            // direct" on the transition into direct
                            // (quiet crossfade back); settled states
                            // render the same single text as above.
                            placeholderContent = {
                                DirectComposerPlaceholder(
                                    direct = directComposer,
                                    state = directAnimation,
                                    encryptedPlaceholder = stringResource(
                                        R.string.thread_compose_placeholder_encrypted,
                                    ),
                                    directPlaceholder = stringResource(
                                        R.string.thread_compose_placeholder_direct,
                                    ),
                                    plainPlaceholder = stringResource(
                                        R.string.thread_compose_placeholder,
                                    ),
                                    isEncrypted = isEncrypted,
                                    textStyle = MaterialTheme.typography.bodyLarge,
                                )
                            },
                            maxLines = 5,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                imeAction = ImeAction.Default,
                            ),
                            cornerRadius = 24.dp,
                            // Feedback round 7 — vertical padding 8dp -> 6dp:
                            // the decoration row is 36dp tall (the in-field
                            // icon boxes), so at 8dp the pill rendered 52dp
                            // while the 48dp mic/send circles bottom-aligned
                            // against it sat 2dp low. At 6dp the pill is
                            // genuinely 48dp (6+36+6) and the circles centre
                            // on it. The icon boxes stay 36dp — the icons
                            // themselves must not get any smaller.
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            textStyle = MaterialTheme.typography.bodyLarge,
                            // Feedback round 5 — the requester belongs on the inner
                            // text field, not on the outer modifier: attached to the
                            // outer Box it pointed at a non-focusable node, so
                            // `composerFocus.requestFocus()` (smiley tap) was a silent
                            // no-op — no focus, no keyboard, no cursor.
                            focusRequester = composerFocus,
                            onPasteImages = onPasteImages,
                            leadingIcon = {
                                // Round 13 — opens the emoji/GIF/sticker picker panel
                                // to the last-used tab. Round 15 — when the panel is
                                // open, the same tap closes it AND focuses the text
                                // field, so the keyboard pops up and the user can
                                // type or delete straight away. (Opening the panel
                                // never focuses — the keyboard stays hidden there.)
                                ComposerIconButton(
                                    painter = painterResource(emojiButtonIconRes),
                                    contentDescription = stringResource(R.string.thread_compose_emoji),
                                    onClick = {
                                        onEmojiButtonClick()
                                        if (pickerOpen) {
                                            runCatching { composerFocus.requestFocus() }
                                        }
                                    },
                                )
                            },
                            trailingIcon = {
                                // Dans l'ordre des captures de Kristin : caméra puis +.
                                // La caméra ouvre l'appareil photo directement (capture
                                // TakePicture) ; seul le + ouvre la feuille de pièces jointes.
                                // Round 4 — la caméra s'efface dès qu'on tape : elle glisse
                                // vers la droite en fondu, et le champ gagne la place libérée.
                                // Piloté par `showMic`, le même état qui fait muter mic ->
                                // envoyer, pour que les deux restent synchronisés. Le
                                // `shrink/expandHorizontally` referme le créneau lui-même :
                                // sans lui, le champ ne se ré-élargirait qu'une fois
                                // l'animation terminée, en laissant un trou entre-temps.
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    AnimatedVisibility(
                                        visible = showMic,
                                        enter = slideInHorizontally(RelayMotion.fastSpatial()) { it } +
                                            fadeIn(RelayMotion.fastEffects()) +
                                            expandHorizontally(
                                                RelayMotion.fastSpatial(),
                                                expandFrom = Alignment.End,
                                            ),
                                        exit = slideOutHorizontally(RelayMotion.fastSpatial()) { it } +
                                            fadeOut(RelayMotion.fastEffects()) +
                                            shrinkHorizontally(
                                                RelayMotion.fastSpatial(),
                                                shrinkTowards = Alignment.End,
                                            ),
                                    ) {
                                        ComposerIconButton(
                                            painter = painterResource(R.drawable.ic_camera_outline),
                                            contentDescription = stringResource(R.string.attach_photo),
                                            onClick = onCameraClick,
                                        )
                                    }
                                    // Round 15 — while the picker drawer is open,
                                    // the + becomes a backspace key: tapping it
                                    // deletes the last character of the draft (a
                                    // whole emoji), so a changed mind doesn't mean
                                    // swapping back to the keyboard and back to
                                    // the drawer. The + returns when it closes.
                                    if (pickerOpen) {
                                        ComposerIconButton(
                                            painter = painterResource(R.drawable.ic_backspace),
                                            contentDescription = stringResource(R.string.action_backspace),
                                            onClick = { onDraftChanged(dropLastGrapheme(draft)) },
                                        )
                                    } else if (!editMode) {
                                        // E2E edit/delete — no attach
                                        // while editing (camera hides
                                        // with the mic above).
                                        ComposerIconButton(
                                            painter = painterResource(R.drawable.ic_add_circle_outline),
                                            contentDescription = stringResource(R.string.action_attach),
                                            onClick = onAttachClick,
                                        )
                                    }
                                }
                            },
                        )
                    }
                    // Kristin 2026-12-30 — the sweep beam overlaid
                    // on the pill (no layout shift; hidden while
                    // recording, when the strip replaces the pill).
                    // Transition-only: settled direct keeps the
                    // pill's normal border, no blue outline
                    // (Kristin 2026-12-31).
                    DirectComposerBorder(
                        state = directAnimation,
                        modifier = Modifier.matchParentSize(),
                    )
                }
            }
            if (showMic) {
                // Kristin 2026-12-30 — pulse handoff on entering
                // direct; the mic keeps its push-to-talk gesture.
                DirectComposerPulse(
                    state = directAnimation,
                    buttonSize = if (isRecording) 56.dp else 48.dp,
                ) {
                    MicButton(
                        isRecording = isRecording,
                        cancelHinted = cancelHinted,
                        permissionGranted = permissionGranted,
                        isEncrypted = isEncrypted,
                        onRequestPermission = onRequestPermission,
                        onPressStart = onPressStart,
                        onReleaseStop = onReleaseStop,
                        onReleaseCancel = onReleaseCancel,
                        onCancelHintChanged = { hinted ->
                            if (hinted && !cancelHinted) onCancelHintCrossed()
                            cancelHinted = hinted
                        },
                    )
                }
            } else {
                // Round 13 — long-press the send button to schedule. The menu is
                // anchored to this Box so it floats near the button; a tap still
                // sends immediately. It only opens when there is something to
                // schedule (draft or attachments) — otherwise a long-press does
                // nothing. v1.26.1 (audit H7) — désactivé pendant l'envoi, comme
                // le bouton vocal l'est déjà.
                Box {
                    // Kristin 2026-12-30 — pulse handoff on
                    // entering direct (the schedule menu anchored
                    // to this Box does not scale with it).
                    DirectComposerPulse(
                        state = directAnimation,
                        buttonSize = 48.dp,
                    ) {
                        SendCircleButton(
                            // E2E edit/delete — Save disables on a
                            // blank edit text (an edit cannot empty
                            // the message; delete is the way).
                            enabled = !isSending && (!editMode || draft.isNotBlank()),
                            isEncrypted = isEncrypted,
                            saveMode = editMode,
                            onClick = onSendText,
                            onLongClick = if (canSchedule) {
                                {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    scheduleMenuOpen = true
                                }
                            } else {
                                null
                            },
                        )
                    }
                    SchedulePresetMenu(
                        expanded = scheduleMenuOpen,
                        onDismissRequest = { scheduleMenuOpen = false },
                        onPresetSelected = { epoch ->
                            scheduleMenuOpen = false
                            scheduleMenuActions.onPresetSelected(epoch)
                        },
                        onPickDateTime = {
                            scheduleMenuOpen = false
                            scheduleMenuActions.onPickDateTime()
                        },
                        onScheduleWithRepeat = {
                            scheduleMenuOpen = false
                            scheduleMenuActions.onScheduleWithRepeat()
                        },
                    )
                }
            }
        }
    }
}

/**
 * Small round hit area (36dp) for a glyph living inside the composer pill — Kristin's
 * smiley leading, camera and + trailing. The glyph itself is 24dp in the secondary
 * colour (round 4 — 22dp still read small next to the 48dp mic/send tile); the vector
 * drawables are Kristin's own icons, tinted here from the theme.
 *
 * Feedback round 7 — the boxes stay 36dp (the icons must not get any smaller): the
 * pill is brought to 48dp by trimming the field's vertical content padding instead
 * (8dp -> 6dp at the call site: 6+36+6 = 48), so the 48dp mic/send circles centre
 * on it. The camera glyph itself was also re-centred in its vector (its artwork
 * sat 1.5dp high — see `ic_camera_outline.xml`).
 */
@Composable
internal fun ComposerIconButton(
    painter: Painter,
    contentDescription: String?,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            tint = cs.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * Relay UI refresh — send affordance: a 48dp circle with a white paper-airplane
 * send icon, the same height as the composer pill. It slides up with a spring each
 * time it appears and scales to 0.90 while pressed; the haptic tick is fired by the
 * caller's [onClick] (see [ComposerBar]).
 *
 * Round 48 — the circle is the theme blue when this thread encrypts, the plain
 * green (`#3BA803`) when it does not ([resolveComposerButtonColors], the same
 * signal as the outgoing bubbles). The glyph switch (lock vs plain plane) is
 * unchanged; only the colour moves. The long-press schedule entry rides this
 * same button, so it inherits the colour — there is no separate schedule
 * button in the composer.
 *
 * Round 13 — [onLongClick] opens the schedule menu (long-press to schedule); it is
 * null when there is nothing to schedule, so a long-press then does nothing. The
 * press-scale animation and the tap path are unchanged: [combinedClickable] reads
 * the same [interactionSource] the scale does.
 */
@Composable
internal fun SendCircleButton(
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    /**
     * E2E — the thread encrypts: the send glyph gains its lock
     * (Kristin's send-encrypted vector, 21×24dp to keep its 20:23
     * ratio against the plain 24dp paper plane).
     */
    isEncrypted: Boolean = false,
    /** E2E edit/delete — the circle is Save: check glyph, Save label. */
    saveMode: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = RelayMotion.fastSpatial(),
        label = "sendPressScale",
    )
    // The button (re)enters composition when the composer gains text: animate the
    // slide-up once per appearance, from 4dp below at 0.9 alpha.
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val slideOffset by animateDpAsState(
        targetValue = if (entered) 0.dp else 4.dp,
        animationSpec = RelayMotion.fastSpatial(),
        label = "sendSlideUp",
    )
    val slideAlpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0.9f,
        animationSpec = RelayMotion.fastEffects(),
        label = "sendSlideAlpha",
    )
    // Round 48 — blue when this thread encrypts, the plain green
    // when it does not (the same signal as the outgoing bubbles).
    // Resolved here, at the leaf, so the colour follows the same
    // `isEncrypted` recomposition as the placeholder and the glyph.
    val buttonColors = resolveComposerButtonColors(
        encrypted = isEncrypted,
        defaultBlue = brandBlue(),
        defaultBluePressed = brandBluePressed(),
        onDefaultBlue = onBrandBlue(),
    )
    Box(
        modifier = Modifier
            .size(48.dp)
            .offset(y = slideOffset)
            .alpha(slideAlpha)
            .alpha(if (enabled) 1f else 0.38f)
            .scale(pressScale)
            .clip(CircleShape)
            .background(if (pressed) buttonColors.pressedBackground else buttonColors.background)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClickLabel = stringResource(
                    if (saveMode) R.string.action_save else R.string.action_send,
                ),
                onLongClickLabel = if (onLongClick != null) {
                    stringResource(R.string.thread_schedule_action)
                } else {
                    null
                },
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .semantics { role = Role.Button },
        contentAlignment = Alignment.Center,
    ) {
        // E2E edit/delete — Save wears the check glyph.
        if (saveMode) {
            Icon(
                painter = painterResource(R.drawable.ic_checkmark),
                contentDescription = stringResource(R.string.action_save),
                tint = buttonColors.content,
                modifier = Modifier.size(24.dp),
            )
        } else if (isEncrypted) {
            // E2E — an encrypted thread sends with the lock glyph.
            Icon(
                painter = painterResource(R.drawable.ic_send_encrypted),
                contentDescription = stringResource(R.string.action_send),
                tint = buttonColors.content,
                modifier = Modifier.size(width = 21.dp, height = 24.dp),
            )
        } else {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.Send,
                contentDescription = stringResource(R.string.action_send),
                tint = buttonColors.content,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/** Live recording strip: pulse, timer, waveform, and a slide-to-cancel hint. */
@Composable
internal fun RecordingStrip(
    elapsedMs: Long,
    amplitude: Int,
    cancelHinted: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val danger = BrandDanger

    val infinite = rememberInfiniteTransition(label = "rec-pulse")
    val pulse by infinite.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "rec-pulse-alpha",
    )

    val history = remember { mutableStateListOf<Int>() }
    LaunchedEffect(elapsedMs, amplitude) {
        history.add(amplitude)
        if (history.size > WAVE_BARS) history.removeAt(0)
    }

    // v1.2.4 audit U15: animate the cancel-hint background so the swipe-towards-cancel
    // gesture has a continuous color cue instead of the previous abrupt flip.
    val cancelBg by androidx.compose.animation.animateColorAsState(
        targetValue = if (cancelHinted) danger.copy(alpha = 0.12f) else cs.surfaceVariant,
        animationSpec = RelayMotion.fastEffects(),
        label = "rec-cancel-bg",
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cancelBg)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(danger.copy(alpha = pulse)),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = formatDuration(elapsedMs),
                style = MaterialTheme.typography.labelLarge,
                color = cs.onSurface,
            )
            Spacer(Modifier.width(12.dp))
            if (cancelHinted) {
                Text(
                    text = stringResource(R.string.voice_action_cancel),
                    style = MaterialTheme.typography.labelMedium,
                    color = danger,
                    modifier = Modifier.weight(1f),
                )
            } else {
                WaveformLive(
                    history = history,
                    color = cs.primary,
                    modifier = Modifier.weight(1f).height(28.dp),
                )
            }
        }
    }
}

/**
 * Push-to-talk mic button. Driven by a single pointer gesture:
 *
 *  - DOWN  → [onPressStart] (or [onRequestPermission] if RECORD_AUDIO isn't granted yet)
 *  - DRAG  → emits [onCancelHintChanged] when the finger crosses the cancel threshold
 *  - UP    → [onReleaseCancel] if the user was in the cancel zone, [onReleaseStop] otherwise
 *
 * The button visually grows + reddens while recording so the user can see the active state.
 */
@Composable
internal fun MicButton(
    isRecording: Boolean,
    cancelHinted: Boolean,
    permissionGranted: Boolean,
    /**
     * Round 48 — this 1:1 thread encrypts: the idle mic circle is
     * the theme blue; in a plain thread it is the plain green
     * (`#3BA803`), like the send circle. Recording/cancel stay red.
     */
    isEncrypted: Boolean = false,
    onRequestPermission: () -> Unit,
    onPressStart: () -> Unit,
    onReleaseStop: () -> Unit,
    onReleaseCancel: () -> Unit,
    onCancelHintChanged: (Boolean) -> Unit,
) {
    val density = LocalDensity.current
    val cancelThresholdPx = with(density) { CANCEL_THRESHOLD_DP.toPx() }
    val danger = BrandDanger

    // Round 20 — the idle tile is [brandBlue] (fixed brand blue, or the
    // wallpaper `primary` when dynamic colours are on) with [onBrandBlue]
    // content; the recording/cancel states stay the danger red with white.
    // Round 48 — in a plain thread the idle tile is the plain green
    // instead (the same signal as the send circle and the outgoing
    // bubbles); recording/cancel are untouched.
    val buttonColors = resolveComposerButtonColors(
        encrypted = isEncrypted,
        defaultBlue = brandBlue(),
        defaultBluePressed = brandBluePressed(),
        onDefaultBlue = onBrandBlue(),
    )
    val containerColor = when {
        cancelHinted -> danger
        isRecording -> danger
        else -> buttonColors.background
    }
    val contentColor = if (cancelHinted || isRecording) Color.White else buttonColors.content

    val pushToTalk = Modifier.pointerInput(permissionGranted) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!permissionGranted) {
                onRequestPermission()
                down.consume()
                return@awaitEachGesture
            }
            onPressStart()
            down.consume()
            var inCancelZone = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull() ?: continue
                if (!change.pressed) {
                    if (inCancelZone) onReleaseCancel() else onReleaseStop()
                    return@awaitEachGesture
                }
                val dragX = change.position.x - down.position.x
                val newInCancelZone = dragX < -cancelThresholdPx
                if (newInCancelZone != inCancelZone) {
                    inCancelZone = newInCancelZone
                    onCancelHintChanged(inCancelZone)
                }
                change.consume()
            }
            @Suppress("UNREACHABLE_CODE")
            Unit
        }
    }

    // Relay UI refresh: a 48dp circle with Kristin's white mic — the same height
    // as the composer pill, matching the send circle (round 48 — blue when this
    // thread encrypts, the plain green when it does not). While recording it
    // grows to 56dp and turns red, as before.
    // Phase 8 — TalkBack : le geste press-and-hold (`pointerInput`) n'expose aucune
    // action d'accessibilité — un utilisateur TalkBack entendait « Enregistrer un
    // message vocal » sans pouvoir le déclencher. La sémantique ci-dessous donne au
    // bouton un rôle + une description + un `onClick` (tap = démarrer / arrêter,
    // l'équivalent accessibilité du maintien) ; l'activation tactile ne change pas.
    val micDescription = stringResource(
        if (isRecording) R.string.voice_action_stop else R.string.voice_action_record,
    )
    Box(
        modifier = Modifier
            .size(if (isRecording) 56.dp else 48.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = micDescription
                role = Role.Button
                onClick {
                    if (!permissionGranted) {
                        onRequestPermission()
                    } else if (isRecording) {
                        onReleaseStop()
                    } else {
                        onPressStart()
                    }
                    true
                }
            }
            .then(pushToTalk),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(if (isRecording) 56.dp else 48.dp)
                .clip(CircleShape)
                .background(containerColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_mic_outline),
                contentDescription = null,
                tint = contentColor,
                // Round 4 — 24dp in both states (was 20dp idle): the mic glyph now
                // matches the other composer icons and the send arrow at 24dp, so
                // the whole row reads at one visual weight. The tile stays 48dp.
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

internal val CANCEL_THRESHOLD_DP = 96.dp

/** Preview strip: play/pause, scrubber + duration, discard + send. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReviewingMode(
    durationMs: Long,
    playback: VoicePlaybackController.PlaybackState,
    isSending: Boolean,
    /**
     * Round 48 — this 1:1 thread encrypts: the send tile is the
     * theme blue; in a plain thread it is the plain green
     * (`#3BA803`), like the composer send circle — the clip goes
     * out plain there too.
     */
    isEncrypted: Boolean = false,
    onTogglePlay: () -> Unit,
    onSeek: (Int) -> Unit,
    onDiscard: () -> Unit,
    onSend: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // Trust the controller's duration when available (the encoded clip's actual duration may
    // differ slightly from the wall-clock recording time we captured in the ViewModel).
    val totalMs = playback.durationMs.takeIf { it > 0 } ?: durationMs.toInt()
    val positionMs = playback.positionMs.coerceAtMost(totalMs)
    val sliderValue by remember(positionMs, totalMs) {
        derivedStateOf { if (totalMs <= 0) 0f else positionMs.toFloat() / totalMs }
    }
    // Round 13 — the play disc and the filled progress share the bright
    // `onSurface` tone (white in dark mode, black in light mode), matching the
    // reference screenshot; the unfilled track is the muted
    // `secondaryContainer` (#3D4758 in dark mode, as measured in the shot).
    val controlColor = cs.onSurface
    // Round 13 — tap/drag-to-seek on the thumbless bar: the same gesture shape
    // as the voice bubbles' waveform (`awaitEachGesture` + `awaitFirstDown`,
    // then a drag loop until the finger lifts).
    val canSeek = !isSending && totalMs > 0
    val seekGesture = Modifier.pointerInput(canSeek, totalMs) {
        if (!canSeek) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            onSeek(((down.position.x / size.width).coerceIn(0f, 1f) * totalMs).toInt())
            down.consume()
            var dragging = true
            while (dragging) {
                val event = awaitPointerEvent()
                val move = event.changes.firstOrNull()
                if (move == null || !move.pressed) {
                    dragging = false
                } else {
                    onSeek(((move.position.x / size.width).coerceIn(0f, 1f) * totalMs).toInt())
                    move.consume()
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Round 13 — bright X (was the muted `onSurfaceVariant`).
        IconButton(onClick = onDiscard, enabled = !isSending) {
            Icon(
                Icons.Outlined.Close,
                contentDescription = stringResource(R.string.voice_action_discard),
                tint = cs.onSurface,
            )
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(cs.surfaceVariant)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Round 13 — Kristin's voice-message play disc (`ic_play_circle`),
            // the same disc the sent voice bubbles use, sized to the reference
            // screenshot: the disc is about two thirds of the 48dp pill height
            // (~32dp, the same proportion as in the voice bubbles), so it sits
            // with breathing room instead of flush. 48dp touch target, 32dp
            // visible disc in both states so the button never grows when
            // playback starts. Playing uses the AudioMessageBubble treatment: a
            // solid disc carrying two pause bars in the pill colour.
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(enabled = !isSending, onClick = onTogglePlay)
                    .semantics { role = Role.Button },
                contentAlignment = Alignment.Center,
            ) {
                if (playback.isPlaying) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(controlColor),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Pause,
                            contentDescription = stringResource(R.string.voice_action_pause),
                            tint = cs.surfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_play_circle),
                        contentDescription = stringResource(R.string.voice_action_play),
                        tint = controlColor,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            // Round 13 — thumbless progress bar: a fully-rounded track, bright
            // filled portion + muted `secondaryContainer` remainder. The track
            // clips the filled portion, so the filled/unfilled boundary stays a
            // clean vertical line and the outer ends stay rounded. Tap/drag
            // seeks (same gesture as the voice bubbles' waveform).
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(12.dp)
                    .clip(RoundedCornerShape(50))
                    .background(cs.secondaryContainer)
                    .then(seekGesture)
                    .semantics {
                        progressBarRangeInfo = ProgressBarRangeInfo(
                            sliderValue.coerceIn(0f, 1f),
                            0f..1f,
                        )
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(sliderValue.coerceIn(0f, 1f))
                        .height(12.dp)
                        .background(controlColor),
                )
            }
            Spacer(Modifier.width(12.dp))
            // Round 18 — the timer matches the bubble timestamps: the same
            // 12sp [RelayText.BubbleMeta] in the same muted tone, fixed
            // against the message-text scale and the system font scale
            // (see [BubbleTimestamp]). It was `labelLarge` (14sp) in
            // bright `onSurface`, which read bigger and bolder than any
            // other timestamp in the thread.
            FixedTypeSize {
                Text(
                    text = formatDuration(
                        if (positionMs > 0) positionMs.toLong() else totalMs.toLong(),
                    ),
                    style = RelayText.BubbleMeta,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        if (isSending) {
            Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
            }
        } else {
            // Round 18 — fixed brand blue, like the composer send button
            // ([SendCircleButton]): `cs.primary` is the LIGHTENED `#7AA0F5`
            // in the dark scheme, so the tile rendered pale blue with a
            // dark-navy arrow instead of the brand blue with a white arrow
            // Kristin asked for. Round 20 — [brandBlue] / [onBrandBlue] keep
            // that fixed pair when dynamic colours are off, and follow the
            // wallpaper pair when they are on. Round 48 — in a plain
            // thread the tile is the plain green instead, like the
            // composer send circle.
            val buttonColors = resolveComposerButtonColors(
                encrypted = isEncrypted,
                defaultBlue = brandBlue(),
                defaultBluePressed = brandBluePressed(),
                onDefaultBlue = onBrandBlue(),
            )
            FilledIconButton(
                onClick = onSend,
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = buttonColors.background,
                    contentColor = buttonColors.content,
                ),
            ) {
                Icon(
                    Icons.AutoMirrored.Outlined.Send,
                    contentDescription = stringResource(R.string.voice_action_send),
                )
            }
        }
    }
}

/**
 * Live waveform: draws [WAVE_BARS] vertical bars whose heights are derived from the rolling
 * amplitude history. Older samples scroll out on the left, newest on the right.
 */
@Composable
internal fun WaveformLive(
    history: List<Int>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (history.isEmpty()) return@Canvas
        drawBars(history, color)
    }
}

internal fun DrawScope.drawBars(history: List<Int>, color: Color) {
    val n = WAVE_BARS
    val gap = 2f
    val barWidth = (size.width - gap * (n - 1)) / n
    val maxAmp = 32_767f
    // Pad the front so brand-new recordings start aligned to the right.
    val padding = (n - history.size).coerceAtLeast(0)
    for (i in 0 until n) {
        val sample = if (i < padding) 0 else history[i - padding]
        val norm = (sample.toFloat() / maxAmp).coerceIn(0f, 1f)
        val h = max(4f, norm * size.height)
        val x = i * (barWidth + gap)
        val top = (size.height - h) / 2f
        drawRoundRect(
            color = color,
            topLeft = Offset(x, top),
            size = Size(barWidth, h),
            cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
        )
    }
}

/** Formats a duration in ms as `m:ss`. */
internal fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

internal const val WAVE_BARS: Int = 28

// ============================================================================================
//  Thread layout helpers — burst grouping + date dividers
// ============================================================================================

/** Max gap (ms) between two messages of the same sender to count as one burst. */
internal const val BURST_GAP_MS: Long = 60_000L

/** Delay before retrying the thread search focus request (see `ThreadScreen`). */
internal const val THREAD_SEARCH_FOCUS_RETRY_MS: Long = 100L

/**
 * Feedback round 8 — idle delay before the floating sticky date pill slides
 * away after scrolling stops: the pill floats only while the list is
 * scrolling, then hides a split second after the last scroll movement, so
 * it never sits on the thread while the user is reading.
 */
internal const val STICKY_DATE_HIDE_DELAY_MS: Long = 1_000L

/**
 * Feedback round 5 — auto-load older messages when the first visible message
 * is within this many items of the top of the loaded window. 5 gives a
 * 200 ms Room load time to land before the user reaches the top, without
 * firing loads the user never scrolls near.
 */
internal const val AUTO_LOAD_TOP_THRESHOLD: Int = 5

/** How long a genuine older-page load runs before its pill shows. */
internal const val LOADING_OLDER_PILL_DELAY_MS: Long = 250L

/**
 * Settle time after the first window lands before media
 * placement animation arms (stack joins). Entry placement is
 * instant; without this the async window load springs visible
 * stickers/photos up into place (Kristin 2026-12-26).
 */
internal const val MEDIA_PLACEMENT_ARM_DELAY_MS: Long = 800L

/**
 * Phase 1 of a stack expansion: the scroll that slides the
 * top photo under the header, before the members spill out
 * below it (Kristin 2026-12-03 — both at once flashed).
 */
internal const val EXPAND_PHASE_ONE_MS: Long = 450L

/**
 * Frames the expansion anchor stays alive after the spill
 * settles, absorbing the reveal modifiers dropping
 * (Kristin 2026-12-07 group jump-up).
 */
internal const val EXPAND_SETTLE_FRAMES: Int = 3

/** True when [a] and [b] fall on the same calendar day. */
internal fun sameDay(a: Long, b: Long): Boolean {
    val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
    val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
    return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) &&
        ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
}

/**
 * Round 54 — day-separator labels, one per message (`null` = no separator):
 * the label for a day is attached to the FIRST message of that day (the
 * oldest message whose calendar day differs from its predecessor's), and the
 * label text is computed from THAT message's own date — never the previous
 * message's, which would have labelled a morning message "Yesterday".
 *
 * Pure Kotlin (no Android APIs beyond [java.util.Calendar], which the plain
 * JVM provides): the label text itself comes from [labelFor] so the
 * function stays testable on the plain JVM — [com.relay.sms.ui.util.ChatFormatters]
 * cannot be constructed there (its init touches `android.text.format.DateFormat`).
 * See [ThreadDaySeparatorTest]: 7:17 PM day N, 6:33 AM day N+1 → a separator
 * on the 6:33 AM message, labelled from its own date.
 *
 * The placement of the pill relative to its bubble is NOT covered here — it
 * is a layout property of [ThreadMessageItem] (round 54: its roots must sit
 * in a [Column], see there), which no plain-JVM test can observe.
 */
internal fun computeDaySeparatorLabels(
    messages: List<Message>,
    hiddenIds: Set<Long> = emptySet(),
    labelFor: (timestampMillis: Long) -> String,
): List<String?> {
    var prevVisible: Message? = null
    return messages.map { msg ->
        if (msg.id in hiddenIds) {
            null
        } else {
            val label = if (prevVisible == null ||
                !sameDay(prevVisible.date, msg.date)
            ) {
                labelFor(msg.date)
            } else {
                null
            }
            prevVisible = msg
            label
        }
    }
}

/**
 * Feedback round 4 — one timestamp per same-sender run, on its LAST message.
 *
 * The time shows on message M when M is the last message of its same-sender
 * run: the next message in the thread is from a different sender, or M is the
 * last message in the thread. A run of length 1 (senders alternating) shows the
 * time on every message.
 *
 * A run breaks on direction change, sender change, day change, AND a wait
 * longer than [BURST_GAP_MS] — the same join rule as the shape burst
 * ([computeBurstPosition]) and the sender-run start ([isFirstOfSenderRun]):
 * `M` ends its run exactly when `next` starts a new one, so this is the
 * one-line form `next == null || isFirstOfSenderRun(msg, next)`. The
 * round-4 "waits do NOT split a run" decision is gone for timestamps:
 * Kristin's evening of outgoing messages 8 hours apart showed a time
 * only on the last one, because the whole evening was one run under
 * the old rule. A burst typed inside a minute still shows one
 * timestamp, on its last message — the gap split only bites past 60s.
 *
 * Sender here is the direction ([Message.isOutgoing]) AND the canonical
 * address: in a 1:1 thread direction IS the sender, so the address clause
 * changes nothing there. In a group thread, consecutive incoming messages
 * from two different people end each other's run (round 73: Kristin
 * reported incoming group messages showing no timestamp at all — the
 * direction-only rule merged the whole incoming stretch into one run),
 * so each sender's last bubble carries its time — the same run rule the
 * group avatar ([isLastOfGroupSenderRun]) uses. The same number in +1 /
 * no-+1 form is one sender ([String.canonicalPhone]). The bubble shape
 * ([computeBurstPosition]) deliberately stays direction-based, and the
 * avatar rule ([isLastOfGroupSenderRun]) deliberately has NO gap split.
 */
internal fun isLastOfSenderRun(
    msg: com.relay.sms.domain.model.Message,
    next: com.relay.sms.domain.model.Message?,
): Boolean = next == null || isFirstOfSenderRun(msg, next)

/**
 * Round 73 — is this message the LAST bubble of its sender's run
 * in a group (for the sender avatar)? The avatar marks the run's
 * end: it shows when the next message is from a different sender
 * (canonical address — the same number in +1 / no-+1 form is one
 * sender, as in [isFirstOfSenderRun]), or this is the last message
 * in the thread. Unlike [isFirstOfSenderRun] there is no burst-gap
 * or day split — a gap alone never inserts another sender's bubble,
 * so the earlier bubble is still mid-run. A direction change DOES
 * end the run, as in [isLastOfSenderRun]: an own reply is not the
 * same sender, whatever address its row carries — an imported
 * outgoing group MMS stores the first TO recipient as its address,
 * so when that recipient is the sender above, the address alone
 * reads as one run and her last bubble lost its avatar.
 */
internal fun isLastOfGroupSenderRun(
    msg: com.relay.sms.domain.model.Message,
    next: com.relay.sms.domain.model.Message?,
): Boolean = next == null ||
    next.isOutgoing != msg.isOutgoing ||
    next.address.canonicalPhone() != msg.address.canonicalPhone()

/**
 * Feedback round 4 — the delivery status ("Sent" / "Delivered" / …) is shown
 * independently of the timestamp rule: it belongs on the last outgoing message
 * of a run, so a delivered message can say "Delivered" even when its timestamp
 * is suppressed. (Before, the status label only rendered where the timestamp
 * did, so a burst hid every "Delivered" except on the timestamped message —
 * and the timestamped message is usually the newest, whose delivery report
 * hasn't landed yet, so the thread showed "Sent" and never "Delivered".)
 */
internal fun isLastOutgoingOfRun(
    msg: com.relay.sms.domain.model.Message,
    next: com.relay.sms.domain.model.Message?,
): Boolean = msg.isOutgoing && (next == null || !next.isOutgoing)

/**
 * The `animateScrollToItem` offset that lands a stack leader's
 * top just under the header in the REVERSED thread list.
 * Offsets measure from the padded start edge (the screen
 * bottom, inset by [bottomContentPaddingPx] — the composer
 * reserve): at offset 0 the item's bottom sits that padding
 * above the viewport bottom. Wanting the item's top at
 * [topBarHeightPx] from the viewport top puts its bottom
 * `viewportHeightPx - topBarHeightPx - leaderSizePx` above
 * the bottom, hence the offset below. Omitting the padding
 * term landed the photo behind the header by the composer
 * reserve (Kristin 2026-12-03).
 */
internal fun expansionScrollOffsetPx(
    topBarHeightPx: Int,
    bottomContentPaddingPx: Int,
    leaderSizePx: Int,
    viewportHeightPx: Int,
): Int = bottomContentPaddingPx + topBarHeightPx + leaderSizePx -
    viewportHeightPx

/**
 * Decides where a message sits inside its burst (a run of consecutive messages from the same
 * sender, within [BURST_GAP_MS] of one another, not crossing a calendar day).
 *
 *  - Solo: stands alone
 *  - First: joined by the next message
 *  - Middle: joined on both sides
 *  - Last: joined by the previous message only
 *
 * The bubble shape function in [MessageBubble] keys off this so a series of bubbles flattens
 * into a single stack visually.
 */
internal fun computeBurstPosition(
    prev: com.relay.sms.domain.model.Message?,
    current: com.relay.sms.domain.model.Message,
    next: com.relay.sms.domain.model.Message?,
): BurstPosition {
    val joinsBefore = prev != null &&
        prev.isOutgoing == current.isOutgoing &&
        sameDay(prev.date, current.date) &&
        current.date - prev.date <= BURST_GAP_MS
    val joinsAfter = next != null &&
        next.isOutgoing == current.isOutgoing &&
        sameDay(current.date, next.date) &&
        next.date - current.date <= BURST_GAP_MS
    return when {
        !joinsBefore && !joinsAfter -> BurstPosition.Solo
        !joinsBefore && joinsAfter -> BurstPosition.First
        joinsBefore && joinsAfter -> BurstPosition.Middle
        else -> BurstPosition.Last
    }
}

/**
 * Round 61 — does this message start a new SENDER run (for the group sender
 * label only)? [computeBurstPosition] groups by direction, so consecutive
 * incoming messages from two different people are one burst and only its
 * first bubble gets a label — on a receiving phone the thread then reads as
 * if one person wrote everything (round-60 device test: "Right" looked like
 * Kristin's, "Yay!" had no name). A message starts a sender run when the
 * previous message is from a different sender (canonical address — the same
 * number in +1 / no-+1 form is one sender), a different direction, another
 * day, or outside [BURST_GAP_MS]: the same join rule as the shape burst,
 * plus the address. Outgoing messages all carry the same (own) address, so
 * the user's own runs behave exactly as before. This gates the LABEL only —
 * and the timestamp rule ([isLastOfSenderRun]) is this same join rule in
 * forward form (`next == null || isFirstOfSenderRun(msg, next)`), so a
 * label start and a timestamp end agree. The bubble shape
 * ([computeBurstPosition]) deliberately stays direction-based, and the
 * group avatar rule ([isLastOfGroupSenderRun]) deliberately has no gap
 * or day split.
 */
internal fun isFirstOfSenderRun(
    prev: com.relay.sms.domain.model.Message?,
    current: com.relay.sms.domain.model.Message,
): Boolean {
    if (prev == null) return true
    return prev.address.canonicalPhone() != current.address.canonicalPhone() ||
        prev.isOutgoing != current.isOutgoing ||
        !sameDay(prev.date, current.date) ||
        current.date - prev.date > BURST_GAP_MS
}

/**
 * Centered day pill between bursts on the very first message and on every day boundary.
 * Relay UI refresh: a quiet pill on the surface fill, 13sp secondary text, generous
 * vertical air — no dividers above or below.
 */
@Composable
internal fun DateSeparator(label: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DatePill(label = label)
    }
}

/**
 * Feedback round 8 — the floating sticky date pill, extracted so
 * [AnimatedVisibility] resolves to its plain overload: called inline from
 * the thread's `Column` it would resolve to the `ColumnScope` overload
 * (which cannot run inside the overlay `Box`) and fail to compile. The
 * pill slides in from the top while scrolling and slides back up out of
 * view shortly after scrolling stops (see [showStickyDate]).
 */
@Composable
internal fun StickyDatePill(
    label: String?,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(RelayMotion.fastSpatial()) { -it } +
            fadeIn(RelayMotion.fastEffects()),
        exit = slideOutVertically(RelayMotion.fastSpatial()) { -it } +
            fadeOut(RelayMotion.fastEffects()),
        modifier = modifier,
    ) {
        label?.let { DatePill(label = it) }
    }
}

/**
 * Feedback round 7 — the day pill itself, shared by the inline [DateSeparator]
 * and the floating sticky date header: one styling, so the two can never drift
 * apart. Quiet pill on the surface fill, 13sp secondary text.
 */
@Composable
internal fun DatePill(
    label: String,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(cs.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        // Phase 8 — le libellé est du méta-texte de mise en page, fixe (voir
        // [FixedTypeSize]), comme l'heure des bulles.
        FixedTypeSize {
            Text(
                text = label,
                style = RelayText.SystemNote,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
//  Snackbar variant — extracted to shared `ui.components.RelaySnackbar` in
//  v1.9.0 for re-use by all screens (Settings, Backup, SafetyCallSetup…).
//  Local copies removed ; this file now imports from there.
// ─────────────────────────────────────────────────────────────────────────────

// ============================================================================
// v1.18.0 — Refactor ThreadScreen : extraction du dispatcher LazyColumn item en
// `ThreadMessageItem` private @Composable. Avant : 140 lignes inline avec ~15
// captures locales (state setters + lambdas + VM refs), fonction principale
// `ThreadScreen` atteignait ~850 lignes. Bénéfice : lisibilité + recompositions
// Compose mieux scopées (chaque item ne re-compose que sur changement de SON
// state, pas sur recomposition globale du parent).
// ============================================================================

/**
 * Bundle des callbacks transmis à [ThreadMessageItem]. Annoté `@Stable` : Compose peut
 * skipper la recomposition de l'item quand la référence d'instance ne change pas. Le parent
 * (`ThreadScreen`) crée l'instance UNE SEULE FOIS via `remember(viewModel, snackbarHost, ...)`
 * — donc référence stable sur toute la vie de la composition. Les setters de state Compose
 * (`pendingDelete = msg`, `pickingReactionFor = msg.id`, …) sont capturés au moment de la
 * création des lambdas et restent fonctionnels via le delegate `var by remember`.
 *
 * Pas de `data class` (ByteArray-equivalent : les lambdas n'ont pas d'`equals` content-based,
 * data class générerait un `equals` par référence — fragile). Class simple suffisante.
 */
@androidx.compose.runtime.Stable
/** Receiving-card expiry, mirroring StickerPackBubble's. */
internal const val CHUNKED_RECEIVING_EXPIRY_MS = 24L * 60 * 60 * 1000

/** Aggregate chunk progress for a collapsed HD image stack. */
internal data class ChunkedGroupProgress(
    val parts: Int,
    val total: Int,
    val transferBytes: com.relay.sms.stickers.HdTransferBytes,
    val incoming: Boolean,
    val frontPreview: java.io.File?,
    val frontThumb: java.io.File? = null,
    /** Newest member's preview/thumb: the peek card. */
    val backPreview: java.io.File? = null,
    val backThumb: java.io.File? = null,
    /** Every member transfer complete (stack renders, no loader). */
    val complete: Boolean,
    /**
     * Every incomplete member is an expired receiving card (>24 h
     * without a new chunk): the collapsed group hides like the
     * individual cards do, instead of showing a loader forever.
     */
    val expired: Boolean,
    /** Member leader message ids + transfer ids, for whole-group delete. */
    val members: List<Pair<Long, Set<String>>>,
    /** Cancel requests for the incomplete members only. */
    val cancelRequests:
    List<com.relay.sms.stickers.ChunkedTransferCancelRequest> = emptyList(),
    /** Last member transfer's last chunk: the card's time/status. */
    val lastMessage: Message,
)

@Suppress("LongParameterList")
internal class ThreadMessageItemActions(
    val onTogglePlayback: (com.relay.sms.domain.model.Attachment) -> Unit,
    // Position en millisecondes ; aligné sur la signature [ThreadViewModel.seekPlaybackTo].
    val onSeekPlayback: (Int) -> Unit,
    /**
     * Round 48 — the two-arg playback toggle (`key`, `uri`) for
     * encrypted voice notes: the key is the attachment's
     * `localUri` (the ciphertext path — the stable identity),
     * the URI is the decrypted playback file. The one-arg
     * toggle couples key + URI from a single attachment and
     * cannot express that split.
     */
    val onTogglePlaybackAt: (String, android.net.Uri) -> Unit,
    /** Tap sur bulle FAILED — l'action interne distingue WATCHDOG_TIMEOUT vs SYNCHRONOUS. */
    val onTapFailed: (Message) -> Unit,
    val onDelete: (Message) -> Unit,
    /** Delete a chunked HD/sticker leader with its UI-known transfer ids. */
    val onDeleteChunked: (Message, Set<String>) -> Unit = { msg, _ -> onDelete(msg) },
    /** Delete a whole collapsed HD group (member leaders + transfer ids). */
    val onDeleteChunkedGroup: (Message, List<Pair<Long, Set<String>>>) -> Unit =
        { msg, _ -> onDelete(msg) },
    /** E2E edit/delete — open the composer edit session for this message. */
    val onEdit: (Message) -> Unit = {},
    val onReply: (Message) -> Unit,
    val onReact: (Long) -> Unit,
    /** Round 12 — quick-reaction bar: sends [String] emoji for [Long] message id at once. */
    val onQuickReact: (Long, String?) -> Unit,
    val onForward: (Message) -> Unit,
    val onTranslate: (Message) -> Unit,
    val onCopy: (Message) -> Unit,
    /** Feedback round 5 — bascule « épingler » (un seul message épinglé par fil). */
    val onTogglePin: (Message) -> Unit,
    val onPhoneClick: (String) -> Unit,
    /** Round 53 — smart-action tap (email, address, date/time, tracking). */
    val onSmartAction: (SmartAction) -> Unit,
    /**
     * E2E — a key-change notice tap: opens the safety-number
     * verification sheet for this thread's peer.
     */
    val onE2eNoticeVerify: () -> Unit,
    /** Re-send a stalled chunked HD/sticker transfer from its preview copy. */
    val onRetryChunkedTransfer: (String, String, Boolean) -> Unit = { _, _, _ -> },
    /** Cancel in-flight chunked transfers (one card or a whole stack). */
    val onCancelChunkedTransfers:
    (List<com.relay.sms.stickers.ChunkedTransferCancelRequest>) -> Unit = {},
    /** Multi-select: menu Select on this visible bubble id. */
    val onStartSelection: (Long) -> Unit = {},
    /** Multi-select: tap toggles this visible bubble id. */
    val onToggleSelection: (Long) -> Unit = {},
)

/**
 * Item renderer de la LazyColumn thread. Dispatch sur 3 sous-Composables selon le type :
 * audio → [AudioMessageBubble], image/video/file → [MediaAttachmentBubble], sinon
 * [MessageBubble] texte. Calcule les valeurs dérivées (showTimestamp, burstPosition,
 * senderLabel) localement pour minimiser la surface d'API.
 *
 * **Compose recomposition** : grâce à `@Stable ThreadMessageItemActions`, l'item ne recompose
 * que si :
 *   - le `msg` change (nouvelle instance Message via Room Flow)
 *   - les voisins `prev`/`next` changent (insert/delete devant)
 *   - `playbackProvider` re-évalué (mais c'est une `() -> PlaybackState` lambda stable,
 *     délibérément lambda et pas value pour qu'AudioMessageBubble re-lise via derivedStateOf
 *     uniquement quand SA propre bulle joue — pas toutes les bulles à chaque tick 5 Hz)
 *   - le `daySeparatorLabel` change (rare, dépend du jour de la date du message)
 *
 * Reads localisés à l'instance : `conversationDisplayName`, `bubbleColorArgb`,
 * `smishingReasons`, `simLabel` sont passés comme valeurs ; pas de capture du `state` global au
 * parent. `simLabel` (String `@Stable`) est dérivé de `msg.subId` côté parent — déjà couvert par
 * le trigger `msg`.
 *
 * Round 71 — the 20th parameter ([senderAvatar]) trips the Detekt
 * long-parameter-list threshold, suppressed like the bubbles.
 */

/** Collapsed photo stack branches (chunked card / stack bubble / expired). */
@Suppress("LongParameterList")
@Composable
internal fun CollapsedImageGroupBranch(
    msg: Message,
    imageGroup: ImageGroup,
    chunkedGroupProgress: ChunkedGroupProgress?,
    nextAfterImageGroup: Message?,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    bubbleColorArgb: Int?,
    actions: ThreadMessageItemActions,
    gatedOnDelete: (() -> Unit)?,
    gatedOnReply: (() -> Unit)?,
    gatedOnReact: (() -> Unit)?,
    gatedQuickReactions: com.relay.sms.ui.components.QuickReactionConfig?,
    gatedOnForward: (() -> Unit)?,
    gatedToggles: BubbleMenuToggles?,
    onExpandImageGroup: (Long) -> Unit,
    stackArrivalKey: Int,
) {
    when {
        chunkedGroupProgress != null &&
            !chunkedGroupProgress.complete &&
            chunkedGroupProgress.expired -> Unit
        chunkedGroupProgress != null &&
            !chunkedGroupProgress.complete -> {
            com.relay.sms.stickers.ChunkedGroupCard(
                parts = chunkedGroupProgress.parts,
                total = chunkedGroupProgress.total,
                incoming = chunkedGroupProgress.incoming,
                imageCount = imageGroup.imageCount,
                frontPreview = chunkedGroupProgress.frontPreview,
                frontThumb = chunkedGroupProgress.frontThumb,
                backPreview = chunkedGroupProgress.backPreview,
                backThumb = chunkedGroupProgress.backThumb,
                arrivalKey = stackArrivalKey,
                isIncomingGroup = isIncomingGroup,
                transferBytes = chunkedGroupProgress.transferBytes,
                onExpand = { onExpandImageGroup(imageGroup.key) },
                reactionEmoji = imageGroup.first.reactionEmoji,
                reactionIsOwn = imageGroup.first.reactionIsOwn,
                senderAvatar = senderAvatar,
                onReply = gatedOnReply,
                onReact = gatedOnReact,
                quickReactions = gatedQuickReactions,
                onForward = gatedOnForward,
                toggles = gatedToggles,
                // E2E edit/delete — group delete is wired on a
                // linked device too (each leader deletes on the
                // hub; its broadcasts remove the rows here).
                onDeleteGroup = {
                    actions.onDeleteChunkedGroup(
                        msg,
                        chunkedGroupProgress.members,
                    )
                },
                onCancelGroup = if (
                    chunkedGroupProgress.cancelRequests.isEmpty()
                ) {
                    null
                } else {
                    {
                        actions.onCancelChunkedTransfers(
                            chunkedGroupProgress.cancelRequests,
                        )
                    }
                },
            )
        }
        else -> {
            ImageGroupStackBubble(
                // The display copy rides along so a
                // live Read on the first member shows
                // on the stack like on its bubble.
                members = imageGroup.members.map { member ->
                    // Live fields from msg, but keep the
                    // member's EFFECTIVE attachment: for
                    // an HD group that is the reassembled
                    // cache photo, while msg's own row is
                    // a raw chunk part Coil cannot decode
                    // (front card grey/invisible, Kristin
                    // 2026-12-04).
                    if (member.id == msg.id) {
                        msg.copy(attachments = member.attachments)
                    } else {
                        member
                    }
                },
                imageCount = imageGroup.imageCount,
                showTimestamp = imageGroupShowTimestamp(
                    imageGroup,
                    nextAfterImageGroup,
                ),
                showStatus = imageGroupShowStatus(
                    imageGroup,
                    nextAfterImageGroup,
                ),
                senderLabel = senderLabel,
                senderAvatar = senderAvatar,
                isIncomingGroup = isIncomingGroup,
                customBubbleColorArgb = bubbleColorArgb,
                onExpand = { onExpandImageGroup(imageGroup.key) },
                onDelete = if (
                    chunkedGroupProgress?.members?.isNotEmpty() == true
                ) {
                    {
                        actions.onDeleteChunkedGroup(
                            msg,
                            chunkedGroupProgress.members,
                        )
                    }
                } else {
                    gatedOnDelete
                },
                onReply = gatedOnReply,
                onReact = gatedOnReact,
                quickReactions = gatedQuickReactions,
                onForward = gatedOnForward,
                toggles = gatedToggles,
                onPhoneClick = actions.onPhoneClick,
                arrivalKey = stackArrivalKey,
                // Received encrypted photos: decrypted models,
                // never the ciphertext URI (Kristin 2026-12-27).
                previewOverrides = rememberEncryptedStackOverrides(
                    imageGroup.members,
                ),
            )
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
internal fun ThreadMessageItem(
    modifier: Modifier = Modifier,
    msg: Message,
    prev: Message?,
    next: Message?,
    daySeparatorLabel: String?,
    conversationDisplayName: String?,
    /** Relay — `true` si le fil est un groupe : seul ce cas montre l'étiquette. */
    isGroup: Boolean = false,
    linkPreviewsEnabled: Boolean = true,
    /**
     * Round 71 — the sender's avatar for this message in a GROUP
     * (see [GroupMessageAvatar]): the bubbles draw it at the
     * bottom-start corner. `null` in 1:1 threads and on outgoing
     * messages — the caller resolves it from the member maps.
     */
    senderAvatar: GroupMessageAvatar? = null,
    bubbleColorArgb: Int?,
    smishingReasons: List<com.relay.sms.domain.smishing.SmishingReason>,
    playbackProvider: () -> com.relay.sms.data.voice.VoicePlaybackController.PlaybackState,
    repliedToPreview: ReplyQuotePreview?,
    /**
     * Round 72 — tap-to-jump for reply quotes: the quote is
     * its own tappable region; tapping it jumps to the quoted
     * message. The callback receives the QUOTED message id
     * ([Message.replyToMessageId]); null = the quote is not
     * tappable (the pre-round-72 behaviour). The jump itself
     * is a graceful no-op when the target is gone.
     */
    onQuoteClick: ((Long) -> Unit)? = null,
    /**
     * v1.22.0 (double SIM) — libellé court de la SIM d'arrivée de ce message (ex. "SIM 2",
     * "POST", nom donné par l'user). `null` sur mono-SIM / permission absente / message sans
     * `sub_id` : aucun tag n'est alors ajouté. Résolu par le parent via [rememberSimLabeler].
     */
    simLabel: String? = null,
    /**
     * Feedback round 5 — thread search highlight for this message's body /
     * caption: every occurrence of the query, and whether the search is
     * currently sitting on this message. Empty by default: no search, no
     * highlight.
     */
    searchHighlight: SearchHighlight = SearchHighlight(),
    /** Feedback round 5 — ce message est l'épinglé du fil (menu « Désépingler »). */
    isPinnedMessage: Boolean = false,
    /**
     * Round 72 — tap-to-jump flash: true while this message is
     * the quote-jump (or pin-jump) landing spot. The bubble
     * itself rings with the desktop-style fading brand border
     * (see [jumpHighlightRing]); the item only carries the
     * flag down to the bubbles through
     * [LocalJumpHighlightAlpha].
     */
    isJumpHighlighted: Boolean = false,
    /** Round 12 — recent reaction emojis for the quick-reaction bar. */
    recentReactions: List<String> = emptyList(),
    actions: ThreadMessageItemActions,
    /**
     * Client mode C2 — the thread is read-only: reply / react /
     * forward / pin / delete are hub-side in C2, so the bubbles get
     * `null` for those actions (null = no menu item, no quick bar)
     * while Copy, Translate, playback and phone-click stay wired.
     */
    isClientMode: Boolean = false,
    /**
     * Client mode C5 — the attachment download states for this
     * thread's bubbles, keyed by local attachment id. Empty in hub
     * mode; the bubbles render as before.
     */
    downloadStates: Map<Long, com.relay.sms.sync.client.ClientDownloadState> = emptyMap(),
    /**
     * Client mode C5 — asks the downloader for an attachment's bytes
     * (tap-to-download / tap-to-retry). The item gates it on
     * [isClientMode]: null in hub mode, so the bubbles never ask.
     */
    onRequestDownload: ((Long) -> Unit)? = null,
    /**
     * E2E — the notices dated at or before this message, rendered
     * above its bubble like the day separator, with the contact
     * name their wording needs. Null (or empty) for plain threads.
     */
    e2eNotices: E2eNoticesForItem? = null,
    /**
     * Photo stacking: the stack this message belongs to (see
     * [computeImageGroups]), or null when it renders on its own.
     * Collapsed, the first member renders the stack and the rest
     * render nothing; expanded, every member renders its normal
     * bubble.
     */
    imageGroup: ImageGroup? = null,
    imageGroupExpanded: Boolean = false,
    /**
     * The first message after this message's whole photo group
     * (null when the group ends the loaded window): the collapsed
     * stack's timestamp/status run rule is judged from the
     * group's last photo against this message, not from the
     * first photo against its immediate neighbour.
     */
    nextAfterImageGroup: Message? = null,
    /**
     * The unfolding spring's progress while this message's
     * stack is unfolding from a tap; null otherwise (collapsed,
     * settled, or opened instantly by a jump). Only member
     * items of the unfolding stack read it, so the per-frame
     * updates recompose those items alone.
     */
    imageGroupExpandProgress: State<Float>? = null,
    onExpandImageGroup: (Long) -> Unit = {},
    /**
     * Sticker-pack transfer: this message is one chunk of a pack
     * file (see [rememberStickerPackTransfers]). The leader
     * renders the one pack bubble; every other chunk renders
     * nothing. Null for ordinary messages.
     */
    stickerPack: StickerPackTransferUi? = null,
    chunkedGroupProgress: ChunkedGroupProgress? = null,
    /**
     * Transfer classification has not made its first
     * key-names read yet: an unclassified encrypted part
     * renders nothing for that split second instead of
     * flashing a grey receiving card on thread open
     * (Kristin 2026-12-07).
     */
    classificationPending: Boolean = false,
    /** Multi-select: circles show and taps toggle instead of opening. */
    selectionMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelection: () -> Unit = {},
) {
    // Taille du texte des messages : tout l'élément (séparateur, bulle, citation, horodatage).
    MessageTextSize {
        // Tap-to-jump highlight (desktop mirror): the landing
        // bubble rings with a fading brand border instead of
        // the old row tint — the ring is drawn by the bubble
        // bodies themselves ([jumpHighlightRing]), so this item
        // only carries the 0/1 target down to them.
        // Round 54 — the Column wrapper is load-bearing: this item emits the
        // day separator, the E2E notices and the bubble as sibling roots, and
        // in this reversed list those roots stack bottom-up, so without this
        // Column the separator rendered BELOW its bubble (the "Today" pill sat
        // under the first message of the day instead of above it). A plain
        // Column stacks its children top-to-bottom whatever the list's
        // direction, so the separator stays above the bubble it belongs to.
        // Same pattern as NoteMessageItem.
        // Photo-stack reveal (see [imageGroupReveal]): this
        // member's staggered share of the spring, or null when
        // no unfold is running (the first member — the stack
        // itself — never folds).
        val expandFraction = imageGroupItemExpandFraction(imageGroupExpandProgress, imageGroup, msg)
        val attachmentExpandFractions =
            imageGroupAttachmentExpandFractions(imageGroupExpandProgress, imageGroup, msg)
        val stackArrivalKey = rememberStackArrivalKey(msg, imageGroup, imageGroupExpanded)
        Column(
            modifier = modifier
                .fillMaxWidth()
                .imageGroupReveal(
                    fraction = expandFraction,
                    outgoing = msg.isOutgoing,
                ),
        ) {
            ThreadMessageItemHeader(daySeparatorLabel, e2eNotices, actions)

            // One timestamp per same-sender run, on its last message
            // ([isLastOfSenderRun]) — except an expanded photo stack,
            // where every member shows its own time (Kristin
            // 2026-12-28); delivery status likewise rides the last
            // outgoing message, even if its timestamp is suppressed.
            val showTimestamp = imageGroupMemberShowTimestamp(
                imageGroupExpanded,
                msg,
                next,
            )
            val showStatus = isLastOutgoingOfRun(msg, next)
            val burstPosition = computeBurstPosition(prev, msg, next)
            val audio = msg.audioAttachment
            // Per-message callbacks, remembered (keyed on `msg`) so the
            // bubbles can skip when the parent recomposes; unconditional
            // so every branch reuses the same instances.
            val onTogglePlay = remember(msg, actions) {
                {
                    // `audio` is non-null wherever this callback is invoked (the
                    // audio branch), but it is nullable at this hoisted spot —
                    // the `when` smart-cast does not reach here.
                    if (audio != null) actions.onTogglePlayback(audio)
                }
            }
            // Chunked transfer: the bubble renders at the anchor
            // chunk, but caption/reaction/delete identity rides
            // the leader — menu actions target the leader.
            val actionMsg = stickerPack?.leaderMessage ?: msg
            val onDelete = remember(actionMsg, actions, stickerPack) {
                {
                    val transferId = stickerPack?.transfer?.transferId
                    if (transferId != null) {
                        actions.onDeleteChunked(actionMsg, setOf(transferId))
                    } else {
                        actions.onDelete(actionMsg)
                    }
                }
            }
            val onReply = remember(actionMsg, actions) { { actions.onReply(actionMsg) } }
            val onReact = remember(actionMsg, actions) {
                {
                    actions.onReact(actionMsg.id)
                }
            }
            // Round 12 — quick-reaction bar on tap: recents + the send path,
            // bundled in one parameter for [MessageBubble] (Detekt parameter
            // limit). Round 23 — EVERY message, incoming or outgoing: the old
            // `msg.isIncoming` gate is what made reactions vanish on the
            // user's own messages — the "React" menu item AND the tap bar
            // both disappeared, so it read as intermittent (it depended on
            // which message was tapped). The local reaction is always
            // allowed: the SMS dispatch to the recipient stays gated to
            // incoming messages in the ViewModel (`setReaction` refuses
            // outgoing targets, and `SendReactionUseCase` refuses them too),
            // so reacting to your own message sets the local badge and sends
            // nothing. Round 21 — tapping the emoji already applied removes
            // the reaction (toggle): see [toggleReaction]. Round 54 — only
            // when the reaction is ours: tapping someone else's (or
            // unknown-owner) emoji is a no-op there.
            val quickReactions = remember(actionMsg, actions, recentReactions) {
                com.relay.sms.ui.components.QuickReactionConfig(
                    recentEmojis = recentReactions,
                    onSelect = { emoji ->
                        actions.onQuickReact(
                            actionMsg.id,
                            toggleReaction(
                                actionMsg.reactionEmoji,
                                emoji,
                                actionMsg.reactionIsOwn,
                            ),
                        )
                    },
                )
            }
            val onForward = remember(actionMsg, actions) {
                {
                    actions.onForward(actionMsg)
                }
            }
            val onCopy = remember(actionMsg, actions) {
                {
                    actions.onCopy(actionMsg)
                }
            }
            val onTranslate = remember(actionMsg, actions) {
                {
                    actions.onTranslate(actionMsg)
                }
            }
            val onTapFailed = remember(msg, actions) {
                {
                    if (msg.status == Message.Status.FAILED) actions.onTapFailed(msg)
                }
            }
            // Feedback round 5 — menu toggles for this message, built once for
            // the three bubble types below (one bundle parameter instead of
            // two — the text bubble is at the Detekt 20-parameter limit).
            // Round 23 — pin only: the star toggle is gone with the menu's
            // "Star" entry.
            val menuToggles = remember(msg, actionMsg, actions, isPinnedMessage) {
                BubbleMenuToggles(
                    isPinned = isPinnedMessage,
                    onTogglePin = { actions.onTogglePin(actionMsg) },
                    // Round 52 emoji fix — badge tap opens the reaction picker
                    // (same as the bubble menu's React entry). A badge can sit
                    // on an outgoing message too (the other side's Tapback, or
                    // your own reaction), and tapping it must never clear it.
                    // Removing your own reaction stays on the picker / quick
                    // bar toggle ([toggleReaction]) — round 54, which only
                    // clears your own.
                    onReactionBadgeTap = { actions.onReact(actionMsg.id) },
                    // Round 53 — smart-action tap, same bundle (the text
                    // bubble is at the parameter limit). Not gated in
                    // client mode: it never writes, like the phone tap.
                    onSmartAction = actions.onSmartAction,
                    // Round 62 — the "Retry sending" pill on the media and
                    // audio bubbles rides the bundle (the text bubble
                    // already has its own [onTapFailed] slot): the pill tap
                    // retries exactly like a tap on a failed text bubble,
                    // watchdog confirmation included.
                    onRetryFailed = onTapFailed,
                    // Multi-select: Select on the visible bubble
                    // (stack / sticker anchor id, expanded later).
                    onSelect = { actions.onStartSelection(msg.id) },
                )
            }
            // Client mode C3 — the gated actions, one decision for the
            // three bubble types below: `null` hides the menu item (or
            // the quick bar). Reply, React, Forward and the
            // pin/reaction-badge toggles are wired on a linked device.
            // Copy, Translate, playback and phone-click are not gated
            // — they never write. E2E edit/delete — Delete is wired
            // on a linked device too now: it asks the hub over the
            // link (`delete_message`) and the hub's broadcast removes
            // the row here.
            val gatedOnDelete = onDelete
            // v1.3.3 bug #2 — pour les pièces jointes NON-audio (image/video/file), on délègue à
            // MediaAttachmentBubble qui ajoute le tap-to-view (ACTION_VIEW via FileProvider).
            // v1.28.3 (audit global, X-04 — mesuré sur le S9) — TOUTES, pas la première : F16 gardait
            // toutes les parties d'un MMS, l'écran n'en montrait qu'une.
            val derived =
                rememberThreadItemDerived(
                    msg = msg,
                    prev = prev,
                    isGroup = isGroup,
                    conversationDisplayName = conversationDisplayName,
                    simLabel = simLabel,
                    onQuoteClick = onQuoteClick,
                )
            val mediaAttachment = derived.mediaAttachments.firstOrNull()

            // Multi-select: circle at the start edge, bubble
            // shifted over; hidden rows stay untouched.
            val selectable = isThreadItemSelectable(
                msg = msg,
                stickerPack = stickerPack,
                imageGroup = imageGroup,
                imageGroupExpanded = imageGroupExpanded,
                chunkedGroupProgress = chunkedGroupProgress,
                classificationPending = classificationPending,
            )
            com.relay.sms.ui.components.MessageSelectionRow(
                selectionMode = selectionMode,
                selectable = selectable,
                selected = isSelected,
                onToggle = onToggleSelection,
            ) {
                CompositionLocalProvider(LocalJumpHighlightAlpha provides if (isJumpHighlighted) 1f else 0f) {
                    when {
                        // Sticker-pack transfer, non-leader chunk: the
                        // leader's pack bubble represents the whole
                        // transfer — this chunk renders nothing (its
                        // day separator / notices above still render).
                        stickerPack != null && !stickerPack.isAnchor -> Unit
                        // Photo stacking, collapsed: the first member
                        // renders the stack; the rest render nothing
                        // (their items are zero-height until the tap
                        // unfolds them below the stack). The stack's
                        // menu acts on the first member, like its
                        // long-press always did.
                        imageGroup != null && !imageGroupExpanded &&
                            msg.id != imageGroup.key -> Unit
                        imageGroup != null && !imageGroupExpanded -> {
                            CollapsedImageGroupBranch(
                                msg = msg,
                                imageGroup = imageGroup,
                                chunkedGroupProgress = chunkedGroupProgress,
                                nextAfterImageGroup = nextAfterImageGroup,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                bubbleColorArgb = bubbleColorArgb,
                                actions = actions,
                                gatedOnDelete = gatedOnDelete,
                                gatedOnReply = onReply,
                                gatedOnReact = onReact,
                                gatedQuickReactions = quickReactions,
                                gatedOnForward = onForward,
                                gatedToggles = menuToggles,
                                onExpandImageGroup = onExpandImageGroup,
                                stackArrivalKey = stackArrivalKey,
                            )
                        }
                        // E2E — the undecryptable-message placeholder: a
                        // notice-style row, not a bubble — no lock, no menu,
                        // and tapping it does nothing in v1.
                        msg.decryptFailed -> {
                            E2eDecryptFailedRow()
                        }
                        // Sticker-pack transfer leader: the one pack
                        // bubble (title from the pack manifest, "Add
                        // Stickers" install button when received) —
                        // before the encrypted-media branch, whose
                        // effective-name file row is what a received
                        // pack used to render as, chunk by chunk.
                        stickerPack != null -> {
                            StickerPackBubble(
                                message = msg,
                                ui = stickerPack,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                customBubbleColorArgb = bubbleColorArgb,
                                downloadStates = downloadStates,
                                onRequestDownload = if (isClientMode) {
                                    onRequestDownload
                                } else {
                                    null
                                },
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                onReact = onReact,
                                quickReactions = quickReactions,
                                onForward = onForward,
                                toggles = menuToggles,
                                onRetryChunkedTransfer = if (isClientMode) {
                                    null
                                } else {
                                    actions.onRetryChunkedTransfer
                                },
                                // Cancel is wired on a linked device
                                // too: it routes to the hub, which
                                // stops the transfer there.
                                onCancelChunkedTransfer = { request ->
                                    actions.onCancelChunkedTransfers(
                                        listOf(request),
                                    )
                                },
                            )
                        }
                        derived.signalPack != null -> {
                            SignalStickerPackBubble(
                                message = msg,
                                pack = derived.signalPack,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                customBubbleColorArgb = bubbleColorArgb,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                onReact = onReact,
                                quickReactions = quickReactions,
                                onForward = onForward,
                                toggles = menuToggles,
                            )
                        }
                        derived.telegramPack != null -> {
                            TelegramStickerPackBubble(
                                message = msg,
                                pack = derived.telegramPack,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                customBubbleColorArgb = bubbleColorArgb,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                onReact = onReact,
                                quickReactions = quickReactions,
                                onForward = onForward,
                                toggles = menuToggles,
                            )
                        }
                        // Classification still making its first
                        // key-names read: render nothing for this
                        // split second rather than a grey receiving
                        // card per chunk on thread open (Kristin
                        // 2026-12-07). A genuinely keyless part
                        // shows its card once the read lands.
                        classificationPending && stickerPack == null &&
                            msg.isIncoming && msg.encrypted &&
                            msg.attachments.any {
                                com.relay.sms.data.mms.RelayMediaFilename
                                    .isEncryptedPart(it.mimeType, it.fileName)
                            } -> Unit
                        // Round 48 — an incoming encrypted-media MMS: the
                        // wrapper renders the pending row while any part's
                        // key is missing, else the decrypted bubble. BEFORE
                        // the audio/media branches: the stored MIME is
                        // `application/octet-stream`, so the media branch
                        // would otherwise claim it as a generic file. INCOMING
                        // only — our own outgoing encrypted media renders
                        // from the plaintext original the sender kept.
                        msg.isIncoming && msg.type == Message.Type.MMS && msg.encrypted &&
                            msg.attachments.any {
                                com.relay.sms.data.mms.RelayMediaFilename.isEncryptedPart(it.mimeType, it.fileName)
                            } -> {
                            EncryptedMediaBubble(
                                message = msg,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                playbackProvider = playbackProvider,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                searchHighlight = searchHighlight,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                onReact = onReact,
                                quickReactions = quickReactions,
                                onForward = onForward,
                                toggles = menuToggles,
                                onCopy = if (msg.body.isNotBlank()) onCopy else null,
                                onPhoneClick = actions.onPhoneClick,
                                onSeekPlayback = actions.onSeekPlayback,
                                onTogglePlaybackAt = actions.onTogglePlaybackAt,
                            )
                        }
                        audio != null -> {
                            AudioMessageBubble(
                                message = msg,
                                audio = audio,
                                playbackProvider = playbackProvider,
                                onTogglePlay = onTogglePlay,
                                onSeekTo = actions.onSeekPlayback,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                // Round 23 — "Réagir" on EVERY message: the v1.3.1
                                // incoming-only gate is gone (it made reactions vanish
                                // on outgoing messages — see [quickReactions] above).
                                // The picker's "+" and the menu row both use it.
                                onReact = onReact,
                                // Round 23 — the menu's top row IS the quick-reaction
                                // row (same bundle as the text bubble).
                                quickReactions = quickReactions,
                                onForward = onForward,
                                // Feedback round 5 — bascule « épingler » sur les
                                // trois types de bulle. Round 23 — pin only: the star
                                // toggle is gone with the menu's "Star" entry.
                                toggles = menuToggles,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                // Round 69 — the per-chat colour on the voice
                                // bubble too (outgoing only, like the text
                                // bubble: resolveBubbleColors ignores it
                                // incoming).
                                customBubbleColorArgb = bubbleColorArgb,
                                // Feedback round 5 — voice messages carry no searchable text
                                // body, so there is nothing to highlight on an audio bubble.
                                // Client mode C5 — the bubble auto-requests its bytes
                                // when they are missing (null in hub mode).
                                onRequestDownload = if (isClientMode) {
                                    { onRequestDownload?.invoke(audio.id) }
                                } else {
                                    null
                                },
                            )
                        }
                        mediaAttachment != null -> {
                            // While this stack spills, the leader
                            // caption grows into place with the
                            // progress as the departing captions
                            // shrink under it (height transfer — no
                            // caption pop when the spill settles).
                            // A consecutive duplicate caption
                            // (carrier-split MMS) never shows twice.
                            val bubbleMsg = imageGroupBubbleMessage(msg, imageGroup)
                            com.relay.sms.ui.components.MediaAttachmentBubble(
                                message = bubbleMsg,
                                attachment = mediaAttachment,
                                autres = derived.mediaAttachments.drop(1),
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                // Round 23 — "Réagir" on EVERY message: the v1.3.1
                                // incoming-only gate is gone (see [quickReactions]
                                // above). The menu row's "+" uses it.
                                onReact = onReact,
                                // Round 23 — the menu's top row IS the quick-reaction
                                // row: long-press opens the menu, tap still opens the
                                // viewer. The round-22 long-press quick bar is gone,
                                // replaced by the menu row.
                                quickReactions = quickReactions,
                                // v1.3.11 (F3) — copy exposed only when the bubble carries a user-typed caption.
                                onCopy = if (msg.body.isNotBlank()) onCopy else null,
                                onForward = onForward,
                                // Feedback round 5 — bascule « épingler » sur les
                                // trois types de bulle. Round 23 — pin only: the star
                                // toggle is gone with the menu's "Star" entry.
                                toggles = menuToggles,
                                onPhoneClick = actions.onPhoneClick,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                searchHighlight = searchHighlight,
                                // Round 71 item 14 — the media bubble takes
                                // the same per-bubble colour as the text and
                                // voice bubbles (solid or gradient-resolved):
                                // the call site used to omit it, so a photo
                                // or file bubble never took the chat colour
                                // while the text bubbles did.
                                customBubbleColorArgb = bubbleColorArgb,
                                // Client mode C5 — the download states + the
                                // tap-to-download callback (null in hub mode, so
                                // the bubbles never ask).
                                downloadStates = downloadStates,
                                onRequestDownload = if (isClientMode) onRequestDownload else null,
                                // Expanded gallery member: actual
                                // aspect; the collapsed stack
                                // cover-crops to the uniform tile.
                                naturalImageAspect = imageGroupExpanded,
                                groupExpandFractions = attachmentExpandFractions,
                                groupExpandIsLeader = imageGroup != null &&
                                    msg.id == imageGroup.key,
                                groupExpandCaptionFraction = imageGroupCaptionExpandFraction(
                                    imageGroupExpandProgress,
                                    imageGroup,
                                    msg,
                                ),
                            )
                        }
                        else -> {
                            MessageBubble(
                                message = msg,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                burstPosition = burstPosition,
                                onTap = onTapFailed,
                                onDelete = gatedOnDelete,
                                // E2E edit/delete — Edit only on eligible own E2E text.
                                onEdit = if (msg.isE2eEditEligible()) ({ actions.onEdit(msg) }) else null,
                                onReply = onReply,
                                // v1.7.1 — Translate via ACTION_PROCESS_TEXT system intent. Only wired when
                                // the body is non-blank (nothing to translate on attachment-only messages).
                                onTranslate = if (msg.body.isNotBlank()) onTranslate else null,
                                // Round 23 — "Réagir" on EVERY message: the v1.3.1
                                // incoming-only gate is gone (see [quickReactions]
                                // above). The tap bar's "+" and the menu row's "+"
                                // both use it.
                                onReact = onReact,
                                // Round 12 — quick-reaction bar on tap (round 23:
                                // every message, not just incoming).
                                quickReactions = quickReactions,
                                onCopy = if (msg.body.isNotBlank()) onCopy else null,
                                onForward = onForward,
                                // Feedback round 5 — bascule « épingler » sur les
                                // trois types de bulle. Round 23 — pin only: the star
                                // toggle is gone with the menu's "Star" entry.
                                toggles = menuToggles,
                                onPhoneClick = actions.onPhoneClick,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                customBubbleColorArgb = bubbleColorArgb,
                                smishingReasons = smishingReasons,
                                linkPreviewsEnabled = linkPreviewsEnabled,
                                searchHighlight = searchHighlight,
                            )
                        }
                    }
                }
                DepartingCaptionsSlot(
                    msg = msg,
                    imageGroup = imageGroup,
                    imageGroupExpanded = imageGroupExpanded,
                    imageGroupExpandProgress = imageGroupExpandProgress,
                    isIncomingGroup = derived.isIncomingGroup,
                    bubbleColorArgb = bubbleColorArgb,
                    onPhoneClick = actions.onPhoneClick,
                )
            }
        }
    }
}

/** Per-item derived values for [ThreadMessageItem] (see [rememberThreadItemDerived]). */
internal data class ThreadItemDerived(
    val mediaAttachments: List<Attachment>,
    val signalPack: SignalPackMessage?,
    val telegramPack: TelegramPackMessage?,
    val senderLabel: String?,
    val isIncomingGroup: Boolean,
    val quoteTap: (() -> Unit)?,
)

/**
 * The derived half of [ThreadMessageItem], extracted so the item
 * stays under Detekt's long-method threshold: the non-audio media
 * list (remembered — the filter ran on every composition before,
 * allocating a new list per bubble), the Signal / Telegram
 * pack offer (a card, never a linkified URL bubble or a
 * link-preview fetch),
 * the group sender label with its SIM suffix, the incoming-group
 * row flag (the 21dp group start holds on every incoming group
 * bubble, avatar or not), and the reply-quote tap.
 */
@Composable
internal fun rememberThreadItemDerived(
    msg: Message,
    prev: Message?,
    isGroup: Boolean,
    conversationDisplayName: String?,
    simLabel: String?,
    onQuoteClick: ((Long) -> Unit)?,
): ThreadItemDerived {
    val mediaAttachments = remember(msg.attachments) { msg.attachments.filter { !it.isAudio } }
    val signalPack = remember(msg.body, msg.attachments) {
        if (msg.attachments.isEmpty()) parseSignalPackMessage(msg.body) else null
    }
    val telegramPack = remember(msg.body, msg.attachments) {
        if (msg.attachments.isEmpty()) parseTelegramPackMessage(msg.body) else null
    }
    val baseSenderLabel: String? = resolveBaseSenderLabel(
        isGroup = isGroup,
        prev = prev,
        msg = msg,
        conversationDisplayName = conversationDisplayName,
        selfLabel = stringResource(R.string.bubble_sender_self),
    )
    return ThreadItemDerived(
        mediaAttachments = mediaAttachments,
        signalPack = signalPack,
        telegramPack = telegramPack,
        senderLabel = resolveSenderLabel(baseSenderLabel, simLabel),
        isIncomingGroup = isGroup && msg.isIncoming,
        quoteTap = resolveQuoteTap(msg.replyToMessageId, onQuoteClick),
    )
}

// Header rows for [ThreadMessageItem], extracted so the item
// stays under Detekt's long-method and cyclomatic-complexity
// thresholds.
@Composable
internal fun ThreadMessageItemHeader(
    daySeparatorLabel: String?,
    e2eNotices: E2eNoticesForItem?,
    actions: ThreadMessageItemActions,
) {
    // Date separator (calendar day boundary) — affiché au-dessus du 1er msg du jour.
    daySeparatorLabel?.let { label ->
        DateSeparator(label = label)
    }

    // E2E — the notices dated at or before this message
    // (activation / key change), above the bubble like the day
    // separator above them.
    e2eNotices?.let { e2e ->
        for (notice in e2e.notices) {
            E2eNoticeRow(
                notice = notice,
                contactName = e2e.contactName,
                onVerify = actions.onE2eNoticeVerify,
                memberNames = e2e.memberNames,
            )
        }
    }
}

// Sender-label decisions for [ThreadMessageItem], extracted so the
// item stays under Detekt's cyclomatic-complexity threshold. The
// self label is resolved by the caller (a composable read).
internal fun resolveBaseSenderLabel(
    isGroup: Boolean,
    prev: Message?,
    msg: Message,
    conversationDisplayName: String?,
    selfLabel: String,
): String? = if (isGroup && isFirstOfSenderRun(prev, msg)) {
    if (msg.isOutgoing) {
        selfLabel
    } else {
        conversationDisplayName?.takeIf { it.isNotBlank() } ?: msg.address
    }
} else {
    null
}

internal fun resolveSenderLabel(baseSenderLabel: String?, simLabel: String?): String? = when {
    baseSenderLabel == null -> null
    simLabel.isNullOrBlank() -> baseSenderLabel
    else -> "$baseSenderLabel · $simLabel"
}
