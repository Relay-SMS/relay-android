/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.repository

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.reply.ReplyQuote
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The receive-side resolution of item 7: a reply block (or an
 * E2E snapshot) resolves to the quoted row by body-text matching
 * — the same matcher reactions use (most-recent-first, 60-second
 * date tolerance). The snapshot is kept either way, so the quote
 * text displays even when the target is not in this thread.
 */
class ReplyTargetResolverTest {

    private companion object {
        const val CONV_ID = 7L
        const val ALICE = "+33611111111"
        const val BOB = "+33622222222"
        const val NOW = 1_800_000_000_000L
    }

    private val messageDao = mockk<MessageDao>()
    private val resolver = ReplyTargetResolver(messageDao)

    private fun row(id: Long, body: String, date: Long, address: String = ALICE) = MessageEntity(
        id = id,
        conversationId = CONV_ID,
        telephonyUri = "content://sms/$id",
        address = address,
        body = body,
        type = MessageType.SMS,
        direction = MessageDirection.INCOMING,
        date = date,
        dateSent = null,
        status = MessageStatus.RECEIVED,
    )

    private fun stubRecent(vararg rows: MessageEntity) {
        coEvery { messageDao.findRecentForConversation(CONV_ID, any()) } returns rows.toList()
    }

    private fun block(quoted: String, reply: String) =
        "----\nReplying to \"$quoted\"\n\n$reply\n----"

    // ──────────────────── resolve() ────────────────────

    @Test
    fun `an exact body match resolves to the row`() = runTest {
        stubRecent(row(id = 11, body = "You said we could go...", date = NOW - 10_000))

        assertThat(resolver.resolve(CONV_ID, "You said we could go...", NOW)?.id).isEqualTo(11)
    }

    @Test
    fun `identical-text twins resolve to the most recent first`() = runTest {
        // findRecentForConversation returns newest first.
        stubRecent(
            row(id = 12, body = "same text", date = NOW - 1_000),
            row(id = 11, body = "same text", date = NOW - 100_000),
        )

        assertThat(resolver.resolve(CONV_ID, "same text", NOW)?.id).isEqualTo(12)
    }

    @Test
    fun `a truncated excerpt resolves by prefix`() = runTest {
        stubRecent(
            row(
                id = 11,
                body = "a very long original message that goes on and on past the preview",
                date = NOW - 10_000,
            ),
        )

        val resolved = resolver.resolve(CONV_ID, "a very long original message that goes", NOW)

        assertThat(resolved?.id).isEqualTo(11)
    }

    @Test
    fun `a target dated after the reply plus tolerance does not resolve`() = runTest {
        stubRecent(row(id = 11, body = "future message", date = NOW + 61_000))

        assertThat(resolver.resolve(CONV_ID, "future message", NOW)).isNull()
    }

    @Test
    fun `a target within the 60-second tolerance resolves`() = runTest {
        stubRecent(row(id = 11, body = "just arrived", date = NOW + 30_000))

        assertThat(resolver.resolve(CONV_ID, "just arrived", NOW)?.id).isEqualTo(11)
    }

    @Test
    fun `an empty excerpt never matches`() = runTest {
        stubRecent(row(id = 11, body = "", date = NOW - 10_000))

        assertThat(resolver.resolve(CONV_ID, "   ", NOW)).isNull()
    }

    @Test
    fun `no matching text resolves to null`() = runTest {
        stubRecent(row(id = 11, body = "something else entirely", date = NOW - 10_000))

        assertThat(resolver.resolve(CONV_ID, "a message I never got", NOW)).isNull()
    }

    // ──────────────── resolveIncomingReply() ────────────────

    @Test
    fun `a plain block stores the stripped body plus id and snapshot`() = runTest {
        stubRecent(row(id = 11, body = "You said we could go...", date = NOW - 10_000))

        val resolved = resolver.resolveIncomingReply(
            CONV_ID,
            block("You said we could go...", "Yes, that is ok"),
            NOW,
            explicitQuote = null,
        )

        assertThat(resolved.body).isEqualTo("Yes, that is ok")
        assertThat(resolved.replyToMessageId).isEqualTo(11)
        assertThat(resolved.replyQuoteSender).isEqualTo(ALICE)
        assertThat(resolved.replyQuoteText).isEqualTo("You said we could go...")
    }

    @Test
    fun `an unresolvable block keeps the snapshot with a null id`() = runTest {
        stubRecent(row(id = 11, body = "something else entirely", date = NOW - 10_000))

        val resolved = resolver.resolveIncomingReply(
            CONV_ID,
            block("a message I never got", "ok then"),
            NOW,
            explicitQuote = null,
        )

        assertThat(resolved.body).isEqualTo("ok then")
        assertThat(resolved.replyToMessageId).isNull()
        // The plain block carries no sender; the text is what displays.
        assertThat(resolved.replyQuoteSender).isNull()
        assertThat(resolved.replyQuoteText).isEqualTo("a message I never got")
    }

    @Test
    fun `a non-reply body passes through untouched`() = runTest {
        val resolved = resolver.resolveIncomingReply(CONV_ID, "just a normal message", NOW, null)

        assertThat(resolved.body).isEqualTo("just a normal message")
        assertThat(resolved.replyToMessageId).isNull()
        assertThat(resolved.replyQuoteSender).isNull()
        assertThat(resolved.replyQuoteText).isNull()
    }

    @Test
    fun `an explicit E2E quote wins and carries its sender`() = runTest {
        stubRecent(row(id = 11, body = "the original text", date = NOW - 10_000, address = BOB))

        val resolved = resolver.resolveIncomingReply(
            CONV_ID,
            "the reply",
            NOW,
            explicitQuote = ReplyQuote(senderAddress = BOB, text = "the original text"),
        )

        assertThat(resolved.body).isEqualTo("the reply")
        assertThat(resolved.replyToMessageId).isEqualTo(11)
        assertThat(resolved.replyQuoteSender).isEqualTo(BOB)
        assertThat(resolved.replyQuoteText).isEqualTo("the original text")
    }

    @Test
    fun `an explicit quote with no local target keeps the snapshot`() = runTest {
        stubRecent()

        val resolved = resolver.resolveIncomingReply(
            CONV_ID,
            "the reply",
            NOW,
            explicitQuote = ReplyQuote(senderAddress = BOB, text = "the original text"),
        )

        assertThat(resolved.body).isEqualTo("the reply")
        assertThat(resolved.replyToMessageId).isNull()
        assertThat(resolved.replyQuoteSender).isEqualTo(BOB)
        assertThat(resolved.replyQuoteText).isEqualTo("the original text")
    }
}
