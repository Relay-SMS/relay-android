/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.components.TypingIndicatorBubble
import com.relay.sms.ui.theme.RelayText

/**
 * Round 67 — the typing-indicator row, as a LazyColumn item.
 * The row itself is unchanged from the bottom-bar version it
 * replaces (round 62 1:1 bubble, round 65 group sender names —
 * "Alice is typing" / "Alice, Bob are typing" — with the dots):
 * only its place moved. It renders as the FIRST item of the
 * reversed list (index 0, below the newest message), so it
 * scrolls away with the thread instead of staying pinned above
 * the composer — and it is the leading item the list indexing
 * accounts for (see [ThreadListIndexing]).
 *
 * The paddings: 8dp above separates the row from the newest
 * message; 8dp below separates it from the list's own bottom
 * padding (24dp, room for a reaction badge), where the composer
 * starts. Nothing renders when nobody is typing — the item is
 * only emitted then, so it never shifts the message indices.
 */
@Composable
fun ThreadTypingRow(
    isPeerTyping: Boolean,
    typingSenderNames: List<String>,
    modifier: Modifier = Modifier,
) {
    if (isPeerTyping) {
        TypingIndicatorBubble(
            modifier = modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
        )
    } else if (typingSenderNames.isNotEmpty()) {
        Row(
            modifier = modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (typingSenderNames.size == 1) {
                    stringResource(
                        R.string.typing_sender_single,
                        typingSenderNames.first(),
                    )
                } else {
                    stringResource(
                        R.string.typing_senders_multiple,
                        typingSenderNames.joinToString(", "),
                    )
                },
                style = RelayText.Timestamp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(8.dp))
            TypingIndicatorBubble()
        }
    }
}
