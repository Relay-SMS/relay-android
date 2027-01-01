/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.stickers.mediaChunkFileName
import com.relay.sms.data.stickers.parseChunkTransfer
import com.relay.sms.data.stickers.parseMediaChunk
import com.relay.sms.data.stickers.parseSingleStickerChunk
import com.relay.sms.data.stickers.parseStickerPackChunk
import com.relay.sms.data.stickers.singleStickerChunkFileName
import com.relay.sms.data.stickers.splitMediaChunks
import com.relay.sms.data.stickers.splitSingleSticker
import com.relay.sms.data.stickers.splitStickerPackZip
import com.relay.sms.data.stickers.stickerPackChunkFileName
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.SendMediaMmsUseCase
import com.relay.sms.system.carrier.CarrierBlockStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Re-sends [indices] (1-based) of a retained chunked transfer
 * under the SAME transfer id and wire names, through the same
 * router the original dispatch used ([EnvoyerMessageUseCase] —
 * group-MMS vs echo and client-mode routing stay consistent,
 * and the chunk encryption guard inside the media send refuses
 * any chunk that would go out plain). Shared by the peer
 * request responder ([E2eChunkResender]) and the thread's
 * manual retry. Returns false when the retained bytes no longer
 * split into [RetainedChunkTransfer.total] chunks or a chunk
 * send is refused/fails (later indices are not attempted, like
 * the original dispatch loop).
 */
internal suspend fun resendRetainedChunks(
    envoyer: EnvoyerMessageUseCase,
    cacheDir: File,
    retained: RetainedChunkTransfer,
    indices: List<Int>,
    conversationId: Long?,
    subId: Int? = null,
    isCancelled: (String) -> Boolean = { false },
    // Carrier blocking (2026-12-11): checked before every
    // chunk, like the cancel tombstone — a block that starts
    // mid-resend stops the remaining indices instead of
    // deepening it. The caller owns the address knowledge.
    isCarrierBlocked: () -> Boolean = { false },
): Boolean {
    val bytes = runCatching { retained.file.readBytes() }.getOrNull()
    val chunks = bytes?.let { splitRetained(retained, it) }
        ?.takeIf { it.size == retained.total }
        ?: return false
    val dir = File(cacheDir, "chunked_resend/${retained.transferId}")
        .apply { mkdirs() }
    var ok = true
    var sent = 0
    var stopped = false
    try {
        // Cancelled (or carrier-blocked) mid-resend: remaining
        // indices never go out.
        for (index in indices.takeWhile {
            ok && !stopped && !isCancelled(retained.transferId) && !isCarrierBlocked()
        }) {
            // Cumulative chunk pacing, like the original
            // dispatch: one process-wide rate window. Pack
            // resends keep the slow bulk pacing.
            val chunkPermit = CarrierBlockStore.paceChunkSend(
                if (retained.kind == E2eChunkRequest.KIND_PACK) {
                    CarrierBlockStore.PACK_CHUNK_PACING_MS
                } else {
                    CarrierBlockStore.CHUNK_PACING_MS
                },
            )
            // Recheck after the pacing wait (2026-12-15): a
            // cancel during it stops this chunk too.
            if (isCancelled(retained.transferId) || isCarrierBlocked()) {
                chunkPermit.release()
                stopped = true
            } else {
                sent++
                val name = retainedChunkFileName(retained, index)
                val file = File(dir, name)
                file.outputStream().use { it.write(chunks[index - 1]) }
                val outcome = envoyer.invoke(
                    recipients = retained.addresses.map { PhoneAddress.of(it) },
                    body = "",
                    attachments = listOf(
                        SendMediaMmsUseCase.AttachmentPayload(
                            file = file,
                            mimeType = "application/octet-stream",
                            displayName = name,
                        ),
                    ),
                    subId = subId,
                    conversationId = conversationId,
                )
                when (outcome) {
                    is Outcome.Success -> chunkPermit.bind(outcome.value.dispatched)
                    is Outcome.Failure -> chunkPermit.release()
                }
                if (outcome is Outcome.Failure) {
                    ok = false
                }
            }
        }
        // Stopped early by a carrier block: an honest failure,
        // not a silent partial (the manual-retry caller shows
        // its failure message; the automatic caller just waits
        // for the peer's next request after the pause).
        if (ok && sent < indices.size && isCarrierBlocked()) ok = false
    } finally {
        runCatching { dir.deleteRecursively() }
    }
    return ok
}

private fun splitRetained(
    retained: RetainedChunkTransfer,
    bytes: ByteArray,
): List<ByteArray>? = when (retained.kind) {
    E2eChunkRequest.KIND_MEDIA -> splitMediaChunks(bytes, retained.extension)
    E2eChunkRequest.KIND_STICKER -> splitSingleSticker(bytes)
    E2eChunkRequest.KIND_PACK -> splitStickerPackZip(bytes)
    else -> null
}

private fun retainedChunkFileName(retained: RetainedChunkTransfer, index: Int): String =
    when (retained.kind) {
        E2eChunkRequest.KIND_STICKER -> singleStickerChunkFileName(
            retained.transferId,
            index,
            retained.total,
            retained.extension,
        )
        E2eChunkRequest.KIND_PACK -> stickerPackChunkFileName(
            retained.transferId,
            index,
            retained.total,
        )
        else -> mediaChunkFileName(
            retained.transferId,
            index,
            retained.total,
            retained.extension,
        )
    }

/**
 * The sender half of missing-chunk recovery: a peer that
 * received only part of a chunked transfer asks for the rest
 * ([E2eChunkRequestHandler]), and this re-sends ONLY the
 * missing indices from the retained source
 * ([E2eChunkRetainedStore]) under the same transfer id — the
 * receiver's reassembly takes the latest copy per index, so a
 * duplicate is harmless and the transfer completes in place
 * instead of restarting as a fresh one. Requested media keys
 * for chunks the peer holds but cannot decrypt are re-sent via
 * [E2eSendManager.sendMediaKey] from the retained key store
 * (note the sent-key rows prune after ~24 h, so key re-send is
 * a shorter window than the 7-day chunk retention; a re-sent
 * chunk always carries a fresh key from the media gate anyway).
 *
 * The request is untrusted peer input, so everything is
 * validated against the retained metadata before anything is
 * sent: the requester must be one of the retained peer
 * addresses (canonical comparison), kind / extension / total
 * must match the retained transfer, missing indices must be
 * distinct and in range, and key file ids must belong to
 * chunks of this transfer (checked against the retained key's
 * original file name). Anything else is ignored silently.
 *
 * Rate-limited per (peer, transfer): at most one re-send batch
 * per [RESEND_INTERVAL_MS] and [MAX_RESENDS] batches total,
 * persisted ([AutomaticSignalClock], 2026-12-17) — in memory
 * a restart re-armed the budget and a repeated request after
 * an unlock drew another chunk burst. Only validated
 * requests claim a slot, so junk requests cannot burn a
 * real peer's budget. Never throws.
 */
@Singleton
class E2eChunkResender internal constructor(
    private val cacheDir: File,
    private val retainedStore: E2eChunkRetainedStore,
    private val envoyer: EnvoyerMessageUseCase,
    private val repo: ConversationRepository,
    private val mediaKeys: E2eMediaKeyStore,
    private val sendManager: E2eSendManager,
    private val cancelStore: HdTransferCancelStore? = null,
    private val attachmentDao: AttachmentDao? = null,
    private val deletionForwarder:
    com.relay.sms.sync.MessageMutationSyncForwarder? = null,
    // Carrier blocking (2026-12-11): a missing-chunk request
    // from a carrier-blocked address is not answered until the
    // backoff lifts — re-sending chunks is exactly the burst
    // the carrier just refused. Nullable with a null default
    // so hand-constructed tests keep compiling; Hilt provides
    // the real store.
    private val carrierBlockStore: CarrierBlockStore? = null,
    // User-blocked peers likewise earn no re-send. The live
    // request path is already cut (the receiver drops a
    // blocked sender's fragments before decrypt), so this is
    // the same gate at the send funnel, for any other caller.
    private val blockedRepo:
    com.relay.sms.domain.repository.BlockedNumberRepository? = null,
    // Manual Carrier-safe pauses automatic re-sends too.
    private val settings:
    com.relay.sms.domain.settings.AppSettingsSource? = null,
    // Persisted automatic-signal clocks (2026-12-17): the
    // re-send budget and immediate-retry attempts must
    // survive a process restart. Nullable for hand-built
    // tests (in-memory clock).
    signalClock: AutomaticSignalClock? = null,
) : E2eChunkRequestHandler {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        retainedStore: E2eChunkRetainedStore,
        envoyer: EnvoyerMessageUseCase,
        repo: ConversationRepository,
        mediaKeys: E2eMediaKeyStore,
        sendManager: E2eSendManager,
        cancelStore: HdTransferCancelStore,
        attachmentDao: AttachmentDao,
        deletionForwarder: com.relay.sms.sync.MessageMutationSyncForwarder,
        carrierBlockStore: CarrierBlockStore,
        blockedRepo: com.relay.sms.domain.repository.BlockedNumberRepository,
        settings: com.relay.sms.domain.settings.AppSettingsSource,
        signalClock: AutomaticSignalClock,
    ) : this(
        context.cacheDir,
        retainedStore,
        envoyer,
        repo,
        mediaKeys,
        sendManager,
        cancelStore,
        attachmentDao,
        deletionForwarder,
        carrierBlockStore,
        blockedRepo,
        settings,
        signalClock,
    )

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    private data class Validated(
        val retained: RetainedChunkTransfer,
        val missing: List<Int>,
        val keyIds: List<String>,
    )

    // Re-send clocks live in the persisted [clock]:
    // "chunk-resend:<requester>:<transfer>" (count = batches)
    // and "chunk-dispatch-retry:<transfer>:<index>" (count =
    // immediate retries). Bounded by the retained set: only
    // validated requests ever claim a slot.

    override suspend fun onChunkRequest(
        address: String,
        request: E2eChunkRequest,
        subId: Int?,
        now: Long,
    ) {
        runCatching {
            val requester = address.canonicalPhone()
            // User-blocked (2026-12-11): no re-send, and no
            // rate-limit slot claimed — the first request after
            // unblocking is answered at once. Fail-closed on a
            // blocked-read error, like the profile sender.
            val userBlocked = blockedRepo?.let { repo ->
                runCatching { repo.isBlocked(address) }.getOrDefault(true)
            } == true
            if (userBlocked) return@runCatching
            // Carrier-safe: automatic re-sends pause (manual
            // retry by the user is a different path and stays
            // available). No slot claimed.
            if (settings?.hydratedOrNull()?.sending?.carrierSafeMode == true) {
                return@runCatching
            }
            val validated = validate(requester, request, now)
                ?: return@runCatching
            if (!claimResendSlot(requester, validated.retained.transferId, now)) {
                return@runCatching
            }
            if (validated.missing.isNotEmpty()) {
                // The retained conversation id is authoritative;
                // fall back to the 1:1 lookup for entries retained
                // without one (a group keeps its retained
                // addresses either way — the router decides
                // group-MMS vs echo from them).
                val conversationId = validated.retained.conversationId
                    ?: repo.findOneToOneConversationId(requester)
                if (validated.retained.file.isFile) {
                    resendRetainedChunks(
                        envoyer = envoyer,
                        cacheDir = cacheDir,
                        retained = validated.retained,
                        indices = validated.missing,
                        conversationId = conversationId,
                        subId = subId,
                        isCancelled = {
                            cancelStore?.isCancelled(it) == true
                        },
                        isCarrierBlocked = {
                            carrierBlockStore?.anyBlocked(
                                validated.retained.addresses,
                            ) == true
                        },
                    )
                } else {
                    // Linked-device send still assembling on the
                    // hub: re-send the parts the hub actually
                    // received; indices that never reached the
                    // hub stay missing until the linked device
                    // re-sends them.
                    resendRetainedParts(
                        validated.retained,
                        validated.missing,
                        conversationId,
                        subId,
                    )
                }
            }
            for (fileId in validated.keyIds) {
                resendKey(requester, validated.retained, fileId, subId, now)
            }
        }.onFailure { Timber.w(it, "E2E: chunk re-send failed") }
    }

    /**
     * The peer cancelled this transfer: stop this side too.
     * Validated before anything is touched — the cancel must
     * name a transfer this peer actually takes part in: an
     * incoming transfer FROM them, or an outgoing retained
     * transfer TO them, with matching kind/ext/total. Then the
     * tombstone lands first (dispatch / re-send / recovery all
     * check it), the retained source is dropped, and the
     * transfer's rows delete whole and forward to linked
     * devices. A completed transfer is left alone: cancel only
     * ever stops an in-flight one, it is not delete-for-everyone.
     */
    override suspend fun onChunkCancel(
        address: String,
        cancel: E2eChunkCancelMessage.Cancel,
        now: Long,
    ) {
        runCatching {
            val peer = address.canonicalPhone()
            val rows = attachmentDao?.findChunkTransferRows(cancel.tid)
                .orEmpty()
                .filter { row ->
                    parseChunkTransfer(row.fileName)?.let { ref ->
                        ref.transferId == cancel.tid &&
                            ref.total == cancel.total &&
                            chunkKindMatches(ref.kindKey, cancel)
                    } == true
                }
            val retained = retainedStore.getMeta(cancel.tid, now)
            val incomingFromPeer = rows.any { row ->
                row.direction == 0 &&
                    row.address.canonicalPhone() == peer
            }
            val outgoingToPeer = retained != null &&
                retained.addresses.any { it.canonicalPhone() == peer } &&
                retained.total == cancel.total
            if (!incomingFromPeer && !outgoingToPeer) {
                return@runCatching
            }
            // Complete = every index present. An incoming
            // transfer that finished is not cancellable (cancel
            // is not delete-for-everyone). An outgoing one whose
            // chunks all dispatched keeps its rows too, but the
            // tombstone and retained drop still land: without
            // them a later missing-chunk request (another group
            // member still receiving) would re-send chunks the
            // cancelling peer already refused.
            val present = rows.mapNotNull { row ->
                parseChunkTransfer(row.fileName)?.index
            }.distinct()
            if (rows.isNotEmpty() && present.size >= cancel.total) {
                if (outgoingToPeer) {
                    cancelStore?.cancel(cancel.tid, now)
                    retainedStore.delete(cancel.tid)
                }
                return@runCatching
            }
            cancelStore?.cancel(cancel.tid, now)
            retainedStore.delete(cancel.tid)
            val leader = rows.firstOrNull() ?: return@runCatching
            val erased = repo.deleteMessage(
                leader.messageId,
                setOf(cancel.tid),
            )
            deletionForwarder?.onMessagesDeleted(
                erased.map { it to leader.conversationId },
            )
        }.onFailure { Timber.w(it, "E2E: chunk cancel failed") }
    }

    /**
     * The peer cancelled [transferId] over an established
     * direct channel (Kristin, 2026-12-31 zero-SMS cancel;
     * group fix 2027-01-01). The direct packet carries only
     * the transfer id, so kind/ext/total come from local
     * state — the retained metadata on the sending side, or
     * a chunk row's wire name on the receiving side — and
     * the cancel then runs the exact [onChunkCancel]
     * validation and stop as the SMS chunk-cancel.
     *
     * This is the group-media path: a group video is chunked
     * MMS to every member (direct streaming is 1:1 only), so
     * no direct-media gate ever polls the peer-cancelled set
     * for it — before this, a receiver whose direct channel
     * to the sender was open cancelled on that channel, the
     * SMS chunk-cancel was skipped as redundant, and the
     * sender's dispatch loop (which checks only the
     * tombstone) kept sending every remaining chunk even
     * after every receiver had cancelled.
     *
     * No retained entry and no chunk rows means a pure
     * direct stream: nothing to do here, the media gate
     * polls the peer-cancelled set and stops itself.
     * Never throws.
     */
    suspend fun onDirectTransferCancel(
        address: String,
        transferId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        runCatching {
            val tid = transferId.lowercase()
            val retained = retainedStore.getMeta(tid, now)
            val cancel = if (retained != null) {
                E2eChunkCancelMessage.Cancel(
                    tid = tid,
                    kind = if (retained.kind == E2eChunkRequest.KIND_MEDIA) {
                        E2eChunkRequestMessage.KIND_MEDIA
                    } else {
                        E2eChunkRequestMessage.KIND_STICKER
                    },
                    ext = if (retained.kind == E2eChunkRequest.KIND_PACK) {
                        "zip"
                    } else {
                        retained.extension
                    },
                    total = retained.total,
                )
            } else {
                val ref = attachmentDao?.findChunkTransferRows(tid)
                    .orEmpty()
                    .firstNotNullOfOrNull { parseChunkTransfer(it.fileName) }
                    ?: return@runCatching
                when {
                    ref.kindKey == "pack" -> E2eChunkCancelMessage.Cancel(
                        tid,
                        E2eChunkRequestMessage.KIND_STICKER,
                        "zip",
                        ref.total,
                    )
                    ref.kindKey.startsWith("m:") -> E2eChunkCancelMessage.Cancel(
                        tid,
                        E2eChunkRequestMessage.KIND_MEDIA,
                        ref.kindKey.removePrefix("m:"),
                        ref.total,
                    )
                    ref.kindKey.startsWith("s:") -> E2eChunkCancelMessage.Cancel(
                        tid,
                        E2eChunkRequestMessage.KIND_STICKER,
                        ref.kindKey.removePrefix("s:"),
                        ref.total,
                    )
                    else -> return@runCatching
                }
            }
            if (!E2eChunkCancelMessage.isValid(cancel)) return@runCatching
            onChunkCancel(address, cancel, now)
        }.onFailure { Timber.w(it, "E2E: direct chunk cancel failed") }
    }

    /** Wire kind/ext of [cancel] against a chunk row's kind key. */
    private fun chunkKindMatches(
        kindKey: String,
        cancel: E2eChunkCancelMessage.Cancel,
    ): Boolean = when (cancel.kind) {
        E2eChunkRequestMessage.KIND_MEDIA -> kindKey == "m:${cancel.ext}"
        else -> if (cancel.ext == "zip") {
            kindKey == "pack"
        } else {
            kindKey == "s:${cancel.ext}"
        }
    }

    private fun validate(
        requester: String,
        request: E2eChunkRequest,
        now: Long,
    ): Validated? {
        // A cancelled transfer is never re-sent, whatever asks.
        if (cancelStore?.isCancelled(request.tid) == true) return null
        // Carrier blocking (2026-12-11): never answer a chunk
        // request from a blocked address — and never claim the
        // rate-limit slot for it, so the peer's first request
        // after the pause is answered at once.
        if (carrierBlockStore?.isBlocked(requester, now) == true) return null
        val retained = retainedStore.getMeta(request.tid, now) ?: return null
        val missing = request.missing.distinct().sorted()
        val keyIds = request.key.distinct()
        val packWithoutExt = request.ext.isNullOrBlank() &&
            retained.kind == E2eChunkRequest.KIND_PACK
        val extMatches = packWithoutExt ||
            request.ext?.equals(retained.extension, ignoreCase = true) == true
        val valid = listOf(
            request.kind == retained.kind,
            extMatches,
            request.total == retained.total,
            retained.addresses.any { it.canonicalPhone() == requester },
            missing.size <= retained.total,
            missing.all { it in 1..retained.total },
            keyIds.size <= retained.total,
            keyIds.all { FILE_ID_PATTERN.matches(it) },
            missing.isNotEmpty() || keyIds.isNotEmpty(),
        ).all { it }
        return if (valid) Validated(retained, missing, keyIds) else null
    }

    /** Re-sends individual retained parts (hub-assembling transfer). */
    private suspend fun resendRetainedParts(
        retained: RetainedChunkTransfer,
        indices: List<Int>,
        conversationId: Long?,
        subId: Int?,
    ) {
        val dir = File(cacheDir, "chunked_resend/${retained.transferId}")
            .apply { mkdirs() }
        try {
            val available = indices.mapNotNull { index ->
                retainedStore.partBytes(retained.transferId, index)
                    ?.let { bytes -> index to bytes }
            }
            var sent = 0
            var stopped = false
            for ((index, bytes) in available.takeWhile {
                !stopped &&
                    cancelStore?.isCancelled(retained.transferId) != true &&
                    carrierBlockStore?.anyBlocked(retained.addresses) != true
            }) {
                // Cumulative chunk pacing, like every chunk
                // loop; pack parts keep the slow bulk pacing.
                val chunkPermit = CarrierBlockStore.paceChunkSend(
                    if (retained.kind == E2eChunkRequest.KIND_PACK) {
                        CarrierBlockStore.PACK_CHUNK_PACING_MS
                    } else {
                        CarrierBlockStore.CHUNK_PACING_MS
                    },
                )
                if (cancelStore?.isCancelled(retained.transferId) == true ||
                    carrierBlockStore?.anyBlocked(retained.addresses) == true
                ) {
                    chunkPermit.release()
                    stopped = true
                } else {
                    sent++
                    val name = retainedChunkFileName(retained, index)
                    val file = File(dir, name)
                    file.outputStream().use { it.write(bytes) }
                    val outcome = envoyer.invoke(
                        recipients = retained.addresses.map { PhoneAddress.of(it) },
                        body = "",
                        attachments = listOf(
                            SendMediaMmsUseCase.AttachmentPayload(
                                file = file,
                                mimeType = "application/octet-stream",
                                displayName = name,
                            ),
                        ),
                        subId = subId,
                        conversationId = conversationId,
                    )
                    when (outcome) {
                        is Outcome.Success -> chunkPermit.bind(outcome.value.dispatched)
                        is Outcome.Failure -> chunkPermit.release()
                    }
                    if (outcome is Outcome.Failure) stopped = true
                }
            }
        } finally {
            runCatching { dir.deleteRecursively() }
        }
    }

    private suspend fun resendKey(
        requester: String,
        retained: RetainedChunkTransfer,
        fileId: String,
        subId: Int?,
        now: Long,
    ) {
        val key = mediaKeys.get(fileId) ?: return
        // The retained key's original name is the chunk wire
        // name; only re-send keys that belong to THIS transfer,
        // so a chunk request cannot be used to pull keys for
        // unrelated files (the media-key request path has its
        // own limits for that).
        val name = key.fileName ?: return
        val belongs = when (retained.kind) {
            E2eChunkRequest.KIND_MEDIA -> parseMediaChunk(name)?.let {
                it.transferId == retained.transferId &&
                    it.extension == retained.extension
            } == true
            E2eChunkRequest.KIND_STICKER -> parseSingleStickerChunk(name)?.let {
                it.transferId == retained.transferId &&
                    it.extension == retained.extension
            } == true
            else -> parseStickerPackChunk(name)?.transferId == retained.transferId
        }
        if (belongs) {
            sendManager.sendMediaKey(
                requester,
                E2eMediaKeyMessage.encode(key),
                now,
                subId,
            )
        }
    }

    private fun claimResendSlot(requester: String, tid: String, now: Long): Boolean =
        clock.tryClaim(
            "chunk-resend:$requester:$tid",
            now,
            RESEND_INTERVAL_MS,
            MAX_RESENDS,
        )

    /**
     * On-the-spot retry of ONE chunk whose MMS dispatch
     * Android/carrier just reported failed (Kristin,
     * 2026-12-16): instead of leaving a hole for the
     * receiver's stall recovery minutes later, re-send
     * exactly that index from the retained source after a
     * short backoff. Bounded ([MAX_DISPATCH_RETRIES] per
     * index, growing backoff) and gated like every
     * automatic re-send: never for a cancelled transfer,
     * never while Carrier-safe is on, never to a
     * carrier-blocked or user-blocked address — a failure
     * caused by carrier blocking must not earn an instant
     * second burst. Gates recheck after the backoff.
     *
     * Duplicate safety: an ambiguous failure may mean the
     * MMSC accepted the chunk anyway; the retry is the
     * same transfer id + index + bytes, and receiver
     * reassembly keeps the latest copy per index, so the
     * worst case is one redundant chunk MMS (counted in
     * diagnostics like every dispatched MMS), never a
     * confused or doubled transfer. The failed row stays
     * FAILED in the thread; the retry is a new row under
     * the same wire name, like a peer-requested re-send.
     * Never throws.
     */
    suspend fun onChunkDispatchFailed(
        chunkWireName: String?,
        now: Long = System.currentTimeMillis(),
    ) {
        runCatching {
            val ref = parseChunkTransfer(chunkWireName)
                ?: return@runCatching
            if (cancelStore?.isCancelled(ref.transferId) == true) {
                return@runCatching
            }
            val retained = retainedStore.getMeta(ref.transferId, now)
                ?: return@runCatching
            if (retained.total != ref.total) return@runCatching
            // Persisted attempt budget: a restart must not
            // re-arm immediate retries for the same chunk.
            val attemptKey = "chunk-dispatch-retry:${ref.transferId}:${ref.index}"
            if (!clock.tryClaim(attemptKey, now, 0L, MAX_DISPATCH_RETRIES)) {
                return@runCatching
            }
            val attempt = clock.get(attemptKey)?.count ?: 1
            // Backoff before the retry: a transient MMSC
            // refusal often clears in seconds; a carrier
            // block notice arriving meanwhile is caught by
            // the gate recheck below.
            delay(DISPATCH_RETRY_BACKOFF_MS * attempt)
            if (cancelStore?.isCancelled(ref.transferId) == true) {
                return@runCatching
            }
            if (settings?.hydratedOrNull()?.sending
                    ?.carrierSafeMode == true
            ) {
                return@runCatching
            }
            if (carrierBlockStore?.anyBlocked(retained.addresses)
                == true
            ) {
                return@runCatching
            }
            val userBlocked = blockedRepo?.let { repo ->
                retained.addresses.any { address ->
                    runCatching { repo.isBlocked(address) }
                        .getOrDefault(true)
                }
            } == true
            if (userBlocked) return@runCatching
            Timber.i(
                "E2E: immediate retry %d of chunk %d/%d",
                attempt,
                ref.index,
                ref.total,
            )
            val conversationId = retained.conversationId
                ?: retained.addresses.firstOrNull()?.let {
                    repo.findOneToOneConversationId(
                        it.canonicalPhone(),
                    )
                }
            if (retained.file.isFile) {
                resendRetainedChunks(
                    envoyer = envoyer,
                    cacheDir = cacheDir,
                    retained = retained,
                    indices = listOf(ref.index),
                    conversationId = conversationId,
                    isCancelled = {
                        cancelStore?.isCancelled(it) == true
                    },
                    isCarrierBlocked = {
                        carrierBlockStore?.anyBlocked(
                            retained.addresses,
                        ) == true
                    },
                )
            } else {
                resendRetainedParts(
                    retained,
                    listOf(ref.index),
                    conversationId,
                    null,
                )
            }
        }.onFailure {
            Timber.w(it, "E2E: chunk dispatch retry failed")
        }
    }

    companion object {
        /** Immediate retries per chunk index on dispatch failure. */
        const val MAX_DISPATCH_RETRIES: Int = 2

        /** First immediate-retry backoff; multiplied per attempt. */
        const val DISPATCH_RETRY_BACKOFF_MS: Long = 5_000L

        /** Minimum spacing between re-send batches per (peer, transfer). */
        const val RESEND_INTERVAL_MS: Long = 10L * 60 * 1000

        /** Re-send batches per (peer, transfer) before refusing. */
        const val MAX_RESENDS: Int = 5

        private val FILE_ID_PATTERN = Regex("[0-9a-f]{16}")
    }
}
