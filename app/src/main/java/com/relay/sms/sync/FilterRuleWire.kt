/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory

/**
 * Relay Pro — the `filter_rules` wire alphabet, shared by the hub
 * (building `custom_categories`, validating
 * `set_custom_filter_rules`) and the tablet (mirroring the frame,
 * sending its edits back). One conversion in one place, so the
 * two ends can never drift: a rule the tablet sends is a rule the
 * hub reads back identically.
 *
 * Target keys reuse the assignment alphabet: `"builtin:<wire>"`
 * (`personal` / `otp` / `promotional` / `transactions` / `other`)
 * or `"custom:<hub category id>"`. A `category` rule's match
 * value is a built-in wire key. Anything outside the alphabet
 * parses to null — refused or dropped, never a crash.
 */

/** One rule as it crosses the link. */
fun CustomFilterRule.toSyncedFilterRule(): SyncProtocol.SyncedFilterRule =
    SyncProtocol.SyncedFilterRule(
        id = id.toString(),
        matchType = matchType.wireValue,
        matchValue = matchValue,
        target = targetBuiltin?.let { "builtin:${it.wireKey}" }
            ?: "custom:${targetCustomId ?: 0}",
        enabled = enabled,
        name = name,
    )

/**
 * One wire rule as a domain rule, or null when it is outside the
 * alphabet: unknown match type, blank or over-long value, a
 * `category` value that is not a built-in wire key, a malformed
 * target, or a custom target outside [knownCustomIds] (when
 * given). The id must be a positive decimal.
 */
fun SyncProtocol.SyncedFilterRule.toFilterRuleOrNull(
    knownCustomIds: Set<Long>? = null,
): CustomFilterRule? {
    val ruleId = id.toLongOrNull()?.takeIf { it > 0 }
    val type = CustomFilterRule.MatchType.fromWire(matchType)
    val value = matchValue.trim()
    val categoryValueValid = type != CustomFilterRule.MatchType.CATEGORY ||
        MessageCategory.fromWireKey(value) != null
    val valueValid = value.isNotEmpty() &&
        value.length <= CustomFilterRule.MAX_MATCH_VALUE_CHARS &&
        categoryValueValid
    val targetPair = parseFilterRuleTarget(target, knownCustomIds)
    return ruleId?.let { id ->
        type?.let { matchType ->
            targetPair?.takeIf { valueValid }?.let { pair ->
                CustomFilterRule(
                    id = id,
                    matchType = matchType,
                    matchValue = value,
                    targetBuiltin = pair.first,
                    targetCustomId = pair.second,
                    enabled = enabled,
                    name = name?.trim()?.takeIf {
                        it.isNotEmpty() && it.length <= CustomFilterRule.MAX_NAME_CHARS
                    },
                )
            }
        }
    }
}

/** The target key as (built-in, custom id), exactly one set, or null. */
private fun parseFilterRuleTarget(
    target: String,
    knownCustomIds: Set<Long>?,
): Pair<MessageCategory?, Long?>? = when {
    target.startsWith("builtin:") ->
        MessageCategory.fromWireKey(target.removePrefix("builtin:"))
            ?.let { it to null }
    target.startsWith("custom:") -> target.removePrefix("custom:")
        .toLongOrNull()
        ?.takeIf { it > 0 && (knownCustomIds == null || it in knownCustomIds) }
        ?.let { null to it }
    else -> null
}

/**
 * A whole wire rule set as domain rules, or null when ANY rule is
 * invalid, ids repeat, or the set is over the cap — the hub
 * applies a replacement whole or not at all, never partially.
 */
fun parseSyncedFilterRules(
    wire: List<SyncProtocol.SyncedFilterRule>,
    knownCustomIds: Set<Long>,
): List<CustomFilterRule>? {
    if (wire.size > CustomFilterRule.MAX_RULES) return null
    val rules = wire.map { it.toFilterRuleOrNull(knownCustomIds) ?: return null }
    if (rules.map { it.id }.distinct().size != rules.size) return null
    return rules
}

/** One rule in the desktop contract's canonical shape, at [sortOrder]. */
fun CustomFilterRule.toCustomFilterWire(sortOrder: Int): SyncProtocol.CustomFilterWire =
    SyncProtocol.CustomFilterWire(
        id = id.toString(),
        name = name,
        enabled = enabled,
        kind = matchType.wireValue,
        pattern = matchValue,
        targetCategoryKey = targetBuiltin?.let { "builtin:${it.wireKey}" }
            ?: "custom:${targetCustomId ?: 0}",
        sortOrder = sortOrder,
    )

/** The whole set as the `custom_filters` snapshot payload. */
fun List<CustomFilterRule>.toCustomFilters(): SyncProtocol.CustomFilters =
    SyncProtocol.CustomFilters(mapIndexed { index, rule -> rule.toCustomFilterWire(index) })

/**
 * A `set_custom_filters` set as domain rules, desktop-contract
 * semantics: malformed entries drop individually, duplicate ids
 * keep the last, the rest sort by `sort_order` (stable). A
 * desktop-minted non-numeric id gets a fresh hub id above every
 * numeric id in the set and in [existingIds]; a numeric id is
 * preserved. A `custom:<id>` target the hub no longer lists is
 * kept (matching skips it) so a rule is never lost because its
 * category was deleted on another device first; a bare built-in
 * name is accepted as its key. Null only when the surviving set
 * is over the cap.
 */
fun parseCustomFilterWires(
    wire: List<SyncProtocol.CustomFilterWire>,
    existingIds: Set<Long>,
): List<CustomFilterRule>? {
    val byId = LinkedHashMap<String, SyncProtocol.CustomFilterWire>()
    for (entry in wire) {
        if (entry.id.isNotBlank()) byId[entry.id] = entry
    }
    val ordered = byId.values.sortedBy { it.sortOrder }
    var nextId = maxOf(
        existingIds.maxOrNull() ?: 0L,
        ordered.mapNotNull { it.id.toLongOrNull() }.maxOrNull() ?: 0L,
    ) + 1
    val rules = ordered.mapNotNull { entry ->
        val type = CustomFilterRule.MatchType.fromWire(entry.kind.trim().lowercase())
        val pattern = entry.pattern.trim()
        val categoryPatternValid = type != CustomFilterRule.MatchType.CATEGORY ||
            MessageCategory.fromWireKey(pattern) != null
        val patternValid = pattern.isNotEmpty() &&
            pattern.length <= CustomFilterRule.MAX_MATCH_VALUE_CHARS &&
            categoryPatternValid
        val target = parseCanonicalTarget(entry.targetCategoryKey.trim())
        val name = entry.name?.trim()?.takeIf { it.isNotEmpty() }
        val nameValid = name == null || name.length <= CustomFilterRule.MAX_NAME_CHARS
        val valid = type != null && patternValid && target != null && nameValid
        if (!valid) {
            null
        } else {
            CustomFilterRule(
                id = entry.id.toLongOrNull()?.takeIf { it > 0 } ?: nextId++,
                matchType = type,
                matchValue = pattern,
                targetBuiltin = target.first,
                targetCustomId = target.second,
                enabled = entry.enabled,
                name = name,
            )
        }
    }
    return rules.takeIf { it.size <= CustomFilterRule.MAX_RULES }
}

/** A canonical target key (or bare built-in name) as (built-in, custom id). */
private fun parseCanonicalTarget(
    target: String,
): Pair<MessageCategory?, Long?>? = when {
    target.startsWith("builtin:") ->
        MessageCategory.fromWireKey(target.removePrefix("builtin:"))
            ?.let { it to null }
    target.startsWith("custom:") -> target.removePrefix("custom:")
        .toLongOrNull()
        ?.takeIf { it > 0 }
        ?.let { null to it }
    else -> MessageCategory.fromWireKey(target)?.let { it to null }
}

/**
 * Whether replacing [current] with [incoming] authors anything:
 * a rule whose id is new, or an existing rule changed in any way
 * other than being switched off. Authoring is Relay Pro;
 * deleting and switching off stay free after a lapse, so a set
 * that only removes rules or flips `enabled` true → false is not
 * authoring even while other rules stay enabled.
 */
fun filterSetAuthors(current: List<CustomFilterRule>, incoming: List<CustomFilterRule>): Boolean {
    val currentById = current.associateBy { it.id }
    return incoming.any { rule ->
        val existing = currentById[rule.id]
        existing == null ||
            rule.copy(enabled = existing.enabled) != existing ||
            (!existing.enabled && rule.enabled)
    }
}
