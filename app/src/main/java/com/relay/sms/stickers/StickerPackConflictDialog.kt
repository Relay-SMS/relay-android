/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.theme.RelayText

/**
 * The sticker-pack conflict choice: this device's pack and a
 * different pack on the phone share an id, so the upload was
 * refused and nothing was overwritten. Shown once per
 * conflict (the caller records the prompt), with the manage
 * screen keeping a persistent entry point afterwards.
 * Picking an option applies it at once (replace queues for
 * the next connection); "Decide later" changes nothing.
 * Plain wording, no sync jargon — the same copy as desktop.
 */
@Composable
internal fun StickerPackConflictDialog(
    conflict: StickerPackConflictUi,
    onResolve: (StickerPackConflictResolution) -> Unit,
    onDismiss: () -> Unit,
) {
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(
            R.string.sticker_pack_conflict_title,
            conflict.pack.title,
        ),
        content = {
            Text(
                text = stringResource(R.string.sticker_pack_conflict_body),
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(modifier = Modifier.height(12.dp))
            ConflictOption(
                label = stringResource(R.string.sticker_pack_conflict_keep_both),
                hint = stringResource(
                    R.string.sticker_pack_conflict_keep_both_hint,
                    conflict.keepBothTitle,
                ),
                onClick = {
                    onResolve(StickerPackConflictResolution.KEEP_BOTH)
                },
            )
            ConflictOption(
                label = stringResource(R.string.sticker_pack_conflict_replace),
                hint = stringResource(R.string.sticker_pack_conflict_replace_hint),
                onClick = {
                    onResolve(StickerPackConflictResolution.REPLACE_PHONE)
                },
            )
            ConflictOption(
                label = stringResource(R.string.sticker_pack_conflict_keep_phone),
                hint = stringResource(
                    R.string.sticker_pack_conflict_keep_phone_hint,
                ),
                onClick = {
                    onResolve(StickerPackConflictResolution.KEEP_PHONE)
                },
            )
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.sticker_pack_conflict_decide_later),
                onClick = onDismiss,
            )
        },
    )
}

/** One tappable choice: label over a plain-language hint. */
@Composable
private fun ConflictOption(
    label: String,
    hint: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
    ) {
        Text(
            text = label,
            style = RelayText.MessageBody,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
