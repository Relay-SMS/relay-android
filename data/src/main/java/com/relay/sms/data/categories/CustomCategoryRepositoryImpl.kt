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
import com.relay.sms.data.local.db.dao.CustomFilterRuleDao
import com.relay.sms.data.local.db.entity.CustomCategoryEntity
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.repository.CustomCategoryRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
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
 * The paid gate ([isCustomCategoriesAllowed]) reads the live
 * entitlement: organizing ANY category (built-in or custom) and
 * smart-filter rules are Relay Pro (Kristin 2026-12-14); the
 * built-in tabs themselves stay free. Existing categories and
 * assignments keep showing and filtering when Pro lapses — only
 * organizing is gated, so nothing is lost.
 */
@Singleton
class CustomCategoryRepositoryImpl @Inject constructor(
    private val database: AppDatabase,
    private val dao: CustomCategoryDao,
    private val filterRuleDao: CustomFilterRuleDao,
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

    override suspend fun reorder(ids: List<Long>) {
        database.withTransaction {
            val ordered = dao.observeAllOrdered()
            val byId = ordered.associateBy { it.id }
            val named = ids.distinct().mapNotNull { byId[it] }
            val rest = ordered.filter { it.id !in ids }
            (named + rest).forEachIndexed { index, entity ->
                if (entity.sortOrder != index) {
                    dao.update(entity.copy(sortOrder = index))
                }
            }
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

    // -- Relay Pro: custom filter rules -----------------------------

    override fun observeFilterRules(): Flow<List<CustomFilterRule>> =
        filterRuleDao.observeAll()
            .map { rows -> rows.mapNotNull { it.toRuleOrNull() } }
            .flowOn(io)

    override suspend fun createFilterRule(rule: CustomFilterRule): Long = withContext(io) {
        val nextOrder = (filterRuleDao.maxSortOrder() ?: -1) + 1
        filterRuleDao.insert(rule.toEntity(sortOrder = nextOrder).copy(id = 0))
    }

    override suspend fun updateFilterRule(rule: CustomFilterRule) = withContext(io) {
        // Keep the creation order: an edit never re-prioritises a rule.
        val existingOrder = filterRuleDao.findById(rule.id)?.sortOrder ?: 0
        filterRuleDao.update(rule.toEntity(sortOrder = existingOrder))
    }

    override suspend fun deleteFilterRule(id: Long) = withContext(io) {
        filterRuleDao.deleteById(id)
    }

    override suspend fun replaceFilterRules(rules: List<CustomFilterRule>) = withContext(io) {
        filterRuleDao.replaceAll(
            rules.mapIndexed { index, rule -> rule.toEntity(sortOrder = index) },
        )
    }

    override fun isCustomCategoriesAllowed(): Boolean = ProEntitlement.isPro
}

private fun CustomCategoryEntity.toDomain(): CustomCategory =
    CustomCategory(id = id, name = name, sortOrder = sortOrder, colorArgb = colorArgb)
