/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The 1:1 media-key request message (round 67): the JSON wire
 * shape, the file-id validation, and the never-throws decode.
 * Pure JVM — no crypto, no Android APIs.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose body returns a value.
 */
class E2eMediaKeyRequestMessageTest {

    private companion object {
        const val FILE_ID = "0123456789abcdef"
    }

    @Test
    fun `encode then decode round-trips the file id`() {
        val json = E2eMediaKeyRequestMessage.encode(FILE_ID)

        assertThat(json).isEqualTo("""{"v":1,"id":"$FILE_ID"}""")
        assertThat(E2eMediaKeyRequestMessage.decode(json)).isEqualTo(FILE_ID)
    }

    @Test
    fun `decode rejects a non-hex file id`() {
        assertThat(
            E2eMediaKeyRequestMessage.decode("""{"v":1,"id":"not-a-file-id"}"""),
        ).isNull()
    }

    @Test
    fun `decode rejects a short file id`() {
        assertThat(
            E2eMediaKeyRequestMessage.decode("""{"v":1,"id":"0123"}"""),
        ).isNull()
    }

    @Test
    fun `decode rejects an unknown version`() {
        assertThat(
            E2eMediaKeyRequestMessage.decode("""{"v":2,"id":"$FILE_ID"}"""),
        ).isNull()
    }

    @Test
    fun `decode rejects bad json`() {
        assertThat(E2eMediaKeyRequestMessage.decode("not json")).isNull()
        assertThat(E2eMediaKeyRequestMessage.decode("")).isNull()
    }

    @Test
    fun `decode rejects a missing id`() {
        assertThat(E2eMediaKeyRequestMessage.decode("""{"v":1}""")).isNull()
    }

    @Test
    fun `isValidFileId accepts sixteen hex chars only`() {
        assertThat(E2eMediaKeyMessage.isValidFileId(FILE_ID)).isTrue()
        assertThat(E2eMediaKeyMessage.isValidFileId("0123456789ABCDEF")).isFalse()
        assertThat(E2eMediaKeyMessage.isValidFileId("0123456789abcde")).isFalse()
        assertThat(E2eMediaKeyMessage.isValidFileId("0123456789abcdef0")).isFalse()
        assertThat(E2eMediaKeyMessage.isValidFileId("")).isFalse()
    }
}
