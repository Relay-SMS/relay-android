/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * Edit/delete (schema v41) — the pending/tombstone mutation table:
 * one row per identified message that has a mutation we must
 * remember even when the original row is not (or no longer) here.
 *
 * A mutation can arrive BEFORE its original (fragment sets reorder
 * freely over SMS), and a delete must keep winning after the
 * original row is erased (a replayed original must not resurrect
 * it, and a stale edit must not revive it). This table is that
 * memory: the highest accepted mutation per
 * ([scopeKey], [senderAddress], [e2eMessageId]), applied to the
 * original when it is inserted and consulted before any later
 * mutation is accepted.
 *
 * [scopeKey] names the conversation the mutation belongs to
 * without needing the conversation row to exist yet:
 * `1:1:<canonical peer address>` for a pairwise thread, or
 * `group:<group id hex>` for an encrypted group. [senderAddress]
 * is the canonical address of the ORIGINAL message's sender — the
 * only sender whose mutations may touch it; a mutation from anyone
 * else keys a different row and never matches the target. Our own
 * outgoing mutations are recorded with the sentinel sender `self`
 * (they are a tombstone/audit record only — our own original never
 * arrives as an incoming row).
 *
 * [kind] is `EDIT` or `DELETE` (raw string, like the peer
 * handshake channel: the enum lives in `:app`). [body] carries the
 * replacement text for an edit and is null for a delete.
 * [revision] is the sender's per-message revision (original = 0,
 * each mutation +1); only a strictly higher revision replaces the
 * stored row, and a DELETE row is terminal — no edit, however
 * high its revision, replaces it.
 */
@Entity(
    tableName = "e2e_message_mutations",
    primaryKeys = ["scope_key", "sender_address", "e2e_message_id"],
    indices = [Index(value = ["e2e_message_id"])],
)
data class E2eMessageMutationEntity(
    /** `1:1:<canonical peer>` or `group:<group id hex>` — see the class KDoc. */
    @ColumnInfo(name = "scope_key") val scopeKey: String,
    /** Canonical address of the original sender, or `self` for our own mutations. */
    @ColumnInfo(name = "sender_address") val senderAddress: String,
    /** The identified message's stable UUID. */
    @ColumnInfo(name = "e2e_message_id") val e2eMessageId: String,
    /** `EDIT` or `DELETE`. */
    @ColumnInfo(name = "kind") val kind: String,
    /** The sender's per-message revision (original = 0, mutations start at 1). */
    @ColumnInfo(name = "revision") val revision: Int,
    /** When the sender made the mutation, epoch millis (the envelope's `at`). */
    @ColumnInfo(name = "mutated_at") val mutatedAt: Long,
    /** The replacement text for an edit; null for a delete. */
    @ColumnInfo(name = "body") val body: String? = null,
    /** Epoch ms of the last write to this row. */
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
) {
    companion object {
        /** [kind] value for an edit mutation. */
        const val KIND_EDIT: String = "EDIT"

        /** [kind] value for a delete mutation (terminal). */
        const val KIND_DELETE: String = "DELETE"

        /** [senderAddress] sentinel for our own outgoing mutations. */
        const val SENDER_SELF: String = "self"
    }
}
