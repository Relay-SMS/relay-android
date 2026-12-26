/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.db.dao.E2eMediaKeyDao
import com.relay.sms.data.local.db.entity.E2eMediaKeyEntity
import com.relay.sms.domain.purge.MS_PER_DAY
import com.relay.sms.e2e.E2eMediaKeyMessage.MediaKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 48 — the received-media-key store: the thin repository seam
 * over [E2eMediaKeyDao], mirroring [E2ePeerRepository] /
 * [E2eFragmentStore]. A key message can arrive BEFORE its MMS part
 * (SMS and MMS deliver independently), so the receiver stores the
 * key here and the part decrypts when it lands — or the part waits
 * pending until the key arrives.
 *
 * The store maps between the wire/domain [MediaKey] and the Room
 * entity at this boundary, so no caller touches entity field
 * names. Key bytes are base64 in the table (SQLCipher encrypts
 * the whole database at rest — no extra pickle wrap, per the
 * entity's KDoc).
 *
 * Key lifecycle (design §3, round-48 plan §4.5):
 * - Insert is IGNORE — first key wins: a re-sent key message for
 *   the same file id must not overwrite the first key, which is
 *   the one the ciphertext part was encrypted under.
 * - Keys are NOT deleted after a decrypt: decrypt-on-view needs
 *   the key for every view (thread, gallery, desktop sync), so
 *   the row lives as long as the message does. (The DAO KDoc's
 *   "deleted once decrypted" describes a decrypt-on-arrival flow
 *   the receiver does not implement — ciphertext stays at rest.)
 * - Keys DO expire when orphaned: the prune drops rows older than
 *   [MEDIA_KEY_TTL_MS] whose MMS part never arrived (no attachment
 *   carries the relay-media filename), and then fails the pending
 *   messages left without a key. A key for an existing message is
 *   kept indefinitely. A key that arrives after its message was
 *   failed does not resurrect it.
 *
 * [keyArrivals] is the live signal for the sync engine: the
 * desktop withholds a pending message until its key lands, and
 * the engine re-pushes the conversation on each arrival (the
 * message table itself never changes on a key arrival — except
 * the round-71 caption restore, which writes a decrypted
 * caption into the message body when one exists — so the
 * conversation watch would not fire on its own for a
 * caption-less arrival). `replay = 1`
 * closes the race between the snapshot read and the collector
 * start — a redundant re-push is a no-op at the source (the
 * message is no longer withheld). The thread UI does NOT use
 * this flow: it collects [observe] per file (a Room Flow, the
 * source of truth for the pending → decryptable flip).
 */
@Singleton
class E2eMediaKeyStore @Inject constructor(
    private val dao: E2eMediaKeyDao,
) {

    private val _keyArrivals = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 64)

    /**
     * Process-wide cache of known original file names, by file
     * id. Names never change (first key wins), so a name read
     * once can seed the next thread open synchronously —
     * without it, classification started from an empty map on
     * every open and each encrypted HD chunk flashed its grey
     * receiving card before the transfer card claimed it
     * (Kristin 2026-12-07). Only names are cached, never key
     * bytes; an absent entry means "not read yet or no key",
     * never "no key".
     */
    private val cachedNames = java.util.concurrent.ConcurrentHashMap<String, String>()

    private class PendingTransfer(
        val master: ByteArray,
        var claimed: Boolean,
        var sent: Boolean,
    )

    /**
     * Masters minted this process, keyed by recipient-scoped
     * stored transfer id. [PendingTransfer.claimed] reserves the
     * one envelope inside a multi-chunk prepare batch;
     * [PendingTransfer.sent] flips when a derived row is retained
     * after the envelope send (gates retain in send order, so a
     * suppressed chunk is only retained after its envelope went).
     */
    private val pendingTransfers = java.util.concurrent.ConcurrentHashMap<String, PendingTransfer>()

    /** Known original names for [fileIds], synchronously; absent = unknown. */
    fun cachedNames(fileIds: List<String>): Map<String, String?> =
        fileIds.mapNotNull { fileId -> cachedNames[fileId]?.let { fileId to it } }
            .toMap()

    /** The file ids of newly stored keys, in arrival order. */
    val keyArrivals: Flow<String> = _keyArrivals.asSharedFlow()

    /**
     * Stores a received key. Returns true when the row was
     * inserted, false when a key for this file id already
     * existed (first key wins — the duplicate is dropped, not
     * an error). A fresh insert emits on [keyArrivals].
     */
    suspend fun store(key: MediaKey, now: Long = System.currentTimeMillis()): Boolean =
        insert(key, now, emitArrival = true)

    /**
     * Round 67 — stores a key WE sent, retained at send time
     * ([E2eMediaGateImpl] for 1:1 sends,
     * [E2eGroupSessionManager] for group sends since round 72)
     * so a later MEDIA_KEY_REQUEST from the receiver can be
     * answered with the SAME key (same id). Same row, same
     * first-wins rule as [store] — but it does NOT emit on [keyArrivals]: nothing local flips on a
     * sent key (our own parts are never relay-media named
     * locally, and the thread renders from the plaintext
     * original), so no re-push and no pending → decryptable
     * flip must fire. The row is read only by the request
     * responder ([E2eMediaKeyRequester]) and by the prune,
     * which treats it as orphaned after 24 h (no local
     * attachment carries the name) — the same lifetime as the
     * receiver's pending window, so a key that outlives it
     * could never be asked for anyway.
     */
    suspend fun storeSent(key: MediaKey, now: Long = System.currentTimeMillis()): Boolean =
        insert(key, now, emitArrival = false)

    private suspend fun insert(key: MediaKey, now: Long, emitArrival: Boolean): Boolean {
        val inserted = dao.insert(
            E2eMediaKeyEntity(
                fileId = key.id,
                keyB64 = Base64.getEncoder().encodeToString(key.key),
                mime = key.mime,
                size = key.sizeBytes,
                sha256 = key.sha256Hex,
                name = key.fileName,
                // Round 69 — the encrypted caption rides the key
                // row, so it waits for its MMS part (or the
                // thread) exactly like the key itself — and a
                // re-sent key ([E2eMediaKeyRequester] re-encodes
                // the stored row) still carries it.
                captionB64 = key.captionB64,
                e2eMessageId = key.messageId,
                thumbB64 = key.thumbB64,
                transferId = key.transferId,
                chunkIndex = key.chunkIndex,
                chunkTotal = key.chunkTotal,
                transferMasterB64 = key.transferMaster?.let {
                    Base64.getEncoder().encodeToString(it)
                },
                receivedAt = now,
            ),
        ) != -1L
        if (inserted) key.fileName?.let { cachedNames[key.id] = it }
        if (inserted && emitArrival) _keyArrivals.tryEmit(key.id)
        if (key.transferId != null && key.transferMaster != null) {
            synchronized(pendingTransfers) {
                pendingTransfers[key.transferId]?.let {
                    it.claimed = true
                    it.sent = true
                }
            }
        }
        return inserted
    }

    /**
     * Transfer context for one chunk send, or null for the
     * per-chunk v1 path (not a chunk, or peer not capable).
     * First chunk (or first after the retained row pruned)
     * mints a master and sends the one envelope; later chunks
     * reuse it and send no key message.
     */
    suspend fun transferContext(
        chunk: TransferChunk?,
        capable: Boolean,
        scope: String = "",
        slim: Boolean = false,
    ): TransferContext? {
        if (chunk == null || !capable || chunk.total < 2) return null
        // Recipient scope matters: the same chunked file forwarded
        // to a second peer (or a group whose membership changed)
        // needs its own envelope — and its own master, so derived
        // part ids differ per recipient. Only a hash of the scope
        // is stored, before a unit separator; the wire identity
        // after it is unchanged (see wireTransferId).
        val scopeHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(scope.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val storageId = "$scopeHash\u001f${chunk.transferId}"
        transferLeader(storageId)?.transferMaster?.let { master ->
            synchronized(pendingTransfers) {
                pendingTransfers.putIfAbsent(
                    storageId,
                    PendingTransfer(master, claimed = true, sent = true),
                )
            }
            return TransferContext(chunk, master, sendEnvelope = false, storageId)
        }
        return synchronized(pendingTransfers) {
            val existing = pendingTransfers[storageId]
            if (existing != null) {
                val send = !existing.sent && !existing.claimed
                if (send) existing.claimed = true
                TransferContext(chunk, existing.master, send, storageId)
            } else {
                // A slim-eligible transfer mints a 16-byte
                // master so the v8 envelope fits one SMS
                // segment after Olm CBC padding; every other
                // transfer keeps the 32-byte master the
                // v6/JSON envelopes carry. An existing
                // pending/stored master is reused as-is, so
                // later chunks and re-sends never switch.
                val master = if (slim) {
                    ByteArray(SLIM_MASTER_BYTES).also {
                        java.security.SecureRandom().nextBytes(it)
                    }
                } else {
                    E2eMediaKeyMessage.generateKey()
                }
                pendingTransfers[storageId] =
                    PendingTransfer(master, claimed = true, sent = false)
                TransferContext(chunk, master, sendEnvelope = true, storageId)
            }
        }
    }

    /**
     * Releases a claimed-but-unsent envelope after a failed
     * prepare/send, so a retry in this process sends it. A sent
     * envelope stays sent.
     */
    fun releaseTransferClaim(storageTransferId: String?) {
        if (storageTransferId == null) return
        synchronized(pendingTransfers) {
            pendingTransfers[storageTransferId]?.let {
                if (!it.sent) it.claimed = false
            }
        }
    }

    /** Leader row for a transfer (master secret), or null. */
    suspend fun transferLeader(transferId: String): MediaKey? =
        dao.findTransferLeader(transferId)?.toMediaKey()

    /** Every derived key stored for one transfer. */
    suspend fun keysForTransfer(transferId: String): List<MediaKey> =
        dao.findByTransferId(transferId).mapNotNull { it.toMediaKey() }

    /** The stored key for one file id, or null when no key arrived yet. */
    suspend fun get(fileId: String): MediaKey? = dao.findByFileId(fileId)?.toMediaKey()

    /**
     * Live view of one file's key row (null = no key yet). The
     * thread UI collects it: a pending part flips to decryptable
     * the moment its key arrives, without reopening the thread.
     */
    fun observe(fileId: String): Flow<MediaKey?> =
        dao.observeByFileId(fileId).map { it?.toMediaKey() }

    /**
     * Live original file names for several files at once, keyed
     * by file id (absent = no key yet, null value = the sender
     * sent no name). Names only — no key bytes leave the store
     * for the thread's sticker-pack transfer detection.
     */
    fun observeNames(fileIds: List<String>): Flow<Map<String, String?>> =
        if (fileIds.isEmpty()) {
            kotlinx.coroutines.flow.flowOf(emptyMap())
        } else {
            // Batched under SQLite's bound-variable limit: a long
            // thread can carry more encrypted parts than one IN
            // list may name.
            val batches = fileIds.chunked(OBSERVE_NAMES_BATCH)
            kotlinx.coroutines.flow.combine(
                batches.map { batch -> dao.observeByFileIds(batch) },
            ) { rowsByBatch ->
                rowsByBatch.flatMap { it }.associate { it.fileId to it.name }
                    .also { names ->
                        names.forEach { (fileId, name) ->
                            if (name != null) cachedNames[fileId] = name
                        }
                    }
            }
        }

    /** One-shot [observeNames], for the chunk notification gate. */
    suspend fun namesFor(fileIds: List<String>): Map<String, String?> =
        fileIds.chunked(OBSERVE_NAMES_BATCH).flatMap { batch ->
            dao.findByFileIds(batch)
        }.associate { it.fileId to it.name }
            .also { names ->
                names.forEach { (fileId, name) ->
                    if (name != null) cachedNames[fileId] = name
                }
            }

    /**
     * File ids of keys older than [cutoff] (epoch ms) — the prune
     * checks each for an orphaned part before deleting it.
     */
    suspend fun listFileIdsOlderThan(cutoff: Long): List<String> =
        dao.findFileIdsOlderThan(cutoff)

    /** Deletes one key row (its message was deleted — the key has served). */
    suspend fun delete(fileId: String) {
        cachedNames.remove(fileId)
        dao.deleteByFileId(fileId)
    }

    /** Every key naming one message UUID (media delete target expansion). */
    suspend fun keysForMessageId(e2eMessageId: String): List<MediaKey> =
        dao.findByE2eMessageId(e2eMessageId).mapNotNull { it.toMediaKey() }

    /** Drops every key naming one message UUID (its message was deleted). */
    suspend fun deleteForMessageId(e2eMessageId: String) {
        keysForMessageId(e2eMessageId).forEach { cachedNames.remove(it.id) }
        dao.deleteByE2eMessageId(e2eMessageId)
    }

    companion object {
        /** A media key for a message that never arrived (orphaned) expires after 24 hours. */
        const val MEDIA_KEY_TTL_MS: Long = MS_PER_DAY

        /** File ids per [observeNames] query (SQLite variable limit headroom). */
        private const val OBSERVE_NAMES_BATCH = 400
    }
}

/**
 * Entity → domain key. Defensive: a row whose base64 does not
 * decode to 16 or 32 bytes reads as no key — stored rows are
 * written from validated [MediaKey]s, so this only fires on a
 * corrupt database, never on a live key.
 */
private fun E2eMediaKeyEntity.toMediaKey(): MediaKey? {
    val keyBytes = runCatching { Base64.getDecoder().decode(keyB64) }.getOrNull()
        ?.takeIf {
            it.size == E2eMediaKeyMessage.KEY_BYTES ||
                it.size == E2eMediaKeyMessage.SHORT_KEY_BYTES
        } ?: return null
    return runCatching {
        MediaKey(
            id = fileId,
            key = keyBytes,
            mime = mime,
            sizeBytes = size,
            sha256Hex = sha256,
            fileName = name,
            captionB64 = captionB64,
            thumbB64 = thumbB64,
            messageId = e2eMessageId,
            transferId = transferId,
            chunkIndex = chunkIndex,
            chunkTotal = chunkTotal,
            transferMaster = transferMasterB64?.let {
                runCatching { Base64.getDecoder().decode(it) }.getOrNull()
                    ?.takeIf { bytes ->
                        bytes.size == E2eMediaKeyMessage.KEY_BYTES ||
                            bytes.size == E2eMediaKeyMessage.SHORT_KEY_BYTES
                    }
            },
        )
    }.getOrNull()
}
