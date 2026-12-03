/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.theme.darkerQuoteColor

/**
 * Compact preview of the message a reply is targeting (#8). Captured at the moment the user
 * arms or sends the reply — passing the snapshot through the UI tree means we never have to
 * re-resolve the original row mid-recomposition.
 *
 * - [senderLabel] is the rendered author (e.g. "Marie" or "Vous").
 * - [body] is the **raw** quoted text. The composable caps the displayed length itself.
 * - [isFromSelf] toggles the accent color so the user can tell at a glance whether they are
 *   replying to themselves or to the other party.
 */
data class ReplyQuotePreview(
    val senderLabel: String,
    val body: String,
    val isFromSelf: Boolean,
)

/**
 * Round 71 item 18 — the sender label for a reply quote, as a
 * pure function (unit-testable on plain JVM). The label is the
 * ACTUAL sender, never the conversation name:
 *
 *   - an outgoing target is always "You" ([youLabel]);
 *   - in a GROUP, an incoming target resolves through
 *     [memberNames] (the per-sender names, round 61) and falls
 *     back to the raw [targetAddress] when the sender is not a
 *     known member — the old code used the conversation's display
 *     name here, so every group quote was mislabelled with the
 *     group name;
 *   - in a 1:1 thread, an incoming target is the conversation's
 *     display name, else the raw address.
 */
internal fun replyQuoteSenderLabel(
    isOutgoing: Boolean,
    isGroup: Boolean,
    targetAddress: String,
    memberNames: Map<String, String>,
    conversationDisplayName: String?,
    youLabel: String,
): String = when {
    isOutgoing -> youLabel
    isGroup -> memberNames[targetAddress] ?: targetAddress
    else -> conversationDisplayName ?: targetAddress
}

/**
 * Mini-quote rendered **inside** a chat bubble whose row is a
 * contextual reply (round 71 item 18 — Kristin's redesign: the
 * old card sat ABOVE the bubble as a separate element with a
 * left accent stripe, which read as a second bubble; the quote
 * now lives embedded at the top of the replying bubble itself,
 * as in her screenshot).
 *
 * The box is a slightly darker shade of the bubble's ACTUAL
 * colour ([darkerQuoteColor]: green → darker green, blue →
 * darker blue, custom colour → darker shade of itself,
 * incoming grey → darker grey — computed, never hardcoded
 * per colour). The caller passes the resolved bubble colour
 * ([bubbleColor]) and the bubble's own text colour
 * ([textColor]) — the quote keeps the host's text, so white
 * stays white on outgoing and `onSurface` stays on incoming.
 * The name is bold on the first line, the quoted text is a
 * single line truncated with an ellipsis on the second.
 *
 * Round 72 — tap-to-jump: when [onClick] is non-null the
 * quote is its own tappable region — tapping it jumps to the
 * quoted message, while tapping elsewhere on the bubble keeps
 * the bubble's normal action. The inner clickable wins over
 * the bubble's `combinedClickable` for taps (the same pattern
 * as the copy pill), and a long-press still falls through to
 * the bubble's menu. Null = non-interactive (the pre-round-72
 * behaviour).
 */
@Composable
fun ReplyQuoteCard(
    preview: ReplyQuotePreview,
    bubbleColor: Color,
    textColor: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    // The darker shade of the host bubble — the whole point of
    // the redesign: the quote reads as part of the bubble, not
    // as a second element. No accent stripe anymore.
    val containerColor = darkerQuoteColor(bubbleColor)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Column {
            Text(
                text = preview.senderLabel,
                color = textColor,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = preview.body,
                color = textColor.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Cartouche shown **above the composer** while a reply target is armed (#8). Mirrors the
 * structure of [ReplyQuoteCard] but stretches to the full composer width and exposes a Close
 * button so the user can drop the reply without sending.
 */
@Composable
fun ComposerReplyChip(
    preview: ReplyQuotePreview,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val stripeColor = cs.primary
    val stripeWidth = 4.dp
    Row(
        modifier = modifier
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(cs.surfaceContainerHigh)
            // Bord gauche pleine hauteur (drawBehind sur la hauteur réelle du cartouche), cohérent
            // avec [ReplyQuoteCard]. Remplace l'ancien Box 3×32 dp fixe qui ne couvrait pas toute
            // la hauteur. Le padding reprend la géométrie de la bulle (9 dp vertical, 13 dp
            // horizontal) ; l'extrémité droite garde 4 dp pour coller le bouton Fermer au bord.
            .drawBehind {
                drawRect(color = stripeColor, size = Size(stripeWidth.toPx(), size.height))
            }
            .padding(start = 13.dp, end = 4.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = preview.senderLabel,
                    color = cs.primary,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = preview.body,
                    color = cs.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // 40 dp touch target (WCAG 2.5.5) — visual icon stays at 18 dp.
        IconButton(onClick = onCancel, modifier = Modifier.size(40.dp)) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.action_cancel_reply),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Tap-to-jump for a reply quote: a plain `() -> Unit` that jumps
 * to the quoted message, or null when the message is not a reply
 * or the screen did not wire jumping.
 */
internal fun resolveQuoteTap(
    replyToMessageId: Long?,
    onQuoteClick: ((Long) -> Unit)?,
): (() -> Unit)? = replyToMessageId?.let { targetId ->
    onQuoteClick?.let { jump -> { jump(targetId) } }
}
