/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.data.stickers.SUGGESTED_STICKER_SOURCES
import com.relay.sms.data.stickers.StickerPackImporter
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.ui.components.PackMenu
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.RenamePackDialog
import com.relay.sms.ui.components.STICKER_EMOJIS
import com.relay.sms.ui.screens.license.ProLicenseNavigator
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** One image picked for an assembled pack, with its emoji slot. */
private data class PickedStickerImage(
    val name: String,
    val bytes: ByteArray,
    val emoji: String,
)

/**
 * Kristin 2026-12-03 — the sticker packs screen (mockup
 * `Thread_-_Stickers_pop_up.jpg`), opened by the drawer bottom
 * bar's plus. Full screen like the pack view: back arrow, a
 * "Sticker pack URL…" pill with the help (?) inside it and the
 * blue circular + beside it, Add pack / Add images cards, then
 * the installed packs — each row drag-reorderable by its drag
 * bar (manual order overrides alphabetical everywhere), with
 * the same 3-dot menu as the drawer (View / Send / Rename /
 * Remove). The ? opens the explainer with tappable pack-source
 * links. Install paths are the existing ones (link / zip /
 * images, SELF_IMPORT gate); the background extends behind the
 * status bar and cards/rows use the Settings/Details group
 * radius (24dp) and grey.
 */
@Composable
internal fun StickerPackManageScreen(
    viewModel: StickerPackViewModel,
    packs: List<StickerPack>,
    onDismiss: () -> Unit,
    onViewPack: (StickerPack) -> Unit,
    onSendPack: (StickerPack) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
    /** A pack link opened into Relay: prefilled and imported on open. */
    initialLink: String? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val installState by viewModel.installState.collectAsStateWithLifecycle()
    val packConflicts by viewModel.packConflicts.collectAsStateWithLifecycle()
    var linkText by remember(initialLink) { mutableStateOf(initialLink.orEmpty()) }
    var helpOpen by remember { mutableStateOf(false) }
    var pickedImages by remember { mutableStateOf<List<PickedStickerImage>>(emptyList()) }
    var packTitle by remember { mutableStateOf("") }
    var emojiTarget by remember { mutableStateOf<Int?>(null) }
    var selectedCard by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<Int?>(null) }
    var removeTarget by remember { mutableStateOf<Int?>(null) }
    val working = installState == InstallUiState.Working

    // Deep-linked pack: start the import once, like tapping + on a
    // pasted link. Keyed on the link so recomposition never re-runs it.
    LaunchedEffect(initialLink) {
        if (!initialLink.isNullOrBlank()) viewModel.installFromLink(initialLink)
    }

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
            pickedImages = uris.mapIndexedNotNull { index, uri ->
                val bytes = readUriBytes(context, uri) ?: return@mapIndexedNotNull null
                PickedStickerImage(
                    name = displayNameOf(context, uri) ?: "image-$index",
                    bytes = bytes,
                    emoji = StickerPackImporter.DEFAULT_EMOJI,
                )
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        PackDialogWindowBars()
        Surface(
            modifier = Modifier.fillMaxSize(),
            // Shared surface token, matching Settings/Details
            // (Kristin 2026-12-12): items sit on the same
            // ground in light and dark, phone and tablet.
            color = MaterialTheme.colorScheme.surface,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 720.dp)
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 24.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_back),
                                contentDescription = stringResource(R.string.action_back),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                    UrlAndCards(
                        linkText = linkText,
                        onLinkChange = { linkText = it },
                        working = working,
                        selectedCard = selectedCard,
                        onSelectCard = { selectedCard = it },
                        onHelp = { helpOpen = true },
                        onSubmitUrl = {
                            if (linkText.isNotBlank() && !working) {
                                viewModel.installFromLink(linkText)
                            }
                        },
                        onAddPack = {
                            zipLauncher.launch(
                                arrayOf("application/zip", "application/x-zip-compressed"),
                            )
                        },
                        onAddImages = {
                            imagesLauncher.launch(
                                PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly,
                                ),
                            )
                        },
                    )

                    if (pickedImages.isNotEmpty()) {
                        PickedImagesSection(
                            pickedImages = pickedImages,
                            packTitle = packTitle,
                            onPackTitleChange = { packTitle = it },
                            working = working,
                            onRemove = { removeTarget = it },
                            onRename = { renameTarget = it },
                            onEmoji = { emojiTarget = it },
                            onAdd = {
                                viewModel.installImages(
                                    images = pickedImages.associate { it.name to it.bytes },
                                    title = packTitle,
                                    author = null,
                                    emojis = pickedImages.associate { it.name to it.emoji },
                                )
                            },
                        )
                    }

                    InstallStateSection(
                        installState = installState,
                        onViewPack = onViewPack,
                        onDismiss = onDismiss,
                    )

                    ConflictPackSection(packConflicts, viewModel::resolveConflict)

                    InstalledPacksSection(
                        packs = packs,
                        viewModel = viewModel,
                        onViewPack = onViewPack,
                        onSendPack = onSendPack,
                        onRemovePack = onRemovePack,
                    )
                }
            }
        }
    }

    renameTarget?.let { index ->
        val image = pickedImages.getOrNull(index)
        if (image == null) {
            renameTarget = null
        } else {
            val dot = image.name.lastIndexOf('.')
            val base = if (dot > 0) image.name.substring(0, dot) else image.name
            val ext = if (dot > 0) image.name.substring(dot) else ""
            var draft by remember(index, image.name) { mutableStateOf(base) }
            RelayDialog(
                onDismissRequest = { renameTarget = null },
                title = stringResource(R.string.sticker_pack_rename_sticker),
                content = {
                    RelayTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = true,
                        placeholder = stringResource(R.string.sticker_pack_rename_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    RelayPillButton(
                        text = stringResource(R.string.action_save),
                        enabled = draft.isNotBlank(),
                        onClick = {
                            pickedImages = pickedImages.toMutableList().also { list ->
                                list[index] = list[index].copy(name = draft.trim() + ext)
                            }
                            renameTarget = null
                        },
                    )
                },
                dismissButton = {
                    RelayTextButton(
                        text = stringResource(R.string.action_cancel),
                        onClick = { renameTarget = null },
                    )
                },
            )
        }
    }

    removeTarget?.let { index ->
        RelayDialog(
            onDismissRequest = { removeTarget = null },
            title = stringResource(R.string.sticker_pack_remove_sticker_title),
            content = {
                Text(
                    text = pickedImages.getOrNull(index)?.name.orEmpty(),
                    style = MaterialTheme.typography.bodyLarge,
                )
            },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.sticker_pack_remove_short),
                    onClick = {
                        pickedImages = pickedImages.filterIndexed { i, _ -> i != index }
                        removeTarget = null
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { removeTarget = null },
                )
            },
        )
    }

    if (helpOpen) {
        RelayDialog(
            onDismissRequest = { helpOpen = false },
            title = stringResource(R.string.sticker_pack_help_title),
            content = {
                Text(
                    text = stringResource(R.string.sticker_pack_help_body),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Spacer(modifier = Modifier.height(8.dp))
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
                Text(
                    text = stringResource(R.string.sticker_pack_install_telegram_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_close),
                    onClick = { helpOpen = false },
                )
            },
        )
    }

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

/** The URL pill + blue plus, and the Add pack / Add images cards. */
@Composable
private fun UrlAndCards(
    linkText: String,
    onLinkChange: (String) -> Unit,
    working: Boolean,
    selectedCard: String?,
    onSelectCard: (String) -> Unit,
    onHelp: () -> Unit,
    onSubmitUrl: () -> Unit,
    onAddPack: () -> Unit,
    onAddImages: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        UrlPill(
            value = linkText,
            onValueChange = onLinkChange,
            onHelp = onHelp,
            onSubmit = onSubmitUrl,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(BRAND_BLUE)
                .clickable(enabled = linkText.isNotBlank() && !working, onClick = onSubmitUrl),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_add),
                contentDescription = stringResource(R.string.sticker_pack_add),
                tint = Color.White,
                modifier = Modifier.size(24.dp),
            )
        }
    }
    Spacer(modifier = Modifier.height(14.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AddCard(
            iconRes = R.drawable.ic_zip,
            label = stringResource(R.string.sticker_pack_offer_install),
            enabled = !working,
            selected = selectedCard == "zip",
            onClick = {
                onSelectCard("zip")
                onAddPack()
            },
            modifier = Modifier.weight(1f),
        )
        AddCard(
            iconRes = R.drawable.ic_images_outline,
            label = stringResource(R.string.sticker_pack_add_images_card),
            enabled = !working,
            selected = selectedCard == "images",
            onClick = {
                onSelectCard("images")
                onAddImages()
            },
            modifier = Modifier.weight(1f),
        )
    }
}

/** Install progress / result / error lines under the cards. */
@Composable
private fun InstallStateSection(
    installState: InstallUiState,
    onViewPack: (StickerPack) -> Unit,
    onDismiss: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    when (val state = installState) {
        InstallUiState.Idle -> Unit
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
        InstallUiState.GateRefused -> Column(modifier = Modifier.padding(top = 16.dp)) {
            ProPill()
            Text(
                text = stringResource(R.string.sticker_pack_gate_refused),
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = stringResource(R.string.pro_explain_body),
                modifier = Modifier.padding(top = 4.dp),
            )
            TextButton(onClick = ProLicenseNavigator.open) {
                Text(
                    stringResource(
                        if (!com.relay.sms.ui.screens.license
                                .rememberEntitlement().trialUsed
                        ) {
                            R.string.pro_try_free
                        } else {
                            R.string.pro_upgrade_now
                        },
                    ),
                )
            }
        }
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
            TextButton(
                onClick = {
                    uriHandler.openUri(
                        "https://z.tools/t/telegram-stickers-downloader",
                    )
                },
            ) {
                Text("z.tools")
            }
        }
    }
}

/** The picked-images editor: name pill, sticker rows, Add pack. */
@Composable
private fun PickedImagesSection(
    pickedImages: List<PickedStickerImage>,
    packTitle: String,
    onPackTitleChange: (String) -> Unit,
    working: Boolean,
    onRemove: (Int) -> Unit,
    onRename: (Int) -> Unit,
    onEmoji: (Int) -> Unit,
    onAdd: () -> Unit,
) {
    Spacer(modifier = Modifier.height(14.dp))
    NamePill(
        value = packTitle,
        onValueChange = onPackTitleChange,
    )
    Spacer(modifier = Modifier.height(16.dp))
    Text(
        text = stringResource(R.string.sticker_pack_tap_change),
        style = RelayText.SectionHeader,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(modifier = Modifier.height(10.dp))
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        pickedImages.forEachIndexed { index, image ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(76.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(groupColor())
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { onRemove(index) },
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_trash_outline),
                        contentDescription = stringResource(
                            R.string.sticker_pack_remove_sticker_title,
                        ),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(24.dp),
                    )
                }
                StickerImage(
                    model = image.bytes,
                    contentDescription = image.name,
                    modifier = Modifier.size(52.dp),
                )
                Spacer(modifier = Modifier.width(14.dp))
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onRename(index) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = image.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(
                        painter = painterResource(R.drawable.ic_pencil),
                        contentDescription = stringResource(
                            R.string.sticker_pack_rename_sticker,
                        ),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
                TextButton(onClick = { onEmoji(index) }) {
                    Text(
                        text = image.emoji,
                        style = MaterialTheme.typography.headlineSmall,
                    )
                }
            }
        }
    }
    Spacer(modifier = Modifier.height(14.dp))
    val canAdd = packTitle.isNotBlank() && !working
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(BRAND_BLUE.copy(alpha = if (canAdd) 1f else 0.45f))
            .clickable(enabled = canAdd, onClick = onAdd),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.sticker_pack_offer_install),
            style = MaterialTheme.typography.labelLarge,
            color = Color.White.copy(alpha = if (canAdd) 1f else 0.5f),
        )
    }
}

/** The shared Settings/Details group grey token. */
@Composable
private fun groupColor(): Color =
    com.relay.sms.ui.components.relayGroupColor()

/** The URL pill with the help (?) inside its right end. */
@Composable
private fun UrlPill(
    value: String,
    onValueChange: (String) -> Unit,
    onHelp: () -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(groupColor())
            .padding(start = 18.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface),
            cursorBrush = SolidColor(cs.primary),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(
                        text = stringResource(R.string.sticker_pack_url_hint),
                        style = MaterialTheme.typography.bodyLarge,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                inner()
            },
        )
        IconButton(onClick = onHelp, modifier = Modifier.size(40.dp)) {
            Icon(
                painter = painterResource(R.drawable.ic_help_circle_outline),
                contentDescription = stringResource(R.string.sticker_pack_help_title),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/** One Add pack / Add images card: group grey, 24dp radius. */
@Composable
private fun AddCard(
    iconRes: Int,
    label: String,
    enabled: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .height(92.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (selected) BRAND_BLUE else groupColor())
            .clickable(enabled = enabled, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = if (selected) Color.White else cs.onSurfaceVariant,
            modifier = Modifier.size(28.dp),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Color.White.copy(alpha = 0.5f) else cs.onSurfaceVariant,
        )
    }
}

/** The "Name your pack…" pill, same shape as the URL pill. */
@Composable
private fun NamePill(
    value: String,
    onValueChange: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(groupColor())
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface),
            cursorBrush = SolidColor(cs.primary),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(
                        text = stringResource(R.string.sticker_pack_name_your_pack),
                        style = MaterialTheme.typography.bodyLarge,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                inner()
            },
        )
    }
}

/**
 * The conflicted packs' persistent entry point section:
 * it stays until every conflict is resolved, long after
 * the one-time prompt.
 */
@Composable
private fun ConflictPackSection(
    conflicts: List<StickerPackConflictUi>,
    onResolve: (String, StickerPackConflictResolution) -> Unit,
) {
    // The conflicted pack whose choice dialog is open.
    var conflictTarget by remember { mutableStateOf<StickerPackConflictUi?>(null) }
    if (conflicts.isEmpty()) return
    Spacer(modifier = Modifier.height(24.dp))
    Text(
        text = stringResource(R.string.sticker_pack_conflict_heading),
        style = RelayText.SectionHeader,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(modifier = Modifier.height(10.dp))
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        conflicts.forEach { conflict ->
            ConflictPackRow(
                conflict = conflict,
                onChoose = { conflictTarget = conflict },
            )
        }
    }
    conflictTarget?.let { conflict ->
        StickerPackConflictDialog(
            conflict = conflict,
            onResolve = { resolution ->
                onResolve(conflict.pack.id, resolution)
                conflictTarget = null
            },
            onDismiss = { conflictTarget = null },
        )
    }
}

/**
 * One conflicted pack's persistent entry point: it stays
 * here until resolved, long after the one-time prompt.
 * A queued replace reads as its state, with Change
 * reopening the choice (nothing has overwritten yet).
 */
@Composable
private fun ConflictPackRow(
    conflict: StickerPackConflictUi,
    onChoose: () -> Unit,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val replaceQueued = conflict.resolution ==
        StickerPackConflictResolution.REPLACE_PHONE
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT_DP.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(groupColor())
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StickerImage(
            model = File(
                context.filesDir,
                "sticker_packs/${conflict.pack.id}/${conflict.pack.coverFile}",
            ),
            contentDescription = conflict.pack.title,
            modifier = Modifier.size(52.dp),
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = conflict.pack.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(
                    if (replaceQueued) {
                        R.string.sticker_pack_conflict_replace_queued
                    } else {
                        R.string.sticker_pack_conflict_row_hint
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        }
        RelayTextButton(
            text = stringResource(
                if (replaceQueued) {
                    R.string.sticker_pack_conflict_change
                } else {
                    R.string.sticker_pack_conflict_choose
                },
            ),
            onClick = onChoose,
        )
    }
}

/**
 * The installed-pack rows with drag-bar reorder. The local list
 * reorders live under the finger; the final order persists on
 * drag end and the drawer/bottom bar follow it.
 */
@Composable
private fun InstalledPackRows(
    packs: List<StickerPack>,
    onReorder: (List<String>) -> Unit,
    onViewPack: (StickerPack) -> Unit,
    onSendPack: (StickerPack) -> Unit,
    onRenamePack: (StickerPack, String) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
    onSetPackActive: (StickerPack, Boolean) -> Unit,
) {
    var ordered by remember { mutableStateOf(packs) }
    var draggingId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(packs) {
        if (draggingId == null) ordered = packs
    }
    Column(verticalArrangement = Arrangement.spacedBy(ROW_GAP_DP.dp)) {
        ordered.forEach { pack ->
            InstalledPackRow(
                pack = pack,
                dragging = draggingId == pack.id,
                onDragStart = { draggingId = pack.id },
                onDragBy = { steps ->
                    val from = ordered.indexOfFirst { it.id == pack.id }
                    val to = (from + steps).coerceIn(0, ordered.lastIndex)
                    if (from >= 0 && to != from) {
                        ordered = ordered.toMutableList().apply {
                            add(to, removeAt(from))
                        }
                    }
                },
                onDragEnd = {
                    draggingId = null
                    onReorder(ordered.map { it.id })
                },
                onViewPack = onViewPack,
                onSendPack = onSendPack,
                onRenamePack = onRenamePack,
                onRemovePack = onRemovePack,
                onSetPackActive = onSetPackActive,
            )
        }
    }
}

@Composable
private fun InstalledPackRow(
    pack: StickerPack,
    dragging: Boolean,
    onDragStart: () -> Unit,
    onDragBy: (Int) -> Unit,
    onDragEnd: () -> Unit,
    onViewPack: (StickerPack) -> Unit,
    onSendPack: (StickerPack) -> Unit,
    onRenamePack: (StickerPack, String) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
    onSetPackActive: (StickerPack, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val rowStepPx = with(density) { (ROW_HEIGHT_DP + ROW_GAP_DP).dp.toPx() }
    var dragOffset by remember(pack.id) { mutableFloatStateOf(0f) }
    var menuOpen by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT_DP.dp)
            .zIndex(if (dragging) 1f else 0f)
            .graphicsLayer { translationY = if (dragging) dragOffset else 0f }
            .clip(RoundedCornerShape(24.dp))
            .background(groupColor())
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .pointerInput(pack.id) {
                    detectDragGestures(
                        onDragStart = {
                            dragOffset = 0f
                            onDragStart()
                        },
                        onDragEnd = {
                            dragOffset = 0f
                            onDragEnd()
                        },
                        onDragCancel = {
                            dragOffset = 0f
                            onDragEnd()
                        },
                    ) { change, dragAmount ->
                        change.consume()
                        dragOffset += dragAmount.y
                        val steps = (dragOffset / rowStepPx).roundToInt()
                        if (steps != 0) {
                            onDragBy(steps)
                            dragOffset -= steps * rowStepPx
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_drag_bar),
                contentDescription = null,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        // No rounded clip over the cover artwork: the whole
        // sticker canvas shows.
        StickerImage(
            model = File(context.filesDir, "sticker_packs/${pack.id}/${pack.coverFile}"),
            contentDescription = pack.title,
            modifier = Modifier.size(52.dp).alpha(if (pack.active) 1f else 0.5f),
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .alpha(if (pack.active) 1f else 0.5f),
        ) {
            Text(
                text = pack.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.sticker_pack_count, pack.stickerCount),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        }
        if (!pack.active) {
            ProPill()
            Spacer(modifier = Modifier.width(8.dp))
        }
        Switch(
            checked = pack.active,
            onCheckedChange = { onSetPackActive(pack, it) },
        )
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(40.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_more_vert_tall),
                    contentDescription = stringResource(R.string.sticker_pack_add_description),
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            }
            PackMenu(
                expanded = menuOpen,
                onDismiss = { menuOpen = false },
                onView = {
                    menuOpen = false
                    onViewPack(pack)
                },
                onShare = {
                    menuOpen = false
                    onSendPack(pack)
                },
                onRename = {
                    menuOpen = false
                    renameOpen = true
                },
                onRemove = {
                    menuOpen = false
                    onRemovePack(pack)
                },
            )
        }
    }
    if (renameOpen) {
        RenamePackDialog(
            pack = pack,
            onDismiss = { renameOpen = false },
            onRename = { title ->
                onRenamePack(pack, title)
                renameOpen = false
            },
        )
    }
}

private val BRAND_BLUE = Color(0xFF1E4FD8)
private const val ROW_HEIGHT_DP = 76
private const val ROW_GAP_DP = 10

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

/** Installed packs header + rows (active toggles included). */
@Composable
private fun InstalledPacksSection(
    packs: List<StickerPack>,
    viewModel: StickerPackViewModel,
    onViewPack: (StickerPack) -> Unit,
    onSendPack: (StickerPack) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
) {
    Spacer(modifier = Modifier.height(24.dp))
    Text(
        text = stringResource(R.string.sticker_pack_installed_title),
        style = RelayText.SectionHeader,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(modifier = Modifier.height(10.dp))
    InstalledPackRows(
        packs = packs,
        onReorder = { viewModel.reorderPacks(it) },
        onViewPack = onViewPack,
        onSendPack = onSendPack,
        onRenamePack = { pack, title -> viewModel.renamePack(pack.id, title) },
        onRemovePack = onRemovePack,
        onSetPackActive = { pack, active -> viewModel.setPackActive(pack.id, active) },
    )
}
