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
import com.relay.sms.data.local.db.entity.AttachmentEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface AttachmentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(attachment: AttachmentEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(attachments: List<AttachmentEntity>)

    @Query("SELECT * FROM attachments WHERE message_id = :messageId")
    suspend fun findForMessage(messageId: Long): List<AttachmentEntity>

    /**
     * Attachments with the EFFECTIVE file name: an encrypted
     * media row stores only its `relay-media-….bin` part name;
     * the original name resolves through the media-key row (same
     * join as [chunkNameForMessage], without the chunk-only
     * filter). Reaction targeting classifies the medium from
     * this name — the stored part name reads as a generic
     * attachment, and a `Liked a video` badge must not land on
     * a later sticker.
     */
    @Query(
        """
        SELECT a.id, a.message_id, a.mime_type,
               COALESCE(k.name, a.file_name) AS file_name,
               a.size_bytes, a.local_uri, a.width, a.height,
               a.duration_ms, a.hub_attachment_id
        FROM attachments a
        LEFT JOIN e2e_media_keys k
          ON a.file_name LIKE 'relay-media-%.bin'
         AND k.file_id = substr(a.file_name, 13, 16)
        WHERE a.message_id = :messageId
        """,
    )
    suspend fun findForMessageEffectiveNames(messageId: Long): List<AttachmentEntity>

    /**
     * Slice 4 — lookup ponctuel d'une pièce jointe par id, pour le
     * téléchargement vers un appareil lié. Aucune garde coffre ici :
     * la colle vérifie l'appartenance (message + conversation
     * non-coffre) avant d'ouvrir les octets.
     */
    @Query("SELECT * FROM attachments WHERE id = :id")
    suspend fun findById(id: Long): AttachmentEntity?

    /**
     * Client mode (schema v18) — the attachment synced from the hub
     * attachment [hubId], or null. The mirror upserts synced
     * attachment metadata by this key so a re-sync never duplicates
     * a row — and never drops the downloaded `localUri` C5 fills in.
     */
    @Query("SELECT * FROM attachments WHERE hub_attachment_id = :hubId LIMIT 1")
    suspend fun findByHubAttachmentId(hubId: Long): AttachmentEntity?

    @Update
    suspend fun update(attachment: AttachmentEntity)

    /**
     * Feedback round 6 — bulk-fetch attachments for exactly the given
     * messages. Used by
     * [com.relay.sms.data.repository.ConversationRepositoryImpl.observeMessagesWindow],
     * whose window is bounded: fetching the whole conversation there re-ran
     * a SQLCipher query over the entire history on every emission. The
     * caller chunks the ids — a window grown by repeated "load older" pages
     * can exceed SQLite's bound-variable cap for a single `IN` list.
     */
    @Query("SELECT * FROM attachments WHERE message_id IN (:messageIds)")
    suspend fun findForMessages(messageIds: List<Long>): List<AttachmentEntity>

    /**
     * Audit P-P0-1: bulk-fetch every attachment for a whole conversation in a single query.
     * Used by [com.relay.sms.data.repository.ConversationRepositoryImpl.observeMessages]
     * which previously fired one [findForMessage] per audio row — an N+1 that exploded during
     * fresh-install imports (50 audio messages × N flow emissions = 50 N queries). The caller
     * groups the result by [AttachmentEntity.messageId] in memory; both reads share the same
     * `(message_id)` index so the join is index-only on the attachments side.
     */
    @Query(
        """
        SELECT a.* FROM attachments a
        JOIN messages m ON m.id = a.message_id
        WHERE m.conversation_id = :conversationId
        """,
    )
    suspend fun findForConversation(conversationId: Long): List<AttachmentEntity>

    /**
     * Issue #59 — les photos et vidéos d'une conversation, les plus récentes d'abord, pour l'écran du
     * même nom. Seules les pièces jointes sont lues, pas l'historique des messages. `hidden = 0` : les
     * mêmes messages que le fil (`MessageDao.observeForConversation`).
     *
     * Round 32 — the query also returns the carrying message's date + body (the details panel
     * groups media by date and needs the body for its sticker check).
     *
     * Round 36 — it also returns the message's system MMS id, for the gallery's fallback probe
     * when the cache file is gone (see `MediaGalleryViewModel`).
     */
    @Query(
        """
        SELECT a.*, m.date AS message_date, m.body AS message_body, m.mms_system_id AS message_mms_system_id FROM attachments a
        JOIN messages m ON m.id = a.message_id
        WHERE m.conversation_id = :conversationId
          AND m.hidden = 0
          AND (a.mime_type LIKE 'image/%' OR a.mime_type LIKE 'video/%'
               OR a.file_name LIKE 'relay-media-%')
        ORDER BY m.date DESC, m.id DESC, a.id ASC
        """,
    )
    fun observeMediaForConversation(conversationId: Long): Flow<List<AttachmentWithMessage>>

    /**
     * Details panel — Files tab: every attachment that is neither a
     * photo nor a video (documents, audio, vCards…), newest first.
     * Same hidden-message rule as [observeMediaForConversation].
     *
     * Round 32 — also returns the carrying message's date + body,
     * like [observeMediaForConversation].
     *
     * Round 36 — also returns the system MMS id, like the media
     * query (Room needs every projection field in every query);
     * nothing reads it here.
     */
    @Query(
        """
        SELECT a.*, m.date AS message_date, m.body AS message_body, m.mms_system_id AS message_mms_system_id FROM attachments a
        JOIN messages m ON m.id = a.message_id
        WHERE m.conversation_id = :conversationId
          AND m.hidden = 0
          AND a.mime_type NOT LIKE 'image/%' AND a.mime_type NOT LIKE 'video/%'
        ORDER BY m.date DESC, m.id DESC, a.id ASC
        """,
    )
    fun observeFilesForConversation(conversationId: Long): Flow<List<AttachmentWithMessage>>

    /** Every attachment row, by id — the `.smsbk` v2 export snapshot. */
    @Query("SELECT * FROM attachments ORDER BY id ASC")
    suspend fun listAll(): List<AttachmentEntity>

    @Query("DELETE FROM attachments WHERE message_id = :messageId")
    suspend fun deleteForMessage(messageId: Long)

    /**
     * v1.28.9 (septième note d'Andrew, constat 1) — toutes les lignes qui citent l'un de
     * [localUris], avec leur message et leur conversation.
     *
     * Un envoi à plusieurs destinataires écrit UNE copie durable du fichier et la fait citer par
     * chaque ligne ; l'écho de groupe et l'envoi programmé la citent aussi. Effacer le fichier au
     * premier message supprimé vidait les bulles de tous les autres. L'appelant compte ce qui
     * reste cité une fois écarté ce qu'il supprime — cf.
     * [com.relay.sms.data.repository.FichiersDePiecesJointes].
     *
     * Comparaison exacte des chaînes : chaque `local_uri` est écrit par l'application à partir de
     * `File.absolutePath`, sous la même racine, et les chemins comparés viennent de ces mêmes
     * lignes. `IN` est borné par SQLite : l'appelant découpe en lots.
     */
    @Query(
        """
        SELECT a.local_uri, a.message_id, m.conversation_id
          FROM attachments a
          JOIN messages m ON m.id = a.message_id
         WHERE a.local_uri IN (:localUris)
        """,
    )
    suspend fun findCitations(localUris: List<String>): List<CitationDePieceJointe>

    /**
     * v1.14.7 — récupère toutes les attachments dont [AttachmentEntity.localUri] commence
     * par [oldPrefix]. Utilisé par la migration cache → filesDir de MainApplication.onCreate
     * pour ré-écrire les chemins pointant vers `cacheDir/mms_incoming/` (volatile, sujet à
     * cache-clear Android + clear cache utilisateur) vers `filesDir/mms_attachments/`
     * (persistant). Cold-start one-shot, idempotent (flag DataStore).
     */
    @Query("SELECT * FROM attachments WHERE local_uri LIKE :oldPrefix || '%'")
    suspend fun findByLocalUriPrefix(oldPrefix: String): List<AttachmentEntity>

    /**
     * v1.14.7 — réécrit [AttachmentEntity.localUri] d'une row spécifique. Appelé après
     * que le fichier ait été déplacé physiquement de cacheDir → filesDir par la migration.
     */
    @Query("UPDATE attachments SET local_uri = :newUri WHERE id = :id")
    suspend fun updateLocalUri(id: Long, newUri: String)

    /**
     * Client mode C5 — every downloaded file cited by the synced
     * cache: the local URIs of attachments on synced messages, or
     * on messages of synced conversations (an optimistic row has no
     * hub id yet, but its conversation does). The wiper collects
     * these BEFORE deleting the rows, so the files can be deleted
     * after — a file still cited by a hub-mode row survives, via the
     * citation check.
     */
    @Query(
        """
        SELECT DISTINCT a.local_uri FROM attachments a
        JOIN messages m ON m.id = a.message_id
        WHERE a.local_uri != ''
          AND (m.hub_message_id IS NOT NULL
            OR m.conversation_id IN (
                SELECT id FROM conversations WHERE hub_conversation_id IS NOT NULL
            ))
        """,
    )
    suspend fun findLocalUrisForSynced(): List<String>

    /**
     * Client mode C5 — deletes the optimistic attachment rows of a
     * message (the ones with no hub id, inserted by the send
     * manager), so the mirror's reconcile can link their durable
     * files onto the synced attachments without duplicating rows.
     */
    @Query("DELETE FROM attachments WHERE message_id = :messageId AND hub_attachment_id IS NULL")
    suspend fun deleteOptimisticForMessage(messageId: Long)

    /**
     * Round 48 — the attachment row stored under one filename.
     * The key-arrival path resolves a file id to its pending
     * message through the part name (`relay-media-<id>.bin`,
     * preserved at write time) — the filename is the only link
     * between the key message and the MMS part. Exact match: the
     * name is written by our own writer, byte-identical.
     */
    @Query("SELECT * FROM attachments WHERE file_name = :fileName LIMIT 1")
    suspend fun findByFileName(fileName: String): AttachmentEntity?

    /**
     * Round 48 — the prune candidates: encrypted MMS messages
     * older than [before] that still carry a relay-media
     * ciphertext part and are not already failed. The caller
     * checks the key table per candidate (see
     * [PendingMediaAttachment]) — a candidate with no key row
     * can never decrypt and is marked failed. No direction
     * filter: outgoing rows never carry a relay-media filename
     * (the sender keeps the plaintext original), so the filename
     * pattern alone excludes them; no type filter either (only
     * MMS rows have attachments).
     */
    @Query(
        """
        SELECT m.id AS message_id, a.file_name AS file_name FROM messages m
        JOIN attachments a ON a.message_id = m.id
        WHERE m.encrypted = 1
          AND m.decrypt_failed = 0
          AND m.date < :before
          AND a.file_name LIKE 'relay-media-%.bin'
        """,
    )
    suspend fun findPendingMediaMessages(before: Long): List<PendingMediaAttachment>

    /**
     * 2026-12-15 — how many recent encrypted media parts still
     * have NO media-key row: the grey loading cards. The caller
     * (the missed-encrypted repair gate) uses a non-zero count
     * as evidence an away period was never repaired — the MMS
     * was imported on return while its key fragments, skipped
     * by the import, were never fed through the decrypt path.
     * Bounded to [sinceMs] so a part whose key is truly gone
     * stops re-triggering the repair once the 24-hour prune
     * fails it. Same key join as [findForMessageEffectiveNames].
     */
    @Query(
        """
        SELECT COUNT(*) FROM messages m
        JOIN attachments a ON a.message_id = m.id
        LEFT JOIN e2e_media_keys k
          ON k.file_id = substr(a.file_name, 13, 16)
        WHERE m.encrypted = 1
          AND m.decrypt_failed = 0
          AND m.date >= :sinceMs
          AND a.file_name LIKE 'relay-media-%.bin'
          AND k.file_id IS NULL
        """,
    )
    suspend fun countKeylessPendingMediaSince(sinceMs: Long): Int

    /**
     * Automatic chunk recovery — recent incoming encrypted chunk
     * rows across every non-Vault conversation, so a stalled HD /
     * sticker transfer can ask for its missing parts even when its
     * thread is not open. The effective chunk name comes from the
     * media-key row on the hub (the stored name is only the
     * relay-media part name) and from the attachment itself on a
     * linked device. The caller groups rows into transfers and
     * applies the stall/backoff gates; [since] bounds the scan to
     * the receiving card's lifetime so ancient incomplete rows are
     * never resurrected. Vault conversations are excluded: a
     * background scan must not act inside the locked area.
     */
    @Query(
        """
        SELECT m.conversation_id AS conversation_id,
               m.address AS address,
               m.date AS date,
               m.sub_id AS sub_id,
               COALESCE(k.name, a.file_name) AS file_name
        FROM attachments a
        JOIN messages m ON m.id = a.message_id
        JOIN conversations c ON c.id = m.conversation_id
        LEFT JOIN e2e_media_keys k
          ON a.file_name LIKE 'relay-media-%.bin'
         AND k.file_id = substr(a.file_name, 13, 16)
        WHERE m.direction = 0
          AND m.encrypted = 1
          AND m.hidden = 0
          AND m.date >= :since
          AND c.in_vault = 0
          AND (
            COALESCE(k.name, a.file_name) LIKE 'relay-media-%.part'
            OR COALESCE(k.name, a.file_name) LIKE 'relay-sticker-%.part'
            OR COALESCE(k.name, a.file_name) LIKE 'relay-sticker-pack-%.zippart'
          )
        ORDER BY m.date ASC, m.id ASC, a.id ASC
        """,
    )
    suspend fun findChunkRecoveryCandidates(since: Long): List<ChunkRecoveryCandidate>

    /**
     * Preview anchoring — the effective chunk wire name carried by
     * one message, or null when it carries none. The stored name
     * is the chunk name itself on the sender / a linked device;
     * on the hub an incoming encrypted chunk stores only its
     * relay-media part name, so the original name resolves
     * through the media-key row (same join as
     * [findChunkRecoveryCandidates]).
     */
    @Query(
        """
        SELECT COALESCE(k.name, a.file_name) FROM attachments a
        LEFT JOIN e2e_media_keys k
          ON a.file_name LIKE 'relay-media-%.bin'
         AND k.file_id = substr(a.file_name, 13, 16)
        WHERE a.message_id = :messageId
          AND (
            COALESCE(k.name, a.file_name) LIKE 'relay-media-%.part'
            OR COALESCE(k.name, a.file_name) LIKE 'relay-sticker-%.part'
            OR COALESCE(k.name, a.file_name) LIKE 'relay-sticker-pack-%.zippart'
          )
        LIMIT 1
        """,
    )
    suspend fun chunkNameForMessage(messageId: Long): String?

    /** One effective chunk wire name + its carrying message (see [chunkNamesForConversation]). */
    data class ChunkNameRow(val messageId: Long, val name: String?)

    /**
     * Every effective chunk wire name in a conversation, with
     * the carrying message id — the mirror counts distinct
     * part indices from this so an incomplete/duplicate chunk
     * never inflates unread or preview (2026-12-08: 19 paperclip
     * unreads from one incomplete transfer).
     */
    @Query(
        """
        SELECT a.message_id AS messageId, COALESCE(k.name, a.file_name) AS name
        FROM attachments a
        JOIN messages m ON m.id = a.message_id
        LEFT JOIN e2e_media_keys k
          ON a.file_name LIKE 'relay-media-%.bin'
         AND k.file_id = substr(a.file_name, 13, 16)
        WHERE m.conversation_id = :conversationId
          AND (
            COALESCE(k.name, a.file_name) LIKE 'relay-media-%.part'
            OR COALESCE(k.name, a.file_name) LIKE 'relay-sticker-%.part'
            OR COALESCE(k.name, a.file_name) LIKE 'relay-sticker-pack-%.zippart'
          )
        """,
    )
    suspend fun chunkNamesForConversation(conversationId: Long): List<ChunkNameRow>

    /**
     * Preview anchoring — the earliest message date among one
     * chunked transfer's rows in a conversation: the visible
     * bubble sits at its first chunk, so later chunks (dispatched
     * or arriving minutes later, after newer texts) must not
     * re-date the conversation preview. [transferId] is hex, so
     * the LIKE pattern carries no wildcards of its own.
     */
    @Query(
        """
        SELECT MIN(m.date) FROM messages m
        JOIN attachments a ON a.message_id = m.id
        LEFT JOIN e2e_media_keys k
          ON a.file_name LIKE 'relay-media-%.bin'
         AND k.file_id = substr(a.file_name, 13, 16)
        WHERE m.conversation_id = :conversationId
          AND COALESCE(k.name, a.file_name) LIKE '%-' || :transferId || '-%'
        """,
    )
    suspend fun earliestChunkTransferDate(conversationId: Long, transferId: String): Long?

    /** One chunk row of a transfer, either direction (see below). */
    data class ChunkTransferRow(
        val messageId: Long,
        val conversationId: Long,
        val address: String,
        val direction: Int,
        val fileName: String?,
    )

    /**
     * Every row of chunked transfer [transferId], either
     * direction — the peer-cancel handler resolves the transfer
     * from its id alone (no leader row is named on the wire),
     * validates it against the sender, then deletes it whole.
     * [transferId] is hex, so the LIKE pattern carries no
     * wildcards of its own; the caller re-parses each effective
     * name and keeps only exact transfer-id matches.
     */
    @Query(
        """
        SELECT a.message_id AS messageId,
               m.conversation_id AS conversationId,
               m.address AS address,
               m.direction AS direction,
               COALESCE(k.name, a.file_name) AS fileName
        FROM attachments a
        JOIN messages m ON m.id = a.message_id
        LEFT JOIN e2e_media_keys k
          ON a.file_name LIKE 'relay-media-%.bin'
         AND k.file_id = substr(a.file_name, 13, 16)
        WHERE COALESCE(k.name, a.file_name) LIKE '%-' || :transferId || '-%'
        ORDER BY m.date ASC, m.id ASC
        """,
    )
    suspend fun findChunkTransferRows(transferId: String): List<ChunkTransferRow>
}
