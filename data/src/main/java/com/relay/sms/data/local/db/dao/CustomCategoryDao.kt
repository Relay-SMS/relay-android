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
import androidx.room.Update
import com.relay.sms.data.local.db.entity.ConversationCategoryCrossRef
import com.relay.sms.data.local.db.entity.CustomCategoryEntity
import kotlinx.coroutines.flow.Flow

/**
 * DAO for [CustomCategoryEntity] and its [ConversationCategoryCrossRef]
 * assignments. All category writes go through
 * [com.relay.sms.data.categories.CustomCategoryRepositoryImpl] — never
 * call this DAO from the UI layer directly (the sort-order maintenance
 * and the assignment replacement live in the repository).
 */
@Dao
interface CustomCategoryDao {

    /** Every custom category, in the user's order. */
    @Query("SELECT * FROM custom_categories ORDER BY sort_order ASC, id ASC")
    fun observeAll(): Flow<List<CustomCategoryEntity>>

    /** One-shot ordered snapshot, for the reorder swap in the repository. */
    @Query("SELECT * FROM custom_categories ORDER BY sort_order ASC, id ASC")
    suspend fun observeAllOrdered(): List<CustomCategoryEntity>

    @Query("SELECT * FROM custom_categories WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): CustomCategoryEntity?

    /** The highest sort order in use, or null while no category exists. */
    @Query("SELECT MAX(sort_order) FROM custom_categories")
    suspend fun maxSortOrder(): Int?

    @Insert
    suspend fun insert(category: CustomCategoryEntity): Long

    @Update
    suspend fun update(category: CustomCategoryEntity)

    @Query("DELETE FROM custom_categories WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** Every assignment row, for the list's tab/filter computation. */
    @Query("SELECT * FROM conversation_category_cross_ref")
    fun observeAllCrossRefs(): Flow<List<ConversationCategoryCrossRef>>

    /** The custom category ids one conversation is assigned to. */
    @Query(
        "SELECT custom_category_id FROM conversation_category_cross_ref " +
            "WHERE conversation_id = :conversationId",
    )
    fun observeCategoryIdsForConversation(conversationId: Long): Flow<List<Long>>

    /** The conversation ids assigned to one custom category. */
    @Query(
        "SELECT conversation_id FROM conversation_category_cross_ref " +
            "WHERE custom_category_id = :categoryId",
    )
    suspend fun conversationIdsForCategory(categoryId: Long): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCrossRef(crossRef: ConversationCategoryCrossRef)

    @Query(
        "DELETE FROM conversation_category_cross_ref " +
            "WHERE conversation_id = :conversationId AND custom_category_id = :categoryId",
    )
    suspend fun deleteCrossRef(conversationId: Long, categoryId: Long)

    @Query(
        "DELETE FROM conversation_category_cross_ref WHERE conversation_id = :conversationId",
    )
    suspend fun deleteCrossRefsForConversation(conversationId: Long)

    /**
     * Replaces one conversation's assignments wholesale: the old rows
     * go, the new ones land, in a single transaction — so the tab row
     * never observes a half-assigned conversation.
     */
    @Transaction
    suspend fun setAssignments(conversationId: Long, categoryIds: List<Long>) {
        deleteCrossRefsForConversation(conversationId)
        for (categoryId in categoryIds) {
            insertCrossRef(ConversationCategoryCrossRef(conversationId, categoryId))
        }
    }
}
