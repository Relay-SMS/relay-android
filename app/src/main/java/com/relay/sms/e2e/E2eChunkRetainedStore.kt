/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One retained outgoing chunked transfer: the source bytes the
 * sender keeps so a peer's missing-chunk request (or a manual
 * retry) can re-send only the lost indices under the same
 * transfer id, instead of a whole fresh transfer. [file] holds
 * the plaintext source (`chunked_retained/<tid>.<ext>` in
 * filesDir — app-private storage, like the sender preview copy
 * in cacheDir, but durable: cache can be cleared by the system
 * exactly when a stalled transfer needs its retry).
 */
data class RetainedChunkTransfer(
    val transferId: String,
    /** [E2eChunkRequest.KIND_MEDIA] / [E2eChunkRequest.KIND_STICKER]. */
    val kind: String,
    val extension: String,
    val total: Int,
    /** The peer address(es) the transfer was sent to, raw form. */
    val addresses: List<String>,
    val conversationId: Long?,
    val createdAt: Long,
    val file: File,
)

/**
 * Sender retention for chunked transfers. On dispatch the source
 * bytes are retained under `filesDir/chunked_retained/` with a
 * `<tid>.meta` sidecar (peer addresses, kind, extension, chunk
 * total, conversation id, creation time); the chunk files
 * themselves are still deleted after dispatch, and the cacheDir
 * preview copy remains the fallback for transfers sent before
 * retention existed.
 *
 * Retention is bounded: entries older than [TTL_MS] (7 days —
 * past that the receiver's incomplete card has long expired) are
 * pruned, and the total retained size is capped at
 * [MAX_RETAINED_BYTES] with oldest-first eviction. Pruning runs
 * on every write, so no scheduler is needed; [get] also refuses
 * (and deletes) an expired entry, so a request arriving after a
 * quiet week cannot resurrect one.
 *
 * Every operation is best-effort and never throws: retention
 * must not fail a send that would otherwise go out.
 */
@Singleton
class E2eChunkRetainedStore internal constructor(
    private val root: File,
    private val maxBytes: Long,
    private val ttlMs: Long,
) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        File(context.filesDir, DIR_NAME),
        MAX_RETAINED_BYTES,
        TTL_MS,
    )

    internal constructor(root: File) : this(root, MAX_RETAINED_BYTES, TTL_MS)

    // Guards every file operation (see LOCK): dispatch, retry
    // and the request responder can run on different threads,
    // and a prune racing a read must not hand back a
    // half-deleted entry. Operations are short (one file write
    // at most).

    /**
     * Retains [bytes] as the source of transfer [transferId],
     * then prunes expired / over-cap entries. Returns false
     * (retaining nothing) on invalid input or an I/O failure —
     * the send itself is unaffected either way.
     */
    fun retain(
        transferId: String,
        kind: String,
        extension: String,
        bytes: ByteArray,
        addresses: List<String>,
        total: Int,
        conversationId: Long?,
        now: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(LOCK) {
        runCatching {
            val tid = transferId.lowercase()
            val ext = extension.lowercase()
            require(TID_PATTERN.matches(tid)) { "bad transfer id" }
            require(EXT_PATTERN.matches(ext)) { "bad extension" }
            require(kind in KINDS) { "bad kind" }
            require(total in 1..MAX_TOTAL) { "bad total" }
            require(bytes.isNotEmpty() && addresses.isNotEmpty()) { "empty retain" }
            root.mkdirs()
            writeAtomically(File(root, "$tid.$ext"), bytes)
            val meta = buildString {
                appendLine("kind=$kind")
                appendLine("ext=$ext")
                appendLine("total=$total")
                appendLine("createdAt=$now")
                appendLine("conversationId=${conversationId ?: ""}")
                appendLine("addresses=${addresses.joinToString(";")}")
            }
            writeAtomically(File(root, "$tid.meta"), meta.toByteArray(Charsets.UTF_8))
            pruneLocked(now)
            true
        }.onFailure { Timber.w(it, "E2E: chunk retention failed") }
            .getOrDefault(false)
    }

    /**
     * HD-send recovery for linked devices — retains ONE chunk
     * part as it passes through the hub (a tablet chunk send
     * uploads each chunk MMS separately; the hub, not the
     * tablet, holds the pairwise session the peer's
     * missing-chunk request arrives on). Parts assemble into
     * the retained source when the last index lands, after
     * which this is indistinguishable from a phone-origin
     * retention. Until then [partBytes] serves the parts the
     * hub actually received; an index that never reached the
     * hub cannot be re-sent from here (the linked device must
     * re-send it). Best-effort, never throws.
     */
    fun retainPart(
        transferId: String,
        kind: String,
        extension: String,
        index: Int,
        total: Int,
        bytes: ByteArray,
        addresses: List<String>,
        conversationId: Long?,
        now: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(LOCK) {
        runCatching {
            val tid = transferId.lowercase()
            val ext = extension.lowercase()
            require(TID_PATTERN.matches(tid)) { "bad transfer id" }
            require(EXT_PATTERN.matches(ext)) { "bad extension" }
            require(kind in KINDS) { "bad kind" }
            require(total in 1..MAX_TOTAL && index in 1..total) { "bad index" }
            require(bytes.isNotEmpty() && addresses.isNotEmpty()) { "empty part" }
            root.mkdirs()
            // First part writes the metadata; later parts keep
            // the original createdAt (retention age is the
            // transfer's, not the last part's).
            if (readMeta(tid) == null) {
                val meta = buildString {
                    appendLine("kind=$kind")
                    appendLine("ext=$ext")
                    appendLine("total=$total")
                    appendLine("createdAt=$now")
                    appendLine("conversationId=${conversationId ?: ""}")
                    appendLine("addresses=${addresses.joinToString(";")}")
                }
                writeAtomically(File(root, "$tid.meta"), meta.toByteArray(Charsets.UTF_8))
            }
            writeAtomically(File(root, "$tid.part-$index"), bytes)
            val parts = (1..total).map { File(root, "$tid.part-$it") }
            if (parts.all { it.isFile && it.length() > 0L }) {
                val assembled = parts.fold(ByteArray(0)) { acc, part ->
                    acc + part.readBytes()
                }
                writeAtomically(File(root, "$tid.$ext"), assembled)
                parts.forEach { runCatching { it.delete() } }
            }
            pruneLocked(now)
            true
        }.onFailure { Timber.w(it, "E2E: chunk part retention failed") }
            .getOrDefault(false)
    }

    /** One retained part's bytes, or null when the hub never got it. */
    fun partBytes(transferId: String, index: Int): ByteArray? = synchronized(LOCK) {
        runCatching {
            val tid = transferId.lowercase()
            if (!TID_PATTERN.matches(tid)) return@runCatching null
            File(root, "$tid.part-$index")
                .takeIf { it.isFile && it.length() > 0L }
                ?.readBytes()
        }.getOrNull()
    }

    /**
     * The retained metadata even when the source has not fully
     * assembled yet (linked-device parts still arriving), or
     * null when absent/expired. [get] stays the assembled-only
     * read; the resender uses this to serve individual parts.
     */
    fun getMeta(
        transferId: String,
        now: Long = System.currentTimeMillis(),
    ): RetainedChunkTransfer? = synchronized(LOCK) {
        runCatching {
            val tid = transferId.lowercase()
            if (!TID_PATTERN.matches(tid)) return@runCatching null
            val retained = readMeta(tid) ?: return@runCatching null
            if (now - retained.createdAt > ttlMs) {
                deleteLocked(tid)
                null
            } else {
                retained
            }
        }.getOrNull()
    }

    /**
     * The retained transfer [transferId], or null when absent,
     * expired (deleted on the spot), or its metadata is corrupt
     * / inconsistent with the payload file.
     */
    fun get(
        transferId: String,
        now: Long = System.currentTimeMillis(),
    ): RetainedChunkTransfer? = synchronized(LOCK) {
        runCatching {
            val tid = transferId.lowercase()
            if (!TID_PATTERN.matches(tid)) return@runCatching null
            val retained = readMeta(tid) ?: return@runCatching null
            when {
                now - retained.createdAt > ttlMs -> {
                    deleteLocked(tid)
                    null
                }
                !retained.file.isFile || retained.file.length() == 0L -> null
                else -> retained
            }
        }.onFailure { Timber.w(it, "E2E: retained chunk read failed") }
            .getOrNull()
    }

    /** Drops one retained transfer (payload + metadata). */
    fun delete(transferId: String) {
        synchronized(LOCK) { deleteLocked(transferId.lowercase()) }
    }

    /** Prunes expired entries and evicts oldest-first over the size cap. */
    fun prune(now: Long = System.currentTimeMillis()) {
        synchronized(LOCK) {
            runCatching { pruneLocked(now) }
                .onFailure { Timber.w(it, "E2E: retained chunk prune failed") }
        }
    }

    private fun readMeta(tid: String): RetainedChunkTransfer? {
        val metaFile = File(root, "$tid.meta")
        val fields = if (metaFile.isFile) {
            metaFile.readLines(Charsets.UTF_8).mapNotNull { line ->
                val eq = line.indexOf('=')
                if (eq <= 0) {
                    null
                } else {
                    line.substring(0, eq) to line.substring(eq + 1)
                }
            }.toMap()
        } else {
            emptyMap()
        }
        val kind = fields["kind"]?.takeIf { it in KINDS }
        val ext = fields["ext"]?.lowercase()?.takeIf { EXT_PATTERN.matches(it) }
        val total = fields["total"]?.toIntOrNull()?.takeIf { it in 1..MAX_TOTAL }
        val createdAt = fields["createdAt"]?.toLongOrNull()
        val addresses = fields["addresses"]
            ?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
        // Any missing/invalid field reads as no retained
        // transfer (corrupt metadata must not resurrect one).
        return runCatching {
            RetainedChunkTransfer(
                transferId = tid,
                kind = requireNotNull(kind),
                extension = requireNotNull(ext),
                total = requireNotNull(total),
                addresses = requireNotNull(addresses),
                conversationId = fields["conversationId"]?.toLongOrNull(),
                createdAt = requireNotNull(createdAt),
                file = File(root, "$tid.$ext"),
            )
        }.getOrNull()
    }

    private fun pruneLocked(now: Long) {
        val groups = root.listFiles()?.groupBy { it.name.substringBefore('.') }
            ?: return
        // One entry per transfer id: its files, its age (metadata
        // creation time, file mtime for orphans), its payload size.
        val entries = groups.entries.mapNotNull { (tid, files) ->
            if (!TID_PATTERN.matches(tid)) return@mapNotNull null
            val createdAt = readMeta(tid)?.createdAt
                ?: files.minOf { it.lastModified() }
            val size = files.filter { !it.name.endsWith(".meta") }
                .sumOf { it.length() }
            Triple(tid, createdAt, size)
        }.sortedBy { it.second }
        var totalBytes = entries.sumOf { it.third }
        for ((tid, createdAt, size) in entries) {
            val expired = now - createdAt > ttlMs
            if (expired || totalBytes > maxBytes) {
                deleteLocked(tid)
                totalBytes -= size
            }
        }
    }

    private fun deleteLocked(tid: String) {
        if (!TID_PATTERN.matches(tid)) return
        root.listFiles()
            ?.filter { it.name.substringBefore('.') == tid }
            ?.forEach { runCatching { it.delete() } }
    }

    private fun writeAtomically(out: File, bytes: ByteArray) {
        val tmp = File(root, "${out.name}.tmp")
        tmp.outputStream().use { it.write(bytes) }
        if (!tmp.renameTo(out)) {
            tmp.copyTo(out, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        // Shared across instances: the thread ViewModel builds
        // its own store (its constructor is at the parameter
        // limit) while the responder uses the injected
        // singleton — both must serialize on the same lock.
        private val LOCK = Any()

        /** Retention directory under filesDir. */
        const val DIR_NAME: String = "chunked_retained"

        /** Retained sources live at most 7 days. */
        const val TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

        /** Total retained size cap; oldest entries evict first. */
        const val MAX_RETAINED_BYTES: Long = 256L * 1024 * 1024

        /** Largest chunk total any kind allows (video / pack cap). */
        private const val MAX_TOTAL: Int = 64

        private val KINDS = setOf(
            E2eChunkRequest.KIND_MEDIA,
            E2eChunkRequest.KIND_STICKER,
            E2eChunkRequest.KIND_PACK,
        )
        private val TID_PATTERN = Regex("[0-9a-f]{16,64}")
        private val EXT_PATTERN = Regex("[a-z0-9]{2,5}")
    }
}
