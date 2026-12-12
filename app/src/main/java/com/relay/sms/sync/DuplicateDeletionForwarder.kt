/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.domain.sync.DuplicateDeletionSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Duplicate-heal deletions to linked devices (2026-12-12): the
 * healer (`:data`) removed imported echo rows that may already
 * have synced to desktop/tablet under their own ids. Each
 * removal crosses as a `message_deleted` broadcast plus a hub
 * tombstone (via [MessageMutationSyncForwarder.onMessagesDeleted]),
 * so connected devices drop the duplicate live and offline
 * devices drop it on their next sync — the same path as a user
 * deletion. Fire-and-forget on its own scope: the heal already
 * committed locally, and a failed forward reconciles from the
 * tombstone replay.
 */
@Singleton
class DuplicateDeletionForwarder @Inject constructor(
    private val forwarder: MessageMutationSyncForwarder,
) : DuplicateDeletionSink {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDuplicatesDeleted(rows: List<Pair<Long, Long>>) {
        if (rows.isEmpty()) return
        scope.launch {
            runCatching { forwarder.onMessagesDeleted(rows) }
                .onFailure { Timber.w(it, "DuplicateDeletionForwarder: forward failed") }
        }
    }
}
