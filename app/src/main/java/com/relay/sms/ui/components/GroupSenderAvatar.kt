/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.ui.theme.ConversationBackground

/**
 * Round 72 — the group sender avatar's size, measured on Kristin's
 * design (bottom half of image-4e905013.png): the design avatar is
 * ~28px across against ~25px for the built 28dp one, so the built
 * avatar grows to 32dp. The typing avatars keep 28dp — in her
 * design they are the same size as the built ones.
 *
 * Round 73 — 32dp was still too big on device (Kristin, testing
 * the round-72 APK: the avatar overlapped the bubble text) — but
 * NOT back to 28dp, which was too small: 30dp, in between.
 */
val GROUP_SENDER_AVATAR_SIZE: Dp = 30.dp

/**
 * Round 72 — the backing circle behind a group sender avatar is
 * 2dp wider than the avatar on every side (a 36dp backing for the
 * 32dp message avatar, 32dp for a 28dp typing avatar): the same
 * 2dp the old border stroke occupied, now as a solid disc, so the
 * ring reads slightly bigger too, as in her design.
 *
 * Round 73 — the ring grows 1dp on every side (Kristin: "increase
 * the border by 1px more... so that circle behind it just make 1px
 * more all around"): 3dp, so a 30dp message avatar gets a 36dp
 * backing and a 28dp typing avatar a 34dp one. The message
 * backing stays 36dp — the same size as round 72, so the avatar's
 * position and offsets ([GROUP_AVATAR_OFFSET_X],
 * [GROUP_AVATAR_OFFSET_Y]) are unchanged: the 30dp avatar sits
 * centred in the same 36dp disc, 1dp smaller on every side.
 */
val GROUP_AVATAR_BACKING_RING_WIDTH: Dp = 3.dp

/** Round 72 — the avatar's offset from the bubble's bottom-start corner (see [BubbleReactionOverlay]). */
val GROUP_AVATAR_OFFSET_X: Dp = (-10).dp

/**
 * Round 72 — how far the avatar hangs below the bubble's bottom
 * edge: 10dp (was 6dp). Her design's avatar sits lower, its centre
 * ~7dp above the bubble's bottom edge, so it overlaps the bubble
 * less and has breathing room above the next message. This is also
 * the bottom reserve [BubbleReactionOverlay] keeps for an
 * avatar-only bubble.
 */
val GROUP_AVATAR_OFFSET_Y: Dp = 10.dp

/** Round 72 — the bottom reserve for a bubble with a group avatar and no reaction (see [GROUP_AVATAR_OFFSET_Y]). */
val GROUP_AVATAR_BOTTOM_RESERVE: Dp = 10.dp

/**
 * Round 72 — the message row's start padding for an INCOMING
 * group message: 21dp (was 12dp for every message). Measured on
 * Kristin's design (image-4e905013.png, screen edge = the black
 * area's edge): her bubble starts ~21px in and her avatar ~12px
 * in, against ~10px / ~3px built — so the whole group row moves
 * in ~9dp and the avatar's backing lands ~11dp from the edge.
 * 1:1 and outgoing rows keep the 12dp start.
 */
val GROUP_MESSAGE_ROW_START_PADDING: Dp = 21.dp

/** Round 72 — the message row's start padding for every other message (unchanged). */
val MESSAGE_ROW_START_PADDING: Dp = 12.dp

/**
 * Round 72 — the extra start padding on a text bubble's timestamp
 * line when a group avatar is present: 16dp. The timestamp is
 * right-aligned, so on a wide bubble this changes nothing; on a
 * NARROW bubble (the timestamp is the widest line, e.g. "Mom
 * Cell" / "Right") it widens the bubble by 16dp and the time
 * starts at 32dp inside the bubble's left edge — 8dp clear of the
 * avatar photo's right edge (24dp) instead of starting 2dp
 * underneath it, jammed against the avatar.
 */
val GROUP_AVATAR_TIMESTAMP_START_PADDING: Dp = 16.dp

/**
 * Round 72 — the backing circle's diameter for an avatar of
 * [avatarSize]: the avatar plus the 3dp ring on each side
 * (round 73: was 2dp). Pure (no Compose), so plain-JVM testable.
 */
fun groupAvatarBackingSize(avatarSize: Dp): Dp =
    avatarSize + GROUP_AVATAR_BACKING_RING_WIDTH + GROUP_AVATAR_BACKING_RING_WIDTH

/**
 * Round 72 — the backing circle's colour for a [ringColor]
 * (see [ConversationBackground.avatarRingColor]), or `null`
 * for no backing circle at all. The three cases, preserved
 * from the old border stroke: `null` (no ring colour was
 * resolved) = the theme background; a colour = that colour
 * (a solid background colour, invisible where the avatar sits
 * on the background itself); [Color.Transparent] = NO backing
 * circle — over a background IMAGE, where a flat disc would
 * paint a halo over the photo. Pure, so plain-JVM testable.
 */
fun groupAvatarBackingColor(ringColor: Color?, themeBackground: Color): Color? = when {
    ringColor == null -> themeBackground
    ringColor == Color.Transparent -> null
    else -> ringColor
}

/**
 * Round 72 — the message row's start padding: the design's
 * 21dp for an incoming group message, 12dp for everything else.
 * Pure, so plain-JVM testable.
 *
 * Round 73 — the 21dp holds for EVERY incoming group bubble,
 * avatar or not: the avatar now shows only on the last bubble
 * of a sender run, and if the earlier bubbles dropped to 12dp
 * the run would read ragged (the last bubble indented). The
 * caller ([ThreadMessageItem]) passes `true` for an incoming
 * group message, so the run stays aligned and only the avatar
 * appears/disappears.
 */
fun groupMessageRowStartPadding(hasGroupAvatar: Boolean): Dp =
    if (hasGroupAvatar) GROUP_MESSAGE_ROW_START_PADDING else MESSAGE_ROW_START_PADDING

/**
 * Round 72 — the timestamp line's extra start padding: 16dp
 * when a group avatar hangs off the bubble (see
 * [GROUP_AVATAR_TIMESTAMP_START_PADDING]), 0dp otherwise.
 * Pure, so plain-JVM testable.
 */
fun groupAvatarTimestampStartPadding(hasGroupAvatar: Boolean): Dp =
    if (hasGroupAvatar) GROUP_AVATAR_TIMESTAMP_START_PADDING else 0.dp

/**
 * Round 71 — the photo URI for one member, from the group photo map
 * ([ThreadViewModel.UiState.memberPhotos], keyed by raw address):
 * the map keys are the conversation's address spellings, the
 * lookup address is a message sender's (or a typing sender's)
 * canonical spelling, so the match is canonical — a `+1` on one
 * side must not lose the photo (the list lock-badge bug was the
 * same mismatch, fixed the same way). `null` when no member photo
 * is known for the address.
 */
fun findMemberPhotoUri(address: String, memberPhotos: Map<String, String>): String? {
    val canonical = address.canonicalPhone()
    return memberPhotos.entries.firstOrNull { it.key.canonicalPhone() == canonical }?.value
}

/**
 * Round 71 — the avatar for one message's sender in a group:
 * the label is the sender's contact name from [memberNames] (keyed
 * by raw message address, the same key the bubbles use), falling
 * back to the raw address, and the photo comes from
 * [findMemberPhotoUri]. A sender with no name entry is not a
 * contact — the grey person glyph instead of digit initials.
 */
fun groupSenderAvatar(
    senderAddress: String,
    memberNames: Map<String, String>,
    memberPhotos: Map<String, String>,
    ringColor: Color? = null,
): GroupMessageAvatar {
    val name = memberNames[senderAddress]
    return GroupMessageAvatar(
        label = name ?: senderAddress,
        photoUri = findMemberPhotoUri(senderAddress, memberPhotos),
        isUnknownContact = name == null,
        ringColor = ringColor,
    )
}

/**
 * Round 71 — the avatars for the typers in a group, in typing
 * order: [names] runs parallel to [addresses] (the same order
 * [ThreadViewModel] resolves the typing names in), so each avatar
 * takes its label from the same index, falling back to the address
 * itself when the name has not resolved yet. A name that IS the
 * address is that fallback — the typer is not a known contact.
 */
fun resolveGroupTypingAvatars(
    addresses: List<String>,
    names: List<String>,
    memberPhotos: Map<String, String>,
    ringColor: Color? = null,
): List<GroupMessageAvatar> {
    return addresses.mapIndexed { index, address ->
        val name = names.getOrNull(index) ?: address
        GroupMessageAvatar(
            label = name,
            photoUri = findMemberPhotoUri(address, memberPhotos),
            isUnknownContact = name == address,
            ringColor = ringColor,
        )
    }
}

/**
 * Round 71 — one sender avatar circle: a [RelayAvatar] (photo, else
 * initials, else the grey glyph) with a 2dp ring in the thread
 * canvas colour drawn ON TOP of the circle, so where the circle
 * overlaps a bubble it reads as cut out of the background instead
 * of pasted on it. The ring is invisible where the circle sits on
 * the canvas itself. Same pattern as the group minis ([GroupMiniAvatar]).
 *
 * Round 71 (item 15) — the ring colour comes from the avatar
 * itself ([GroupMessageAvatar.ringColor], resolved by
 * [ConversationBackground.avatarRingColor]): the theme background
 * by default, the solid background colour when one is set, and
 * transparent (no ring) over a background image, where a flat
 * ring would paint a halo over the photo.
 *
 * Round 72 — the 2dp border stroke is GONE: a stroke renders as a
 * light, pixelated border on black backgrounds, and it is what
 * Kristin screenshotted. The ring is now a solid disc BEHIND the
 * avatar ([groupAvatarBackingColor], [groupAvatarBackingSize]):
 * slightly larger than the avatar (round 73: 3dp of ring on every
 * side, was 2dp), so the avatar has a clean edge with no stroke to
 * pixelate, and in the overlapping typing stack the front avatar's
 * backing cuts it out from the one behind. The three ring-colour cases are
 * unchanged — theme background by default, the solid background
 * colour when set, and NO backing circle at all over a background
 * image. The outer box is the backing size in every case (the
 * avatar stays centred), so the geometry never jumps when the
 * background changes.
 */
@Composable
fun GroupSenderAvatarCircle(
    avatar: GroupMessageAvatar,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val backingColor = groupAvatarBackingColor(
        ringColor = avatar.ringColor,
        themeBackground = MaterialTheme.colorScheme.background,
    )
    Box(
        modifier = modifier.size(groupAvatarBackingSize(size)),
        contentAlignment = Alignment.Center,
    ) {
        if (backingColor != null) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(backingColor, CircleShape),
            )
        }
        RelayAvatar(
            label = avatar.label,
            size = size,
            customUri = avatar.photoUri,
            isUnknownContact = avatar.isUnknownContact,
        )
    }
}
