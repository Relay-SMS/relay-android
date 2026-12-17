/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.core.ext.canonicalPhone
import kotlinx.coroutines.delay

/**
 * The thread header's small SMS-segment pill (top right,
 * before the header icons). Renders nothing when there is
 * no count to show: no addresses (a note), or client mode
 * against a hub that has not sent per-address counts.
 */
@Composable
fun ThreadSmsSegmentPill(
    addresses: List<String>,
    isClientMode: Boolean,
    modifier: Modifier = Modifier,
    viewModel: ThreadSmsSegmentViewModel = hiltViewModel(),
) {
    if (addresses.isEmpty()) return
    val addressKey = remember(addresses) { addresses.joinToString(",") }
    val hubDiagnostics by viewModel.hubDiagnostics.collectAsStateWithLifecycle()
    var localCount by remember(addressKey, isClientMode) {
        mutableStateOf<Long?>(null)
    }
    LaunchedEffect(addressKey, isClientMode) {
        while (true) {
            if (isClientMode) {
                viewModel.requestHubDiagnostics()
            } else {
                localCount = viewModel.localSegmentsFor(addresses)
            }
            delay(1_000L)
        }
    }
    val count: Long? = if (isClientMode) {
        hubDiagnostics?.perAddressSegments?.let { perAddress ->
            addresses.map { it.canonicalPhone() }.distinct()
                .sumOf { perAddress[it] ?: 0L }
        }
    } else {
        localCount
    }
    if (count == null) return
    val description = stringResource(R.string.thread_sms_segments_description, count)
    Text(
        text = stringResource(R.string.thread_sms_segments_pill, count),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .semantics { contentDescription = description },
    )
}
