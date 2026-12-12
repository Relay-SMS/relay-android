/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.sync

/**
 * Duplicate-heal deletion seam (2026-12-12): when the hub's
 * duplicate healer (`:data`) removes an imported echo of a
 * message the phone already held, the echo may already have
 * synced to linked devices under its own row id — deleting it
 * locally alone would leave the duplicate on desktop/tablet
 * forever. The healer reports each removed row here and the app
 * side broadcasts `message_deleted` plus records the hub
 * tombstone for offline devices, exactly like a user deletion.
 */
interface DuplicateDeletionSink {

    /**
     * Fire-and-forget: [rows] are (messageId, conversationId)
     * pairs the healer removed. Returns immediately; the
     * broadcast/tombstone work happens on the app side.
     */
    fun onDuplicatesDeleted(rows: List<Pair<Long, Long>>)

    companion object {
        /** No-op sink: healed deletions reach no linked device. */
        val NoOp: DuplicateDeletionSink = object : DuplicateDeletionSink {
            override fun onDuplicatesDeleted(rows: List<Pair<Long, Long>>) = Unit
        }
    }
}
