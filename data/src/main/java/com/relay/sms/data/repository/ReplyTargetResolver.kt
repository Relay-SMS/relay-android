/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.repository

import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.reply.PlainSmsReplyCodec
import com.relay.sms.domain.reply.ReplyQuote
import javax.inject.Inject

/**
 * Resolves an incoming reply quote to a local row (item 7), by
 * BODY-TEXT MATCHING — the same matcher reactions already use
 * ([ConversationMirror.findReactionTarget] is the reaction twin
 * of this search, kept separate because the mirror is at its
 * Detekt function ceiling and must not grow in place).
 *
 * The quoted text is only an EXCERPT (first ~140 chars — see
 * [com.relay.sms.domain.reply.ReplyQuote.excerpt]), so the match
 * is exact-first, then prefix: a message whose body EQUALS the
 * excerpt (after whitespace normalisation) wins; otherwise the
 * most recent message whose body STARTS WITH the excerpt wins.
 * Most-recent-first in both passes, so a reply to an old message
 * with a short text still finds the right row when a newer
 * message shares its prefix.
 *
 * The target must be dated at most [REPLY_DATE_TOLERANCE_MS]
 * after the reply itself (same 60-second skew allowance as
 * reactions — MMS ordering can skew dates). A target dated after
 * the reply cannot be what was quoted.
 *
 * Honest limits (shared with reactions): when two messages in
 * the thread have IDENTICAL text, the resolution may link the
 * wrong twin — but the quote text itself still displays
 * correctly from the stored snapshot, so the user sees the right
 * quote; only a future tap-to-jump link could point at the
 * wrong twin. An empty excerpt never matches (a reply to a
 * photo or an empty message resolves by snapshot only).
 */
class ReplyTargetResolver @Inject constructor(
    private val messageDao: MessageDao,
) {
    suspend fun resolve(
        conversationId: Long,
        quotedText: String,
        replyDateMs: Long,
    ): MessageEntity? {
        val excerpt = quotedText.collapseWhitespace()
        if (excerpt.isEmpty()) return null
        val maxDateMs = replyDateMs + REPLY_DATE_TOLERANCE_MS
        val recent = messageDao.findRecentForConversation(
            conversationId = conversationId,
            limit = LOOKUP_LIMIT,
        )
        val exact = recent.firstOrNull { entity ->
            entity.date <= maxDateMs && entity.body.collapseWhitespace() == excerpt
        }
        if (exact != null) return exact
        return recent.firstOrNull { entity ->
            entity.date <= maxDateMs && entity.body.collapseWhitespace().startsWith(excerpt)
        }
    }

    private fun String.collapseWhitespace(): String =
        this.replace(Regex("\\s+"), " ").trim()

    companion object {
        /** The date-skew allowance, mirroring reactions (60 seconds). */
        const val REPLY_DATE_TOLERANCE_MS: Long = 60_000L

        /** The recent-message window scanned, mirroring the tapback fallback. */
        const val LOOKUP_LIMIT: Int = 500
    }
}

/**
 * The ingest-time result of [ReplyTargetResolver
 * .resolveIncomingReply]: the body to store (the reply text
 * with any quote scaffolding stripped), the resolved target id
 * (null when the quoted message is not in this thread), and the
 * snapshot to store (nulls when the message is not a reply).
 */
data class ResolvedIncomingReply(
    val body: String,
    val replyToMessageId: Long?,
    val replyQuoteSender: String?,
    val replyQuoteText: String?,
)

/**
 * The shared ingest step for an incoming message (plain SMS,
 * group SMS, MMS caption, decrypted E2E text): turns the wire
 * form into the row. An explicit [explicitQuote] (the decrypted
 * E2E envelope) wins; otherwise the plain-SMS visible block is
 * parsed out of [body] ([com.relay.sms.domain.reply
 * .PlainSmsReplyCodec.decode]). A message with no quote passes
 * through untouched.
 *
 * The snapshot sender comes from the explicit quote when the
 * transport carried it (E2E), else from the resolved target row
 * (the plain-SMS block carries no sender) — so the fallback
 * label stays right even after the target is deleted.
 */
suspend fun ReplyTargetResolver.resolveIncomingReply(
    conversationId: Long,
    body: String,
    date: Long,
    explicitQuote: ReplyQuote?,
): ResolvedIncomingReply {
    val decoded = if (explicitQuote != null) null else PlainSmsReplyCodec.decode(body)
    val quoteText = explicitQuote?.text ?: decoded?.quoteText
    val storedBody = if (explicitQuote != null) body else decoded?.replyBody ?: body
    if (quoteText == null) {
        return ResolvedIncomingReply(
            body = storedBody,
            replyToMessageId = null,
            replyQuoteSender = null,
            replyQuoteText = null,
        )
    }
    val target = resolve(conversationId, quoteText, date)
    return ResolvedIncomingReply(
        body = storedBody,
        replyToMessageId = target?.id,
        replyQuoteSender = explicitQuote?.senderAddress ?: target?.address,
        replyQuoteText = quoteText,
    )
}
