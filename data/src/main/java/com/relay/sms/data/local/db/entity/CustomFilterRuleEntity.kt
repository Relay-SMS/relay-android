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
import androidx.room.PrimaryKey

/**
 * Relay Pro (schema v48) — one user filter rule: conversations
 * matching [matchType] / [matchValue] file into the target category
 * instead of the classifier's. Exactly one of [targetBuiltin]
 * (a [com.relay.sms.domain.categories.MessageCategory] name) and
 * [targetCustomId] is set. [sortOrder] is creation order — the
 * order rules are tried in, first match wins. Deleting the target
 * custom category does not cascade here: the rule is skipped at
 * apply time (its target is unknown) and stays visible in the
 * management screen so the user can retarget or delete it.
 */
@Entity(
    tableName = "custom_filter_rules",
    indices = [
        Index(value = ["sort_order"]),
    ],
)
data class CustomFilterRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** `sender` / `keyword` / `category` — see CustomFilterRule.MatchType. */
    @ColumnInfo(name = "match_type") val matchType: String,
    @ColumnInfo(name = "match_value") val matchValue: String,
    /** Built-in target category name, or null when the target is custom. */
    @ColumnInfo(name = "target_builtin") val targetBuiltin: String? = null,
    /** Custom target category id, or null when the target is built-in. */
    @ColumnInfo(name = "target_custom_id") val targetCustomId: Long? = null,
    @ColumnInfo(name = "enabled") val enabled: Boolean = true,
    /** Optional user label (schema v49; desktop-authored rules carry one). */
    @ColumnInfo(name = "name") val name: String? = null,
    /** Creation order; rules are tried in this order, first match wins. */
    @ColumnInfo(name = "sort_order") val sortOrder: Int = 0,
)
