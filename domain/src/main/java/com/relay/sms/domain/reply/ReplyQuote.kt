/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.reply

import com.relay.sms.domain.e2e.CompactBinaryCodec
import com.relay.sms.domain.e2e.CompactBinaryCodec.phone
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A quoted message — the sender's address (when known) plus the
 * quoted text. The address is the raw address of the message being
 * replied to; `null` when the transport cannot carry it (the plain
 * SMS visible block names only the text — see
 * [PlainSmsReplyCodec]).
 *
 * Item 7 — incoming replies as quotes (2026-12-01): the reply
 * metadata was never put on the wire — it lived only on the
 * sender's own phone, in the local mirror row — so an incoming
 * reply rendered as a normal text on the peer. A [ReplyQuote] is
 * the unit that now travels: inside the visible block of a plain
 * SMS / MMS text part, or inside the encrypted payload of an
 * encrypted text. The receiver stores it on the row (snapshot)
 * and resolves it to a local `replyToMessageId` when the target
 * is found, so the thread renders the quote from the id — or
 * from the snapshot when the target is missing.
 */
data class ReplyQuote(
    val senderAddress: String?,
    val text: String,
) {
    /**
     * The quoted text as shown in a render preview: whitespace
     * collapsed to single spaces (the quote must stay on one
     * line in the plain-SMS block) and truncated to
     * [QUOTE_MAX_CHARS] — the same 140 characters the thread
     * render shows (`tgt.body.take(140)`).
     */
    val excerpt: String
        get() = text.replace(WHITESPACE_REGEX, " ").trim().take(QUOTE_MAX_CHARS)

    companion object {
        /** The render preview length, in characters (matches the thread render). */
        const val QUOTE_MAX_CHARS: Int = 140
    }
}

private val WHITESPACE_REGEX: Regex = Regex("\\s+")

/**
 * The plain-SMS reply block (item 7) — Kristin's own format
 * (2026-12-01), Relay's own design, re-implemented from scratch:
 *
 *     ----
 *     Replying to "<excerpt>"
 *
 *     <reply text>
 *     ----
 *
 * The block is VISIBLE text: a non-Relay recipient (Qik, an
 * iPhone) reads it as a regular message that looks like a reply.
 * There is deliberately NO hidden payload — no invisible
 * characters, no zero-width marker, nothing a phone could surface
 * as gibberish (the RLYH probe leak of 2026-11-28 proved iPhones
 * show hidden content as visible text). The quote is the excerpt
 * only ([ReplyQuote.excerpt], first ~140 chars, one line), so a
 * long original never bloats the message.
 *
 * A signature, when the sender has one, goes AFTER the closing
 * separator — the block stays parseable and the signature stays
 * visible to non-Relay recipients. [decode] ignores everything
 * after the closing separator.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object PlainSmsReplyCodec {

    private const val SEPARATOR: String = "----"
    private const val HEADER_PREFIX: String = "Replying to \""

    /**
     * Encodes [quote] + [body] as the visible block. [body] is
     * the reply text verbatim (the caller appends a signature
     * after the block when there is one).
     */
    fun encode(quote: ReplyQuote, body: String): String = buildString {
        appendLine(SEPARATOR)
        appendLine("$HEADER_PREFIX${quote.excerpt}\"")
        appendLine()
        appendLine(body)
        append(SEPARATOR)
    }

    /** The parsed block: the quoted excerpt and the reply text with the scaffolding stripped. */
    data class DecodedReply(
        val quoteText: String,
        val replyBody: String,
    )

    /**
     * Parses [body] as a reply block. Returns null for anything
     * that is not one — a regular message, a block without its
     * closing separator, a block whose quote line is malformed.
     * Never throws on input. The strict shape (separator first,
     * quote on the second line, blank third line, closing
     * separator) is what keeps an ordinary message that happens
     * to contain `----` from parsing as a reply.
     */
    fun decode(body: String): DecodedReply? {
        val lines = body.lines()
        if (lines.size < 4 || lines[0] != SEPARATOR) return null
        val header = lines[1]
        if (!isQuoteHeader(header) || lines[2].isNotBlank()) return null
        val closing = lines.indexOfFirstFrom(3) { it == SEPARATOR } ?: return null
        val quoteText = header.substring(HEADER_PREFIX.length, header.length - 1)
        val replyBody = lines.subList(3, closing).joinToString("\n").trim()
        return DecodedReply(quoteText = quoteText, replyBody = replyBody)
    }

    /** The second line of a block: `Replying to "<excerpt>"` (non-empty excerpt). */
    private fun isQuoteHeader(header: String): Boolean =
        header.startsWith(HEADER_PREFIX) &&
            header.endsWith("\"") &&
            header.length >= HEADER_PREFIX.length + 1

    private fun List<String>.indexOfFirstFrom(from: Int, predicate: (String) -> Boolean): Int? {
        for (i in from until size) {
            if (predicate(this[i])) return i
        }
        return null
    }
}

/**
 * The encrypted reply envelope (item 7): the reply snapshot
 * carried INSIDE the encrypted TEXT / GROUP_TEXT payload, so the
 * peer renders the quote directly without resolving anything.
 * The payload TYPE is what marks it — a new wire type
 * (`TEXT_REPLY` / `GROUP_TEXT_REPLY`, see
 * [com.relay.sms.e2e.E2eWireFormat.PayloadType]) — so an old
 * build throws on the unknown type and drops the message
 * instead of displaying the raw envelope as message text.
 *
 * JSON shape (fixed contract between sender and receiver — do
 * not change without changing both halves):
 *
 *     {"v":1,"q":"<quoted sender address or null>","t":"<quoted excerpt, ≤140 chars>","b":"<reply body>"}
 *
 * Edit/delete (capability flags bit 4) adds one optional field,
 * `"id":"<uuid>"`: the reply's own stable message id, present only
 * when the peer (or every group member) declared edit/delete
 * capability, so the reply can later be edited/deleted like any
 * identified text. The decoder's `ignoreUnknownKeys` means an old
 * build would skip the field — but the capability gate means an
 * old build never receives it in the first place.
 *
 * `t` is the truncated excerpt, exactly what the render preview
 * shows — the receiver resolves it to a local row by body-prefix
 * matching (the same matcher reactions use) and keeps the
 * snapshot for display when the target is not found.
 */
object E2eReplyEnvelope {

    private val json: Json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Envelope(
        val v: Int = 1,
        val q: String? = null,
        val t: String,
        val b: String,
        // Edit/delete: the reply's stable UUID, only for a capable peer.
        val id: String? = null,
    )

    /**
     * Encodes [quote] + [body] as the encrypted-payload plaintext.
     * [e2eMessageId] is the reply's stable UUID for an
     * edit/delete-capable peer; null (the default) omits the field
     * and the envelope is byte-identical to the pre-edit/delete form.
     */
    fun encode(quote: ReplyQuote, body: String, e2eMessageId: String? = null): String =
        json.encodeToString(
            Envelope(q = quote.senderAddress, t = quote.excerpt, b = body, id = e2eMessageId),
        )

    /** The decoded envelope: the snapshot, the reply body, and its stable id when carried. */
    data class DecodedEnvelope(
        val quote: ReplyQuote,
        val body: String,
        val e2eMessageId: String? = null,
    )

    /**
     * Decodes [plaintext] as an envelope. Returns null when it is
     * not one (wrong version, malformed JSON) — the caller then
     * treats the whole plaintext as an ordinary body.
     */
    fun decode(plaintext: String): DecodedEnvelope? {
        val envelope = runCatching { json.decodeFromString<Envelope>(plaintext) }.getOrNull()
            ?: return null
        if (envelope.v != 1) return null
        // A carried id must be a canonical UUID: a malformed one
        // makes the whole envelope malformed, never a stored id a
        // later mutation could be matched against by accident.
        if (envelope.id != null && !E2eMessageMutationCodec.isValidMessageId(envelope.id)) {
            return null
        }
        return DecodedEnvelope(
            quote = ReplyQuote(senderAddress = envelope.q, text = envelope.t),
            body = envelope.b,
            e2eMessageId = envelope.id,
        )
    }

    // Compact binary form (2026-12-18, flags2 bit 3): the JSON
    // envelope's syntax + 36-char UUID cost ~60 bytes over the
    // excerpt and body, putting a typical short reply at two
    // SMS segments. The binary form —
    // `[0xC8][flags][uuid:16?][sender?][excerpt][body]` — keeps
    // the FULL excerpt (never shortened: the receiver resolves
    // the target by excerpt prefix, and a shorter prefix could
    // bind the quote to the wrong message) and packs a phone
    // sender to 6 bytes. Only sent to a compact-binary peer
    // (every member, for a group); [decodeBytes] accepts the
    // legacy JSON form too.
    private const val BINARY_FLAG_ID: Int = 0x01
    private const val BINARY_FLAG_SENDER_PACKED: Int = 0x02
    private const val BINARY_FLAG_SENDER_TEXT: Int = 0x04
    private const val MAX_EXCERPT_BYTES: Int = ReplyQuote.QUOTE_MAX_CHARS * 4
    private const val MAX_SENDER_BYTES: Int = 320
    private const val MAX_BODY_BYTES: Int = 32_000

    /** Encodes the envelope in the compact binary form. */
    fun encodeBinary(quote: ReplyQuote, body: String, e2eMessageId: String? = null): ByteArray {
        val packedSender = quote.senderAddress?.let { CompactBinaryCodec.packPhone(it) }
        var flags = 0
        if (e2eMessageId != null) flags = flags or BINARY_FLAG_ID
        if (packedSender != null) {
            flags = flags or BINARY_FLAG_SENDER_PACKED
        } else if (quote.senderAddress != null) {
            flags = flags or BINARY_FLAG_SENDER_TEXT
        }
        val writer = CompactBinaryCodec.Writer()
            .byte(CompactBinaryCodec.TAG_REPLY)
            .byte(flags)
        if (e2eMessageId != null) writer.uuid(e2eMessageId)
        if (packedSender != null) {
            writer.bytes(packedSender)
        } else if (quote.senderAddress != null) {
            writer.text(quote.senderAddress)
        }
        writer.text(quote.excerpt)
        writer.bytes(body.toByteArray(Charsets.UTF_8))
        return writer.build()
    }

    /**
     * Decodes an envelope from either form: compact binary when
     * the tag says so, legacy JSON otherwise. Null when
     * malformed — the caller then treats the plaintext as an
     * ordinary body, exactly like [decode].
     */
    @Suppress("ReturnCount")
    fun decodeBytes(plaintext: ByteArray): DecodedEnvelope? {
        if (plaintext.isEmpty() ||
            (plaintext[0].toInt() and 0xFF) != CompactBinaryCodec.TAG_REPLY
        ) {
            return decode(plaintext.toString(Charsets.UTF_8))
        }
        val reader = CompactBinaryCodec.Reader(plaintext)
        if (reader.tag() != CompactBinaryCodec.TAG_REPLY) return null
        val flags = reader.byte() ?: return null
        val knownFlags = BINARY_FLAG_ID or BINARY_FLAG_SENDER_PACKED or BINARY_FLAG_SENDER_TEXT
        if (flags and knownFlags.inv() != 0) return null
        if (flags and BINARY_FLAG_SENDER_PACKED != 0 &&
            flags and BINARY_FLAG_SENDER_TEXT != 0
        ) {
            return null
        }
        val id = if (flags and BINARY_FLAG_ID != 0) reader.uuid() ?: return null else null
        val sender = when {
            flags and BINARY_FLAG_SENDER_PACKED != 0 -> reader.phone() ?: return null
            flags and BINARY_FLAG_SENDER_TEXT != 0 ->
                reader.text(MAX_SENDER_BYTES) ?: return null
            else -> null
        }
        val excerpt = reader.text(MAX_EXCERPT_BYTES) ?: return null
        val body = reader.restText(MAX_BODY_BYTES) ?: return null
        if (!reader.exhausted()) return null
        return DecodedEnvelope(
            quote = ReplyQuote(senderAddress = sender, text = excerpt),
            body = body,
            e2eMessageId = id,
        )
    }
}
