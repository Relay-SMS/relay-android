/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import java.io.File

/**
 * E2E edit/delete — the deleted-message tombstone log, one per
 * role:
 *
 *  - On the HUB it records every message deleted through the
 *    sync surface or the phone's own UI (delete-for-me and
 *    delete-for-everyone alike), so a linked device that was
 *    offline at the time learns about the deletion on its next
 *    sync: the engine replays the log as `message_deleted`
 *    frames after the initial stream. Without it, a reconnect
 *    delta (new messages only) would leave the deleted copy on
 *    the linked device forever.
 *  - On a CLIENT it records every `message_deleted` applied, so
 *    a stale batch / `message_new` arriving afterwards cannot
 *    resurrect the row.
 *
 * Hub message ids are Room autoincrement ids and are never
 * reused, so remembering an id forever would be safe — the log
 * is still bounded ([MAX_ENTRIES] newest, [MAX_AGE_MS] old) so
 * it cannot grow without limit; a device offline longer than
 * that reconciles on its next full sync instead (the deleted
 * message is simply absent from the stream).
 *
 * Storage is a plain append-friendly text file in the app's
 * private files dir, one `messageId conversationId deletedAt`
 * line per entry — no schema, no migration. A null [dir] (unit
 * tests, a missing context) keeps the log in memory only. All
 * file access is best-effort: a failed read/write degrades to
 * the in-memory set, never to a crash on a delete path.
 */
class DeletedMessageTombstones(
    private val dir: File?,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val messageId: Long, val conversationId: Long, val deletedAt: Long)

    private val lock = Any()
    private val entries = LinkedHashMap<Long, Entry>()

    /** Records a deletion (idempotent per message id) and persists the log. */
    fun record(messageId: Long, conversationId: Long) {
        synchronized(lock) {
            ensureLoadedLocked()
            entries[messageId] = Entry(messageId, conversationId, nowMs())
            pruneLocked()
            persistLocked()
        }
    }

    /** True when [messageId] was deleted (and is still remembered). */
    fun contains(messageId: Long): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        pruneLocked()
        entries.containsKey(messageId)
    }

    /** The remembered conversation of a deleted message, or null when unknown. */
    fun conversationIdOf(messageId: Long): Long? = synchronized(lock) {
        ensureLoadedLocked()
        pruneLocked()
        entries[messageId]?.conversationId
    }

    /** Every remembered deletion as a wire frame, oldest first. */
    fun frames(): List<SyncProtocol.MessageDeleted> = synchronized(lock) {
        ensureLoadedLocked()
        pruneLocked()
        entries.values.map {
            SyncProtocol.MessageDeleted(
                messageId = it.messageId.toString(),
                conversationId = it.conversationId.toString(),
            )
        }
    }

    /**
     * Merges the on-disk log into memory on EVERY access. Several
     * instances share the one file (the mutation forwarder records
     * peer/phone deletions; the sync source replays them), and a
     * load-once cache made each instance blind to the others'
     * entries — worse, its next [persistLocked] overwrote the file
     * without them, so a peer delete recorded by the forwarder
     * vanished before the source could replay it to a reconnecting
     * desktop/tablet. Merging first makes every writer preserve
     * every other writer's tombstones.
     */
    private fun ensureLoadedLocked() {
        val file = file() ?: return
        runCatching {
            if (!file.isFile) return
            file.forEachLine { line ->
                val parts = line.trim().split(' ')
                if (parts.size == 3) {
                    val messageId = parts[0].toLongOrNull()
                    val conversationId = parts[1].toLongOrNull()
                    val deletedAt = parts[2].toLongOrNull()
                    if (messageId != null && conversationId != null && deletedAt != null) {
                        val existing = entries[messageId]
                        if (existing == null || deletedAt >= existing.deletedAt) {
                            entries[messageId] = Entry(messageId, conversationId, deletedAt)
                        }
                    }
                }
            }
        }
    }

    private fun pruneLocked() {
        val cutoff = nowMs() - MAX_AGE_MS
        entries.values.removeAll { it.deletedAt < cutoff }
        while (entries.size > MAX_ENTRIES) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
    }

    private fun persistLocked() {
        val file = file() ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val text = entries.values.joinToString(separator = "\n", postfix = "\n") {
                "${it.messageId} ${it.conversationId} ${it.deletedAt}"
            }
            file.writeText(text)
        }
    }

    private fun file(): File? = dir?.let { File(it, FILE_NAME) }

    companion object {
        private const val FILE_NAME = "sync_deleted_messages.txt"

        /** Newest deletions remembered; older ones fall off. */
        const val MAX_ENTRIES = 1000

        /** Deletions older than this are forgotten (90 days). */
        const val MAX_AGE_MS = 90L * 24 * 60 * 60 * 1000
    }
}
