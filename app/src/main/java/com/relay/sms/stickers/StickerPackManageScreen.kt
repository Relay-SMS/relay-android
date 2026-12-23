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
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.data.stickers.SUGGESTED_STICKER_SOURCES
import com.relay.sms.data.stickers.StickerImportSummary
import com.relay.sms.data.stickers.StickerPackImporter
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.ui.components.DragReorderFlow
import com.relay.sms.ui.components.MarqueeText
import com.relay.sms.ui.components.PackMenu
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.RenamePackDialog
import com.relay.sms.ui.components.STICKER_EMOJIS
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProLicenseNavigator
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** One image picked for an assembled pack, with its emoji slot. */
private data class PickedStickerImage(
    val name: String,
    val bytes: ByteArray,
    val emoji: String,
)

/**
 * Kristin 2026-12-03 — the sticker packs screen (mockup
 * `Thread_-_Stickers_pop_up.jpg`), opened by the drawer bottom
 * bar's plus. Full screen like the pack view: back arrow and
 * "Stickers" title, then Installed | Discover | Add tabs
 * (Kristin 2026-12-14) with 16dp above and 20dp below them, all
 * reachable on Free. Installed is only the installed packs —
 * each row drag-reorderable by its drag bar (manual order
 * overrides alphabetical everywhere), with the same 3-dot menu
 * as the drawer (View / Send / Rename / Remove); the built-in
 * Relay Mix sits among them and opens its pack view on tap, so Free
 * users can free one of their three slots. Discover is Relay's
 * hosted catalog, Free to browse and install (cached, see
 * [RelayStickerCatalog]). Add holds the "Sticker pack URL…"
 * pill with the help (?) inside it and the blue circular +
 * beside it, the Add pack / Add images cards, and the
 * picked-images / install-state / conflict flows that belong
 * to adding; a deep-linked pack lands here. The ? opens the
 * explainer with tappable pack-source links. The link field
 * (Signal / Telegram) and pack management are Free; the Add
 * pack ZIP and Add images cards create a custom pack, so on
 * Free they sit dimmed with a PRO pill and tapping explains
 * instead of opening a picker (Kristin 2026-12-14). The
 * background extends behind the status bar and cards/rows use
 * the Settings/Details group radius (24dp) and grey.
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
    var proExplainOpen by remember { mutableStateOf(false) }
    var builtinDetailOpen by remember { mutableStateOf(false) }
    // A deep-linked pack is an add flow: land on Add.
    var tab by remember(initialLink) {
        mutableStateOf(
            if (initialLink.isNullOrBlank()) ManageTab.Installed else ManageTab.Add,
        )
    }
    val catalogState by viewModel.catalog.collectAsStateWithLifecycle()
    val builtinRelayMixInstalled by viewModel.builtinRelayMixInstalled
        .collectAsStateWithLifecycle()
    val builtinRelayMixPosition by viewModel.builtinRelayMixPosition
        .collectAsStateWithLifecycle()
    val isPro = rememberIsPro()
    val working = installState is InstallUiState.Working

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
    // The Telegram flow's own ZIP picker: an existing Telegram
    // pack installs Free, unlike the Add pack card's ZIP.
    val telegramZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = readUriBytes(context, uri) ?: return@launch
            viewModel.installTelegramPackZip(
                bytes,
                displayNameOf(context, uri) ?: "pack.zip",
            )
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
                    // Kristin 2026-12-14: a "Stickers" title at the
                    // top beside the back arrow, with home-screen
                    // air around the tabs — 16dp below this header
                    // row (the search pill's bottom padding above
                    // the home category tabs) and 20dp below the
                    // tabs before the content.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp, bottom = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_back),
                                contentDescription = stringResource(R.string.action_back),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.sticker_pack_manage_title),
                            style = RelayText.ThreadTitle,
                        )
                    }
                    ManageTabRow(
                        selected = tab,
                        onSelect = { selected ->
                            tab = selected
                            if (selected == ManageTab.Discover) {
                                viewModel.loadCatalog()
                            }
                        },
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    when (tab) {
                        ManageTab.Installed -> InstalledPacksSection(
                            packs = packs,
                            builtinRelayMixInstalled = builtinRelayMixInstalled,
                            builtinRelayMixPosition = builtinRelayMixPosition,
                            viewModel = viewModel,
                            onViewPack = onViewPack,
                            onViewBuiltin = { builtinDetailOpen = true },
                            onSendPack = onSendPack,
                            onRemovePack = onRemovePack,
                        )
                        ManageTab.Discover -> {
                            InstallStateSection(
                                // The 20dp spacer below the tabs is
                                // already the section gap; the result
                                // card must not add its own top gap
                                // (36dp total read as a void, Kristin
                                // 2026-12-17), and it needs 16dp
                                // below before Featured.
                                topSpacingDp = 0,
                                bottomSpacingDp = 16,
                                installState = installState,
                                onViewPack = onViewPack,
                                onViewBuiltin = { builtinDetailOpen = true },
                                onDismiss = onDismiss,
                                onChooseTelegramZip = {
                                    telegramZipLauncher.launch(
                                        arrayOf(
                                            "application/zip",
                                            "application/x-zip-compressed",
                                        ),
                                    )
                                },
                            )
                            DiscoverSection(
                                catalogState = catalogState,
                                installedTitles = packs.map { it.title.lowercase() }
                                    .toSet(),
                                builtinRelayMixInstalled = builtinRelayMixInstalled,
                                onInstall = { viewModel.installCatalogPack(it) },
                                onRetry = { viewModel.loadCatalog(force = true) },
                            )
                        }
                        ManageTab.Add -> {
                            UrlAndCards(
                                linkText = linkText,
                                onLinkChange = { linkText = it },
                                working = working,
                                isPro = isPro,
                                onProGate = { proExplainOpen = true },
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
                                            images = pickedImages.mapIndexed { i, image ->
                                                "$i-${image.name}" to image.bytes
                                            }.toMap(),
                                            title = packTitle,
                                            author = null,
                                            emojis = pickedImages.mapIndexed { i, image ->
                                                "$i-${image.name}" to image.emoji
                                            }.toMap(),
                                        )
                                    },
                                )
                            }

                            InstallStateSection(
                                installState = installState,
                                onViewPack = onViewPack,
                                onViewBuiltin = { builtinDetailOpen = true },
                                onDismiss = onDismiss,
                                onChooseTelegramZip = {
                                    telegramZipLauncher.launch(
                                        arrayOf(
                                            "application/zip",
                                            "application/x-zip-compressed",
                                        ),
                                    )
                                },
                            )

                            ConflictPackSection(packConflicts, viewModel::resolveConflict)
                        }
                    }
                }
            }
        }
    }

    if (proExplainOpen) {
        ProExplainDialog(
            feature = ProFeature.STICKER_COLLECTIONS,
            onDismiss = { proExplainOpen = false },
        )
    }

    if (builtinDetailOpen) {
        BuiltinRelayMixDetailScreen(
            viewModel = viewModel,
            onDismiss = { builtinDetailOpen = false },
            onRemoveBuiltin = {
                viewModel.removeBuiltinRelayMix()
                builtinDetailOpen = false
            },
        )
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
        StickerPackHelpDialog(
            onDismiss = { helpOpen = false },
            onChooseTelegramZip = {
                helpOpen = false
                telegramZipLauncher.launch(
                    arrayOf("application/zip", "application/x-zip-compressed"),
                )
            },
        )
    }

    (installState as? InstallUiState.NeedsName)?.let { needsName ->
        NamePackDialog(
            suggestedName = needsName.suggestedName,
            summary = needsName.summary,
            onConfirm = { viewModel.confirmPackName(it) },
            onCancel = { viewModel.cancelPackName() },
        )
    }

    emojiTarget?.let { index ->
        StickerEmojiDialog(
            onPick = { emoji ->
                pickedImages = pickedImages.toMutableList().also { list ->
                    list[index] = list[index].copy(emoji = emoji)
                }
                emojiTarget = null
            },
            onDismiss = { emojiTarget = null },
        )
    }
}

/** The ? explainer: how adding packs works, with tappable pack sources. */
@Composable
private fun StickerPackHelpDialog(
    onDismiss: () -> Unit,
    onChooseTelegramZip: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.sticker_pack_help_title),
        content = {
            Text(
                text = stringResource(R.string.sticker_pack_help_body),
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(modifier = Modifier.height(8.dp))
            SUGGESTED_STICKER_SOURCES.forEach { url ->
                // Smart-button style pill: surface fill with
                // readable on-surface text, not a blue link.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { uriHandler.openUri(url) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = url.removePrefix("https://").removePrefix("www.").removeSuffix("/"),
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            // Neutral how-to, NOT the install-failure body: this
            // dialog opens with no download attempted, so reusing
            // sticker_pack_install_telegram_body here read as an
            // error ("Relay couldn't download this pack...").
            Text(
                text = stringResource(R.string.sticker_pack_help_telegram_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            RelayPillButton(
                text = stringResource(R.string.sticker_pack_choose_telegram_zip),
                onClick = onChooseTelegramZip,
            )
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.action_close),
                onClick = onDismiss,
            )
        },
    )
}

/** The emoji slot picker for one picked image. */
@Composable
private fun StickerEmojiDialog(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    RelayDialog(
        onDismissRequest = onDismiss,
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
                            .clickable { onPick(emoji) },
                    )
                }
            }
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.action_close),
                onClick = onDismiss,
            )
        },
    )
}

/**
 * The URL pill + blue plus, and the Add pack / Add images
 * cards. The link field is Free (Signal / Telegram); both
 * cards create a custom pack, so on Free they are dimmed
 * with a PRO pill and tapping explains ([onProGate])
 * instead of opening a picker.
 */
@Composable
private fun UrlAndCards(
    linkText: String,
    onLinkChange: (String) -> Unit,
    working: Boolean,
    isPro: Boolean,
    onProGate: () -> Unit,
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
            selected = isPro && selectedCard == "zip",
            proGated = !isPro,
            onClick = {
                if (isPro) {
                    onSelectCard("zip")
                    onAddPack()
                } else {
                    onProGate()
                }
            },
            modifier = Modifier.weight(1f),
        )
        AddCard(
            iconRes = R.drawable.ic_images_outline,
            label = stringResource(R.string.sticker_pack_add_images_card),
            enabled = !working,
            selected = isPro && selectedCard == "images",
            proGated = !isPro,
            onClick = {
                if (isPro) {
                    onSelectCard("images")
                    onAddImages()
                } else {
                    onProGate()
                }
            },
            modifier = Modifier.weight(1f),
        )
    }
}

/** Install progress / result / error lines under the cards. */
@Composable
private fun InstallStateSection(
    installState: InstallUiState,
    topSpacingDp: Int = 16,
    bottomSpacingDp: Int = 16,
    onViewPack: (StickerPack) -> Unit,
    onViewBuiltin: () -> Unit,
    onDismiss: () -> Unit,
    onChooseTelegramZip: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    when (val state = installState) {
        InstallUiState.Idle -> Unit
        is InstallUiState.NeedsName -> Unit
        is InstallUiState.Working -> {
            Row(
                modifier = Modifier.padding(top = topSpacingDp.dp, bottom = bottomSpacingDp.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(modifier = Modifier.width(12.dp))
                val downloaded = state.downloaded
                val total = state.total
                Text(
                    if (downloaded != null && total != null && total > 0) {
                        stringResource(
                            R.string.sticker_pack_downloading_progress,
                            downloaded,
                            total,
                        )
                    } else {
                        stringResource(R.string.sticker_pack_installing)
                    },
                )
            }
        }
        is InstallUiState.Installed -> InstallResultRow(
            text = if (state.summary.converted > 0 || state.summary.skippedCount > 0) {
                stringResource(R.string.sticker_pack_installed) + "\n" + stringResource(
                    R.string.sticker_pack_import_summary,
                    state.summary.kept, state.summary.converted, state.summary.skippedCount,
                )
            } else {
                stringResource(R.string.sticker_pack_installed)
            },
            pack = state.pack,
            topSpacingDp = topSpacingDp,
            bottomSpacingDp = bottomSpacingDp,
            onViewPack = onViewPack,
            onDismiss = onDismiss,
        )
        is InstallUiState.AlreadyInstalled -> InstallResultRow(
            text = stringResource(R.string.sticker_pack_already_installed),
            pack = state.pack,
            topSpacingDp = topSpacingDp,
            bottomSpacingDp = bottomSpacingDp,
            onViewPack = onViewPack,
            onDismiss = onDismiss,
        )
        is InstallUiState.InstalledBuiltin -> BuiltinInstallResultRow(
            topSpacingDp = topSpacingDp,
            bottomSpacingDp = bottomSpacingDp,
            alreadyInstalled = state.alreadyInstalled,
            onViewPack = onViewBuiltin,
            onDismiss = onDismiss,
        )
        is InstallUiState.Rejected -> Text(
            text = rejectionMessage(state.reason),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = topSpacingDp.dp, bottom = bottomSpacingDp.dp),
        )
        InstallUiState.GateRefused -> Column(
            modifier = Modifier.padding(top = topSpacingDp.dp, bottom = bottomSpacingDp.dp),
        ) {
            ProPill()
            Text(
                text = stringResource(R.string.sticker_pack_gate_refused),
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = stringResource(R.string.pro_explain_body),
                modifier = Modifier.padding(top = 4.dp),
            )
            TextButton(onClick = ProLicenseNavigator.open, modifier = Modifier.heightIn(min = 40.dp)) {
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
                modifier = Modifier.padding(top = topSpacingDp.dp),
            )
            Text(
                text = stringResource(R.string.sticker_pack_install_telegram_body),
                modifier = Modifier.padding(top = 4.dp),
            )
            TextButton(
                modifier = Modifier.heightIn(min = 40.dp),
                onClick = {
                    uriHandler.openUri(
                        "https://z.tools/t/telegram-stickers-downloader",
                    )
                },
            ) {
                Text("z.tools")
            }
            // The converted pack installs Free from here; the
            // Add pack card's ZIP (custom creation) is Pro.
            RelayPillButton(
                text = stringResource(R.string.sticker_pack_choose_telegram_zip),
                onClick = onChooseTelegramZip,
                modifier = Modifier.padding(top = 8.dp),
            )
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
                    MarqueeText(
                        text = image.name,
                        style = MaterialTheme.typography.titleMedium,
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

/**
 * One Add pack / Add images card: group grey, 24dp radius.
 * [proGated] (Free): the icon + label dim to half strength
 * and a PRO pill sits in the top-end corner at full
 * strength, the design system's gated-row treatment; the
 * tap itself is the caller's explain dialog.
 */
@Composable
private fun AddCard(
    iconRes: Int,
    label: String,
    enabled: Boolean,
    selected: Boolean,
    proGated: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .height(92.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (selected) BRAND_BLUE else groupColor())
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .proDim(!proGated),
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
                color = if (selected) {
                    Color.White.copy(alpha = 0.5f)
                } else {
                    cs.onSurfaceVariant
                },
            )
        }
        if (proGated) {
            ProPill(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp),
            )
        }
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
            MarqueeText(
                text = conflict.pack.title,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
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
 * The installed-pack rows with menu-handle reorder. Categories
 * overhaul — the same multi-row continuous drag as the
 * category pills ([DragReorderFlow]): each row is a row of
 * one, the dragged row follows the finger on both axes (never
 * stuck to the left edge), the list reorders live underneath,
 * and the final order persists on drag end.
 */
@Composable
private fun InstalledPackRows(
    rows: List<InstalledRow>,
    onReorder: (List<InstalledRow>) -> Unit,
    onViewPack: (StickerPack) -> Unit,
    onViewBuiltin: () -> Unit,
    onSendPack: (StickerPack) -> Unit,
    onRenamePack: (StickerPack, String) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
    onRemoveBuiltin: () -> Unit,
) {
    DragReorderFlow(
        items = rows,
        keyOf = { row ->
            when (row) {
                is InstalledRow.Pack -> row.pack.id
                InstalledRow.BuiltinRelayMix -> "builtin-relay-mix"
            }
        },
        // Every row drags, Relay Mix included (Kristin
        // 2026-12-14); the caller persists the real packs'
        // order plus Relay Mix's spot among them.
        onReorder = onReorder,
        modifier = Modifier.fillMaxWidth(),
        verticalSpacing = ROW_GAP_DP,
    ) { row, dragging, handle ->
        when (row) {
            is InstalledRow.Pack -> InstalledPackRow(
                pack = row.pack,
                dragging = dragging,
                handle = handle,
                onViewPack = onViewPack,
                onSendPack = onSendPack,
                onRenamePack = onRenamePack,
                onRemovePack = onRemovePack,
            )
            InstalledRow.BuiltinRelayMix -> BuiltinRelayMixRow(
                dragging = dragging,
                handle = handle,
                onView = onViewBuiltin,
                onRemove = onRemoveBuiltin,
            )
        }
    }
}

/**
 * The built-in Relay Mix row, in the installed-row geometry
 * (76dp, 24dp radius, group grey, 52dp cover — the first
 * built-in sticker's artwork — 15sp title, sticker count),
 * with the same drag handle and 3-dot menu as every other
 * pack (Kristin 2026-12-14). Tapping the row (or View pack
 * in the menu) opens the built-in pack view showing all 96
 * stickers (Kristin 2026-12-17 — the row used to do
 * nothing); the menu also holds Remove. No rename for the
 * built-in pack. Removing frees a Free pack slot;
 * Discover reinstalls it locally.
 */
@Composable
private fun BuiltinRelayMixRow(
    dragging: Boolean,
    handle: Modifier,
    onView: () -> Unit,
    onRemove: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }
    // The row is only composed while Relay Mix is installed
    // and visible, so extracting here respects removal.
    val artwork by rememberBuiltinRelayMixArtwork(enabled = true)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT_DP.dp)
            .alpha(if (dragging) 0.9f else 1f)
            .clip(RoundedCornerShape(24.dp))
            .background(groupColor())
            .clickable { onView() }
            // Match the Categories rows exactly (Kristin
            // 2026-12-15): 6dp end padding around the 40dp
            // 3-dot button; the drag side stays 8dp.
            .padding(start = 8.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = handle.size(40.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_drag_bar),
                contentDescription = stringResource(R.string.category_drag_reorder),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(modifier = Modifier.size(52.dp)) {
            artwork?.let { loaded ->
                StickerImage(
                    model = loaded.coverFile,
                    contentDescription = stringResource(
                        R.string.sticker_pack_relay_title,
                    ),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            MarqueeText(
                text = stringResource(R.string.sticker_pack_relay_title),
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
            )
            MarqueeText(
                text = stringResource(
                    R.string.sticker_pack_count,
                    BUILTIN_RELAY_MIX_STICKER_COUNT,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        }
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(40.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_more_vert_tall),
                    contentDescription = stringResource(
                        R.string.sticker_pack_add_description,
                    ),
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.padding(horizontal = 10.dp),
            ) {
                DropdownMenuItem(
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Visibility,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    text = { Text(stringResource(R.string.sticker_pack_view)) },
                    onClick = {
                        menuOpen = false
                        onView()
                    },
                )
                DropdownMenuItem(
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_trash),
                            contentDescription = null,
                            tint = cs.error,
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    text = {
                        Text(
                            stringResource(R.string.sticker_pack_remove),
                            color = cs.error,
                        )
                    },
                    onClick = {
                        menuOpen = false
                        onRemove()
                    },
                )
            }
        }
    }
}

@Composable
private fun InstalledPackRow(
    pack: StickerPack,
    dragging: Boolean,
    handle: Modifier,
    onViewPack: (StickerPack) -> Unit,
    onSendPack: (StickerPack) -> Unit,
    onRenamePack: (StickerPack, String) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT_DP.dp)
            .alpha(if (dragging) 0.9f else 1f)
            .clip(RoundedCornerShape(24.dp))
            .background(groupColor())
            .clickable {
                // No toggles or swaps (Kristin, 2026-12-13):
                // every pack opens here so it can be managed
                // and removed; Free over three packs is gated
                // by the drawer overlay, not by swapping.
                onViewPack(pack)
            }
            // Match the Categories rows exactly (Kristin
            // 2026-12-15): 6dp end padding around the 40dp
            // 3-dot button, like the Relay Mix row above.
            .padding(start = 8.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = handle.size(40.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_drag_bar),
                contentDescription = stringResource(R.string.category_drag_reorder),
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        // The 40dp drag box centres its 24dp icon, leaving
        // 8dp to the cover; +6dp matches the 14dp gap from
        // cover to title (Kristin 2026-12-13).
        Spacer(modifier = Modifier.width(6.dp))
        // No rounded clip over the cover artwork: the whole
        // sticker canvas shows.
        StickerImage(
            model = File(context.filesDir, "sticker_packs/${pack.id}/${pack.coverFile}"),
            contentDescription = pack.title,
            modifier = Modifier.size(52.dp),
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(
            modifier = Modifier.weight(1f),
        ) {
            MarqueeText(
                text = pack.title,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
            )
            MarqueeText(
                text = stringResource(R.string.sticker_pack_count, pack.stickerCount),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        }
        Box {
            IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(40.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_more_vert_tall),
                    contentDescription = stringResource(R.string.sticker_pack_add_description),
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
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
    summary: StickerImportSummary,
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
            if (summary.converted > 0 || summary.skippedCount > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(
                        R.string.sticker_pack_import_summary,
                        summary.kept,
                        summary.converted,
                        summary.skippedCount,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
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

/**
 * The install result as a card in the installed-row geometry
 * (24dp radius, group grey, 52dp cover, 16dp padding —
 * Kristin 2026-12-14): "Pack added", the pack name and
 * count, then View as the filled pill beside plain Close,
 * like every other popup action row. The name's first
 * letter is capitalised for display (a manifest title like
 * "kitty" read as a typo next to "Pack added"); the stored
 * title is untouched.
 */
@Composable
private fun InstallResultRow(
    text: String,
    pack: StickerPack,
    topSpacingDp: Int = 16,
    bottomSpacingDp: Int = 16,
    onViewPack: (StickerPack) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    InstallResultCard(
        text = text,
        title = pack.title,
        stickerCount = pack.stickerCount,
        topSpacingDp = topSpacingDp,
        bottomSpacingDp = bottomSpacingDp,
        cover = {
            StickerImage(
                model = File(
                    context.filesDir,
                    "sticker_packs/${pack.id}/${pack.coverFile}",
                ),
                contentDescription = pack.title,
                modifier = Modifier.size(52.dp),
            )
        },
        onViewPack = { onViewPack(pack) },
        onDismiss = onDismiss,
    )
}

/**
 * The built-in Relay Mix completion box: same card, with the
 * built-in cover/title/count; View opens the built-in pack
 * view, like every other pack's View.
 */
@Composable
private fun BuiltinInstallResultRow(
    alreadyInstalled: Boolean,
    topSpacingDp: Int = 16,
    bottomSpacingDp: Int = 16,
    onViewPack: () -> Unit,
    onDismiss: () -> Unit,
) {
    val artwork by rememberBuiltinRelayMixArtwork(enabled = true)
    InstallResultCard(
        text = stringResource(
            if (alreadyInstalled) {
                R.string.sticker_pack_already_installed
            } else {
                R.string.sticker_pack_installed
            },
        ),
        title = stringResource(R.string.sticker_pack_relay_title),
        stickerCount = BUILTIN_RELAY_MIX_STICKER_COUNT,
        topSpacingDp = topSpacingDp,
        bottomSpacingDp = bottomSpacingDp,
        cover = {
            Box(modifier = Modifier.size(52.dp)) {
                artwork?.let { loaded ->
                    StickerImage(
                        model = loaded.coverFile,
                        contentDescription = stringResource(
                            R.string.sticker_pack_relay_title,
                        ),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        },
        onViewPack = onViewPack,
        onDismiss = onDismiss,
    )
}

@Composable
private fun InstallResultCard(
    text: String,
    title: String,
    stickerCount: Int,
    topSpacingDp: Int = 16,
    bottomSpacingDp: Int = 16,
    cover: @Composable () -> Unit,
    onViewPack: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .padding(top = topSpacingDp.dp, bottom = bottomSpacingDp.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(groupColor())
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            cover()
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = text, style = MaterialTheme.typography.titleMedium)
                MarqueeText(
                    text = title.replaceFirstChar { it.uppercaseChar() } +
                        " · " + stringResource(
                            R.string.sticker_pack_count,
                            stickerCount,
                        ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(
            modifier = Modifier
                .padding(top = 12.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RelayTextButton(
                text = stringResource(R.string.action_close),
                onClick = onDismiss,
            )
            Spacer(modifier = Modifier.width(8.dp))
            RelayPillButton(
                text = stringResource(R.string.sticker_pack_view),
                onClick = onViewPack,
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
            StickerPackRepository.InstallRejection.PACK_NOT_FOUND ->
                R.string.sticker_pack_error_not_found
            StickerPackRepository.InstallRejection.PACK_TOO_LARGE ->
                R.string.sticker_pack_error_too_large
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

/**
 * The Installed tab: only the installed packs, no heading
 * (Kristin 2026-12-14). The built-in Relay Mix row slots in
 * among them — alphabetically until dragged, then at its
 * dragged spot — while it is installed and no real file
 * pack already carries its title.
 */
@Composable
private fun InstalledPacksSection(
    packs: List<StickerPack>,
    builtinRelayMixInstalled: Boolean,
    builtinRelayMixPosition: String?,
    viewModel: StickerPackViewModel,
    onViewPack: (StickerPack) -> Unit,
    onViewBuiltin: () -> Unit,
    onSendPack: (StickerPack) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
) {
    val showBuiltin = builtinRelayMixVisible(
        builtinRelayMixInstalled,
        packs.map { it.title },
    )
    val rows: List<InstalledRow> = packs.map { InstalledRow.Pack(it) }
        .toMutableList<InstalledRow>()
        .apply {
            if (showBuiltin) {
                add(
                    relayMixInsertIndex(
                        packs.map { it.id },
                        packs.map { it.title },
                        builtinRelayMixPosition,
                    ),
                    InstalledRow.BuiltinRelayMix,
                )
            }
        }
    InstalledPackRows(
        rows = rows,
        onReorder = { ordered ->
            viewModel.reorderPacks(
                ordered.filterIsInstance<InstalledRow.Pack>().map { it.pack.id },
            )
            val at = ordered.indexOf(InstalledRow.BuiltinRelayMix)
            if (at >= 0) {
                viewModel.setBuiltinRelayMixPosition(
                    if (at == 0) {
                        ""
                    } else {
                        (ordered[at - 1] as InstalledRow.Pack).pack.id
                    },
                )
            }
        },
        onViewPack = onViewPack,
        onViewBuiltin = onViewBuiltin,
        onSendPack = onSendPack,
        onRenamePack = { pack, title -> viewModel.renamePack(pack.id, title) },
        onRemovePack = onRemovePack,
        onRemoveBuiltin = { viewModel.removeBuiltinRelayMix() },
    )
}

/** One Installed-tab row: a real pack, or the built-in Relay Mix. */
private sealed interface InstalledRow {
    data class Pack(val pack: StickerPack) : InstalledRow
    data object BuiltinRelayMix : InstalledRow
}

/** The manage screen's tabs (Kristin 2026-12-14). */
private enum class ManageTab { Installed, Discover, Add }

/**
 * Installed / Discover / Add tabs (Kristin 2026-12-14): the
 * exact CategoryTabRow pill geometry — 48dp row, fully
 * rounded 24dp pills, grey surfaceContainerHigh unselected,
 * brand blue selected with white labelLarge text, 16dp pill
 * padding, 8dp spacing. No invented tab styling. Every tab
 * is reachable on Free; only the Add tab's custom-creation
 * cards are Pro-gated.
 */
@Composable
private fun ManageTabRow(
    selected: ManageTab,
    onSelect: (ManageTab) -> Unit,
) {
    Row(
        modifier = Modifier.height(48.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ManageTabPill(
            label = stringResource(R.string.sticker_pack_tab_installed),
            selected = selected == ManageTab.Installed,
            onClick = { onSelect(ManageTab.Installed) },
        )
        ManageTabPill(
            label = stringResource(R.string.sticker_pack_tab_discover),
            selected = selected == ManageTab.Discover,
            onClick = { onSelect(ManageTab.Discover) },
        )
        ManageTabPill(
            label = stringResource(R.string.sticker_pack_tab_add),
            selected = selected == ManageTab.Add,
            onClick = { onSelect(ManageTab.Add) },
        )
    }
}

@Composable
private fun ManageTabPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (selected) BRAND_BLUE else cs.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Color.White else cs.onSurface,
        )
    }
}

/**
 * Discover: Relay's hosted catalog packs, one row per pack
 * in the installed-row shape (76dp, 24dp radius, group
 * grey, 52dp cover, 15sp title, sticker count and author
 * under it — no description; Kristin 2026-12-14).
 * Free to browse and install, no Pro gate: Install
 * downloads from Relay's server and counts toward the Free
 * 3-pack limit like any installed pack. Relay Mix instead
 * restores the built-in pack locally, with no download.
 */
@Composable
private fun DiscoverSection(
    catalogState: CatalogUiState,
    installedTitles: Set<String>,
    builtinRelayMixInstalled: Boolean,
    onInstall: (RelayCatalogPack) -> Unit,
    onRetry: () -> Unit,
) {
    when (val state = catalogState) {
        CatalogUiState.Idle, CatalogUiState.Loading -> Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 16.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(stringResource(R.string.sticker_pack_installing))
        }
        CatalogUiState.Failed -> Column(modifier = Modifier.padding(top = 16.dp)) {
            Text(
                text = stringResource(R.string.sticker_pack_catalog_error),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            RelayTextButton(
                text = stringResource(R.string.sticker_pack_catalog_retry),
                onClick = onRetry,
            )
        }
        is CatalogUiState.Loaded -> {
            // Discover shows only the packs Kristin selects
            // with Show in app in Admin (2026-12-22): the
            // Featured heading over featured in-app packs,
            // then More packs over the other in-app packs
            // (headings restored 2026-12-22; website store
            // keeps Featured/All packs). Featured orders,
            // never gates, this list, no pack appears twice,
            // and the full user-submitted catalog lives on
            // the sticker site behind the Browse card below.
            val (featuredPacks, morePacks) =
                state.packs.partition { it.featured }
            Column(verticalArrangement = Arrangement.spacedBy(ROW_GAP_DP.dp)) {
                if (featuredPacks.isEmpty() && morePacks.isEmpty()) {
                    Text(
                        text = stringResource(R.string.sticker_pack_catalog_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                }
                if (featuredPacks.isNotEmpty()) {
                    DiscoverHeading(R.string.sticker_pack_catalog_featured)
                    featuredPacks.forEach { pack ->
                        DiscoverPackRow(
                            pack = pack,
                            installed = pack.title.lowercase() in installedTitles ||
                                (pack.slug == RELAY_MIX_SLUG && builtinRelayMixInstalled),
                            installing = state.installingSlug == pack.slug,
                            onInstall = { onInstall(pack) },
                        )
                    }
                }
                if (morePacks.isNotEmpty()) {
                    DiscoverHeading(R.string.sticker_pack_catalog_more_packs)
                    morePacks.forEach { pack ->
                        DiscoverPackRow(
                            pack = pack,
                            installed = pack.title.lowercase() in installedTitles ||
                                (pack.slug == RELAY_MIX_SLUG && builtinRelayMixInstalled),
                            installing = state.installingSlug == pack.slug,
                            onInstall = { onInstall(pack) },
                        )
                    }
                }
                BrowseMoreStickersCard()
            }
        }
    }
}

@Composable
private fun DiscoverHeading(@StringRes textRes: Int) {
    Text(
        text = stringResource(textRes),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp, start = 4.dp),
    )
}

/**
 * Bottom of Discover (Kristin, 2026-12-18): a card in
 * the pack rows' own fill opening the full sticker site,
 * where every user-submitted pack can be browsed.
 * Discover itself only carries the admin-selected packs
 * above it. The plus sits in the same 52dp slot as a
 * pack cover so the text lines up with the titles above.
 */
@Composable
private fun BrowseMoreStickersCard() {
    val cs = MaterialTheme.colorScheme
    val uriHandler = LocalUriHandler.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT_DP.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(groupColor())
            .clickable(role = Role.Button) {
                uriHandler.openUri("https://stickers.getrelaysms.com/")
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(52.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_add_circle_outline),
                contentDescription = null,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(36.dp),
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.sticker_pack_catalog_browse_more),
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
            )
            Text(
                text = "stickers.getrelaysms.com",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DiscoverPackRow(
    pack: RelayCatalogPack,
    installed: Boolean,
    installing: Boolean,
    onInstall: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT_DP.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(groupColor())
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The cover slot is always reserved so titles line up
        // even while art loads or if a pack has none.
        Box(modifier = Modifier.size(52.dp)) {
            if (pack.coverUrl != null) {
                CatalogCoverImage(
                    url = pack.coverUrl,
                    contentDescription = pack.title,
                    modifier = Modifier.size(52.dp),
                )
            }
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            // Long titles/subtitles scroll on their own so the
            // whole name can be read (Kristin, 2026-12-16).
            // The circular action below leaves them far more
            // room than the old Install pill did.
            MarqueeText(
                text = pack.title,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
            )
            MarqueeText(
                text = if (pack.stickerCount > 0) {
                    stringResource(
                        R.string.sticker_pack_count,
                        pack.stickerCount,
                    ) + " · " + pack.author
                } else {
                    pack.author
                },
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        DiscoverInstallAction(
            installed = installed,
            installing = installing,
            onInstall = onInstall,
        )
    }
}

/**
 * Discover cover art from Relay's persistent cover cache:
 * a cached file paints immediately on reopen/scroll, fresh
 * entries make no network request, and stale entries
 * revalidate conditionally in the background. The remote
 * URL is never handed to Coil (its sticker disk cache is
 * disabled for local/decrypted art), so covers cannot
 * silently re-download on every process start.
 */
@Composable
private fun CatalogCoverImage(
    url: String,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val coverFile by produceState<File?>(
        initialValue = RelayStickerCatalog.cachedCoverFile(context, url),
        url,
    ) {
        value = RelayStickerCatalog.cachedCoverFile(context, url)
        value = RelayStickerCatalog.fetchCoverFile(context, url) ?: value
    }
    val file = coverFile
    if (file != null) {
        StickerImage(
            model = file,
            contentDescription = contentDescription,
            modifier = modifier,
        )
    }
}

/**
 * Discover's install affordance (Kristin's mockup,
 * 2026-12-17): a download glyph in a grey circle for a new
 * pack, the same circle at 50% opacity with a checkmark
 * once installed, and the thin spinner in the circle while
 * installing. The glyph is Kristin's own
 * `ic_download_outline`; its ink is centered in its 18x18
 * viewport, so plain centering in the circle matches the
 * mockup's optical center exactly. The touch target is
 * 48dp with the 36dp circle flush to the row's right edge.
 */
@Composable
private fun DiscoverInstallAction(
    installed: Boolean,
    installing: Boolean,
    onInstall: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val label = stringResource(
        when {
            installed -> R.string.sticker_pack_catalog_installed
            installing -> R.string.sticker_pack_installing
            else -> R.string.sticker_pack_catalog_install
        },
    )
    Box(
        modifier = Modifier
            .size(48.dp)
            .then(
                if (!installed && !installing) {
                    Modifier.clickable(onClick = onInstall)
                } else {
                    Modifier
                },
            )
            .semantics {
                contentDescription = label
                if (!installed && !installing) role = Role.Button
            },
        contentAlignment = Alignment.CenterEnd,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .alpha(if (installed) 0.5f else 1f)
                .clip(CircleShape)
                .background(cs.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            when {
                installed -> Icon(
                    painter = painterResource(R.drawable.ic_checkmark_saved),
                    contentDescription = null,
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
                installing -> CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
                else -> Icon(
                    painter = painterResource(R.drawable.ic_download_outline),
                    contentDescription = null,
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
