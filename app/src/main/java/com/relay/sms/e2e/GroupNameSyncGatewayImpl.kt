/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.e2e.GroupNameSyncGateway
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettingsSource
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 71 — group name sync: the [GroupNameSyncGateway]
 * implementation. Loads the conversation, refuses anything
 * that is not a group (the rename UI is group-only, and a
 * 1:1 custom name has no group id to address), and fans the
 * rename out through [GroupNameSender] on the default SMS
 * subscription (the same subscription the thread's sends use —
 * `null`, the system default, when settings are unreadable).
 * Fail-soft throughout: a missing conversation, a dead
 * database, or a refused radio all come back `false` — the
 * local rename already landed, so the broadcast never fails
 * it.
 */
@Singleton
class GroupNameSyncGatewayImpl @Inject constructor(
    private val repo: ConversationRepository,
    private val settings: AppSettingsSource,
    private val sender: GroupNameSender,
) : GroupNameSyncGateway {

    override suspend fun broadcast(conversationId: Long, name: String?, updatedAtMs: Long): Boolean {
        val conversation = runCatching { repo.findById(conversationId) }.getOrNull() ?: return false
        if (!conversation.isGroup) return false
        val members = conversation.addresses.map { it.raw }
        if (members.isEmpty()) return false
        val subId = runCatching { settings.hydratedOrNull() }.getOrNull()?.sending?.defaultSubId
        return runCatching { sender.sendGroupName(members, subId, name, updatedAtMs) }
            .getOrDefault(false)
    }
}
