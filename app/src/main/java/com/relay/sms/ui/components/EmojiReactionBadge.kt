/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.domain.reaction.IncomingReactionDecoder

/**
 * v1.3.0 — Petit cercle 28 dp affichant l'emoji de réaction posé sur un message.
 *
 * Relay UI refresh : le badge devient une petite pastille qui chevauche le coin
 * de la bulle et reprend LA COULEUR DE LA BULLE qu'elle décore — gris entrant,
 * bleu sortant, dans les deux thèmes. (Avant : fond blanc fixe, qui rendait une
 * pastille claire sur les bulles sombres du thème sombre.)
 *
 * Round 52 emoji fix — tap = [onClick] opens the reaction picker (the
 * same picker the bubble menu's React entry opens). It NEVER removes
 * the reaction: a tap cannot tell your reaction from the other side's
 * at the badge — and a stray tap used to clear a reaction you did not
 * make. Removing your own reaction stays possible through the picker /
 * quick bar, which only clears on an explicit tap of the already-applied
 * emoji ([toggleReaction]). Round 54 — the picker now KNOWS the author
 * (the model carries it), but the badge tap still only opens the picker:
 * removal stays an explicit same-emoji tap inside it.
 * TalkBack announces it as a button (« Réaction ❤️, double-tap pour réagir »).
 */
@Composable
fun EmojiReactionBadge(
    emoji: String,
    bubbleColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    // v1.5.0 — pill shape that AUTO-GROWS when the reaction string carries multiple
    // emojis (multi-react feature). A single-emoji badge keeps a compact pill
    // appearance (min 24 dp, rounded-rect with corner radius half the height). Adding
    // a 2nd, 3rd or 4th emoji lets the Box widen naturally, so "❤️👍🎉" renders as a
    // horizontal pill instead of being cropped inside a circle. The 1 dp border
    // is the theme BACKGROUND colour (white in light mode — Kristin: the old
    // grey `outlineVariant` ring read as a grey outline around the emoji):
    // where the pill overhangs the bubble the ring blends into the canvas and
    // cuts the badge out of the bubble it straddles, the same trick as the
    // group avatar's backing circle.
    val shape = RoundedCornerShape(12.dp)
    // v1.6.0 (audit U2) — a11y : TalkBack annonce "Réaction <emoji>, double-tap
    // pour retirer" au lieu d'un Box muet. `Role.Button` cible explicitement
    // les services d'a11y, `onClickLabel` qualifie l'action.
    val reactLabel = stringResource(R.string.action_react)
    val badgeContentDescription = stringResource(R.string.reaction_badge_content_description, emoji)
    Box(
        modifier = modifier
            .heightIn(min = 24.dp)
            .widthIn(min = 24.dp)
            .clip(shape)
            .background(bubbleColor)
            .border(width = 1.dp, color = cs.background, shape = shape)
            .semantics {
                contentDescription = badgeContentDescription
                role = Role.Button
            }
            .clickable(onClickLabel = reactLabel, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = emoji, fontSize = 14.sp)
    }
}

/**
 * v1.3.0 — Wrap arbitraire d'une bulle pour ajouter un [EmojiReactionBadge] en surplomb
 * du coin bas, **côté opposé au speaker**. Réutilisé identiquement par [MessageBubble] et
 * [AudioMessageBubble] — pas de duplication de la logique d'alignement.
 *
 * Le early-return quand `reactionEmoji == null` garantit zéro overhead de composition pour
 * les bulles sans réaction (= 99 % des cas). Round 52 emoji fix — the same
 * early-return applies to a blank or invisible-only stored emoji (lone VS16 /
 * skin tone / ZWJ): [Text] of an invisible string inside the min-24dp pill
 * renders as an empty oval, so such a value must never reach [EmojiReactionBadge].
 * ([IncomingReactionDecoder.isVisibleEmoji] is the pure-Kotlin decision; the
 * decoder also refuses to store invisible-only emojis going forward.)
 *
 * Relay UI refresh : le badge reprend la couleur de fond de la bulle qu'il décore
 * (grise entrante, bleue sortante, dans les deux thèmes) et descend de quelques px
 * pour ne plus couvrir l'horodatage en bas de bulle.
 *
 * Round 52 emoji fix — [onReactionBadgeTap] opens the reaction picker:
 * tapping the badge never removes the reaction (see the [EmojiReactionBadge]
 * KDoc above — a tap must not clear a reaction that may not be yours).
 * Round 54 — the picker now shows who reacted and only toggles off your own.
 *
 * Round 71 — [senderAvatar] draws the sender's avatar at the
 * bubble's bottom-START corner (incoming group messages only):
 * the reaction badge hangs off the bottom-END for incoming (the
 * opposite corner — "côté opposé au speaker"), so the two never
 * compete for the same spot. An avatar-only bubble reserves
 * [GROUP_AVATAR_BOTTOM_RESERVE] below the bubble for the part of
 * the circle that hangs past its bottom edge; with a reaction the
 * 20dp reserve already covers it.
 * Round 72 — the avatar is [GROUP_SENDER_AVATAR_SIZE] (32dp, was
 * 28dp — her design's avatar is slightly bigger) and hangs
 * [GROUP_AVATAR_OFFSET_Y] (10dp, was 6dp) below the bubble, so it
 * sits lower with breathing room between it and the bubble, as in
 * her design. Round 73 — the avatar is 30dp (32dp was too big on
 * device, 28dp too small) and its backing circle
 * ([GroupSenderAvatarCircle]) is 3dp wider than the avatar on
 * every side (was 2dp), so the backing stays 36dp and the
 * position is unchanged.
 */
@Composable
fun BubbleReactionOverlay(
    reactionEmoji: String?,
    isOutgoing: Boolean,
    bubbleColor: Color,
    onReactionBadgeTap: () -> Unit,
    /**
     * Round 71 — the sender's avatar for an INCOMING group message
     * (see [GroupMessageAvatar]): drawn at the bubble's bottom-start
     * corner. `null` in 1:1 threads and on outgoing bubbles — the
     * sender there is the user, who gets no avatar. Ignored on
     * outgoing bubbles even when non-null.
     */
    senderAvatar: GroupMessageAvatar? = null,
    /**
     * How far the badge's end corner sits inside the content's
     * end edge: a received photo's save button widens the media
     * stack past the photo, and the badge belongs on the PHOTO's
     * corner, not under the button. Zero everywhere else.
     */
    badgeEndInset: androidx.compose.ui.unit.Dp = 0.dp,
    content: @Composable () -> Unit,
) {
    // Round 52 emoji fix — a blank or invisible-only stored emoji must
    // not paint a pill (see the KDoc above): render the bare content.
    val visibleReaction = reactionEmoji?.takeIf { IncomingReactionDecoder.isVisibleEmoji(it) }
    // Round 71 — the avatar is incoming-only (see the KDoc above).
    val avatar = senderAvatar?.takeIf { !isOutgoing }
    // Kristin 2026-12-26 — reaction landing animation (arc + pop + bubble
    // pulse, all-direction burst on landing). Tracked BEFORE the
    // early return so the first reaction on a bare bubble registers as a
    // change and animates; a reaction already present at first composition
    // (thread entry, scroll-in) never does.
    val land = rememberReactionLandState(visibleReaction)
    if (visibleReaction == null && avatar == null) {
        Box(modifier = Modifier.reactionLandBubble(land)) { content() }
        return
    }
    // Feedback round 6 — the Box reserves 20dp below the bubble: the badge
    // is offset 20dp down, so it hangs exactly that far past the bubble's
    // bottom edge. Without the reserve it overflowed the item's bounds and
    // the NEXT message (laid out right below, drawn on top) covered it —
    // the badge looked cut off whenever another message followed.
    // Alignment is inside the padding, so the badge still straddles the
    // bubble's bottom edge exactly as before; the item just owns the space
    // the badge hangs into now.
    // Round 71 — the avatar hangs 6dp past the edge (its centre sits
    // 8dp above it, measured on Kristin's screenshot), so an
    // avatar-only bubble reserves 6dp instead; with a reaction the
    // 20dp reserve already covers the avatar too.
    // Round 72 — the avatar hangs [GROUP_AVATAR_OFFSET_Y] (10dp)
    // past the edge now, so the avatar-only reserve is
    // [GROUP_AVATAR_BOTTOM_RESERVE] (10dp) instead of 6dp.
    Box(
        modifier = Modifier.padding(
            bottom = if (visibleReaction != null) 20.dp else GROUP_AVATAR_BOTTOM_RESERVE,
        ),
    ) {
        Box(modifier = Modifier.reactionLandBubble(land)) { content() }
        if (visibleReaction != null) {
            EmojiReactionBadge(
                emoji = visibleReaction,
                bubbleColor = bubbleColor,
                onClick = onReactionBadgeTap,
                modifier = Modifier
                    .align(if (isOutgoing) Alignment.BottomStart else Alignment.BottomEnd)
                    .reactionLandBadge(land, isOutgoing)
                    // Feedback round 5 — the badge hung 12dp below the edge, so it
                    // overlapped the bubble's bottom by its height minus 12dp
                    // (~15dp: the 10dp bottom padding plus 5dp of the text or the
                    // timestamp above it, measured on the dark-mode screenshot).
                    // At 20dp it overlaps only ~7dp, inside the bottom padding,
                    // and clears both the text and the time while still
                    // straddling the edge.
                    .offset(
                        x = if (isOutgoing) (-8).dp else 8.dp - badgeEndInset,
                        y = 20.dp,
                    ),
            )
            // Kristin 2026-12-27 — particles burst out of the badge in
            // all directions as the reaction lands (hearts, thumbs,
            // laughs, sparkles); same corner anchor as the badge.
            ReactionLandBurst(
                state = land,
                modifier = Modifier
                    .align(if (isOutgoing) Alignment.BottomStart else Alignment.BottomEnd)
                    .offset(
                        x = if (isOutgoing) (-8).dp else 8.dp - badgeEndInset,
                        y = 20.dp,
                    ),
            )
        }
        if (avatar != null) {
            // Round 71 — 28dp circle, centre 4dp right and 8dp above
            // the bubble's bottom-start corner (measured on Kristin's
            // screenshot): it overlaps the corner and hangs 6dp below
            // the bottom edge, like the badge on its own corner.
            // Round 72 — 32dp circle ([GROUP_SENDER_AVATAR_SIZE],
            // her design's avatar is slightly bigger), hanging
            // 10dp below the bottom edge ([GROUP_AVATAR_OFFSET_Y]):
            // its centre sits 8dp right and 8dp above the corner,
            // so the bigger circle overlaps the bubble less, with
            // more breathing room between avatar and bubble, as in
            // her design. The x offset is unchanged, so the avatar
            // still starts 10dp left of the bubble's left edge —
            // the row's start padding (see [MessageBubble]) is
            // what moves it in from the screen edge.
            // Round 73 — 30dp circle (32dp was too big on device,
            // 28dp too small); the backing stays 36dp (the ring
            // grew 2dp to 3dp), so the offsets above are unchanged.
            // The avatar also shows only on the LAST bubble of a
            // sender run now (see [MessageBubble]): [senderAvatar]
            // arrives null on the earlier bubbles.
            GroupSenderAvatarCircle(
                avatar = avatar,
                size = GROUP_SENDER_AVATAR_SIZE,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .offset(x = GROUP_AVATAR_OFFSET_X, y = GROUP_AVATAR_OFFSET_Y),
            )
        }
    }
}
