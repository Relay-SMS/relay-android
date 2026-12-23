/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.linkeddevices

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The Download desktop apps row (Kristin, 2026-12-22) opens the
 * website download page anchored to its desktop-apps section —
 * the fragment is the whole point of the row, so pin it.
 */
class LinkedDevicesDownloadTest {

    @Test fun `download row opens the desktop section of the download page`() {
        assertThat(DESKTOP_DOWNLOAD_URL)
            .isEqualTo("https://getrelaysms.com/download/#desktop")
    }
}
