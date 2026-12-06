/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.components.RelayDestructivePillButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayTextButton

/**
 * E2E edit/delete — the delete choice behind the long-press
 * menu's Delete item. "Delete for me" is always offered;
 * "Delete for everyone" appears only when the message is
 * eligible ([Message.isE2eDeleteForEveryoneEligible]) — received, plain,
 * media, and legacy messages get the clean single choice, never
 * a disabled teaser. The dialog itself is the confirmation:
 * picking a scope deletes, Cancel (or dismiss) keeps the
 * message. The delete choices are red rounded pills; Cancel
 * matches every other mobile dialog.
 */
@Composable
internal fun MessageDeleteDialog(
    canDeleteForEveryone: Boolean,
    onDeleteForMe: () -> Unit,
    onDeleteForEveryone: () -> Unit,
    onDismiss: () -> Unit,
) {
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.action_delete),
        content = {
            Text(
                stringResource(
                    if (canDeleteForEveryone) {
                        R.string.thread_delete_choice_body
                    } else {
                        R.string.thread_confirm_delete_message
                    },
                ),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RelayDestructivePillButton(
                    text = stringResource(R.string.thread_delete_for_me),
                    onClick = onDeleteForMe,
                )
                if (canDeleteForEveryone) {
                    RelayDestructivePillButton(
                        text = stringResource(R.string.thread_delete_for_everyone),
                        onClick = onDeleteForEveryone,
                    )
                }
            }
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss,
            )
        },
    )
}
