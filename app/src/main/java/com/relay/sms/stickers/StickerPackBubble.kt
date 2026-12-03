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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.stickers.RelayPackManifest
import com.relay.sms.data.stickers.StickerPackOfferAttachment
import com.relay.sms.data.stickers.StickerPackOfferMessage
import com.relay.sms.data.stickers.StickerPackTransfer
import com.relay.sms.data.stickers.parseRelayManifest
import com.relay.sms.data.stickers.parseStickerPackChunk
import com.relay.sms.data.stickers.stickerPackTransfers
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.e2e.E2eMediaResolver
import com.relay.sms.sync.client.ClientDownloadState
import com.relay.sms.ui.components.BubbleMenu
import com.relay.sms.ui.components.BubbleMenuToggles
import com.relay.sms.ui.components.BubbleReactionOverlay
import com.relay.sms.ui.components.BubbleTimestamp
import com.relay.sms.ui.components.GroupMessageAvatar
import com.relay.sms.ui.components.QuickReactionConfig
import com.relay.sms.ui.components.groupMessageRowStartPadding
import com.relay.sms.ui.components.jumpHighlightRing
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * One chunk message's place in its pack transfer, for the thread
 * list: the leader renders the one pack bubble, every other chunk
 * message renders nothing. [lastMessage] carries the bubble's
 * time/status (the run rules judge it against the message after
 * the transfer, not the next chunk).
 */
data class StickerPackTransferUi(
    val transfer: StickerPackTransfer,
    /** The present chunks' attachments, in chunk order. */
    val chunkAttachments: List<Attachment>,
    val isLeader: Boolean,
    val lastMessage: Message,
    val showTimestamp: Boolean,
    val showStatus: Boolean,
    val showSenderAvatar: Boolean,
)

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
fun rememberStickerPackTransfers(messages: List<Message>): Map<Long, StickerPackTransferUi> {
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
    val keyNames by keyNamesFlow.collectAsStateWithLifecycle(initialValue = emptyMap())
    return remember(messages, keyNames) {
        val offerMessages = messages.map { message ->
            val sole = message.attachments.singleOrNull()
            val chunkAttachment = sole?.takeIf {
                message.body.isBlank() && message.replyToMessageId == null && !it.isAudio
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
        val transfers = stickerPackTransfers(offerMessages)
        if (transfers.isEmpty()) return@remember emptyMap()
        val messagesById = messages.associateBy { it.id }
        val attachmentsById = messages.flatMap { it.attachments }.associateBy { it.id }
        val uiByTransfer = transfers.associateWith { transfer ->
            val lastMessage = messagesById.getValue(transfer.lastMessageId)
            val nextAfterLast = messages.getOrNull(messages.indexOf(lastMessage) + 1)
            StickerPackTransferUi(
                transfer = transfer,
                chunkAttachments = transfer.parts.map {
                    attachmentsById.getValue(it.attachmentId)
                },
                isLeader = false,
                lastMessage = lastMessage,
                showTimestamp = isLastOfSenderRun(lastMessage, nextAfterLast),
                showStatus = isLastOutgoingOfRun(lastMessage, nextAfterLast),
                showSenderAvatar = isLastOfGroupSenderRun(lastMessage, nextAfterLast),
            )
        }
        // Every chunk message maps to its transfer — including a
        // re-sent duplicate chunk, which hides like any member.
        val byKey = transfers.associateBy {
            Triple(it.transferId, it.incoming, messagesById.getValue(it.leaderMessageId).address)
        }
        buildMap {
            for (offerMessage in offerMessages) {
                for (attachment in offerMessage.attachments) {
                    val chunk = parseStickerPackChunk(attachment.fileName)
                    if (chunk != null) {
                        val transfer = byKey[
                            Triple(chunk.transferId, offerMessage.incoming, offerMessage.address),
                        ]
                        if (transfer != null) {
                            put(
                                offerMessage.messageId,
                                uiByTransfer.getValue(transfer).copy(
                                    isLeader = offerMessage.messageId == transfer.leaderMessageId,
                                ),
                            )
                        }
                    }
                }
            }
        }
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
    viewModel: StickerPackViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val resolver = rememberMediaResolver(context)
    val scope = rememberCoroutineScope()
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
                            onClick = { menuExpanded = true },
                            onLongClick = { menuExpanded = true },
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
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
                        message = ui.lastMessage,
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
                currentReaction = message.reactionEmoji.takeIf { message.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
        }
    }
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

/** Concatenates the transfer's chunk bytes in order; null when any part is unreadable. */
private suspend fun reassemblePackZip(
    context: Context,
    resolver: E2eMediaResolver,
    ui: StickerPackTransferUi,
): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    for (attachment in ui.chunkAttachments) {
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
    resolver: E2eMediaResolver,
    attachment: Attachment,
): ByteArray? {
    if (RelayMediaFilename.isEncryptedPart(attachment.mimeType, attachment.fileName)) {
        if (resolver.keyFor(attachment) == null) return null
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
