/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

@file:Suppress("MatchingDeclarationName")

package com.relay.sms.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.data.local.db.entity.PendingMmsDownloadState
import com.relay.sms.data.mms.MmsDownloadRetryPolicy
import com.relay.sms.domain.model.Message
import com.relay.sms.system.mmsdownload.MmsDownloadRetryManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch

/** Entry point for the pill below; the bubble takes no new parameter. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface MmsDownloadRetryEntryPoint {
    fun mmsDownloadRetryManager(): MmsDownloadRetryManager
}

/**
 * Schema v61 — the "Retry download" pill under an "Attachment not
 * restored" bubble, when a persisted pending download plausibly belongs
 * to it.
 *
 * The linkage is honest about its limits: until an MMS body downloads,
 * its group members are unknown, so no exact message/conversation link
 * exists to store. The match is the announced sender (against the
 * bubble address, group member lists included) plus a time window
 * ([MmsDownloadRetryPolicy.matchesBubble]), nearest match first. A
 * failed download with no bubble at all is retried from its
 * notification instead. Past the carrier expiry the pill becomes the
 * truthful "no longer available" wording and the row is cleaned up.
 *
 * Hub-only, like the download itself: on a linked tablet/client the
 * pending table is empty, so nothing renders — the message arrives
 * there through sync after the phone downloads it.
 */
@Composable
fun MmsDownloadRetryPill(
    message: Message,
    textColor: Color,
    modifier: Modifier = Modifier,
) {
    if (!message.isIncoming) return
    val context = LocalContext.current
    val manager = remember(context) {
        runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                MmsDownloadRetryEntryPoint::class.java,
            ).mmsDownloadRetryManager()
        }.getOrNull()
    } ?: return
    val pending by remember(manager) { manager.observePending() }
        .collectAsState(initial = emptyList())
    val matched = pending
        .filter {
            MmsDownloadRetryPolicy.matchesBubble(
                sender = it.sender,
                messageAddress = message.address,
                createdAtMs = it.createdAt,
                messageDateMs = message.date,
            )
        }
        .minByOrNull { kotlin.math.abs(it.createdAt - message.date) }
    // Once this bubble has shown the expired wording, keep showing it
    // for this composition even though expiring deletes the row.
    var expiredShown by remember(message.id) { mutableStateOf(false) }
    val now = System.currentTimeMillis()
    if (matched != null && MmsDownloadRetryPolicy.isExpired(matched.expiryAt, now)) {
        expiredShown = true
        LaunchedEffect(matched.id) { manager.expire(matched.id, notify = false) }
    }
    when {
        expiredShown -> Text(
            text = stringResource(R.string.mms_no_longer_available),
            style = MaterialTheme.typography.bodyMedium,
            color = textColor,
            modifier = modifier.padding(top = 8.dp),
        )
        matched == null -> Unit
        matched.state == PendingMmsDownloadState.DOWNLOADING &&
            !MmsDownloadRetryPolicy.isStaleDownloading(
                matched.state, matched.updatedAt, now,
            ) -> SmartActionPill(
            icon = Icons.Outlined.Refresh,
            labelRes = R.string.mms_download_in_progress,
            onClick = {},
            contentColor = textColor,
            modifier = modifier.padding(top = 12.dp),
        )
        else -> {
            val scope = rememberCoroutineScope()
            var tapped by remember(matched.id, matched.attempts) { mutableStateOf(false) }
            SmartActionPill(
                icon = Icons.Outlined.Refresh,
                labelRes = if (tapped) {
                    R.string.mms_download_in_progress
                } else {
                    R.string.mms_retry_download
                },
                onClick = {
                    if (!tapped) {
                        tapped = true
                        scope.launch { manager.retryManually(matched.id) }
                    }
                },
                contentColor = textColor,
                modifier = modifier.padding(top = 12.dp),
            )
        }
    }
}
