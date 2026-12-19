/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Sticker Round B — one session's sticker-pack sync: the live
 * collector that pushes the full pack set on any phone-side
 * pack change, the post-snapshot send, and the pack-file
 * request handler. Tablet pack upload adds the reverse
 * direction to the same engine: an announced pack is planned
 * against the hub store, its files are pulled with the Round
 * B request/chunk frames reversed, verified, and installed;
 * rename / remove / reorder write-backs apply on the hub and
 * answer `action_result`. Every applied change re-broadcasts
 * through each session's collector, so all linked devices
 * converge on the hub's set. One engine per WebSocket
 * session, created by [SyncEngine] alongside the note engine
 * and cancelled when the session ends.
 *
 * Its own file, like [NoteSyncEngine]: the pack surface touches
 * no message-sync state beyond the send lambda, and
 * [SyncEngine] is at its size limits. The chunking mirrors
 * `attachment_chunk` exactly (64 KiB raw slices, base64url,
 * sequential offsets, digest + size on the final chunk, one
 * empty final chunk when the size is an exact multiple) — only
 * the frame type and the pack + file key differ.
 *
 * @param source the pack store, behind the
 * [StickerPackSyncSource] seam.
 * @param parentScope the session's scope; the engine's jobs are
 * children of it, so a dead socket takes the engine with it.
 * @param send carries one outbound text frame to the client.
 */
class StickerPackSyncEngine(
    private val source: StickerPackSyncSource,
    parentScope: CoroutineScope,
    private val send: suspend (String) -> Unit,
) {
    private val engineJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + engineJob)

    private var started = false

    /**
     * In-flight uploads by pack id (this session only; a
     * dropped session abandons them and the device
     * re-announces on reconnect). Guarded by [uploadLock]:
     * chunk frames arrive on the session's frame loop while
     * the install runs in its own job.
     */
    private val pendingUploads = mutableMapOf<String, PendingUpload>()
    private val uploadLock = Any()

    /** One announced pack being pulled: claims, assemblies, verified files. */
    private class PendingUpload(
        val pack: SyncProtocol.SyncedStickerPack,
        /** The user's explicit replace choice rides the announcement. */
        val replaceExisting: Boolean = false,
    ) {
        val assemblies = mutableMapOf<String, MutableList<ByteArray>>()
        val received = mutableMapOf<String, ByteArray>()
        var installing = false
    }

    /** Starts the live collector. Called once, when the session authenticates. Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch { collectStickerPacks() }
        scope.launch { collectStickerRecents() }
    }

    /** Cancels the collector and any in-flight file stream. Called when the session ends. */
    fun stop() {
        engineJob.cancel()
    }

    /**
     * Sends the full pack set after a snapshot. An empty set is
     * a real state (no custom packs on the phone: the receiver
     * clears its phone packs), so the frame always goes out —
     * unlike a failed read, which skips it (an empty set would
     * wrongly clear the receiver's packs) — and the collector
     * sends the set on the next change. A failure here must
     * never fail the message sync.
     */
    suspend fun sendSnapshot() {
        try {
            send(SyncProtocol.encodeStickerPacks(source.stickerPacks()))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "StickerPackSyncEngine: sticker packs unreadable, skipping")
        }
        // The Recently used row rides the same snapshot: the
        // phone's row lands on tablet/desktop at first sync
        // (pre-sync lists carry marker 0 and the hub wins ties).
        try {
            send(SyncProtocol.encodeStickerRecents(source.stickerRecents()))
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "StickerPackSyncEngine: sticker recents unreadable, skipping")
        }
    }

    /**
     * Handles a `sticker_pack_file_request`: streams the file
     * in 64 KiB chunks, or answers `sticker_pack_file_error`.
     * Downloads run concurrently (one job each); chunks for
     * different files interleave on the wire, each tagged with
     * its pack + file. Same shape as the other handlers: starts
     * a job and returns immediately, so a slow read never
     * blocks the frame loop.
     */
    fun onStickerPackFileRequest(request: SyncProtocol.StickerPackFileRequest) {
        scope.launch {
            try {
                runStickerPackFileRequest(request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "StickerPackSyncEngine: pack file request failed")
                runCatching { send(stickerPackFileErrorInternal(request)) }
            }
        }
    }

    /**
     * Tablet pack upload — one `sticker_pack_upload`
     * announcement: plan it against the hub store and either
     * answer the result at once (already present / conflict /
     * invalid) or pull every sticker file with
     * `sticker_pack_file_request` frames. A re-announce of a
     * pack already being pulled restarts its pull (the device
     * re-sends chunks from offset 0) — idempotent. Runs in
     * its own job, never on the frame loop.
     */
    fun onStickerPackUpload(upload: SyncProtocol.StickerPackUpload) {
        scope.launch {
            try {
                runStickerPackUpload(upload.pack, upload.replaceExisting)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "StickerPackSyncEngine: pack upload failed")
                synchronized(uploadLock) { pendingUploads.remove(upload.pack.id) }
                runCatching {
                    send(
                        uploadResult(
                            upload.pack.id,
                            ok = false,
                            code = SyncProtocol.StickerPackUploadResult.INTERNAL,
                            message = "This pack couldn't be added to the phone.",
                        ),
                    )
                }
            }
        }
    }

    private suspend fun runStickerPackUpload(
        pack: SyncProtocol.SyncedStickerPack,
        replaceExisting: Boolean,
    ) {
        when (source.planStickerPackUpload(pack, replaceExisting)) {
            StickerPackSyncSource.UploadPlan.AlreadyPresent -> send(
                uploadResult(
                    pack.id,
                    ok = true,
                    code = SyncProtocol.StickerPackUploadResult.ALREADY_PRESENT,
                    message = null,
                ),
            )
            StickerPackSyncSource.UploadPlan.Conflict -> send(
                uploadResult(
                    pack.id,
                    ok = false,
                    code = SyncProtocol.StickerPackUploadResult.CONFLICT,
                    message = "A different pack with this name is already on the phone.",
                ),
            )
            StickerPackSyncSource.UploadPlan.Invalid -> send(
                uploadResult(
                    pack.id,
                    ok = false,
                    code = SyncProtocol.StickerPackUploadResult.INVALID,
                    message = "This pack couldn't be added to the phone.",
                ),
            )
            StickerPackSyncSource.UploadPlan.PullFiles -> {
                synchronized(uploadLock) {
                    pendingUploads[pack.id] = PendingUpload(pack, replaceExisting)
                }
                for (item in pack.stickers) {
                    send(
                        SyncProtocol.encodeStickerPackFileRequest(
                            SyncProtocol.StickerPackFileRequest(
                                packId = pack.id,
                                file = item.file,
                            ),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Tablet pack upload — one `sticker_pack_file_chunk` from
     * the announcing device: append in offset order against
     * the announced claim, verify size + SHA-256 on the final
     * chunk, and install once every file is verified. A gap,
     * an oversize assembly, or a digest mismatch aborts the
     * upload with an `unreadable` result (the device keeps
     * its local pack and re-announces on reconnect). Chunks
     * for a pack this session never announced are ignored —
     * the hub only pulls what was announced to it.
     */
    fun onStickerPackUploadChunk(chunk: SyncProtocol.StickerPackFileChunk) {
        scope.launch {
            try {
                runStickerPackUploadChunk(chunk)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "StickerPackSyncEngine: pack upload chunk failed")
                abortUpload(chunk.packId)
            }
        }
    }

    private suspend fun runStickerPackUploadChunk(chunk: SyncProtocol.StickerPackFileChunk) {
        val completed = synchronized(uploadLock) {
            val pending = pendingUploads[chunk.packId] ?: return
            val claim = pending.pack.stickers.firstOrNull { it.file == chunk.file }
                ?: return
            if (chunk.file in pending.received) return
            var parts = pending.assemblies[chunk.file]
            if (chunk.offset == 0L || parts == null) {
                parts = mutableListOf()
                pending.assemblies[chunk.file] = parts
            }
            val receivedBytes = parts.sumOf { it.size }
            val data = decodeBase64Url(chunk.dataBase64Url)
            val valid = chunk.offset == receivedBytes.toLong() &&
                data != null &&
                receivedBytes + data.size <= claim.sizeBytes
            if (!valid || data == null) {
                pendingUploads.remove(chunk.packId)
                return@synchronized PendingUploadOutcome.Aborted(chunk.packId)
            }
            parts.add(data)
            if (!chunk.isFinal) return@synchronized PendingUploadOutcome.Waiting
            pending.assemblies.remove(chunk.file)
            val bytes = ByteArray(parts.sumOf { it.size })
            var at = 0
            for (part in parts) {
                part.copyInto(bytes, at)
                at += part.size
            }
            val verified = bytes.size.toLong() == claim.sizeBytes &&
                (chunk.sizeBytes == null || chunk.sizeBytes == claim.sizeBytes) &&
                sha256Hex(bytes) == claim.sha256?.lowercase() &&
                (chunk.sha256 == null || chunk.sha256 == claim.sha256?.lowercase())
            if (!verified) {
                pendingUploads.remove(chunk.packId)
                return@synchronized PendingUploadOutcome.Aborted(chunk.packId)
            }
            pending.received[chunk.file] = bytes
            if (pending.received.size == pending.pack.stickers.size && !pending.installing) {
                pending.installing = true
                PendingUploadOutcome.Complete(
                    pending.pack,
                    pending.received.toMap(),
                    pending.replaceExisting,
                )
            } else {
                PendingUploadOutcome.Waiting
            }
        }
        when (completed) {
            PendingUploadOutcome.Waiting -> Unit
            is PendingUploadOutcome.Aborted -> sendUnreadableResult(completed.packId)
            is PendingUploadOutcome.Complete -> installUploaded(completed)
        }
    }

    /** What one upload chunk decided, decided under [uploadLock]. */
    private sealed interface PendingUploadOutcome {
        data object Waiting : PendingUploadOutcome
        data class Aborted(val packId: String) : PendingUploadOutcome
        data class Complete(
            val pack: SyncProtocol.SyncedStickerPack,
            val stickerBytes: Map<String, ByteArray>,
            val replaceExisting: Boolean = false,
        ) : PendingUploadOutcome
    }

    private suspend fun installUploaded(completed: PendingUploadOutcome.Complete) {
        val installed = source.installUploadedStickerPack(
            completed.pack,
            completed.stickerBytes,
            completed.replaceExisting,
        )
        synchronized(uploadLock) { pendingUploads.remove(completed.pack.id) }
        if (installed) {
            send(
                uploadResult(
                    completed.pack.id,
                    ok = true,
                    code = SyncProtocol.StickerPackUploadResult.INSTALLED,
                    message = null,
                ),
            )
            return
        }
        // A refused install is not automatically a conflict:
        // re-plan against the hub store so a same-id pack that
        // landed meanwhile answers already-present/conflict,
        // while a transient store failure answers internal and
        // the announcing device retries on the next snapshot
        // instead of recording a durable conflict.
        val plan = runCatching {
            source.planStickerPackUpload(completed.pack, completed.replaceExisting)
        }
            .getOrNull()
        send(
            when (plan) {
                StickerPackSyncSource.UploadPlan.AlreadyPresent -> uploadResult(
                    completed.pack.id,
                    ok = true,
                    code = SyncProtocol.StickerPackUploadResult.ALREADY_PRESENT,
                    message = null,
                )
                StickerPackSyncSource.UploadPlan.Conflict -> uploadResult(
                    completed.pack.id,
                    ok = false,
                    code = SyncProtocol.StickerPackUploadResult.CONFLICT,
                    message = "A different pack with this name is already on the phone.",
                )
                StickerPackSyncSource.UploadPlan.Invalid -> uploadResult(
                    completed.pack.id,
                    ok = false,
                    code = SyncProtocol.StickerPackUploadResult.INVALID,
                    message = "This pack couldn't be added to the phone.",
                )
                StickerPackSyncSource.UploadPlan.PullFiles,
                null,
                -> uploadResult(
                    completed.pack.id,
                    ok = false,
                    code = SyncProtocol.StickerPackUploadResult.INTERNAL,
                    message = "This pack couldn't be added to the phone.",
                )
            },
        )
    }

    /**
     * Tablet pack upload — the announcing device could not
     * serve a pulled file (`sticker_pack_file_error`): abort
     * the upload. The device keeps its local pack; the next
     * reconnect re-announces.
     */
    fun onStickerPackUploadError(error: SyncProtocol.StickerPackFileError) {
        scope.launch {
            val wasPending = synchronized(uploadLock) {
                pendingUploads.remove(error.packId) != null
            }
            if (wasPending) sendUnreadableResult(error.packId)
        }
    }

    private suspend fun abortUpload(packId: String) {
        val wasPending = synchronized(uploadLock) {
            pendingUploads.remove(packId) != null
        }
        if (wasPending) {
            runCatching { sendUnreadableResult(packId) }
        }
    }

    private suspend fun sendUnreadableResult(packId: String) {
        send(
            uploadResult(
                packId,
                ok = false,
                code = SyncProtocol.StickerPackUploadResult.UNREADABLE,
                message = "This pack couldn't be added to the phone.",
            ),
        )
    }

    private fun uploadResult(
        packId: String,
        ok: Boolean,
        code: String,
        message: String?,
    ): String = SyncProtocol.encodeStickerPackUploadResult(
        SyncProtocol.StickerPackUploadResult(
            packId = packId,
            ok = ok,
            code = code,
            message = message,
        ),
    )

    /**
     * Tablet pack upload — a linked device's rename, applied
     * on the hub and answered with `action_result`. The
     * collector's re-broadcast snapshot confirms it to every
     * linked device, including the one that asked.
     */
    fun onRenameStickerPack(request: SyncProtocol.RenameStickerPack) {
        scope.launch {
            val ok = runCatching {
                source.renameStickerPack(request.packId, request.title)
            }.getOrDefault(false)
            send(
                SyncProtocol.encodeActionResult(
                    SyncProtocol.ActionResult(
                        action = "rename_sticker_pack",
                        ok = ok,
                        code = if (ok) null else "unknown_pack",
                        message = if (ok) null else "This pack couldn't be found.",
                        packId = request.packId,
                    ),
                ),
            )
        }
    }

    /**
     * Tablet pack upload — a linked device's removal, applied
     * on the hub and answered with `action_result`. Removal
     * is idempotent: an already-gone pack answers ok.
     */
    fun onRemoveStickerPack(request: SyncProtocol.RemoveStickerPack) {
        scope.launch {
            val ok = runCatching {
                source.removeStickerPack(request.packId)
            }.getOrDefault(false)
            send(
                SyncProtocol.encodeActionResult(
                    SyncProtocol.ActionResult(
                        action = "remove_sticker_pack",
                        ok = ok,
                        code = if (ok) null else "internal",
                        message = if (ok) null else "This pack couldn't be removed.",
                        packId = request.packId,
                    ),
                ),
            )
        }
    }

    /**
     * Tablet pack upload — a linked device's pack order,
     * applied on the hub and answered with `action_result`.
     * The snapshot's `order` re-broadcasts it to every device.
     */
    fun onReorderStickerPacks(request: SyncProtocol.ReorderStickerPacks) {
        scope.launch {
            val ok = runCatching {
                source.reorderStickerPacks(request.order, request.builtinAfterPackId)
            }.getOrDefault(false)
            send(
                SyncProtocol.encodeActionResult(
                    SyncProtocol.ActionResult(
                        action = "reorder_sticker_packs",
                        ok = ok,
                        code = if (ok) null else "internal",
                        message = if (ok) null else "The pack order couldn't be saved.",
                    ),
                ),
            )
        }
    }

    /**
     * A linked device's active pack set, applied on the hub
     * and answered with `action_result`. The snapshot's
     * `active_pack_ids` re-broadcasts it to every device.
     */
    fun onSetActiveStickerPacks(request: SyncProtocol.SetActiveStickerPacks) {
        scope.launch {
            val ok = runCatching {
                source.setActiveStickerPacks(request.activePackIds)
            }.getOrDefault(false)
            send(
                SyncProtocol.encodeActionResult(
                    SyncProtocol.ActionResult(
                        action = "set_active_sticker_packs",
                        ok = ok,
                        code = if (ok) null else "internal",
                        message = if (ok) {
                            null
                        } else {
                            "The active sticker packs couldn't be saved."
                        },
                    ),
                ),
            )
        }
    }

    /**
     * A linked device's Recently used row, applied on the hub
     * when its write marker is newer (the phone wins a tie)
     * and answered with `action_result` (`stale` when refused).
     * The recents collector re-broadcasts an applied list to
     * every linked device, including the one that sent it.
     */
    fun onSetStickerRecents(request: SyncProtocol.SetStickerRecents) {
        scope.launch {
            val ok = runCatching {
                source.applyStickerRecents(request)
            }.getOrDefault(false)
            send(
                SyncProtocol.encodeActionResult(
                    SyncProtocol.ActionResult(
                        action = "set_sticker_recents",
                        ok = ok,
                        code = if (ok) null else "stale",
                        message = if (ok) {
                            null
                        } else {
                            "The phone's recently used stickers are newer."
                        },
                    ),
                ),
            )
        }
    }

    private suspend fun runStickerPackFileRequest(request: SyncProtocol.StickerPackFileRequest) {
        when (val opened = source.openStickerPackFile(request.packId, request.file)) {
            AttachmentOpenResult.Unknown -> send(
                stickerPackFileError(
                    request,
                    SyncProtocol.StickerPackFileError.UNKNOWN_STICKER_FILE,
                    "This sticker couldn't be found.",
                ),
            )
            AttachmentOpenResult.Unreadable -> send(
                stickerPackFileError(
                    request,
                    SyncProtocol.StickerPackFileError.STICKER_FILE_UNREADABLE,
                    "This sticker couldn't be read on the phone.",
                ),
            )
            is AttachmentOpenResult.Opened -> streamStickerPackFile(request, opened.data)
        }
    }

    /**
     * Streams one pack file in 64 KiB chunks, hashing
     * incrementally — one read pass, no extra round trip. The
     * final chunk carries the digest + the actual byte count;
     * the receiver verifies both before the file enters its
     * store. A failure mid-stream answers
     * `sticker_pack_file_error` (the receiver discards the
     * partial bytes); the socket stays up. The stream is always
     * closed, including on cancellation (session end).
     */
    private suspend fun streamStickerPackFile(
        request: SyncProtocol.StickerPackFileRequest,
        data: AttachmentData,
    ) {
        if (data.sizeBytes > SyncProtocol.MAX_STICKER_PACK_FILE_BYTES) {
            runCatching { data.stream.close() }
            send(
                stickerPackFileError(
                    request,
                    SyncProtocol.StickerPackFileError.STICKER_FILE_TOO_LARGE,
                    "This sticker is too big to download.",
                ),
            )
            return
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(SyncProtocol.ATTACHMENT_CHUNK_BYTES)
        var offset = 0L
        try {
            withContext(Dispatchers.IO) {
                while (true) {
                    val read = readChunk(data.stream, buffer)
                    // A short read is the end of the stream — and
                    // a file whose size is an exact multiple of
                    // the chunk size ends with one empty final
                    // chunk (the read after the last full chunk
                    // returns 0).
                    val isFinal = read < buffer.size
                    if (read > 0) {
                        digest.update(buffer, 0, read)
                        offset += read
                        if (offset > SyncProtocol.MAX_STICKER_PACK_FILE_BYTES) {
                            // The pack claimed a small file but the
                            // stream keeps going — stop, don't
                            // stream gigabytes. The receiver
                            // discards the partial bytes on the
                            // error frame.
                            send(
                                stickerPackFileError(
                                    request,
                                    SyncProtocol.StickerPackFileError.STICKER_FILE_TOO_LARGE,
                                    "This sticker is too big to download.",
                                ),
                            )
                            return@withContext
                        }
                    }
                    send(
                        SyncProtocol.encodeStickerPackFileChunk(
                            SyncProtocol.StickerPackFileChunk(
                                packId = request.packId,
                                file = request.file,
                                offset = offset - read,
                                dataBase64Url = base64Url(buffer, read),
                                isFinal = isFinal,
                                sha256 = if (isFinal) digest.digest().toHex() else null,
                                sizeBytes = if (isFinal) offset else null,
                            ),
                        ),
                    )
                    if (isFinal) break
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "StickerPackSyncEngine: pack file stream failed")
            runCatching {
                send(
                    stickerPackFileError(
                        request,
                        SyncProtocol.StickerPackFileError.STICKER_FILE_UNREADABLE,
                        "This sticker couldn't be read on the phone.",
                    ),
                )
            }
        } finally {
            runCatching { data.stream.close() }
        }
    }

    /**
     * Sticker Round B — pack-set collector: the first emission
     * is the baseline — silent (the snapshot sends the full set
     * itself) — and every later change pushes a `sticker_packs`
     * with the full set, so a linked device merges it and pulls
     * whatever files it is missing. `distinctUntilChanged`
     * swallows the re-emissions an unrelated pack-table write
     * causes upstream (Room re-emits on every write).
     */
    private suspend fun collectStickerPacks() {
        source.observeStickerPacks().drop(1).distinctUntilChanged().collect { packs ->
            send(SyncProtocol.encodeStickerPacks(packs))
        }
    }

    /**
     * Sticker recents collector: baseline silent (the snapshot
     * sends the row), every later phone-side record/clear — or
     * an applied linked-device write-back — pushes the full
     * row to this session.
     */
    private suspend fun collectStickerRecents() {
        source.observeStickerRecents().drop(1).distinctUntilChanged().collect { recents ->
            send(SyncProtocol.encodeStickerRecents(recents))
        }
    }
}

/** Fills [buffer] from [stream] (one `read` may return short); returns the bytes read, 0 at end of stream. */
private fun readChunk(stream: InputStream, buffer: ByteArray): Int {
    var filled = 0
    while (filled < buffer.size) {
        val read = stream.read(buffer, filled, buffer.size - filled)
        if (read == -1) break
        filled += read
    }
    return filled
}

/** Base64url, no padding — the wire's chunk encoding. Only the first [length] bytes are encoded. */
private fun base64Url(bytes: ByteArray, length: Int): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(length))

/** Lowercase hex, no separators — the wire's SHA-256 shape. */
private fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val chars = CharArray(size * 2)
    forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xFF
        chars[index * 2] = digits[value shr 4]
        chars[index * 2 + 1] = digits[value and 0x0F]
    }
    return chars.concatToString()
}

private fun stickerPackFileError(
    request: SyncProtocol.StickerPackFileRequest,
    code: String,
    message: String,
): String = SyncProtocol.encodeStickerPackFileError(
    SyncProtocol.StickerPackFileError(request.packId, request.file, code, message),
)

private fun stickerPackFileErrorInternal(request: SyncProtocol.StickerPackFileRequest): String =
    stickerPackFileError(
        request,
        SyncProtocol.StickerPackFileError.INTERNAL,
        "This sticker couldn't be downloaded.",
    )

/** Decodes one chunk's base64url payload; null when malformed. */
private fun decodeBase64Url(text: String): ByteArray? =
    runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()

/** SHA-256 hex of in-memory bytes (upload verification). */
private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
