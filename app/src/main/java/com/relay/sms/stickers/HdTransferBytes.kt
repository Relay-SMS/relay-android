/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import com.relay.sms.R
import com.relay.sms.data.stickers.STICKER_PACK_CHUNK_BYTES
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.RelayText
import java.io.File
import java.util.Locale

/** Transferred/total bytes shown in an HD transfer's bottom-right pill. */
data class HdTransferBytes(
    val transferredBytes: Long,
    val totalBytes: Long,
)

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
) {
    val mbText = formatHdTransferMb(bytes)
    val label = stringResource(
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
            Text(
                text = mbText,
                color = Color.White,
                style = RelayText.BubbleMeta,
            )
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
    progress: Float?,
    videoImageLoader: ImageLoader,
    modifier: Modifier = Modifier,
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
                .width(240.dp)
                .height(325.dp)
                .clip(RoundedCornerShape(24.dp)),
        ) {
            TransferShimmerBackground(modifier = Modifier.fillMaxSize())
            AsyncImage(
                model = file,
                imageLoader = videoImageLoader,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(0.5f),
            )
            Box(modifier = Modifier.align(Alignment.Center)) {
                IndeterminateTransferProgress(
                    contentDescription = compressing,
                    barWidth = 160.dp,
                    fraction = progress,
                )
            }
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
