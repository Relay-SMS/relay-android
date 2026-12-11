/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

// The file is named for the bubble, not for its single data class
// ([StickerPackTransferUi]) — the file-name rule is suppressed file-wide.
@file:Suppress("MatchingDeclarationName")

package com.relay.sms.stickers

import android.content.Context
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import coil.ImageLoader
import coil.request.ImageRequest
import com.relay.sms.R
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.stickers.RelayPackManifest
import com.relay.sms.data.stickers.SignalPackMessage
import com.relay.sms.data.stickers.StickerPackOfferAttachment
import com.relay.sms.data.stickers.StickerPackOfferMessage
import com.relay.sms.data.stickers.StickerPackTransfer
import com.relay.sms.data.stickers.parseMediaChunk
import com.relay.sms.data.stickers.parseRelayManifest
import com.relay.sms.data.stickers.parseSingleStickerChunk
import com.relay.sms.data.stickers.parseStickerPackChunk
import com.relay.sms.data.stickers.stickerPackTransfers
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.e2e.ChunkRecoveryManager
import com.relay.sms.e2e.E2eChunkRequestMessage
import com.relay.sms.e2e.E2eMediaResolver
import com.relay.sms.sync.client.ClientDownloadState
import com.relay.sms.ui.components.BubbleMenu
import com.relay.sms.ui.components.BubbleMenuToggles
import com.relay.sms.ui.components.BubbleReactionOverlay
import com.relay.sms.ui.components.BubbleTimestamp
import com.relay.sms.ui.components.GroupMessageAvatar
import com.relay.sms.ui.components.QuickReactionConfig
import com.relay.sms.ui.components.SmartActionPill
import com.relay.sms.ui.components.groupMessageRowStartPadding
import com.relay.sms.ui.components.jumpHighlightRing
import com.relay.sms.ui.components.rememberAttachmentOpener
import com.relay.sms.ui.screens.thread.E2eMediaResolverEntryPoint
import com.relay.sms.ui.screens.thread.isLastOfGroupSenderRun
import com.relay.sms.ui.screens.thread.isLastOfSenderRun
import com.relay.sms.ui.screens.thread.isLastOutgoingOfRun
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.bubbleIncomingColor
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolveBubbleColors
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * One chunk message's place in its pack transfer, for the thread
 * list: the leader renders the one pack bubble, every other chunk
 * message renders nothing. The bubble date is the leader's
 * (first chunk, original received date); [lastMessage] carries
 * status and the expiry/recovery clocks only.
 */
/** Receiving card hides after this long without a new chunk. */
private const val RECEIVING_CARD_EXPIRY_MS = 24L * 60 * 60 * 1000

/** Sending card flips to failure + retry after this long without a new chunk. */
private const val SENDING_STALL_MS = 10L * 60 * 1000

/**
 * How often a rendered receiving card re-checks chunk recovery.
 * The manager's stall/backoff gates decide whether a request
 * actually goes out, so this only bounds how long a card that
 * was rendered before the stall threshold waits — recovery must
 * never depend on a tap or a re-render.
 */
private const val CHUNK_RECOVERY_RECHECK_MS = 60_000L

/**
 * Whether an unclassified incoming encrypted-media row is a
 * pending chunk of an already-visible HD transfer (the caller
 * checks an incomplete transfer from the same sender exists):
 * its stored name is a relay-media part and its key — which
 * carries the chunk name — has not landed yet.
 */
internal fun shouldSuppressPendingChunkRow(
    incoming: Boolean,
    encrypted: Boolean,
    soleStoredFileName: String?,
    keyNameKnown: Boolean,
): Boolean = incoming && encrypted && !keyNameKnown &&
    RelayMediaFilename.parse(soleStoredFileName) != null

/** The transfer-map key for a chunk wire name, or null when not a chunk. */
internal fun chunkTransferKey(fileName: String?): String? {
    val packChunk = parseStickerPackChunk(fileName)
    val singleChunk = if (packChunk == null) parseSingleStickerChunk(fileName) else null
    val mediaChunk = if (packChunk == null && singleChunk == null) {
        parseMediaChunk(fileName)
    } else {
        null
    }
    return packChunk?.transferId
        ?: singleChunk?.let { "${it.transferId}:s:${it.extension}" }
        ?: mediaChunk?.let { "${it.transferId}:m:${it.extension}" }
}

/** The 1-based chunk index in a chunk wire name, or null. */
internal fun chunkIndexForFileName(fileName: String?): Int? =
    parseStickerPackChunk(fileName)?.index
        ?: parseSingleStickerChunk(fileName)?.index
        ?: parseMediaChunk(fileName)?.index

/** The latest incomplete incoming HD media transfer from [address], if any. */
internal fun activeIncomingMediaTransfer(
    transfers: List<StickerPackTransfer>,
    leaderAddress: (StickerPackTransfer) -> String?,
    address: String,
): StickerPackTransfer? = transfers.lastOrNull { transfer ->
    transfer.incoming &&
        !transfer.complete &&
        transfer.mediaExtension != null &&
        leaderAddress(transfer) == address
}

/**
 * The active transfer an unclassified pending part belongs to,
 * or null when the row must render on its own (see
 * [shouldSuppressPendingChunkRow]).
 */
internal fun pendingChunkActiveTransfer(
    transfers: List<StickerPackTransfer>,
    messagesById: Map<Long, Message>,
    offerMessage: StickerPackOfferMessage,
    keyFileName: String?,
): StickerPackTransfer? {
    val message = messagesById[offerMessage.messageId]
    val sole = message?.attachments?.singleOrNull()
    val suppress = shouldSuppressPendingChunkRow(
        incoming = offerMessage.incoming,
        encrypted = message?.encrypted == true,
        soleStoredFileName = sole?.fileName,
        keyNameKnown = keyFileName != null,
    )
    return if (suppress) {
        activeIncomingMediaTransfer(
            transfers,
            { messagesById[it.leaderMessageId]?.address },
            offerMessage.address,
        )
    } else {
        null
    }
}

/**
 * Identity of one completed transfer's materialization inputs:
 * the transfer plus where its chunk bytes currently live. The
 * thread-open pass runs once per signature — a tablet download
 * landing changes a chunk localUri and re-runs that transfer,
 * an unrelated chunk arrival re-runs nothing.
 */
internal fun hdMaterializationSignature(ui: StickerPackTransferUi): String =
    ui.transfer.transferId + "|" +
        ui.chunkAttachments.joinToString(",") { it.localUri }

data class StickerPackTransferUi(
    val transfer: StickerPackTransfer,
    /** The present chunks' attachments, in chunk order. */
    val chunkAttachments: List<Attachment>,
    /** This chunk row is the transfer's anchor — it renders the
     * one bubble (see StickerPackTransfer.anchorMessageId). */
    val isAnchor: Boolean,
    /** First chunk: caption/reaction identity, wherever it sits. */
    val leaderMessage: Message,
    val lastMessage: Message,
    val showTimestamp: Boolean,
    val showStatus: Boolean,
    val showSenderAvatar: Boolean,
    /**
     * Outgoing only: chunk indices whose latest row is FAILED.
     * The sending card surfaces failure + retry immediately on
     * this, without waiting out the stall timer — a transfer
     * whose rows all exist reads "complete" even when a chunk
     * MMS failed, and the last chunk's status pill alone would
     * hide an earlier chunk's failure.
     */
    val failedChunkCount: Int = 0,
    /** Transferred/total bytes for the HD status pill (see [hdTransferBytes]). */
    val transferBytes: HdTransferBytes = HdTransferBytes(0L, 0L),
    /**
     * This row's 1-based chunk index, when its key has landed.
     * The unseen count reads it off the rows: a duplicate chunk
     * replaces its part's latest copy in [StickerPackTransfer.parts],
     * so parts alone cannot tell whether the transfer was already
     * whole at the reader's seen boundary.
     */
    val chunkIndex: Int? = null,
)

/**
 * Transfer classification for one thread, plus the incoming
 * encrypted-media rows whose key has not landed yet. Those rows
 * are unclassified — chunk or whole photo, nobody knows — so
 * the scroll-down unseen count must not count them until the
 * key arrives (Kristin 2026-12-06).
 */
data class StickerPackTransferState(
    val transfers: Map<Long, StickerPackTransferUi>,
    val pendingEncryptedMediaIds: Set<Long>,
    /**
     * True while the key-names flow has not made its first
     * read and some encrypted part's name is still unknown:
     * those rows are not yet classified, so they must render
     * nothing rather than flash a grey receiving card each
     * on thread open (Kristin 2026-12-07). Once the flow
     * emits, a genuinely keyless part shows its card.
     */
    val classificationPending: Boolean = false,
)

/**
 * Whether transfer classification is still waiting on its
 * first key-names read: the flow has not emitted and at
 * least one encrypted part's name is not already known
 * (from the process cache). Pure for tests.
 */
internal fun hdClassificationPending(
    relayFileIds: List<String>,
    knownNames: Map<String, String?>,
    namesFlowEmitted: Boolean,
): Boolean = !namesFlowEmitted &&
    relayFileIds.any { it !in knownNames }

/**
 * Recognises every sticker-pack chunk transfer in this thread,
 * keyed by chunk message id.
 *
 * A received ENCRYPTED pack is the case that used to break: the
 * stored attachment rows carry only the relay-media part name
 * (`relay-media-<id>.bin`), so chunk detection on the stored name
 * never matched, the install offer never fired, and each chunk
 * rendered as a hash-named file bubble whose Open button handed
 * the zip part to other apps. The chunk name lives in the media
 * key's metadata, so detection resolves effective names through
 * [E2eMediaResolver.observeKeyNames] first — a chunk whose key is
 * still pending keeps its pending row and joins the pack bubble
 * the moment the key lands. Plain, outgoing and client-mode
 * (tablet) rows already carry the chunk name.
 *
 * Only a message that IS a chunk collapses: blank body, no reply
 * quote, the chunk its sole attachment — anything else renders
 * exactly as before.
 */
@Composable
fun rememberStickerPackTransfers(
    messages: List<Message>,
): Map<Long, StickerPackTransferUi> =
    rememberStickerPackTransferState(messages).transfers

@Composable
fun rememberStickerPackTransferState(
    messages: List<Message>,
): StickerPackTransferState {
    val context = LocalContext.current
    val resolver = rememberMediaResolver(context)
    val relayFileIds = remember(messages) {
        messages
            .filter { it.isIncoming && it.encrypted }
            .flatMap { it.attachments }
            .mapNotNull { RelayMediaFilename.parse(it.fileName) }
            .distinct()
    }
    val keyNamesFlow = remember(resolver, relayFileIds) {
        resolver.observeKeyNames(relayFileIds)
    }
    // Null until the flow's first Room read lands: an empty
    // map read as "every key missing", so each encrypted HD
    // chunk flashed its grey receiving card on thread open
    // before classification claimed it (Kristin 2026-12-07).
    // Names read earlier this process seed classification
    // synchronously, so a reopen classifies in the first
    // frame; the pending flag covers the first open.
    val cachedKeyNames = remember(resolver, relayFileIds) {
        resolver.cachedKeyNames(relayFileIds)
    }
    val collectedKeyNames by keyNamesFlow.collectAsStateWithLifecycle(
        initialValue = null,
    )
    // Accumulate across flow recreations: each chunk arrival
    // changes relayFileIds, recreating the flow, whose initial
    // empty map used to un-classify every chunk for a frame —
    // the progress card collapsed into per-chunk bubbles and
    // back, jumping the thread up/down per chunk (Kristin
    // 2026-12-03). Names only ever accumulate.
    var accumulatedKeyNames by remember {
        mutableStateOf<Map<String, String?>>(emptyMap())
    }
    LaunchedEffect(collectedKeyNames) {
        val collected = collectedKeyNames
        if (!collected.isNullOrEmpty()) {
            accumulatedKeyNames = accumulatedKeyNames + collected
        }
    }
    val keyNames = remember(accumulatedKeyNames, collectedKeyNames, cachedKeyNames) {
        cachedKeyNames + accumulatedKeyNames + collectedKeyNames.orEmpty()
    }
    val classificationPending = hdClassificationPending(
        relayFileIds = relayFileIds,
        knownNames = keyNames,
        namesFlowEmitted = collectedKeyNames != null,
    )
    val result = remember(messages, keyNames, classificationPending) {
        val offerMessages = messages.map { message ->
            val sole = message.attachments.singleOrNull()
            // Body may carry the caption (HD media leader chunk);
            // the chunk file name is the real gate.
            val chunkAttachment = sole?.takeIf {
                message.replyToMessageId == null && !it.isAudio
            }
            StickerPackOfferMessage(
                messageId = message.id,
                incoming = message.isIncoming,
                body = message.body,
                attachments = listOfNotNull(
                    chunkAttachment?.let { attachment ->
                        val fileId = RelayMediaFilename.parse(attachment.fileName)
                        StickerPackOfferAttachment(
                            attachmentId = attachment.id,
                            // Encrypted part: the ORIGINAL name from
                            // the key metadata, null while pending.
                            fileName = if (fileId != null) {
                                keyNames[fileId]
                            } else {
                                attachment.fileName
                            },
                        )
                    },
                ),
                address = message.address,
            )
        }
        val pendingEncryptedMediaIds = messages
            .filter { message ->
                if (!message.isIncoming || !message.encrypted) {
                    false
                } else {
                    val sole = message.attachments.singleOrNull()
                    val fileId = sole?.let {
                        RelayMediaFilename.parse(it.fileName)
                    }
                    fileId != null && keyNames[fileId] == null
                }
            }
            .mapTo(mutableSetOf()) { it.id }
        val transfers = stickerPackTransfers(offerMessages)
        if (transfers.isEmpty()) {
            return@remember StickerPackTransferState(
                transfers = emptyMap(),
                pendingEncryptedMediaIds = pendingEncryptedMediaIds,
                classificationPending = classificationPending,
            )
        }
        val messagesById = messages.associateBy { it.id }
        // Index by id once: `messages.indexOf(lastMessage)` per
        // transfer scanned the whole window (now chunk rows
        // included) for every transfer on every emission.
        val indexById = messages.withIndex().associate { (index, message) ->
            message.id to index
        }
        val attachmentsById = messages.flatMap { it.attachments }.associateBy { it.id }
        val uiByTransfer = transfers.associateWith { transfer ->
            val lastMessage = messagesById.getValue(transfer.lastMessageId)
            val leaderMessage = messagesById.getValue(transfer.leaderMessageId)
            // Run rules judge the bubble at its leader position
            // against the next VISIBLE message after the leader
            // (skipping this transfer's hidden chunks) — judging
            // at the last chunk re-dated a late completion.
            val ownChunkIds = transfer.parts.map { it.messageId }.toSet()
            val nextAfterLeader = indexById[transfer.leaderMessageId]
                ?.let { start ->
                    messages.subList(start + 1, messages.size)
                        .firstOrNull { it.id !in ownChunkIds }
                }
            val chunkAttachments = transfer.parts.map {
                attachmentsById.getValue(it.attachmentId)
            }
            val senderPreviewBytes = if (!transfer.incoming) {
                val ext = transfer.mediaExtension ?: transfer.singleStickerExtension
                ext?.let {
                    File(
                        context.cacheDir,
                        "chunked_media/${transfer.transferId}.$it",
                        // length() alone: 0 for a missing file, one
                        // stat instead of exists()+length()+length()
                        // per outgoing transfer per classification.
                    ).length().takeIf { it > 0L }
                }
            } else {
                null
            }
            StickerPackTransferUi(
                transfer = transfer,
                chunkAttachments = chunkAttachments,
                transferBytes = hdTransferBytes(
                    presentBytes = chunkAttachments.sumOf { it.sizeBytes },
                    presentParts = transfer.parts.size,
                    totalParts = transfer.total,
                    exactTotalBytes = senderPreviewBytes,
                ),
                isAnchor = false,
                leaderMessage = leaderMessage,
                lastMessage = lastMessage,
                showTimestamp = isLastOfSenderRun(leaderMessage, nextAfterLeader),
                showStatus = isLastOutgoingOfRun(leaderMessage, nextAfterLeader),
                showSenderAvatar = isLastOfGroupSenderRun(leaderMessage, nextAfterLeader),
                // Parts are latest-copy-per-index, so a re-sent
                // chunk's fresh row clears its failure here. A
                // window-sliced transfer (first part not loaded)
                // never counts failures: a re-sent copy may sit
                // outside the window, and the tail alone must not
                // brand a delivered send as failed.
                failedChunkCount = if (
                    transfer.incoming ||
                    hdTransferWindowSliced(transfer.parts.map { it.index })
                ) {
                    0
                } else {
                    transfer.parts.count {
                        messagesById.getValue(it.messageId).status ==
                            Message.Status.FAILED
                    }
                },
            )
        }
        // Every chunk message maps to its transfer — including a
        // re-sent duplicate chunk, which hides like any member.
        val byKey = transfers.associateBy {
            Triple(
                it.transferId + (
                    it.singleStickerExtension?.let { ext -> ":s:$ext" }
                        ?: it.mediaExtension?.let { ext -> ":m:$ext" }
                        ?: ""
                    ),
                it.incoming,
                messagesById.getValue(it.leaderMessageId).address,
            )
        }
        val transfersByMessageId = buildMap {
            for (offerMessage in offerMessages) {
                for (attachment in offerMessage.attachments) {
                    val chunkKey = chunkTransferKey(attachment.fileName)
                    if (chunkKey != null) {
                        val transfer = byKey[
                            Triple(chunkKey, offerMessage.incoming, offerMessage.address),
                        ]
                        if (transfer != null) {
                            put(
                                offerMessage.messageId,
                                uiByTransfer.getValue(transfer).copy(
                                    isAnchor = offerMessage.messageId == transfer.anchorMessageId,
                                    chunkIndex = chunkIndexForFileName(
                                        attachment.fileName,
                                    ),
                                ),
                            )
                        }
                    } else {
                        // A chunk whose key has not landed yet is
                        // unclassified for a few frames: without
                        // this it flashed its own full-height
                        // pending card below the transfer card
                        // (and auto-scrolled to it), jumping the
                        // thread on every chunk (Kristin
                        // 2026-12-06). While an incomplete
                        // incoming HD transfer from the same
                        // sender is on screen, the pending part
                        // is that transfer's next chunk with
                        // overwhelming probability — hide it as a
                        // non-leader member until its key lands
                        // and real classification takes over. A
                        // genuinely separate photo is only hidden
                        // until its key arrives or the transfer
                        // completes, whichever is first.
                        val active = pendingChunkActiveTransfer(
                            transfers,
                            messagesById,
                            offerMessage,
                            attachment.fileName,
                        )
                        if (active != null) {
                            put(
                                offerMessage.messageId,
                                uiByTransfer.getValue(active).copy(isAnchor = false),
                            )
                        }
                    }
                }
            }
        }
        StickerPackTransferState(
            transfers = transfersByMessageId,
            pendingEncryptedMediaIds = pendingEncryptedMediaIds,
            classificationPending = classificationPending,
        )
    }
    // A completed HD media transfer reassembles to its cache file
    // even when it renders inside a photo stack (the stack reads
    // that file; the chunk bubble that used to write it may never
    // compose). The sender's preview copy already sits there.
    val completeMedia = result.transfers.values
        .filter { it.isAnchor && it.transfer.complete && it.transfer.mediaExtension != null }
        .distinctBy { it.transfer.transferId }
    // Bumped when a reassembled file lands: the stack front
    // reads the cache file at compose time, so without a state
    // change it keeps the grey placeholder that covered the
    // front photo while reassembly was still running.
    var reassembledIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Signatures already materialized in this composition. The
    // effect below re-runs whenever ANY transfer's chunk
    // localUris change; without this it re-validated every
    // completed HD file in the window each time, and the
    // reassembledIds bump then invalidated the caller's whole
    // image-group computation — on every thread open, even
    // when every file was already on disk (Kristin 2026-12-07,
    // E2E HD thread-open lag). A signature carries the chunk
    // localUris, so tablet bytes landing by download still
    // re-run exactly that transfer (grey stack until scroll,
    // Kristin 2026-12-04).
    val materializedSignatures = remember { mutableSetOf<String>() }
    LaunchedEffect(
        completeMedia.map { ui ->
            ui.transfer.transferId to ui.chunkAttachments.map { it.localUri }
        },
    ) {
        // NonCancellable: the effect key changes on every chunk
        // arrival of a LATER member, which used to cancel this
        // front transfer's reassembly mid-flight and restart it
        // — the Dec-04 grey-front fix (reassembledIds bump)
        // never got its landing to bump for.
        // Newest first: the transfers on the first screen
        // materialize before the ones far up the window.
        val pending = completeMedia
            .sortedByDescending { it.lastMessage.date }
            .filter { ui ->
                hdMaterializationSignature(ui) !in materializedSignatures
            }
        if (pending.isEmpty()) return@LaunchedEffect
        val landed = withContext(Dispatchers.IO + NonCancellable) {
            val ids = mutableSetOf<String>()
            for (ui in pending) {
                val ext = ui.transfer.mediaExtension ?: continue
                val dir = File(context.cacheDir, "chunked_media").apply { mkdirs() }
                val out = File(dir, "${ui.transfer.transferId}.$ext")
                // Only a file that was NOT already valid needs
                // the reassembledIds bump: bumping for files
                // that were sitting on disk forced a full
                // regroup/recompose on every open for nothing.
                val alreadyValid = chunkedCacheFileValid(out, ext)
                // Repair, don't just trust non-empty: a bad cache
                // file stranded the stack front grey across
                // leave/re-enter (Kristin 2026-12-06).
                val materialized = materializeChunkedMediaFile(out, ext) {
                    reassemblePackZip(context, resolver, ui)
                }
                if (materialized) {
                    materializedSignatures += hdMaterializationSignature(ui)
                    if (!alreadyValid) ids += ui.transfer.transferId
                }
            }
            ids
        }
        if (landed.isNotEmpty()) reassembledIds = reassembledIds + landed
    }
    // New map identity once files land, so the caller's
    // image-group computation re-reads the front file.
    return remember(result, reassembledIds) {
        result.copy(transfers = result.transfers.toMap())
    }
}

/**
 * The one bubble a whole sticker-pack transfer renders as: the
 * sticker icon, the pack's own title (from the manifest inside
 * chunk 1 — never the hash file name), its sticker count, and —
 * for a received pack that is not installed yet — an
 * "Add Stickers" button that reassembles the chunks (decrypting
 * encrypted parts through [E2eMediaResolver]) and installs the
 * pack in Relay through the ungated received-pack path. The
 * sender's bubble is the same minus the button. Tap/long-press
 * opens the usual bubble menu for the leader message.
 */
@Suppress("LongParameterList")
@Composable
fun StickerPackBubble(
    message: Message,
    ui: StickerPackTransferUi,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    customBubbleColorArgb: Int?,
    downloadStates: Map<Long, ClientDownloadState>,
    onRequestDownload: ((Long) -> Unit)?,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    onRetryChunkedTransfer: ((String, String, Boolean) -> Unit)? = null,
    onCancelChunkedTransfer: ((ChunkedTransferCancelRequest) -> Unit)? = null,
    viewModel: StickerPackViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val resolver = rememberMediaResolver(context)
    val scope = rememberCoroutineScope()
    // Cancelled: the card is gone even if a chunk already in
    // flight lands after the rows were deleted.
    if (rememberHdCancelStore()
            ?.isCancelled(ui.transfer.transferId) == true
    ) {
        return
    }
    val cs = MaterialTheme.colorScheme
    val isOut = message.isOutgoing
    val bubbleColors = resolveBubbleColors(
        isOutgoing = isOut,
        encrypted = ui.lastMessage.encrypted,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    val textColor = if (isOut) bubbleColors.text else cs.onSurface
    val shape = RoundedCornerShape(24.dp)
    val transfer = ui.transfer

    // Client mode (tablet): chunk bytes live on the hub until
    // downloaded — auto-request like the download tile does, so
    // the title and the install button come alive on their own.
    val needsDownload = ui.chunkAttachments.filter { attachment ->
        attachment.localUri.isBlank() && attachment.hubAttachmentId != null &&
            downloadStates[attachment.id].let {
                it == null || it is ClientDownloadState.NotDownloaded
            }
    }.map { it.id }
    LaunchedEffect(needsDownload, onRequestDownload) {
        if (onRequestDownload != null) needsDownload.forEach(onRequestDownload)
    }

    ChunkRecoveryTrigger(message, ui)

    // The pack's own name: the manifest is the zip's first entry,
    // so chunk 1 alone names the pack even before the rest lands.
    val firstChunk = ui.chunkAttachments.firstOrNull()
        ?.takeIf { transfer.parts.firstOrNull()?.index == 1 }
    val manifest by produceState<RelayPackManifest?>(
        initialValue = null,
        firstChunk?.id,
        firstChunk?.localUri,
    ) {
        value = firstChunk?.let { attachment ->
            withContext(Dispatchers.IO) {
                readChunkBytes(context, resolver, attachment)
                    ?.let { packManifestOf(it) }
            }
        }
    }
    val packManifest = manifest
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    var installing by remember(transfer.transferId) { mutableStateOf(false) }
    var failed by remember(transfer.transferId) { mutableStateOf(false) }
    var installedHere by remember(transfer.transferId) { mutableStateOf(false) }
    val installed = installedHere ||
        (packManifest?.id != null && packs.any { it.id == packManifest.id })
    val canInstall = transfer.incoming && transfer.complete && packManifest != null &&
        !installed && !installing

    // A receiving card with no recent progress expires: the
    // recipient has no action to take, so a stuck "Receiving…"
    // card must not sit in the thread forever. The chunks are
    // retained silently — a late chunk updates lastMessage and
    // the card (or the completed bubble) comes back.
    if (transfer.incoming && !transfer.complete &&
        System.currentTimeMillis() - ui.lastMessage.date > RECEIVING_CARD_EXPIRY_MS
    ) {
        return
    }

    if (transfer.mediaExtension != null) {
        ChunkedMediaBubble(
            message = message,
            ui = ui,
            senderLabel = senderLabel,
            senderAvatar = senderAvatar,
            isIncomingGroup = isIncomingGroup,
            customBubbleColorArgb = customBubbleColorArgb,
            downloadStates = downloadStates,
            onRequestDownload = onRequestDownload,
            onDelete = onDelete,
            onReply = onReply,
            onReact = onReact,
            quickReactions = quickReactions,
            onForward = onForward,
            toggles = toggles,
            onRetryChunkedTransfer = onRetryChunkedTransfer,
            onCancelChunkedTransfer = onCancelChunkedTransfer,
        )
        return
    }
    if (transfer.singleStickerExtension != null) {
        SingleStickerChunkBubble(
            message = message,
            ui = ui,
            senderLabel = senderLabel,
            senderAvatar = senderAvatar,
            isIncomingGroup = isIncomingGroup,
            onDelete = onDelete,
            onReply = onReply,
            onReact = onReact,
            quickReactions = quickReactions,
            onForward = onForward,
            toggles = toggles,
            onRetryChunkedTransfer = onRetryChunkedTransfer,
            onCancelChunkedTransfer = onCancelChunkedTransfer,
        )
        return
    }

    var menuExpanded by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            ),
        horizontalArrangement = if (isOut) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
            modifier = Modifier.then(jumpHighlightRing(shape)),
        ) {
            if (!senderLabel.isNullOrBlank()) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(
                        start = if (isOut) 0.dp else 4.dp,
                        end = if (isOut) 4.dp else 0.dp,
                        bottom = 2.dp,
                    ),
                )
            }
            BubbleReactionOverlay(
                reactionEmoji = ui.leaderMessage.reactionEmoji,
                isOutgoing = isOut,
                bubbleColor = bubbleColors.background,
                onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                senderAvatar = senderAvatar,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(min = 200.dp, max = 280.dp)
                        .clip(shape)
                        .background(bubbleColors.background)
                        .combinedClickable(
                            onClick = { menuExpanded = true },
                            onLongClick = { menuExpanded = true },
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_sticker),
                            contentDescription = stringResource(
                                R.string.sticker_pack_bubble_title,
                            ),
                            tint = textColor,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(Modifier.size(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = packManifest?.title?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.sticker_pack_bubble_title),
                                style = MaterialTheme.typography.bodyMedium,
                                color = textColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = when {
                                    packManifest != null -> stringResource(
                                        R.string.sticker_pack_count,
                                        packManifest.stickers.size,
                                    )
                                    !transfer.complete -> stringResource(
                                        R.string.sticker_pack_bubble_waiting,
                                    )
                                    else ->
                                        android.text.format.Formatter.formatShortFileSize(
                                            context,
                                            ui.chunkAttachments.sumOf { it.sizeBytes },
                                        )
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.7f),
                            )
                        }
                    }
                    PackTransferCancelButton(
                        ui = ui,
                        onCancelChunkedTransfer = onCancelChunkedTransfer,
                        modifier = Modifier.align(Alignment.End),
                    )
                    if (transfer.incoming) {
                        AddStickersPill(
                            label = stringResource(
                                when {
                                    installed -> R.string.sticker_pack_installed
                                    installing -> R.string.sticker_pack_installing
                                    else -> R.string.sticker_pack_add_stickers
                                },
                            ),
                            contentColor = textColor,
                            enabled = canInstall,
                            onClick = {
                                installing = true
                                failed = false
                                scope.launch {
                                    val zipBytes = withContext(Dispatchers.IO) {
                                        reassemblePackZip(context, resolver, ui)
                                    }
                                    val ok = zipBytes?.let {
                                        viewModel.installReceivedPackBytes(it)
                                    } ?: false
                                    installing = false
                                    if (ok) installedHere = true else failed = true
                                }
                            },
                        )
                        if (failed) {
                            Text(
                                text = stringResource(R.string.sticker_pack_offer_failed),
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.7f),
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                    BubbleTimestamp(
                        message = chunkedMediaDisplayMessage(
                            ui.leaderMessage,
                            ui.lastMessage,
                        ),
                        showTimestamp = ui.showTimestamp,
                        showStatus = ui.showStatus,
                        textColor = textColor,
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(top = 4.dp),
                    )
                }
            }
            BubbleMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                onCopy = null,
                onForward = onForward,
                onReply = onReply,
                onReact = onReact,
                quickReactions = quickReactions,
                currentReaction = ui.leaderMessage.reactionEmoji.takeIf { ui.leaderMessage.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
        }
    }
}

/**
 * A Signal-origin pack sent Relay-to-Relay: the same card shape
 * as a custom pack transfer — pack name (generic title for a
 * legacy link-only message) plus, on the receiving side, an
 * "Add Stickers" button that installs inside Relay. The install
 * link stays internal to [pack]; it is never rendered, linkified
 * or handed to another app. Tapping the received card installs
 * too; long-press keeps the usual bubble menu.
 */
@Suppress("LongParameterList")
@Composable
fun SignalStickerPackBubble(
    message: Message,
    pack: SignalPackMessage,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    customBubbleColorArgb: Int?,
    showTimestamp: Boolean,
    showStatus: Boolean,
    repliedToPreview: com.relay.sms.ui.components.ReplyQuotePreview?,
    onQuoteClick: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    viewModel: StickerPackViewModel = hiltViewModel(),
) {
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    val isOut = message.isOutgoing
    val bubbleColors = resolveBubbleColors(
        isOutgoing = isOut,
        encrypted = message.encrypted,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    val textColor = if (isOut) bubbleColors.text else cs.onSurface
    val shape = RoundedCornerShape(24.dp)
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    var installing by remember(message.id, pack.link.packId) { mutableStateOf(false) }
    var failed by remember(message.id, pack.link.packId) { mutableStateOf(false) }
    var installedHere by remember(message.id, pack.link.packId) { mutableStateOf(false) }
    val installed = installedHere || packs.any { it.id == pack.link.packId }
    val canInstall = message.isIncoming && !installed && !installing
    var menuExpanded by remember { mutableStateOf(false) }

    fun install() {
        if (!canInstall) return
        installing = true
        failed = false
        scope.launch {
            val ok = viewModel.installReceivedSignalLink(pack.link)
            installing = false
            if (ok) installedHere = true else failed = true
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            ),
        horizontalArrangement = if (isOut) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
            modifier = Modifier.then(jumpHighlightRing(shape)),
        ) {
            if (!senderLabel.isNullOrBlank()) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(
                        start = if (isOut) 0.dp else 4.dp,
                        end = if (isOut) 4.dp else 0.dp,
                        bottom = 2.dp,
                    ),
                )
            }
            BubbleReactionOverlay(
                reactionEmoji = message.reactionEmoji,
                isOutgoing = isOut,
                bubbleColor = bubbleColors.background,
                onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                senderAvatar = senderAvatar,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(min = 200.dp, max = 280.dp)
                        .clip(shape)
                        .background(bubbleColors.background)
                        .combinedClickable(
                            onClick = {
                                if (canInstall) install() else menuExpanded = true
                            },
                            onLongClick = { menuExpanded = true },
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    if (repliedToPreview != null) {
                        com.relay.sms.ui.components.ReplyQuoteCard(
                            preview = repliedToPreview,
                            bubbleColor = bubbleColors.background,
                            textColor = textColor,
                            modifier = Modifier.padding(bottom = 8.dp),
                            onClick = onQuoteClick,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_sticker),
                            contentDescription = stringResource(
                                R.string.sticker_pack_bubble_title,
                            ),
                            tint = textColor,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(Modifier.size(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = pack.title?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.sticker_pack_bubble_title),
                                style = MaterialTheme.typography.bodyMedium,
                                color = textColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!pack.title.isNullOrBlank()) {
                                Text(
                                    text = stringResource(
                                        R.string.sticker_pack_bubble_title,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = textColor.copy(alpha = 0.7f),
                                )
                            }
                        }
                    }
                    if (message.isIncoming) {
                        AddStickersPill(
                            label = stringResource(
                                when {
                                    installed -> R.string.sticker_pack_installed
                                    installing -> R.string.sticker_pack_installing
                                    else -> R.string.sticker_pack_add_stickers
                                },
                            ),
                            contentColor = textColor,
                            enabled = canInstall,
                            onClick = { install() },
                        )
                        if (failed) {
                            Text(
                                text = stringResource(R.string.sticker_pack_offer_failed),
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.7f),
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                    BubbleTimestamp(
                        message = message,
                        showTimestamp = showTimestamp,
                        showStatus = showStatus,
                        textColor = textColor,
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(top = 4.dp),
                    )
                }
            }
            BubbleMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                onCopy = null,
                onForward = onForward,
                onReply = onReply,
                onReact = onReact,
                quickReactions = quickReactions,
                currentReaction = message.reactionEmoji.takeIf { message.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
        }
    }
}

/**
 * A chunked single sticker, reassembled: the sticker itself (bare,
 * animated through [StickerImage]) once every chunk has landed, a
 * waiting row until then. One bubble for the whole transfer, like
 * the pack bubble; time/status ride the last chunk.
 */
@Suppress("LongParameterList")
@Composable
private fun SingleStickerChunkBubble(
    message: Message,
    ui: StickerPackTransferUi,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    onRetryChunkedTransfer: ((String, String, Boolean) -> Unit)? = null,
    onCancelChunkedTransfer: ((ChunkedTransferCancelRequest) -> Unit)? = null,
) {
    val context = LocalContext.current
    val resolver = rememberMediaResolver(context)
    val cs = MaterialTheme.colorScheme
    val isOut = message.isOutgoing
    val transfer = ui.transfer
    // Sending sticker at 50%, complete at 100% — animated, not
    // snapped (Kristin 2026-12-11 HD completion flash; the
    // sticker is transparent-backed, so its own alpha fades
    // where HD media fades a scrim). First composed complete
    // starts at 1: scroll-back never fades.
    val stickerAlpha by animateFloatAsState(
        targetValue = if (transfer.complete) 1f else 0.5f,
        animationSpec = tween(HD_COMPLETION_FADE_MS),
        label = "stickerCompletionAlpha",
    )
    val bytes by produceState<ByteArray?>(
        initialValue = null,
        transfer.complete,
        ui.chunkAttachments.map { it.id to it.localUri },
    ) {
        value = if (transfer.complete) {
            withContext(Dispatchers.IO) { reassemblePackZip(context, resolver, ui) }
        } else {
            null
        }
    }
    var menuExpanded by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            ),
        horizontalArrangement = if (isOut) Arrangement.End else Arrangement.Start,
    ) {
        Column(horizontalAlignment = if (isOut) Alignment.End else Alignment.Start) {
            if (!senderLabel.isNullOrBlank()) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(
                        start = if (isOut) 0.dp else 4.dp,
                        end = if (isOut) 4.dp else 0.dp,
                        bottom = 2.dp,
                    ),
                )
            }
            BubbleReactionOverlay(
                reactionEmoji = ui.leaderMessage.reactionEmoji,
                isOutgoing = isOut,
                bubbleColor = cs.surfaceContainerHigh,
                onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                senderAvatar = senderAvatar,
            ) {
                Column(
                    horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
                    modifier = Modifier.combinedClickable(
                        onClick = { menuExpanded = true },
                        onLongClick = { menuExpanded = true },
                    ),
                ) {
                    val stickerBytes = bytes
                    if (stickerBytes != null && ui.failedChunkCount == 0) {
                        StickerImage(
                            model = stickerBytes,
                            contentDescription = stringResource(
                                R.string.sticker_pack_bubble_title,
                            ),
                            modifier = Modifier
                                .size(180.dp)
                                .alpha(stickerAlpha),
                        )
                    } else if (!transfer.incoming) {
                        // Sending: the sticker itself at 50% with
                        // the bar only, no text (like HD media).
                        val preview = File(
                            context.cacheDir,
                            "chunked_media/${transfer.transferId}." +
                                (transfer.singleStickerExtension ?: "webp"),
                        ).takeIf { it.exists() }
                        Box(
                            modifier = Modifier.size(180.dp),
                        ) {
                            if (preview != null) {
                                StickerImage(
                                    model = preview,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .alpha(stickerAlpha),
                                )
                            } else if (!transfer.complete) {
                                TransferShimmerBackground(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clip(RoundedCornerShape(24.dp)),
                                )
                            }
                            // Kristin's loader mockup: smaller bar
                            // across the middle of the dimmed
                            // sticker, white fill on black track.
                            if (!transfer.complete) {
                                Box(modifier = Modifier.align(Alignment.Center)) {
                                    ChunkTransferProgress(
                                        parts = transfer.parts.size,
                                        total = transfer.total,
                                        contentDescription = stringResource(
                                            R.string.sending_sticker,
                                        ),
                                        barWidth = 120.dp,
                                    )
                                }
                            }
                            if (hdCancelOffered(ui) &&
                                onCancelChunkedTransfer != null
                            ) {
                                HdTransferCancelButton(
                                    onCancel = {
                                        onCancelChunkedTransfer(
                                            chunkedCancelRequest(
                                                ui,
                                                transfer
                                                    .singleStickerExtension
                                                    ?: "webp",
                                                true,
                                            ),
                                        )
                                    },
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(8.dp),
                                )
                            }
                            if (hdSendingFailureVisible(
                                    partIndices = transfer.parts.map { it.index },
                                    failedChunkCount = ui.failedChunkCount,
                                    lastChunkDateMs = ui.lastMessage.date,
                                    nowMs = System.currentTimeMillis(),
                                    stallMs = SENDING_STALL_MS,
                                )
                            ) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 8.dp),
                                ) {
                                    TransferFailureOverlay(
                                        onRetry = onRetryChunkedTransfer?.let { retry ->
                                            {
                                                retry(
                                                    transfer.transferId,
                                                    transfer.singleStickerExtension ?: "webp",
                                                    true,
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    } else {
                        // Smaller sibling of the HD media card:
                        // sticker-sized (180dp, its render size),
                        // grey shimmer and the centred bar only —
                        // no centre icon or receiving text. Once
                        // complete, no shimmer while bytes load.
                        Box(
                            modifier = Modifier
                                .size(180.dp)
                                .clip(RoundedCornerShape(24.dp)),
                        ) {
                            if (!transfer.complete) {
                                TransferShimmerBackground(
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            if (!transfer.complete) {
                                Box(modifier = Modifier.align(Alignment.Center)) {
                                    ChunkTransferProgress(
                                        parts = transfer.parts.size,
                                        total = transfer.total,
                                        contentDescription = stringResource(
                                            R.string.receiving_sticker,
                                        ),
                                        barWidth = 120.dp,
                                    )
                                }
                                if (onCancelChunkedTransfer != null) {
                                    HdTransferCancelButton(
                                        onCancel = {
                                            onCancelChunkedTransfer(
                                                chunkedCancelRequest(
                                                    ui,
                                                    transfer
                                                        .singleStickerExtension
                                                        ?: "webp",
                                                    true,
                                                ),
                                            )
                                        },
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(8.dp),
                                    )
                                }
                            }
                        }
                    }
                    BubbleTimestamp(
                        message = chunkedMediaDisplayMessage(
                            ui.leaderMessage,
                            ui.lastMessage,
                        ),
                        showTimestamp = ui.showTimestamp,
                        showStatus = ui.showStatus,
                        textColor = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            BubbleMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                onCopy = null,
                onForward = onForward,
                onReply = onReply,
                onReact = onReact,
                quickReactions = quickReactions,
                currentReaction = ui.leaderMessage.reactionEmoji.takeIf { ui.leaderMessage.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
        }
    }
}

/**
 * A stalled outgoing transfer: failure label + Retry pill over
 * the dimmed preview. Retry re-sends from the sender's preview
 * copy as a fresh transfer. The pill is the standard message
 * retry affordance ([SmartActionPill], transparent with a
 * surface-coloured border and label) — Kristin 2026-12-06: no
 * filled pink/red button introducing a new colour here.
 */
@Composable
private fun TransferFailureOverlay(onRetry: (() -> Unit)?) {
    val cs = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(cs.surface.copy(alpha = 0.85f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            text = stringResource(R.string.transfer_send_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurface,
        )
        if (onRetry != null) {
            Spacer(Modifier.height(8.dp))
            SmartActionPill(
                icon = Icons.Outlined.Refresh,
                labelRes = R.string.transfer_retry,
                onClick = onRetry,
                contentColor = cs.onSurface,
            )
        }
    }
}

/**
 * The save disc beside a still-arriving HD photo/video: the
 * normal disc's exact look at 50% opacity, not tappable until
 * the media is fully in (the completed bubble then shows the
 * real save disc where one normally belongs).
 */
@Composable
private fun PendingSaveDisc() {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .alpha(0.5f)
            .size(40.dp)
            .clip(CircleShape)
            .background(cs.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_download_outline),
            contentDescription = null,
            tint = cs.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * A collapsed stack of chunked HD images still in flight:
 * aggregate progress over every member transfer. Tap expands
 * to the individual cards (per-image progress, failure, retry).
 * The centred bar and bottom-right aggregate MB pill replace
 * the time until every member lands.
 */
@Suppress("LongParameterList")
@Composable
fun ChunkedGroupCard(
    parts: Int,
    total: Int,
    incoming: Boolean,
    imageCount: Int,
    frontPreview: File?,
    frontThumb: File? = null,
    isIncomingGroup: Boolean,
    /** Aggregate transferred/total bytes for the status pill. */
    transferBytes: HdTransferBytes = HdTransferBytes(0L, 0L),
    onExpand: () -> Unit,
    /** Long-press delete for the WHOLE group; null in client mode. */
    onDeleteGroup: (() -> Unit)? = null,
    /** Leader member's reaction (menu callbacks target it). */
    reactionEmoji: String? = null,
    reactionIsOwn: Boolean = false,
    senderAvatar: GroupMessageAvatar? = null,
    onReply: (() -> Unit)? = null,
    onReact: (() -> Unit)? = null,
    quickReactions: QuickReactionConfig? = null,
    onForward: (() -> Unit)? = null,
    toggles: BubbleMenuToggles? = null,
    /** Cancels every incomplete member transfer of the stack. */
    onCancelGroup: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    var menuExpanded by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            ),
        horizontalArrangement = if (incoming) Arrangement.Start else Arrangement.End,
    ) {
        BubbleReactionOverlay(
            reactionEmoji = reactionEmoji,
            isOutgoing = !incoming,
            bubbleColor = cs.surfaceContainerHigh,
            onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
            senderAvatar = senderAvatar,
            badgeEndInset = if (incoming) 63.dp else 0.dp,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .width(240.dp)
                        .height(325.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(cs.surfaceContainerHigh)
                        .combinedClickable(
                            onClick = { onExpand() },
                            onLongClick = { menuExpanded = true },
                        ),
                ) {
                    // Front photo shows normally once its file is
                    // there — sender preview, or a received front
                    // transfer that already completed while a later
                    // member is still arriving. The grey card is
                    // only for a front photo not yet reassembled;
                    // it must never cover a photo that exists
                    // (Kristin 2026-12-03).
                    // Decodable full photo, else the thumbnail —
                    // a bad/undecodable cache file must not cover
                    // the front photo grey (Kristin 2026-12-06).
                    val frontImage = chunkedDisplayFile(
                        frontPreview,
                        frontThumb,
                        frontPreview?.extension ?: "jpg",
                    )
                    val frontIsThumb = frontImage != null &&
                        frontImage == frontThumb
                    if (frontImage != null) {
                        val context = LocalContext.current
                        coil.compose.AsyncImage(
                            // Size in the cache key: the front file
                            // can land after first compose at the
                            // same path — reload then, not on scroll.
                            model = ImageRequest.Builder(context)
                                .data(frontImage)
                                .memoryCacheKey(
                                    "${frontImage.absolutePath}:${frontImage.length()}",
                                )
                                .diskCacheKey(
                                    "${frontImage.absolutePath}:${frontImage.length()}",
                                )
                                .build(),
                            contentDescription = null,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        if (!(incoming && !frontIsThumb)) {
                            HdDimScrim()
                        }
                    } else {
                        TransferShimmerBackground(
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    if (onCancelGroup != null) {
                        HdTransferCancelButton(
                            onCancel = onCancelGroup,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp),
                        )
                    }
                    Text(
                        text = imageCount.toString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(
                                end = 12.dp,
                                top = if (onCancelGroup != null) 60.dp else 12.dp,
                            )
                            .clip(RoundedCornerShape(50))
                            .background(Color.Black.copy(alpha = 0.5f))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                    // Loader centred on the stack, sending and
                    // receiving alike.
                    Box(modifier = Modifier.align(Alignment.Center)) {
                        ChunkTransferProgress(
                            parts = parts,
                            total = total,
                            contentDescription = stringResource(
                                if (incoming) {
                                    R.string.receiving_hd_images
                                } else {
                                    R.string.sending_hd_image
                                },
                            ),
                            barWidth = 160.dp,
                        )
                    }
                    // Aggregate MB pill bottom-right inside the
                    // card, replacing the time during transfer.
                    HdTransferStatusPill(
                        isVideo = false,
                        incoming = incoming,
                        bytes = transferBytes,
                        grouped = true,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 8.dp),
                    )
                }
                if (incoming) {
                    Spacer(Modifier.width(23.dp))
                    PendingSaveDisc()
                }
            }
        }
    }
    BubbleMenu(
        expanded = menuExpanded,
        onDismissRequest = { menuExpanded = false },
        onCopy = null,
        onForward = onForward,
        onReply = onReply,
        onReact = onReact,
        quickReactions = quickReactions,
        currentReaction = reactionEmoji.takeIf { reactionIsOwn },
        toggles = toggles,
        onDelete = onDeleteGroup,
    )
}

/** Complete HD transfer, first reassembly: the media itself, clickable. */
@Composable
@Suppress("LongParameterList")
private fun ChunkedCompletePlaceholder(
    message: Message,
    ui: StickerPackTransferUi,
    isIncomingGroup: Boolean,
    ext: String,
    videoImageLoader: ImageLoader,
    senderAvatar: GroupMessageAvatar?,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    fadeFromDimmed: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val openAttachment = rememberAttachmentOpener()
    var menuExpanded by remember { mutableStateOf(false) }
    // Complete but not yet reassembled (first view): show the
    // preview/first frame itself at full opacity, clickable to
    // the full file — no shimmer, placeholder or loader while
    // reassembly finishes in the background (Kristin
    // 2026-12-06). No preview yet: render nothing.
    val fullFile = File(
        context.cacheDir,
        "chunked_media/${ui.transfer.transferId}.$ext",
    )
    val preview = chunkedDisplayFile(
        fullFile,
        thumbFile(context, ui.transfer.transferId),
        ext,
    )
    if (hdTransferRender(
            complete = true,
            failedChunkCount = ui.failedChunkCount,
            hasPreview = preview != null,
        ) != HdTransferRender.Media
    ) {
        return
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            ),
        horizontalArrangement = if (message.isOutgoing) {
            Arrangement.End
        } else {
            Arrangement.Start
        },
    ) {
        BubbleReactionOverlay(
            reactionEmoji = ui.leaderMessage.reactionEmoji,
            isOutgoing = message.isOutgoing,
            bubbleColor = cs.surfaceContainerHigh,
            onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
            senderAvatar = senderAvatar,
        ) {
            Box(
                modifier = Modifier
                    .width(HD_MEDIA_TILE_WIDTH_DP.dp)
                    .height(HD_MEDIA_TILE_HEIGHT_DP.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(cs.surfaceContainerHigh)
                    .combinedClickable(
                        onClick = {
                            openAttachment(
                                Attachment(
                                    id = ui.chunkAttachments.first().id,
                                    messageId = message.id,
                                    mimeType = when (ext) {
                                        "jpg", "jpeg" -> "image/jpeg"
                                        "png" -> "image/png"
                                        "webp" -> "image/webp"
                                        "gif" -> "image/gif"
                                        "heic" -> "image/heic"
                                        "heif" -> "image/heif"
                                        "mp4" -> "video/mp4"
                                        "mov" -> "video/quicktime"
                                        "webm" -> "video/webm"
                                        "3gp" -> "video/3gpp"
                                        "mkv" -> "video/x-matroska"
                                        else -> "application/octet-stream"
                                    },
                                    fileName = fullFile.name,
                                    sizeBytes = fullFile.length(),
                                    localUri = fullFile.absolutePath,
                                    width = null,
                                    height = null,
                                    durationMs = null,
                                ),
                            )
                        },
                        onLongClick = { menuExpanded = true },
                    ),
            ) {
                // Same shared tile bitmap as Processing/Sending
                // when the preview is the full file; a blurry
                // thumb preview keeps its own key so it can
                // never poison the sent bubble's cache entry.
                val tilePainter = ColorPainter(cs.surfaceContainerHigh)
                val tileCacheKey = if (preview?.name == fullFile.name) {
                    hdTileCacheKey(ui.transfer.transferId)
                } else {
                    null
                }
                coil.compose.AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(preview)
                        .size(HD_TILE_DECODE_PX)
                        .crossfade(false)
                        .memoryCacheKey(tileCacheKey)
                        .diskCacheKey(tileCacheKey)
                        .build(),
                    imageLoader = videoImageLoader,
                    contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    placeholder = tilePainter,
                    error = tilePainter,
                    fallback = tilePainter,
                    modifier = Modifier.fillMaxSize(),
                )
                // Full-opacity image behind; only the dim
                // scrim fades out on completion.
                HdCompletionScrim(fadeFromDimmed)
                if (ext in com.relay.sms.data.stickers.VIDEO_EXTENSIONS) {
                    Icon(
                        painter = painterResource(R.drawable.ic_play_circle),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(56.dp),
                    )
                }
                BubbleTimestamp(
                    message = chunkedMediaDisplayMessage(
                        ui.leaderMessage,
                        ui.lastMessage,
                    ),
                    showTimestamp = ui.showTimestamp,
                    showStatus = ui.showStatus,
                    textColor = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.5f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        BubbleMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            onCopy = null,
            onForward = onForward,
            onReply = onReply,
            onReact = onReact,
            quickReactions = quickReactions,
            currentReaction = ui.leaderMessage.reactionEmoji.takeIf { ui.leaderMessage.reactionIsOwn },
            toggles = toggles,
            onDelete = onDelete,
        )
    }
}

private fun thumbFile(context: Context, transferId: String): File =
    File(context.cacheDir, "chunked_media/$transferId.thumb.jpg")

/**
 * Whether the receiving preview thumbnail has landed. Checked
 * as state, not just at compose time: the thumbnail file is
 * written outside composition (key arrival / sync), and a
 * compose-time-only check left the grey shimmer up until the
 * next chunk happened to recompose the card. Polls briefly
 * while absent; the grey shimmer is only the temporary state
 * until the blurry preview is available (Kristin 2026-12-06).
 */
@Composable
private fun rememberThumbPresent(transferId: String, enabled: Boolean): Boolean {
    val context = LocalContext.current
    var present by remember(transferId) {
        mutableStateOf(
            thumbFile(context, transferId).let { it.exists() && it.length() > 0L },
        )
    }
    LaunchedEffect(transferId, present, enabled) {
        while (enabled && !present) {
            delay(500)
            present = thumbFile(context, transferId)
                .let { it.exists() && it.length() > 0L }
        }
    }
    return present
}

/** Tiny blurry preview at 50% + centered progress (receiving HD). */
@Composable
private fun ChunkedReceivingThumbBox(
    thumb: File,
    transfer: com.relay.sms.data.stickers.StickerPackTransfer,
    ui: StickerPackTransferUi,
    onCancel: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    // Remembered across chunk arrivals: rebuilding the request
    // on every recomposition restarted the preview load and
    // flashed the tile as each chunk landed.
    val thumbRequest = remember(thumb.absolutePath, thumb.length()) {
        ImageRequest.Builder(context)
            .data(thumb)
            .size(HD_TILE_DECODE_PX)
            .crossfade(false)
            .memoryCacheKey(
                "${thumb.absolutePath}:${thumb.length()}",
            )
            .diskCacheKey(
                "${thumb.absolutePath}:${thumb.length()}",
            )
            .build()
    }
    Box(
        modifier = Modifier
            .width(HD_MEDIA_TILE_WIDTH_DP.dp)
            .height(HD_MEDIA_TILE_HEIGHT_DP.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainerHigh),
    ) {
        coil.compose.AsyncImage(
            model = thumbRequest,
            contentDescription = null,
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            placeholder = ColorPainter(cs.surfaceContainerHigh),
            error = ColorPainter(cs.surfaceContainerHigh),
            fallback = ColorPainter(cs.surfaceContainerHigh),
            modifier = Modifier.fillMaxSize(),
        )
        HdDimScrim()
        val isVideo = transfer.mediaExtension in
            com.relay.sms.data.stickers.VIDEO_EXTENSIONS
        Box(modifier = Modifier.align(Alignment.Center)) {
            ChunkTransferProgress(
                parts = transfer.parts.size,
                total = transfer.total,
                contentDescription = stringResource(
                    if (isVideo) {
                        R.string.receiving_hd_video
                    } else {
                        R.string.receiving_hd_image
                    },
                ),
                barWidth = 160.dp,
            )
        }
        HdTransferStatusPill(
            isVideo = isVideo,
            incoming = true,
            bytes = ui.transferBytes,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 8.dp),
        )
        if (onCancel != null) {
            HdTransferCancelButton(
                onCancel = onCancel,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp),
            )
        }
    }
}

/** Sending HD card: preview/first frame at 50%, centered loader, status pill. */
@Composable
private fun ChunkedSendingCard(
    transfer: com.relay.sms.data.stickers.StickerPackTransfer,
    ui: StickerPackTransferUi,
    ext: String,
    isVideo: Boolean,
    videoImageLoader: ImageLoader,
    onRetryChunkedTransfer: ((String, String, Boolean) -> Unit)?,
    onCancel: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    // Tablet (client mode): the sender's preview copy lives on
    // the hub phone, so this device has no `<tid>.<ext>` file —
    // fall back to the synced `<tid>.thumb.jpg` first-frame /
    // tiny preview the mirror wrote, like the grouped card.
    val preview = File(
        context.cacheDir,
        "chunked_media/${transfer.transferId}.$ext",
    ).takeIf { it.exists() }
        ?: thumbFile(context, transfer.transferId)
            .takeIf { it.exists() && it.length() > 0L }
    // First frame for a sending video via
    // [videoImageLoader]; a frame that will
    // not decode leaves the grey shimmer card.
    Box(
        modifier = Modifier
            .width(HD_MEDIA_TILE_WIDTH_DP.dp)
            .height(HD_MEDIA_TILE_HEIGHT_DP.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainerHigh),
    ) {
        if (preview != null) {
            // No icon underneath: through the 50% preview it
            // showed behind the progress bar (Kristin
            // 2026-12-04). Shared tile cache key/size with
            // Processing and the sent bubble when the preview
            // is the full sender copy — the tablet's blurry
            // thumb fallback keeps its own key. Without this
            // the card reloaded through a blank grey tile
            // (Kristin 2026-12-10 HD image flash).
            val tilePainter = ColorPainter(cs.surfaceContainerHigh)
            val tileCacheKey = if (
                preview.name == "${transfer.transferId}.$ext"
            ) {
                hdTileCacheKey(transfer.transferId)
            } else {
                null
            }
            coil.compose.AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(preview)
                    .size(HD_TILE_DECODE_PX)
                    .crossfade(false)
                    .memoryCacheKey(tileCacheKey)
                    .diskCacheKey(tileCacheKey)
                    .build(),
                imageLoader = videoImageLoader,
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                placeholder = tilePainter,
                error = tilePainter,
                fallback = tilePainter,
                modifier = Modifier.fillMaxSize(),
            )
            HdDimScrim()
        } else {
            TransferShimmerBackground(modifier = Modifier.fillMaxSize())
        }
        // Loader centred on the image, like
        // a sending sticker (Kristin
        // 2026-12-03).
        Box(
            modifier = Modifier.align(Alignment.Center),
        ) {
            ChunkTransferProgress(
                parts = transfer.parts.size,
                total = transfer.total,
                contentDescription = stringResource(
                    if (isVideo) {
                        R.string.sending_hd_video
                    } else {
                        R.string.sending_hd_image
                    },
                ),
                barWidth = 160.dp,
            )
        }
        // MB pill bottom-right INSIDE the image, replacing
        // the time until the transfer completes.
        HdTransferStatusPill(
            isVideo = isVideo,
            incoming = false,
            bytes = ui.transferBytes,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 8.dp),
        )
        if (onCancel != null && hdCancelOffered(ui)) {
            HdTransferCancelButton(
                onCancel = onCancel,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp),
            )
        }
        if (hdSendingFailureVisible(
                partIndices = transfer.parts.map { it.index },
                failedChunkCount = ui.failedChunkCount,
                lastChunkDateMs = ui.lastMessage.date,
                nowMs = System.currentTimeMillis(),
                stallMs = SENDING_STALL_MS,
            )
        ) {
            Box(
                modifier = Modifier.align(Alignment.Center),
            ) {
                TransferFailureOverlay(
                    onRetry = onRetryChunkedTransfer?.let { retry ->
                        {
                            retry(
                                transfer.transferId,
                                ext,
                                false,
                            )
                        }
                    },
                )
            }
        }
    }
}

/** Sending/receiving HD card: progress, menu and reaction badge. */
@Suppress("LongParameterList")
@Composable
private fun ChunkedMediaProgressCard(
    message: Message,
    ui: StickerPackTransferUi,
    ext: String,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    videoImageLoader: ImageLoader,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    onRetryChunkedTransfer: ((String, String, Boolean) -> Unit)?,
    onCancelChunkedTransfer: ((ChunkedTransferCancelRequest) -> Unit)? = null,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val transfer = ui.transfer
    var menuExpanded by remember { mutableStateOf(false) }
    val thumbPresent = rememberThumbPresent(transfer.transferId, transfer.incoming)
    val onCancel: (() -> Unit)? = onCancelChunkedTransfer?.let { cancel ->
        {
            cancel(chunkedCancelRequest(ui, ext, false))
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            ),
        horizontalArrangement = if (message.isOutgoing) {
            Arrangement.End
        } else {
            Arrangement.Start
        },
    ) {
        Column(
            horizontalAlignment = if (message.isOutgoing) {
                Alignment.End
            } else {
                Alignment.Start
            },
        ) {
            if (!senderLabel.isNullOrBlank()) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(
                        start = if (message.isOutgoing) 0.dp else 4.dp,
                        end = if (message.isOutgoing) 4.dp else 0.dp,
                        bottom = 6.dp,
                    ),
                )
            }
            BubbleReactionOverlay(
                reactionEmoji = ui.leaderMessage.reactionEmoji,
                isOutgoing = message.isOutgoing,
                bubbleColor = cs.surfaceContainerHigh,
                onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                senderAvatar = senderAvatar,
                badgeEndInset = if (transfer.incoming) 63.dp else 0.dp,
            ) {
                Box(
                    modifier = Modifier.combinedClickable(
                        onClick = { menuExpanded = true },
                        onLongClick = { menuExpanded = true },
                    ),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Receiving is a 240x325 grey shimmer card
                        // (the normal media tile size) until the
                        // blurry preview lands: centred progress
                        // bar, MB pill bottom-right, save disc at
                        // 50% to the right. No centre icon/text.
                        // Sending shows the actual image — or the
                        // video's first frame — at 50% opacity with
                        // the bar only, no text (cleaner, her call).
                        // The sender's preview copy sits in the
                        // chunked_media cache; without it (synced
                        // device) the grey card shows, still text-free.
                        val isVideo = ext in com.relay.sms.data.stickers.VIDEO_EXTENSIONS
                        if (!transfer.incoming) {
                            ChunkedSendingCard(
                                transfer,
                                ui,
                                ext,
                                isVideo,
                                videoImageLoader,
                                onRetryChunkedTransfer,
                                onCancel,
                            )
                        } else if (thumbPresent) {
                            ChunkedReceivingThumbBox(
                                thumbFile(context, transfer.transferId),
                                transfer,
                                ui,
                                onCancel,
                            )
                            Spacer(Modifier.width(23.dp))
                            PendingSaveDisc()
                        } else {
                            Box(
                                modifier = Modifier
                                    .width(240.dp)
                                    .height(325.dp)
                                    .clip(RoundedCornerShape(24.dp)),
                            ) {
                                TransferShimmerBackground(
                                    modifier = Modifier.fillMaxSize(),
                                )
                                Box(modifier = Modifier.align(Alignment.Center)) {
                                    ChunkTransferProgress(
                                        parts = transfer.parts.size,
                                        total = transfer.total,
                                        contentDescription = stringResource(
                                            if (isVideo) {
                                                R.string.receiving_hd_video
                                            } else {
                                                R.string.receiving_hd_image
                                            },
                                        ),
                                        barWidth = 160.dp,
                                    )
                                }
                                HdTransferStatusPill(
                                    isVideo = isVideo,
                                    incoming = true,
                                    bytes = ui.transferBytes,
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .padding(end = 16.dp, bottom = 8.dp),
                                )
                                if (onCancel != null) {
                                    HdTransferCancelButton(
                                        onCancel = onCancel,
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(8.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.width(23.dp))
                            PendingSaveDisc()
                        }
                    }
                }
            }
            BubbleMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                onCopy = null,
                onForward = onForward,
                onReply = onReply,
                onReact = onReact,
                quickReactions = quickReactions,
                currentReaction = ui.leaderMessage.reactionEmoji
                    .takeIf { message.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
        }
    }
}

/**
 * Display copy for a completed chunked HD bubble: date, caption
 * and reaction ride the LEADER (first chunk — the original
 * received date; a late completion must not re-date the bubble
 * to Today, Kristin 2026-12-07), status/read ride the LAST
 * chunk. Reading the reaction off the last chunk made reacting
 * to an HD video look like nothing happened (Kristin
 * 2026-12-04).
 */
internal fun chunkedMediaDisplayMessage(leader: Message, last: Message): Message =
    leader.copy(
        status = last.status,
        read = last.read,
        readAt = last.readAt,
        encrypted = last.encrypted,
    )

/**
 * Reassembly state of a chunked HD bubble. [Failed] is distinct
 * from [Loading]: every chunk row is present but at least one
 * part cannot be read/decrypted, so the neutral complete
 * placeholder must not trap the bubble forever — the progress
 * card shows instead and the unreadable indices are asked for
 * again through chunk recovery.
 */
private sealed interface ChunkedMediaFileState {
    data object Loading : ChunkedMediaFileState
    data class Ready(val file: File) : ChunkedMediaFileState
    data class Failed(val unreadableIndices: List<Int>) : ChunkedMediaFileState
}

/**
 * Chunked HD photo/video, reassembled to a cache file and rendered
 * through the normal media bubble (caption, timestamp, menu all
 * ride the leader message). While chunks are missing — receiving,
 * or still sending — a progress row shows parts/total instead.
 */
/**
 * Whether the complete placeholder (preview/first frame,
 * clickable) renders instead of the progress card or the final
 * bubble: while reassembly runs, and while the completion
 * scrim fades when a preview exists to fade over.
 */
private fun showCompletePlaceholder(
    context: Context,
    transfer: com.relay.sms.data.stickers.StickerPackTransfer,
    ext: String,
    fadeFromDimmed: Boolean,
    fileLoading: Boolean,
    failedChunkCount: Int,
): Boolean {
    if (fileLoading &&
        hdProgressKind(transfer.complete, failedChunkCount) ==
        HdProgressKind.None
    ) {
        return true
    }
    if (!transfer.complete || !fadeFromDimmed || failedChunkCount > 0) {
        return false
    }
    return chunkedDisplayFile(
        File(
            context.cacheDir,
            "chunked_media/${transfer.transferId}.$ext",
        ),
        thumbFile(context, transfer.transferId),
        ext,
    ) != null
}

@Suppress("LongParameterList")
@Composable
private fun ChunkedMediaBubble(
    message: Message,
    ui: StickerPackTransferUi,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    customBubbleColorArgb: Int?,
    downloadStates: Map<Long, ClientDownloadState>,
    onRequestDownload: ((Long) -> Unit)?,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    onRetryChunkedTransfer: ((String, String, Boolean) -> Unit)? = null,
    onCancelChunkedTransfer: ((ChunkedTransferCancelRequest) -> Unit)? = null,
) {
    val context = LocalContext.current
    val resolver = rememberMediaResolver(context)
    // First-frame loader for a sending HD video: the shared
    // one, so its frame cache survives scroll remounts like
    // the normal video bubble's.
    val videoImageLoader = rememberVideoImageLoader()
    val cs = MaterialTheme.colorScheme
    val transfer = ui.transfer
    val ext = transfer.mediaExtension ?: return
    val fadeFromDimmed = rememberCompletionFade(transfer)
    val needsDownload = ui.chunkAttachments.filter { attachment ->
        attachment.localUri.isBlank() && attachment.hubAttachmentId != null &&
            downloadStates[attachment.id].let {
                it == null || it is ClientDownloadState.NotDownloaded
            }
    }.map { it.id }
    LaunchedEffect(needsDownload, onRequestDownload) {
        if (onRequestDownload != null) needsDownload.forEach(onRequestDownload)
    }
    // Initial value is the reassembled cache file when it is
    // already there: starting null rendered the Receiving /
    // progress card on every scroll-back remount of a complete
    // HD video, flashing grey before the still (Kristin
    // 2026-12-04).
    val cachedFile = remember(transfer.transferId, ext, transfer.complete) {
        if (transfer.complete) {
            File(context.cacheDir, "chunked_media/${transfer.transferId}.$ext")
                .takeIf { chunkedMediaFileDecodable(it, ext) }
        } else {
            null
        }
    }
    val fileState by produceState<ChunkedMediaFileState>(
        initialValue = cachedFile?.let { ChunkedMediaFileState.Ready(it) }
            ?: ChunkedMediaFileState.Loading,
        transfer.complete,
        ui.chunkAttachments.map { it.id to it.localUri },
    ) {
        value = if (transfer.complete) {
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "chunked_media").apply { mkdirs() }
                val out = File(dir, "${transfer.transferId}.$ext")
                // Reuse a decodable reassembled file as-is:
                // re-reading every chunk and rewriting it on each
                // bubble entry churned the file under the external
                // viewer, which flashed / refreshed in Google
                // Photos (Kristin 2026-12-04). A bad cache file is
                // repaired from the chunks instead of trusted
                // forever (grey front, Kristin 2026-12-06).
                if (chunkedMediaFileDecodable(out, ext)) {
                    ChunkedMediaFileState.Ready(out)
                } else {
                    val materialized = materializeChunkedMediaFile(out, ext) {
                        reassemblePackZip(context, resolver, ui)
                    }
                    when {
                        materialized && chunkedMediaFileDecodable(out, ext) ->
                            ChunkedMediaFileState.Ready(out)
                        // Signature-valid but undecodable here
                        // (e.g. HEIC, no decoder): the thumbnail
                        // itself, clickable, no loader — not a
                        // grey tile and not a chunk recovery.
                        materialized &&
                            chunkedDisplayFile(
                                out,
                                thumbFile(context, transfer.transferId),
                                ext,
                            ) != null -> ChunkedMediaFileState.Loading
                        else -> ChunkedMediaFileState.Failed(
                            unreadableChunkIndices(context, resolver, ui),
                        )
                    }
                }
            }
        } else {
            ChunkedMediaFileState.Loading
        }
    }
    val mediaFile = (fileState as? ChunkedMediaFileState.Ready)?.file
    val failedState = fileState as? ChunkedMediaFileState.Failed
    if (failedState != null) {
        ChunkedUndecryptableRecovery(
            message = message,
            ui = ui,
            ext = ext,
            unreadableIndices = failedState.unreadableIndices,
        )
    }
    val showCompletePlaceholder = showCompletePlaceholder(
        context = context,
        transfer = transfer,
        ext = ext,
        fadeFromDimmed = fadeFromDimmed,
        fileLoading = fileState is ChunkedMediaFileState.Loading,
        failedChunkCount = ui.failedChunkCount,
    )
    if (showCompletePlaceholder) {
        ChunkedCompletePlaceholder(
            message = message,
            ui = ui,
            isIncomingGroup = isIncomingGroup,
            ext = ext,
            videoImageLoader = videoImageLoader,
            senderAvatar = senderAvatar,
            onDelete = onDelete,
            onReply = onReply,
            onReact = onReact,
            quickReactions = quickReactions,
            onForward = onForward,
            toggles = toggles,
            fadeFromDimmed = fadeFromDimmed,
        )
        return
    }
    // A failed chunk keeps the sending card (failure + retry)
    // even when every row exists and the preview reassembles.
    if (mediaFile == null || ui.failedChunkCount > 0) {
        ChunkedMediaProgressCard(
            message = message,
            ui = ui,
            ext = ext,
            senderLabel = senderLabel,
            senderAvatar = senderAvatar,
            isIncomingGroup = isIncomingGroup,
            videoImageLoader = videoImageLoader,
            onDelete = onDelete,
            onReply = onReply,
            onReact = onReact,
            quickReactions = quickReactions,
            onForward = onForward,
            toggles = toggles,
            onRetryChunkedTransfer = onRetryChunkedTransfer,
            onCancelChunkedTransfer = onCancelChunkedTransfer,
        )
        return
    }
    val mime = when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "3gp" -> "video/3gpp"
        "mkv" -> "video/x-matroska"
        else -> "application/octet-stream"
    }
    com.relay.sms.ui.components.MediaAttachmentBubble(
        message = chunkedMediaDisplayMessage(ui.leaderMessage, ui.lastMessage),
        attachment = Attachment(
            id = ui.chunkAttachments.first().id,
            messageId = message.id,
            mimeType = mime,
            fileName = mediaFile.name,
            sizeBytes = mediaFile.length(),
            localUri = mediaFile.absolutePath,
            width = null,
            height = null,
            durationMs = null,
        ),
        showTimestamp = ui.showTimestamp,
        showStatus = ui.showStatus,
        onDelete = onDelete,
        onReply = onReply,
        onReact = onReact,
        quickReactions = quickReactions,
        onForward = onForward,
        toggles = toggles,
        senderLabel = senderLabel,
        senderAvatar = senderAvatar,
        isIncomingGroup = isIncomingGroup,
        customBubbleColorArgb = customBubbleColorArgb,
    )
}

/** The "Add Stickers" pill: the smart-action capsule with the sticker icon. */
@Composable
private fun AddStickersPill(
    label: String,
    contentColor: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val pillColor = if (enabled) contentColor else contentColor.copy(alpha = 0.55f)
    Row(
        modifier = Modifier
            .padding(top = 8.dp)
            .clip(CircleShape)
            .border(1.dp, pillColor, CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 15.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_sticker),
            contentDescription = null,
            tint = pillColor,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = pillColor,
            maxLines = 1,
        )
    }
}

/**
 * Chunk recovery trigger: an incomplete incoming transfer with
 * no recent chunk asks its sender to re-send the missing parts
 * (the manager gates on stall time, encryption and the peer's
 * declared capability, and backs off per transfer). The check
 * repeats every minute while the card is on screen — a card
 * rendered before the stall threshold must recover on its own,
 * never wait for a tap or re-render; the background scan covers
 * threads that are not open. Groups included: the
 * request travels over the pairwise session with the sender —
 * an incoming group message's address is its individual
 * sender, never the member list — so each member asks the
 * sender directly. Keyless chunks never join
 * the transfer (their wire name is unknown until the key
 * lands), so no key-missing ids are supplied here — those
 * parts ask through the media-key request path. Renders
 * nothing; the UI is unchanged.
 */
@Composable
private fun ChunkRecoveryTrigger(
    message: Message,
    ui: StickerPackTransferUi,
) {
    val context = LocalContext.current
    val chunkRecovery = rememberChunkRecoveryManager(context)
    val transfer = ui.transfer
    val kind = transfer.mediaExtension?.let { E2eChunkRequestMessage.KIND_MEDIA }
        ?: E2eChunkRequestMessage.KIND_STICKER
    val ext = transfer.mediaExtension ?: transfer.singleStickerExtension ?: "zip"
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(
        transfer.transferId,
        transfer.parts.map { it.index },
        ui.lastMessage.date,
        lifecycle,
    ) {
        if (transfer.incoming && !transfer.complete) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    chunkRecovery.onTransferRendered(
                        sender = message.address,
                        tid = transfer.transferId,
                        kind = kind,
                        ext = ext,
                        total = transfer.total,
                        presentIndices = transfer.parts.map { it.index },
                        lastChunkAtMs = ui.lastMessage.date,
                        encrypted = ui.lastMessage.encrypted,
                        subId = message.subId,
                        conversationId = message.conversationId,
                    )
                    delay(CHUNK_RECOVERY_RECHECK_MS)
                }
            }
        }
    }
}

/**
 * Complete-but-undecryptable recovery: every chunk row arrived
 * but some parts cannot be read/decrypted, so those indices are
 * reported as not present and the sender is asked to re-send
 * exactly them (the manager gates on stall, encryption and
 * capability, like the incomplete trigger — groups included,
 * asked of the individual sender pairwise). Skipped while a
 * part's bytes are still downloading to this device (blank
 * localUri) — that is a local download, not a lost chunk.
 */
@Composable
private fun ChunkedUndecryptableRecovery(
    message: Message,
    ui: StickerPackTransferUi,
    ext: String,
    unreadableIndices: List<Int>,
) {
    val context = LocalContext.current
    val chunkRecovery = rememberChunkRecoveryManager(context)
    val transfer = ui.transfer
    val bytesPending = ui.chunkAttachments.any { it.localUri.isBlank() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(transfer.transferId, unreadableIndices, ui.lastMessage.date, lifecycle) {
        if (transfer.incoming && !bytesPending) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    chunkRecovery.onTransferRendered(
                        sender = message.address,
                        tid = transfer.transferId,
                        kind = E2eChunkRequestMessage.KIND_MEDIA,
                        ext = ext,
                        total = transfer.total,
                        presentIndices = transfer.parts.map { it.index }
                            .filter { it !in unreadableIndices },
                        lastChunkAtMs = ui.lastMessage.date,
                        encrypted = ui.lastMessage.encrypted,
                        subId = message.subId,
                        conversationId = message.conversationId,
                    )
                    delay(CHUNK_RECOVERY_RECHECK_MS)
                }
            }
        }
    }
}

@Composable
private fun rememberChunkRecoveryManager(context: Context): ChunkRecoveryManager {
    val entryPoint = remember(context) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            E2eMediaResolverEntryPoint::class.java,
        )
    }
    return remember(entryPoint) { entryPoint.chunkRecoveryManager() }
}

@Composable
private fun rememberMediaResolver(context: Context): E2eMediaResolver {
    val entryPoint = remember(context) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            E2eMediaResolverEntryPoint::class.java,
        )
    }
    return remember(entryPoint) { entryPoint.mediaResolver() }
}

/**
 * Indices of the parts whose plaintext cannot be read/decrypted
 * — the precise re-send list for a complete-but-undecryptable
 * transfer. Falls back to every index when the failure raced
 * away between reassembly and this check, so recovery still
 * asks rather than trapping the placeholder.
 */
private suspend fun unreadableChunkIndices(
    context: Context,
    resolver: E2eMediaResolver,
    ui: StickerPackTransferUi,
): List<Int> {
    val unreadable = ui.transfer.parts.zip(ui.chunkAttachments)
        .filter { (_, attachment) ->
            readChunkBytes(context, resolver, attachment) == null
        }
        .map { (part, _) -> part.index }
    return unreadable.ifEmpty { ui.transfer.parts.map { it.index } }
}

/** Concatenates the transfer's chunk bytes in order; null when any part is unreadable. */
private suspend fun reassemblePackZip(
    context: Context,
    resolver: E2eMediaResolver,
    ui: StickerPackTransferUi,
): ByteArray? = reassembleChunkAttachments(context, resolver, ui.chunkAttachments)

/**
 * Concatenates chunk attachments' plaintext bytes in order; null
 * when any part is unreadable. Shared with the media gallery,
 * which collapses a complete HD transfer into one Photos/Videos
 * tile over the same reassembled cache file.
 */
internal suspend fun reassembleChunkAttachments(
    context: Context,
    resolver: E2eMediaResolver?,
    attachments: List<Attachment>,
): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    for (attachment in attachments) {
        val bytes = readChunkBytes(context, resolver, attachment) ?: return null
        out.write(bytes)
    }
    return out.toByteArray()
}

/**
 * One chunk's PLAINTEXT bytes: an encrypted part decrypts through
 * the resolver (never the ciphertext file — that was the old
 * offer's bug), a plain/outgoing/client part reads its file. Null
 * while the key or the bytes are still missing.
 */
private suspend fun readChunkBytes(
    context: Context,
    resolver: E2eMediaResolver?,
    attachment: Attachment,
): ByteArray? {
    if (RelayMediaFilename.isEncryptedPart(attachment.mimeType, attachment.fileName)) {
        if (resolver == null || resolver.keyFor(attachment) == null) return null
        return when (val decrypted = resolver.decryptToMemory(attachment)) {
            is Outcome.Success -> decrypted.value
            is Outcome.Failure -> null
        }
    }
    return runCatching {
        when {
            attachment.localUri.startsWith("content://") ->
                context.contentResolver.openInputStream(Uri.parse(attachment.localUri))
                    ?.use { it.readBytes() }
            attachment.localUri.isBlank() -> null
            else -> File(attachment.localUri).takeIf { it.exists() }?.readBytes()
        }
    }.getOrNull()
}

/** The manifest inside a pack zip (or its first chunk — the manifest leads the zip). */
private fun packManifestOf(zipBytes: ByteArray): RelayPackManifest? = runCatching {
    ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            if (entry.name.substringAfterLast('/') == "manifest.json") {
                return@runCatching parseRelayManifest(zip.readBytes())
            }
            entry = zip.nextEntry
        }
        null
    }
}.getOrNull()
