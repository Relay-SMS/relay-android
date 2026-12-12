/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.categories

import com.relay.sms.data.local.db.entity.CustomFilterRuleEntity
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory

/** Row -> rule, or null for a row this build cannot read (unknown type / no target). */
internal fun CustomFilterRuleEntity.toRuleOrNull(): CustomFilterRule? {
    val type = CustomFilterRule.MatchType.fromWire(matchType) ?: return null
    val builtin = targetBuiltin?.let { name ->
        MessageCategory.entries.firstOrNull { it.name == name }
    }
    if (builtin == null && targetCustomId == null) return null
    return CustomFilterRule(
        id = id,
        matchType = type,
        matchValue = matchValue,
        targetBuiltin = builtin,
        targetCustomId = targetCustomId,
        enabled = enabled,
        name = name,
    )
}

/** Rule -> row at [sortOrder] (creation order). */
internal fun CustomFilterRule.toEntity(sortOrder: Int): CustomFilterRuleEntity =
    CustomFilterRuleEntity(
        id = id,
        matchType = matchType.wireValue,
        matchValue = matchValue.trim(),
        targetBuiltin = targetBuiltin?.name,
        targetCustomId = targetCustomId,
        enabled = enabled,
        name = name?.trim()?.takeIf { it.isNotEmpty() },
        sortOrder = sortOrder,
    )
