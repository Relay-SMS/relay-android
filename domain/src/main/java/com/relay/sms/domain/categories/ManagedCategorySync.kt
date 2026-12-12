/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.categories

/**
 * Categories overhaul — one category of the whole managed set a
 * linked tablet sends the hub (`set_custom_categories`, the
 * desktop contract): built-ins and customs together in pill
 * order. [builtin] is set for a built-in (its [name] is the
 * display name, or the default English label when unrenamed);
 * [customId] is the hub id for a known custom, or null with
 * [clientId] for one created on this device. [includedIds] /
 * [excludedIds] are hub conversation ids on the wire — the
 * tablet translates its local ids before sending.
 */
data class ManagedCategorySync(
    val builtin: MessageCategory?,
    val customId: Long?,
    val clientId: String?,
    val name: String,
    val colorArgb: Int?,
    val onlyUnread: Boolean,
    val includeMuted: Boolean,
    val muted: Boolean,
    val includedIds: List<Long>,
    val excludedIds: List<Long>,
)
