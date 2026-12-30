/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.lostphone.LostPhoneManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Lost phone (Pro) on the decrypted-text path: texting the secret
 * phrase from another Relay phone arrives encrypted, never as the
 * plain SMS the trigger was specified around. A matched phrase is
 * a command — no bubble, no notification, sentinel written so
 * repair never re-feeds it. A non-match is an ordinary text.
 */
class E2eReceiveManagerLostPhoneTest {

    private val phrase = "correct horse battery staple"

    @Test
    fun `a matched phrase decrypts to a command, not a bubble`() = runTest {
        val lostPhone = mockk<LostPhoneManager> {
            coEvery { handleIncoming(RECV_BOB, phrase, 3) } returns true
        }
        val harness = E2eReceiveManagerHarness(lostPhoneManager = lostPhone)

        harness.feed(harness.bobFragments(phrase))

        coVerify(exactly = 1) { lostPhone.handleIncoming(RECV_BOB, phrase, 3) }
        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        }
        coVerify(exactly = 1) {
            harness.mirror.upsertReactionSentinel(RECV_BOB, "content://sms/1", RECV_NOW)
        }
        coVerify(exactly = 0) {
            harness.notifier.notifyIncoming(any(), any(), any(), any())
        }
    }

    @Test
    fun `a non-matching decrypted text inserts and notifies as before`() = runTest {
        val lostPhone = mockk<LostPhoneManager> {
            coEvery { handleIncoming(any(), any(), any()) } returns false
        }
        val harness = E2eReceiveManagerHarness(lostPhoneManager = lostPhone)
        val text = "see you at the usual place tonight"

        harness.feed(harness.bobFragments(text))

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = text,
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
        coVerify(exactly = 1) {
            harness.notifier.notifyIncoming(RECV_BOB, text, 100L, RECV_CONV_ID)
        }
    }
}
