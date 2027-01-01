/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.details

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal typealias GroupDirectMember = Pair<
    String,
    com.relay.sms.direct.DirectExtrasManager.DiagnosticStatus,
    >

/**
 * Relay direct groups, Details bottom: one plain row per
 * member — connected members ride direct, the rest get
 * encrypted SMS — plus the setup-SMS cost named plainly.
 */
@Composable
internal fun GroupDirectStatusText(
    members: List<GroupDirectMember>,
) {
    val cs = MaterialTheme.colorScheme
    val lines = buildList {
        add("Direct connection by member")
        members.forEach { (label, status) ->
            val state = status.state.name.lowercase()
                .replaceFirstChar { it.titlecase() }
            val capable = when (status.peerCapable) {
                true -> ""
                false -> " · does not support direct"
                null -> " · direct support not checked yet"
            }
            add("$label: $state$capable")
        }
        add(
            "Connected members get group messages directly " +
                "with no SMS. Anyone not connected gets the " +
                "encrypted SMS instead. Connecting to a member " +
                "uses about 2 setup texts each way.",
        )
    }
    Text(
        text = lines.joinToString("\n"),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
    )
}
