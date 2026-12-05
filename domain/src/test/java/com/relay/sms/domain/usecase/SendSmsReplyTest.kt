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
import com.relay.sms.domain.reply.E2eReplyEnvelope
import com.relay.sms.domain.reply.PlainSmsReplyCodec
import com.relay.sms.domain.reply.ReplyQuote
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.ConversationSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * The send half of item 7 — a reply puts its quote on the wire:
 * the visible block for a plain SMS (Kristin's format), the
 * reply envelope + TEXT_REPLY for an encrypted 1:1. The sender's
 * own mirror row keeps the plain body + the target id either way
 * (the quote renders from the id on the sender's phone).
 */
class SendSmsReplyTest {

    private companion object {
        const val ALICE = "+33611111111"
        const val TARGET_ID = 42L
        const val ORIGINAL = "You said we could go..."
        const val REPLY = "Yes, that is ok"
    }

    private class FixedSettings(private val value: AppSettings) : AppSettingsSource {
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    /** A recording [E2eSendGate]: the test chooses the decision. */
    private class FakeGate(
        var decision: E2eSendGate.Decision = E2eSendGate.Decision.Plain,
    ) : E2eSendGate {
        data class EncryptedCall(val body: String, val payloadType: E2ePayloadType)

        val encryptedCalls = mutableListOf<EncryptedCall>()

        override suspend fun decideSend(address: String, body: String): E2eSendGate.Decision = decision

        override suspend fun sendEncrypted(
            localMessageId: Long,
            address: String,
            body: String,
            date: Long,
            subId: Int?,
            requestDeliveryReport: Boolean,
            attempt: Int,
            payloadType: E2ePayloadType,
        ): Outcome<Unit> {
            encryptedCalls += EncryptedCall(body, payloadType)
            return Outcome.Success(Unit)
        }

        override fun probeForSend(address: String, subId: Int?) = Unit
    }

    private fun send(
        gate: E2eSendGate,
        sender: RecordingSender = RecordingSender(),
        mirror: NoopMirror = NoopMirror(),
        settings: AppSettings = AppSettings(),
    ) = runBlocking {
        sendSmsUseCase(
            settings = FixedSettings(settings),
            sender = sender,
            mirror = mirror,
            e2eGate = gate,
        ).invoke(
            recipients = listOf(PhoneAddress.of(ALICE)),
            body = REPLY,
            replyToMessageId = TARGET_ID,
            replyQuote = ReplyQuote(senderAddress = ALICE, text = ORIGINAL),
        )
    }

    @Test
    fun `plain reply sends the visible block and mirrors the plain body`() {
        val sender = RecordingSender()
        val mirror = NoopMirror()

        val outcome = send(FakeGate(), sender = sender, mirror = mirror)

        assertThat(outcome).isInstanceOf(Outcome.Success::class.java)
        assertThat(sender.lastText).isEqualTo(
            "----\nReplying to \"$ORIGINAL\"\n\n$REPLY\n----",
        )
        // The block parses back to the same quote + reply.
        val decoded = PlainSmsReplyCodec.decode(sender.lastText!!)
        assertThat(decoded?.quoteText).isEqualTo(ORIGINAL)
        assertThat(decoded?.replyBody).isEqualTo(REPLY)
        // The mirror row keeps the reply text alone + the target id.
        assertThat(mirror.lignes).hasSize(1)
        assertThat(mirror.lignes.single().body).isEqualTo(REPLY)
        assertThat(mirror.lignes.single().replyToMessageId).isEqualTo(TARGET_ID)
        assertThat(mirror.lignes.single().encrypted).isFalse()
    }

    @Test
    fun `plain reply puts the signature after the closing separator`() {
        val sender = RecordingSender()

        send(
            FakeGate(),
            sender = sender,
            settings = AppSettings(conversations = ConversationSettings(signature = "Sent from Relay")),
        )

        assertThat(sender.lastText).isEqualTo(
            "----\nReplying to \"$ORIGINAL\"\n\n$REPLY\n----\n--\nSent from Relay",
        )
        // The block still parses: the signature sits after it.
        assertThat(PlainSmsReplyCodec.decode(sender.lastText!!)?.replyBody).isEqualTo(REPLY)
    }

    @Test
    fun `encrypted reply sends the envelope as TEXT_REPLY`() {
        val gate = FakeGate(decision = E2eSendGate.Decision.Encrypted())
        val sender = RecordingSender()
        val mirror = NoopMirror()

        val outcome = send(gate, sender = sender, mirror = mirror)

        assertThat(outcome).isInstanceOf(Outcome.Success::class.java)
        assertThat(sender.callCount).isEqualTo(0)
        assertThat(gate.encryptedCalls).hasSize(1)
        assertThat(gate.encryptedCalls.single().payloadType).isEqualTo(E2ePayloadType.TEXT_REPLY)
        // The gate body is the envelope around the final body.
        val decoded = E2eReplyEnvelope.decode(gate.encryptedCalls.single().body)
        assertThat(decoded).isNotNull()
        assertThat(decoded!!.quote.text).isEqualTo(ORIGINAL)
        assertThat(decoded.quote.senderAddress).isEqualTo(ALICE)
        assertThat(decoded.body).isEqualTo(REPLY)
        // The mirror row is the same as the plain case: reply text + id, encrypted flag.
        assertThat(mirror.lignes).hasSize(1)
        assertThat(mirror.lignes.single().body).isEqualTo(REPLY)
        assertThat(mirror.lignes.single().replyToMessageId).isEqualTo(TARGET_ID)
        assertThat(mirror.lignes.single().encrypted).isTrue()
    }

    @Test
    fun `encrypted reply keeps the signature inside the envelope`() {
        val gate = FakeGate(decision = E2eSendGate.Decision.Encrypted())

        send(gate, settings = AppSettings(conversations = ConversationSettings(signature = "Sent from Relay")))

        val decoded = E2eReplyEnvelope.decode(gate.encryptedCalls.single().body)
        assertThat(decoded?.body).isEqualTo("$REPLY\n--\nSent from Relay")
    }
}
