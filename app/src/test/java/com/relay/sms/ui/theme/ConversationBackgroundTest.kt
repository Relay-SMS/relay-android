/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.theme

import androidx.compose.ui.graphics.Color
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.mapper.toDomain
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * Round 71 (item 15) — the per-chat background model: which
 * background counts as set, the dimming overlay the thread draws
 * over an image (per theme, driven by the stored brightness), the
 * brightness slider's visibility, and the group-avatar ring colour
 * over each background — plus the entity → domain round-trip that
 * carries the three stored columns.
 */
class ConversationBackgroundTest {

    private fun conversation(
        imagePath: String? = null,
        colorArgb: Int? = null,
        brightness: Float? = null,
    ) = Conversation(
        id = 7L,
        threadId = 42L,
        addresses = listOf(PhoneAddress.of("+33612345678")),
        displayName = "Alice",
        lastMessageAt = 1_700_000_000_000L,
        lastMessagePreview = "salut",
        unreadCount = 0,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
        backgroundImagePath = imagePath,
        backgroundColorArgb = colorArgb,
        backgroundBrightness = brightness,
    )

    @Test
    fun `no background resolves to null and is default`() {
        assertThat(ConversationBackground.from(conversation())).isNull()
        assertThat(ConversationBackground.from(null)).isNull()
        assertThat(ConversationBackground().isDefault).isTrue()
    }

    @Test
    fun `image background is set and shows the brightness slider`() {
        val background = ConversationBackground.from(
            conversation(imagePath = "chat-backgrounds/bg_7.jpg"),
        )
        assertThat(background).isNotNull()
        assertThat(background!!.hasImage).isTrue()
        assertThat(background.showsBrightnessSlider).isTrue()
        assertThat(background.isDefault).isFalse()
    }

    @Test
    fun `solid colour background hides the brightness slider`() {
        val background = ConversationBackground.from(conversation(colorArgb = 0xFF6F6A59.toInt()))
        assertThat(background).isNotNull()
        assertThat(background!!.hasImage).isFalse()
        assertThat(background.showsBrightnessSlider).isFalse()
        assertThat(background.isDefault).isFalse()
    }

    @Test
    fun `default dimming is half black in dark mode and thirty percent white in light mode`() {
        val background = ConversationBackground(imagePath = "chat-backgrounds/bg_7.jpg")
        assertThat(background.overlayAlpha(isDark = true)).isEqualTo(0.5f)
        assertThat(background.overlayAlpha(isDark = false)).isEqualTo(0.30f)
        assertThat(background.overlayColor(isDark = true)).isEqualTo(Color.Black)
        assertThat(background.overlayColor(isDark = false)).isEqualTo(Color.White)
    }

    @Test
    fun `full brightness means no dimming and zero brightness means fully dimmed`() {
        val brightest = ConversationBackground(imagePath = "x", brightness = 1f)
        assertThat(brightest.overlayAlpha(isDark = true)).isEqualTo(0f)
        assertThat(brightest.overlayAlpha(isDark = false)).isEqualTo(0f)
        val dimmest = ConversationBackground(imagePath = "x", brightness = 0f)
        assertThat(dimmest.overlayAlpha(isDark = true)).isEqualTo(1f)
        assertThat(dimmest.overlayAlpha(isDark = false)).isEqualTo(0.6f)
    }

    @Test
    fun `a stored brightness drives the overlay in both themes`() {
        val background = ConversationBackground(imagePath = "x", brightness = 0.75f)
        assertThat(background.overlayAlpha(isDark = true)).isEqualTo(0.25f)
        assertThat(background.overlayAlpha(isDark = false)).isEqualTo(0.15f)
    }

    @Test
    fun `brightness outside 0 to 1 is clamped`() {
        val over = ConversationBackground(imagePath = "x", brightness = 1.5f)
        assertThat(over.overlayAlpha(isDark = true)).isEqualTo(0f)
        val under = ConversationBackground(imagePath = "x", brightness = -0.5f)
        assertThat(under.overlayAlpha(isDark = true)).isEqualTo(1f)
        assertThat(under.overlayAlpha(isDark = false)).isEqualTo(0.6f)
    }

    @Test
    fun `solid colour and default backgrounds have no overlay`() {
        assertThat(ConversationBackground(colorArgb = 0xFF6F6A59.toInt()).overlayAlpha(true)).isNull()
        assertThat(ConversationBackground(colorArgb = 0xFF6F6A59.toInt()).overlayColor(true)).isNull()
        assertThat(ConversationBackground().overlayAlpha(false)).isNull()
        assertThat(ConversationBackground().overlayColor(false)).isNull()
    }

    @Test
    fun `avatar ring is the theme background by default and the solid colour over one`() {
        val theme = Color(0xFF1B1B1B)
        assertThat(ConversationBackground().avatarRingColor(theme)).isEqualTo(theme)
        val solid = ConversationBackground(colorArgb = 0xFF6F6A59.toInt())
        assertThat(solid.avatarRingColor(theme)).isEqualTo(Color(0xFF6F6A59.toInt()))
    }

    @Test
    fun `avatar ring is transparent over an image background so it cannot halo the photo`() {
        val image = ConversationBackground(imagePath = "chat-backgrounds/bg_7.jpg")
        assertThat(image.avatarRingColor(Color(0xFF1B1B1B))).isEqualTo(Color.Transparent)
    }

    @Test
    fun `entity to domain round-trips the background columns`() {
        val entity = ConversationEntity(
            id = 7L,
            threadId = 42L,
            addressesCsv = "+33612345678",
            displayName = "Alice",
            lastMessageAt = 1_700_000_000_000L,
            lastMessagePreview = "salut",
            backgroundImagePath = "chat-backgrounds/bg_7.jpg",
            backgroundColorArgb = null,
            backgroundBrightness = 0.75f,
        )
        val domain = entity.toDomain()
        assertThat(domain.backgroundImagePath).isEqualTo("chat-backgrounds/bg_7.jpg")
        assertThat(domain.backgroundColorArgb).isNull()
        assertThat(domain.backgroundBrightness).isEqualTo(0.75f)
        assertThat(ConversationBackground.from(domain)).isNotNull()
    }

    @Test
    fun `entity to domain round-trips a solid colour background`() {
        val entity = ConversationEntity(
            id = 7L,
            threadId = 42L,
            addressesCsv = "+33612345678",
            displayName = "Alice",
            lastMessageAt = 1_700_000_000_000L,
            lastMessagePreview = "salut",
            backgroundImagePath = null,
            backgroundColorArgb = 0xFF6F6A59.toInt(),
            backgroundBrightness = null,
        )
        val domain = entity.toDomain()
        assertThat(domain.backgroundColorArgb).isEqualTo(0xFF6F6A59.toInt())
        assertThat(domain.backgroundImagePath).isNull()
        assertThat(domain.backgroundBrightness).isNull()
    }

    @Test
    fun `entity to domain keeps a default background default`() {
        val entity = ConversationEntity(
            id = 7L,
            threadId = 42L,
            addressesCsv = "+33612345678",
            displayName = "Alice",
            lastMessageAt = 1_700_000_000_000L,
            lastMessagePreview = "salut",
        )
        assertThat(ConversationBackground.from(entity.toDomain())).isNull()
    }
}
