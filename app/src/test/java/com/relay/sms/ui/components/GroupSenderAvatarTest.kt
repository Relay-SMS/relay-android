/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 71 — the group sender-avatar resolvers: a message sender's
 * avatar ([groupSenderAvatar]) and the typers' avatars
 * ([resolveGroupTypingAvatars]). The photo lookup is canonical, so
 * a `+1` (or formatting) on one side of the maps must not lose the
 * photo — the same mismatch the list lock badge had.
 */
class GroupSenderAvatarTest {

    @Test fun `known sender resolves name and photo`() {
        val avatar = groupSenderAvatar(
            senderAddress = "+15551234567",
            memberNames = mapOf("+15551234567" to "Michelle"),
            memberPhotos = mapOf("+15551234567" to "content://photo/1"),
        )
        assertThat(avatar.label).isEqualTo("Michelle")
        assertThat(avatar.photoUri).isEqualTo("content://photo/1")
        assertThat(avatar.isUnknownContact).isFalse()
    }

    @Test fun `photo matches across the +1 spelling`() {
        val avatar = groupSenderAvatar(
            senderAddress = "+15551234567",
            memberNames = mapOf("+15551234567" to "Michelle"),
            memberPhotos = mapOf("5551234567" to "content://photo/1"),
        )
        assertThat(avatar.photoUri).isEqualTo("content://photo/1")
    }

    @Test fun `photo matches across formatting`() {
        val avatar = groupSenderAvatar(
            senderAddress = "+15551234567",
            memberNames = mapOf("+15551234567" to "Michelle"),
            memberPhotos = mapOf("(555) 123-4567" to "content://photo/1"),
        )
        assertThat(avatar.photoUri).isEqualTo("content://photo/1")
    }

    @Test fun `unknown sender falls back to the address`() {
        val avatar = groupSenderAvatar(
            senderAddress = "+15551234567",
            memberNames = emptyMap(),
            memberPhotos = emptyMap(),
        )
        assertThat(avatar.label).isEqualTo("+15551234567")
        assertThat(avatar.photoUri).isNull()
        assertThat(avatar.isUnknownContact).isTrue()
    }

    @Test fun `unknown sender still finds a photo by canonical match`() {
        val avatar = groupSenderAvatar(
            senderAddress = "+15551234567",
            memberNames = emptyMap(),
            memberPhotos = mapOf("5551234567" to "content://photo/1"),
        )
        assertThat(avatar.label).isEqualTo("+15551234567")
        assertThat(avatar.photoUri).isEqualTo("content://photo/1")
        assertThat(avatar.isUnknownContact).isTrue()
    }

    @Test fun `known sender without a photo has a null photo`() {
        val avatar = groupSenderAvatar(
            senderAddress = "+15551234567",
            memberNames = mapOf("+15551234567" to "Michelle"),
            memberPhotos = emptyMap(),
        )
        assertThat(avatar.label).isEqualTo("Michelle")
        assertThat(avatar.photoUri).isNull()
        assertThat(avatar.isUnknownContact).isFalse()
    }

    @Test fun `findMemberPhotoUri returns null when nothing matches`() {
        assertThat(findMemberPhotoUri("+15551234567", emptyMap())).isNull()
        assertThat(
            findMemberPhotoUri(
                "+15551234567",
                mapOf("+33612345678" to "content://photo/1"),
            ),
        ).isNull()
    }

    @Test fun `typing avatars keep order and resolve photos`() {
        val avatars = resolveGroupTypingAvatars(
            addresses = listOf("+15551234567", "+33612345678"),
            names = listOf("Michelle", "Marc"),
            memberPhotos = mapOf(
                "5551234567" to "content://photo/1",
                "+33612345678" to "content://photo/2",
            ),
        )
        assertThat(avatars).hasSize(2)
        assertThat(avatars[0].label).isEqualTo("Michelle")
        assertThat(avatars[0].photoUri).isEqualTo("content://photo/1")
        assertThat(avatars[0].isUnknownContact).isFalse()
        assertThat(avatars[1].label).isEqualTo("Marc")
        assertThat(avatars[1].photoUri).isEqualTo("content://photo/2")
        assertThat(avatars[1].isUnknownContact).isFalse()
    }

    @Test fun `typing name fallback is the address itself`() {
        val avatars = resolveGroupTypingAvatars(
            addresses = listOf("+15551234567", "+33612345678"),
            names = listOf("Michelle"),
            memberPhotos = emptyMap(),
        )
        assertThat(avatars).hasSize(2)
        assertThat(avatars[0].label).isEqualTo("Michelle")
        assertThat(avatars[0].isUnknownContact).isFalse()
        assertThat(avatars[1].label).isEqualTo("+33612345678")
        assertThat(avatars[1].isUnknownContact).isTrue()
    }

    @Test fun `typing avatars of an empty list is empty`() {
        assertThat(
            resolveGroupTypingAvatars(
                addresses = emptyList(),
                names = emptyList(),
                memberPhotos = emptyMap(),
            ),
        ).isEmpty()
    }

    /**
     * Round 72 — the backing circle behind a group sender avatar:
     * 2dp wider than the avatar on every side (the same 2dp the
     * old border stroke occupied), so a 32dp message avatar gets a
     * 36dp backing and a 28dp typing avatar a 32dp one.
     * Round 73 — the ring grows to 3dp on every side (Kristin:
     * "increase the border by 1px more"), so a 30dp message
     * avatar keeps its 36dp backing and a 28dp typing avatar gets
     * a 34dp one.
     */
    @Test fun `backing circle is 3dp wider than the avatar on every side`() {
        assertThat(groupAvatarBackingSize(30.dp)).isEqualTo(36.dp)
        assertThat(groupAvatarBackingSize(28.dp)).isEqualTo(34.dp)
    }

    /**
     * Round 73 — the message avatar is 30dp, not 32dp (too big on
     * device) and not 28dp (too small), with the 3dp backing ring.
     */
    @Test fun `message avatar is 30dp with a 3dp backing ring`() {
        assertThat(GROUP_SENDER_AVATAR_SIZE).isEqualTo(30.dp)
        assertThat(GROUP_AVATAR_BACKING_RING_WIDTH).isEqualTo(3.dp)
    }

    /**
     * Round 72 — the backing circle's colour, the three ring
     * cases preserved from the old border stroke: no ring colour
     * resolved = the theme background, a colour = that colour
     * (a solid background colour), transparent = NO backing
     * circle at all over a background image.
     */
    @Test fun `backing colour is the theme background when no ring colour resolved`() {
        assertThat(groupAvatarBackingColor(null, Color(0xFF1B1B1B))).isEqualTo(Color(0xFF1B1B1B))
    }

    @Test fun `backing colour is the solid background colour when one is set`() {
        assertThat(
            groupAvatarBackingColor(Color(0xFF6F6A59), Color(0xFF1B1B1B)),
        ).isEqualTo(Color(0xFF6F6A59))
    }

    @Test fun `backing circle is absent over a background image`() {
        assertThat(
            groupAvatarBackingColor(Color.Transparent, Color(0xFF1B1B1B)),
        ).isNull()
    }

    /**
     * Round 72 — the message row's start padding, measured on
     * Kristin's design: an incoming group message starts 21dp
     * in (her bubble ~21px, her avatar ~12px from the screen
     * edge), every other message keeps 12dp.
     */
    @Test fun `group message row starts 21dp in, other rows keep 12dp`() {
        assertThat(groupMessageRowStartPadding(true)).isEqualTo(21.dp)
        assertThat(groupMessageRowStartPadding(false)).isEqualTo(12.dp)
    }

    /**
     * Round 72 — the timestamp line's extra start padding with a
     * group avatar: 16dp, so the time on a narrow bubble starts
     * 8dp clear of the avatar photo instead of jammed against
     * it; 0dp without an avatar.
     */
    @Test fun `timestamp start padding is 16dp with a group avatar, 0dp without`() {
        assertThat(groupAvatarTimestampStartPadding(true)).isEqualTo(16.dp)
        assertThat(groupAvatarTimestampStartPadding(false)).isEqualTo(0.dp)
    }
}
