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
import androidx.room.Transaction
import com.relay.sms.data.local.db.entity.ConversationBuiltinCategoryCrossRef
import com.relay.sms.data.local.db.entity.ConversationCategoryCrossRef
import com.relay.sms.data.local.db.entity.CustomCategoryEntity

/**
 * Round 67 item 14 — the linked tablet's mirror-replace for the
 * hub's custom-category state. Split out of [CustomCategoryDao]
 * so that DAO stays under Detekt's TooManyFunctions interface
 * threshold (20): the mirror replace is a wholesale snapshot
 * operation, while [CustomCategoryDao] is the phone's own
 * category CRUD + assignment API. Only the client sync engine
 * ([com.relay.sms.sync.client.ClientSyncEngine]) uses this DAO.
 */
@Dao
interface CustomCategorySyncDao {

    /**
     * The linked tablet mirrors the hub's full custom-category
     * state into its own category tables, so its conversation
     * list renders the same tabs + assignments as the phone's
     * (the same mirror rule as the conversation snapshot prune:
     * the hub is the source of truth, the replace is wholesale).
     * One transaction: a category deleted on the hub never leaves
     * a stale tab, and a conversation unassigned on the hub never
     * keeps a stale row. The hub's category ids land verbatim as
     * the local ids (they are just keys); the caller resolves hub
     * conversation ids to local rows first.
     */
    @Transaction
    suspend fun replaceSynced(
        categories: List<CustomCategoryEntity>,
        customRefs: List<ConversationCategoryCrossRef>,
        builtinRefs: List<ConversationBuiltinCategoryCrossRef>,
    ) {
        deleteAllCategories()
        deleteAllCrossRefs()
        deleteAllBuiltinCrossRefs()
        insertAllCategories(categories)
        insertAllCrossRefs(customRefs)
        insertAllBuiltinCrossRefs(builtinRefs)
    }

    @Query("DELETE FROM custom_categories")
    suspend fun deleteAllCategories()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllCategories(categories: List<CustomCategoryEntity>)

    @Query("DELETE FROM conversation_category_cross_ref")
    suspend fun deleteAllCrossRefs()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllCrossRefs(crossRefs: List<ConversationCategoryCrossRef>)

    @Query("DELETE FROM conversation_builtin_category_cross_ref")
    suspend fun deleteAllBuiltinCrossRefs()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllBuiltinCrossRefs(
        crossRefs: List<ConversationBuiltinCategoryCrossRef>,
    )
}
