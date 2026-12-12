/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.repository

import com.relay.sms.domain.categories.CustomFilterRule
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Relay Pro — the custom filter-rule store. Split out of
 * [CustomCategoryRepository] (Detekt's interface function cap,
 * the same reason the sync DAO split): rules are their own CRUD
 * plus the wholesale replace the sync mirror uses. The category
 * repository extends this, so every existing caller reaches the
 * rules through the one store it already holds.
 */
interface CustomFilterRuleRepository {

    /**
     * Every filter rule, in creation order (the order rules are
     * tried in — first match wins). The default is empty (test
     * fakes); the real store reads the rules table.
     */
    fun observeFilterRules(): Flow<List<CustomFilterRule>> = flowOf(emptyList())

    /** Creates a rule (appended last) and returns its id, or -1 when unsupported. */
    suspend fun createFilterRule(rule: CustomFilterRule): Long = -1L

    /** Replaces one rule's condition / target / enabled flag wholesale. */
    suspend fun updateFilterRule(rule: CustomFilterRule) = Unit

    /** Deletes one rule; conversations it filed fall back to the classifier. */
    suspend fun deleteFilterRule(id: Long) = Unit

    /**
     * Replaces the whole rule set (the hub applying a linked
     * device's `set_custom_filter_rules`, and the tablet mirroring
     * the hub's `custom_categories` frame). Ids ride along: the
     * hub's ids are the keys every device renders.
     */
    suspend fun replaceFilterRules(rules: List<CustomFilterRule>) = Unit
}
