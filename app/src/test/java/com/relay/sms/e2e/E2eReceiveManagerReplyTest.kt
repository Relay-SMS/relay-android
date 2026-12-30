/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.reply.E2eReplyEnvelope
import com.relay.sms.domain.reply.ReplyQuote
import com.relay.sms.e2e.E2eWireFormat.PayloadType
import io.mockk.coVerify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The receive half of item 7 (1:1): a TEXT_REPLY fragment set
 * decrypts to the reply envelope, and the manager inserts the
 * reply body with the snapshot — the mirror (not the manager)
 * resolves the snapshot to a local row. A malformed envelope
 * falls back to the raw plaintext, so a corrupt reply still
 * arrives as a readable message.
 */
class E2eReceiveManagerReplyTest {

    private companion object {
        /** The quoted sender: Alice, whose message Bob replies to. */
        const val QUOTED_SENDER = "+33600000001"
        const val ORIGINAL = "the original text"
        const val REPLY = "the reply"
    }

    @Test
    fun `a TEXT_REPLY inserts the reply body with the envelope quote`() = runTest {
        val harness = E2eReceiveManagerHarness()
        val envelope = E2eReplyEnvelope.encode(
            ReplyQuote(senderAddress = QUOTED_SENDER, text = ORIGINAL),
            REPLY,
        )

        harness.feed(harness.bobFragments(envelope, payloadType = PayloadType.TEXT_REPLY))

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = REPLY,
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
                replyQuote = ReplyQuote(senderAddress = QUOTED_SENDER, text = ORIGINAL),
            )
        }
        // The user is notified with the reply text, not the envelope.
        coVerify(exactly = 1) {
            harness.notifier.notifyIncoming(RECV_BOB, REPLY, 100L, RECV_CONV_ID)
        }
        assertThat(harness.fragmentDao.fragments).isEmpty()
    }

    @Test
    fun `a malformed TEXT_REPLY envelope falls back to the raw plaintext`() = runTest {
        val harness = E2eReceiveManagerHarness()
        val raw = "not json at all"

        harness.feed(harness.bobFragments(raw, payloadType = PayloadType.TEXT_REPLY))

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = raw,
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
    }
}
