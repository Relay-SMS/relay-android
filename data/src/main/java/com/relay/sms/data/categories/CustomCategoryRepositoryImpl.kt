/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.categories

import androidx.room.withTransaction
import com.relay.sms.data.local.db.AppDatabase
import com.relay.sms.data.local.db.dao.CustomCategoryDao
import com.relay.sms.data.local.db.entity.CustomCategoryEntity
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.repository.CustomCategoryRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 64 — the [CustomCategoryRepository] implementation.
 *
 * The single write path for custom categories: every create / rename /
 * reorder / delete / assignment goes through here, so the sort-order
 * maintenance (append at the end, swap with the neighbour on move)
 * and the assignment replacement stay atomic. The sort order is a
 * dense 0-based position, maintained by swapping neighbours — a delete
 * leaves a gap, which is harmless (the order is what matters, not the
 * density), and a create always appends after the current max.
 *
 * Custom categories are phone-only in v1: no sync frame carries them
 * (the classifier categories do not sync either), and the paid gate is
 * not implemented — [isCustomCategoriesAllowed] stays open until the
 * paid tier ships.
 */
@Singleton
class CustomCategoryRepositoryImpl @Inject constructor(
    private val database: AppDatabase,
    private val dao: CustomCategoryDao,
    @IoDispatcher private val io: CoroutineDispatcher,
) : CustomCategoryRepository {

    override fun observeAll(): Flow<List<CustomCategory>> =
        dao.observeAll().map { rows -> rows.map { it.toDomain() } }.flowOn(io)

    override fun observeAllAssignments(): Flow<Map<Long, List<Long>>> =
        dao.observeAllCrossRefs()
            .map { refs ->
                refs.groupBy({ it.customCategoryId }, { it.conversationId })
            }
            .flowOn(io)

    override fun observeCategoryIdsForConversation(conversationId: Long): Flow<List<Long>> =
        dao.observeCategoryIdsForConversation(conversationId).flowOn(io)

    /** Round 72 — one suspend query; the DAO method already exists. */
    override suspend fun conversationIdsForCategory(categoryId: Long): List<Long> =
        dao.conversationIdsForCategory(categoryId)

    override fun observeAllBuiltinAssignments(): Flow<Map<Long, Set<MessageCategory>>> =
        dao.observeAllBuiltinCrossRefs()
            .map { refs ->
                refs.groupBy(
                    { it.conversationId },
                    { runCatching { MessageCategory.valueOf(it.builtinCategory) }.getOrNull() },
                ).mapValues { (_, categories) -> categories.filterNotNull().toSet() }
                    .filterValues { it.isNotEmpty() }
            }
            .flowOn(io)

    override fun observeBuiltinAssignmentsForConversation(
        conversationId: Long,
    ): Flow<Set<MessageCategory>> =
        dao.observeBuiltinCategoriesForConversation(conversationId)
            .map { names ->
                names.mapNotNull {
                    runCatching { MessageCategory.valueOf(it) }.getOrNull()
                }.toSet()
            }
            .flowOn(io)

    override suspend fun setExplicitAssignment(
        conversationId: Long,
        builtinCategories: Set<MessageCategory>,
        customCategoryIds: List<Long>,
    ) {
        database.withTransaction {
            dao.setBuiltinAssignments(
                conversationId,
                builtinCategories.map { it.name },
            )
            dao.setAssignments(conversationId, customCategoryIds)
        }
    }

    override suspend fun create(name: String, colorArgb: Int?): Long {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Custom category name must not be blank" }
        return database.withTransaction {
            val nextOrder = (dao.maxSortOrder() ?: -1) + 1
            dao.insert(
                CustomCategoryEntity(name = trimmed, sortOrder = nextOrder, colorArgb = colorArgb),
            )
        }
    }

    override suspend fun rename(id: Long, name: String, colorArgb: Int?) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Custom category name must not be blank" }
        val current = dao.findById(id) ?: return
        dao.update(current.copy(name = trimmed, colorArgb = colorArgb))
    }

    override suspend fun move(id: Long, up: Boolean) {
        database.withTransaction {
            val ordered = dao.observeAllOrdered()
            val index = ordered.indexOfFirst { it.id == id }
            if (index < 0) return@withTransaction
            val neighbour = if (up) index - 1 else index + 1
            if (neighbour !in ordered.indices) return@withTransaction
            val current = ordered[index]
            val other = ordered[neighbour]
            dao.update(current.copy(sortOrder = other.sortOrder))
            dao.update(other.copy(sortOrder = current.sortOrder))
        }
    }

    override suspend fun delete(id: Long) {
        // The cross-refs cascade (see
        // `ConversationCategoryCrossRef`): the conversations are
        // unassigned, never deleted.
        dao.deleteById(id)
    }

    override suspend fun setAssignments(conversationId: Long, categoryIds: List<Long>) {
        dao.setAssignments(conversationId, categoryIds)
    }

    override suspend fun assign(conversationId: Long, categoryId: Long) {
        dao.insertCrossRef(
            com.relay.sms.data.local.db.entity.ConversationCategoryCrossRef(
                conversationId,
                categoryId,
            ),
        )
    }

    override suspend fun unassign(conversationId: Long, categoryId: Long) {
        dao.deleteCrossRef(conversationId, categoryId)
    }

    override fun isCustomCategoriesAllowed(): Boolean = true
}

private fun CustomCategoryEntity.toDomain(): CustomCategory =
    CustomCategory(id = id, name = name, sortOrder = sortOrder, colorArgb = colorArgb)
