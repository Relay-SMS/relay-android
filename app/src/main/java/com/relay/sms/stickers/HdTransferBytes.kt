/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.memory.MemoryCache
import coil.request.ImageRequest
import com.relay.sms.R
import com.relay.sms.data.stickers.STICKER_PACK_CHUNK_BYTES
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.RelayMotion
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale
/** Transferred/total bytes shown in an HD transfer's bottom-right pill. */
data class HdTransferBytes(
    val transferredBytes: Long,
    val totalBytes: Long,
)

/** Exact HD media tile box shared by Processing, Sending and complete states. */
internal const val HD_MEDIA_TILE_WIDTH_DP = 240
internal const val HD_MEDIA_TILE_HEIGHT_DP = 325

/**
 * Decode size for every HD tile state. One size plus one cache
 * key per transfer ([hdTileCacheKey]) means Processing,
 * Sending, the complete placeholder and the sent bubble all
 * paint the SAME cached bitmap: no reload, no blank/grey
 * flash at either transition (Kristin 2026-12-10, HD image
 * send flashed Processing→Sending and progress→sent).
 */
internal const val HD_TILE_DECODE_PX = 480

/** Shared Coil cache key for one HD transfer's tile bitmap. */
internal fun hdTileCacheKey(transferId: String): String =
    "relay-hd-tile-$transferId"

/**
 * Shared Coil memory-cache key for one outgoing media file's
 * tile bitmap, identical on every surface that paints it:
 * the staged chip, the optimistic Processing tile and the
 * real bubble. Keyed on length + mtime, NOT path: promotion
 * RENAMES the staged file into durable storage in the send
 * tap (OutgoingAttachmentStoreImpl.promoteToDurable), so a
 * path key — or Coil's generated key, which the chip warmed
 * under a different identity than the tile read — misses,
 * and the tile's preview file no longer exists to decode:
 * the solid grey Processing tile Kristin filmed 2026-12-22
 * on 4a7afd45, image appearing only when the real row
 * landed. Rename preserves length and mtime, so this key
 * survives promotion; with the one shared loader
 * (stickerImageLoader) and an EXPLICIT memoryCacheKey, Coil
 * Compose resolves the chip's decode synchronously and the
 * tile paints the actual image on its first frame.
 * Pure, unit-tested.
 */
internal fun mediaTileCacheKey(lengthBytes: Long, lastModifiedMs: Long): String =
    "relay-media-tile:$lengthBytes:$lastModifiedMs"

/** [mediaTileCacheKey] for a staged / durable media [file]. */
internal fun mediaTileCacheKey(file: File): String =
    mediaTileCacheKey(file.length(), file.lastModified())

/**
 * The tile bitmap already in [loader]'s memory cache under
 * [cacheKey], read SYNCHRONOUSLY during composition.
 * AsyncImage alone cannot paint it on the first frame: its
 * painter starts Empty/Loading and resolves even a memory
 * hit asynchronously, so the grey placeholder showed for a
 * frame or more at every Processing -> Sending swap
 * (Kristin 2026-12-23, 7485018d). An explicit memoryCacheKey
 * is stored verbatim by Coil (no size/transformation extras),
 * so this direct lookup reads exactly the entry the staged
 * chip decoded. Null on a miss / non-bitmap drawable — the
 * caller falls back to AsyncImage. Memory only, no disk.
 */
@Composable
internal fun rememberMediaTileBitmap(
    loader: ImageLoader,
    cacheKey: String?,
): ImageBitmap? = remember(loader, cacheKey) {
    cacheKey?.let { key ->
        loader.memoryCache?.get(MemoryCache.Key(key))
            ?.bitmap?.asImageBitmap()
    }
}

/** How long the completion dim fades out (Kristin 2026-12-11). */
internal const val HD_COMPLETION_FADE_MS = 300

/**
 * The in-flight dim as a scrim OVER the full-opacity tile image,
 * never alpha on the image itself: the same mounted bitmap stays
 * behind it through Processing, Sending and Sent, and completion
 * only fades this scrim away ([HdCompletionScrim]) instead of
 * snapping the image 50% → 100% in one frame — the last flash
 * Kristin saw at the end of an HD image send (2026-12-11). The
 * scrim colour is the tile's own background at 50%, so the
 * composite matches the old alpha-dimmed image exactly.
 */
@Composable
internal fun HdDimScrim(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                MaterialTheme.colorScheme.surfaceContainerHigh
                    .copy(alpha = 0.5f),
            ),
    )
}

/**
 * [HdDimScrim] on the complete tile: starts at the in-flight
 * dim and fades to nothing over [HD_COMPLETION_FADE_MS] when
 * [fadeFromDimmed] (this composition watched the transfer in
 * flight). A tile first composed already complete — scroll-back
 * over an old HD photo — renders no scrim and never fades.
 */
@Composable
internal fun HdCompletionScrim(fadeFromDimmed: Boolean) {
    if (!fadeFromDimmed) return
    val scrimAlpha = remember { Animatable(0.5f) }
    LaunchedEffect(Unit) {
        scrimAlpha.animateTo(
            targetValue = 0f,
            animationSpec = RelayMotion.defaultEffects(),
        )
    }
    if (scrimAlpha.value > 0f) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    MaterialTheme.colorScheme.surfaceContainerHigh
                        .copy(alpha = scrimAlpha.value),
                ),
        )
    }
}

/**
 * Byte counts for the HD status pill. Present chunks carry their
 * stored sizes; a missing chunk is estimated at the full chunk
 * size because the wire name carries only the chunk count, not
 * the file size. The total becomes exact once the final chunk is
 * present (or immediately on the sender, where [exactTotalBytes]
 * is the preview copy's length).
 */
internal fun hdTransferBytes(
    presentBytes: Long,
    presentParts: Int,
    totalParts: Int,
    exactTotalBytes: Long? = null,
    chunkBytes: Long = STICKER_PACK_CHUNK_BYTES.toLong(),
): HdTransferBytes {
    val transferred = presentBytes.coerceAtLeast(0L)
    val missingParts = (totalParts - presentParts).coerceAtLeast(0)
    val estimatedTotal = transferred + missingParts * chunkBytes
    val total = (exactTotalBytes ?: estimatedTotal).coerceAtLeast(transferred)
    return HdTransferBytes(transferredBytes = transferred, totalBytes = total)
}

/** Which loader a chunked transfer may show. */
internal enum class HdProgressKind { Determinate, Indeterminate, None }

/**
 * A completed transfer never shows a loader again: reassembly
 * after the final chunk is not transfer progress, and an
 * indeterminate sweep there read as the app still checking
 * after the video had finished (Kristin 2026-12-06). Failed
 * chunks keep the determinate card so retry stays visible.
 */
internal fun hdProgressKind(
    complete: Boolean,
    failedChunkCount: Int = 0,
    knownFraction: Boolean = true,
): HdProgressKind = when {
    complete && failedChunkCount == 0 -> HdProgressKind.None
    knownFraction -> HdProgressKind.Determinate
    else -> HdProgressKind.Indeterminate
}

/** What a chunked transfer renders while its file materializes. */
internal enum class HdTransferRender { Media, Nothing, Progress, Retry }

/**
 * Completed HD media is just the clickable image/video: no
 * shimmer, placeholder or loader while reassembly finishes in
 * the background (Kristin 2026-12-06). With no preview to show
 * yet, render nothing rather than a placeholder tile.
 * Incomplete transfers keep progress; failed chunks keep retry.
 */
internal fun hdTransferRender(
    complete: Boolean,
    failedChunkCount: Int = 0,
    hasPreview: Boolean,
): HdTransferRender = when {
    failedChunkCount > 0 -> HdTransferRender.Retry
    !complete -> HdTransferRender.Progress
    hasPreview -> HdTransferRender.Media
    else -> HdTransferRender.Nothing
}

/**
 * True when the loaded thread window cuts this transfer: its
 * first part is not among [partIndices], so the rows on screen
 * are only the tail of the transfer. Classification over a
 * sliced window reads a delivered send as partial (50 of 64
 * parts = 10.7/13.7 MB) whose "last chunk" is an old row, so
 * the stall timer fired and a video the recipient had already
 * received showed "Couldn't send" + Retry until a scroll paged
 * the rest in (Kristin 2026-12-06). The window expansion keeps
 * this from happening on thread open; this guard covers every
 * other slicing (expansion cap, search-jump windows).
 */
internal fun hdTransferWindowSliced(partIndices: List<Int>): Boolean =
    (partIndices.minOrNull() ?: 1) > 1

/**
 * Whether an outgoing chunked transfer may show the failure +
 * retry overlay: a genuinely failed chunk, or no new chunk row
 * for [stallMs]. Never for a window-sliced transfer — its
 * missing parts and old "last chunk" are artifacts of what is
 * loaded, not of the send, and retrying would re-send media
 * that may already have arrived.
 */
internal fun hdSendingFailureVisible(
    partIndices: List<Int>,
    failedChunkCount: Int,
    lastChunkDateMs: Long,
    nowMs: Long,
    stallMs: Long,
): Boolean = !hdTransferWindowSliced(partIndices) &&
    (failedChunkCount > 0 || nowMs - lastChunkDateMs > stallMs)

/** "0.3/1.0 MB" — one decimal, like the desktop size labels. */
internal fun formatHdTransferMb(bytes: HdTransferBytes): String {
    val mib = 1024.0 * 1024.0
    return String.format(
        Locale.US,
        "%.1f/%.1f MB",
        bytes.transferredBytes / mib,
        bytes.totalBytes / mib,
    )
}

/**
 * The widest text the pill will show for this transfer — the
 * final total/total. The pill reserves this width from the
 * first chunk: proportional digits made the pill's left edge
 * jump a few dp on every chunk arrival, a slight flash at the
 * tile's bottom (Kristin 2026-12-06).
 */
internal fun hdTransferPillReserveText(bytes: HdTransferBytes): String =
    formatHdTransferMb(
        HdTransferBytes(
            transferredBytes = bytes.totalBytes,
            totalBytes = bytes.totalBytes,
        ),
    )

/**
 * The chunk-transfer loader: a 10dp rounded bar, light fill on a
 * black 55% track, centred by the caller over the tile. Bar only
 * visually; the label and range ride the semantics so assistive
 * tech announces the transfer and its progress.
 */
@Composable
internal fun ChunkTransferProgress(
    parts: Int,
    total: Int,
    contentDescription: String,
    modifier: Modifier = Modifier,
    fillColor: Color = Color.White,
    barWidth: Dp? = null,
) {
    val fraction = if (total <= 0) {
        0f
    } else {
        (parts.toFloat() / total).coerceIn(0f, 1f)
    }
    TransferProgressBar(
        fraction = fraction,
        contentDescription = contentDescription,
        modifier = modifier,
        fillColor = fillColor,
        barWidth = barWidth,
        rangeInfo = ProgressBarRangeInfo(
            current = parts.toFloat().coerceIn(0f, total.coerceAtLeast(0).toFloat()),
            range = 0f..total.coerceAtLeast(0).toFloat(),
        ),
    )
}

/**
 * Spinner + label pill for non-chunked media loads (Kristin
 * 2026-12-24): the progress bar is reserved for chunked
 * sends/receives with a real fraction; every other load shows
 * this pill in the timestamp area instead of an indeterminate
 * bar looping in the centre of the tile.
 */
@Composable
internal fun ProcessingPill(
    label: String,
    modifier: Modifier = Modifier,
) {
    FixedTypeSize {
        Row(
            modifier = modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.5f))
                .padding(horizontal = 6.dp, vertical = 2.dp)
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

/** The same bar without a known fraction (pending key, compression). */
@Composable
internal fun IndeterminateTransferProgress(
    contentDescription: String,
    modifier: Modifier = Modifier,
    fillColor: Color = Color.White,
    barWidth: Dp? = null,
    fraction: Float? = null,
) {
    TransferProgressBar(
        fraction = fraction,
        contentDescription = contentDescription,
        modifier = modifier,
        fillColor = fillColor,
        barWidth = barWidth,
        rangeInfo = if (fraction == null) {
            ProgressBarRangeInfo.Indeterminate
        } else {
            ProgressBarRangeInfo(
                current = fraction.coerceIn(0f, 1f),
                range = 0f..1f,
            )
        },
    )
}

@Composable
private fun TransferProgressBar(
    fraction: Float?,
    contentDescription: String,
    modifier: Modifier,
    fillColor: Color,
    barWidth: Dp?,
    rangeInfo: ProgressBarRangeInfo,
) {
    BoxWithConstraints(
        modifier = modifier
            .then(
                if (barWidth != null) Modifier.width(barWidth) else Modifier.fillMaxWidth(),
            )
            .height(10.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .semantics {
                this.contentDescription = contentDescription
                progressBarRangeInfo = rangeInfo
            },
    ) {
        if (fraction != null) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .clip(RoundedCornerShape(5.dp))
                    .background(fillColor),
            )
        } else {
            val transition = rememberInfiniteTransition(label = "transferProgress")
            val slide by transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "transferProgressSlide",
            )
            val segmentWidth = maxWidth * 0.35f
            Box(
                modifier = Modifier
                    .offset(x = maxWidth * (-0.35f + slide * 1.35f))
                    .width(segmentWidth)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(5.dp))
                    .background(fillColor),
            )
        }
    }
}

/**
 * Solid grey loading background with a slow shimmer, shown until
 * a blurry preview or first frame arrives. Decorative: the
 * progress bar and status pill carry the meaning.
 */
@Composable
internal fun TransferShimmerBackground(modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val transition = rememberInfiniteTransition(label = "transferShimmer")
    val shimmerAlpha by transition.animateFloat(
        initialValue = 0.04f,
        targetValue = 0.14f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1400, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "transferShimmerAlpha",
    )
    Box(
        modifier = modifier
            .background(cs.surfaceContainerHigh)
            .clearAndSetSemantics { },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.White.copy(alpha = shimmerAlpha)),
        )
    }
}

/**
 * Bottom-right HD status replacing the time during a transfer:
 * the tiny existing image/video glyph plus transferred/total MB.
 */
@Composable
internal fun HdTransferStatusPill(
    isVideo: Boolean,
    incoming: Boolean,
    bytes: HdTransferBytes,
    modifier: Modifier = Modifier,
    grouped: Boolean = false,
    /** Label override (direct stream: kind unknown at BEGIN). */
    labelOverride: String? = null,
) {
    val mbText = formatHdTransferMb(bytes)
    val label = labelOverride ?: stringResource(
        when {
            grouped && incoming -> R.string.receiving_hd_images
            incoming && isVideo -> R.string.receiving_hd_video
            incoming -> R.string.receiving_hd_image
            isVideo -> R.string.sending_hd_video
            else -> R.string.sending_hd_image
        },
    )
    val description = stringResource(
        R.string.hd_transfer_status_description,
        label,
        mbText,
    )
    FixedTypeSize {
        Row(
            modifier = modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = 0.5f))
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .clearAndSetSemantics { contentDescription = description },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(
                    if (isVideo) R.drawable.ic_videocam else R.drawable.ic_image_outline,
                ),
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(4.dp))
            // Fixed width: an invisible total/total reserves the
            // pill's final width, tabular digits keep every
            // chunk's update inside it — the pill never resizes
            // or flashes as chunks arrive.
            val pillTextStyle = RelayText.BubbleMeta.copy(
                fontFeatureSettings = "tnum",
            )
            Box {
                Text(
                    text = hdTransferPillReserveText(bytes),
                    color = Color.White,
                    style = pillTextStyle,
                    maxLines = 1,
                    modifier = Modifier.alpha(0f),
                )
                Text(
                    text = mbText,
                    color = Color.White,
                    style = pillTextStyle,
                    maxLines = 1,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
        }
    }
}

/**
 * An oversized video being compressed before it can send: the
 * first frame at 50% (grey shimmer until it decodes), the same
 * centred loader as an HD transfer, and a tiny spinner +
 * "Compressing" pill where the time will sit. The HD sending
 * card takes over once compression finishes.
 */
@Composable
internal fun CompressingVideoTile(
    file: File,
    videoImageLoader: ImageLoader,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
    /** Whole-file direct stream: smooth MB pill instead of Compressing. */
    streamBytes: HdTransferBytes? = null,
    streamIsVideo: Boolean = true,
) {
    val compressing = stringResource(R.string.video_compressing)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 3.dp, bottom = 3.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Box(
            modifier = Modifier
                .width(HD_MEDIA_TILE_WIDTH_DP.dp)
                .height(HD_MEDIA_TILE_HEIGHT_DP.dp)
                .clip(RoundedCornerShape(24.dp)),
        ) {
            TransferShimmerBackground(modifier = Modifier.fillMaxSize())
            AsyncImage(
                model = ImageRequest.Builder(
                    androidx.compose.ui.platform.LocalContext.current,
                )
                    .data(file)
                    .size(HD_TILE_DECODE_PX)
                    .crossfade(false)
                    // The staged chip's entry: first frame
                    // paints immediately, no grey shimmer
                    // while it re-decodes (Kristin 2026-12-22).
                    .memoryCacheKey(mediaTileCacheKey(file))
                    .diskCachePolicy(coil.request.CachePolicy.DISABLED)
                    .build(),
                imageLoader = videoImageLoader,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            HdDimScrim()
            if (onCancel != null) {
                HdTransferCancelButton(
                    onCancel = onCancel,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                )
            }
            if (streamBytes != null) {
                // Loader bar centred on the tile, exactly the
                // chunked HD card (Kristin, 2026-12-31: the
                // stream showed only the small MB count — no
                // bar, and the X sat flush in the corner).
                Box(modifier = Modifier.align(Alignment.Center)) {
                    ChunkTransferProgress(
                        parts = streamBytes.transferredBytes
                            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                        total = streamBytes.totalBytes
                            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                        contentDescription = stringResource(
                            if (streamIsVideo) {
                                R.string.sending_hd_video
                            } else {
                                R.string.sending_hd_image
                            },
                        ),
                        barWidth = 160.dp,
                    )
                }
            }
            if (streamBytes != null) {
                HdTransferStatusPill(
                    isVideo = streamIsVideo,
                    incoming = false,
                    bytes = streamBytes,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 8.dp),
                )
            }
            if (streamBytes == null) {
                FixedTypeSize {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.Black.copy(alpha = 0.5f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                            .clearAndSetSemantics { contentDescription = compressing },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 1.5.dp,
                            modifier = Modifier.size(12.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = compressing,
                            color = Color.White,
                            style = RelayText.BubbleMeta,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Incoming whole-file direct stream tile (Kristin,
 * 2026-12-31): the recipient saw nothing until the insert
 * landed. Same 240x325 box, shimmer (BEGIN carries no
 * preview — ciphertext only, and incoming chunked HD never
 * shows a blurry thumb either), centred loader bar, MB
 * received/total pill and the white X top-right with its
 * confirm, exactly the chunked HD receive card. The real
 * bubble replaces it at the same height on insert.
 */
@Composable
internal fun IncomingDirectStreamTile(
    bytes: HdTransferBytes,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 3.dp, bottom = 3.dp),
        horizontalArrangement = Arrangement.Start,
    ) {
        Box(
            modifier = Modifier
                .width(HD_MEDIA_TILE_WIDTH_DP.dp)
                .height(HD_MEDIA_TILE_HEIGHT_DP.dp)
                .clip(RoundedCornerShape(24.dp)),
        ) {
            TransferShimmerBackground(modifier = Modifier.fillMaxSize())
            Box(modifier = Modifier.align(Alignment.Center)) {
                ChunkTransferProgress(
                    parts = bytes.transferredBytes
                        .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    total = bytes.totalBytes
                        .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
                    contentDescription = stringResource(
                        R.string.receiving_direct_file,
                    ),
                    barWidth = 160.dp,
                )
            }
            HdTransferCancelButton(
                onCancel = onCancel,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp),
            )
            HdTransferStatusPill(
                isVideo = false,
                incoming = true,
                bytes = bytes,
                labelOverride = stringResource(
                    R.string.receiving_direct_file,
                ),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 8.dp),
            )
        }
    }
}

/**
 * One in-flight chunked transfer the user asked to cancel:
 * everything the thread needs to stop it locally and tell the
 * other side. [extension] is the chunk wire extension (`zip`
 * for a sticker pack), [leaderMessageId] the transfer's anchor
 * row (deleting it expands to the whole transfer).
 */
data class ChunkedTransferCancelRequest(
    val transferId: String,
    val extension: String,
    val isSticker: Boolean,
    val incoming: Boolean,
    val leaderMessageId: Long,
    val total: Int,
)

/**
 * Kristin 2026-12-08 — the cancel button on a sending /
 * receiving HD card: her close-circle icon (27dp), tapping it
 * asks first, and only the confirm stops the transfer.
 * [onCancel] is the confirmed action. 2026-12-09: the solid
 * filled icon she supplied, with no dark disc behind it (the
 * readability tradeoff is hers), and the confirm popup wears
 * the standard popup buttons ([RelayPillButton] /
 * [RelayTextButton]) — the plain Material button's dark-mode
 * blue was a different blue from every other popup.
 */
@Composable
internal fun HdTransferCancelButton(
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirming by remember {
        mutableStateOf(false)
    }
    IconButton(
        onClick = { confirming = true },
        modifier = modifier.size(44.dp),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_hd_transfer_cancel),
            contentDescription = stringResource(R.string.hd_cancel_transfer),
            tint = Color.White,
            modifier = Modifier.size(29.dp),
        )
    }
    if (confirming) {
        com.relay.sms.ui.components.RelayDialog(
            onDismissRequest = { confirming = false },
            title = stringResource(R.string.hd_cancel_transfer),
            content = { Text(stringResource(R.string.hd_cancel_transfer_body)) },
            confirmButton = {
                com.relay.sms.ui.components.RelayPillButton(
                    text = stringResource(R.string.hd_cancel_transfer),
                    onClick = {
                        confirming = false
                        onCancel()
                    },
                )
            },
            dismissButton = {
                com.relay.sms.ui.components.RelayTextButton(
                    text = stringResource(R.string.hd_keep_transfer),
                    onClick = { confirming = false },
                )
            },
        )
    }
}

/** The cancel request for one transfer card (see [HdTransferCancelButton]). */
fun chunkedCancelRequest(
    ui: StickerPackTransferUi,
    extension: String,
    isSticker: Boolean,
): ChunkedTransferCancelRequest = ChunkedTransferCancelRequest(
    transferId = ui.transfer.transferId,
    extension = extension,
    isSticker = isSticker,
    incoming = ui.transfer.incoming,
    leaderMessageId = ui.transfer.leaderMessageId,
    total = ui.transfer.total,
)

/** Whether a transfer card may offer cancel: in flight, or failed. */
internal fun hdCancelOffered(ui: StickerPackTransferUi): Boolean =
    !ui.transfer.complete || ui.failedChunkCount > 0

/** The shared cancel-tombstone store, or null where Hilt cannot serve it. */
@Composable
internal fun rememberHdCancelStore(): com.relay.sms.e2e.HdTransferCancelStore? {
    val context = androidx.compose.ui.platform.LocalContext.current
    return remember(context) {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                com.relay.sms.sync.ChunkRecoveryEntryPoint::class.java,
            ).hdTransferCancelStore()
        }.getOrNull()
    }
}

/** Pack-card cancel button, shown while the pack is still arriving. */
@Composable
internal fun PackTransferCancelButton(
    ui: StickerPackTransferUi,
    onCancelChunkedTransfer: ((ChunkedTransferCancelRequest) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (!ui.transfer.complete && onCancelChunkedTransfer != null) {
        HdTransferCancelButton(
            onCancel = {
                onCancelChunkedTransfer(chunkedCancelRequest(ui, "zip", true))
            },
            modifier = modifier,
        )
    }
}

/**
 * Completion fade (Kristin 2026-12-11): true while the complete
 * tile should fade its dim scrim out — only for a composition
 * that watched this transfer in flight. First composed complete
 * (scroll-back) shows full opacity immediately, no fade. The
 * placeholder holds for the fade's length so the final bubble
 * never replaces it mid-fade at full opacity.
 */
@Composable
internal fun rememberCompletionFade(
    transfer: com.relay.sms.data.stickers.StickerPackTransfer,
): Boolean {
    val sawIncomplete = remember(transfer.transferId) {
        !transfer.complete
    }
    var fadeDone by remember(transfer.transferId) {
        mutableStateOf(false)
    }
    LaunchedEffect(transfer.complete, sawIncomplete) {
        if (transfer.complete && sawIncomplete) {
            delay(HD_COMPLETION_FADE_MS.toLong())
            fadeDone = true
        }
    }
    return sawIncomplete && !fadeDone
}
