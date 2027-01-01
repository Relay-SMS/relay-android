/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work is
 * copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.relay.sms.R
import com.relay.sms.diagnostics.ThreadOpenDiagnostics
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.stickers.HD_MEDIA_TILE_HEIGHT_DP
import com.relay.sms.stickers.HD_MEDIA_TILE_WIDTH_DP
import com.relay.sms.stickers.HD_TILE_DECODE_PX
import com.relay.sms.stickers.HdDimScrim
import com.relay.sms.stickers.StickerImage
import com.relay.sms.stickers.hdTileCacheKey
import com.relay.sms.stickers.mediaTileCacheKey
import com.relay.sms.stickers.rememberMediaTileBitmap
import com.relay.sms.ui.components.isStickerAttachment
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.RelayText
import java.io.File

/**
 * Kristin 2026-12-09 — the instant bubble for a media / sticker
 * send. The real mirror row only lands after preparation that
 * used to leave the thread unchanged for seconds after the tap:
 * a chunked HD send transcodes, reads, splits, writes its
 * preview copy and retains its source before the first chunk
 * row exists; a plain or sticker send promotes the file, then
 * the encryption gate encrypts it and sends the key messages
 * before the row is mirrored; a linked tablet prepares and
 * copies before its optimistic row. This tile is added to the
 * thread state in the same tap, so the bubble is there
 * immediately, and it leaves the moment the real row lands
 * ([optimisticSendLanded]) — the real bubble / HD card, with
 * its progress bar and cancel button, takes over from there.
 * A failed send removes the tile and the existing failure
 * surface (re-staged attachment, snackbar) speaks, as before.
 *
 * [matchNames] are the attachment file names the real row will
 * carry: exact display names for a plain send, or the transfer
 * id token ([matchByToken]) inside every chunk wire name for a
 * chunked send. [baselineMaxMessageId] is the newest message id
 * when the tap happened, so an older row with the same name can
 * never retire the tile early.
 */
/** Plain sticker final box: 240dp square, timestamp pill overlaid. */
internal const val PLAIN_STICKER_TILE_DP = 240

/** Chunked sticker final box: 180dp square, timestamp row below. */
internal const val CHUNKED_STICKER_TILE_DP = 180

/**
 * Plain sticker status pill inset, matching the real bubble's
 * overlay timestamp pill (bottom-end, 8dp in from both edges).
 */
internal const val STICKER_STATUS_OVERLAY_INSET_DP = 8

/**
 * Chunked sticker status row gap, matching the real bubble's
 * timestamp row below the sticker (4dp top padding, one
 * BubbleMeta line, no pill padding of its own).
 */
internal const val CHUNKED_STICKER_STATUS_TOP_DP = 4

data class OptimisticSend(
    val id: Long,
    /** Staged / sticker-pack file to preview, when one exists. */
    val previewFile: File? = null,
    /**
     * [mediaTileCacheKey] captured in the send tap, BEFORE
     * dispatch. Promotion renames [previewFile] away on an IO
     * thread that can win the race against the tile's first
     * composition; computing the key in composition then read
     * length 0 / mtime 0 and missed the staged chip's cache
     * entry every time — the solid grey Processing tile on
     * 7485018d (Kristin 2026-12-23). Captured here, the key
     * names the chip's decode no matter when the tile composes.
     */
    val previewCacheKey: String? = null,
    /** Content URI to preview (a sticker tap, before its copy). */
    val previewUri: String? = null,
    val mimeType: String,
    val caption: String = "",
    val attachmentCount: Int = 1,
    val isSticker: Boolean = false,
    /** Chunked sticker: its real card is 180dp, not the plain 240dp. */
    val isChunkedSticker: Boolean = false,
    val matchNames: Set<String> = emptySet(),
    val matchByToken: Boolean = false,
    val baselineMaxMessageId: Long = 0L,
)

/**
 * True when [message] is this send's real row: a newer outgoing
 * row carrying the send's attachment name (plain / sticker) or
 * transfer-id token (chunked).
 *
 * Encrypted rows carry a wire name instead of the display name,
 * so the name match misses them (the duplicate-sticker bug,
 * Kristin 2026-12-10) and the tile used to retire only in
 * `finishOptimisticSend` — a separate state update from the
 * window emission that lands the real row. Between the two, the
 * thread had neither bubble anchored at the bottom and jumped
 * up to the pre-send position for a frame or two: the whole
 * screen flash on sticker tap-send (Kristin 2026-12-10). A
 * newer outgoing ENCRYPTED row with an attachment of the same
 * mime family therefore also counts as landed, so the tile
 * prunes in the same emission that lands its row and the swap
 * is atomic. [pruneLandedOptimisticSends] lets each landed row
 * retire only one tile, so two quick taps cannot both retire
 * on the first row.
 */
internal fun optimisticSendMatchesRow(
    send: OptimisticSend,
    message: Message,
): Boolean {
    if (message.id <= send.baselineMaxMessageId || message.isIncoming) {
        return false
    }
    val nameMatches = send.matchNames.isNotEmpty() &&
        message.attachments.any { attachment ->
            val name = attachment.fileName ?: return@any false
            if (send.matchByToken) {
                send.matchNames.any { token -> name.contains(token) }
            } else {
                name in send.matchNames
            }
        }
    if (nameMatches) return true
    if (!message.encrypted) return false
    val family = send.mimeType.substringBefore('/').lowercase()
    return message.attachments.any { attachment ->
        attachment.mimeType.substringBefore('/').lowercase() == family
    }
}

/** True when [messages] already carries this send's real row. */
internal fun optimisticSendLanded(
    send: OptimisticSend,
    messages: List<Message>,
): Boolean = messages.any { optimisticSendMatchesRow(send, it) }

/**
 * The optimistic sends whose real row has not landed yet. Each
 * landed row retires only the oldest tile it matches: with two
 * sends in flight, the first row must not retire both tiles
 * (the second bubble would vanish until its own row lands).
 */
internal fun pruneLandedOptimisticSends(
    sends: List<OptimisticSend>,
    messages: List<Message>,
): List<OptimisticSend> {
    if (sends.isEmpty()) return sends
    val consumedRowIds = mutableSetOf<Long>()
    return sends.filter { send ->
        val landedRow = messages.firstOrNull { message ->
            message.id !in consumedRowIds &&
                optimisticSendMatchesRow(send, message)
        }
        if (landedRow == null) {
            true
        } else {
            consumedRowIds += landedRow.id
            false
        }
    }
}

/**
 * Message id -> optimistic tile id for sends whose real row
 * just landed, so the thread list can key the real row with
 * the TILE's item key. The swap then keeps the LazyColumn
 * anchor (same key, same height) instead of removing the
 * anchor item and inserting a new one — which restored the
 * pre-send scroll position for a frame: the whole-screen
 * flash Kristin filmed 2026-12-22. Same one-row-retires-one
 * -tile rule as [pruneLandedOptimisticSends]. Pure,
 * unit-tested.
 */
internal fun landedOptimisticKeyPairs(
    sends: List<OptimisticSend>,
    messages: List<Message>,
): Map<Long, Long> {
    if (sends.isEmpty()) return emptyMap()
    val consumedRowIds = mutableSetOf<Long>()
    val pairs = mutableMapOf<Long, Long>()
    for (send in sends) {
        val landedRow = messages.firstOrNull { message ->
            message.id !in consumedRowIds &&
                optimisticSendMatchesRow(send, message)
        }
        if (landedRow != null) {
            consumedRowIds += landedRow.id
            pairs[landedRow.id] = send.id
        }
    }
    return pairs
}

/**
 * True when the compressing / whole-file-stream tile's real
 * row has landed: a newer outgoing row (past the tile's
 * [baselineMaxMessageId]) carrying an attachment of the same
 * family. The tile must retire in the SAME emission that
 * lands its row — the stream's mirror row lands on the peer
 * ack inside the send, and the tile state cleared in a
 * separate update after, so for a frame or two BOTH showed:
 * the real bubble inserted above the tile (solid blue while
 * its frame decoded), the list jumped up, then the tile
 * left and the bubble slid down into place (Kristin
 * 2027-01-01 video). Pure, unit-tested.
 */
internal fun compressingTileLanded(
    baselineMaxMessageId: Long,
    isVideo: Boolean,
    messages: List<Message>,
): Boolean {
    val family = if (isVideo) "video" else "image"
    return messages.any { message ->
        message.id > baselineMaxMessageId &&
            message.isOutgoing &&
            message.attachments.any { attachment ->
                attachment.mimeType.substringBefore('/').lowercase() == family
            }
    }
}

/**
 * Kristin 2026-12-19 — a single-MMS photo/video send shows the
 * same loading bar as a chunked HD transfer while it is sending,
 * just without the close/cancel button (one MMS already handed
 * to Android cannot be recalled). The optimistic tile carries
 * the bar until the real row lands; this keeps it on the real
 * bubble while the row is still PENDING, so the bar never
 * vanishes mid-send. Stickers, files and audio keep their own
 * sending surfaces; scheduled rows are not sending yet.
 */
internal fun mediaSendingProgressVisible(
    message: Message,
    attachments: List<Attachment>,
): Boolean = message.isOutgoing &&
    message.status == Message.Status.PENDING &&
    // A read receipt is terminal proof of delivery even when
    // the MMS sent-callback never landed and the row still
    // says PENDING: never keep the Sending loader over a
    // bubble already showing "Read ..." (Kristin 2026-12-23).
    message.readAt == null &&
    attachments.any { (it.isImage || it.isVideo) && !it.isStickerAttachment() }

/**
 * The preview cache key for [file] as it exists RIGHT NOW, or
 * null when there is no readable file. Called in the send tap
 * (see [OptimisticSend.previewCacheKey]); pure, unit-tested
 * against the rename-away race.
 */
internal fun optimisticPreviewCacheKey(file: File?): String? =
    file?.takeIf { it.isFile && it.length() > 0L }
        ?.let { mediaTileCacheKey(it) }

/**
 * The instant bubble itself: the media / sticker preview at the
 * outgoing side with the transfer loader and a status pill
 * ("Processing…" until the real row lands and MMS dispatch
 * actually starts, when the real bubble takes over with
 * "Sending…"),
 * sized like the bubble that replaces it (240dp sticker, exact
 * 240x325dp media tile like the HD sending/complete card). The caption, when
 * there is one, sits under the preview inside the tile so the
 * tap reads as the message that was just sent.
 */
@Composable
internal fun OptimisticSendTile(
    send: OptimisticSend,
    videoImageLoader: ImageLoader,
    modifier: Modifier = Modifier,
) {
    // This tile exists only before the real row lands: the
    // file is still being copied / encrypted and, on an
    // encrypted thread, its media key is still going out —
    // the MMS itself has not been dispatched yet. That is
    // Processing for every kind, stickers included (Kristin
    // 2026-12-26 filmed a sticker sitting on "Sending…" for
    // ~24 s while the second key fragment was still leaving;
    // the MMS then sent in ~2 s). The real PENDING row that
    // replaces this tile is the Sending state.
    val sending = stringResource(R.string.thread_status_processing)
    val model: Any? = send.previewFile ?: send.previewUri
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 3.dp, bottom = 3.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        if (send.isSticker) {
            // Exact final row from the first frame (Kristin
            // 2026-12-10, slight flash/drop on tap-send): a plain
            // sticker's real bubble is the 240dp square alone,
            // its timestamp/lock pill OVERLAID bottom-end 8dp in
            // — the Sending pill overlays at that same spot, so
            // the swap changes no height and moves nothing. A
            // chunked sticker's real card is 180dp with the
            // timestamp row BELOW it (4dp gap, one BubbleMeta
            // line) — the Sending pill sits in that row with no
            // vertical padding of its own, reserving exactly
            // that height. Before, both pills sat below the
            // sticker with pill padding, so the row shrank by
            // the extra status height when the real row landed.
            if (send.isChunkedSticker) {
                Column(horizontalAlignment = Alignment.End) {
                    StickerImage(
                        model = model,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(CHUNKED_STICKER_TILE_DP.dp),
                    )
                    SendingPill(
                        label = sending,
                        verticalPadding = 0.dp,
                        modifier = Modifier.padding(
                            top = CHUNKED_STICKER_STATUS_TOP_DP.dp,
                        ),
                    )
                }
            } else {
                Box(modifier = Modifier.size(PLAIN_STICKER_TILE_DP.dp)) {
                    StickerImage(
                        model = model,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                    SendingPill(
                        label = sending,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(
                                end = STICKER_STATUS_OVERLAY_INSET_DP.dp,
                                bottom = STICKER_STATUS_OVERLAY_INSET_DP.dp,
                            ),
                    )
                }
            }
        } else {
            // Exact final HD card box (240x325): Processing and
            // Sending (MB pill + cancel overlay) must not resize
            // or flash when the real chunk row takes over. The
            // tile bitmap decodes once under the transfer's
            // shared cache key at the shared size, so Sending
            // and the sent bubble paint it from cache instead
            // of reloading through a blank tile (Kristin
            // 2026-12-10 HD image flashes).
            val tilePainter = ColorPainter(
                MaterialTheme.colorScheme.surfaceContainerHigh,
            )
            // The staged chip's cache entry (length+mtime key,
            // survives the promotion rename): Coil Compose
            // resolves an explicit memoryCacheKey
            // synchronously, so the actual image paints on
            // the tile's first frame even though the staged
            // path is already gone. The old shape keyed
            // chunked tiles by transfer id and plain tiles
            // not at all — neither matched the chip's entry,
            // so every send sat grey until the real row
            // landed (Kristin 2026-12-22, 4a7afd45).
            // Captured in the tap, never recomputed here: by
            // first composition promotion may already have
            // renamed the staged file away, and a live
            // length/mtime read then keys 0:0 and misses the
            // chip's decode (7485018d grey Processing tile).
            val tileCacheKey = send.previewCacheKey
                ?: optimisticPreviewCacheKey(send.previewFile)
            val cachedTileBitmap =
                rememberMediaTileBitmap(videoImageLoader, tileCacheKey)
            val tileContext = LocalContext.current
            LaunchedEffect(send.id) {
                val diagnostics = ThreadOpenDiagnostics(tileContext)
                diagnostics.append(
                    "media-send tile id=${send.id} " +
                        "cacheKey=$tileCacheKey " +
                        "cacheHit=${cachedTileBitmap != null} " +
                        "previewExists=${send.previewFile?.isFile} " +
                        "previewBytes=${send.previewFile?.length()}",
                )
                if (!diagnostics.enabled) return@LaunchedEffect
                // Frame gaps while the tile is up: the lag /
                // glitch Kristin sees during a send, measured
                // on the tile's own lifetime. One summary line
                // when it retires; no per-frame logging.
                var lastFrameNs = 0L
                var frames = 0
                var slowFrames = 0
                var maxGapMs = 0L
                try {
                    while (true) {
                        withFrameNanos { frameNs ->
                            if (lastFrameNs != 0L) {
                                val gapMs =
                                    (frameNs - lastFrameNs) / 1_000_000L
                                if (gapMs > maxGapMs) maxGapMs = gapMs
                                if (gapMs > 32L) slowFrames++
                            }
                            lastFrameNs = frameNs
                            frames++
                        }
                    }
                } finally {
                    diagnostics.append(
                        "media-send tile id=${send.id} retired " +
                            "frames=$frames slowFrames=$slowFrames " +
                            "maxFrameGapMs=$maxGapMs",
                    )
                }
            }
            // A chunked send's Sending card and sent bubble
            // read the transfer-id key; warm it from the
            // staged file now, while it still exists, so
            // Processing -> Sending paints from cache too.
            val context = LocalContext.current
            val hdCacheKey = if (send.matchByToken) {
                send.matchNames.firstOrNull()?.let { hdTileCacheKey(it) }
            } else {
                null
            }
            androidx.compose.runtime.LaunchedEffect(hdCacheKey, send.previewFile) {
                val file = send.previewFile
                if (hdCacheKey != null && file != null) {
                    videoImageLoader.enqueue(
                        ImageRequest.Builder(context)
                            .data(file)
                            .size(HD_TILE_DECODE_PX)
                            .memoryCacheKey(hdCacheKey)
                            .diskCachePolicy(CachePolicy.DISABLED)
                            .build(),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .width(HD_MEDIA_TILE_WIDTH_DP.dp)
                    .height(HD_MEDIA_TILE_HEIGHT_DP.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                    ),
            ) {
                if (cachedTileBitmap != null) {
                    // The staged chip's decode, painted
                    // synchronously on the first frame.
                    // AsyncImage resolves even a memory hit
                    // asynchronously behind its placeholder.
                    Image(
                        bitmap = cachedTileBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(model)
                            .size(HD_TILE_DECODE_PX)
                            .crossfade(false)
                            .memoryCacheKey(tileCacheKey)
                            .diskCachePolicy(CachePolicy.DISABLED)
                            .build(),
                        // The shared video-frame loader also
                        // decodes still images (it only adds a
                        // decoder).
                        imageLoader = videoImageLoader,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        placeholder = tilePainter,
                        error = tilePainter,
                        fallback = tilePainter,
                        modifier = Modifier.fillMaxSize(),
                        onSuccess = {
                            ThreadOpenDiagnostics(tileContext).append(
                                "media-send tile id=${send.id} " +
                                    "decode=success source=" +
                                    "${it.result.dataSource}",
                            )
                        },
                        onError = {
                            ThreadOpenDiagnostics(tileContext).append(
                                "media-send tile id=${send.id} " +
                                    "decode=error",
                            )
                        },
                    )
                }
                HdDimScrim()
                // No centre bar (Kristin 2026-12-24): the bar is
                // chunked transfers only; this load shows the
                // spinner + Processing pill in the timestamp
                // area below.
                if (send.attachmentCount > 1) {
                    FixedTypeSize {
                        Text(
                            text = pluralStringResource(
                                R.plurals.image_group_photo_count,
                                send.attachmentCount,
                                send.attachmentCount,
                            ),
                            color = Color.White,
                            style = RelayText.BubbleMeta,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(start = 12.dp, top = 12.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color.Black.copy(alpha = 0.5f))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                SendingPill(
                    label = sending,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 8.dp),
                )
            }
        }
    }
    if (send.caption.isNotBlank()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 3.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            Text(
                text = send.caption,
                style = RelayText.BubbleMeta,
                modifier = Modifier.width(240.dp),
            )
        }
    }
}

/**
 * Tiny spinner + "Sending…" pill, like the compressing pill.
 * [verticalPadding] is zero only in the chunked-sticker status
 * row, where the pill must reserve exactly the real timestamp
 * row's one BubbleMeta line.
 */
@Composable
private fun SendingPill(
    label: String,
    modifier: Modifier = Modifier,
    verticalPadding: Dp = 2.dp,
) {
    FixedTypeSize {
        Row(
            modifier = modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.5f))
                .padding(horizontal = 6.dp, vertical = verticalPadding)
                .clearAndSetSemantics { contentDescription = label },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 1.5.dp,
                modifier = Modifier.size(12.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                color = Color.White,
                style = RelayText.BubbleMeta,
            )
        }
    }
}
