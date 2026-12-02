/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.details

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The Files tab's download icon ([detailsFileShowsDownload]):
 * every file row shows it — fetch in client mode, save-a-copy
 * in hub mode — not just audio rows. The only row without it
 * is one with no bytes and nothing to fetch, where a save
 * button would be a dead tap. The note panel's Files rows
 * share the composable and the gate.
 */
class DetailsFileDownloadIconTest {

    @Test
    fun `a row needing download shows the icon`() {
        assertThat(detailsFileShowsDownload(needsDownload = true, localUri = "")).isTrue()
    }

    @Test
    fun `a row with bytes shows the icon whatever its type`() {
        // The gate takes no MIME type: a PDF, a vCard and an
        // audio clip with a local URI all show the save icon.
        assertThat(
            detailsFileShowsDownload(needsDownload = false, localUri = "/files/a.pdf"),
        ).isTrue()
        assertThat(
            detailsFileShowsDownload(needsDownload = false, localUri = "content://mms/part/3"),
        ).isTrue()
    }

    @Test
    fun `a row with no bytes and nothing to fetch shows no icon`() {
        assertThat(detailsFileShowsDownload(needsDownload = false, localUri = "")).isFalse()
        assertThat(detailsFileShowsDownload(needsDownload = false, localUri = "  ")).isFalse()
    }
}
