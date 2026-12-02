/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

/**
 * Offline-read backfill (round 74): a peer's read that lands while a
 * linked device is offline never reaches it. The phone records
 * `readAt` locally, but the reconnect delta only carries NEW messages
 * (above `sinceMessageId`), and the live states watch only observes
 * ids pushed in the current session (first sighting = baseline, not
 * pushed; each reconnect starts with empty `watchedIds`) — so the
 * device stays on "Delivered" indefinitely, until a full re-sync.
 * The desktop's receive side is correct (`onMessageUpdated` applies
 * `read_at`; `message_updated` is in the Rust allowlist) and the
 * tablet's ([com.relay.sms.sync.client.ClientMirror
 * .applyMessageUpdated] applies `readAt` live) — this is a phone-side
 * gap, not a client bug.
 *
 * After a FULL-mode reconnect delta, this pushes one
 * `message_updated` per conversation carrying the last outgoing
 * message's current state (`read_at` + status) — the only message
 * per conversation that displays Read. No new frame type, no
 * client change: the desktop's `updateMessageFields` and the
 * tablet's `applyMessageUpdated` already apply it idempotently
 * (a frame that omits `read_at` keeps the stored time; a frame
 * that carries it updates it — and a `read_at` is stamped once
 * and never rewritten, so a repeat backfill sends the same value).
 *
 * Scoped to the last outgoing message per conversation: a
 * conversation whose last outgoing was never read needs no frame
 * (the client already shows its status correctly), and older
 * read messages below it display nothing — only the last
 * outgoing carries the Read line. A fresh sync needs no backfill
 * at all: every message streams with its current `read_at`.
 *
 * The scan reads newest-first pages below the client's cursor
 * (only messages the client already holds can need a backfill —
 * anything above it rode the delta with its current `read_at`),
 * and stops at [MAX_BACKFILL_PAGES]: the message the peer just
 * read sits at or near the top (their reply, if any, is right
 * above it) — past 600 incoming messages the backfill is skipped
 * and the live path covers future reads. Extracted from
 * [SyncEngine] rather than added to it: the engine is already at
 * Detekt's LargeClass ceiling.
 */
internal class OfflineReadBackfill(
    private val source: SyncMessageSource,
    private val send: suspend (String) -> Unit,
) {
    /**
     * Pushes the backfill frames for a FULL-mode reconnect delta:
     * one `message_updated` per conversation whose last outgoing
     * message (at or below [sinceId]) was read. Conversations
     * with no outgoing message, or whose last outgoing was never
     * read, send nothing.
     */
    suspend fun backfillAfterDelta(conversations: List<SyncedConversation>, sinceId: Long) {
        for (conversation in conversations) {
            val lastOutgoing = lastOutgoingAtOrBelow(conversation, sinceId)
            val readAt = lastOutgoing?.readAt
            if (readAt != null) {
                send(
                    SyncProtocol.encodeMessageUpdated(
                        SyncProtocol.MessageUpdated(
                            messageId = lastOutgoing.id,
                            conversationId = conversation.id,
                            status = lastOutgoing.status,
                            readAt = readAt,
                        ),
                    ),
                )
            }
        }
    }

    /**
     * The newest outgoing message at or below [sinceId], or null
     * when the conversation has none there (or none within the
     * page cap). Pages newest-first so the usual case — the read
     * message at the top, or just under the peer's reply — costs
     * a single page.
     */
    private suspend fun lastOutgoingAtOrBelow(
        conversation: SyncedConversation,
        sinceId: Long,
    ): SyncedMessage? {
        val conversationId = conversation.id.toLongOrNull() ?: return null
        var beforeId: Long? = sinceId + 1
        var pages = 0
        var found: SyncedMessage? = null
        while (beforeId != null && found == null && pages < MAX_BACKFILL_PAGES) {
            val page = source.messagesBefore(
                conversationId,
                beforeId,
                SyncEngine.MESSAGE_BATCH_SIZE,
            )
            found = page.firstOrNull { it.direction == DIRECTION_OUTGOING }
            beforeId = nextBeforeId(page)
            pages++
        }
        return found
    }

    /**
     * The `before_id` for the page below [page], or null when the
     * thread is exhausted below it (a short page is the tail).
     */
    private fun nextBeforeId(page: List<SyncedMessage>): Long? {
        if (page.isEmpty() || page.size < SyncEngine.MESSAGE_BATCH_SIZE) return null
        return page.last().id.toLongOrNull()
    }

    companion object {
        /** The wire value of [SyncedMessage.direction] for a sent message. */
        const val DIRECTION_OUTGOING: String = "outgoing"

        /** Pages scanned per conversation looking for its last outgoing message. */
        const val MAX_BACKFILL_PAGES: Int = 3
    }
}
