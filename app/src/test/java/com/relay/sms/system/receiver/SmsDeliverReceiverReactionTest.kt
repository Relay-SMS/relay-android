/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.receiver

import android.content.Context
import android.net.Uri
import com.google.common.truth.Truth.assertThat
import com.relay.sms.R
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.sms.TelephonyReader
import com.relay.sms.domain.reaction.IncomingReactionDecoder
import com.relay.sms.system.notifications.IncomingMessageNotifier
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 70 — the plain-reaction fold ([foldPlainReaction], extracted
 * from [SmsDeliverReceiver.onReceive] so it runs on plain JVM): a
 * re-fold — the target already carries the identical badge from the
 * same sender — folds silently (badge rewritten, sentinel written,
 * no notification), while a genuinely new reaction still notifies.
 */
class SmsDeliverReceiverReactionTest {

    private val mirror = mockk<ConversationMirror>()
    private val notifier = mockk<IncomingMessageNotifier>()
    private val telephonyReader = mockk<TelephonyReader>()
    private val context = mockk<Context>()

    private val uri = mockk<Uri>().also {
        every { it.toString() } returns "content://sms/7"
    }

    private fun decoded() =
        IncomingReactionDecoder.decode("Reacted ❤️ to «salut»")
            ?: throw AssertionError("test tapback did not decode")

    private fun stubCommon(applied: ConversationMirror.ReactionApplied?) {
        coEvery {
            mirror.applyIncomingReaction(any(), any(), any(), any(), any(), any(), any())
        } returns applied
        every { telephonyReader.insertInboxSms(any(), any(), any(), any()) } returns uri
        coEvery { mirror.upsertReactionSentinel(any(), any(), any()) } just Runs
        coEvery { notifier.notifyIncoming(any(), any(), any(), any()) } just Runs
        every {
            context.getString(R.string.reaction_notif_body_with_preview, any(), any())
        } returns "reaction"
    }

    private suspend fun fold(applied: ConversationMirror.ReactionApplied?): Boolean {
        stubCommon(applied)
        return foldPlainReaction(
            mirror = mirror,
            notifier = notifier,
            telephonyReader = telephonyReader,
            context = context,
            address = "+33600000001",
            body = "Reacted ❤️ to «salut»",
            ts = 5000L,
            subId = null,
            decoded = decoded(),
        )
    }

    @Test
    fun `a re-folded plain reaction folds silently and still writes the sentinel`() = runTest {
        val handled = fold(
            ConversationMirror.ReactionApplied(
                conversationId = 9L,
                targetMessageId = 42L,
                targetBody = "salut",
                wasAlreadyPresent = true,
            ),
        )

        assertThat(handled).isTrue()
        // The badge folded (inbox row + sentinel written) but nothing
        // was announced: the badge was already there.
        verify(exactly = 1) {
            telephonyReader.insertInboxSms("+33600000001", "Reacted ❤️ to «salut»", 5000L, null)
        }
        coVerify(exactly = 1) {
            mirror.upsertReactionSentinel("+33600000001", "content://sms/7", 5000L)
        }
        coVerify(exactly = 0) { notifier.notifyIncoming(any(), any(), any(), any()) }
    }

    @Test
    fun `a genuinely new plain reaction still notifies`() = runTest {
        val handled = fold(
            ConversationMirror.ReactionApplied(
                conversationId = 9L,
                targetMessageId = 42L,
                targetBody = "salut",
            ),
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            mirror.upsertReactionSentinel("+33600000001", "content://sms/7", 5000L)
        }
        coVerify(exactly = 1) {
            notifier.notifyIncoming("+33600000001", "reaction", 42L, 9L)
        }
    }

    @Test
    fun `a tapback with no target falls through without writing anything`() = runTest {
        val handled = fold(null)

        assertThat(handled).isFalse()
        verify(exactly = 0) { telephonyReader.insertInboxSms(any(), any(), any(), any()) }
        coVerify(exactly = 0) { mirror.upsertReactionSentinel(any(), any(), any()) }
        coVerify(exactly = 0) { notifier.notifyIncoming(any(), any(), any(), any()) }
    }
}
