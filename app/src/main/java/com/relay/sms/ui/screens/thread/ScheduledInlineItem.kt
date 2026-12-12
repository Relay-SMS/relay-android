/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.data.stickers.hideSignalPackLink
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.ui.components.SmartActionPill
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.bubbleIncomingColor
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolveBubbleColors

/**
 * Round 71 item 21 — one scheduled message rendered INLINE in its
 * thread, below the newest message: the conversation's normal
 * outgoing bubble (blue if the thread encrypts, green if plain,
 * the custom colour when one is set — [resolveBubbleColors], the
 * same rule [MessageBubble] uses) at 50% opacity, so the pending
 * state reads as "not sent yet" without a special colour. Inside
 * the bubble: the message text, then the "Scheduled for …" line
 * in the Scheduled list screen's exact wording and date format.
 * Below the bubble: a Cancel pill in the retry affordance's
 * pattern ([SmartActionPill], icon + text) — full opacity, unlike
 * the bubble: it is the action, not the pending content.
 *
 * The bubble is deliberately NOT a MessageBubble: that bubble is
 * wired to a real message (tap menu, reactions, retry, status,
 * timestamp) and sits at Detekt's parameter ceiling. A scheduled
 * row is none of those things — it has no tap action, no menu, no
 * status — so this renders the same outgoing geometry (12dp outer
 * gutters, 320dp max width, 16dp/12dp inner padding, the Solo
 * outgoing shape: 24dp corners, 6dp tail) with only the two text
 * lines and the Cancel pill.
 *
 * The Cancel pill aligns to the bubble's END (outgoing side, as in
 * Kristin's mockup); the retry pill it copies aligns START inside
 * its bubble column — the component, icon size and 12dp gap are
 * the same, only the side follows the mockup.
 */
@Composable
fun ScheduledInlineItem(
    scheduled: ScheduledMessage,
    isThreadEncrypted: Boolean,
    customBubbleColorArgb: Int?,
    onCancel: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val bubbleColors = resolveBubbleColors(
        isOutgoing = true,
        encrypted = isThreadEncrypted,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    // Round 72 — the message timestamp's colour, [BubbleTimestamp]'s
    // rule (see MessageStatusLine.kt): the bubble text at 0.85 on a
    // white-on-coloured bubble, full opacity otherwise — a
    // dynamic-colour onPrimary is already AA at full opacity, and
    // attenuating it would drop it below the threshold.
    val metaColor = if (bubbleColors.text == Color.White) {
        bubbleColors.text.copy(alpha = 0.85f)
    } else {
        bubbleColors.text
    }
    // The "Scheduled for …" date, formatted exactly like the
    // Scheduled list screen's rows (see [ScheduledInline]).
    val whenLabel = remember(scheduled.scheduledAt) {
        ScheduledInline.formatScheduledWhen(scheduled.scheduledAt)
    }
    // Empty body + attachments = a media-only MMS: the kind label
    // (Image / Video / File) instead of an empty bubble. A row
    // with neither body nor attachments cannot be scheduled (the
    // repository rejects it), so the fallback below is unreachable.
    // A mirrored hub schedule (tablet) carries only the flag, no
    // files and no mime type: the generic attachment label, like
    // the Scheduled screen's placeholder.
    val displayBody = when {
        // A scheduled Signal pack offer shows its label, never
        // the install URL (the stored body still sends as-is).
        scheduled.body.isNotBlank() -> hideSignalPackLink(scheduled.body)
        scheduled.attachments.isNotEmpty() -> stringResource(
            ScheduledInline.scheduledAttachmentLabelRes(
                scheduled.attachments.first().mimeType,
            ),
        )
        scheduled.hasAttachments -> stringResource(
            R.string.conversations_preview_attachment,
        )
        else -> scheduled.body
    }
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            modifier = Modifier.weight(1f, fill = false),
            horizontalAlignment = Alignment.End,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(min = 32.dp, max = 320.dp)
                    // The pending mark: the bubble alone dims — the
                    // Cancel pill below stays full opacity.
                    .alpha(SCHEDULED_INLINE_ALPHA)
                    .clip(SCHEDULED_BUBBLE_SHAPE)
                    .background(bubbleColors.background)
                    .padding(PaddingValues(horizontal = 16.dp, vertical = 12.dp)),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = displayBody,
                        style = MaterialTheme.typography.bodyLarge,
                        color = bubbleColors.text,
                    )
                    // Round 72 — the "Scheduled for …" line reads in the
                    // message timestamp's exact style: [RelayText.BubbleMeta]
                    // (12sp) in the meta colour above, pinned to a 1x font
                    // scale by [FixedTypeSize] — the same rule
                    // [BubbleTimestamp] renders "Sent"/"Read"/"Delivered"
                    // with. It was bodyMedium (14sp) in full-opacity bubble
                    // text before.
                    FixedTypeSize {
                        val repeatsLabel =
                            com.relay.sms.ui.components.recurrenceLabel(scheduled.recurrence)
                        Text(
                            text = stringResource(R.string.scheduled_when, whenLabel) +
                                (repeatsLabel?.let { " · $it" } ?: ""),
                            style = RelayText.BubbleMeta,
                            color = metaColor,
                            textAlign = TextAlign.End,
                            modifier = Modifier.align(Alignment.End),
                        )
                    }
                }
            }
            SmartActionPill(
                icon = Icons.Outlined.Close,
                labelRes = R.string.action_cancel,
                onClick = { onCancel(scheduled.id) },
                modifier = Modifier.padding(top = 12.dp).align(Alignment.End),
            )
        }
    }
}

/** Round 71 item 21 — the pending opacity: the bubble at half strength. */
private const val SCHEDULED_INLINE_ALPHA = 0.5f

/**
 * Round 71 item 21 — the Solo outgoing bubble shape, the same
 * corners MessageBubble draws for a lone outgoing bubble (24dp,
 * 6dp tail on the speaker side). `bubbleShape` there is private,
 * so the values are repeated here rather than re-derived.
 */
private val SCHEDULED_BUBBLE_SHAPE = RoundedCornerShape(
    topStart = 24.dp,
    topEnd = 24.dp,
    bottomStart = 24.dp,
    bottomEnd = 6.dp,
)
