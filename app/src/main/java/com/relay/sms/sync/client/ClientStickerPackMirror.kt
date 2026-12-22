/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.PendingStickerPackChanges
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.domain.stickers.StickerPackSource
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.SyncedStickerPackItem
import com.relay.sms.domain.stickers.validRelayCatalogSlug
import com.relay.sms.domain.stickers.validTelegramSetName
import com.relay.sms.stickers.BuiltinStickerPackStore
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.ui.components.PickerRecentsStore
import com.relay.sms.ui.components.StickerRecent
import com.relay.sms.ui.components.StickerRecentsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.security.MessageDigest
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sticker Round B — the linked tablet's sticker-pack mirror:
 * the hub phone's `sticker_packs` snapshot merges into the
 * tablet's own pack store (PHONE packs, through
 * [StickerPackRepository.applyPhoneSyncedPacks] — the same
 * merge rules as the desktop), the files the tablet is
 * missing are requested one by one, and the answering
 * `sticker_pack_file_chunk` frames assemble here — offset
 * order checked, size + SHA-256 verified on the final chunk —
 * before the bytes enter the store. A gap or a mismatch
 * discards the assembly; the next snapshot re-requests
 * whatever is still missing.
 *
 * Tablet pack upload — the reverse direction, reconciled
 * here: a locally installed pack (IMPORTED / RECEIVED) is
 * announced to the hub, the hub pulls its files (the Round B
 * request/chunk frames reversed; only announced packs are
 * served), and the hub's result marks the pack PHONE. Rename
 * / remove / reorder of synced packs queue durably in the
 * repository's pending changes and replay on every
 * (re)connect, snapshot, and local pack change until the hub
 * confirms them — so an offline edit syncs when the tablet
 * next reaches the phone, and the hub's re-broadcast snapshot
 * carries it to the desktop and every other linked device.
 * A pack whose id the hub holds with different content is a
 * conflict: it stays local-only and is never re-announced
 * while the conflict stands — unless the user chose to
 * replace the phone's pack, the one queued resolution that
 * re-announces, with the explicit replace flag. Keep-both
 * and keep-phone resolve locally in the repository and
 * need no announcement of their own.
 */
@Singleton
class ClientStickerPackMirror @Inject constructor(
    private val stickerPackRepository: StickerPackRepository,
    private val builtinStore: BuiltinStickerPackStore,
    private val pickerRecentsStore: PickerRecentsStore,
) {

    /** In-flight pack-file assemblies by `<packId>/<file>`. */
    private val chunkBuffers = mutableMapOf<String, MutableList<ByteArray>>()

    /** Serializes reconcile passes (connect / snapshot / local change). */
    private val reconcileMutex = Mutex()

    /** The live session's send, set on connect; null while offline. */
    @Volatile
    private var sendFrame: (suspend (String) -> Boolean)? = null

    /**
     * Packs announced this session and awaiting the hub's
     * result, by id — also the eligibility set for the hub's
     * file pull: only an announced pack's files are served.
     */
    private val inFlightUploads = mutableMapOf<String, SyncProtocol.SyncedStickerPack>()

    /**
     * Uploads the hub refused this session (or that could not
     * be served): not re-announced until the next connect or
     * snapshot, so a refusal never loops.
     */
    private val failedUploadIds = mutableSetOf<String>()

    /** Rename titles sent and awaiting `action_result`, by pack id. */
    private val sentRenames = mutableMapOf<String, String>()

    /** The pack order sent and awaiting `action_result`. */
    private var sentOrder: List<String>? = null

    /**
     * The recents state last applied FROM the hub: the local
     * observer skips exactly this state, so a hub frame never
     * echoes back as a write-back. A local record/clear always
     * carries a newer marker, so it never matches.
     */
    @Volatile
    private var hubRecents: StickerRecentsState? = null

    private var observing = false

    /**
     * Starts watching the local pack store: an install /
     * rename / remove / reorder while connected reconciles at
     * once instead of waiting for the next snapshot. Called
     * by the client engine at start; idempotent. While
     * offline the reconcile is a no-op and the durable
     * pending records replay on connect.
     */
    fun start(scope: CoroutineScope) {
        synchronized(this) {
            if (observing) return
            observing = true
        }
        scope.launch {
            stickerPackRepository.observeAll()
                .map { packs ->
                    packs.joinToString("|") { "${it.id}:${it.source}:${it.title}" }
                }
                .distinctUntilChanged()
                .collect { reconcile() }
        }
        // Relay Mix's spot is part of the installed order:
        // dragging only it changes no pack row, so watch it
        // too or the reorder never replays while connected.
        scope.launch {
            // StateFlow already conflates equal values.
            builtinStore.position.collect { reconcile() }
        }
        // A queued replace resolution is a pending change,
        // not a pack change: watch it too, so choosing
        // "replace" while connected announces at once
        // instead of waiting for the next snapshot.
        scope.launch {
            stickerPackRepository.observePendingStickerPackChanges()
                .map { pending ->
                    pending.conflictResolutions.entries
                        .joinToString("|") { "${it.key}:${it.value}" }
                }
                .distinctUntilChanged()
                .collect { reconcile() }
        }
        // Sticker recents sync: a local record/clear while
        // connected writes back at once. The baseline emission
        // and hub-applied states never send (marker 0 is a
        // pre-sync list — the phone's row wins first sync);
        // an offline change replays on connect.
        scope.launch {
            var baseline = true
            pickerRecentsStore.stickerRecentsState
                .distinctUntilChanged()
                .collect { state ->
                    if (baseline) {
                        baseline = false
                    } else if (state.updatedAt > 0L && state != hubRecents) {
                        sendStickerRecents(state)
                    }
                }
        }
    }

    /** The session is live: replay the offline queue. */
    suspend fun onConnected(send: suspend (String) -> Boolean) {
        sendFrame = send
        failedUploadIds.clear()
        // A recents change made offline (marker past 0, not the
        // hub's own state) replays now; the hub applies it only
        // if it is newer than the phone's row.
        runCatching { pickerRecentsStore.stickerRecentsState.first() }
            .getOrNull()
            ?.takeIf { it.updatedAt > 0L && it != hubRecents }
            ?.let { sendStickerRecents(it) }
        reconcile()
    }

    /**
     * One `sticker_recents` frame: the hub's Recently used row
     * replaces the tablet's when its marker is newer, and the
     * hub wins a tie — so the phone's row shows here at first
     * sync. A tablet list NEWER than the hub's (sent from here
     * while offline) is kept and pushed back instead.
     */
    suspend fun onStickerRecents(value: SyncProtocol.StickerRecents) {
        val incoming = StickerRecentsState(
            // Legacy emoji-only built-in recents drop here.
            recents = value.recents.mapNotNull {
                StickerRecent(packId = it.packId, file = it.file, emoji = it.emoji)
                    .takeIf { recent -> recent.isCurrentShape }
            },
            updatedAt = value.updatedAt,
        )
        val applied = runCatching {
            pickerRecentsStore.replaceStickersFromSync(
                recents = incoming.recents,
                updatedAt = incoming.updatedAt,
                hubWinsTie = true,
            )
        }.getOrDefault(false)
        if (applied) {
            hubRecents = incoming
        } else {
            runCatching { pickerRecentsStore.stickerRecentsState.first() }
                .getOrNull()
                ?.takeIf { it.updatedAt > value.updatedAt }
                ?.let { sendStickerRecents(it) }
        }
    }

    private suspend fun sendStickerRecents(state: StickerRecentsState) {
        val send = sendFrame ?: return
        send(
            ClientFrames.encodeSetStickerRecents(
                SyncProtocol.SetStickerRecents(
                    recents = state.recents.map {
                        SyncProtocol.SyncedStickerRecent(
                            packId = it.packId,
                            file = it.file,
                            emoji = it.emoji,
                        )
                    },
                    updatedAt = state.updatedAt,
                ),
            ),
        )
    }

    /**
     * The session dropped: in-flight uploads and unanswered
     * write-backs are abandoned (their pending records stay
     * durable and replay on the next connect).
     */
    fun onDisconnected() {
        sendFrame = null
        inFlightUploads.clear()
        sentRenames.clear()
        sentOrder = null
    }

    /**
     * One `sticker_packs` snapshot: merge the metadata, then
     * request every file the store still needs through [send]
     * (the channel send — false when the session dropped; the
     * next snapshot re-requests). A failed merge drops the
     * snapshot silently — the next one reconciles.
     */
    suspend fun onStickerPacks(
        value: SyncProtocol.StickerPacks,
        send: suspend (String) -> Boolean,
    ) {
        // Relay Mix's spot syncs like the order: the hub's
        // spot wins unless this tablet's reorder is still
        // pending. Null (older hub / never dragged there)
        // keeps the local spot.
        val pendingOrder = runCatching {
            stickerPackRepository.pendingStickerPackChanges().packOrder
        }.getOrNull()
        if (value.builtinAfterPackId != null && pendingOrder == null) {
            builtinStore.setPosition(value.builtinAfterPackId)
        }
        val missing = try {
            stickerPackRepository.applyPhoneSyncedPacks(
                value.packs.map { it.toDomain() },
                value.order,
                value.activePackIds,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "ClientStickerPackMirror: pack snapshot merge failed")
            return
        }
        for (ref in missing) {
            val frame = ClientFrames.encodeStickerPackFileRequest(
                SyncProtocol.StickerPackFileRequest(packId = ref.packId, file = ref.file),
            )
            if (!send(frame)) return
        }
        // The snapshot is also a reconcile trigger: adopted
        // packs stop being upload candidates, conflicts are
        // recorded, confirmed pending changes clear, and
        // whatever is still pending replays.
        sendFrame = send
        failedUploadIds.clear()
        reconcile()
    }

    /**
     * One reconcile pass: replay pending removals, renames,
     * the pack order and the active set, then announce every
     * locally installed pack the hub does not hold yet. The
     * order never waits on uploads — one the hub never
     * answers must not hold a reorder hostage; the hub drops
     * ids it does not hold yet and the order re-queues when
     * the last upload lands. Idempotent and offline-safe: with no
     * live session it does nothing, and a failed send stops
     * the pass (the next connect / snapshot / local change
     * retries; the hub dedups every frame).
     */
    suspend fun reconcile() {
        val send = sendFrame ?: return
        reconcileMutex.withLock {
            try {
                reconcileLocked(send)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "ClientStickerPackMirror: pack reconcile failed")
            }
        }
    }

    private suspend fun reconcileLocked(send: suspend (String) -> Boolean) {
        val pending = stickerPackRepository.pendingStickerPackChanges()
        for (packId in pending.removedPackIds) {
            val frame = ClientFrames.encodeRemoveStickerPack(
                SyncProtocol.RemoveStickerPack(packId),
            )
            if (!send(frame)) return
        }
        for ((packId, title) in pending.renamedPacks) {
            val frame = ClientFrames.encodeRenameStickerPack(
                SyncProtocol.RenameStickerPack(packId, title),
            )
            if (!send(frame)) return
            sentRenames[packId] = title
        }
        if (!replayActiveAndOrder(pending, send)) return
        val packs = stickerPackRepository.observeAll().first()
        for (pack in packs.filter { it.isUploadCandidate(pending) }) {
            val wirePack = pack.toWirePack() ?: continue
            inFlightUploads[pack.id] = wirePack
            val frame = ClientFrames.encodeStickerPackUpload(
                SyncProtocol.StickerPackUpload(
                    pack = wirePack,
                    replaceExisting = pending.conflictResolutions[pack.id] ==
                        StickerPackConflictResolution.REPLACE_PHONE,
                ),
            )
            if (!send(frame)) {
                inFlightUploads.remove(pack.id)
                return
            }
        }
    }

    /** Pending active-set + order replay; false stops the pass. */
    private suspend fun replayActiveAndOrder(
        pending: PendingStickerPackChanges,
        send: suspend (String) -> Boolean,
    ): Boolean {
        val activeIds = pending.activePackIds
        if (activeIds != null) {
            val frame = ClientFrames.encodeSetActiveStickerPacks(
                SyncProtocol.SetActiveStickerPacks(activeIds),
            )
            if (!send(frame)) return false
        }
        val order = pending.packOrder
        if (order != null) {
            val frame = ClientFrames.encodeReorderStickerPacks(
                SyncProtocol.ReorderStickerPacks(
                    order,
                    builtinAfterPackId = builtinStore.position.value,
                ),
            )
            if (!send(frame)) return false
            sentOrder = order
        }
        return true
    }

    /**
     * Whether [this] pack may announce to the hub: locally
     * installed (not hub-owned, not built in), not already
     * in flight, and not refused this session. A conflicted
     * pack announces only when the user queued the replace
     * resolution — the one explicit overwrite.
     *
     * No Pro gate here (Kristin 2026-12-14): creation was
     * already gated where the pack was made/imported on
     * this device, and Signal / Telegram / received packs
     * are Free — blocking their upload (or an existing
     * pack's, after a lapse) would strand them on the
     * tablet instead of syncing like every other pack.
     */
    private fun StickerPack.isUploadCandidate(
        pending: PendingStickerPackChanges,
    ): Boolean {
        if (source == StickerPackSource.PHONE ||
            source == StickerPackSource.BUILTIN
        ) {
            return false
        }
        val conflictBlocks = id in pending.conflictedPackIds &&
            pending.conflictResolutions[id] !=
            StickerPackConflictResolution.REPLACE_PHONE
        return !conflictBlocks &&
            id !in inFlightUploads &&
            id !in failedUploadIds
    }

    /**
     * A locally installed pack as an upload announcement:
     * metadata plus each sticker's size + SHA-256, read from
     * the store. Null when the pack cannot upload (a file
     * missing or unreadable, a file over the synced cap, the
     * pack over the whole-pack cap) — it stays local until
     * the files are whole again.
     */
    private suspend fun StickerPack.toWirePack(): SyncProtocol.SyncedStickerPack? {
        if (items.isEmpty()) return null
        val stickers = mutableListOf<SyncProtocol.SyncedStickerPackItem>()
        var totalBytes = 0L
        for (item in items.sortedBy { it.sortOrder }) {
            val bytes = stickerPackRepository.readPackFile(id, item.file)
                ?: return null
            totalBytes += bytes.size
            if (bytes.isEmpty() ||
                bytes.size.toLong() > SyncProtocol.MAX_STICKER_PACK_FILE_BYTES ||
                totalBytes > SyncProtocol.MAX_SYNCED_STICKER_PACK_BYTES
            ) {
                return null
            }
            stickers += SyncProtocol.SyncedStickerPackItem(
                file = item.file,
                emoji = item.emoji,
                sizeBytes = bytes.size.toLong(),
                sha256 = sha256Hex(bytes),
            )
        }
        return SyncProtocol.SyncedStickerPack(
            id = id,
            title = title,
            author = author,
            coverFile = stickers.firstOrNull { it.file == coverFile }?.file
                ?: stickers.first().file,
            createdAt = createdAt,
            signalPackKey = signalPackKey,
            telegramSetName = validTelegramSetName(telegramSetName),
            relayCatalogSlug = validRelayCatalogSlug(relayCatalogSlug),
            stickers = stickers,
        )
    }

    /**
     * The hub pulling one file of an announced pack: serve
     * the bytes in 64 KiB chunks (the Round B chunk shape,
     * final chunk carrying size + SHA-256), or answer
     * `sticker_pack_file_error`. Only a pack announced this
     * session is served, and only the exact bytes the
     * announcement claimed — a file that changed since the
     * announcement aborts the upload instead of installing
     * unclaimed bytes on the hub.
     */
    suspend fun onStickerPackFileRequest(
        request: SyncProtocol.StickerPackFileRequest,
        send: suspend (String) -> Boolean,
    ) {
        val announced = inFlightUploads[request.packId]
        val claim = announced?.stickers?.firstOrNull { it.file == request.file }
        val bytes = claim?.let {
            stickerPackRepository.readPackFile(request.packId, request.file)
        }
        if (claim == null || bytes == null) {
            sendUnknownPackFile(request, send)
            return
        }
        if (bytes.size.toLong() != claim.sizeBytes ||
            sha256Hex(bytes) != claim.sha256
        ) {
            sendUnknownPackFile(request, send)
            return
        }
        var offset = 0
        while (true) {
            val end = minOf(offset + SyncProtocol.ATTACHMENT_CHUNK_BYTES, bytes.size)
            val slice = bytes.copyOfRange(offset, end)
            val isFinal = end == bytes.size
            val sent = send(
                ClientFrames.encodeStickerPackFileChunk(
                    SyncProtocol.StickerPackFileChunk(
                        packId = request.packId,
                        file = request.file,
                        offset = offset.toLong(),
                        dataBase64Url = Base64.getUrlEncoder().withoutPadding()
                            .encodeToString(slice),
                        isFinal = isFinal,
                        sha256 = if (isFinal) claim.sha256 else null,
                        sizeBytes = if (isFinal) bytes.size.toLong() else null,
                    ),
                ),
            )
            if (!sent || isFinal) return
            offset = end
        }
    }

    /** Answers a hub file pull this device cannot serve as claimed. */
    private suspend fun sendUnknownPackFile(
        request: SyncProtocol.StickerPackFileRequest,
        send: suspend (String) -> Boolean,
    ) {
        send(
            ClientFrames.encodeStickerPackFileError(
                SyncProtocol.StickerPackFileError(
                    packId = request.packId,
                    file = request.file,
                    code = SyncProtocol.StickerPackFileError.UNKNOWN_STICKER_FILE,
                    message = "This sticker couldn't be found.",
                ),
            ),
        )
    }

    /**
     * The hub's answer to an announced pack. Ok: the pack is
     * the hub's now — mark it PHONE so snapshots own it and
     * rename / remove queue as write-backs (a confirmed
     * replace clears the conflict and its queued choice).
     * Refused: a conflict is recorded (never re-announced
     * while it stands, and a queued replace the hub still
     * refuses — an older hub — stays queued for the next
     * connect instead of looping); anything else waits for
     * the next connect or snapshot. Either way the
     * reconcile continues (a pending reorder may now be
     * sendable).
     */
    suspend fun onStickerPackUploadResult(result: SyncProtocol.StickerPackUploadResult) {
        inFlightUploads.remove(result.packId)
        try {
            if (result.ok) {
                stickerPackRepository.markPackSyncedFromHub(result.packId)
                // Last upload landed: replay the manual order
                // so this pack takes its chosen spot on the
                // hub (an earlier reorder may have named it
                // before the hub held it).
                if (inFlightUploads.isEmpty()) {
                    stickerPackRepository.requeueManualPackOrder()
                }
            } else {
                if (result.code == SyncProtocol.StickerPackUploadResult.CONFLICT) {
                    stickerPackRepository.markPackSyncConflict(result.packId)
                }
                failedUploadIds += result.packId
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "ClientStickerPackMirror: upload result handling failed")
        }
        reconcile()
    }

    /**
     * The hub's `action_result` for a pack write-back: clear
     * the pending record it confirms. A rename refusal for a
     * pack the hub does not hold also clears (the snapshot
     * will remove the local copy); other refusals keep the
     * pending change for the next reconnect. The newer-edit
     * guards live in the repository clears.
     */
    suspend fun onActionResult(result: SyncProtocol.ActionResult) {
        try {
            when (result.action) {
                "rename_sticker_pack" -> {
                    val packId = result.packId ?: return
                    val sentTitle = sentRenames.remove(packId) ?: return
                    if (result.ok || result.code == "unknown_pack") {
                        stickerPackRepository.clearPendingStickerPackRename(
                            packId,
                            sentTitle,
                        )
                    }
                }
                "remove_sticker_pack" -> {
                    val packId = result.packId ?: return
                    if (result.ok) {
                        stickerPackRepository.clearPendingStickerPackRemoval(packId)
                    }
                }
                "reorder_sticker_packs" -> {
                    val order = sentOrder ?: return
                    sentOrder = null
                    if (result.ok) {
                        stickerPackRepository.clearPendingStickerPackOrder(order)
                    }
                }
                else -> Unit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "ClientStickerPackMirror: action result handling failed")
        }
    }

    /**
     * One `sticker_pack_file_chunk`: append in offset order,
     * verify size + SHA-256 on the final chunk, then store
     * the file. Anything out of order, oversized, or
     * mismatched discards the assembly silently.
     */
    suspend fun onStickerPackFileChunk(value: SyncProtocol.StickerPackFileChunk) {
        val key = "${value.packId}/${value.file}"
        var parts = chunkBuffers[key]
        if (value.offset == 0L || parts == null) {
            parts = mutableListOf()
            chunkBuffers[key] = parts
        }
        val received = parts.sumOf { it.size }
        if (value.offset != received.toLong()) {
            chunkBuffers.remove(key)
            return
        }
        val data = Base64Url.decode(value.dataBase64Url)
        if (data == null || received + data.size > SyncProtocol.MAX_STICKER_PACK_FILE_BYTES) {
            chunkBuffers.remove(key)
            return
        }
        parts.add(data)
        if (!value.isFinal) return
        chunkBuffers.remove(key)
        val bytes = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (part in parts) {
            part.copyInto(bytes, at)
            at += part.size
        }
        val sizeMismatch = value.sizeBytes != null && value.sizeBytes != bytes.size.toLong()
        val hashMismatch = value.sha256 != null && sha256Hex(bytes) != value.sha256.lowercase()
        if (sizeMismatch || hashMismatch) return
        try {
            stickerPackRepository.storeSyncedStickerFile(value.packId, value.file, bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "ClientStickerPackMirror: pack file store failed")
        }
    }

    /**
     * One `sticker_pack_file_error`: drop any partial assembly
     * for the file. The sticker keeps its placeholder; the
     * next snapshot re-requests it.
     */
    fun onStickerPackFileError(value: SyncProtocol.StickerPackFileError) {
        chunkBuffers.remove("${value.packId}/${value.file}")
    }

    private fun SyncProtocol.SyncedStickerPack.toDomain(): SyncedStickerPack = SyncedStickerPack(
        id = id,
        title = title,
        author = author,
        coverFile = coverFile,
        createdAt = createdAt,
        signalPackKey = signalPackKey,
        // Malformed carried name dropped; omission (older
        // hub) leaves the stored name alone downstream.
        telegramSetName = validTelegramSetName(),
        relayCatalogSlug = validRelayCatalogSlug(),
        items = stickers.map { item ->
            SyncedStickerPackItem(
                file = item.file,
                emoji = item.emoji,
                sizeBytes = item.sizeBytes,
                sha256 = item.sha256,
            )
        },
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
