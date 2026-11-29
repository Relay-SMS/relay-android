/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.repository

import com.relay.sms.domain.categories.CustomCategory
import kotlinx.coroutines.flow.Flow

/**
 * Round 64 — the custom-category store (user-created categories +
 * their conversation assignments).
 *
 * The implementation is
 * [com.relay.sms.data.categories.CustomCategoryRepositoryImpl]. The
 * assignment is many-to-many: a conversation can sit in several custom
 * categories at once, and deleting a category only unassigns its
 * conversations — it never deletes them.
 */
interface CustomCategoryRepository {

    /** Every custom category, in the user's order. */
    fun observeAll(): Flow<List<CustomCategory>>

    /**
     * Every assignment as a map from custom category id to the
     * conversation ids assigned to it. The list's tab row and the
     * per-category actions read this (a category with no assigned
     * conversation gets no tab, like the built-in rule).
     */
    fun observeAllAssignments(): Flow<Map<Long, List<Long>>>

    /** The custom category ids one conversation is assigned to. */
    fun observeCategoryIdsForConversation(conversationId: Long): Flow<List<Long>>

    /** Creates a category (appended at the end of the user's order) and returns its id. */
    suspend fun create(name: String, colorArgb: Int?): Long

    /** Renames a category (and optionally re-colours it). */
    suspend fun rename(id: Long, name: String, colorArgb: Int?)

    /** Moves a category one step up (`up = true`) or down in the user's order. */
    suspend fun move(id: Long, up: Boolean)

    /** Deletes a category; its conversations are unassigned, never deleted. */
    suspend fun delete(id: Long)

    /** Replaces one conversation's assignments wholesale. */
    suspend fun setAssignments(conversationId: Long, categoryIds: List<Long>)

    /** Assigns one conversation to one custom category. */
    suspend fun assign(conversationId: Long, categoryId: Long)

    /** Removes one conversation from one custom category. */
    suspend fun unassign(conversationId: Long, categoryId: Long)

    /**
     * Round 64 — the paid gate's hook point. The license check goes
     * here when the paid tier ships; until then it always returns
     * `true` (custom categories are free while the gate is decided).
     * The three call sites are: creating a category, assigning a
     * conversation, and opening the categories management screen.
     */
    fun isCustomCategoriesAllowed(): Boolean
}
