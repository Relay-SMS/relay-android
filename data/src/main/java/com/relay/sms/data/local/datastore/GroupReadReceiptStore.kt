/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import kotlinx.coroutines.flow.Flow

/**
 * Round 69 — the per-member group read state (Relay-to-Relay
 * read receipts in groups): per group conversation, each
 * member's "read up to" timestamp — the newest group receipt
 * that member sent. The `messages.read_at` column stays the
 * single first-read stamp the bubble shows ("Read 2:34 PM"
 * when at least one member has read); this store is the
 * per-member half — who read what, and how far — so a later
 * per-member display ("Read by …") has the data without a new
 * wire format or a Room migration.
 *
 * Keys are the conversation id and the member's CANONICAL
 * address (see [com.relay.sms.core.ext.canonicalPhone]): the
 * data-SMS origin address arrives in whatever form the
 * carrier reports, and the same member must map to one key.
 * Watermarks only move forward: a receipt older than the
 * stored one (a delayed re-send) never rewinds it.
 *
 * The implementation is a small Preferences DataStore
 * ([DataStoreGroupReadReceiptStore]); this seam exists so the
 * handler's tests can substitute an in-memory fake.
 */
interface GroupReadReceiptStore {

    /**
     * The persisted map: conversation id → (canonical member
     * address → "read up to" epoch ms). Survives restarts and
     * install-overs like the last-seen store; a full uninstall
     * wipes it with the rest of the app data.
     */
    val flow: Flow<Map<Long, Map<String, Long>>>

    /**
     * Records [readUpToMs] as the read watermark for
     * [memberAddress] in [conversationId], keeping the max when
     * a watermark is already stored. Fail-soft by contract: an
     * implementation must never throw (a failed write only
     * loses the per-member copy — the `read_at` stamp on the
     * messages already landed, and the next receipt retries the
     * write).
     */
    suspend fun record(conversationId: Long, memberAddress: String, readUpToMs: Long)
}
