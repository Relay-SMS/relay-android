/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.model.MessageSearchHit
import kotlinx.coroutines.flow.Flow

/** Projection for [MessageDao.stalePendingMmsSystemRows]. */
data class StalePendingMmsRow(val id: Long, val mmsSystemId: Long)

@Dao
interface MessageDao {

    /**
     * v1.4.1 — excludes the **reaction sentinel rows** so the thread doesn't paint
     * an empty bubble for every Tapback-folded reaction. Two flavors of sentinel
     * exist :
     *
     *   - **Incoming sentinel** — inserted by [com.relay.sms.data.repository
     *     .ConversationMirror.upsertReactionSentinel] after we fold an incoming
     *     Tapback SMS into a reaction badge. Carries the `telephony_uri` of the
     *     system inbox row so the UNIQUE index blocks
     *     [com.relay.sms.data.sync.TelephonySyncManager] from re-importing
     *     the `Reacted ❤️ to «…»` body as a phantom text bubble.
     *   - **Outgoing sentinel** — inserted by [com.relay.sms.data.repository
     *     .ConversationMirror.upsertOutgoingSms] when [SendReactionUseCase]
     *     passes `localMirrorBody = ""`. The Tapback SMS is still on the wire +
     *     in the system inbox (read by other SMS apps / the correspondent), but
     *     the reactor doesn't see a redundant outgoing text bubble in their own
     *     thread — they already have the local badge on the message they
     *     reacted to.
     *
     * Both sentinels used to be recognised by their SHAPE — `body = ''` + no attachment + no
     * reaction emoji — on the assumption that a legitimate empty body always carries an
     * attachment. **That assumption was false**: a captionless MMS restored from a backup
     * comes back without its attachments (the backup does not carry them) and took exactly
     * that shape — imported, counted, shown nowhere.
     *
     * v1.28.4 — the sentinel now DECLARES itself (`hidden = 1`, set by its only two producers)
     * and every reader filters on that column, never on the shape.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND hidden = 0
        ORDER BY date ASC, id ASC
        """
    )
    fun observeForConversation(conversationId: Long): Flow<List<MessageEntity>>

    /**
     * Bounded window: the [limit] most recent messages, returned oldest-first for the UI.
     *
     * v1.24.0 (finding A) — [observeForConversation] has no `LIMIT`, so every incoming SMS and
     * every draft keystroke re-read, re-mapped and re-diffed the whole thread. On a 5 000-message
     * conversation that is 5 000 rows of work per emission. The thread UI uses this window
     * instead; [observeForConversation] stays unbounded because the PDF export
     * (`ExportConversationPdfUseCase`) must see the entire history — bounding it would silently
     * export a truncated document.
     *
     * The `id` tie-breaker is **not optional**. `date` alone is not unique — a multipart MMS lands
     * with identical timestamps — and without a total order the window boundary is
     * non-deterministic, so a row can be dropped or duplicated between two emissions.
     *
     * The `(conversation_id, date)` index covers this ordering; no new index is needed.
     *
     * The exclusion predicate is kept verbatim from [observeForConversation] — it hides the
     * reaction sentinels documented there.
     */
    @Query(
        """
        SELECT * FROM (
            SELECT * FROM messages
            WHERE conversation_id = :conversationId
              AND hidden = 0
            ORDER BY date DESC, id DESC
            LIMIT :limit
        ) ORDER BY date ASC, id ASC
        """
    )
    fun observeWindowForConversation(conversationId: Long, limit: Int): Flow<List<MessageEntity>>

    /**
     * Whole-thread statistics, computed in SQL over **every** message — never over the loaded
     * window.
     *
     * The conversation info panel shows "N messages, from … to …". Deriving those from the window
     * would quietly report the window's own bounds as the conversation's, so a 5 000-message
     * thread would claim to hold 200 and to start last Tuesday. `COUNT`/`MIN`/`MAX` over the
     * indexed `(conversation_id, date)` pair is cheap enough to observe continuously.
     *
     * Same exclusion predicate as [observeWindowForConversation].
     */
    @Query(
        """
        SELECT COUNT(*) AS total, MIN(date) AS firstAt, MAX(date) AS lastAt FROM messages
        WHERE conversation_id = :conversationId
          AND hidden = 0
        """
    )
    fun observeStatsForConversation(conversationId: Long): Flow<ThreadStats>

    /**
     * Feedback round 5 — full-history thread search: ids of the messages in
     * [conversationId] whose body contains the (already escaped) LIKE [pattern],
     * oldest first, over the WHOLE thread — not just the loaded window. `LIKE`
     * keeps the literal-substring semantics of the thread search (an FTS `MATCH`
     * would only match whole tokens, so "trad" would miss "trading"). The caller
     * builds the pattern as `"%" + escapeLikePattern(query) + "%"`; SQLite `LIKE`
     * is ASCII-only case-insensitive, so an accented query ("café") misses an
     * all-caps accented body ("CAFÉ") — the UI-side range computation is
     * Unicode-aware, so a match the SQL finds is always highlighted.
     *
     * A `Flow` (not a one-shot suspend): Room re-runs it on table invalidation,
     * so the match count stays fresh if a matching message arrives mid-search.
     */
    @Query(
        """
        SELECT id FROM messages
        WHERE conversation_id = :conversationId
          AND hidden = 0
          AND body LIKE :pattern ESCAPE '\'
        ORDER BY date ASC, id ASC
        """
    )
    fun observeSearchIdsInConversation(conversationId: Long, pattern: String): Flow<List<Long>>

    /**
     * Feedback round 5 — bounded window ENDING at a message: the [limit] most
     * recent messages at or before ([anchorDate], [anchorId]), oldest first.
     * The target message is the LAST row of the window, so the thread lands on it
     * at the bottom with its preceding messages as context. The keyset predicate
     * mirrors the tail window's ordering (`date DESC, id DESC`) — the `id`
     * tie-breaker is not optional, multipart MMS parts share timestamps.
     *
     * The caller passes `limit + 1` and drops the oldest row when more arrive:
     * that is how it knows whether older messages exist beyond the window
     * (a stats-based `messages.size < total` check would lie near the thread
     * start — the window can be smaller than the thread while no older message
     * exists past the anchor).
     */
    @Query(
        """
        SELECT * FROM (
            SELECT * FROM messages
            WHERE conversation_id = :conversationId
              AND hidden = 0
              AND (date < :anchorDate OR (date = :anchorDate AND id <= :anchorId))
            ORDER BY date DESC, id DESC
            LIMIT :limit
        ) ORDER BY date ASC, id ASC
        """
    )
    fun observeWindowEndingAt(
        conversationId: Long,
        anchorDate: Long,
        anchorId: Long,
        limit: Int,
    ): Flow<List<MessageEntity>>

    /**
     * Bounded window STARTING after a message: the [limit] oldest
     * messages strictly after ([anchorDate], [anchorId]), oldest
     * first — the below-the-match half of an anchored jump window
     * (see [observeWindowEndingAt]). Same exclusion predicate and
     * total order; the caller passes `limit + 1` and drops the
     * newest row when more arrive, proving newer messages exist
     * beyond the window.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND hidden = 0
          AND (date > :anchorDate OR (date = :anchorDate AND id > :anchorId))
        ORDER BY date ASC, id ASC
        LIMIT :limit
        """
    )
    fun observeWindowStartingAfter(
        conversationId: Long,
        anchorDate: Long,
        anchorId: Long,
        limit: Int,
    ): Flow<List<MessageEntity>>

    /**
     * One-shot page of the [limit] messages strictly older than
     * ([beforeDate], [beforeId]), oldest first — the window
     * expansion fetch ([MessageWindowExpansion]): chunked
     * transfers store one row per part, so the bounded window
     * widens backwards until it holds enough VISIBLE units and
     * does not cut a transfer in half. Same exclusion predicate
     * and total order as [observeWindowForConversation].
     */
    @Query(
        """
        SELECT * FROM (
            SELECT * FROM messages
            WHERE conversation_id = :conversationId
              AND hidden = 0
              AND (date < :beforeDate OR (date = :beforeDate AND id < :beforeId))
            ORDER BY date DESC, id DESC
            LIMIT :limit
        ) ORDER BY date ASC, id ASC
        """
    )
    suspend fun findWindowBefore(
        conversationId: Long,
        beforeDate: Long,
        beforeId: Long,
        limit: Int,
    ): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun findById(id: Long): MessageEntity?

    /**
     * Edit/delete (schema v41) — every row carrying one stable
     * wire UUID. Deliberately NOT `LIMIT 1` and the index is not
     * unique: the same UUID in another conversation is a
     * different message, and the mutation applier picks the row
     * whose conversation, sender, direction and encryption match
     * the authenticated mutation — a row that matches only the id
     * is never touched.
     */
    @Query("SELECT * FROM messages WHERE e2e_message_id = :e2eMessageId")
    suspend fun findByE2eMessageId(e2eMessageId: String): List<MessageEntity>

    /**
     * Direct text (Slice 1) — the exactly-once dedupe lookup:
     * the incoming encrypted row already carrying [e2eMessageId]
     * in THIS conversation, if any. Scoped by conversation +
     * direction + encryption, so the same UUID elsewhere (a
     * group row, our own outgoing row) is a different message
     * and never dedupes against this one. Read inside the
     * insert transaction, so a direct copy and a late SMS
     * fallback racing each other still insert exactly once.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND e2e_message_id = :e2eMessageId
          AND direction = 0 AND encrypted = 1 AND hidden = 0
        LIMIT 1
        """,
    )
    suspend fun findIncomingByE2eMessageId(
        conversationId: Long,
        e2eMessageId: String,
    ): MessageEntity?

    /**
     * Direct text (Slice 1) — URI-less encrypted SMS rows in
     * [conversationId] dated inside the import window: the
     * Room twins a plaintext provider row (written for a
     * direct-carried text, either direction) may belong to.
     * The importer links the provider URI onto the twin and
     * skips the row instead of importing a plain duplicate,
     * covering the window between the provider insert and
     * the link. Date-bounded so a long encrypted thread does
     * not load whole on every sync page.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND type = 0 AND encrypted = 1 AND hidden = 0
          AND telephony_uri IS NULL
          AND date BETWEEN :fromMs AND :toMs
        """,
    )
    suspend fun findDirectTextProviderCandidates(
        conversationId: Long,
        fromMs: Long,
        toMs: Long,
    ): List<MessageEntity>

    /** Media delete — stamps the stable UUID on an existing row (retry / key arrival). */
    @Query("UPDATE messages SET e2e_message_id = :e2eMessageId WHERE id = :messageId")
    suspend fun setE2eMessageId(messageId: Long, e2eMessageId: String?)

    /**
     * Edit/delete (schema v41) — applies one edit to one row:
     * body, edited marker and revision, and nothing else (the
     * reaction badge, read/starred state and timestamps survive
     * an edit untouched; the FTS index follows the body through
     * its content-entity triggers). Conditional on a strictly
     * higher [revision], so a replayed or out-of-order edit
     * writes nothing. Returns the rows changed (0 or 1).
     */
    @Query(
        """
        UPDATE messages
        SET body = :body, edited_at = :editedAt, edit_revision = :revision
        WHERE id = :id AND edit_revision < :revision
        """,
    )
    suspend fun applyE2eEdit(id: Long, body: String, editedAt: Long, revision: Int): Int

    /**
     * Edit/delete (schema v41) — refreshes the quote snapshot of
     * every resolved reply to [targetId] in its conversation, so
     * a reply quoting an edited message shows the edited excerpt
     * (the snapshot is what renders when the target is outside
     * the loaded window). Unresolved replies (snapshot only, no
     * target id) cannot be matched to the edited row and keep
     * the excerpt they arrived with.
     */
    @Query(
        """
        UPDATE messages SET reply_quote_text = :quoteText
        WHERE conversation_id = :conversationId AND reply_to_message_id = :targetId
        """,
    )
    suspend fun updateReplyQuoteTextForTarget(
        conversationId: Long,
        targetId: Long,
        quoteText: String,
    ): Int

    @Query("SELECT * FROM messages WHERE telephony_uri = :uri LIMIT 1")
    suspend fun findByTelephonyUri(uri: String): MessageEntity?

    /** The local outgoing row Relay wrote for system MMS [mmsSystemId], if any. */
    @Query("SELECT * FROM messages WHERE mms_system_id = :mmsSystemId LIMIT 1")
    suspend fun findByMmsSystemId(mmsSystemId: Long): MessageEntity?

    @Query("UPDATE messages SET telephony_uri = :uri WHERE id = :id")
    suspend fun setTelephonyUri(id: Long, uri: String?)

    /**
     * Slice 3 — the idempotency lookup: the one row carrying a linked
     * device's send key, if any. The unique index on
     * `client_message_id` makes this at most one row.
     */
    @Query("SELECT * FROM messages WHERE client_message_id = :key LIMIT 1")
    suspend fun findByClientMessageId(key: String): MessageEntity?

    /**
     * Client mode (schema v18) — the message synced from the hub
     * message [hubId], or null. The upsert key for `messages_batch` /
     * `message_new` / `message_updated`.
     */
    @Query("SELECT * FROM messages WHERE hub_message_id = :hubId LIMIT 1")
    suspend fun findByHubMessageId(hubId: Long): MessageEntity?

    /**
     * Client mode C3 — the ids of the unread messages in one
     * conversation. The `mark_read` write-back captures them BEFORE
     * marking read, so an `ok:false` can restore the exact unread set
     * (the hub is authoritative, but a refused mark must not silently
     * clear the badge).
     */
    @Query("SELECT id FROM messages WHERE conversation_id = :conversationId AND read = 0")
    suspend fun findUnreadIds(conversationId: Long): List<Long>

    /**
     * "Mark unread" — the latest incoming, non-hidden message of
     * one conversation, or null when it has none (outgoing-only).
     * The mark flips this row back to unread and recomputes the
     * counter, so the badge survives the cold-start recompute.
     * Same predicate as [ConversationDao.recomputeUnreadCount]:
     * a folded reaction (`hidden = 1`) never counts as unread.
     */
    @Query(
        """
        SELECT id FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 0
          AND hidden = 0
        ORDER BY date DESC, id DESC LIMIT 1
        """,
    )
    suspend fun findLatestIncomingId(conversationId: Long): Long?

    /**
     * Client mode — how many messages a conversation holds locally.
     * Fetch-on-open uses it for the complete-but-empty check: a
     * complete thread with cached messages needs no fetch, a
     * complete-but-empty one fetches once per session.
     */
    @Query("SELECT COUNT(*) FROM messages WHERE conversation_id = :conversationId")
    suspend fun countForConversation(conversationId: Long): Int

    /**
     * Marks every cached message of one conversation read. Used by
     * hub-mode mark-read and, in client mode, by the mirror: a
     * `conversation_updated` with `unread: 0` IS the read signal
     * (the hub user read the thread on the phone) — the counter is
     * set from the hub value by the mirror, and this flips the rows
     * so the thread view agrees.
     */
    /**
     * Disappearing messages (schema v55) — the read flip is
     * also the expiry stamp for incoming rows: an unread
     * incoming message that snapshot a timer keeps
     * `expires_at = NULL` until this moment, then expires at
     * [nowMs] + its snapshot. Outgoing rows (already stamped
     * from their date), hidden sentinels, decrypt-failed
     * placeholders, and rows that already carry an expiry are
     * untouched by the stamp half.
     */
    @Query(
        """
        UPDATE messages
           SET expires_at = CASE
                   WHEN direction = 0
                    AND disappearing_timer_ms IS NOT NULL
                    AND expires_at IS NULL
                    AND hidden = 0
                    AND decrypt_failed = 0
                   THEN :nowMs + disappearing_timer_ms
                   ELSE expires_at
               END,
               read = 1
         WHERE conversation_id = :conversationId AND read = 0
        """,
    )
    suspend fun markConversationRead(conversationId: Long, nowMs: Long)

    /** Compat overload for callers outside the data layer: stamps with the wall clock. */
    suspend fun markConversationRead(conversationId: Long) =
        markConversationRead(conversationId, System.currentTimeMillis())

    /**
     * Disappearing messages — ids of this conversation's unread
     * incoming rows still awaiting their read-stamp (snapshot
     * set, no expiry yet). Captured before a client-mode
     * mark-read so a refused frame can clear exactly the
     * expiries that mark stamped, restoring the unread rows to
     * never-expire-until-read.
     */
    @Query(
        """
        SELECT id FROM messages
         WHERE conversation_id = :conversationId
           AND direction = 0 AND read = 0
           AND disappearing_timer_ms IS NOT NULL
           AND expires_at IS NULL
           AND hidden = 0 AND decrypt_failed = 0
        """,
    )
    suspend fun findIncomingAwaitingExpiryStamp(conversationId: Long): List<Long>

    /** Clears the expiry on [ids] — the mark-read refusal revert, see above. */
    @Query("UPDATE messages SET expires_at = NULL WHERE id IN (:ids)")
    suspend fun clearDisappearingExpiry(ids: List<Long>)

    /**
     * Client mode — deletes every message mirrored from a hub. A
     * safety net for the wipe: conversation deletion already cascades
     * to its messages, but a message whose conversation row is gone
     * (or never existed) would otherwise survive.
     */
    @Query("DELETE FROM messages WHERE hub_message_id IS NOT NULL")
    suspend fun deleteSynced(): Int

    /** One-shot suspend snapshot used by deletion paths that need each row's telephony URI. */
    @Query("SELECT * FROM messages WHERE conversation_id = :conversationId")
    suspend fun findByConversation(conversationId: Long): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(message: MessageEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(messages: List<MessageEntity>): List<Long>

    @Update
    suspend fun update(message: MessageEntity)

    /**
     * v1.8.0 (post-audit fix unread badges) — marque TOUS les messages INCOMING
     * comme lus en masse. Utilisé pour la migration one-shot vers v1.8.0 qui
     * purge l'état legacy v1.7.1 (compteurs inflated + flags `read=0`
     * désynchronisés du système Android). Aligne le cache Room sur la réalité
     * usuelle de l'utilisateur (les messages anciens sont déjà lus, dans
     * Relay ou ailleurs).
     *
     * Direction INCOMING = `0`. Idempotent — re-exécuter ne change rien.
     * Aussi exposé via Settings → Avancé "Tout marquer comme lu" pour permettre
     * à l'utilisateur de re-aligner à tout moment si Room se désynchronise
     * à nouveau (lecture dans une autre app SMS).
     */
    /*
     * v1.27.2 (relecture Gemini du 2026-08-05) — le Coffre est désormais EXCLU.
     *
     * La requête écrivait sur toute la base. « Tout marquer comme lu », depuis les Réglages ou
     * depuis la migration de démarrage, marquait donc lus les messages du Coffre **alors qu'il est
     * verrouillé** : une écriture dans une zone censée être inaccessible, et la perte de l'état
     * « non lu » que l'utilisateur retrouverait en l'ouvrant.
     *
     * Sous-requête plutôt que `JOIN` : SQLite n'accepte pas de jointure dans un `UPDATE`. L'index
     * sur `in_vault` (cf. [ConversationEntity]) la rend négligeable.
     */
    @Query(
        """
        UPDATE messages
           SET expires_at = CASE
                   WHEN disappearing_timer_ms IS NOT NULL
                    AND expires_at IS NULL
                    AND hidden = 0
                    AND decrypt_failed = 0
                   THEN :nowMs + disappearing_timer_ms
                   ELSE expires_at
               END,
               read = 1
        WHERE direction = 0 AND read = 0
          AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun markAllIncomingAsRead(nowMs: Long): Int

    /** Compat overload for callers outside the data layer: stamps with the wall clock. */
    suspend fun markAllIncomingAsRead(): Int =
        markAllIncomingAsRead(System.currentTimeMillis())

    /**
     * Round 68 — marks every still-unread undecryptable row read,
     * so it stops badging: a decrypt failure is content the user
     * cannot read, and placeholders pile up as badge counts
     * otherwise (the round-63 purge could not clear them — its
     * predicate was too narrow, see [com.relay.sms.system.startup
     * .StartupMigrations]).
     *
     * Deliberately broader than the round-63 purge predicate: NO
     * body / ciphertext / type / date filter. The purge missed
     * rows whose insert had conflicted on `telephony_uri` (the
     * kept row is the mirrored fragment SMS, body `RLY1:…`, not
     * `''`), media decrypt failures (NULL ciphertext), and any
     * placeholder written after the purge ran in the same cold
     * start as the round-62 repair. A real message never carries
     * `decrypt_failed = 1`, so no real message can match — and
     * unlike the purge this only marks rows read, it deletes
     * nothing. Vault conversations are excluded, like
     * [markAllIncomingAsRead]: their unread state is theirs to
     * keep until the Vault opens. Returns the rows touched, so
     * the caller recomputes counts only when something changed.
     *
     * Disappearing messages: deliberately NO expiry stamp here
     * — a decrypt-failed row was never readable, so this badge
     * cleanup is not a read. If it later decrypts, the update
     * stamp trigger starts its timer then.
     */
    @Query(
        """
        UPDATE messages SET read = 1
        WHERE decrypt_failed = 1 AND read = 0 AND direction = 0
          AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun markDecryptFailedAsRead(): Int

    /**
     * Round 68 — read receipts (Relay-to-Relay, 1:1): stamps
     * `read_at` on this conversation's outgoing messages that
     * the peer has read — every row dated at or before the
     * receipt's "read up to" timestamp. Only the FIRST read is
     * kept (`read_at IS NULL`): a later receipt covers newer
     * messages but never rewrites when an older one was first
     * seen, so the bubble shows the time the peer first read
     * it. Returns the rows stamped. Incoming rows are never
     * touched (their `read` flag is ours, not the peer's).
     * Round 69 — the same query serves group receipts: the
     * receiver resolves the group conversation and stamps its
     * own outgoing rows there, so the bubble shows "Read …"
     * once at least one member has read (the first member's
     * read time is the one kept); the per-member half lives in
     * the group read store, not in this column.
     * Round 70 — the stamp is encrypted-only (`encrypted = 1`):
     * without it the watermark stamped EVERY outgoing message
     * dated at or before the receipt, so plain green SMS showed
     * "Read …" too. The live-read path is gated separately (see
     * [com.relay.sms.e2e.ReadReceiptPolicy]); this is the durable
     * leave-receipt half. No-op for all-plain threads.
     *
     * A read receipt is terminal proof of delivery, stronger
     * than the MMS sent-callback: the same update promotes
     * PENDING/SENT/FAILED to DELIVERED (2) and clears the
     * error. Without it a lost sent-callback left the row
     * PENDING forever and the bubble kept its Sending loader
     * over a "Read ..." timestamp (Kristin 2026-12-23,
     * partner had received and read the image). RECEIVED /
     * SCHEDULED rows are untouched.
     */
    @Query(
        """
        UPDATE messages
           SET read_at = :readAtMs,
               status = CASE WHEN status IN (0, 1, 3) THEN 2 ELSE status END,
               error_code = CASE WHEN status IN (0, 1, 3) THEN NULL ELSE error_code END
         WHERE conversation_id = :conversationId AND direction = 1
           AND date <= :readUpToMs AND read_at IS NULL AND encrypted = 1
        """,
    )
    suspend fun markOutgoingReadUpTo(conversationId: Long, readUpToMs: Long, readAtMs: Long): Int

    /**
     * Round 70 — boot status check: the newest INCOMING message
     * of [conversationId] that has actually been marked read
     * (`read = 1`) — the honest "read up to" watermark for the
     * fresh receipt the boot responder sends (see
     * [com.relay.sms.e2e.BootStatusResponder]). `0` when nothing
     * in the thread has been read yet, so the responder sends no
     * receipt at all instead of claiming unread messages were
     * read. Incoming only (`direction = 0`): our outgoing rows
     * are the peer's reading, not ours.
     */
    @Query(
        """
        SELECT COALESCE(MAX(date), 0) FROM messages
        WHERE conversation_id = :conversationId AND direction = 0 AND read = 1
        """,
    )
    suspend fun newestReadIncomingDate(conversationId: Long): Long

    /**
     * Newest readable incoming row at or before [upToMs] — the
     * exact message a read receipt names (its `e2e_message_id`
     * rides the v2 receipt; the date alone is a carrier-second
     * timestamp that cannot match the sender's exact-millis
     * outgoing row). Decrypt-failed rows never count: a receipt
     * must not claim them read.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId AND direction = 0
          AND decrypt_failed = 0 AND date <= :upToMs
        ORDER BY date DESC, id DESC LIMIT 1
        """,
    )
    suspend fun newestReadableIncomingUpTo(
        conversationId: Long,
        upToMs: Long,
    ): MessageEntity?

    /**
     * Round 70 — the encryption-state flap guard: the newest
     * INCOMING message of [conversationId] that arrived
     * encrypted (`encrypted = 1`) — the date the peer last
     * demonstrably sent on a live session. The peer-left
     * fallback ([com.relay.sms.e2e.E2eReceiveManager
     * .onPlainSmsReceived]) vetoes a DEACTIVATED when this is
     * inside the grace window: a successful decrypt of an
     * EXISTING session never refreshed the peer row's
     * `updatedAt`, so the grace guard's clock went stale while
     * the session stayed live, and the next plain SMS (a race /
     * out-of-order delivery) fired the fallback. `0` when the
     * peer never sent encrypted here, so the veto never fires.
     * Hidden rows (reaction sentinels) are not messages and do
     * not count. A decrypt-failed placeholder DOES count: the
     * peer sent encrypted, even if we could not read it.
     */
    @Query(
        """
        SELECT COALESCE(MAX(date), 0) FROM messages
        WHERE conversation_id = :conversationId AND direction = 0 AND encrypted = 1 AND hidden = 0
        """,
    )
    suspend fun newestEncryptedIncomingDate(conversationId: Long): Long

    @Query("UPDATE messages SET read = :read WHERE id = :id")
    suspend fun setRead(id: Long, read: Boolean)

    @Query("UPDATE messages SET starred = :starred WHERE id = :id")
    suspend fun setStarred(id: Long, starred: Boolean)

    // v1.16.0 — Paramètre `status` typé MessageStatus (était Int). Le TypeConverter
    // [com.relay.sms.data.local.db.MessageEnumConverters] convertit en Int pour
    // le binding SQL. Type safety au call-site, schéma DB inchangé.
    /**
     * v1.26.1 (audit M6) — détecte un doublon lors d'une RESTAURATION, pour les lignes qui n'ont
     * pas de `telephony_uri`.
     *
     * La déduplication de la restauration repose sur l'index `UNIQUE(telephony_uri)` combiné à
     * `OnConflictStrategy.IGNORE`. Or la colonne est NULLABLE, et SQLite considère deux NULL
     * comme distincts : l'index ne dédoublonne donc RIEN pour les lignes sans URI — tous les MMS
     * sortants, et les SMS dont l'écriture dans la base système avait échoué. Restaurer deux fois
     * la même sauvegarde les dupliquait sans limite, alors que la chaîne affichée à l'utilisateur
     * affirme « les messages existants sont conservés (pas de doublons) ».
     *
     * Clé de repli : même conversation, même horodatage, même sens, même corps.
     *
     * # v1.28.3 (F25) — quatre criteres ne suffisaient pas, et l'erreur etait SILENCIEUSE
     *
     * La sauvegarde ne transporte ni la table `attachments` ni les fichiers : un MMS restaure est
     * une ligne au corps souvent VIDE. La cle se reduisait alors a « meme conversation, meme
     * milliseconde, meme sens » — et deux photos distinctes envoyees dans la meme seconde y
     * repondaient de la meme facon. La seconde etait comptee « ignoree » et PERDUE, sans trace,
     * alors que l'utilisateur venait de restaurer pour la retrouver.
     *
     * Trois criteres de plus, tous deja presents dans la sauvegarde et tous NULL-safe la ou il le
     * faut (`IS` et non `=`, sans quoi une colonne nulle ne s'egale jamais elle-meme) :
     *
     *  - **`type`** — un SMS et un MMS ne se confondent plus ;
     *  - **`date_sent`** — pose par le reseau, il separe deux envois que `date` rapproche ;
     *  - **`sub_id`** — deux SIM, deux lignes distinctes.
     *
     * Le resserrement ne peut RIEN dupliquer de ce qui etait dedoublonne : restaurer deux fois la
     * meme sauvegarde produit des lignes identiques sur les sept criteres, qui se rencontrent
     * donc toujours. Il ne fait qu'ecarter des rapprochements que rien ne prouvait — et entre
     * perdre un message en silence et en montrer un en double, seul le second se voit et se
     * corrige.
     */
    @Query(
        """
        SELECT id FROM messages
        WHERE conversation_id = :conversationId AND date = :date
          AND direction = :direction AND body = :body
          AND type = :type
          AND date_sent IS :dateSent
          AND sub_id IS :subId
        LIMIT 1
        """,
    )
    suspend fun findRestoreDuplicate(
        conversationId: Long,
        date: Long,
        direction: com.relay.sms.domain.model.MessageDirection,
        body: String,
        type: com.relay.sms.domain.model.MessageType,
        dateSent: Long?,
        subId: Int?,
    ): Long?

    @Query("UPDATE messages SET status = :status, error_code = :errorCode WHERE id = :id")
    suspend fun updateStatus(id: Long, status: com.relay.sms.domain.model.MessageStatus, errorCode: Int? = null)

    /**
     * v1.26.1 (audit M8) — promotion de statut qui NE PEUT PAS écraser un échec.
     *
     * Un SMS long part en plusieurs parties, et `SmsSenderImpl` construit un `PendingIntent` par
     * partie. Chaque accusé écrivait le statut sans agrégation : sur un message de trois
     * segments, un échec de la partie 0 posait `FAILED`, puis les accusés positifs des parties 1
     * et 2 le repassaient à `SENT`. Le destinataire recevait un message TRONQUÉ, l'expéditeur le
     * croyait envoyé — et comme la bulle n'était pas en échec, la relance n'était même pas
     * proposée.
     *
     * Les accusés n'arrivent pas dans l'ordre : plutôt que de parier sur l'index de la dernière
     * partie, la promotion est MONOTONE — un statut ne peut que progresser. L'échelle du chemin
     * sortant est `PENDING(0) < SENT(1) < DELIVERED(2) < FAILED(3)`, si bien que la règle donne
     * gratuitement les trois garanties voulues :
     *  - un échec de partie ne peut plus être écrasé par l'accusé positif d'une autre partie ;
     *  - un accusé de réception ne peut plus être rétrogradé en « envoyé » par un accusé
     *    d'envoi arrivé après lui ;
     *  - un échec tardif marque toujours le message, même déjà passé « envoyé ».
     *
     * [statusRaw] double [status] parce que SQLite compare la colonne à un entier ; les deux
     * doivent décrire le MÊME statut.
     *
     * # v1.28.3 (F23) — la monotonie ne suffisait pas après une RELANCE
     *
     * La règle ci-dessus protège les parties d'un même envoi les unes des autres. Elle ne
     * protégeait rien entre deux TENTATIVES, parce que la relance rétrograde délibérément la
     * ligne en `PENDING` ([com.relay.sms.domain.repository.OutgoingMessageMirror
     * .resetOutgoingForRetry]) : l'accusé tardif de la tentative précédente retrouvait alors une
     * ligne au bas de l'échelle et s'y appliquait comme s'il était le sien. Un `FAILED` en
     * retard d'une minute écrivait `3`, sommet de l'échelle, que le succès réel de la nouvelle
     * tentative ne pouvait **plus jamais** promouvoir : bulle rouge définitive sur un message
     * bel et bien reçu.
     *
     * [attempt] identifie la tentative dont provient l'accusé. `NULL` signifie « quelle que soit
     * la tentative en cours » et reste le bon choix pour ce qui n'est pas un accusé : l'échec
     * synchrone écrit juste après la remise, la sentinelle du chien de garde, le suivi MMS.
     *
     * # Confirmed sends are never downgraded (group "Not sent" report)
     *
     * The raw ladder made FAILED(3) the top, so a late or duplicate failure
     * report overwrote a confirmed SENT — and no later SENT could ever
     * promote it back: a permanent "Not sent" on a message the group had
     * received. The transitions are now explicit instead of a raw compare:
     *  - FAILED applies from PENDING, and from SENT only for SMS (`type = 0`),
     *    where SENT means "one part reported OK" and another part can still
     *    genuinely fail (the M8 case above). An MMS is one dispatch: once
     *    SENT, a failure report for it is contradictory and loses. DELIVERED
     *    never goes back to FAILED.
     *  - SENT applies from PENDING, and from FAILED only for MMS
     *    (`type = 1`): the carrier-acceptance report of the same dispatch
     *    arriving after a watchdog/ambiguous failure is the stronger
     *    evidence and reconciles the row. For SMS, SENT after FAILED stays
     *    blocked (M8: another part's success must not mask a failed part).
     *  - DELIVERED applies from PENDING or SENT, never from FAILED.
     */
    @Query(
        """
        UPDATE messages
           SET status = :status, error_code = :errorCode
         WHERE id = :id
           AND (
               (:statusRaw = 3 AND (status = 0 OR (status = 1 AND type = 0)))
               OR (:statusRaw = 1 AND (status = 0 OR (status = 3 AND type = 1)))
               OR (:statusRaw = 2 AND status IN (0, 1))
               OR (:statusRaw NOT IN (1, 2, 3) AND status < :statusRaw)
           )
           AND (:attempt IS NULL OR send_attempt = :attempt)
        """,
    )
    suspend fun promoteStatusMonotonic(
        id: Long,
        status: com.relay.sms.domain.model.MessageStatus,
        statusRaw: Int,
        errorCode: Int? = null,
        attempt: Int? = null,
    ): Int

    /**
     * Direct bolt (schema v59) — stamp actual direct delivery
     * once, on the peer's ack. Idempotent; fallback paths
     * never call this, so no bolt on SMS/MMS delivery.
     */
    @Query("UPDATE messages SET via_direct = 1 WHERE id = :id")
    suspend fun markViaDirect(id: Long)

    /**
     * Direct text ack: stamp the bolt AND promote to
     * DELIVERED in ONE update, so no flow emission can show
     * Delivered without the bolt (or the bolt before
     * Delivered). Monotonic: a row already read keeps its
     * status; only the stamp lands.
     */
    @Query(
        """
        UPDATE messages SET via_direct = 1,
            status = CASE WHEN status IN (0, 1)
                THEN :deliveredRaw ELSE status END
        WHERE id = :id
        """,
    )
    suspend fun markViaDirectDelivered(
        id: Long,
        deliveredRaw: Int,
    )

    /**
     * v1.28.3 (F23) — ouvre une NOUVELLE tentative d'envoi : statut ramené à `PENDING`, erreur
     * effacée, compteur incrémenté.
     *
     * Les trois écritures dans le même UPDATE, et c'est la raison d'être de cette requête : si
     * l'incrément était séparé de la rétrogradation, il existerait un instant où la ligne est
     * `PENDING` sous l'ancien numéro de tentative — exactement la fenêtre dans laquelle un
     * accusé tardif s'appliquerait à tort.
     */
    @Query(
        "UPDATE messages SET status = 0, error_code = NULL, send_attempt = send_attempt + 1 WHERE id = :id",
    )
    suspend fun openNextSendAttempt(id: Long)

    /** v1.28.3 (F23) — numéro de la tentative en cours, ou `null` si la ligne n'existe plus. */
    @Query("SELECT send_attempt FROM messages WHERE id = :id")
    suspend fun sendAttemptOf(id: Long): Int?

    /**
     * v1.15.2 — Remapping post-restore du `reply_to_message_id`. Utilisé par
     * [com.relay.sms.data.backup.BackupService.importPayload] passe 2 pour réécrire les
     * citations contextuelles : l'id Room du message cité change entre source et cible, donc
     * la 1ʳᵉ passe d'insert pose `reply_to_message_id = NULL` et celle-ci remet la cible
     * via le mapping <oldId → newId> construit pendant la passe 1.
     */
    @Query("UPDATE messages SET reply_to_message_id = :replyTargetId WHERE id = :id")
    suspend fun setReplyTarget(id: Long, replyTargetId: Long)

    /**
     * v1.2.6 audit F2 : stocke l'`_id` `content://mms` que `MmsSystemWriteback.insertOutbox`
     * a renvoyé pour ce message Room. Permet à la prochaine tentative (retry après échec) de
     * détecter et supprimer la row OUTBOX/FAILED précédente avant d'en insérer une nouvelle.
     */
    @Query("UPDATE messages SET mms_system_id = :mmsSystemId WHERE id = :id")
    suspend fun setMmsSystemId(id: Long, mmsSystemId: Long?)

    /**
     * v1.22.x — déplace tous les messages d'une conversation source vers une conversation cible
     * (fusion des doublons du même numéro, cf. [com.relay.sms.data.repository.ConversationMirror
     * .dedupeSameNumberConversations]). **Doit être appelé AVANT** la suppression de la conversation
     * source : la FK `messages.conversation_id` est `onDelete = CASCADE`, donc supprimer la
     * conversation d'abord effacerait ses messages. Aucun conflit d'unicité — l'index unique porte
     * sur `telephony_uri` seul, pas sur `conversation_id`.
     */
    @Query("UPDATE messages SET conversation_id = :toConversationId WHERE conversation_id = :fromConversationId")
    suspend fun reparentMessages(fromConversationId: Long, toConversationId: Long)

    /** Inverse de [setMmsSystemId] — utilisé par le retry pour récupérer la row à purger. */
    @Query("SELECT mms_system_id FROM messages WHERE id = :id")
    suspend fun findMmsSystemId(id: Long): Long?

    /**
     * v1.28.3 (F18) — **journal de propriété** : tous les identifiants de lignes
     * `content://mms` que Relay a écrites lui-même.
     *
     * Sert au chien de garde de l'OUTBOX système
     * ([com.relay.sms.data.mms.MmsSystemWriteback.purgeStaleOutbox]), qui supprimait
     * jusqu'ici **toute** ligne du fournisseur en `msg_box = OUTBOX` plus vieille que quinze
     * minutes, sans se demander qui l'avait créée. Une application tierce ayant laissé un MMS
     * en échec — une application constructeur cohabitante, ou celle utilisée avant Relay —
     * voyait sa ligne détruite par un chien de garde qui n'avait rien à y faire.
     *
     * La colonne existait déjà et servait déjà de preuve de propriété ailleurs :
     * `MmsSentReceiver` s'en sert précisément pour refuser d'agir sur une ligne qui n'est pas
     * la sienne. La purge était le seul chemin destructeur du dépôt à ne pas faire ce contrôle,
     * alors qu'elle est de loin le plus large.
     *
     * Conséquence assumée : une ligne dont Relay a perdu la trace en Room — message
     * supprimé localement, base réinitialisée — n'est plus purgée. C'est le bon sens de
     * l'échec : mieux vaut laisser une ligne orpheline qu'en détruire une qui ne nous
     * appartient pas.
     */
    @Query("SELECT mms_system_id FROM messages WHERE mms_system_id IS NOT NULL")
    suspend fun ownedMmsSystemIds(): List<Long>

    /**
     * v1.3.0 — set / clear la réaction emoji posée par l'utilisateur sur un message. `null`
     * = retire la réaction. Aucun écho côté SMS/MMS (réactions non standardisées en SMS).
     */
    @Query("UPDATE messages SET reaction_emoji = :emoji WHERE id = :id")
    suspend fun setReaction(id: Long, emoji: String?)

    /**
     * Round 54 — set / clear the reaction WITH its author. The
     * emoji-only [setReaction] above stays for the callers that must
     * not touch authorship: the v3 multi-emoji normalize (a stored
     * badge keeps its reactor) and the backup restore (a restored
     * badge has an unknown owner). Every path that KNOWS the reactor
     * uses this one instead:
     *   - the tapback fold ([com.relay.sms.data.repository
     *     .ConversationMirror.applyIncomingReaction]): the reaction
     *     SMS's sender, or self for an own tapback;
     *   - a user-initiated set ([com.relay.sms.data.repository
     *     .ConversationRepositoryImpl.setReaction]): self, always —
     *     including a `set_reaction` frame from a linked device (the
     *     desktop user IS the phone user).
     * Clearing (`emoji = null`) clears the author too — a badge with
     * no emoji has no reactor.
     */
    @Query(
        "UPDATE messages SET reaction_emoji = :emoji, " +
            "reaction_by_address = :byAddress, reaction_is_own = :isOwn WHERE id = :id",
    )
    suspend fun setReactionWithAuthor(id: Long, emoji: String?, byAddress: String?, isOwn: Boolean)

    /**
     * E2E (schema v22) — marks a row encrypted on the wire. The send/receive paths
     * usually insert the row with the flag already set; this is for rows whose crypto
     * outcome is known only after the insert (optimistic send, late decrypt).
     */
    @Query("UPDATE messages SET encrypted = 1 WHERE id = :id")
    suspend fun markEncrypted(id: Long)

    /**
     * E2E (schema v22) — marks a row as an undecryptable placeholder and keeps the raw
     * base64 ciphertext for a later retry, once a re-probe re-establishes the session.
     */
    @Query(
        "UPDATE messages SET encrypted = 1, decrypt_failed = 1, ciphertext = :ciphertext " +
            "WHERE id = :id",
    )
    suspend fun markDecryptFailed(id: Long, ciphertext: String)

    /**
     * E2E (schema v22) — a kept ciphertext decrypted on retry: the placeholder clears
     * (the body is rewritten by the caller via [update]) and the ciphertext is dropped
     * — it must not linger once it has served. `encrypted` stays 1: the message was
     * encrypted on the wire.
     */
    @Query("UPDATE messages SET decrypt_failed = 0, ciphertext = NULL WHERE id = :id")
    suspend fun markDecrypted(id: Long)

    /**
     * E2E media (schema v23, round 48) — marks an encrypted-media
     * row as undecryptable (bad GCM tag, SHA/size mismatch, or the
     * key never arrived within 24 h). No ciphertext argument: the
     * media ciphertext lives in the attachment file, not the
     * `ciphertext` column — and unlike the text path there is no
     * retry (a media key that never arrived will not arrive on a
     * re-probe; the row stays failed). The thread already renders
     * any `decrypt_failed` row as "This message couldn't be
     * decrypted.", so no UI branch is needed for this state. The
     * text retry path ([com.relay.sms.e2e.E2eHandshakeHandler.retryDecryptFailed])
     * skips media rows safely: it reads the (null) `ciphertext`
     * column and `decryptKept` returns null on a null ciphertext.
     */
    @Query("UPDATE messages SET encrypted = 1, decrypt_failed = 1 WHERE id = :id")
    suspend fun markMediaDecryptFailed(id: Long)

    /**
     * E2E (schema v22) — keeps the raw base64 ciphertext on an OUTGOING
     * encrypted row, so a retry re-sends the EXACT bytes of the first
     * attempt (same fragment set, same message id — the receiver dedupes
     * by sender + id + index). Re-encrypting on retry would produce
     * different bytes under the same id and mix two ciphertexts into one
     * set at the receiver. Only the send path writes this; the column is
     * never synced and never backed up.
     */
    @Query("UPDATE messages SET ciphertext = :ciphertext WHERE id = :id")
    suspend fun setCiphertext(id: Long, ciphertext: String)

    /**
     * E2E (schema v22) — every undecryptable placeholder from one peer, oldest first:
     * the retry input after a re-probe re-establishes the session (§4.4). The full
     * rows come back because the retry needs the id and the ciphertext.
     */
    @Query(
        "SELECT * FROM messages WHERE address = :address AND decrypt_failed = 1 ORDER BY date ASC",
    )
    suspend fun findDecryptFailed(address: String): List<MessageEntity>

    /**
     * Round 63 — every undecryptable TEXT placeholder dated before [before]:
     * the one-shot purge input ([com.relay.sms.system.startup
     * .StartupMigrations] deletes the placeholders the round-62
     * repair wrote on fresh installs). The signature is exact:
     * `decrypt_failed = 1` with a KEPT ciphertext (non-null), an
     * empty body, incoming, SMS. Media failures carry a NULL
     * ciphertext and are excluded; a real message never carries
     * `decrypt_failed = 1`, so no real message can match.
     */
    @Query(
        "SELECT * FROM messages WHERE decrypt_failed = 1 AND ciphertext IS NOT NULL " +
            "AND body = '' AND direction = 0 AND type = 0 AND date < :before ORDER BY date ASC",
    )
    suspend fun findDecryptFailedTextPlaceholders(before: Long): List<MessageEntity>

    /**
     * 2026-12-07 — blank incoming SMS rows for the one-shot purge:
     * no content, no attachments, not hidden sentinels, not
     * encrypted/decrypt-failed placeholders, not starred.
     */
    @Query(
        "SELECT * FROM messages WHERE TRIM(body) = '' AND direction = 0 AND type = 0 " +
            "AND hidden = 0 AND encrypted = 0 AND decrypt_failed = 0 " +
            "AND attachments_count = 0 AND starred = 0 ORDER BY date ASC",
    )
    suspend fun findBlankIncomingSmsRows(): List<MessageEntity>

    /**
     * E2E (round 47) — the date of the earliest OUTGOING encrypted message in
     * [conversationId] dated at or after [since] (the peer's establishment time,
     * approximated by the peer row's `updated_at`), or null when no encrypted
     * message went out on this session yet. The peer-left fallback's grace guard
     * ([com.relay.sms.e2e.E2eReceiveManager]) measures from it: the peer can
     * only have flipped to encrypted sending after our first encrypted (pre-key)
     * message reached them, so a plain message within the grace window of that
     * send may predate their flip. Outgoing rows carry the phone-clock send time
     * in `date`, the same clock domain as `updated_at`.
     */
    @Query(
        """
        SELECT MIN(date) FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 1
          AND encrypted = 1
          AND date >= :since
        """,
    )
    suspend fun firstOutgoingEncryptedSince(conversationId: Long, since: Long): Long?

    /**
     * E2E (round 48) — the number of CONSECUTIVE plain incoming SMS in
     * [conversationId] since the last encrypted incoming message on this
     * session, or since [since] (the peer's establishment time, approximated
     * by the peer row's `updated_at`) when the peer never sent encrypted on
     * this session. The peer-left fallback's grace guard
     * ([com.relay.sms.e2e.E2eReceiveManager]) uses it for the
     * consecutive-plain override: 3 plain in a row within the grace window
     * means the peer switched apps, not a race.
     *
     * Consecutive is derived from the message table — no new column:
     * plain incoming SMS (direction 0, type 0, encrypted 0) whose row id
     * is past the newest encrypted incoming row's id. Ids (insertion
     * order) anchor the streak, not dates — two messages can share a
     * millisecond, and insertion order is the true arrival order. The
     * `date >= :since` floor keeps pre-establishment plain history out
     * of the count: before the flip, plain was expected, so without it
     * a peer who never sent encrypted would fire on their first plain
     * message. Hidden rows (reaction sentinels) don't count — they
     * aren't messages. An undecryptable placeholder (encrypted 1)
     * resets the streak: the peer sent encrypted, even if we couldn't
     * read it.
     *
     * Carrier message-blocking notices don't count either
     * (2026-12-11): they are the carrier talking, not the peer,
     * and a burst of them must never read as a plain streak. New
     * notices never reach the mirror (the receiver and the bulk
     * import both filter them), but rows mirrored before that
     * filter existed still sit in the table — the LIKE pair below
     * mirrors the two shapes of
     * [com.relay.sms.domain.carrier.CarrierBlockNotice] (the
     * `Free Msg` prefix, or the full canonical phrase pair) so
     * those legacy rows stay out of the streak too.
     */
    @Query(
        """
        SELECT COUNT(*) FROM messages m
        WHERE m.conversation_id = :conversationId
          AND m.direction = 0
          AND m.type = 0
          AND m.encrypted = 0
          AND m.hidden = 0
          AND NOT (
            lower(m.body) LIKE '%message blocking is active%'
            AND (
              lower(m.body) LIKE 'free msg%'
              OR lower(m.body) LIKE '%unable to send message%'
            )
          )
          AND m.date >= :since
          AND m.id > COALESCE(
            (SELECT MAX(id) FROM messages
             WHERE conversation_id = :conversationId
               AND direction = 0
               AND encrypted = 1
               AND date >= :since),
            0
          )
        """,
    )
    suspend fun countPlainIncomingSinceLastEncrypted(conversationId: Long, since: Long): Int

    /**
     * E2E — the conversations whose LATEST visible message is an
     * undecryptable placeholder. The list preview is derived from that
     * message, and a placeholder's stored body is empty — so the row
     * renders "This message couldn't be decrypted." instead of a blank
     * preview (or the attachment fallback).
     *
     * "Latest" mirrors the mirror's own definition: the newest
     * non-hidden message by (`date`, `id`) — hidden rows (reaction
     * sentinels) never touch the conversation, so they can never be
     * the preview's message. A failed row with readable body text
     * (for example a media caption, or a row whose body was restored
     * while its flag lagged) is not a blank placeholder: its words
     * are the preview, so it must not be flagged here. The outer
     * filter runs on the rare
     * `decrypt_failed = 1` rows, so the correlated subquery only
     * executes for those; the `(conversation_id, date)` index covers
     * the ordering. Ordered by conversation id so a
     * `distinctUntilChanged` downstream is stable.
     */
    @Query(
        """
        SELECT m.conversation_id FROM messages m
        WHERE m.hidden = 0
          AND m.decrypt_failed = 1
          AND TRIM(m.body) = ''
          AND m.id = (
            SELECT m2.id FROM messages m2
            WHERE m2.conversation_id = m.conversation_id
              AND m2.hidden = 0
            ORDER BY m2.date DESC, m2.id DESC
            LIMIT 1
          )
        ORDER BY m.conversation_id ASC
        """,
    )
    fun observeDecryptFailedLatestConversationIds(): Flow<List<Long>>

    /**
     * v3 reaction reparse — every message carrying a stored reaction, for
     * normalizing legacy multi-emoji values ("👍😂😅") down to a single
     * emoji. Only reacted messages are read (a small set); the full rows
     * come back because the reparse needs the id and the reaction only.
     */
    @Query("SELECT * FROM messages WHERE reaction_emoji IS NOT NULL")
    suspend fun findMessagesWithReactions(): List<MessageEntity>

    /**
     * v1.4.1 — finds the most recent OUTGOING message in [conversationId] whose body
     * starts with [bodyPrefix] (used by the incoming Tapback parser to match a remote
     * "Reacted ❤️ to «hello…»" SMS back to the original outgoing message it was reacting
     * to). The lookup is scoped to outgoing messages because a reaction-back can only
     * target something WE sent.
     *
     * The `bodyPrefix` is fed as the LHS of a SQL `LIKE :bodyPrefix || '%'` so the
     * caller must escape any `%` / `_` / `\` it contains beforehand.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 1
          AND body LIKE :bodyPrefix || '%' ESCAPE '\'
        ORDER BY date DESC
        LIMIT 1
        """
    )
    suspend fun findMostRecentOutgoingByBodyPrefix(
        conversationId: Long,
        bodyPrefix: String,
    ): MessageEntity?

    /**
     * v1.4.1 — finds the most recent OUTGOING message in [conversationId] regardless of
     * its body. Used when the incoming Tapback has no `to «…»` segment (the reacting
     * party reacted to a message with no text body, e.g. voice MMS or image-only).
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 1
        ORDER BY date DESC
        LIMIT 1
        """
    )
    suspend fun findMostRecentOutgoing(conversationId: Long): MessageEntity?

    /**
     * Reactions can target ANY message in the thread — not only one we sent.
     * In a group thread the other participants react to each other's texts,
     * and on iPhone you can even react to your own. These three queries are
     * the direction-agnostic twins of the outgoing-only ones above, used by
     * [com.relay.sms.data.repository.ConversationMirror
     * .applyIncomingReaction] for Tapback kinds. The emoji-only path keeps
     * its outgoing-only queries: a bare "❤️" is ambiguous with a real message
     * and must never be folded onto a message the sender received.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND body LIKE :bodyPrefix || '%' ESCAPE '\'
        ORDER BY date DESC
        LIMIT 1
        """
    )
    suspend fun findMostRecentByBodyPrefix(
        conversationId: Long,
        bodyPrefix: String,
    ): MessageEntity?

    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
        ORDER BY date DESC
        LIMIT 1
        """
    )
    suspend fun findMostRecent(conversationId: Long): MessageEntity?

    /**
     * Feedback round 7 — candidates for the retroactive reaction reparse
     * ([com.relay.sms.data.repository.ConversationMirror
     * .reparseStoredReactions]).
     *
     * The `LIKE` pre-filter is deliberately a SUPERSET of what
     * [com.relay.sms.domain.reaction.IncomingReactionDecoder.decode] can
     * match: every wire prefix it knows (`Reacted …`, the six iOS tapback
     * verbs, `Removed …`, the French `Réagi …` / `J'ai réagi …` forms, the
     * named `<Nom> a réagi par …` form, and the `»` that closes an
     * emoji+quote body). False positives are harmless — `decode()` re-validates
     * each candidate strictly in Kotlin. False negatives would lose a reaction
     * forever, so when in doubt a shape is included.
     *
     * Round 50 — three more arms, mirroring the widened
     * `IncomingReactionDecoder.looksLikeReactionText` (keep the two in
     * sync): any straight double-quote (the `👍 to "…"` emoji+quote
     * form, which has no word prefix and no guillemet — the shape the
     * old gate missed), any opening guillemet `«` (a truncated
     * emoji+quote body whose closing `»` never arrived), and a leading
     * U+200A hair space (8202 — Google Messages framing, still present
     * in rows imported from the provider, which the live receiver
     * never stripped).
     *
     * Round 52 — two more arms, mirroring the gate again: either curly
     * quote `“` / `”` (the `👍 to “…”` emoji+quote form, whose closing
     * quote may never have arrived when the preview was truncated).
     *
     * Deliberately NOT paged: the leading-wildcard arms (`% a réagi par %`,
     * `%»%`) would force a full-table scan per page. One scan returning the
     * (rare) candidates is cheaper than N scans, and the list stays small —
     * reaction texts are a tiny fraction of any history.
     *
     * Both directions: an incoming row is someone reacting to us; an outgoing
     * row is OUR OWN reaction, sent from this phone — the sending app mirrors
     * it with an empty body, but the full text sits in the system sent box,
     * and a second install imports it as a text row. The fold treats the two
     * cases differently (see [ConversationMirror.applyIncomingReaction]).
     * Sentinels (`hidden = 1`) are excluded — their empty body could never
     * decode anyway.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE hidden = 0
          AND (
            body LIKE 'Reacted %' OR
            body LIKE 'Loved %' OR
            body LIKE 'Liked %' OR
            body LIKE 'Disliked %' OR
            body LIKE 'Laughed at %' OR
            body LIKE 'Emphasized %' OR
            body LIKE 'Questioned %' OR
            body LIKE 'Removed %' OR
            body LIKE 'Réagi %' OR
            body LIKE 'J''ai réagi %' OR
            body LIKE 'J’ai réagi %' OR
            body LIKE '% a réagi par %' OR
            body LIKE '%»%' OR
            body LIKE '%«%' OR
            body LIKE '%“%' OR
            body LIKE '%”%' OR
            body LIKE '%"%' OR
            substr(body, 1, 1) = char(8202)
          )
        ORDER BY id ASC
        """
    )
    suspend fun findReactionCandidates(): List<MessageEntity>

    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
        ORDER BY date DESC
        LIMIT :limit
        """
    )
    suspend fun findRecentForConversation(
        conversationId: Long,
        limit: Int,
    ): List<MessageEntity>

    /**
     * Round 35 — the sticky-category backfill's window: the [limit] most
     * recent INCOMING messages of [conversationId] that arrived after the
     * latest OUTGOING message in the thread (newest first). Direction
     * INCOMING = `0`, OUTGOING = `1` (cf. [com.relay.sms.domain.model
     * .MessageDirection]). A thread the user replied to last yields an
     * empty list — nothing to file. Reaction sentinels (`hidden = 1`)
     * stay in: their empty body classifies Personal and can never file
     * a thread as Promotional.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 0
          AND date > (
              SELECT COALESCE(MAX(date), 0) FROM messages
              WHERE conversation_id = :conversationId AND direction = 1
          )
        ORDER BY date DESC
        LIMIT :limit
        """
    )
    suspend fun findRecentIncomingSinceLastOutgoing(
        conversationId: Long,
        limit: Int,
    ): List<MessageEntity>

    /**
     * v1.6.2 (Tapback fold bugfix) — returns the [limit] most recent OUTGOING messages of
     * [conversationId]. Used as a fallback by [com.relay.sms.data.repository
     * .ConversationMirror.applyIncomingReaction] when the SQL `LIKE prefix%` match fails
     * because the encoder normalizes whitespace (newlines, tabs → single space) in the
     * Tapback preview while the stored OUTGOING body keeps the original separators.
     * The caller fetches a bounded window then matches in Kotlin after collapsing
     * whitespace on BOTH sides — bulletproof and < 1 ms on real conversations.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 1
        ORDER BY date DESC
        LIMIT :limit
        """
    )
    suspend fun findRecentOutgoingForConversation(
        conversationId: Long,
        limit: Int,
    ): List<MessageEntity>

    /**
     * v1.4.1 — finds the most recent OUTGOING message in [conversationId] whose `date`
     * is strictly greater than [sinceMs] (epoch ms). Used by the emoji-only reaction
     * decode path : a bare emoji SMS is only folded onto an outgoing message if that
     * message was sent within the last ~5 minutes, so a standalone "❤️" sent days
     * later cannot be silently glued onto an unrelated past message.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 1
          AND date > :sinceMs
        ORDER BY date DESC
        LIMIT 1
        """
    )
    suspend fun findMostRecentOutgoingAfter(
        conversationId: Long,
        sinceMs: Long,
    ): MessageEntity?

    /**
     * Audit M-5 + M-1: stalls-watchdog. Bulk-promotes outgoing messages stuck in `PENDING`
     * (status 0) past [olderThanMs] to `FAILED` (status 3) **and tags them with the
     * dedicated `error_code = -2` (WATCHDOG_TIMEOUT) sentinel** to distinguish them from
     * synchronously-failed sends (which use `-1`).
     *
     * The discrimination matters for idempotence: a watchdog-promoted row may have been
     * accepted by the radio (we just never received the sent-broadcast), so a retry could
     * produce a duplicate SMS at the recipient. Synchronously-failed rows are guaranteed
     * never to have reached the radio (SmsManager threw before dispatch) and can be retried
     * freely. The UI consumes `errorCode` to show the appropriate warning on retry.
     *
     * Direction filter: only `OUTGOING` rows (direction=1) — incoming RECEIVED-status
     * messages never sit in PENDING.
     */
    @Query(
        """
        UPDATE messages
           SET status = 3, error_code = -2
         WHERE status = 0
           AND direction = 1
           AND read_at IS NULL
           AND date < :olderThanMs
        """,
    )
    suspend fun timeoutStalePending(olderThanMs: Long): Int

    /**
     * A peer read receipt is terminal proof the message arrived, even
     * when the sent-callback was lost and a watchdog already flipped
     * the row to FAILED (Kristin 2026-12-23: image read on the phone,
     * Failed on desktop). Heal any outgoing PENDING/SENT/FAILED row
     * carrying read_at to DELIVERED and clear its error; the states
     * watch then syncs the terminal status to linked devices.
     */
    @Query(
        """
        UPDATE messages
           SET status = 2, error_code = NULL
         WHERE direction = 1
           AND status IN (0, 1, 3)
           AND read_at IS NOT NULL
        """,
    )
    suspend fun promoteReadOutgoingToDelivered(): Int

    /**
     * Stale outgoing MMS rows that still carry their system row id, for
     * watchdog reconciliation: before [timeoutStalePending] flips a row to
     * FAILED, the caller checks whether the system store already holds that
     * row in the SENT box (the carrier accepted it; only our broadcast was
     * lost) and promotes those instead. Bounded — a backlog larger than the
     * limit reconciles over successive watchdog ticks.
     */
    @Query(
        """
        SELECT id, mms_system_id AS mmsSystemId FROM messages
         WHERE status = 0
           AND direction = 1
           AND type = 1
           AND read_at IS NULL
           AND mms_system_id IS NOT NULL
           AND date < :olderThanMs
         LIMIT 64
        """,
    )
    suspend fun stalePendingMmsSystemRows(olderThanMs: Long): List<StalePendingMmsRow>

    /**
     * Snapshot read for backup pipeline.
     *
     * v1.6.0 (audit S2) — exclut les rows sentinels (`hidden = 1` depuis la v1.28.4 ; avant,
     * reconnues à leur forme) qui sont des artefacts internes Tapback :
     *   - `upsertReactionSentinel` (incoming Tapback déjà folded sur le message d'origine) ;
     *   - `upsertOutgoingSms(localMirrorBody = "")` (la propre réaction sortante du user,
     *     dont seul le badge est exposé en UI).
     *
     * Ces lignes sont strictement internes au mécanisme anti-réimport TelephonySync — les
     * inclure dans un backup produirait des bulles vides à la restauration.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE hidden = 0
        ORDER BY conversation_id ASC, date ASC
        """
    )
    suspend fun listAll(): List<MessageEntity>

    /**
     * v1.2.3 audit P4: rewritten as `EXISTS` so SQLite stops at the first hit instead of
     * scanning every row of `messages` (no index on `type`). The sync manager only cares about
     * "zero vs. non-zero" — first-run import trigger vs. fresh DB after package switch — so a
     * 1-bit answer is enough. Cuts the recurring per-sync cost from ~10-30 ms on a 50k-message
     * DB down to ~1 ms.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE type = 1 LIMIT 1)")
    suspend fun hasAnyMms(): Boolean

    /**
     * Highest mirrored MMS provider id (`content://mms/<id>`),
     * null when no MMS is mirrored. Seeds the MMS import
     * watermark on installs that predate it, so a return import
     * stays incremental instead of re-walking the MMS table.
     */
    @Query(
        """
        SELECT MAX(CAST(substr(telephony_uri, 15) AS INTEGER)) FROM messages
        WHERE telephony_uri LIKE 'content://mms/%'
        """,
    )
    suspend fun maxMirroredMmsId(): Long?

    /**
     * Duplicate-heal candidates (2026-12-12): every row that can
     * take part in a proven duplicate pair — stamped outgoing
     * MMS, mirrored provider rows, and URI-less outgoing rows
     * (group echoes / unstamped MMS). Bounded by those shapes,
     * never the whole table.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE hidden = 0 AND (
            mms_system_id IS NOT NULL
            OR telephony_uri LIKE 'content://mms/%'
            OR telephony_uri LIKE 'content://sms/%'
            OR (telephony_uri IS NULL AND direction = 1)
        )
        """,
    )
    suspend fun duplicateHealCandidates(): List<MessageEntity>

    /**
     * Outgoing MMS rows in [conversationId] with no system
     * identity yet, matching an imported provider copy's body
     * and second-truncated date — the import-time adoption
     * candidates (see DuplicateMessageHealer). LIMIT 2: the
     * caller adopts only on a unique match.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 1 AND type = 1 AND hidden = 0
          AND telephony_uri IS NULL AND mms_system_id IS NULL
          AND body = :body AND (date / 1000) * 1000 = :echoDateMs
        LIMIT 2
        """,
    )
    suspend fun findOutgoingMmsAdoptionCandidates(
        conversationId: Long,
        body: String,
        echoDateMs: Long,
    ): List<MessageEntity>

    /**
     * Group-SMS echoes in [conversationId] (URI-less outgoing
     * SMS with `;`-joined member addresses): imported
     * per-recipient sent rows matching one are its duplicates,
     * skipped at import instead of healed after it.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND direction = 1 AND type = 0 AND hidden = 0
          AND telephony_uri IS NULL AND address LIKE '%;%'
        """,
    )
    suspend fun findGroupEchoCandidates(conversationId: Long): List<MessageEntity>

    /** Repoints reply quotes from a healed echo to the surviving original. */
    @Query(
        "UPDATE messages SET reply_to_message_id = :toId " +
            "WHERE reply_to_message_id = :fromId",
    )
    suspend fun repointReplyTargets(fromId: Long, toId: Long)

    /**
     * Disappearing messages (schema v55) — stamps the rows of
     * [conversationId] that a timer change reaches back over:
     * visible, readable, not yet snapshot, dated at or after
     * [changedAtMs]. This is the peer-change case (the change
     * happened at [changedAtMs], the packet arrived later, and
     * messages exchanged in between belong under the new timer)
     * and the client-mode apply case. A local pick passes
     * `changedAtMs = now`, so no existing row matches and
     * history is never stamped. Rows that already snapshot an
     * earlier timer keep it — a change never rewrites them.
     * Expiry follows the insert rule: outgoing / already-read
     * from `date + timer`, unread incoming waits for its read.
     */
    @Query(
        """
        UPDATE messages
           SET disappearing_timer_ms = :timerMs,
               expires_at = CASE
                   WHEN expires_at IS NOT NULL THEN expires_at
                   WHEN direction = 1 OR read = 1 THEN date + :timerMs
                   ELSE NULL
               END
         WHERE conversation_id = :conversationId
           AND disappearing_timer_ms IS NULL
           AND hidden = 0
           AND decrypt_failed = 0
           AND date >= :changedAtMs
        """,
    )
    suspend fun stampDisappearingForConversation(
        conversationId: Long,
        timerMs: Long,
        changedAtMs: Long,
    ): Int

    /**
     * Disappearing messages — one page of expired rows
     * (`expires_at` reached), oldest expiry first, as bare
     * refs: the purge needs each row's conversation (unread
     * recompute, linked-device tombstone) and nothing else.
     * No starred / Vault exemption: an expired row is expired.
     */
    @Query(
        """
        SELECT id, conversation_id FROM messages
         WHERE expires_at IS NOT NULL AND expires_at <= :nowMs
         ORDER BY expires_at ASC, id ASC
         LIMIT :limit OFFSET :offset
        """,
    )
    suspend fun findExpiredDisappearingRefs(
        nowMs: Long,
        limit: Int,
        offset: Int,
    ): List<MessageRef>

    /**
     * Disappearing messages — the soonest expiry still stored,
     * or `null` when nothing is scheduled to disappear. A past
     * value means a sweep is already due.
     */
    @Query("SELECT MIN(expires_at) FROM messages WHERE expires_at IS NOT NULL")
    suspend fun nextDisappearingExpiryMs(): Long?

    /**
     * Disappearing messages — scrubs the quote snapshot of
     * every reply to an erased message: the reply survives, but
     * its snapshot would otherwise keep the disappeared text
     * readable forever. `reply_to_message_id` stays (dangling),
     * so the thread renders its deleted-message placeholder.
     */
    @Query(
        "UPDATE messages SET reply_quote_sender = NULL, reply_quote_text = NULL " +
            "WHERE reply_to_message_id IN (:erasedIds)",
    )
    suspend fun scrubReplyQuotesFor(erasedIds: List<Long>)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: Long)

    /**
     * Deletes a whole set in ONE statement (a deleted HD
     * transfer's chunk rows on a linked device), so observers
     * emit once with the transfer gone — never half-deleted.
     */
    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM messages WHERE conversation_id = :conversationId")
    suspend fun deleteAllForConversation(conversationId: Long)

    /**
     * Returns every non-vault `telephony_uri` we have mirrored. Used by [TelephonySyncManager]
     * to detect rows that have been deleted from the system content provider (by any actor)
     * so we can drop them locally and stay convergent with the OS. Vault rows are filtered out
     * here because they exist only in our SQLCipher DB — they have no telephony_uri to compare.
     */
    @Query(
        """
        SELECT m.telephony_uri FROM messages m
        JOIN conversations c ON c.id = m.conversation_id
        WHERE m.telephony_uri IS NOT NULL AND c.in_vault = 0
        ORDER BY m.telephony_uri
        """,
    )
    suspend fun listMirroredTelephonyUris(): List<String>

    /**
     * Round 62 — every mirrored `telephony_uri`, vault rows
     * included. [listMirroredTelephonyUris] filters vault rows out
     * (deletion reconciliation must not drop them); the
     * missed-encrypted repair needs them, or a recovered vault
     * message would be re-fed on a retry pass and re-notified.
     */
    @Query(
        """
        SELECT m.telephony_uri FROM messages m
        WHERE m.telephony_uri IS NOT NULL
        ORDER BY m.telephony_uri
        """,
    )
    suspend fun listMirroredTelephonyUrisIncludingVault(): List<String>

    /**
     * Bulk-deletes Room rows whose [MessageEntity.telephonyUri] is in [uris]. Used by the sync
     * manager's deletion-reconciliation pass. SQLite caps `IN (…)` at 999 host parameters; the
     * caller chunks larger inputs.
     */
    /**
     * 🔴 v1.27.2 (audit Codex du 2026-08-05, LP-03) — LE PREDICAT COFFRE EST DANS LA REQUETE.
     *
     * `listMirroredTelephonyUris` excluait bien `in_vault = 1`, mais cette lecture a lieu AVANT les
     * sondes provider. Entre-temps, `moveToVault` peut poser `in_vault = 1` dans une autre
     * transaction : la suppression effacait alors du contenu que l utilisateur venait tout juste de
     * mettre a l abri, irreversiblement.
     *
     * Un `findById` avant le DELETE recreerait la meme course. La condition doit etre SQL, donc
     * evaluee atomiquement avec l ecriture.
     */
    @Query(
        """
        DELETE FROM messages
        WHERE telephony_uri IN (:uris)
          AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun deleteByTelephonyUris(uris: List<String>): Int

    /**
     * v1.27.2 (relecture Codex 2026-08-04) — conversations touchées par un lot de suppressions,
     * À LIRE AVANT le `DELETE` (après, les lignes n'existent plus).
     *
     * Sert à `TelephonySyncManager.reconcileDeletions` pour ne recalculer QUE les aperçus des
     * fils réellement concernés. Le recalcul global qui l'a précédée réécrivait l'aperçu de
     * TOUTES les conversations, y compris celles qu'aucune suppression ne touchait — voir le
     * commentaire de cette passe pour ce que ça coûtait.
     */
    /** v1.27.2 (audit Codex, LP-03) — meme exclusion du Coffre que la suppression qui suit. */
    @Query(
        """
        SELECT DISTINCT conversation_id FROM messages
        WHERE telephony_uri IN (:uris)
          AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun findConversationIdsByTelephonyUris(uris: List<String>): List<Long>

    /**
     * v1.28.7 — les messages que [deleteByTelephonyUris] va effacer, avec leur conversation, À
     * LIRE AVANT le `DELETE`. Même clause, coffre exclu compris.
     */
    @Query(
        """
        SELECT id, conversation_id FROM messages
        WHERE telephony_uri IN (:uris)
          AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun findRefsByTelephonyUris(uris: List<String>): List<MessageRef>

    /**
     * v1.28.8 (issue #17) — recherche plein texte, enfin branchée à l'écran.
     *
     * Elle existait sans aucun appelant, alors que le champ de recherche promet « un message » :
     * seul l'aperçu du DERNIER message de chaque conversation était cherché.
     *
     * - `messages_fts.body MATCH` : le TEXTE seulement. L'index porte aussi `address` ; sans ce
     *   ciblage, taper `06` remontait tous les messages des numéros en 06 (relecture GPT 5.2). La
     *   recherche par numéro reste celle du filtre des conversations.
     * - `c.in_vault = 0` (v1.11.0 audit SEC-V1) : jamais un message du coffre, ni en session normale
     *   ni en session leurre, qui voit la même liste hors coffre. L'index, lui, couvre tout.
     * - `m.hidden = 0` : les lignes de service (traces de réaction) ne sont jamais affichées.
     * - `:archivedOnly` : l'écran des archives ne cherche que dans les conversations archivées.
     * - `snippet(…, 0, …)` : extrait de la colonne `body` (la 0ᵉ de `messages_fts`), passages
     *   trouvés encadrés par les marqueurs de [MessageSearchHit]. C'est l'index qui dit ce qui a
     *   correspondu, accents compris (`unicode61`) : l'écran n'a rien à redeviner.
     *
     * **En deux temps**, mesuré avant d'être écrit. En une seule requête, `snippet()` était
     * calculé pour TOUTES les correspondances avant le tri et le `LIMIT` : sur un Galaxy S9 avec
     * 100 000 messages, 83 à 269 ms par recherche large, contre 18 à 60 ms sans extrait. La
     * sous-requête choisit d'abord les [SEARCH_LIMIT] plus récents ; l'extrait n'est calculé que
     * pour eux : 32 à 91 ms, mêmes messages dans le même ordre sur les six requêtes mesurées.
     * Tous les filtres vivent dans la sous-requête : c'est elle qui décide de ce qui est montré.
     *
     * `m.id DESC` départage deux dates égales (parties d'un MMS) : sans ordre total, la frontière
     * des [SEARCH_LIMIT] ne serait pas déterministe.
     *
     * `Flow` : Room relance la requête quand `messages` ou `conversations` changent.
     */
    @Query(
        """
        SELECT m.id AS id, m.conversation_id AS conversation_id, m.date AS date,
            snippet(messages_fts, '${MessageSearchHit.MARK_START}', '${MessageSearchHit.MARK_END}', '…', 0, $SEARCH_EXCERPT_TOKENS) AS excerpt
        FROM messages_fts
        JOIN messages m ON m.id = messages_fts.rowid
        WHERE messages_fts.body MATCH :query
          AND m.id IN (
            SELECT m.id FROM messages_fts
            JOIN messages m ON m.id = messages_fts.rowid
            JOIN conversations c ON c.id = m.conversation_id
            WHERE messages_fts.body MATCH :query
              AND m.hidden = 0
              AND c.in_vault = 0
              AND (:archivedOnly = 0 OR c.archived = 1)
            ORDER BY m.date DESC, m.id DESC
            LIMIT $SEARCH_LIMIT
          )
        ORDER BY m.date DESC, m.id DESC
        """,
    )
    fun observeSearch(query: String, archivedOnly: Boolean): Flow<List<MessageSearchRow>>

    @Query(
        """
        SELECT COUNT(*) FROM messages
        WHERE conversation_id = :conversationId AND date >= :since
        """,
    )
    suspend fun countSince(conversationId: Long, since: Long): Int

    /**
     * Purge les messages dont la date est antérieure à [olderThan] et qui ne sont pas starred.
     *
     * v1.3.0 audit Q2/Q3 : le caller doit pré-calculer `olderThan` en intégrant le safety net
     * (`min(now - retentionDays·DAY, now - SAFETY_NET_DAYS·DAY)`). On ne fait pas ce calcul ici
     * pour éviter une 2ᵉ surcharge SQL dont la condition `date < safetyNet` est impliquée par
     * `date < olderThan` dès que `retentionDays >= SAFETY_NET_DAYS` — c'était un faux filet de
     * sécurité côté DB. La logique reste centralisée côté worker, observable et testable.
     */
    /*
     * v1.28.3 (F11) — le Coffre est EXCLU, comme il l'est deja de `markAllIncomingAsRead`, de
     * `search`, de `listMirroredTelephonyUris` et de trois autres requetes de ce fichier. La
     * retention etait la seule ecriture destructrice a ne pas le faire.
     *
     * Ce que cela produisait, et qui est pire que la suppression elle-meme : la ligne locale
     * partait `quoi qu'il arrive` (contrat assume de `ConversationEraser.purgeHistory`), y compris
     * quand sa copie systeme avait resiste. Le lien disparaissait donc avec elle, et la
     * resynchronisation suivante reimportait le message HORS du coffre, dans une conversation
     * ordinaire. Un contenu protege ressuscitait en clair, sans que personne ne l'ait demande —
     * l'utilisateur n'ayant regle qu'une duree de conservation pour son historique courant.
     *
     * Le coffre a sa propre purge, explicite et authentifiee (`purgeVault`), dont le contrat est
     * l'inverse : la ligne locale ne part que si la preuve de suppression systeme est faite.
     */
    @Query(
        """
        DELETE FROM messages
         WHERE date < :olderThan AND starred = 0
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun purgeOlderThan(olderThan: Long): Int

    /**
     * Round 62 — the scoped twin of [purgeOlderThan] for the
     * per-category 24-hour auto-delete: the same clause, plus the
     * conversation filter. The caller passes the ids of the
     * conversations currently in an auto-delete category (resolved
     * live, see [com.relay.sms.system.scheduler.TelephonySyncWorker]).
     * Starred stays exempt and the vault stays excluded, exactly
     * like the global retention. The four sibling queries below
     * share this clause word for word — the same invariant as the
     * global family (see [findRefsOlderThan]).
     */
    @Query(
        """
        DELETE FROM messages
         WHERE date < :olderThan AND starred = 0
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
           AND conversation_id IN (:conversationIds)
        """,
    )
    suspend fun purgeOlderThanInConversations(olderThan: Long, conversationIds: List<Long>): Int

    /**
     * v1.28.7 — ce que [purgeOlderThan] va effacer, désigné sans contenu, à lire DANS la même
     * transaction et AVANT elle. La clause est celle du `DELETE`, mot pour mot : deux critères
     * qui divergeraient annuleraient la notification d'un message conservé, ou oublieraient celle
     * d'un message effacé.
     */
    @Query(
        """
        SELECT id, conversation_id FROM messages
         WHERE date < :olderThan AND starred = 0
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun findRefsOlderThan(olderThan: Long): List<MessageRef>

    /** Round 62 — the scoped twin of [findRefsOlderThan] (see [purgeOlderThanInConversations]). */
    @Query(
        """
        SELECT id, conversation_id FROM messages
         WHERE date < :olderThan AND starred = 0
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
           AND conversation_id IN (:conversationIds)
        """,
    )
    suspend fun findRefsOlderThanInConversations(
        olderThan: Long,
        conversationIds: List<Long>,
    ): List<MessageRef>

    /**
     * v1.28.9 (septième note d'Andrew, constat 3) — les chemins des pièces jointes que
     * [purgeOlderThan] emporte en cascade.
     *
     * La rétention supprimait les lignes `attachments` avec leurs messages, sans jamais lire leurs
     * `local_uri` : les fichiers de `filesDir/mms_attachments` restaient sur le téléphone, sans
     * plus aucune ligne pour y mener. À lire DANS la transaction du `DELETE` et avant lui ; la
     * clause est celle du `DELETE`, mot pour mot, pour la même raison que [findRefsOlderThan].
     */
    @Query(
        """
        SELECT a.local_uri FROM attachments a
          JOIN messages m ON m.id = a.message_id
         WHERE m.date < :olderThan AND m.starred = 0
           AND m.conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun findAttachmentUrisOlderThan(olderThan: Long): List<String>

    /** Round 62 — the scoped twin of [findAttachmentUrisOlderThan] (see [purgeOlderThanInConversations]). */
    @Query(
        """
        SELECT a.local_uri FROM attachments a
          JOIN messages m ON m.id = a.message_id
         WHERE m.date < :olderThan AND m.starred = 0
           AND m.conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
           AND m.conversation_id IN (:conversationIds)
        """,
    )
    suspend fun findAttachmentUrisOlderThanInConversations(
        olderThan: Long,
        conversationIds: List<Long>,
    ): List<String>

    /**
     * v1.28.9 (F17) — le message qui porte cette clé de transaction, s'il existe. Lue DANS la
     * transaction d'écriture de [com.relay.sms.data.repository.ConversationMirror.inscrireMmsRecu] :
     * le receveur et la reprise d'un PDU gardé ne peuvent pas écrire deux fois le même MMS.
     */
    @Query("SELECT id FROM messages WHERE mms_transaction_key = :cle LIMIT 1")
    suspend fun findIdByTransactionKey(cle: String): Long?

    /** v1.28.9 (F17) — les clés des MMS entrants d'une conversation, pour effacer avec elle leurs PDU gardés. */
    @Query(
        """
        SELECT mms_transaction_key FROM messages
         WHERE conversation_id = :conversationId AND mms_transaction_key IS NOT NULL
        """,
    )
    suspend fun findTransactionKeysForConversation(conversationId: Long): List<String>

    /**
     * v1.28.9 (F17) — les clés des messages que [purgeOlderThan] va effacer, pour que leurs PDU gardés
     * partent avec eux. Même clause que le `DELETE`, mot pour mot.
     */
    @Query(
        """
        SELECT mms_transaction_key FROM messages
         WHERE date < :olderThan AND starred = 0
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
           AND mms_transaction_key IS NOT NULL
        """,
    )
    suspend fun findTransactionKeysOlderThan(olderThan: Long): List<String>

    /** Round 62 — the scoped twin of [findTransactionKeysOlderThan] (see [purgeOlderThanInConversations]). */
    @Query(
        """
        SELECT mms_transaction_key FROM messages
         WHERE date < :olderThan AND starred = 0
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
           AND conversation_id IN (:conversationIds)
           AND mms_transaction_key IS NOT NULL
        """,
    )
    suspend fun findTransactionKeysOlderThanInConversations(
        olderThan: Long,
        conversationIds: List<Long>,
    ): List<String>

    /** v1.28.9 (F17) — le nombre de pièces d'un message, réécrit quand la reprise complète un MMS reçu. */
    @Query("UPDATE messages SET attachments_count = :nombre WHERE id = :id")
    suspend fun setAttachmentsCount(id: Long, nombre: Int)

    /**
     * v1.28.1 — les messages que [purgeOlderThan] va effacer **et qui ont une copie dans le
     * fournisseur du systeme**, page par page.
     *
     * # Pourquoi cette requete existe
     *
     * La purge de retention n'effacait qu'en local : les messages que l'utilisateur croyait
     * supprimes restaient dans `content://sms`, lisibles par toute application ayant `READ_SMS`,
     * et une resynchronisation complete — le bouton qui remet le curseur a zero — les ramenait.
     * `delete`, `deleteMessage` et `deleteAllInVault` propageaient depuis longtemps ; la
     * retention, non, sans que rien ne le documente.
     *
     * # Pourquoi paginer, et pourquoi filtrer sur `telephony_uri`
     *
     * La premiere purge d'un historique ancien peut porter sur des dizaines de milliers de
     * lignes. Les charger d'un bloc mettrait leurs corps entiers en memoire ; la pagination par
     * cle (`id > :apresId`, jamais `OFFSET`) garde une empreinte constante. Le filtre
     * `telephony_uri IS NOT NULL` ecarte d'emblee les lignes qui n'ont rien a propager — brouillons,
     * messages jamais miroites — au lieu de les charger pour ne rien en faire.
     *
     * v1.28.3 (F10) — `OR mms_system_id IS NOT NULL`. Ce filtre-la EXCLUAIT tous les MMS
     * SORTANTS : `ConversationMirror` les ecrit avec `telephonyUri = null`, leur seul lien vers le
     * fournisseur etant `mms_system_id`. La retention ne propageait donc jamais leur suppression,
     * et ils restaient indefiniment dans `content://mms`.
     *
     * v1.28.3 (F11) — et le Coffre en est desormais exclu, comme il l'est de la suppression qui
     * suit ; voir le KDoc de [purgeOlderThan] pour ce que l'absence de ce filtre produisait.
     *
     * Le critere de selection est **exactement** celui de [purgeOlderThan], au filtre de liaison
     * pres : deux criteres qui divergeraient feraient propager la suppression de lignes qui
     * resteraient en base, ou l'inverse.
     */
    @Query(
        """
        SELECT * FROM messages
         WHERE date < :olderThan AND starred = 0 AND id > :apresId
           AND (telephony_uri IS NOT NULL OR mms_system_id IS NOT NULL)
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
         ORDER BY id
         LIMIT :limite
        """,
    )
    suspend fun findMirroredOlderThan(olderThan: Long, apresId: Long, limite: Int): List<MessageEntity>

    /** Round 62 — the scoped twin of [findMirroredOlderThan] (see [purgeOlderThanInConversations]). */
    @Query(
        """
        SELECT * FROM messages
         WHERE date < :olderThan AND starred = 0 AND id > :apresId
           AND (telephony_uri IS NOT NULL OR mms_system_id IS NOT NULL)
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
           AND conversation_id IN (:conversationIds)
         ORDER BY id
         LIMIT :limite
        """,
    )
    suspend fun findMirroredOlderThanInConversations(
        olderThan: Long,
        apresId: Long,
        limite: Int,
        conversationIds: List<Long>,
    ): List<MessageEntity>

    /**
     * Round 64 — the verification-code backstop's candidate scan
     * (see [com.relay.sms.system.scheduler.TelephonySyncWorker]):
     * messages older than the cutoff that contain at least one digit
     * (every verification code contains digits), starred exempt, the
     * Vault excluded. The `body GLOB` pre-filter keeps the scan
     * cheap; the caller applies [com.relay.sms.domain.otp.OtpCodeDetector]
     * in Kotlin, which is the single definition of "verification code".
     */
    @Query(
        """
        SELECT * FROM messages
         WHERE date < :olderThan AND starred = 0
           AND body GLOB '*[0-9]*' AND id > :afterId
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
         ORDER BY id
         LIMIT :limit
        """,
    )
    suspend fun findCodeCandidatesOlderThan(
        olderThan: Long,
        afterId: Long,
        limit: Int,
    ): List<MessageEntity>

    /** Round 64 — whether a conversation sits in the Vault (for the code-purge re-checks). */
    @Query("SELECT in_vault FROM conversations WHERE id = :conversationId")
    suspend fun isConversationInVault(conversationId: Long): Boolean?

    /**
     * v1.3.3 G1 audit fix — après une purge, refresh `last_message_at` +
     * `last_message_preview` de TOUTES les conversations (post-purge sur 1 transaction).
     * Sans ça, les conv dont tous les messages ont été purgés gardent l'ancien preview en
     * clair (leak privacy : le contenu purgé reste visible sur l'écran de liste).
     *
     * Logique :
     *  - Si une conv n'a plus aucun message : `last_message_at = 0`, `preview = NULL`.
     *  - Sinon : recalcul depuis le message le plus récent restant.
     *
     * O(N) sur le nombre de conversations (typiquement <500), exécuté UNIQUEMENT après une
     * purge effective. Pas d'impact perf en steady state.
     */
    /**
     * v1.26.1 (audit B4) — le prédicat d'exclusion des SENTINELLES DE RÉACTION a été ajouté, et
     * le départage `id DESC` avec.
     *
     * Ses deux requêtes sœurs — `refreshConversationPreview` et `repairStaleConversationPreviews`
     * — portent toutes deux `NOT (body = '' AND attachments_count = 0 AND reaction_emoji IS
     * NULL)` ; celle-ci ne l'avait pas. Après une purge, une conversation dont la ligne restante
     * la plus récente était une sentinelle Tapback — invisible dans le fil — recevait donc un
     * aperçu VIDE et un `last_message_at` calé sur cette ligne fantôme, ce qui faussait aussi
     * l'ordre de tri de la liste.
     */
    @Query(
        """
        UPDATE conversations
        SET
          last_message_at = COALESCE(
              (SELECT MAX(date) FROM messages
               WHERE conversation_id = conversations.id
                 AND hidden = 0),
              0
          ),
          last_message_preview = (
              SELECT body FROM messages
              WHERE conversation_id = conversations.id
                AND hidden = 0
              ORDER BY date DESC, id DESC LIMIT 1
          )
        """,
    )
    suspend fun refreshAllConversationPreviewsAfterPurge(): Int

    /**
     * v1.24.0 (bug suppression) — recalcule `last_message_at` + `last_message_preview` pour UNE
     * conversation, à partir de son message le plus récent restant.
     *
     * Sans ça, supprimer le dernier message d'un fil laissait la liste afficher indéfiniment le
     * message supprimé (`deleteMessage` effaçait la ligne `messages` mais ne touchait jamais la
     * ligne `conversations`). Bug confirmé sur une vraie sauvegarde le 2026-07-23.
     *
     * Exclut les sentinelles de réaction (même prédicat que `observeForConversation`) pour ne pas
     * exposer un `body` vide. Départage `date DESC, id DESC` — cohérent avec la fenêtre du fil.
     * Si le fil n'a plus aucun message affichable, `last_message_at = 0` et `preview = NULL`.
     */
    @Query(
        """
        UPDATE conversations
        SET
          last_message_at = COALESCE(
              (SELECT MAX(date) FROM messages
               WHERE conversation_id = :conversationId
                 AND hidden = 0),
              0
          ),
          last_message_preview = (
              SELECT body FROM messages
              WHERE conversation_id = :conversationId
                AND hidden = 0
              ORDER BY date DESC, id DESC LIMIT 1
          )
        WHERE id = :conversationId
        """,
    )
    suspend fun refreshConversationPreview(conversationId: Long)

    /**
     * v1.24.0 (bug suppression, réparation one-shot) — corrige les aperçus déjà périmés par des
     * suppressions passées, sur les versions ≤ 1.23.4 qui ne recalculaient pas la conversation.
     *
     * **Ciblage strict** : seules les conversations dont le `last_message_at` stocké est SUPÉRIEUR
     * au `date` du message le plus récent réellement présent (= le dernier message a été supprimé)
     * sont recalculées. Une conversation saine (`last_message_at == MAX(date)`) n'est jamais
     * touchée — pas de réordonnancement ni de perte de libellé sur les autres. La détection de
     * péremption compte TOUS les messages ; l'aperçu se reconstruit hors sentinelles.
     */
    @Query(
        """
        UPDATE conversations
        SET
          last_message_at = COALESCE(
              (SELECT MAX(date) FROM messages
               WHERE conversation_id = conversations.id
                 AND hidden = 0),
              0
          ),
          last_message_preview = (
              SELECT body FROM messages
              WHERE conversation_id = conversations.id
                AND hidden = 0
              ORDER BY date DESC, id DESC LIMIT 1
          )
        WHERE last_message_at > COALESCE(
            (SELECT MAX(date) FROM messages WHERE conversation_id = conversations.id),
            0
        )
        """,
    )
    suspend fun repairStaleConversationPreviews(): Int

    /**
     * v1.3.0 — compte combien de messages seraient effacés par [purgeOlderThan] avec ce
     * même `olderThan`. Sert au bouton "Effacer maintenant" du dialog réglages : on
     * affiche d'abord à l'utilisateur "X messages vont être effacés, continuer ?" pour
     * éviter un wipe massif accidentel. Utilise le même filtre `starred = 0` pour la
     * cohérence parfaite avec la purge réelle.
     *
     * v1.28.3 (F11) — et la MEME exclusion du Coffre. Ce nombre est montré à l'utilisateur juste
     * avant qu'il confirme : le laisser diverger du `DELETE` qu'il annonce ferait promettre
     * l'effacement de messages que la purge ne touche plus. « Le même filtre pour la cohérence
     * parfaite » était déjà l'intention écrite ici ; elle vaut aussi pour ce filtre-ci.
     */
    @Query(
        """
        SELECT COUNT(*) FROM messages
         WHERE date < :olderThan AND starred = 0
           AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun countOlderThan(olderThan: Long): Int

    /**
     * Slice 2 — one page of one conversation, newest first, keyed on
     * [beforeId] (0 = newest page). `hidden = 0`: reaction sentinels
     * never sync. Do NOT reuse [findRecentForConversation] for sync —
     * it lacks the filter.
     *
     * Ordered by `id DESC`, not `date DESC`: paging is id-keyed (the
     * next page filters `id < last id of this page`), so the order must
     * match the key. A date-ordered page can skip a late-imported
     * backfill — old date, high id — that sorts below the page boundary
     * while its id sits above the next cursor. The desktop renders in
     * timestamp order at read time, so batch order never affects
     * display.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND hidden = 0
          AND (:beforeId = 0 OR id < :beforeId)
        ORDER BY id DESC
        LIMIT :limit
        """,
    )
    suspend fun findBefore(conversationId: Long, beforeId: Long, limit: Int): List<MessageEntity>

    /**
     * Slice 2 — messages above [afterId], oldest first: the live path
     * and the reconnect delta. Same `hidden = 0` filter as [findBefore].
     * No LIMIT by design — the caller chunks what it sends.
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE conversation_id = :conversationId
          AND hidden = 0
          AND id > :afterId
        ORDER BY id ASC
        """,
    )
    suspend fun findAfter(conversationId: Long, afterId: Long): List<MessageEntity>

    /**
     * Slice 2 — per-conversation message counts over the syncable
     * scope: visible messages of every conversation, Vault
     * included (vault conversation sync — the engine filters
     * per session). Conversations with no visible message
     * produce no row.
     */
    @Query(
        """
        SELECT conversation_id, COUNT(*) AS message_count FROM messages
        WHERE hidden = 0
        GROUP BY conversation_id
        """,
    )
    suspend fun countByConversation(): List<ConversationMessageCount>

    /**
     * Slice 2 — current max message id over the syncable scope, or
     * null when the mirror holds no visible message. The "now" cursor
     * for `new_only` syncs.
     */
    @Query(
        """
        SELECT MAX(id) FROM messages
        WHERE hidden = 0
          AND conversation_id IN (SELECT id FROM conversations WHERE in_vault = 0)
        """,
    )
    suspend fun maxId(): Long?

    /**
     * Slice 2 — live states for a bounded id set, Vault
     * conversations included (vault conversation sync): the
     * engine drops Vault states for a session that did not
     * declare support, which reads there as the message
     * leaving the watch (the `message_deleted` that purges a
     * moved-in conversation's copy). The caller never passes
     * an empty list (see the repository guard).
     */
    @Query(
        """
        SELECT id, conversation_id, status, reaction_emoji,
          reaction_by_address, reaction_is_own, read, starred, read_at,
          body, edited_at, edit_revision, e2e_message_id, error_code, via_direct FROM messages
        WHERE id IN (:ids)
        """,
    )
    fun observeStates(ids: List<Long>): Flow<List<MessageStateRow>>

    /**
     * Vault conversation sync — [maxId] counting Vault
     * messages too: a declaring session's cursor, so its
     * reconnect delta never replays Vault history.
     */
    @Query("SELECT MAX(id) FROM messages WHERE hidden = 0")
    suspend fun maxIdIncludingVault(): Long?
}
