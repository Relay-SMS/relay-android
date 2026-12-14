/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.repository

import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory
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
interface CustomCategoryRepository : CustomFilterRuleRepository {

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

    /**
     * Round 72 — the conversation ids assigned to one custom category,
     * read from the cross-ref table at call time (one suspend query).
     * The management screen's delete-all resolves its ids through
     * this instead of a UI-state map, so it cannot silently no-op
     * on a never-collected flow (round 71 diagnosis).
     */
    suspend fun conversationIdsForCategory(categoryId: Long): List<Long>

    /**
     * Round 67 — every EXPLICIT built-in assignment, as a map from
     * conversation id to the built-in categories the user assigned
     * it to. The twin of [observeAllAssignments] for the enum side:
     * a conversation with rows here (or in the custom cross-ref)
     * has an explicit assignment and shows ONLY in its assigned
     * categories — the classifier-derived category is ignored.
     * Unknown stored names are dropped.
     */
    fun observeAllBuiltinAssignments(): Flow<Map<Long, Set<MessageCategory>>>

    /** Round 67 — the built-in categories one conversation is explicitly assigned to. */
    fun observeBuiltinAssignmentsForConversation(
        conversationId: Long,
    ): Flow<Set<MessageCategory>>

    /**
     * Round 67 — replaces one conversation's EXPLICIT assignment
     * wholesale, both halves at once: the built-in categories and
     * the custom category ids, in a single transaction. An empty
     * [builtinCategories] AND an empty [customCategoryIds] clears
     * the explicit assignment entirely — the conversation falls
     * back to its classifier category. Saving exactly the
     * classifier category is harmless: the stored rows simply
     * restate what the classifier would have derived.
     */
    suspend fun setExplicitAssignment(
        conversationId: Long,
        builtinCategories: Set<MessageCategory>,
        customCategoryIds: List<Long>,
    )

    /** Creates a category (appended at the end of the user's order) and returns its id. */
    suspend fun create(name: String, colorArgb: Int?): Long

    /** Renames a category (and optionally re-colours it). */
    suspend fun rename(id: Long, name: String, colorArgb: Int?)

    /** Moves a category one step up (`up = true`) or down in the user's order. */
    suspend fun move(id: Long, up: Boolean)

    /**
     * Categories overhaul — rewrites the custom categories' sort
     * orders to match [ids] (the drag-reorder drop, and a linked
     * device's `set_custom_categories`): dense positions in list
     * order; ids the store does not know are skipped, categories
     * missing from [ids] keep their relative order after them.
     */
    suspend fun reorder(ids: List<Long>)

    /** Deletes a category; its conversations are unassigned, never deleted. */
    suspend fun delete(id: Long)

    /** Replaces one conversation's assignments wholesale. */
    suspend fun setAssignments(conversationId: Long, categoryIds: List<Long>)

    /** Assigns one conversation to one custom category. */
    suspend fun assign(conversationId: Long, categoryId: Long)

    /** Removes one conversation from one custom category. */
    suspend fun unassign(conversationId: Long, categoryId: Long)

    /**
     * The paid gate: organizing any category (built-in or custom)
     * and authoring smart-filter rules are Relay Pro (Kristin
     * 2026-12-14), so this returns the live entitlement. Call
     * sites check it before every organizing write; viewing,
     * selecting tabs, mute, mark-all-read, delete-all and the
     * master Show-categories toggle never check it. Existing
     * categories keep showing and filtering either way.
     */
    fun isCustomCategoriesAllowed(): Boolean
}
