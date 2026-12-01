/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.vault

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * Round 72 — the Vault top search pill filters the vault rows by
 * contact name, number or last-message preview.
 */
class VaultSearchFilterTest {

    private fun conversation(
        displayName: String? = "Alice",
        rawNumber: String = "+15551234567",
        preview: String? = "hello",
    ) = Conversation(
        id = 1L,
        threadId = 1L,
        addresses = listOf(PhoneAddress.of(rawNumber)),
        displayName = displayName,
        lastMessageAt = 1000L,
        lastMessagePreview = preview,
        unreadCount = 0,
        pinned = false,
        archived = false,
        muted = false,
        inVault = true,
        draft = null,
    )

    @Test
    fun `blank query matches everything`() {
        assertThat(vaultQueryMatches(conversation(), "")).isTrue()
        assertThat(vaultQueryMatches(conversation(), "   ")).isTrue()
    }

    @Test
    fun `name matches case-insensitively`() {
        assertThat(vaultQueryMatches(conversation(), "alice")).isTrue()
        assertThat(vaultQueryMatches(conversation(), "ALICE")).isTrue()
        assertThat(vaultQueryMatches(conversation(), "lic")).isTrue()
        assertThat(vaultQueryMatches(conversation(), "bob")).isFalse()
    }

    @Test
    fun `number matches raw and normalized forms`() {
        assertThat(vaultQueryMatches(conversation(), "+15551234567")).isTrue()
        assertThat(vaultQueryMatches(conversation(), "5551234567")).isTrue()
        assertThat(vaultQueryMatches(conversation(), "999")).isFalse()
    }

    @Test
    fun `last-message preview matches`() {
        assertThat(vaultQueryMatches(conversation(), "hello")).isTrue()
        assertThat(vaultQueryMatches(conversation(), "HELLO")).isTrue()
        assertThat(vaultQueryMatches(conversation(), "goodbye")).isFalse()
    }

    @Test
    fun `null name and preview do not crash and still match the number`() {
        val conv = conversation(displayName = null, preview = null)
        assertThat(vaultQueryMatches(conv, "5551234567")).isTrue()
        assertThat(vaultQueryMatches(conv, "alice")).isFalse()
    }
}
