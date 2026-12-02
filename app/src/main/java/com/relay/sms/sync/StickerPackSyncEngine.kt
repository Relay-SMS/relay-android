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
 * request handler. One engine per WebSocket session, created
 * by [SyncEngine] alongside the note engine and cancelled when
 * the session ends.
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

    /** Starts the live collector. Called once, when the session authenticates. Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch { collectStickerPacks() }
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
