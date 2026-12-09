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
 * Avatar self-heal — which photo an avatar renders: the
 * custom URI first, the resolved contact / Relay photo
 * behind it, and initials (null) when both are absent or
 * failed. A dead custom URI must never leave an empty
 * circle while a good contact photo exists.
 */
class RelayAvatarPhotoSourceTest {

    @Test
    fun `custom wins over fallback`() {
        assertThat(avatarPhotoSource("custom", "contact", null))
            .isEqualTo("custom")
    }

    @Test
    fun `failed custom falls through to fallback`() {
        assertThat(avatarPhotoSource("custom", "contact", "custom"))
            .isEqualTo("contact")
    }

    @Test
    fun `failed fallback leaves initials`() {
        assertThat(avatarPhotoSource(null, "contact", "contact"))
            .isNull()
    }

    @Test
    fun `no photo at all leaves initials`() {
        assertThat(avatarPhotoSource(null, null, null)).isNull()
        assertThat(avatarPhotoSource("", "  ", null)).isNull()
    }

    @Test
    fun `stable uri gets a new cache key per version`() {
        // The own avatar always overwrites the same file path;
        // without the version in the key Coil served the old
        // bitmap until Settings was left and re-entered.
        val uri = "file:///files/profile_avatar.jpg"
        assertThat(avatarPhotoCacheKey(uri, "hash-a")).isEqualTo("$uri#hash-a")
        assertThat(avatarPhotoCacheKey(uri, "hash-b"))
            .isNotEqualTo(avatarPhotoCacheKey(uri, "hash-a"))
        assertThat(avatarPhotoCacheKey(uri, null)).isNull()
        assertThat(avatarPhotoCacheKey(uri, "  ")).isNull()
    }
}
