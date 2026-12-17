/*
 * Copyright 2026 Relay Messaging. This file is proprietary to Relay
 * Messaging and is not licensed under the Apache License 2.0. See
 * LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import com.relay.sms.core.ext.blockKey
import com.relay.sms.core.ext.stripMmsAddressSuffix
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.categories.MessageClassifier
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.CustomCategoryRepository
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one category-mute decision for every notification that belongs
 * to a conversation: incoming SMS/MMS/groups/reactions, tablet relay
 * notifications, MMS/send failures, and Relay-activation notices.
 *
 * Effective membership governs, in list order:
 * 1. an explicit built-in/custom assignment (any muted membership
 *    silences; no muted membership means notify, even if this one
 *    body classifies into a muted category);
 * 2. otherwise the first matching Pro custom-filter rule;
 * 3. otherwise the fresh classifier category with sticky-category
 *    memory for a stranger 1:1.
 *
 * The old incoming path checked explicit custom assignments only and
 * then fell back to the classifier, so a conversation explicitly
 * filed under muted Promotional still notified whenever a plain
 * follow-up classified Personal.
 */
@Singleton
class CategoryMuteGate @Inject constructor(
    private val settings: SettingsRepository,
    private val customCategoryRepository: CustomCategoryRepository,
    private val conversationDao: ConversationDao,
) {

    suspend fun isMuted(
        conversation: ConversationEntity? = null,
        conversationId: Long? = null,
        address: String?,
        body: String?,
        senderName: String?,
        isContact: Boolean,
    ): Boolean = runCatching {
        val state = settings.hydratedOrNull() ?: return false
        val mutedBuiltins = state.conversations.mutedCategories
        val mutedCustoms = state.conversations.mutedCustomCategoryIds
        if (mutedBuiltins.isEmpty() && mutedCustoms.isEmpty()) return false

        val resolved = conversation
            ?: conversationId?.let { conversationDao.findById(it) }
            ?: resolveConversation(address)
        val explicitBuiltins = resolved?.let {
            customCategoryRepository.observeBuiltinAssignmentsForConversation(it.id).first().toSet()
        }.orEmpty()
        val explicitCustoms = resolved?.let {
            customCategoryRepository.observeCategoryIdsForConversation(it.id).first().toSet()
        }.orEmpty()

        val isGroup = resolved?.let {
            PhoneAddress.list(it.addressesCsv).size > 1
        } ?: false
        val classified = MessageClassifier.classify(body, address?.let(PhoneAddress::of), isContact, isGroup)
        val effective = MessageClassifier.effectiveCategory(
            stickyCategory = resolved?.stickyCategory,
            fresh = classified,
            isContact = isContact,
            isGroup = isGroup,
        )

        val filterDecision = if (
            explicitBuiltins.isEmpty() && explicitCustoms.isEmpty()
        ) {
            resolved?.let {
                filterRuleMuteDecision(
                    repo = customCategoryRepository,
                    conversationId = it.id,
                    senderAddress = address.orEmpty(),
                    senderName = senderName,
                    body = body,
                    classifierCategory = effective,
                    mutedBuiltins = mutedBuiltins,
                    mutedCustomIds = mutedCustoms,
                )
            }
        } else {
            null
        }

        categoryMuteDecision(
            explicitBuiltins = explicitBuiltins,
            explicitCustoms = explicitCustoms,
            filterDecision = filterDecision,
            classified = effective,
            mutedBuiltins = mutedBuiltins,
            mutedCustoms = mutedCustoms,
        )
    }.getOrElse {
        Timber.w(it, "Category mute gate failed; notification allowed")
        false
    }

    private suspend fun resolveConversation(address: String?): ConversationEntity? {
        val key = address
            ?.takeIf { it.isNotBlank() }
            ?.stripMmsAddressSuffix()
            ?.blockKey()
            ?: return null
        return conversationDao.snapshotOneToOneConversations().firstOrNull { conv ->
            PhoneAddress.list(conv.addressesCsv)
                .firstOrNull()
                ?.raw
                ?.stripMmsAddressSuffix()
                ?.blockKey() == key
        }
    }
}

/** Pure decision, separated so the precedence is unit-testable. */
internal fun categoryMuteDecision(
    explicitBuiltins: Set<MessageCategory>,
    explicitCustoms: Set<Long>,
    filterDecision: Boolean?,
    classified: MessageCategory,
    mutedBuiltins: Set<MessageCategory>,
    mutedCustoms: Set<Long>,
): Boolean {
    if (explicitBuiltins.isNotEmpty() || explicitCustoms.isNotEmpty()) {
        return explicitBuiltins.any { it in mutedBuiltins } ||
            explicitCustoms.any { it in mutedCustoms }
    }
    filterDecision?.let { return it }
    return classified in mutedBuiltins
}
