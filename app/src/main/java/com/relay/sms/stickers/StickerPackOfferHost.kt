/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.data.stickers.StickerPackOffer
import com.relay.sms.data.stickers.StickerPackOfferAttachment
import com.relay.sms.data.stickers.StickerPackOfferMessage
import com.relay.sms.data.stickers.latestStickerPackOffer
import com.relay.sms.data.stickers.parseRelayManifest
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * The receiving side of pack sending: when the latest incoming
 * message in this thread carries a Signal pack link, or the last
 * chunk of a custom pack file lands, the recipient is offered the
 * install here. Installing reuses the existing import paths and is
 * never gated (a received pack is free). "Not now" is remembered
 * per offer, and an already-installed pack never prompts.
 */
@Composable
fun StickerPackOfferHost(
    messages: List<Message>,
    viewModel: StickerPackViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    val offer = remember(messages) {
        latestStickerPackOffer(
            messages.map { message ->
                StickerPackOfferMessage(
                    messageId = message.id,
                    incoming = message.isIncoming,
                    body = message.body,
                    attachments = message.attachments.map { attachment ->
                        StickerPackOfferAttachment(attachment.id, attachment.fileName)
                    },
                )
            },
        )
    }
    var dismissed by remember { mutableStateOf(dismissedOfferIds(context)) }
    // A custom pack file: reassemble the chunks (when their bytes
    // are on this device) to name the pack and skip installed ones.
    val packFile by produceState<ByteArray?>(initialValue = null, offer, messages) {
        value = if (offer is StickerPackOffer.PackFile) {
            withContext(Dispatchers.IO) { reassemblePackFile(context, messages, offer) }
        } else {
            null
        }
    }
    val packTitle = remember(packFile) { packFile?.let { packTitleOf(it) } }
    val manifestId = remember(packFile) { packFile?.let { packIdOf(it) } }
    var installing by remember(offer?.offerId) { mutableStateOf(false) }
    var failed by remember(offer?.offerId) { mutableStateOf(false) }
    var installed by remember(offer?.offerId) { mutableStateOf(false) }

    if (offer == null || offer.offerId in dismissed) return
    if (offer is StickerPackOffer.SignalLink && packs.any { it.id == offer.link.packId }) return
    if (offer is StickerPackOffer.PackFile) {
        if (packFile == null) return
        if (manifestId != null && packs.any { it.id == manifestId }) return
    }

    fun rememberDismissed() {
        dismissed = dismissed + offer.offerId
        storeDismissedOfferIds(context, dismissed)
    }

    RelayDialog(
        onDismissRequest = { if (!installing) rememberDismissed() },
        title = stringResource(R.string.sticker_pack_offer_title),
        content = {
            Text(
                text = when {
                    installed -> stringResource(R.string.sticker_pack_installed)
                    failed -> stringResource(R.string.sticker_pack_offer_failed)
                    packTitle != null -> stringResource(R.string.sticker_pack_offer_body_named, packTitle)
                    else -> stringResource(R.string.sticker_pack_offer_body)
                },
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        confirmButton = {
            if (installed) {
                RelayTextButton(
                    text = stringResource(R.string.action_close),
                    onClick = { rememberDismissed() },
                )
            } else {
                RelayTextButton(
                    text = stringResource(
                        if (installing) {
                            R.string.sticker_pack_installing
                        } else {
                            R.string.sticker_pack_offer_install
                        },
                    ),
                    confirm = true,
                    onClick = {
                        if (installing) return@RelayTextButton
                        installing = true
                        failed = false
                        scope.launch {
                            val ok = when (offer) {
                                is StickerPackOffer.SignalLink ->
                                    viewModel.installReceivedSignalLink(offer.link)
                                is StickerPackOffer.PackFile ->
                                    packFile?.let { viewModel.installReceivedPackBytes(it) } ?: false
                            }
                            installing = false
                            if (ok) installed = true else failed = true
                        }
                    },
                )
            }
        },
        dismissButton = {
            if (!installed) {
                RelayTextButton(
                    text = stringResource(R.string.sticker_pack_offer_not_now),
                    onClick = { if (!installing) rememberDismissed() },
                )
            }
        },
    )
}

/** Concatenates a pack file's chunk attachments in order; null when any bytes are missing. */
private fun reassemblePackFile(
    context: Context,
    messages: List<Message>,
    offer: StickerPackOffer.PackFile,
): ByteArray? {
    val byId = messages.flatMap { it.attachments }.associateBy { it.id }
    val out = java.io.ByteArrayOutputStream()
    for (attachmentId in offer.attachmentIds) {
        val attachment = byId[attachmentId] ?: return null
        val bytes = readAttachmentBytes(context, attachment) ?: return null
        out.write(bytes)
    }
    return out.toByteArray()
}

private fun readAttachmentBytes(context: Context, attachment: Attachment): ByteArray? =
    runCatching {
        if (attachment.localUri.startsWith("content://")) {
            context.contentResolver.openInputStream(Uri.parse(attachment.localUri))?.use { it.readBytes() }
        } else {
            File(attachment.localUri).takeIf { it.exists() }?.readBytes()
        }
    }.getOrNull()

/** The title inside a pack zip's manifest, when readable. */
private fun packTitleOf(zipBytes: ByteArray): String? = packManifestOf(zipBytes)?.title

/** The pack id inside a pack zip's manifest, when readable. */
private fun packIdOf(zipBytes: ByteArray): String? = packManifestOf(zipBytes)?.id

private fun packManifestOf(zipBytes: ByteArray) = runCatching {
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

private fun dismissedOfferIds(context: Context): Set<String> =
    context.getSharedPreferences(OFFER_PREFS, Context.MODE_PRIVATE)
        .getStringSet(OFFER_DISMISSED_KEY, emptySet())
        .orEmpty()
        .toSet()

private fun storeDismissedOfferIds(context: Context, ids: Set<String>) {
    context.getSharedPreferences(OFFER_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putStringSet(OFFER_DISMISSED_KEY, ids)
        .apply()
}

private const val OFFER_PREFS = "sticker_pack_offers"
private const val OFFER_DISMISSED_KEY = "dismissed_offer_ids"
