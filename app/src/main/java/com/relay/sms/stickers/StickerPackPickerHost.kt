/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.relay.sms.diagnostics.ThreadOpenDiagnostics
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackAccessPolicy
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.ui.components.EmojiPickerPanel
import com.relay.sms.ui.components.EmojiPickerTab
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.StickerPackLimitActions
import com.relay.sms.ui.screens.license.ProLicenseNavigator
import com.relay.sms.ui.screens.license.rememberIsPro
import kotlinx.coroutines.launch

/**
 * Round A — the composer picker with custom packs wired in.
 *
 * Both the thread and the note thread render this instead of
 * [EmojiPickerPanel] directly: it owns the pack state (the installed
 * packs flow, the install sheet, the pack detail dialog, the remove
 * confirmation, the share-to-Relay-contact picker) and forwards the plain
 * emoji/GIF callbacks untouched. Built-in Relay Mix stickers
 * arrive here as the synthetic pack, through the same custom
 * send path as every other pack.
 *
 * The plus icon is the LEADING slot of the composer's search bar
 * ([EmojiPickerPanel.onAddPackClick]): it opens the install sheet.
 * The reaction picker never renders this host — it renders the shared
 * search bar directly with the close button — so it is unaffected.
 *
 * Custom-sticker taps resolve through [customStickerSendUri] here:
 * plain MMS converts WebP → PNG (downscaling automatically when
 * over the carrier cap), E2E sends the original (shrinking an
 * over-cap sticker to fit one MMS), and only an encrypted
 * sticker that cannot shrink without losing its animation
 * reports [onCustomStickerTooLarge] (the chunked route). A successful tap stages the URI via
 * [onCustomStickerReady] and closes the panel, like the built-in
 * sticker flow.
 */
@Composable
fun StickerPackPickerHost(
    selectedTab: EmojiPickerTab,
    onTabSelected: (EmojiPickerTab) -> Unit,
    onClose: () -> Unit,
    onEmojiSelected: (String) -> Unit,
    onGifSelected: (String) -> Unit,
    onCustomStickerReady: (Uri) -> Unit,
    /**
     * Over-cap refusal, encrypted threads only (plain stickers
     * downscale instead). True when the sticker is over even the
     * chunked-parts cap (too big, period).
     */
    onCustomStickerTooLarge: (Boolean) -> Unit,
    /**
     * An oversize sticker in an encrypted (Relay-to-Relay) thread:
     * send it chunked across MMS instead of refusing. Null in
     * notes/plain threads, where no chunking applies.
     */
    onChunkedSticker: ((StickerPack, StickerPackItem) -> Unit)? = null,
    onCustomStickerFailed: () -> Unit,
    isE2eEncrypted: Boolean,
    /**
     * Encrypted thread + HD sending on: a Klipy GIF keeps its
     * oversize MEDIUM rendition and chunks like an attached GIF.
     * Notes/plain/HD-off leave this false (rendition walk).
     */
    keepOversizeGif: Boolean = false,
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
    val builtinRelayMixInstalled by viewModel.builtinRelayMixInstalled
        .collectAsStateWithLifecycle()
    val packConflicts by viewModel.packConflicts.collectAsStateWithLifecycle()
    var installOpen by remember { mutableStateOf(false) }
    var detailPack by remember { mutableStateOf<StickerPack?>(null) }
    var removePack by remember { mutableStateOf<StickerPack?>(null) }
    var sharePackTarget by remember { mutableStateOf<StickerPack?>(null) }
    var sendResult by remember { mutableStateOf<PackSendResult?>(null) }
    // One tap-to-send resolution at a time: resolving can
    // shrink/compress the sticker (APNG -> animated WebP, GIF
    // downscale) while the panel is still open, and a second
    // tap in that window used to launch a second send.
    var resolvingSticker by remember { mutableStateOf(false) }

    fun sendCustomSticker(pack: StickerPack, item: StickerPackItem) {
        // Inactive packs are inaccessible: open manage to swap.
        if (!pack.active) {
            installOpen = true
            return
        }
        if (resolvingSticker) return
        resolvingSticker = true
        scope.launch {
            val startedNs = System.nanoTime()
            try {
                // A built-in tap can land before the lazy artwork
                // extraction finished (recents row); make sure the
                // file is on disk before resolving the send URI.
                if (pack.id == BUILTIN_RELAY_MIX_PACK_ID) {
                    BuiltinRelayMixArtworkLoader.ensure(context)
                }
                val result = customStickerSendUri(
                    context,
                    pack.id,
                    item,
                    isE2eEncrypted,
                    enforceMmsCap,
                )
                // Phase timing for the send timeline (Kristin
                // 2026-12-26): this is the compression/shrink
                // phase, before any bubble exists. No pack or
                // file names — duration and outcome only.
                ThreadOpenDiagnostics(context).append(
                    "media-send sticker-prep ms=" +
                        (System.nanoTime() - startedNs) / 1_000_000L +
                        " result=" + when (result) {
                            is CustomStickerSendResult.Ready -> "ready"
                            CustomStickerSendResult.TooLarge -> "too-large"
                            CustomStickerSendResult.Failed -> "failed"
                        } +
                        " encrypted=$isE2eEncrypted cap=$enforceMmsCap",
                )
                when (result) {
                    is CustomStickerSendResult.Ready -> {
                        detailPack = null
                        // The pack view can be opened from the manage
                        // screen (e.g. the too-many-packs overlay's
                        // Remove packs): close that too, or it stays
                        // covering the thread after the tap-to-send
                        // and the send looks like it did nothing.
                        installOpen = false
                        viewModel.resetInstallState()
                        onCustomStickerReady(result.uri)
                        onClose()
                    }
                    CustomStickerSendResult.TooLarge -> {
                        val chunkable = isE2eEncrypted && onChunkedSticker != null &&
                            com.relay.sms.data.stickers.StickerPackFiles
                                .stickerFile(context, pack.id, item.file).length() <=
                            com.relay.sms.data.stickers.SINGLE_STICKER_SEND_MAX_CHUNKS *
                            com.relay.sms.data.stickers.STICKER_PACK_CHUNK_BYTES
                        if (chunkable) {
                            detailPack = null
                            installOpen = false
                            viewModel.resetInstallState()
                            onChunkedSticker.invoke(pack, item)
                            onClose()
                        } else {
                            onCustomStickerTooLarge(isE2eEncrypted && onChunkedSticker != null)
                        }
                    }
                    CustomStickerSendResult.Failed -> onCustomStickerFailed()
                }
            } finally {
                resolvingSticker = false
            }
        }
    }

    Box(modifier = modifier) {
        EmojiPickerPanel(
            selectedTab = selectedTab,
            onTabSelected = onTabSelected,
            onClose = onClose,
            onEmojiSelected = onEmojiSelected,
            onGifSelected = onGifSelected,
            packs = packs,
            onCustomStickerSelected = ::sendCustomSticker,
            onViewPack = { if (it.active) detailPack = it else installOpen = true },
            // Share goes to the same Relay-contact picker as Send:
            // the OS chooser never listed Relay itself.
            onSharePack = { sharePackTarget = it },
            onRemovePack = { removePack = it },
            onRenamePack = { pack, title -> viewModel.renamePack(pack.id, title) },
            onInactivePack = { installOpen = true },
            // Free over three installed packs: overlay, no swaps
            // (Kristin 2026-12-13). The built-in Relay Mix counts
            // while visible, so removing it frees a slot (Kristin
            // 2026-12-14). Remove packs opens management; Upgrade
            // opens Relay Pro.
            stickerPackLimit = if (
                StickerPackAccessPolicy.exceedsFreePackLimit(
                    stickerPackCountForLimit(
                        packs.size,
                        builtinRelayMixVisible(
                            builtinRelayMixInstalled,
                            packs.map { it.title },
                        ),
                    ),
                    rememberIsPro(),
                )
            ) {
                StickerPackLimitActions(
                    onRemovePacks = { installOpen = true },
                    onUpgradeToPro = {
                        onClose()
                        ProLicenseNavigator.open()
                    },
                )
            } else {
                null
            },
            onAddPackClick = { installOpen = true },
            reservedTopPx = reservedTopPx,
            reservedHeaderPx = reservedHeaderPx,
            reservedBottomPx = reservedBottomPx,
            keepOversizeGif = keepOversizeGif,
        )
        if (resolvingSticker) {
            // Compression/shrink happens here, before any
            // bubble exists: name it Processing (the same
            // pill the media tiles use), never Sending.
            ProcessingPill(
                label = stringResource(R.string.thread_status_processing),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 56.dp),
            )
        }
    }

    // The one-time conflict prompt: the first unresolved
    // conflict the user has not been shown yet, in sticker
    // context (the picker), never repeated on reconnect or
    // restart. While the manage screen is open its own
    // persistent entry point covers it, so no prompt stacks
    // on top. Dismissing decides later from there.
    val promptConflict = packConflicts.firstOrNull {
        !it.prompted && it.resolution == null
    }
    // Captured once shown: marking it prompted updates the
    // flow, which must not pull the dialog away mid-choice.
    // One prompt per picker open, however many conflicts
    // wait — the rest keep their manage-screen entry.
    var promptShown by remember { mutableStateOf<StickerPackConflictUi?>(null) }
    var promptDone by remember { mutableStateOf(false) }
    LaunchedEffect(promptConflict?.pack?.id, installOpen) {
        val conflict = promptConflict
        val canPrompt = !installOpen && !promptDone && promptShown == null
        if (conflict != null && canPrompt) {
            promptShown = conflict
            viewModel.markConflictPrompted(conflict.pack.id)
        }
    }
    promptShown?.let { conflict ->
        StickerPackConflictDialog(
            conflict = conflict,
            onResolve = { resolution ->
                viewModel.resolveConflict(conflict.pack.id, resolution)
                promptShown = null
                promptDone = true
            },
            onDismiss = {
                promptShown = null
                promptDone = true
            },
        )
    }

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
                            PackSendResult.CarrierPaused ->
                                R.string.sticker_pack_send_carrier_paused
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
