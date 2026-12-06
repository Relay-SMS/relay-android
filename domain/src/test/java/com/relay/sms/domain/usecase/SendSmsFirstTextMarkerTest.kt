/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.reply.ReplyQuote
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The first-text marker hook in [SendSmsUseCase]: the first plain
 * 1:1 ordinary text to a not-yet-connected peer goes out with the
 * lookalike first letter on the WIRE only (mirror and system sent
 * box keep the user's text), exactly once per peer, and never for
 * groups, encrypted sends, reactions, replies, or the
 * signature-less safety/emergency texts. A send that never
 * dispatches releases the claim for the retry.
 */
class SendSmsFirstTextMarkerTest {

    private companion object {
        const val ALICE = "+33611111111"
        const val BOB = "+33622222222"
    }

    /** A gate whose marker claim succeeds once per address. */
    private class MarkerGate(
        var decision: E2eSendGate.Decision = E2eSendGate.Decision.Plain,
    ) : E2eSendGate {
        val claimed = mutableSetOf<String>()
        val released = mutableListOf<String>()

        override suspend fun decideSend(
            address: String,
            body: String,
        ): E2eSendGate.Decision = decision

        override suspend fun sendEncrypted(
            localMessageId: Long,
            address: String,
            body: String,
            date: Long,
            subId: Int?,
            requestDeliveryReport: Boolean,
            attempt: Int,
            payloadType: E2ePayloadType,
        ): Outcome<Unit> = Outcome.Success(Unit)

        override fun probeForSend(address: String, subId: Int?) = Unit

        override suspend fun claimFirstTextMarker(address: String): Boolean =
            claimed.add(address)

        override suspend fun releaseFirstTextMarker(address: String) {
            claimed.remove(address)
            released += address
        }
    }

    private fun send(
        gate: MarkerGate,
        sender: RecordingSender = RecordingSender(),
        mirror: NoopMirror = NoopMirror(),
        recipients: List<String> = listOf(ALICE),
        body: String = "Hi there",
        appendSignature: Boolean = true,
        localMirrorBody: String? = null,
        replyQuote: ReplyQuote? = null,
        blocked: Set<String> = emptySet(),
    ): Outcome<*> = runBlocking {
        sendSmsUseCase(
            settings = DefaultSettingsSource(),
            sender = sender,
            mirror = mirror,
            blocked = BlockedList(blocked),
            e2eGate = gate,
        ).invoke(
            recipients = recipients.map { PhoneAddress.of(it) },
            body = body,
            appendSignature = appendSignature,
            localMirrorBody = localMirrorBody,
            replyQuote = replyQuote,
        )
    }

    @Test
    fun `first plain text carries the marker on the wire only`() {
        val gate = MarkerGate()
        val sender = RecordingSender()
        val mirror = NoopMirror()

        val outcome = send(gate, sender, mirror)

        assertThat(outcome).isInstanceOf(Outcome.Success::class.java)
        assertThat(sender.lastText).isEqualTo("𝖧i there")
        // The mirror row keeps the user's own text.
        assertThat(mirror.lignes.single().body).isEqualTo("Hi there")
        assertThat(gate.claimed).containsExactly(ALICE)
    }

    @Test
    fun `marker never repeats for the same peer`() {
        val gate = MarkerGate()
        val sender = RecordingSender()

        send(gate, sender)
        send(gate, sender)

        assertThat(sender.sentTexts).containsExactly("𝖧i there", "Hi there").inOrder()
    }

    @Test
    fun `unsuitable first body does not consume the claim`() {
        val gate = MarkerGate()
        val sender = RecordingSender()

        send(gate, sender, body = "https://example.com")
        send(gate, sender, body = "Hi there")

        assertThat(sender.sentTexts)
            .containsExactly("https://example.com", "𝖧i there")
            .inOrder()
    }

    @Test
    fun `group send is never marked`() {
        val gate = MarkerGate()
        val sender = RecordingSender()

        send(gate, sender, recipients = listOf(ALICE, BOB))

        assertThat(sender.sentTexts).containsExactly("Hi there", "Hi there")
        assertThat(gate.claimed).isEmpty()
    }

    @Test
    fun `encrypted send is never marked`() {
        val gate = MarkerGate(decision = E2eSendGate.Decision.Encrypted())
        val sender = RecordingSender()

        send(gate, sender)

        assertThat(sender.callCount).isEqualTo(0)
        assertThat(gate.claimed).isEmpty()
    }

    @Test
    fun `signature-less safety text is never marked`() {
        val gate = MarkerGate()
        val sender = RecordingSender()

        send(gate, sender, appendSignature = false)

        assertThat(sender.lastText).isEqualTo("Hi there")
        assertThat(gate.claimed).isEmpty()
    }

    @Test
    fun `reaction-shaped send is never marked`() {
        val gate = MarkerGate()
        val sender = RecordingSender()

        send(gate, sender, localMirrorBody = "")

        assertThat(sender.lastText).isEqualTo("Hi there")
        assertThat(gate.claimed).isEmpty()
    }

    @Test
    fun `reply send is never marked`() {
        val gate = MarkerGate()
        val sender = RecordingSender()

        send(
            gate,
            sender,
            replyQuote = ReplyQuote(senderAddress = ALICE, text = "earlier"),
        )

        assertThat(sender.lastText).doesNotContain("𝖧")
        assertThat(gate.claimed).isEmpty()
    }

    @Test
    fun `blocked send releases the claim for the retry`() {
        val gate = MarkerGate()
        val sender = RecordingSender()

        val outcome = send(gate, sender, blocked = setOf(ALICE))

        assertThat(outcome).isInstanceOf(Outcome.Failure::class.java)
        assertThat(sender.callCount).isEqualTo(0)
        assertThat(gate.released).containsExactly(ALICE)
        assertThat(gate.claimed).isEmpty()
    }

    @Test
    fun `radio refusal releases the claim for the retry`() {
        val gate = MarkerGate()
        val sender = RecordingSender(outcome = radioFailure())

        val outcome = send(gate, sender)

        assertThat(outcome).isInstanceOf(Outcome.Failure::class.java)
        assertThat(sender.lastText).isEqualTo("𝖧i there")
        assertThat(gate.released).containsExactly(ALICE)
        assertThat(gate.claimed).isEmpty()
    }
}
