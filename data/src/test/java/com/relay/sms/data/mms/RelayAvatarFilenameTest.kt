/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.mms

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** The avatar-MMS part shape: strict name + opaque MIME, both. */
class RelayAvatarFilenameTest {

    @Test
    fun `fileNameFor round-trips through parse`() {
        val name = RelayAvatarFilename.fileNameFor("0123456789abcdef", 1_700_000_000_000L)
        assertThat(name).isEqualTo("relay-avatar-0123456789abcdef-1700000000000.bin")
        assertThat(RelayAvatarFilename.parse(name))
            .isEqualTo(RelayAvatarFilename.Parsed("0123456789abcdef", 1_700_000_000_000L))
    }

    @Test
    fun `near misses parse to null`() {
        assertThat(RelayAvatarFilename.parse("relay-avatar-0123456789abcde-1.bin")).isNull()
        assertThat(RelayAvatarFilename.parse("relay-avatar-0123456789ABCDEF-1.bin")).isNull()
        assertThat(RelayAvatarFilename.parse("relay-avatar-0123456789abcdef-0.bin")).isNull()
        assertThat(RelayAvatarFilename.parse("relay-avatar-0123456789abcdef.jpg")).isNull()
        assertThat(RelayAvatarFilename.parse("relay-media-0123456789abcdef.bin")).isNull()
        assertThat(RelayAvatarFilename.parse(null)).isNull()
    }

    @Test
    fun `isAvatarPart needs octet-stream and the name`() {
        val name = "relay-avatar-0123456789abcdef-1700000000000.bin"
        assertThat(RelayAvatarFilename.isAvatarPart("application/octet-stream", name)).isTrue()
        assertThat(RelayAvatarFilename.isAvatarPart("Application/Octet-Stream", name)).isTrue()
        assertThat(RelayAvatarFilename.isAvatarPart("image/jpeg", name)).isFalse()
        assertThat(RelayAvatarFilename.isAvatarPart("application/octet-stream", "a.bin")).isFalse()
    }
}
