/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.annotation.StringRes
import com.relay.sms.R
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory

/**
 * Round 67 — one entry of the user's category order: a built-in
 * filter category or a user-created one. The order is ONE list
 * covering both kinds, persisted as storage keys in
 * `conversations.categoryOrder` (`builtin:NAME` / `custom:<id>`).
 * The tab row keeps its two groups (built-ins first, then customs)
 * but each group follows this order; the management screen shows
 * the single merged list.
 */
sealed interface CategoryManageKey {
    data class Builtin(val category: MessageCategory) : CategoryManageKey
    data class Custom(val id: Long) : CategoryManageKey

    /** The persisted form of this key (`builtin:NAME` / `custom:<id>`). */
    fun storageKey(): String = when (this) {
        is Builtin -> "builtin:${category.name}"
        is Custom -> "custom:$id"
    }
}

/** Parses a persisted order key; unknown shapes and names read as null. */
internal fun categoryManageKeyFromStorage(raw: String): CategoryManageKey? {
    val builtinPrefix = "builtin:"
    val customPrefix = "custom:"
    return when {
        raw.startsWith(builtinPrefix) -> {
            val name = raw.removePrefix(builtinPrefix)
            runCatching { MessageCategory.valueOf(name) }.getOrNull()
                ?.let { CategoryManageKey.Builtin(it) }
        }
        raw.startsWith(customPrefix) -> {
            raw.removePrefix(customPrefix).toLongOrNull()
                ?.let { CategoryManageKey.Custom(it) }
        }
        else -> null
    }
}

/**
 * Round 67 — the management screen's single list: the persisted keys
 * that still exist (built-ins always exist; a custom key drops when
 * its category was deleted), in the user's order, then the missing
 * ones appended — built-ins in enum order, customs in their stored
 * sort order. A fresh install (empty persisted list) therefore reads
 * as built-ins first, then customs, and the existing custom order is
 * preserved.
 */
internal fun mergeCategoryOrder(
    persistedKeys: List<String>,
    customCategories: List<CustomCategory>,
): List<CategoryManageKey> {
    val customById = customCategories.associateBy { it.id }
    val ordered = ArrayList<CategoryManageKey>(
        persistedKeys.size + MessageCategory.entries.size + customCategories.size,
    )
    val seen = HashSet<CategoryManageKey>()
    for (raw in persistedKeys) {
        categoryManageKeyFromStorage(raw)?.let { key ->
            if (key !is CategoryManageKey.Custom || key.id in customById) {
                if (seen.add(key)) ordered += key
            }
        }
    }
    for (category in MessageCategory.entries) {
        val key = CategoryManageKey.Builtin(category)
        if (seen.add(key)) ordered += key
    }
    for (custom in customCategories) {
        val key = CategoryManageKey.Custom(custom.id)
        if (seen.add(key)) ordered += key
    }
    return ordered
}

/**
 * Round 67 — the built-ins in the user's order (the persisted keys,
 * restricted to built-ins), with any missing built-in appended in
 * enum order. The tab row renders its built-in group in this order.
 */
internal fun orderedBuiltinCategories(
    persistedKeys: List<String>,
): List<MessageCategory> {
    val ordered = ArrayList<MessageCategory>(MessageCategory.entries.size)
    val seen = HashSet<MessageCategory>()
    for (raw in persistedKeys) {
        val key = categoryManageKeyFromStorage(raw)
        if (key is CategoryManageKey.Builtin && seen.add(key.category)) {
            ordered += key.category
        }
    }
    for (category in MessageCategory.entries) {
        if (seen.add(category)) ordered += category
    }
    return ordered
}

/**
 * Round 67 — the sub-text under a RENAMED built-in on the management
 * screen, saying what the category does, so a bad rename does not
 * leave the user guessing which is which. The classifier still files
 * by the enum — the rename is display-only.
 */
@StringRes
internal fun builtinCategoryDescriptionRes(category: MessageCategory): Int =
    when (category) {
        MessageCategory.PERSONAL -> R.string.category_personal_desc
        MessageCategory.OTP -> R.string.category_otp_desc
        MessageCategory.PROMOTIONAL -> R.string.category_promotional_desc
        MessageCategory.TRANSACTIONS -> R.string.category_transactions_desc
        MessageCategory.OTHER -> R.string.category_other_desc
    }
