/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.relay.sms.R
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.launch

/**
 * The pack view, FULL SCREEN (replaces the old popup): back arrow,
 * the cover centred, title, sticker count, Send / Remove as
 * rounded-square buttons with labels under them, then the scrolling
 * sticker grid — tapping a sticker sends it, as before. No link row
 * and no "imported from" line. Send opens the Relay-only contact
 * picker; Share exports the pack zip to the OS chooser for other
 * apps; Remove reuses the standard confirmation (the host's).
 * The content column caps its width so the layout holds on tablet.
 */
@Composable
fun StickerPackDetailScreen(
    pack: StickerPack,
    viewModel: StickerPackViewModel,
    onDismiss: () -> Unit,
    onStickerSelected: (StickerPackItem) -> Unit,
    onRemovePack: (StickerPack) -> Unit,
    onPackSendResult: (PackSendResult) -> Unit,
) {
    var sendPickerOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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
            color = MaterialTheme.colorScheme.background,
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
                        .fillMaxSize(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        StickerImage(
                            model = viewModel.stickerFile(pack.id, pack.coverFile),
                            contentDescription = pack.title,
                            modifier = Modifier.size(112.dp),
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = pack.title,
                            style = RelayText.ThreadTitle,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.sticker_pack_count, pack.stickerCount),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(20.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            PackActionButton(
                                icon = Icons.AutoMirrored.Outlined.Send,
                                label = stringResource(R.string.action_send),
                                onClick = { sendPickerOpen = true },
                            )
                            PackActionButton(
                                icon = Icons.Outlined.Share,
                                label = stringResource(R.string.sticker_pack_share),
                                onClick = {
                                    scope.launch {
                                        val uri = viewModel.exportPackUri(pack)
                                            ?: return@launch
                                        val intent = Intent(Intent.ACTION_SEND).apply {
                                            type = "application/zip"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(
                                            Intent.createChooser(intent, pack.title),
                                        )
                                    }
                                },
                            )
                            PackActionButton(
                                icon = Icons.Outlined.Delete,
                                label = stringResource(R.string.sticker_pack_remove_short),
                                onClick = { onRemovePack(pack) },
                            )
                        }
                        Spacer(modifier = Modifier.height(20.dp))
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 88.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(horizontal = 16.dp),
                    ) {
                        items(pack.items, key = { it.file }) { item ->
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .clickable { onStickerSelected(item) }
                                    .padding(8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                StickerImage(
                                    model = viewModel.stickerFile(pack.id, item.file),
                                    contentDescription = item.emoji,
                                    modifier = Modifier.size(72.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    if (sendPickerOpen) {
        StickerPackSendPicker(
            pack = pack,
            viewModel = viewModel,
            onDismiss = { sendPickerOpen = false },
            onResult = { result ->
                sendPickerOpen = false
                onPackSendResult(result)
            },
        )
    }
}

/**
 * The Details-panel bar treatment: the dialog owns its window, so
 * without this the status/navigation areas stay transparent-black
 * instead of the screen background extending behind them. With
 * `decorFitsSystemWindows = false` the Surface fills behind the
 * bars; the bars themselves go transparent with theme-judged icons.
 */
@Composable
internal fun PackDialogWindowBars() {
    val dialogView = LocalView.current
    val dialogDark = with(MaterialTheme.colorScheme.surface) {
        0.2126f * red + 0.7152f * green + 0.0722f * blue
    } < 0.5f
    SideEffect {
        val window = (dialogView.parent as? DialogWindowProvider)?.window
            ?: return@SideEffect
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.Transparent.toArgb()
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.Transparent.toArgb()
        val controller = WindowCompat.getInsetsController(window, dialogView)
        controller.isAppearanceLightStatusBars = !dialogDark
        controller.isAppearanceLightNavigationBars = !dialogDark
    }
}

/** A rounded-square action button with its label under it (Send / Share / Remove). */
@Composable
private fun PackActionButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    // Settings/Details group tokens: 24dp outer radius, group grey
    // (surfaceContainerHigh in dark, surfaceContainer in light).
    val cs = MaterialTheme.colorScheme
    val surfaceLuma = 0.2126f * cs.surface.red + 0.7152f * cs.surface.green +
        0.0722f * cs.surface.blue
    val groupColor = if (surfaceLuma < 0.5f) cs.surfaceContainerHigh else cs.surfaceContainer
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(24.dp),
            color = groupColor,
            modifier = Modifier.size(64.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(text = label, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * The Relay-only contact picker for sending a pack: every contact
 * is listed, but only known Relay (encrypted) contacts are
 * selectable — the rest are dimmed and inert. A custom pack that
 * takes several chunk messages asks first, naming the count.
 */
@Composable
internal fun StickerPackSendPicker(
    pack: StickerPack,
    viewModel: StickerPackViewModel,
    onDismiss: () -> Unit,
    onResult: (PackSendResult) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var choices by remember { mutableStateOf<List<RelayContactChoice>?>(null) }
    var sending by remember { mutableStateOf(false) }
    var confirmChoice by remember { mutableStateOf<RelayContactChoice?>(null) }
    var confirmCount by remember { mutableStateOf(1) }
    LaunchedEffect(Unit) { choices = viewModel.loadSendChoices() }

    fun send(choice: RelayContactChoice) {
        sending = true
        scope.launch { onResult(viewModel.sendPackTo(pack, choice)) }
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
            color = MaterialTheme.colorScheme.background,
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
                        .fillMaxSize(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Text(
                            text = stringResource(R.string.sticker_pack_send_title),
                            style = RelayText.ThreadTitle,
                        )
                    }
                    Text(
                        text = stringResource(R.string.sticker_pack_send_relay_only),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    )
                    val loaded = choices
                    if (loaded == null || sending) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 48.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    } else {
                        androidx.compose.foundation.lazy.LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        ) {
                            items(loaded.size) { index ->
                                val choice = loaded[index]
                                SendChoiceRow(
                                    choice = choice,
                                    onClick = {
                                        scope.launch {
                                            val count = viewModel.packSendMessageCount(pack)
                                            when {
                                                count == null -> onResult(PackSendResult.TooLarge)
                                                count > 1 -> {
                                                    confirmCount = count
                                                    confirmChoice = choice
                                                }
                                                else -> send(choice)
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    confirmChoice?.let { choice ->
        RelayDialog(
            onDismissRequest = { confirmChoice = null },
            title = stringResource(R.string.sticker_pack_send_title),
            content = {
                Text(
                    text = stringResource(R.string.sticker_pack_send_parts_body, confirmCount),
                    style = MaterialTheme.typography.bodyLarge,
                )
            },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_send),
                    onClick = {
                        confirmChoice = null
                        send(choice)
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { confirmChoice = null },
                )
            },
        )
    }
}

/** One picker row: selectable only for a Relay contact. */
@Composable
private fun SendChoiceRow(
    choice: RelayContactChoice,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (choice.isRelay) Modifier.clickable { onClick() } else Modifier)
            .alpha(if (choice.isRelay) 1f else 0.45f)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = choice.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = if (choice.isRelay) {
                    choice.address
                } else {
                    stringResource(R.string.sticker_pack_send_not_relay, choice.address)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (choice.isRelay) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.Send,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
