/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.data.stickers.SUGGESTED_STICKER_SOURCES
import com.relay.sms.data.stickers.StickerPackImporter
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.ui.components.EmojiPickerPanel
import com.relay.sms.ui.components.EmojiPickerTab
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelaySheet
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.STICKER_EMOJIS
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Round A — the composer picker with custom packs wired in.
 *
 * Both the thread and the note thread render this instead of
 * [EmojiPickerPanel] directly: it owns the pack state (the installed
 * packs flow, the install sheet, the pack detail dialog, the remove
 * confirmation, the share export) and forwards the plain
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
    onCustomStickerTooLarge: () -> Unit,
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
    var sendResult by remember { mutableStateOf<PackSendResult?>(null) }

    fun sendCustomSticker(pack: StickerPack, item: StickerPackItem) {
        scope.launch {
            when (val result = customStickerSendUri(context, pack.id, item, isE2eEncrypted, enforceMmsCap)) {
                is CustomStickerSendResult.Ready -> {
                    detailPack = null
                    onCustomStickerReady(result.uri)
                    onClose()
                }
                CustomStickerSendResult.TooLarge -> onCustomStickerTooLarge()
                CustomStickerSendResult.Failed -> onCustomStickerFailed()
            }
        }
    }

    fun sharePack(pack: StickerPack) {
        scope.launch {
            val uri = viewModel.exportPackUri(pack) ?: return@launch
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, pack.title))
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
        onSharePack = ::sharePack,
        onRemovePack = { removePack = it },
        onRenamePack = { pack, title -> viewModel.renamePack(pack.id, title) },
        onAddPackClick = { installOpen = true },
        reservedTopPx = reservedTopPx,
        reservedHeaderPx = reservedHeaderPx,
        reservedBottomPx = reservedBottomPx,
    )

    if (installOpen) {
        StickerPackInstallSheet(
            viewModel = viewModel,
            onDismiss = {
                installOpen = false
                viewModel.resetInstallState()
            },
            onViewPack = { pack ->
                installOpen = false
                viewModel.resetInstallState()
                detailPack = pack
            },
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

/** One image picked for an assembled pack, with its emoji slot. */
private data class PickedStickerImage(
    val name: String,
    val bytes: ByteArray,
    val emoji: String,
)

/**
 * The install flow (plus icon): paste a signal.art link, pick a
 * `.zip`, or pick images to assemble a pack — plus the suggested
 * sources and the Telegram conversion guidance. The gate applies
 * here (SELF_IMPORT); installing a received pack uses
 * [StickerPackViewModel.installReceivedPack] instead and is ungated.
 */
@Composable
private fun StickerPackInstallSheet(
    viewModel: StickerPackViewModel,
    onDismiss: () -> Unit,
    onViewPack: (StickerPack) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val installState by viewModel.installState.collectAsStateWithLifecycle()
    var linkText by remember { mutableStateOf("") }
    var pickedImages by remember { mutableStateOf<List<PickedStickerImage>>(emptyList()) }
    var packTitle by remember { mutableStateOf("") }
    var emojiTarget by remember { mutableStateOf<Int?>(null) }

    val zipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = readUriBytes(context, uri) ?: return@launch
            viewModel.installZip(bytes, displayNameOf(context, uri) ?: "pack.zip")
        }
    }
    val imagesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 200),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val picked = uris.mapIndexedNotNull { index, uri ->
                val bytes = readUriBytes(context, uri) ?: return@mapIndexedNotNull null
                PickedStickerImage(
                    name = displayNameOf(context, uri) ?: "image-$index",
                    bytes = bytes,
                    emoji = StickerPackImporter.DEFAULT_EMOJI,
                )
            }
            pickedImages = picked
        }
    }

    RelaySheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(top = 22.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                text = stringResource(R.string.sticker_pack_install_title),
                style = RelayText.ThreadTitle,
            )
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedTextField(
                value = linkText,
                onValueChange = { linkText = it },
                label = { Text(stringResource(R.string.sticker_pack_install_link_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = { viewModel.installFromLink(linkText) },
                enabled = linkText.isNotBlank() && installState != InstallUiState.Working,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.sticker_pack_install_link_button))
            }
            Spacer(modifier = Modifier.height(16.dp))
            Button(
                onClick = {
                    zipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed"))
                },
                enabled = installState != InstallUiState.Working,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.sticker_pack_install_pick_zip))
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = {
                    imagesLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                },
                enabled = installState != InstallUiState.Working,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.sticker_pack_install_pick_images))
            }

            if (pickedImages.isNotEmpty()) {
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedTextField(
                    value = packTitle,
                    onValueChange = { packTitle = it },
                    label = { Text(stringResource(R.string.sticker_pack_images_name_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.sticker_pack_images_emoji_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
                pickedImages.forEachIndexed { index, image ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StickerImage(
                            model = image.bytes,
                            contentDescription = image.name,
                            modifier = Modifier.size(48.dp),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = image.name,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { emojiTarget = index }) {
                            Text(text = image.emoji, style = MaterialTheme.typography.headlineSmall)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        viewModel.installImages(
                            images = pickedImages.associate { it.name to it.bytes },
                            title = packTitle,
                            author = null,
                            emojis = pickedImages.associate { it.name to it.emoji },
                        )
                    },
                    enabled = installState != InstallUiState.Working,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.sticker_pack_install_title))
                }
            }

            when (val state = installState) {
                InstallUiState.Idle -> Unit
                // The name dialog overlays the sheet (below).
                is InstallUiState.NeedsName -> Unit
                InstallUiState.Working -> {
                    Row(
                        modifier = Modifier.padding(top = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(stringResource(R.string.sticker_pack_installing))
                    }
                }
                is InstallUiState.Installed -> InstallResultRow(
                    text = stringResource(R.string.sticker_pack_installed),
                    pack = state.pack,
                    onViewPack = onViewPack,
                    onDismiss = onDismiss,
                )
                is InstallUiState.AlreadyInstalled -> InstallResultRow(
                    text = stringResource(R.string.sticker_pack_already_installed),
                    pack = state.pack,
                    onViewPack = onViewPack,
                    onDismiss = onDismiss,
                )
                is InstallUiState.Rejected -> Text(
                    text = rejectionMessage(state.reason),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 16.dp),
                )
                InstallUiState.GateRefused -> Text(
                    text = stringResource(R.string.sticker_pack_gate_refused),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 16.dp),
                )
                is InstallUiState.TelegramLink -> {
                    Text(
                        text = stringResource(R.string.sticker_pack_install_telegram_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                    Text(
                        text = stringResource(R.string.sticker_pack_install_telegram_body),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    TextButton(onClick = { uriHandler.openUri("https://z.tools/t/telegram-stickers-downloader") }) {
                        Text("z.tools")
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.sticker_pack_install_sources_title),
                style = RelayText.SectionHeader,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SUGGESTED_STICKER_SOURCES.forEach { url ->
                Text(
                    text = url,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { uriHandler.openUri(url) }
                        .padding(vertical = 6.dp),
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                RelayTextButton(
                    text = stringResource(R.string.action_close),
                    onClick = onDismiss,
                )
            }
        }
    }

    // A nameless pack (bare-image zip, blank manifest title):
    // name it before the import completes. Cancel aborts the
    // import — nothing was installed.
    (installState as? InstallUiState.NeedsName)?.let { needsName ->
        NamePackDialog(
            suggestedName = needsName.suggestedName,
            onConfirm = { viewModel.confirmPackName(it) },
            onCancel = { viewModel.cancelPackName() },
        )
    }

    emojiTarget?.let { index ->
        RelayDialog(
            onDismissRequest = { emojiTarget = null },
            title = stringResource(R.string.sticker_pack_images_emoji_hint),
            content = {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 48.dp),
                    modifier = Modifier.heightIn(max = 280.dp),
                ) {
                    items(STICKER_EMOJIS, key = { it }) { emoji ->
                        Text(
                            text = emoji,
                            style = MaterialTheme.typography.headlineMedium,
                            modifier = Modifier
                                .padding(4.dp)
                                .clickable {
                                    pickedImages = pickedImages.toMutableList().also { list ->
                                        list[index] = list[index].copy(emoji = emoji)
                                    }
                                    emojiTarget = null
                                },
                        )
                    }
                }
            },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_close),
                    onClick = { emojiTarget = null },
                )
            },
        )
    }
}

/**
 * The name field for a nameless pack, prefilled with the derived
 * title (e.g. the zip file name) and editable. Confirming
 * completes the import under the chosen name; cancelling (button,
 * backdrop, back) aborts it with nothing installed.
 */
@Composable
private fun NamePackDialog(
    suggestedName: String,
    onConfirm: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var draft by remember(suggestedName) { mutableStateOf(suggestedName) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    RelayDialog(
        onDismissRequest = onCancel,
        title = stringResource(R.string.sticker_pack_images_title),
        content = {
            Text(
                text = stringResource(R.string.sticker_pack_name_body),
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(modifier = Modifier.height(16.dp))
            RelayTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = stringResource(R.string.sticker_pack_images_name_hint),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    if (draft.isNotBlank()) onConfirm(draft)
                }),
                focusRequester = focusRequester,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.sticker_pack_offer_install),
                onClick = { onConfirm(draft) },
                enabled = draft.isNotBlank(),
                confirm = true,
            )
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onCancel,
            )
        },
    )
}

@Composable
private fun InstallResultRow(
    text: String,
    pack: StickerPack,
    onViewPack: (StickerPack) -> Unit,
    onDismiss: () -> Unit,
) {
    Column(modifier = Modifier.padding(top = 16.dp)) {
        Text(text = text, style = MaterialTheme.typography.titleMedium)
        Text(
            text = pack.title,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(modifier = Modifier.padding(top = 8.dp)) {
            RelayTextButton(
                text = stringResource(R.string.sticker_pack_view),
                onClick = { onViewPack(pack) },
            )
            Spacer(modifier = Modifier.width(8.dp))
            RelayTextButton(
                text = stringResource(R.string.action_close),
                onClick = onDismiss,
            )
        }
    }
}

@Composable
private fun rejectionMessage(reason: StickerPackRepository.InstallRejection): String =
    stringResource(
        when (reason) {
            StickerPackRepository.InstallRejection.EMPTY_PACK ->
                R.string.sticker_pack_error_empty
            StickerPackRepository.InstallRejection.TOO_MANY_STICKERS ->
                R.string.sticker_pack_error_too_many
            StickerPackRepository.InstallRejection.INVALID_MANIFEST ->
                R.string.sticker_pack_error_invalid
            StickerPackRepository.InstallRejection.NO_VALID_STICKER ->
                R.string.sticker_pack_error_no_valid
            StickerPackRepository.InstallRejection.NOT_TRANSPARENT ->
                R.string.sticker_pack_error_not_transparent
            StickerPackRepository.InstallRejection.UNSUPPORTED_FORMAT ->
                R.string.sticker_pack_error_unsupported
            StickerPackRepository.InstallRejection.DOWNLOAD_FAILED ->
                R.string.sticker_pack_error_download
            StickerPackRepository.InstallRejection.DECRYPT_FAILED ->
                R.string.sticker_pack_error_decrypt
            StickerPackRepository.InstallRejection.IO_ERROR ->
                R.string.sticker_pack_error_io
            StickerPackRepository.InstallRejection.UNSUPPORTED_WEBM ->
                R.string.sticker_pack_error_webm_unsupported
        },
    )

private suspend fun readUriBytes(context: Context, uri: Uri): ByteArray? =
    withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
    }

private fun displayNameOf(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
}.getOrNull()
