/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.relay.sms.data.local.db.entity.E2eMessageMutationEntity

/**
 * Edit/delete (schema v41) — access to the pending/tombstone
 * mutation table ([E2eMessageMutationEntity]). The ordering rules
 * (higher revision only, delete terminal, same revision
 * idempotent) live in the applier, which reads the stored row,
 * decides, and writes through [upsert]; this DAO stays a plain
 * keyed store so the decision is testable without Room.
 */
@Dao
interface E2eMessageMutationDao {

    /** The stored mutation for one identified message in one scope, or null. */
    @Query(
        """
        SELECT * FROM e2e_message_mutations
        WHERE scope_key = :scopeKey
          AND sender_address = :senderAddress
          AND e2e_message_id = :e2eMessageId
        LIMIT 1
        """,
    )
    suspend fun find(
        scopeKey: String,
        senderAddress: String,
        e2eMessageId: String,
    ): E2eMessageMutationEntity?

    /** Every stored mutation naming one UUID (media stamp path). */
    @Query("SELECT * FROM e2e_message_mutations WHERE e2e_message_id = :e2eMessageId")
    suspend fun findByE2eMessageId(e2eMessageId: String): List<E2eMessageMutationEntity>

    /** Inserts or replaces the stored mutation for its key. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(mutation: E2eMessageMutationEntity)
}
