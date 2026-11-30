/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.NoteMessage
import com.relay.sms.domain.model.toDisplayMessage
import org.junit.jupiter.api.Test

/**
 * Round 71 item 18 — the note reply quote
 * ([noteReplyPreviewFor]) and the display mapping it rides on
 * ([NoteMessage.toDisplayMessage]).
 *
 * Every note entry is the user's own, so the quote's sender is
 * ALWAYS "You" — there is no peer to name, and the reply is
 * always a reply to your own entry. The composable renders the
 * quote embedded at the top of the bubble (name bold first line,
 * quoted text truncated with an ellipsis on the second); what is
 * pinned here is the data it renders from.
 */
class NoteReplyPreviewTest {

    private companion object {
        const val YOU = "You"
        const val DELETED = "Original message deleted"
    }

    private fun entry(
        id: Long,
        body: String = "hello",
        replyToMessageId: Long? = null,
    ) = NoteMessage(
        id = id,
        uuid = "uuid-$id",
        noteId = 1L,
        body = body,
        date = 1_000L * id,
        replyToMessageId = replyToMessageId,
    )

    @Test
    fun `a reply names its sender You and quotes the target body`() {
        val target = entry(id = 1L, body = "Milk, eggs, bread")
        val reply = entry(id = 2L, body = "got it", replyToMessageId = 1L)

        val preview = noteReplyPreviewFor(
            reply,
            mapOf(1L to target),
            YOU,
            DELETED,
        )

        assertThat(preview).isNotNull()
        assertThat(preview!!.senderLabel).isEqualTo(YOU)
        assertThat(preview.body).isEqualTo("Milk, eggs, bread")
        assertThat(preview.isFromSelf).isTrue()
    }

    @Test
    fun `an entry that is not a reply has no quote`() {
        val plain = entry(id = 1L)

        assertThat(noteReplyPreviewFor(plain, emptyMap(), YOU, DELETED)).isNull()
    }

    @Test
    fun `a reply to a deleted entry shows the deleted fallback`() {
        val reply = entry(id = 2L, body = "got it", replyToMessageId = 1L)

        val preview = noteReplyPreviewFor(reply, emptyMap(), YOU, DELETED)

        assertThat(preview).isNotNull()
        assertThat(preview!!.senderLabel).isEqualTo("—")
        assertThat(preview.body).isEqualTo(DELETED)
        assertThat(preview.isFromSelf).isFalse()
    }

    @Test
    fun `a long quoted body is capped at 140 characters`() {
        val longBody = "x".repeat(200)
        val target = entry(id = 1L, body = longBody)
        val reply = entry(id = 2L, body = "got it", replyToMessageId = 1L)

        val preview = noteReplyPreviewFor(
            reply,
            mapOf(1L to target),
            YOU,
            DELETED,
        )

        assertThat(preview).isNotNull()
        assertThat(preview!!.body).hasLength(140)
        assertThat(preview.body).isEqualTo("x".repeat(140))
    }

    @Test
    fun `a reply to an attachment-only entry quotes an empty body`() {
        // Parity with an SMS media reply today: the target has no
        // text, so the quote shows the name with an empty second
        // line rather than inventing a label.
        val target = entry(id = 1L, body = "")
        val reply = entry(id = 2L, body = "nice photo", replyToMessageId = 1L)

        val preview = noteReplyPreviewFor(
            reply,
            mapOf(1L to target),
            YOU,
            DELETED,
        )

        assertThat(preview).isNotNull()
        assertThat(preview!!.senderLabel).isEqualTo(YOU)
        assertThat(preview.body).isEmpty()
    }

    @Test
    fun `the display mapping carries the reply link to the bubbles`() {
        val reply = entry(id = 2L, body = "got it", replyToMessageId = 1L)

        val display = reply.toDisplayMessage()

        assertThat(display.replyToMessageId).isEqualTo(1L)
        assertThat(display.id).isEqualTo(2L)
        assertThat(display.isOutgoing).isTrue()
    }

    @Test
    fun `the display mapping of a plain entry carries no reply link`() {
        val plain = entry(id = 1L)

        assertThat(plain.toDisplayMessage().replyToMessageId).isNull()
    }
}
