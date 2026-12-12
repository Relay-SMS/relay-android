/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.repository

import androidx.room.withTransaction
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.AppDatabase
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.sms.canonicalTelephonyUri
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.sync.DuplicateDeletionSink
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Duplicate-message heal (2026-12-12): a standard group thread
 * showed local-only duplicates — two texts plus a blank GIF
 * copy — after a recent APK / re-import, while the partner's
 * phone showed none. The mechanism: Relay's own outgoing row
 * (group echo / group MMS) carries no `telephony_uri`, so when
 * a resync/re-import re-reads the system store, the provider
 * copy inserts as a second bubble. The MMS import already
 * adopted the URI when `mms_system_id` matched, but (a) delta
 * syncs never re-scan rows past the cursor, so duplicates
 * already created were never healed, (b) an outgoing MMS whose
 * system writeback never stamped `mms_system_id` had no
 * identity to match on, and (c) group-SMS per-recipient sent
 * rows re-imported beside the group echo.
 *
 * This pass runs at the end of every telephony sync and removes
 * only PROVEN duplicates ([DuplicatePairing]): exact system
 * identity, or an exact body+date+address match against the
 * group echo, or a unique outgoing-MMS content match. The
 * original row always wins — its status, attachments and
 * reactions stay; a reaction/star/read flag that only the echo
 * carries is merged onto it, attachments are reparented when
 * the original has none, and reply targets pointing at the
 * echo are repointed. Removed rows are reported through
 * [DuplicateDeletionSink] so linked devices drop their copy
 * too (broadcast + hub tombstone), instead of keeping the
 * duplicate forever.
 */
@Singleton
class DuplicateMessageHealer @Inject constructor(
    private val database: AppDatabase,
    private val messageDao: MessageDao,
    private val attachmentDao: AttachmentDao,
    private val deletionSink: DuplicateDeletionSink = DuplicateDeletionSink.NoOp,
) {

    /**
     * One heal pass. Returns how many echo rows were removed.
     * Never throws into the sync: a failed pass retries at the
     * next sync, and the duplicates it missed stay visible
     * rather than risking a wrong delete.
     */
    suspend fun heal(): Int {
        val deleted = runCatching { healOnce() }
            .onFailure { Timber.w(it, "DuplicateMessageHealer: pass failed") }
            .getOrDefault(emptyList())
        if (deleted.isNotEmpty()) {
            Timber.i("DuplicateMessageHealer: removed %d duplicate echo(es)", deleted.size)
            runCatching { deletionSink.onDuplicatesDeleted(deleted) }
                .onFailure { Timber.w(it, "DuplicateMessageHealer: deletion sink failed") }
        }
        return deleted.size
    }

    private suspend fun healOnce(): List<Pair<Long, Long>> {
        val candidates = messageDao.duplicateHealCandidates()
        if (candidates.size < 2) return emptyList()
        val mmsIds = candidates
            .filter { it.type == MessageType.MMS }
            .map { it.id }
        val attachmentMimes = if (mmsIds.isEmpty()) {
            emptyMap()
        } else {
            attachmentDao.findForMessages(mmsIds)
                .groupBy({ it.messageId }, { it.mimeType })
        }
        val pairs = DuplicatePairing.find(candidates, attachmentMimes)
        if (pairs.isEmpty()) return emptyList()
        val deleted = ArrayList<Pair<Long, Long>>(pairs.size)
        database.withTransaction {
            for ((keeper, echo) in pairs) {
                mergeEchoIntoKeeper(keeper, echo)
                deleted += echo.id to echo.conversationId
            }
        }
        return deleted
    }

    /**
     * Removes [echo], keeping [keeper] as the one true row:
     * merges the echo-only reaction/star/read state, reparents
     * attachments when the keeper has none, repoints replies,
     * then adopts the echo's system identity onto the keeper
     * (so the next import dedupes by URI instead of recreating
     * the echo).
     */
    private suspend fun mergeEchoIntoKeeper(keeper: MessageEntity, echo: MessageEntity) {
        val merged = keeper.copy(
            reactionEmoji = keeper.reactionEmoji ?: echo.reactionEmoji,
            reactionByAddress = if (keeper.reactionEmoji != null) {
                keeper.reactionByAddress
            } else {
                echo.reactionByAddress
            },
            reactionIsOwn = if (keeper.reactionEmoji != null) {
                keeper.reactionIsOwn
            } else {
                echo.reactionIsOwn
            },
            starred = keeper.starred || echo.starred,
            read = keeper.read || echo.read,
        )
        if (merged != keeper) messageDao.update(merged)
        if (keeper.attachmentsCount == 0 && echo.attachmentsCount > 0) {
            val echoAttachments = attachmentDao.findForMessage(echo.id)
            for (attachment in echoAttachments) {
                attachmentDao.update(attachment.copy(messageId = keeper.id))
            }
            if (echoAttachments.isNotEmpty()) {
                messageDao.setAttachmentsCount(keeper.id, echoAttachments.size)
            }
        }
        messageDao.repointReplyTargets(echo.id, keeper.id)
        messageDao.delete(echo.id)
        // Adopt the system identity AFTER the echo is gone, so
        // the UNIQUE telephony_uri index never sees both rows.
        val echoUri = echo.telephonyUri
        if (keeper.telephonyUri == null && echoUri != null) {
            messageDao.setTelephonyUri(keeper.id, canonicalTelephonyUri(echoUri))
        }
        val systemId = echo.mmsSystemId
            ?: echoUri?.removePrefix("content://mms/")?.toLongOrNull()
        if (keeper.mmsSystemId == null && systemId != null &&
            keeper.type == MessageType.MMS
        ) {
            messageDao.setMmsSystemId(keeper.id, systemId)
        }
    }
}

/**
 * The pairing rules, pure so they are unit-testable without a
 * database. Every rule requires the same conversation (a copy
 * in the Vault and one outside it are never merged — which
 * visibility survives is not ours to guess) and visible rows.
 * A row is deleted at most once; a keeper may absorb several
 * echoes only under the group-SMS rule (one sent row per
 * recipient).
 */
internal object DuplicatePairing {

    fun find(
        rows: List<MessageEntity>,
        attachmentMimes: Map<Long, List<String>>,
    ): List<Pair<MessageEntity, MessageEntity>> {
        val visible = rows.filter { !it.hidden }
        val pairs = ArrayList<Pair<MessageEntity, MessageEntity>>()
        val deletedIds = HashSet<Long>()
        fun add(keeper: MessageEntity, echo: MessageEntity) {
            if (keeper.id != echo.id && deletedIds.add(echo.id)) {
                pairs += keeper to echo
            }
        }
        addMmsSystemIdPairs(visible, ::add)
        addSmsUriFormPairs(visible, deletedIds, ::add)
        addGroupEchoPairs(visible, deletedIds, ::add)
        addOutgoingMmsContentPairs(visible, attachmentMimes, deletedIds, ::add)
        return pairs
    }

    /** Exact identity: local row stamped with the system MMS id, echo carrying its URI. */
    private fun addMmsSystemIdPairs(
        rows: List<MessageEntity>,
        add: (MessageEntity, MessageEntity) -> Unit,
    ) {
        val echoByUri = rows
            .filter { it.telephonyUri?.startsWith("content://mms/") == true }
            .associateBy { it.telephonyUri }
        rows.forEach { keeper ->
            val echo = keeper.mmsSystemId?.let { echoByUri["content://mms/$it"] }
            if (echo != null && echo.conversationId == keeper.conversationId) {
                add(keeper, echo)
            }
        }
    }

    /**
     * Same system SMS under two URI spellings (`content://sms/
     * sent/<id>` vs `content://sms/<id>`), proven identical by
     * body/date/direction/address — the migration 7→8 rule,
     * applied to duplicates created after it.
     */
    private fun addSmsUriFormPairs(
        rows: List<MessageEntity>,
        deletedIds: Set<Long>,
        add: (MessageEntity, MessageEntity) -> Unit,
    ) {
        val byCanonical = rows
            .filter { it.telephonyUri?.startsWith("content://sms/") == true }
            .groupBy { canonicalTelephonyUri(it.telephonyUri!!) }
        for (group in byCanonical.values.filter { it.size >= 2 }) {
            val keeper = group.firstOrNull {
                it.telephonyUri == canonicalTelephonyUri(it.telephonyUri!!)
            }
            if (keeper == null) continue
            for (echo in group) {
                val proven = echo.id != keeper.id &&
                    echo.id !in deletedIds &&
                    echo.conversationId == keeper.conversationId &&
                    echo.body == keeper.body &&
                    echo.date == keeper.date &&
                    echo.direction == keeper.direction &&
                    echo.type == keeper.type &&
                    echo.address.canonicalPhone() == keeper.address.canonicalPhone()
                if (proven) add(keeper, echo)
            }
        }
    }

    /**
     * Group-SMS echo vs per-recipient sent rows: the echo
     * (no URI, `;`-joined member addresses) is the one visible
     * row; each imported sent row for a member, same body and
     * the exact same millisecond (both stamped from the send's
     * `now`), is its duplicate.
     */
    private fun addGroupEchoPairs(
        rows: List<MessageEntity>,
        deletedIds: Set<Long>,
        add: (MessageEntity, MessageEntity) -> Unit,
    ) {
        val echoes = rows.filter {
            it.telephonyUri == null &&
                it.direction == MessageDirection.OUTGOING &&
                it.type == MessageType.SMS &&
                it.body.isNotBlank() &&
                ';' in it.address
        }
        if (echoes.isEmpty()) return
        val imported = rows.filter {
            it.telephonyUri?.startsWith("content://sms/") == true &&
                it.direction == MessageDirection.OUTGOING &&
                it.type == MessageType.SMS
        }
        for (echo in echoes) {
            val members = echo.address.split(';')
                .map { it.trim().canonicalPhone() }
                .toSet()
            for (row in imported) {
                val proven = row.id !in deletedIds &&
                    row.conversationId == echo.conversationId &&
                    row.body == echo.body &&
                    row.date == echo.date &&
                    row.address.canonicalPhone() in members
                if (proven) add(echo, row)
            }
        }
    }

    /**
     * Outgoing MMS whose system writeback never stamped
     * `mms_system_id`: the local row (no URI, no system id) and
     * the imported provider copy match on conversation, body,
     * the provider's second-truncated date, and attachment
     * mime multiset — and the pairing is UNIQUE on both sides,
     * so two GIFs sent in the same second never cross-merge.
     */
    private fun addOutgoingMmsContentPairs(
        rows: List<MessageEntity>,
        attachmentMimes: Map<Long, List<String>>,
        deletedIds: Set<Long>,
        add: (MessageEntity, MessageEntity) -> Unit,
    ) {
        val keepers = rows.filter {
            it.telephonyUri == null &&
                it.mmsSystemId == null &&
                it.direction == MessageDirection.OUTGOING &&
                it.type == MessageType.MMS
        }
        val echoes = rows.filter {
            it.id !in deletedIds &&
                it.telephonyUri?.startsWith("content://mms/") == true &&
                it.direction == MessageDirection.OUTGOING &&
                it.type == MessageType.MMS
        }
        if (keepers.isEmpty() || echoes.isEmpty()) return
        fun matches(keeper: MessageEntity, echo: MessageEntity): Boolean {
            val keeperMimes = attachmentMimes[keeper.id].orEmpty().sorted()
            val echoMimes = attachmentMimes[echo.id].orEmpty().sorted()
            return keeper.conversationId == echo.conversationId &&
                keeper.body == echo.body &&
                echo.date == keeper.date / 1000L * 1000L &&
                keeper.attachmentsCount == echo.attachmentsCount &&
                keeperMimes == echoMimes
        }
        for (echo in echoes) {
            val candidates = keepers.filter { matches(it, echo) }
            if (candidates.size == 1 &&
                echoes.count { matches(candidates.single(), it) } == 1
            ) {
                add(candidates.single(), echo)
            }
        }
    }
}

/**
 * Import-time half of the duplicate heal, kept here (own file)
 * so [ConversationMirror]'s import functions stay under their
 * complexity budget: the local outgoing MMS row an imported
 * provider row should adopt instead of inserting beside, when
 * the system writeback never stamped `mms_system_id`. Proven by
 * body + the provider's second-truncated date + attachment
 * count, unique on the local side. Incoming rows never adopt
 * (their live row carries the URI).
 */
internal suspend fun adoptableOutgoingMms(
    messageDao: MessageDao,
    conversationId: Long,
    direction: MessageDirection,
    textBody: String,
    dateMs: Long,
    attachmentCount: Int,
): MessageEntity? {
    if (direction != MessageDirection.OUTGOING) return null
    val candidates = messageDao.findOutgoingMmsAdoptionCandidates(
        conversationId,
        textBody,
        dateMs,
    ).filter { it.attachmentsCount == attachmentCount }
    return candidates.singleOrNull()
}

/**
 * Whether an imported SMS row is the provider copy of a group
 * echo (same body, exact send millisecond, member address) —
 * the echo already shows it, so the copy must not insert.
 */
internal fun isGroupEchoCopy(
    groupEchoes: List<MessageEntity>,
    direction: MessageDirection,
    body: String,
    date: Long,
    address: String,
): Boolean = direction == MessageDirection.OUTGOING &&
    groupEchoes.any { echo ->
        echo.body == body &&
            echo.date == date &&
            address.canonicalPhone() in
            echo.address.split(';').map { it.trim().canonicalPhone() }
    }

/** [rows] minus the provider copies of [groupEchoes]. */
internal fun withoutGroupEchoCopies(
    rows: List<MessageEntity>,
    groupEchoes: List<MessageEntity>,
): List<MessageEntity> = if (groupEchoes.isEmpty()) {
    rows
} else {
    rows.filterNot { row ->
        isGroupEchoCopy(groupEchoes, row.direction, row.body, row.date, row.address)
    }
}
