/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import kotlinx.coroutines.flow.Flow

/**
 * Round 71 — the group-name sync state (Relay-to-Relay group
 * renames): per group, the last-writer-wins record — the name
 * that won, when it was written, and by whom. The conversation
 * row's `customName` stays the display source; this store is
 * the sync authority that decides whether an incoming rename
 * (or our own) is newer than what we already hold, so a delayed
 * or re-delivered older packet never rewinds a newer name.
 *
 * Keys are the group id hex
 * ([com.relay.sms.e2e.E2eGroupWireFormat.deriveGroupIdHex]) —
 * the wire identity, not the conversation id: the packet
 * carries the group id, and the conversation lookup can fail
 * (no thread yet) while the ordering state is still worth
 * keeping.
 *
 * The implementation is a small Preferences DataStore
 * ([DataStoreGroupNameStore]); this seam exists so the
 * handler's and the sender's tests can substitute an in-memory
 * fake.
 */
interface GroupNameStore {

    /** One group's winning rename: the name, its write time, and its writer. */
    data class Record(
        /** The winning name, or null when the group was un-named. */
        val name: String?,
        /** The sender's wall-clock time for this rename (epoch ms). */
        val updatedAtMs: Long,
        /** The writer's canonical address (the LWW tie-break). */
        val senderAddress: String,
    )

    /**
     * The persisted map: group id hex → winning record.
     * Survives restarts and install-overs like the last-seen
     * store; a full uninstall wipes it with the rest of the
     * app data.
     */
    val flow: Flow<Map<String, Record>>

    /**
     * Records ([name], [updatedAtMs], [senderAddress]) as this
     * group's name when it wins last-writer-wins against the
     * stored record — later timestamp wins, and on an equal
     * timestamp the lexicographically greater sender address
     * wins, so every member converges on the same name whatever
     * order the packets arrived in. Returns `true` when the
     * update won (the caller applies it to the conversation
     * row), `false` when an already-stored rename is newer.
     * Fail-soft by contract: an implementation must never throw
     * (a failed write only loses the ordering copy — the next
     * rename retries the write).
     */
    suspend fun applyIfNewer(
        groupIdHex: String,
        name: String?,
        updatedAtMs: Long,
        senderAddress: String,
    ): Boolean
}
