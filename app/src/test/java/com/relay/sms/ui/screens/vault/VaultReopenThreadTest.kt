/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.vault

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Returning from an external viewer: session still open ⇒ stay in
 * the same Vault thread (never pop to the Vault list); actually
 * relocked ⇒ gate first, then that same thread reopens — and
 * never before every reveal condition holds.
 */
class VaultReopenThreadTest {

    private fun shouldReopen(
        reopenConversationId: Long? = 7L,
        gateResolved: Boolean = true,
        pinGateOpen: Boolean = false,
        unlocked: Boolean? = true,
        sessionOpen: Boolean = true,
        resumed: Boolean = true,
        alreadyReopened: Boolean = false,
    ) = shouldReopenVaultThread(
        reopenConversationId = reopenConversationId,
        gateResolved = gateResolved,
        pinGateOpen = pinGateOpen,
        unlocked = unlocked,
        sessionOpen = sessionOpen,
        resumed = resumed,
        alreadyReopened = alreadyReopened,
    )

    @Test
    fun `session still open at resume stays in the thread`() {
        // Fresh hidden read false (session open), even though the
        // retained StateFlow replayed a stale true on return.
        assertThat(shouldLeaveForVaultGate(hiddenAtResume = false)).isFalse()
    }

    @Test
    fun `actual relock at resume leaves for the gate`() {
        assertThat(shouldLeaveForVaultGate(hiddenAtResume = true)).isTrue()
    }

    @Test
    fun `reopens only after the gate passes`() {
        assertThat(shouldReopen()).isTrue()
        assertThat(shouldReopen(reopenConversationId = null)).isFalse()
        assertThat(shouldReopen(gateResolved = false)).isFalse()
        assertThat(shouldReopen(pinGateOpen = true)).isFalse()
        assertThat(shouldReopen(unlocked = null)).isFalse()
        assertThat(shouldReopen(unlocked = false)).isFalse()
        assertThat(shouldReopen(sessionOpen = false)).isFalse()
    }

    @Test
    fun `consumed reopen never forces the thread again`() {
        // Intentional Back from the reopened thread: the entry
        // argument is consumed, so the Vault list reveals.
        assertThat(effectiveVaultReopenId(7L, consumed = false)).isEqualTo(7L)
        assertThat(effectiveVaultReopenId(7L, consumed = true)).isNull()
        assertThat(effectiveVaultReopenId(null, consumed = false)).isNull()
    }

    @Test
    fun `never reopens from under another screen or twice`() {
        assertThat(shouldReopen(resumed = false)).isFalse()
        assertThat(shouldReopen(alreadyReopened = true)).isFalse()
    }
}
