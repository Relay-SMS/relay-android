/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.scheduler

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.settings.VerificationCodeRetention
import org.junit.jupiter.api.Test

/**
 * Round 64 — the one-shot verification-code purge's fire-time
 * decision ([shouldPurgeVerificationCode]): Keep never purges, a
 * starred message never purges, a Vault message never purges, a
 * message younger than the CURRENT retention never purges (a
 * lengthened retention spares it), and a body that is not a
 * verification code never purges.
 */
class VerificationCodePurgeDecisionTest {

    private val now = 1_000_000_000L
    private val codeBody = "Your verification code is 123456"
    private val plainBody = "Hello, how are you?"

    @Test
    fun `a code older than the retention purges`() {
        assertThat(
            shouldPurgeVerificationCode(
                body = codeBody,
                date = now - 16L * 60L * 1_000L,
                starred = false,
                inVault = false,
                retention = VerificationCodeRetention.MIN_15,
                now = now,
            ),
        ).isTrue()
    }

    @Test
    fun `Keep never purges`() {
        assertThat(
            shouldPurgeVerificationCode(
                body = codeBody,
                date = now - 30L * 24L * 60L * 60L * 1_000L,
                starred = false,
                inVault = false,
                retention = VerificationCodeRetention.KEEP,
                now = now,
            ),
        ).isFalse()
    }

    @Test
    fun `a starred code never purges`() {
        assertThat(
            shouldPurgeVerificationCode(
                body = codeBody,
                date = now - 16L * 60L * 1_000L,
                starred = true,
                inVault = false,
                retention = VerificationCodeRetention.MIN_15,
                now = now,
            ),
        ).isFalse()
    }

    @Test
    fun `a Vault code never purges`() {
        assertThat(
            shouldPurgeVerificationCode(
                body = codeBody,
                date = now - 16L * 60L * 1_000L,
                starred = false,
                inVault = true,
                retention = VerificationCodeRetention.MIN_15,
                now = now,
            ),
        ).isFalse()
    }

    @Test
    fun `a code younger than the current retention never purges`() {
        // Scheduled under 15 min, retention since lengthened to 24 h:
        // the message is only 20 minutes old, so it is spared.
        assertThat(
            shouldPurgeVerificationCode(
                body = codeBody,
                date = now - 20L * 60L * 1_000L,
                starred = false,
                inVault = false,
                retention = VerificationCodeRetention.HOURS_24,
                now = now,
            ),
        ).isFalse()
    }

    @Test
    fun `a non-code body never purges`() {
        assertThat(
            shouldPurgeVerificationCode(
                body = plainBody,
                date = now - 16L * 60L * 1_000L,
                starred = false,
                inVault = false,
                retention = VerificationCodeRetention.MIN_15,
                now = now,
            ),
        ).isFalse()
    }
}
