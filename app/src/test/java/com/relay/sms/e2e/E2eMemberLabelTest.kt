/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2ePeerState
import org.junit.jupiter.api.Test

/**
 * The per-member Details label derivation: each group member's
 * peer state maps to the desktop member-row label, the verified
 * flag only counts over a live session, and only the encrypted
 * labels open a safety number.
 */
class E2eMemberLabelTest {

    @Test
    fun `encrypted member reads Encrypted, verified member reads Verified`() {
        assertThat(E2eMemberLabel.derive(E2ePeerState.ENCRYPTED, verified = false))
            .isEqualTo(E2eMemberLabel.Encrypted)
        assertThat(E2eMemberLabel.derive(E2ePeerState.ENCRYPTED, verified = true))
            .isEqualTo(E2eMemberLabel.Verified)
    }

    @Test
    fun `probing member reads Checking`() {
        assertThat(E2eMemberLabel.derive(E2ePeerState.PROBING, verified = false))
            .isEqualTo(E2eMemberLabel.Checking)
    }

    @Test
    fun `not-relay member reads NotOnRelay`() {
        assertThat(E2eMemberLabel.derive(E2ePeerState.NOT_RELAY, verified = false))
            .isEqualTo(E2eMemberLabel.NotOnRelay)
    }

    @Test
    fun `unknown or missing peer row reads NotChecked`() {
        assertThat(E2eMemberLabel.derive(E2ePeerState.UNKNOWN, verified = false))
            .isEqualTo(E2eMemberLabel.NotChecked)
        assertThat(E2eMemberLabel.derive(null, verified = false))
            .isEqualTo(E2eMemberLabel.NotChecked)
    }

    @Test
    fun `verified flag without a live session never reads Verified`() {
        assertThat(E2eMemberLabel.derive(E2ePeerState.PROBING, verified = true))
            .isEqualTo(E2eMemberLabel.Checking)
        assertThat(E2eMemberLabel.derive(null, verified = true))
            .isEqualTo(E2eMemberLabel.NotChecked)
    }

    @Test
    fun `only encrypted labels open a safety number`() {
        assertThat(E2eMemberLabel.Encrypted.opensSafetyNumber).isTrue()
        assertThat(E2eMemberLabel.Verified.opensSafetyNumber).isTrue()
        assertThat(E2eMemberLabel.Checking.opensSafetyNumber).isFalse()
        assertThat(E2eMemberLabel.NotOnRelay.opensSafetyNumber).isFalse()
        assertThat(E2eMemberLabel.NotChecked.opensSafetyNumber).isFalse()
    }
}
