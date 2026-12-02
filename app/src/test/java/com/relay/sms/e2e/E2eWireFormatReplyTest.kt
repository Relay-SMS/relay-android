/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.E2eWireFormat.PayloadType
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * The wire half of item 7 — the two new payload types for an
 * encrypted reply: TEXT_REPLY (0x0A, 1:1) and GROUP_TEXT_REPLY
 * (0x0B, group). A reply is a NEW type, not a snapshot hidden
 * inside TEXT: an old build throws on the unknown type and drops
 * the message instead of displaying the raw envelope as text.
 */
class E2eWireFormatReplyTest {

    @Test
    fun `TEXT_REPLY has code 0x0A and GROUP_TEXT_REPLY has code 0x0B`() {
        assertThat(PayloadType.TEXT_REPLY.code).isEqualTo(0x0A.toByte())
        assertThat(PayloadType.GROUP_TEXT_REPLY.code).isEqualTo(0x0B.toByte())
    }

    @Test
    fun `encode produces the exact expected fragment for TEXT_REPLY`() {
        val message = EncryptedMessage(
            OlmMessageType.PRE_KEY,
            byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
        )
        assertThat(E2eWireFormat.encode("abc123", message, PayloadType.TEXT_REPLY))
            .containsExactly("RLY1:abc123:01/01:AQEK3q2+7w==")
    }

    @Test
    fun `encode then parse round-trips TEXT_REPLY`() {
        val message = EncryptedMessage(OlmMessageType.NORMAL, "ciphertext-bytes".toByteArray())
        val fragments = E2eWireFormat.encode("00ff99", message, PayloadType.TEXT_REPLY)
            .map { E2eWireFormat.parseFragment(it) }
        assertThat(fragments).hasSize(1)
        val decoded = E2eWireFormat.parsePayload(E2eWireFormat.assemble(fragments.filterNotNull()))
        assertThat(decoded.message).isEqualTo(message)
        assertThat(decoded.payloadType).isEqualTo(PayloadType.TEXT_REPLY)
    }

    @Test
    fun `encode then parse round-trips GROUP_TEXT_REPLY`() {
        val message = EncryptedMessage(OlmMessageType.GROUP, "group-ciphertext".toByteArray())
        val fragments = E2eWireFormat.encode("00ff99", message, PayloadType.GROUP_TEXT_REPLY)
            .map { E2eWireFormat.parseFragment(it) }
        assertThat(fragments).hasSize(1)
        val decoded = E2eWireFormat.parsePayload(E2eWireFormat.assemble(fragments.filterNotNull()))
        assertThat(decoded.message).isEqualTo(message)
        assertThat(decoded.payloadType).isEqualTo(PayloadType.GROUP_TEXT_REPLY)
    }

    @Test
    fun `TEXT_REPLY pairs only with 1-1 message types`() {
        assertThat(E2eWireFormat.isValidPairing(OlmMessageType.NORMAL, PayloadType.TEXT_REPLY)).isTrue()
        assertThat(E2eWireFormat.isValidPairing(OlmMessageType.PRE_KEY, PayloadType.TEXT_REPLY)).isTrue()
        assertThat(E2eWireFormat.isValidPairing(OlmMessageType.GROUP, PayloadType.TEXT_REPLY)).isFalse()
    }

    @Test
    fun `GROUP_TEXT_REPLY pairs only with GROUP`() {
        assertThat(E2eWireFormat.isValidPairing(OlmMessageType.GROUP, PayloadType.GROUP_TEXT_REPLY)).isTrue()
        assertThat(E2eWireFormat.isValidPairing(OlmMessageType.NORMAL, PayloadType.GROUP_TEXT_REPLY)).isFalse()
        assertThat(E2eWireFormat.isValidPairing(OlmMessageType.PRE_KEY, PayloadType.GROUP_TEXT_REPLY)).isFalse()
    }

    @Test
    fun `a crossed TEXT_REPLY pairing is rejected at encode and at parse`() {
        val groupMessage = EncryptedMessage(OlmMessageType.GROUP, byteArrayOf(1, 2, 3))
        assertThrows(IllegalArgumentException::class.java) {
            E2eWireFormat.encodePayload(groupMessage, PayloadType.TEXT_REPLY)
        }
        val normalMessage = EncryptedMessage(OlmMessageType.NORMAL, byteArrayOf(1, 2, 3))
        assertThrows(IllegalArgumentException::class.java) {
            E2eWireFormat.encodePayload(normalMessage, PayloadType.GROUP_TEXT_REPLY)
        }
        // A crossed pairing arriving on the wire is rejected too.
        val crossed = E2eWireFormat.encodePayload(groupMessage, PayloadType.GROUP_TEXT_REPLY)
            .also { it[2] = PayloadType.TEXT_REPLY.code }
        assertThrows(IllegalArgumentException::class.java) {
            E2eWireFormat.parsePayload(crossed)
        }
    }

    @Test
    fun `an unknown payload type throws, so an old build drops it`() {
        // Bytes for a payload whose type byte no build knows (0x7F):
        // version 1, PRE_KEY, unknown type, then ciphertext bytes.
        val unknown = byteArrayOf(1, 1, 0x7F.toByte(), 1, 2, 3)
        assertThrows(IllegalArgumentException::class.java) {
            E2eWireFormat.parsePayload(unknown)
        }
    }
}
