/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Invite-link evidence: the download link counts in its invite
 * forms, the legacy bare domain counts only with the invite
 * wording, and lookalike hosts never count.
 */
class RelayInviteEvidenceTest {

    @Test
    fun `the invite message counts`() {
        assertThat(
            RelayInviteEvidence.isInviteEvidence(
                "Join me on Relay for private SMS messaging across your " +
                    "devices. https://getrelaysms.com/download/",
            ),
        ).isTrue()
    }

    @Test
    fun `download link forms count`() {
        assertThat(RelayInviteEvidence.isInviteEvidence("getrelaysms.com/download")).isTrue()
        assertThat(
            RelayInviteEvidence.isInviteEvidence("see www.getrelaysms.com/download/ please"),
        ).isTrue()
        assertThat(
            RelayInviteEvidence.isInviteEvidence("http://getrelaysms.com/download?x=1"),
        ).isTrue()
        assertThat(
            RelayInviteEvidence.isInviteEvidence("HTTPS://GETRELAYSMS.COM/DOWNLOAD/"),
        ).isTrue()
    }

    @Test
    fun `legacy bare domain counts only with the invite wording`() {
        assertThat(
            RelayInviteEvidence.isInviteEvidence(
                "Join me on Relay! https://getrelaysms.com",
            ),
        ).isTrue()
        assertThat(
            RelayInviteEvidence.isInviteEvidence("check out getrelaysms.com sometime"),
        ).isFalse()
    }

    @Test
    fun `lookalike hosts never count`() {
        assertThat(
            RelayInviteEvidence.isInviteEvidence(
                "Join me on Relay https://evilgetrelaysms.com/download/",
            ),
        ).isFalse()
        assertThat(
            RelayInviteEvidence.isInviteEvidence(
                "Join me on Relay https://getrelaysms.com.evil.example/download/",
            ),
        ).isFalse()
        assertThat(
            RelayInviteEvidence.isInviteEvidence(
                "Join me on Relay https://sub.getrelaysms.com/download/",
            ),
        ).isFalse()
    }

    @Test
    fun `ordinary texts do not count`() {
        assertThat(RelayInviteEvidence.isInviteEvidence("Hi there")).isFalse()
        assertThat(RelayInviteEvidence.isInviteEvidence("")).isFalse()
        assertThat(
            RelayInviteEvidence.isInviteEvidence("the download page is getrelaysms dot com"),
        ).isFalse()
    }
}
