/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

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
}
