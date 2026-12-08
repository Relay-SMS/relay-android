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
    fun `classification pending only until first names read`() {
        // Kristin 2026-12-07: opening an E2E thread flashed
        // a grey receiving card per HD chunk before the
        // key-names flow's first read classified them.
        val ids = listOf("file-a", "file-b")
        // First open, nothing known, flow not emitted: pending.
        assertThat(hdClassificationPending(ids, emptyMap(), false)).isTrue()
        // Reopen with names cached this process: classify now.
        assertThat(
            hdClassificationPending(
                ids,
                mapOf("file-a" to "relay-media-x-1-of-2.jpg.part", "file-b" to "photo.jpg"),
                false,
            ),
        ).isFalse()
        // Flow emitted (genuinely keyless parts included):
        // no longer pending, their receiving cards may show.
        assertThat(hdClassificationPending(ids, emptyMap(), true)).isFalse()
        // No encrypted parts: never pending (tablet/plain).
        assertThat(hdClassificationPending(emptyList(), emptyMap(), false)).isFalse()
    }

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
    fun `completed transfer shows no loader during reassembly`() {
        assertThat(hdProgressKind(complete = true))
            .isEqualTo(HdProgressKind.None)
        assertThat(
            hdProgressKind(complete = true, knownFraction = false),
        ).isEqualTo(HdProgressKind.None)
    }

    @Test
    fun `completed transfer renders media or nothing, never a placeholder`() {
        assertThat(
            hdTransferRender(complete = true, hasPreview = true),
        ).isEqualTo(HdTransferRender.Media)
        assertThat(
            hdTransferRender(complete = true, hasPreview = false),
        ).isEqualTo(HdTransferRender.Nothing)
        assertThat(
            hdTransferRender(complete = false, hasPreview = true),
        ).isEqualTo(HdTransferRender.Progress)
        assertThat(
            hdTransferRender(
                complete = true,
                failedChunkCount = 1,
                hasPreview = true,
            ),
        ).isEqualTo(HdTransferRender.Retry)
    }

    @Test
    fun `incomplete and failed transfers keep their loader`() {
        assertThat(hdProgressKind(complete = false))
            .isEqualTo(HdProgressKind.Determinate)
        assertThat(
            hdProgressKind(complete = false, knownFraction = false),
        ).isEqualTo(HdProgressKind.Indeterminate)
        assertThat(
            hdProgressKind(complete = true, failedChunkCount = 1),
        ).isEqualTo(HdProgressKind.Determinate)
    }

    @Test
    fun `pill reserves its final total over total width`() {
        // The pill must not resize as chunks arrive: it reserves
        // the widest text it will ever show from the first chunk.
        val early = HdTransferBytes(
            transferredBytes = 3L * 1024 * 1024,
            totalBytes = 14L * 1024 * 1024,
        )
        assertThat(hdTransferPillReserveText(early))
            .isEqualTo("14.0/14.0 MB")
        val late = HdTransferBytes(
            transferredBytes = 14L * 1024 * 1024,
            totalBytes = 14L * 1024 * 1024,
        )
        assertThat(hdTransferPillReserveText(late))
            .isEqualTo(formatHdTransferMb(late))
    }

    @Test
    fun `window-sliced send never shows failure or retry`() {
        // Kristin 2026-12-06: a delivered 64-part HD video in a
        // 50-row window classified as parts 15..64 — partial
        // MB, an old "last chunk", stall timer fired, and
        // "Couldn't send" + Retry showed until a scroll paged
        // the rest in. A sliced tail is not a failed send.
        val sliced = (15..64).toList()
        assertThat(hdTransferWindowSliced(sliced)).isTrue()
        assertThat(hdTransferWindowSliced((1..64).toList())).isFalse()
        assertThat(hdTransferWindowSliced(emptyList())).isFalse()
        val stallMs = 10L * 60 * 1000
        val now = 100L * stallMs
        assertThat(
            hdSendingFailureVisible(
                partIndices = sliced,
                failedChunkCount = 0,
                lastChunkDateMs = now - 2 * stallMs,
                nowMs = now,
                stallMs = stallMs,
            ),
        ).isFalse()
        assertThat(
            hdSendingFailureVisible(
                partIndices = sliced,
                failedChunkCount = 1,
                lastChunkDateMs = now,
                nowMs = now,
                stallMs = stallMs,
            ),
        ).isFalse()
    }

    @Test
    fun `genuinely failed or stalled send still shows retry`() {
        val stallMs = 10L * 60 * 1000
        val now = 100L * stallMs
        // Failed chunk, fully loaded transfer.
        assertThat(
            hdSendingFailureVisible(
                partIndices = (1..64).toList(),
                failedChunkCount = 1,
                lastChunkDateMs = now,
                nowMs = now,
                stallMs = stallMs,
            ),
        ).isTrue()
        // Stalled mid-send: first part present, later parts
        // never created, no new chunk past the stall timer.
        assertThat(
            hdSendingFailureVisible(
                partIndices = (1..20).toList(),
                failedChunkCount = 0,
                lastChunkDateMs = now - stallMs - 1,
                nowMs = now,
                stallMs = stallMs,
            ),
        ).isTrue()
        // Still dispatching: recent chunk, no failure.
        assertThat(
            hdSendingFailureVisible(
                partIndices = (1..20).toList(),
                failedChunkCount = 0,
                lastChunkDateMs = now - 1000,
                nowMs = now,
                stallMs = stallMs,
            ),
        ).isFalse()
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
