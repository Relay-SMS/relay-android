/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.reply

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The plain-SMS reply codec (item 7): Kristin's own visible-block
 * format, and the encrypted reply envelope. The block is READABLE
 * text — a non-Relay recipient sees the quote as a regular message —
 * and carries NO invisible characters (iPhone surfaces hidden
 * content as visible gibberish; the RLYH probe leak proved it).
 */
class ReplyQuoteCodecTest {

    // ──────────────────── The plain-SMS block ────────────────────

    @Test
    fun `encode wraps the reply in Kristin's block`() {
        val encoded = PlainSmsReplyCodec.encode(
            ReplyQuote(senderAddress = "+33611111111", text = "You said we could go..."),
            body = "Yes, that is ok",
        )

        assertThat(encoded).isEqualTo(
            "----\nReplying to \"You said we could go...\"\n\nYes, that is ok\n----",
        )
    }

    @Test
    fun `encode truncates a long original to 140 chars`() {
        val long = "word ".repeat(50)
        val encoded = PlainSmsReplyCodec.encode(
            ReplyQuote(senderAddress = null, text = long),
            body = "ok",
        )

        val quoted = PlainSmsReplyCodec.decode(encoded)?.quoteText
        assertThat(quoted).isNotNull()
        assertThat(quoted!!.length).isEqualTo(140)
        assertThat(quoted).isEqualTo("word ".repeat(28))
    }

    @Test
    fun `encode collapses whitespace in the quoted excerpt`() {
        val encoded = PlainSmsReplyCodec.encode(
            ReplyQuote(senderAddress = null, text = "first line\nsecond   line"),
            body = "ok",
        )

        assertThat(PlainSmsReplyCodec.decode(encoded)?.quoteText)
            .isEqualTo("first line second line")
    }

    @Test
    fun `decode strips the scaffolding and returns the reply body`() {
        val block = "----\nReplying to \"You said we could go...\"\n\nYes, that is ok\n----"

        val decoded = PlainSmsReplyCodec.decode(block)

        assertThat(decoded).isNotNull()
        assertThat(decoded!!.quoteText).isEqualTo("You said we could go...")
        assertThat(decoded.replyBody).isEqualTo("Yes, that is ok")
    }

    @Test
    fun `decode keeps a multi-line reply body intact`() {
        val encoded = PlainSmsReplyCodec.encode(
            ReplyQuote(senderAddress = null, text = "original"),
            body = "line one\nline two\nline three",
        )

        assertThat(PlainSmsReplyCodec.decode(encoded)?.replyBody)
            .isEqualTo("line one\nline two\nline three")
    }

    @Test
    fun `decode ignores text after the closing separator`() {
        val block = "----\nReplying to \"original\"\n\nreply\n----\n--\nSent from Relay"

        val decoded = PlainSmsReplyCodec.decode(block)

        assertThat(decoded).isNotNull()
        assertThat(decoded!!.replyBody).isEqualTo("reply")
    }

    @Test
    fun `decode returns null for a plain message`() {
        assertThat(PlainSmsReplyCodec.decode("just a normal message")).isNull()
        assertThat(PlainSmsReplyCodec.decode("")).isNull()
    }

    @Test
    fun `decode returns null when the scaffolding is incomplete`() {
        // No closing separator.
        assertThat(
            PlainSmsReplyCodec.decode("----\nReplying to \"original\"\n\nreply"),
        ).isNull()
        // No blank line after the quote line.
        assertThat(
            PlainSmsReplyCodec.decode("----\nReplying to \"original\"\nreply\n----"),
        ).isNull()
        // Wrong separator.
        assertThat(
            PlainSmsReplyCodec.decode("====\nReplying to \"original\"\n\nreply\n===="),
        ).isNull()
    }

    @Test
    fun `encode carries no invisible characters`() {
        val encoded = PlainSmsReplyCodec.encode(
            ReplyQuote(senderAddress = null, text = "original with émoji 🎉"),
            body = "reply",
        )

        // No zero-width / BOM / variation-selector characters anywhere.
        assertThat(encoded.none { it.code in 0x200B..0x200F || it.code == 0xFEFF }).isTrue()
        assertThat(encoded).doesNotContain("\u200B")
        assertThat(encoded).doesNotContain("\uFEFF")
    }

    @Test
    fun `encode-decode round-trips Kristin's example`() {
        val quote = ReplyQuote(senderAddress = "+33611111111", text = "You said we could go...")
        val encoded = PlainSmsReplyCodec.encode(quote, "Yes, that is ok")

        val decoded = PlainSmsReplyCodec.decode(encoded)

        assertThat(decoded?.quoteText).isEqualTo("You said we could go...")
        assertThat(decoded?.replyBody).isEqualTo("Yes, that is ok")
    }

    // ──────────────────── The encrypted envelope ────────────────────

    @Test
    fun `envelope round-trips quote and body`() {
        val quote = ReplyQuote(senderAddress = "+33622222222", text = "the original text")
        val encoded = E2eReplyEnvelope.encode(quote, "the reply")

        val decoded = E2eReplyEnvelope.decode(encoded)

        assertThat(decoded).isNotNull()
        assertThat(decoded!!.quote.senderAddress).isEqualTo("+33622222222")
        assertThat(decoded.quote.text).isEqualTo("the original text")
        assertThat(decoded.body).isEqualTo("the reply")
    }

    @Test
    fun `envelope truncates a long quoted text to 140 chars`() {
        val quote = ReplyQuote(senderAddress = null, text = "x".repeat(300))
        val encoded = E2eReplyEnvelope.encode(quote, "reply")

        assertThat(E2eReplyEnvelope.decode(encoded)?.quote?.text?.length).isAtMost(140)
    }

    @Test
    fun `envelope decode returns null for a plain body`() {
        assertThat(E2eReplyEnvelope.decode("just a normal message")).isNull()
        assertThat(E2eReplyEnvelope.decode("")).isNull()
    }

    @Test
    fun `envelope decode returns null for a wrong version`() {
        val wrongVersion = "{\"v\":2,\"q\":\"+33611111111\",\"t\":\"original\",\"b\":\"reply\"}"

        assertThat(E2eReplyEnvelope.decode(wrongVersion)).isNull()
    }

    @Test
    fun `envelope decode returns null for malformed JSON`() {
        assertThat(E2eReplyEnvelope.decode("{\"v\":1,\"q\":")).isNull()
    }

    @Test
    fun `envelope tolerates a null quoted sender`() {
        val encoded = E2eReplyEnvelope.encode(ReplyQuote(senderAddress = null, text = "orig"), "r")

        val decoded = E2eReplyEnvelope.decode(encoded)

        assertThat(decoded).isNotNull()
        assertThat(decoded!!.quote.senderAddress).isNull()
    }
}
