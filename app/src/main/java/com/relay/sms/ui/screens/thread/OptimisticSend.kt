/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work is
 * copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import com.relay.sms.R
import com.relay.sms.domain.model.Message
import com.relay.sms.stickers.IndeterminateTransferProgress
import com.relay.sms.stickers.StickerImage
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
data class OptimisticSend(
    val id: Long,
    /** Staged / sticker-pack file to preview, when one exists. */
    val previewFile: File? = null,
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
 * The instant bubble itself: the media / sticker preview at the
 * outgoing side with the transfer loader and a status pill
 * ("Processing…" for a video, "Sending…" otherwise),
 * sized like the bubble that replaces it (240dp sticker, 240dp
 * media tile like the compressing-video tile). The caption, when
 * there is one, sits under the preview inside the tile so the
 * tap reads as the message that was just sent.
 */
@Composable
internal fun OptimisticSendTile(
    send: OptimisticSend,
    videoImageLoader: ImageLoader,
    modifier: Modifier = Modifier,
) {
    val sending = stringResource(
        if (send.mimeType.startsWith("video/")) {
            R.string.thread_status_processing
        } else {
            R.string.thread_status_pending
        },
    )
    val model: Any? = send.previewFile ?: send.previewUri
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 3.dp, bottom = 3.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        if (send.isSticker) {
            // Final sticker size (240dp square, like the real
            // bubble) and the animated renderer, so the tile is
            // the sticker itself — no smaller duplicate, no size
            // jump when the real row takes over. The Sending
            // spinner sits below it, where the timestamp lands.
            Column(horizontalAlignment = Alignment.End) {
                StickerImage(
                    model = model,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(if (send.isChunkedSticker) 180.dp else 240.dp),
                )
                SendingPill(
                    label = sending,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .width(240.dp)
                    .height(300.dp)
                    .clip(RoundedCornerShape(24.dp)),
            ) {
                AsyncImage(
                    model = model,
                    // The shared video-frame loader also decodes
                    // still images (it only adds a decoder).
                    imageLoader = videoImageLoader,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(0.5f),
                )
                Box(modifier = Modifier.align(Alignment.Center)) {
                    IndeterminateTransferProgress(
                        contentDescription = sending,
                        barWidth = 160.dp,
                        fraction = null,
                    )
                }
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

/** Tiny spinner + "Sending…" pill, like the compressing pill. */
@Composable
private fun SendingPill(label: String, modifier: Modifier = Modifier) {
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
