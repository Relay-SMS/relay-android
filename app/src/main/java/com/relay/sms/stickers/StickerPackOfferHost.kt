/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.data.stickers.StickerPackOffer
import com.relay.sms.data.stickers.StickerPackOfferAttachment
import com.relay.sms.data.stickers.StickerPackOfferMessage
import com.relay.sms.data.stickers.latestStickerPackOffer
import com.relay.sms.data.stickers.parseSignalPackMessage
import com.relay.sms.data.stickers.parseTelegramPackMessage
import com.relay.sms.domain.model.Message
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import kotlinx.coroutines.launch

/**
 * The receiving side of pack sending, embedded link arm: when
 * the latest incoming message carries a Signal or Telegram
 * pack link in ordinary prose, the recipient is offered the
 * install here. An exact Relay pack message renders as its
 * own card with the Add Stickers button, so it never also
 * prompts here. Installing reuses the existing import paths
 * (Signal's CDN, Relay's Telegram proxy) and is never gated
 * (a received pack is free). "Not now" is remembered per
 * offer, and an already-installed pack never prompts.
 *
 * A custom pack FILE no longer prompts here: its chunk messages
 * collapse into the pack bubble ([StickerPackBubble]), whose
 * "Add Stickers" button is the install offer — in place, under
 * the pack's own title, instead of a dialog over hash-named file
 * bubbles. (The old dialog also never fired for an encrypted
 * pack: chunk detection read the stored relay-media part name,
 * which never parses as a chunk.)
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
                    body = if (
                        parseSignalPackMessage(message.body) != null ||
                        parseTelegramPackMessage(message.body) != null
                    ) {
                        ""
                    } else {
                        message.body
                    },
                    attachments = message.attachments.map { attachment ->
                        StickerPackOfferAttachment(attachment.id, attachment.fileName)
                    },
                    address = message.address,
                )
            },
        )?.takeIf {
            it is StickerPackOffer.SignalLink ||
                it is StickerPackOffer.TelegramLink ||
                it is StickerPackOffer.RelayCatalogLink
        }
    }
    var dismissed by remember { mutableStateOf(dismissedOfferIds(context)) }
    var installing by remember(offer?.offerId) { mutableStateOf(false) }
    var failed by remember(offer?.offerId) { mutableStateOf(false) }
    var installed by remember(offer?.offerId) { mutableStateOf(false) }

    if (offer == null || offer.offerId in dismissed) return
    if (offer is StickerPackOffer.SignalLink &&
        packs.any { it.id == offer.link.packId }
    ) {
        return
    }
    if (offer is StickerPackOffer.TelegramLink &&
        packs.any { it.telegramSetName == offer.link.setName }
    ) {
        return
    }

    fun rememberDismissed() {
        dismissed = dismissed + offer.offerId
        storeDismissedOfferIds(context, dismissed)
    }

    RelayDialog(
        onDismissRequest = { if (!installing) rememberDismissed() },
        title = stringResource(R.string.sticker_pack_offer_title),
        content = {
            if (installing) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(
                            R.string.sticker_pack_installing,
                        ),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            } else {
                val installedPack = if (installed) {
                    when (offer) {
                        is StickerPackOffer.SignalLink ->
                            packs.firstOrNull { it.id == offer.link.packId }
                        is StickerPackOffer.TelegramLink -> packs.firstOrNull {
                            it.telegramSetName == offer.link.setName
                        }
                        is StickerPackOffer.RelayCatalogLink ->
                            packs.firstOrNull {
                                it.relayCatalogSlug == offer.slug
                            }
                        is StickerPackOffer.PackFile -> null
                    }
                } else {
                    null
                }
                Text(
                    text = when {
                        installed && installedPack != null ->
                            stringResource(R.string.sticker_pack_installed) +
                                "\n" + installedPack.title + " · " +
                                stringResource(
                                    R.string.sticker_pack_count,
                                    installedPack.stickerCount,
                                )
                        installed ->
                            stringResource(R.string.sticker_pack_installed)
                        failed ->
                            stringResource(R.string.sticker_pack_offer_failed)
                        else -> stringResource(R.string.sticker_pack_offer_body)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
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
                                is StickerPackOffer.TelegramLink ->
                                    viewModel.installReceivedTelegramLink(offer.link)
                                is StickerPackOffer.RelayCatalogLink -> {
                                    val state =
                                        viewModel.installCatalogLink(offer.slug)
                                    state is InstallUiState.Installed ||
                                        state is InstallUiState.AlreadyInstalled ||
                                        state is InstallUiState.InstalledBuiltin
                                }
                                is StickerPackOffer.PackFile -> false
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
