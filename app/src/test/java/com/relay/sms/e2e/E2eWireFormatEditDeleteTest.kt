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
 * Edit/delete wire types (capability flags bit 4): the six new
 * payload codes and their message-type pairing. The 1:1 forms
 * travel only over the pairwise session (PRE_KEY / NORMAL), the
 * group forms only in the sender-key GROUP envelope — a crossed
 * pairing is rejected at encode and at parse, so a mutation can
 * never reach the wrong decryptor.
 */
class E2eWireFormatEditDeleteTest {

    @Test
    fun `the six edit-delete payload types carry codes 0x0D through 0x12`() {
        assertThat(PayloadType.IDENTIFIED_TEXT.code).isEqualTo(0x0D.toByte())
        assertThat(PayloadType.GROUP_IDENTIFIED_TEXT.code).isEqualTo(0x0E.toByte())
        assertThat(PayloadType.MESSAGE_EDIT.code).isEqualTo(0x0F.toByte())
        assertThat(PayloadType.MESSAGE_DELETE.code).isEqualTo(0x10.toByte())
        assertThat(PayloadType.GROUP_MESSAGE_EDIT.code).isEqualTo(0x11.toByte())
        assertThat(PayloadType.GROUP_MESSAGE_DELETE.code).isEqualTo(0x12.toByte())
    }

    @Test
    fun `the 1-1 forms pair only with PRE_KEY and NORMAL`() {
        val oneToOne = listOf(
            PayloadType.IDENTIFIED_TEXT,
            PayloadType.MESSAGE_EDIT,
            PayloadType.MESSAGE_DELETE,
        )
        for (type in oneToOne) {
            assertThat(E2eWireFormat.isValidPairing(OlmMessageType.PRE_KEY, type)).isTrue()
            assertThat(E2eWireFormat.isValidPairing(OlmMessageType.NORMAL, type)).isTrue()
            assertThat(E2eWireFormat.isValidPairing(OlmMessageType.GROUP, type)).isFalse()
        }
    }

    @Test
    fun `the group forms pair only with GROUP`() {
        val group = listOf(
            PayloadType.GROUP_IDENTIFIED_TEXT,
            PayloadType.GROUP_MESSAGE_EDIT,
            PayloadType.GROUP_MESSAGE_DELETE,
        )
        for (type in group) {
            assertThat(E2eWireFormat.isValidPairing(OlmMessageType.GROUP, type)).isTrue()
            assertThat(E2eWireFormat.isValidPairing(OlmMessageType.PRE_KEY, type)).isFalse()
            assertThat(E2eWireFormat.isValidPairing(OlmMessageType.NORMAL, type)).isFalse()
        }
    }

    @Test
    fun `encode then parse round-trips an identified text and a group delete`() {
        val identified = EncryptedMessage(OlmMessageType.NORMAL, "ciphertext".toByteArray())
        val identifiedFragments = E2eWireFormat
            .encode("00ff99", identified, PayloadType.IDENTIFIED_TEXT)
            .mapNotNull { E2eWireFormat.parseFragment(it) }
        val decodedIdentified = E2eWireFormat.parsePayload(
            E2eWireFormat.assemble(identifiedFragments),
        )
        assertThat(decodedIdentified.message).isEqualTo(identified)
        assertThat(decodedIdentified.payloadType).isEqualTo(PayloadType.IDENTIFIED_TEXT)

        val groupDelete = EncryptedMessage(OlmMessageType.GROUP, "group-cipher".toByteArray())
        val groupFragments = E2eWireFormat
            .encode("00ff99", groupDelete, PayloadType.GROUP_MESSAGE_DELETE)
            .mapNotNull { E2eWireFormat.parseFragment(it) }
        val decodedGroup = E2eWireFormat.parsePayload(E2eWireFormat.assemble(groupFragments))
        assertThat(decodedGroup.message).isEqualTo(groupDelete)
        assertThat(decodedGroup.payloadType).isEqualTo(PayloadType.GROUP_MESSAGE_DELETE)
    }

    @Test
    fun `a crossed edit-delete pairing is rejected at encode and at parse`() {
        val groupMessage = EncryptedMessage(OlmMessageType.GROUP, byteArrayOf(1, 2, 3))
        assertThrows(IllegalArgumentException::class.java) {
            E2eWireFormat.encodePayload(groupMessage, PayloadType.MESSAGE_EDIT)
        }
        val normalMessage = EncryptedMessage(OlmMessageType.NORMAL, byteArrayOf(1, 2, 3))
        assertThrows(IllegalArgumentException::class.java) {
            E2eWireFormat.encodePayload(normalMessage, PayloadType.GROUP_MESSAGE_DELETE)
        }
        val crossed = E2eWireFormat.encodePayload(groupMessage, PayloadType.GROUP_MESSAGE_EDIT)
            .also { it[2] = PayloadType.MESSAGE_EDIT.code }
        assertThrows(IllegalArgumentException::class.java) {
            E2eWireFormat.parsePayload(crossed)
        }
    }
}
