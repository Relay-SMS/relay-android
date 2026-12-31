/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-08 — over 64 MB warns (Proceed/Cancel), it is
 * not refused; only the 512 MB safety ceiling refuses.
 */
class LargeAttachmentPolicyTest {

    @Test fun `at or under 64 MB proceeds without a warning`() {
        assertThat(LargeAttachmentPolicy.decision(0L))
            .isEqualTo(LargeAttachmentPolicy.Decision.Proceed)
        assertThat(
            LargeAttachmentPolicy.decision(LargeAttachmentPolicy.WARN_BYTES),
        ).isEqualTo(LargeAttachmentPolicy.Decision.Proceed)
    }

    @Test fun `over 64 MB warns instead of refusing`() {
        assertThat(
            LargeAttachmentPolicy.decision(
                LargeAttachmentPolicy.WARN_BYTES + 1,
            ),
        ).isEqualTo(LargeAttachmentPolicy.Decision.Warn)
        assertThat(
            LargeAttachmentPolicy.decision(
                LargeAttachmentPolicy.CEILING_BYTES,
            ),
        ).isEqualTo(LargeAttachmentPolicy.Decision.Warn)
    }

    @Test fun `over the safety ceiling refuses`() {
        assertThat(
            LargeAttachmentPolicy.decision(
                LargeAttachmentPolicy.CEILING_BYTES + 1,
            ),
        ).isEqualTo(LargeAttachmentPolicy.Decision.RefuseTooLarge)
    }

    @Test fun `established direct skips the warning, MMS path keeps it`() {
        // Kristin 2026-12-31: established Relay direct rides
        // the file without the popup; not-connected (the MMS
        // path, including direct merely enabled/connecting)
        // still warns. The ceiling refusal is not skipped.
        assertThat(
            LargeAttachmentPolicy.decision(
                LargeAttachmentPolicy.WARN_BYTES + 1,
                directEstablished = true,
            ),
        ).isEqualTo(LargeAttachmentPolicy.Decision.Proceed)
        assertThat(
            LargeAttachmentPolicy.decision(
                LargeAttachmentPolicy.WARN_BYTES + 1,
                directEstablished = false,
            ),
        ).isEqualTo(LargeAttachmentPolicy.Decision.Warn)
        assertThat(
            LargeAttachmentPolicy.decision(
                LargeAttachmentPolicy.CEILING_BYTES + 1,
                directEstablished = true,
            ),
        ).isEqualTo(LargeAttachmentPolicy.Decision.RefuseTooLarge)
    }

    @Test fun `unknown size proceeds to the bounded copy`() {
        assertThat(LargeAttachmentPolicy.decision(null))
            .isEqualTo(LargeAttachmentPolicy.Decision.Proceed)
    }
}
