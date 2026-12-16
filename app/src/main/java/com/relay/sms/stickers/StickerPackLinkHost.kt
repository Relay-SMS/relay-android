/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton

/**
 * A sticker-pack link opened into Relay (the `signal.art/addstickers`
 * or `t.me/addstickers` deep link): the packs screen as a
 * standalone overlay, importing
 * [link] on open, with the same pack detail / send / remove dialogs
 * the picker host wires. There is no composer here, so tapping a
 * sticker in the detail view does nothing beyond viewing.
 */
@Composable
fun StickerPackLinkHost(
    link: String,
    onDismiss: () -> Unit,
    viewModel: StickerPackViewModel = hiltViewModel(),
) {
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    var detailPack by remember { mutableStateOf<StickerPack?>(null) }
    var removePack by remember { mutableStateOf<StickerPack?>(null) }
    var sharePackTarget by remember { mutableStateOf<StickerPack?>(null) }
    var sendResult by remember { mutableStateOf<PackSendResult?>(null) }

    StickerPackManageScreen(
        viewModel = viewModel,
        packs = packs,
        onDismiss = {
            viewModel.resetInstallState()
            onDismiss()
        },
        onViewPack = { detailPack = it },
        onSendPack = { sharePackTarget = it },
        onRemovePack = { removePack = it },
        initialLink = link,
    )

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
