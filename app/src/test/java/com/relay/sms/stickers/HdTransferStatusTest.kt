/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The HD bottom-right pill: transferred/total MB replacing the
 * time during a transfer (Kristin 2026-12-06). The wire name
 * carries only the chunk count, so a missing chunk estimates at
 * full chunk size; the final chunk (or the sender's preview
 * copy) makes the total exact.
 */
class HdTransferStatusTest {

    private val chunk = 220L * 1024

    @Test
    fun `missing chunks estimate at full chunk size`() {
        val bytes = hdTransferBytes(
            presentBytes = 2 * chunk,
            presentParts = 2,
            totalParts = 5,
        )

        assertThat(bytes.transferredBytes).isEqualTo(2 * chunk)
        assertThat(bytes.totalBytes).isEqualTo(5 * chunk)
        assertThat(formatHdTransferMb(bytes)).isEqualTo("0.4/1.1 MB")
    }

    @Test
    fun `final chunk present makes the total exact`() {
        // A 1.0 MiB file: four full chunks plus a short final one.
        val total = 1024L * 1024
        val present = 2 * chunk + (total - 4 * chunk)
        val bytes = hdTransferBytes(
            presentBytes = present,
            presentParts = 3,
            totalParts = 5,
        )

        assertThat(bytes.totalBytes).isEqualTo(present + 2 * chunk)
        assertThat(formatHdTransferMb(bytes)).isEqualTo("0.6/1.0 MB")
    }

    @Test
    fun `sender preview length is the exact total`() {
        val bytes = hdTransferBytes(
            presentBytes = chunk,
            presentParts = 1,
            totalParts = 5,
            exactTotalBytes = 1024L * 1024,
        )

        assertThat(formatHdTransferMb(bytes)).isEqualTo("0.2/1.0 MB")
    }

    @Test
    fun `total never reads below transferred`() {
        val bytes = hdTransferBytes(
            presentBytes = 3 * chunk,
            presentParts = 3,
            totalParts = 3,
            exactTotalBytes = chunk,
        )

        assertThat(bytes.totalBytes).isEqualTo(3 * chunk)
    }

    @Test
    fun `one decimal on both sides`() {
        val bytes = HdTransferBytes(
            transferredBytes = 300L * 1024,
            totalBytes = 1024L * 1024,
        )

        assertThat(formatHdTransferMb(bytes)).isEqualTo("0.3/1.0 MB")
    }
}
