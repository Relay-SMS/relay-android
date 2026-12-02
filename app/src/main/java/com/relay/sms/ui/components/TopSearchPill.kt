/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.relay.sms.R

/**
 * Round 72 — the top-level search pill, shared by the Vault and
 * Scheduled screens: the same full-width search field the
 * Conversations screen carries as its top bar (48dp pill, 24dp
 * corners, Kristin's `ic_search` leading, "Search" placeholder,
 * clear-X trailing while there is text). Typing filters the
 * screen's list live; the X clears the query.
 *
 * The Conversations screen keeps its own pill (it also carries
 * the search-open expansion). Morning bundle — the Vault and
 * Scheduled pills now carry the main screen's 3-dot menu too
 * (Kristin 2026-12-02): [trailingMenu] renders at the right end
 * while the query is empty; typing swaps it for the clear X,
 * like the main pill swaps its menu for the close X.
 */
@Composable
fun TopSearchPill(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = stringResource(R.string.conversations_search_short),
    trailingMenu: (@Composable () -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val closeLabel = stringResource(R.string.action_close)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RelayTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            placeholder = placeholder,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            cornerRadius = 24.dp,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
            leadingIcon = {
                Icon(
                    painter = painterResource(R.drawable.ic_search),
                    contentDescription = stringResource(R.string.conversations_search_hint),
                    tint = cs.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    // Clear X while there is text, like the
                    // Conversations pill's close X while searching.
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable(onClick = { onQueryChange("") })
                            .semantics {
                                contentDescription = closeLabel
                                role = Role.Button
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close_circle_outline),
                            contentDescription = null,
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                } else {
                    trailingMenu?.invoke()
                }
            },
        )
    }
}
