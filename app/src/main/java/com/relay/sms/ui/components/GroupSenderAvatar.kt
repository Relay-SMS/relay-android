/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.ui.theme.ConversationBackground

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
 */
@Composable
fun GroupSenderAvatarCircle(
    avatar: GroupMessageAvatar,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.size(size)) {
        RelayAvatar(
            label = avatar.label,
            size = size,
            customUri = avatar.photoUri,
            isUnknownContact = avatar.isUnknownContact,
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .border(
                    2.dp,
                    avatar.ringColor ?: MaterialTheme.colorScheme.background,
                    CircleShape,
                ),
        )
    }
}
