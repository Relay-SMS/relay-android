/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.domain.categories.MessageCategory

/**
 * Categories overhaul — the `set_custom_categories` wire
 * alphabet and its whole-set validation, shared by the hub
 * (applying a linked device's management set) and the tablet
 * (building the set it sends). Contract:
 * docs/category-manage-sync.md in relay-desktop.
 *
 * Two key alphabets meet here and must not drift: the WIRE key
 * (`builtin:<wire>` / `custom:<id>`, lowercase built-in) and the
 * phone's STORAGE key (`builtin:<NAME>` / `custom:<id>`, the
 * `conversations.categoryOrder` form). Conversions live in this
 * file only.
 */

/** The most categories one management set may carry. */
const val MAX_MANAGED_CATEGORIES: Int = 100

/** The longest category name a management set may carry. */
const val MAX_MANAGED_CATEGORY_NAME: Int = 50

/** A built-in's storage key (`builtin:NAME`). */
fun MessageCategory.categoryStorageKey(): String = "builtin:$name"

/** A custom category's storage key (`custom:<id>`). */
fun customCategoryStorageKey(id: Long): String = "custom:$id"

/** A storage key as its wire key, or null when malformed. */
fun categoryStorageKeyToWire(storageKey: String): String? = when {
    storageKey.startsWith("builtin:") -> runCatching {
        MessageCategory.valueOf(storageKey.removePrefix("builtin:"))
    }.getOrNull()?.let { "builtin:${it.wireKey}" }
    storageKey.startsWith("custom:") -> storageKey.removePrefix("custom:")
        .toLongOrNull()
        ?.takeIf { it > 0 }
        ?.let { "custom:$it" }
    else -> null
}

/** A wire key as its storage key, or null when malformed. */
fun categoryWireKeyToStorage(wireKey: String): String? = when {
    wireKey.startsWith("builtin:") ->
        MessageCategory.fromWireKey(wireKey.removePrefix("builtin:"))
            ?.categoryStorageKey()
    wireKey.startsWith("custom:") -> wireKey.removePrefix("custom:")
        .toLongOrNull()
        ?.takeIf { it > 0 }
        ?.let { customCategoryStorageKey(it) }
    else -> null
}

/**
 * The built-ins' default English labels — the desktop contract's
 * names. A management set carrying exactly this name for a
 * built-in means "not renamed": the hub clears any rename
 * override instead of freezing an English label over the
 * phone's localized default.
 */
fun MessageCategory.defaultEnglishLabel(): String = when (this) {
    MessageCategory.PERSONAL -> "Personal"
    MessageCategory.OTP -> "OTP"
    MessageCategory.PROMOTIONAL -> "Promotional"
    MessageCategory.TRANSACTIONS -> "Transactions"
    MessageCategory.OTHER -> "Other"
}

private val COLOR_HEX = Regex("^#[0-9A-Fa-f]{6}$")

/** One validated management entry, in pill order. */
sealed interface ManagedCategoryEntry {
    val name: String
    val colorArgb: Int?
    val onlyUnread: Boolean
    val includeMuted: Boolean
    val muted: Boolean
    val includedIds: List<Long>
    val excludedIds: List<Long>

    data class Builtin(
        val category: MessageCategory,
        override val name: String,
        override val colorArgb: Int?,
        override val onlyUnread: Boolean,
        override val includeMuted: Boolean,
        override val muted: Boolean,
        override val includedIds: List<Long>,
        override val excludedIds: List<Long>,
    ) : ManagedCategoryEntry

    data class Custom(
        /** The hub id, or null for a sender-created category. */
        val id: Long?,
        /** The sender's local id when [id] is null. */
        val clientId: String?,
        override val name: String,
        override val colorArgb: Int?,
        override val onlyUnread: Boolean,
        override val includeMuted: Boolean,
        override val muted: Boolean,
        override val includedIds: List<Long>,
        override val excludedIds: List<Long>,
    ) : ManagedCategoryEntry
}

private fun List<String>.toConversationIds(): List<Long>? {
    val ids = map { it.toLongOrNull()?.takeIf { id -> id > 0 } ?: return null }
    return ids.distinct()
}

private fun SyncProtocol.ManagedCategoryWire.toEntryOrNull(
    knownCustomIds: Set<Long>,
): ManagedCategoryEntry? {
    val trimmedName = name.trim()
    val included = includedConversationIds.toConversationIds()
    val excluded = excludedConversationIds.toConversationIds()
    // A chat cannot be both manually included and excluded.
    val valid = trimmedName.isNotEmpty() &&
        trimmedName.length <= MAX_MANAGED_CATEGORY_NAME &&
        (color == null || COLOR_HEX.matches(color)) &&
        included != null && excluded != null &&
        included.none { it in excluded }
    return if (!valid || included == null || excluded == null) {
        null
    } else {
        toEntry(trimmedName, included, excluded, knownCustomIds)
    }
}

private fun SyncProtocol.ManagedCategoryWire.toEntry(
    trimmedName: String,
    included: List<Long>,
    excluded: List<Long>,
    knownCustomIds: Set<Long>,
): ManagedCategoryEntry? {
    val argb = color.parseChatColorArgb()
    return when (kind) {
        "builtin" -> {
            val category = MessageCategory.fromWireKey(builtin)
                ?: MessageCategory.fromWireKey(key.removePrefix("builtin:"))
            category?.takeIf { key == "builtin:${it.wireKey}" }?.let {
                ManagedCategoryEntry.Builtin(
                    category = it,
                    name = trimmedName,
                    colorArgb = argb,
                    onlyUnread = onlyUnread,
                    includeMuted = includeMuted,
                    muted = muted,
                    includedIds = included,
                    excludedIds = excluded,
                )
            }
        }
        "custom" -> {
            val numericId = id?.toLongOrNull()?.takeIf { it > 0 }
            when {
                id != null && numericId == null -> null
                numericId != null && numericId !in knownCustomIds -> null
                numericId == null && clientId.isNullOrBlank() -> null
                else -> ManagedCategoryEntry.Custom(
                    id = numericId,
                    clientId = if (numericId == null) clientId else null,
                    name = trimmedName,
                    colorArgb = argb,
                    onlyUnread = onlyUnread,
                    includeMuted = includeMuted,
                    muted = muted,
                    includedIds = included,
                    excludedIds = excluded,
                )
            }
        }
        else -> null
    }
}

/**
 * A whole `set_custom_categories` set as validated entries in
 * pill (array) order, or null when ANY entry is malformed, a
 * built-in is missing or repeated (built-ins are never
 * deleted — a set without one is malformed, per the contract),
 * a custom id is unknown or repeated, or the set is over the
 * cap. The hub applies a set whole or not at all.
 */
fun parseManagedCategories(
    wire: List<SyncProtocol.ManagedCategoryWire>,
    knownCustomIds: Set<Long>,
): List<ManagedCategoryEntry>? {
    val entries = wire.takeIf { it.isNotEmpty() && it.size <= MAX_MANAGED_CATEGORIES }
        ?.map { it.toEntryOrNull(knownCustomIds) }
    val parsed = entries?.filterNotNull()
    val builtins = parsed?.filterIsInstance<ManagedCategoryEntry.Builtin>().orEmpty()
    val customs = parsed?.filterIsInstance<ManagedCategoryEntry.Custom>().orEmpty()
    val customIds = customs.mapNotNull { it.id }
    val clientIds = customs.mapNotNull { it.clientId }
    val valid = parsed != null && parsed.size == wire.size &&
        builtins.map { it.category }.toSet() == MessageCategory.entries.toSet() &&
        customIds.distinct().size == customIds.size &&
        clientIds.distinct().size == clientIds.size
    return if (valid) parsed else null
}
