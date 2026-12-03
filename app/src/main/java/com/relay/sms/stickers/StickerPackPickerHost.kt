/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.ui.components.EmojiPickerPanel
import com.relay.sms.ui.components.EmojiPickerTab
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import kotlinx.coroutines.launch

/**
 * Round A — the composer picker with custom packs wired in.
 *
 * Both the thread and the note thread render this instead of
 * [EmojiPickerPanel] directly: it owns the pack state (the installed
 * packs flow, the install sheet, the pack detail dialog, the remove
 * confirmation, the share-to-Relay-contact picker) and forwards the plain
 * emoji/GIF/built-in-sticker callbacks untouched.
 *
 * The plus icon is the LEADING slot of the composer's search bar
 * ([EmojiPickerPanel.onAddPackClick]): it opens the install sheet.
 * The reaction picker never renders this host — it renders the shared
 * search bar directly with the close button — so it is unaffected.
 *
 * Custom-sticker taps resolve through [customStickerSendUri] here:
 * plain MMS converts WebP → PNG, E2E sends the original, an
 * over-cap sticker reports [onCustomStickerTooLarge] and the panel
 * stays open. A successful tap stages the URI via
 * [onCustomStickerReady] and closes the panel, like the built-in
 * sticker flow.
 */
@Composable
fun StickerPackPickerHost(
    selectedTab: EmojiPickerTab,
    onTabSelected: (EmojiPickerTab) -> Unit,
    onClose: () -> Unit,
    onEmojiSelected: (String) -> Unit,
    onStickerSelected: (String) -> Unit,
    onGifSelected: (String) -> Unit,
    onCustomStickerReady: (Uri) -> Unit,
    /**
     * Over-cap refusal. True when the sticker is over even the
     * chunked-parts cap in a Relay thread (too big, period);
     * false for plain MMS (the invite pitch applies there).
     */
    onCustomStickerTooLarge: (Boolean) -> Unit,
    /**
     * An oversize sticker in an encrypted (Relay-to-Relay) thread:
     * send it chunked across MMS instead of refusing. Null (notes,
     * plain threads) keeps the refusal.
     */
    onChunkedSticker: ((StickerPack, StickerPackItem) -> Unit)? = null,
    onCustomStickerFailed: () -> Unit,
    isE2eEncrypted: Boolean,
    modifier: Modifier = Modifier,
    /** Notes save stickers into the note, never as MMS: no MMS cap there. */
    enforceMmsCap: Boolean = true,
    reservedTopPx: Float = 0f,
    reservedHeaderPx: Float = 0f,
    reservedBottomPx: Float = 0f,
    viewModel: StickerPackViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    var installOpen by remember { mutableStateOf(false) }
    var detailPack by remember { mutableStateOf<StickerPack?>(null) }
    var removePack by remember { mutableStateOf<StickerPack?>(null) }
    var sharePackTarget by remember { mutableStateOf<StickerPack?>(null) }
    var sendResult by remember { mutableStateOf<PackSendResult?>(null) }

    fun sendCustomSticker(pack: StickerPack, item: StickerPackItem) {
        scope.launch {
            when (val result = customStickerSendUri(context, pack.id, item, isE2eEncrypted, enforceMmsCap)) {
                is CustomStickerSendResult.Ready -> {
                    detailPack = null
                    onCustomStickerReady(result.uri)
                    onClose()
                }
                CustomStickerSendResult.TooLarge -> {
                    val chunkable = isE2eEncrypted && onChunkedSticker != null &&
                        com.relay.sms.data.stickers.StickerPackFiles
                            .stickerFile(context, pack.id, item.file).length() <=
                        com.relay.sms.data.stickers.SINGLE_STICKER_MAX_CHUNKS *
                        com.relay.sms.data.stickers.STICKER_PACK_CHUNK_BYTES
                    if (chunkable) {
                        detailPack = null
                        onChunkedSticker.invoke(pack, item)
                        onClose()
                    } else {
                        onCustomStickerTooLarge(isE2eEncrypted && onChunkedSticker != null)
                    }
                }
                CustomStickerSendResult.Failed -> onCustomStickerFailed()
            }
        }
    }

    EmojiPickerPanel(
        selectedTab = selectedTab,
        onTabSelected = onTabSelected,
        onClose = onClose,
        onEmojiSelected = onEmojiSelected,
        onStickerSelected = onStickerSelected,
        onGifSelected = onGifSelected,
        modifier = modifier,
        packs = packs,
        onCustomStickerSelected = ::sendCustomSticker,
        onViewPack = { detailPack = it },
        // Share goes to the same Relay-contact picker as Send:
        // the OS chooser never listed Relay itself.
        onSharePack = { sharePackTarget = it },
        onRemovePack = { removePack = it },
        onRenamePack = { pack, title -> viewModel.renamePack(pack.id, title) },
        onAddPackClick = { installOpen = true },
        reservedTopPx = reservedTopPx,
        reservedHeaderPx = reservedHeaderPx,
        reservedBottomPx = reservedBottomPx,
    )

    if (installOpen) {
        StickerPackManageScreen(
            viewModel = viewModel,
            packs = packs,
            onDismiss = {
                installOpen = false
                viewModel.resetInstallState()
            },
            onViewPack = { detailPack = it },
            onSendPack = { sharePackTarget = it },
            onRemovePack = { removePack = it },
        )
    }

    detailPack?.let { pack ->
        StickerPackDetailScreen(
            pack = pack,
            viewModel = viewModel,
            onDismiss = { detailPack = null },
            onStickerSelected = { item -> sendCustomSticker(pack, item) },
            onRemovePack = { removePack = it },
            onPackSendResult = { sendResult = it },
        )
    }

    sharePackTarget?.let { pack ->
        StickerPackSendPicker(
            pack = pack,
            viewModel = viewModel,
            onDismiss = { sharePackTarget = null },
            onResult = { result ->
                sharePackTarget = null
                sendResult = result
            },
        )
    }

    sendResult?.let { result ->
        RelayDialog(
            onDismissRequest = { sendResult = null },
            title = stringResource(R.string.sticker_pack_send_title),
            content = {
                Text(
                    text = stringResource(
                        when (result) {
                            PackSendResult.Sent -> R.string.sticker_pack_send_sent
                            PackSendResult.TooLarge -> R.string.sticker_pack_send_too_large
                            PackSendResult.Failed -> R.string.sticker_pack_send_failed
                        },
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
            },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_close),
                    onClick = { sendResult = null },
                )
            },
        )
    }

    removePack?.let { pack ->
        RelayDialog(
            onDismissRequest = { removePack = null },
            title = stringResource(R.string.sticker_pack_remove_title),
            content = {
                Text(
                    text = stringResource(R.string.sticker_pack_remove_body, pack.title),
                    style = MaterialTheme.typography.bodyLarge,
                )
            },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.sticker_pack_remove),
                    onClick = {
                        viewModel.removePack(pack.id)
                        removePack = null
                        if (detailPack?.id == pack.id) detailPack = null
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { removePack = null },
                )
            },
        )
    }
}
