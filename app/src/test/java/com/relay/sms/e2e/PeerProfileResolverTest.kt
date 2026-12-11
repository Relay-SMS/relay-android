/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.PeerProfileStore
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 74 — profile sync: the override rule, pinned per half
 * (name and avatar resolve independently): contact name >
 * pushed name > number; contact photo > pushed avatar > null
 * (the initial / default disc).
 */
class PeerProfileResolverTest {

    private val number = "+33612345678"
    private val pushed = PeerProfileStore.Record(
        displayName = "Bob",
        updatedAtMs = 1_000L,
        avatarHashHex = "0123456789abcdef",
    )

    @Test
    fun `no contact and no pushed profile falls back to the number and no avatar`() {
        val resolved = PeerProfileResolver.resolve(number, null, null, null, null)

        assertThat(resolved.displayName).isEqualTo(number)
        assertThat(resolved.avatarUri).isNull()
    }

    @Test
    fun `a pushed profile supplies the name and the avatar`() {
        val resolved = PeerProfileResolver.resolve(
            number,
            contactName = null,
            contactPhotoUri = null,
            peer = pushed,
            peerAvatarUri = "file://peer_avatars/33612345678.jpg",
        )

        assertThat(resolved.displayName).isEqualTo("Bob")
        assertThat(resolved.avatarUri).isEqualTo("file://peer_avatars/33612345678.jpg")
    }

    @Test
    fun `a contact name wins over the pushed name`() {
        val resolved = PeerProfileResolver.resolve(
            number,
            contactName = "Robert",
            contactPhotoUri = null,
            peer = pushed,
            peerAvatarUri = "file://peer.jpg",
        )

        assertThat(resolved.displayName).isEqualTo("Robert")
        // The avatar half is independent: no contact photo, so
        // the pushed avatar still shows.
        assertThat(resolved.avatarUri).isEqualTo("file://peer.jpg")
    }

    @Test
    fun `a contact photo wins over the pushed avatar`() {
        val resolved = PeerProfileResolver.resolve(
            number,
            contactName = null,
            contactPhotoUri = "content://contacts/photo",
            peer = pushed,
            peerAvatarUri = "file://peer.jpg",
        )

        assertThat(resolved.avatarUri).isEqualTo("content://contacts/photo")
        // The name half is independent: no contact name, so the
        // pushed name still shows.
        assertThat(resolved.displayName).isEqualTo("Bob")
    }

    @Test
    fun `a blank contact name counts as absent`() {
        val resolved = PeerProfileResolver.resolve(
            number,
            contactName = "   ",
            contactPhotoUri = null,
            peer = pushed,
            peerAvatarUri = null,
        )

        assertThat(resolved.displayName).isEqualTo("Bob")
    }

    @Test
    fun `a pushed avatar needs a hash - a hash-less record shows no avatar`() {
        val noAvatar = pushed.copy(avatarHashHex = null)
        val resolved = PeerProfileResolver.resolve(
            number,
            contactName = null,
            contactPhotoUri = null,
            peer = noAvatar,
            peerAvatarUri = "file://stale.jpg",
        )

        assertThat(resolved.displayName).isEqualTo("Bob")
        assertThat(resolved.avatarUri).isNull()
    }

    @Test
    fun `hasPushedProfile is true for a name-only or avatar-only record`() {
        assertThat(PeerProfileResolver.hasPushedProfile(pushed)).isTrue()
        assertThat(
            PeerProfileResolver.hasPushedProfile(pushed.copy(displayName = null)),
        ).isTrue()
        assertThat(
            PeerProfileResolver.hasPushedProfile(pushed.copy(avatarHashHex = null)),
        ).isTrue()
        assertThat(
            PeerProfileResolver.hasPushedProfile(
                PeerProfileStore.Record(null, 1_000L, null),
            ),
        ).isFalse()
        assertThat(PeerProfileResolver.hasPushedProfile(null)).isFalse()
    }

    @Test
    fun `address book off lets the pushed name and avatar win`() {
        val resolved = PeerProfileResolver.resolve(
            number,
            contactName = "Robert",
            contactPhotoUri = "content://contacts/photo",
            peer = pushed,
            peerAvatarUri = "file://peer.jpg",
            useAddressBookPhotos = false,
        )

        assertThat(resolved.displayName).isEqualTo("Bob")
        assertThat(resolved.avatarUri).isEqualTo("file://peer.jpg")
    }

    // Avatar fallback (2026-12-05): the photo/name halves on
    // their own, for surfaces that resolve outside [resolve].
    @Test
    fun `resolvePhoto - toggle on, no contact photo, Relay avatar shows`() {
        assertThat(
            PeerProfileResolver.resolvePhoto(true, null, "file://peer.jpg"),
        ).isEqualTo("file://peer.jpg")
        assertThat(
            PeerProfileResolver.resolvePhoto(true, "  ", "file://peer.jpg"),
        ).isEqualTo("file://peer.jpg")
    }

    @Test
    fun `resolvePhoto - toggle on contact wins, toggle off Relay wins`() {
        assertThat(
            PeerProfileResolver.resolvePhoto(
                true,
                "content://contacts/photo",
                "file://peer.jpg",
            ),
        ).isEqualTo("content://contacts/photo")
        assertThat(
            PeerProfileResolver.resolvePhoto(
                false,
                "content://contacts/photo",
                "file://peer.jpg",
            ),
        ).isEqualTo("file://peer.jpg")
        // Toggle OFF + no Relay avatar: NO contact photo
        // (initials instead) — Kristin 2026-12-05.
        assertThat(
            PeerProfileResolver.resolvePhoto(false, "content://contacts/photo", null),
        ).isNull()
        assertThat(PeerProfileResolver.resolvePhoto(true, null, null)).isNull()
    }

    @Test
    fun `resolveConversationPhoto - current 1-1 photo beats stale custom avatar`() {
        assertThat(
            PeerProfileResolver.resolveConversationPhoto(
                isGroup = false,
                customPhotoUri = "content://old-custom",
                resolvedPhotoUri = "content://contacts/photo",
            ),
        ).isEqualTo("content://contacts/photo")
        assertThat(
            PeerProfileResolver.resolveConversationPhoto(
                isGroup = false,
                customPhotoUri = "content://old-custom",
                resolvedPhotoUri = "file://peer.jpg",
            ),
        ).isEqualTo("file://peer.jpg")
        // With no current contact / Relay photo, the stored
        // custom image remains the fallback.
        assertThat(
            PeerProfileResolver.resolveConversationPhoto(
                isGroup = false,
                customPhotoUri = "content://old-custom",
                resolvedPhotoUri = null,
            ),
        ).isEqualTo("content://old-custom")
    }

    @Test
    fun `resolveConversationPhoto - group custom photo still wins`() {
        assertThat(
            PeerProfileResolver.resolveConversationPhoto(
                isGroup = true,
                customPhotoUri = "content://group-custom",
                resolvedPhotoUri = "content://contacts/photo",
            ),
        ).isEqualTo("content://group-custom")
        assertThat(
            PeerProfileResolver.resolveConversationPhoto(
                isGroup = true,
                customPhotoUri = "  ",
                resolvedPhotoUri = "content://contacts/photo",
            ),
        ).isEqualTo("content://contacts/photo")
    }

    @Test
    fun `resolveName - halves resolve independently of the photo`() {
        assertThat(
            PeerProfileResolver.resolveName(true, "Robert", "Bob"),
        ).isEqualTo("Robert")
        assertThat(
            PeerProfileResolver.resolveName(true, null, "Bob"),
        ).isEqualTo("Bob")
        assertThat(
            PeerProfileResolver.resolveName(true, "  ", "Bob"),
        ).isEqualTo("Bob")
        assertThat(
            PeerProfileResolver.resolveName(false, "Robert", "Bob"),
        ).isEqualTo("Bob")
        assertThat(
            PeerProfileResolver.resolveName(false, "Robert", null),
        ).isEqualTo("Robert")
        assertThat(PeerProfileResolver.resolveName(true, null, null)).isNull()
    }

    @Test
    fun `resolveCallName - contact only with toggle on, else Relay name`() {
        assertThat(PeerProfileResolver.resolveCallName(true, "Robert", "Bob"))
            .isEqualTo("Robert")
        assertThat(PeerProfileResolver.resolveCallName(true, null, "Bob"))
            .isEqualTo("Bob")
        assertThat(PeerProfileResolver.resolveCallName(false, "Robert", "Bob"))
            .isEqualTo("Bob")
        // Toggle off + no Relay name: null (popup shows the
        // number), never the old address-book name.
        assertThat(PeerProfileResolver.resolveCallName(false, "Robert", null))
            .isNull()
    }

    @Test
    fun `resolveGroupTitle - toggle off puts the Relay name in the group title`() {
        // Kristin, 2026-12-10: an SMS group (one Relay member,
        // one not) switched its photo to the Relay avatar with
        // address-book photos off, but the title kept the
        // contact name. The non-Relay member keeps theirs.
        val members = listOf(
            PeerProfileResolver.GroupMemberNames(number, "Robert", "Bob"),
            PeerProfileResolver.GroupMemberNames("+15551234567", "Michelle", null),
        )
        assertThat(
            PeerProfileResolver.resolveGroupTitle(false, members),
        ).isEqualTo("Bob, Michelle")
        assertThat(
            PeerProfileResolver.resolveGroupTitle(true, members),
        ).isEqualTo("Robert, Michelle")
    }

    @Test
    fun `resolveGroupTitle - unknown member keeps the number, none named is null`() {
        assertThat(
            PeerProfileResolver.resolveGroupTitle(
                false,
                listOf(
                    PeerProfileResolver.GroupMemberNames(number, "Robert", "Bob"),
                    PeerProfileResolver.GroupMemberNames("+15551234567", null, null),
                ),
            ),
        ).isEqualTo("Bob, +15551234567")
        assertThat(
            PeerProfileResolver.resolveGroupTitle(
                false,
                listOf(
                    PeerProfileResolver.GroupMemberNames(number, null, null),
                    PeerProfileResolver.GroupMemberNames("+15551234567", " ", null),
                ),
            ),
        ).isNull()
    }

    @Test
    fun `resolveGroupTitles - only a differing pushed-name group is emitted`() = runTest {
        val groups = listOf(
            PeerProfileResolver.GroupTitleInput(
                key = 1L,
                addresses = listOf(number, "+15551234567"),
                storedTitle = "Robert, Michelle",
            ),
            PeerProfileResolver.GroupTitleInput(
                key = 2L,
                addresses = listOf("+15557654321", "+15551234567"),
                storedTitle = "Alice, Michelle",
            ),
        )
        val contactNames = mapOf(
            number to "Robert",
            "+15551234567" to "Michelle",
            "+15557654321" to "Alice",
        )
        val titles = PeerProfileResolver.resolveGroupTitles(
            useAddressBookPhotos = false,
            groups = groups,
            pushedName = { raw -> if (raw == number) "Bob" else null },
            contactName = { raw -> contactNames[raw] },
        )
        // Group 2 has no pushed name: no entry, stored title stands.
        assertThat(titles).containsExactly(1L, "Bob, Michelle")
        // Toggle on recomposes to the stored title: no entry.
        val titlesOn = PeerProfileResolver.resolveGroupTitles(
            useAddressBookPhotos = true,
            groups = groups,
            pushedName = { raw -> if (raw == number) "Bob" else null },
            contactName = { raw -> contactNames[raw] },
        )
        assertThat(titlesOn).isEmpty()
    }

    @Test
    fun `address book off falls back to contact name but never contact photo`() {
        val resolved = PeerProfileResolver.resolve(
            number,
            contactName = "Robert",
            contactPhotoUri = "content://contacts/photo",
            peer = null,
            peerAvatarUri = null,
            useAddressBookPhotos = false,
        )

        assertThat(resolved.displayName).isEqualTo("Robert")
        assertThat(resolved.avatarUri).isNull()
    }
}
