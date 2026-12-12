/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.categories.MessageClassifier
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.Note

/**
 * Round 67 — the built-in categories a conversation EFFECTIVELY
 * belongs to. With no explicit assignment (no rows for this
 * conversation in either the built-in or the custom cross-ref) it
 * is the single classifier category, as before. With an explicit
 * assignment it is exactly the explicitly assigned built-ins — which
 * may be empty (assigned to custom categories only) or several
 * (assigned to OTP and Transactions at once). The classifier is
 * ignored either way: a conversation moved from Personal to a custom
 * "test" no longer shows in Personal too.
 *
 * [explicitBuiltins] maps conversation id → explicitly assigned
 * built-ins; [explicitCustomIds] is the set of conversation ids
 * holding at least one custom cross-ref row.
 */
internal fun effectiveBuiltinCategories(
    conversation: Conversation,
    explicitBuiltins: Map<Long, Set<MessageCategory>>,
    explicitCustomIds: Set<Long>,
): Set<MessageCategory> {
    val assignedBuiltins = explicitBuiltins[conversation.id].orEmpty()
    val hasExplicit = assignedBuiltins.isNotEmpty() || conversation.id in explicitCustomIds
    return if (hasExplicit) {
        assignedBuiltins
    } else {
        setOf(MessageClassifier.classifyConversation(conversation))
    }
}

/**
 * Round 67 — the conversation ids per EFFECTIVE built-in category,
 * from the search-filtered list (BEFORE the category filter, so
 * every tab's ids are present whatever is selected). A conversation
 * explicitly assigned to two built-ins counts in both; one assigned
 * only to a custom category counts in none. The map drives the tabs'
 * unread sums and the sheet actions' targets.
 */
internal fun effectiveBuiltinCategoryMap(
    matched: List<Conversation>,
    explicitBuiltins: Map<Long, Set<MessageCategory>>,
    explicitCustomIds: Set<Long>,
): Map<MessageCategory, List<Long>> {
    val map = LinkedHashMap<MessageCategory, MutableList<Long>>()
    for (conversation in matched) {
        for (category in effectiveBuiltinCategories(
            conversation,
            explicitBuiltins,
            explicitCustomIds,
        )) {
            map.getOrPut(category) { ArrayList() } += conversation.id
        }
    }
    return map
}

/**
 * Round 64 — the stored custom tab stays effective only while its
 * category still exists AND still holds at least one conversation
 * (the same staleness rule as [effectiveSelectedCategory] for the
 * built-in tabs: a category that emptied out, or was deleted, falls
 * back to All). [assignments] maps custom category id → conversation
 * ids; [categories] is the user's ordered category list.
 */
internal fun effectiveSelectedCustomCategory(
    selectedId: Long?,
    categories: List<CustomCategory>,
    assignments: Map<Long, List<Long>>,
    noteCustomCategoryIds: Set<Long> = emptySet(),
): Long? {
    if (selectedId == null) return null
    val exists = categories.any { it.id == selectedId }
    val hasAny = assignments[selectedId].orEmpty().isNotEmpty() ||
        selectedId in noteCustomCategoryIds
    return if (exists && hasAny) selectedId else null
}

/**
 * Round 64 — the conversation ids per custom category, from the same
 * search-filtered list the tabs are built from (BEFORE the category
 * filter, so every tab's ids are present whatever is selected). Pure,
 * so the sheet's action targets are unit-testable without a ViewModel
 * harness. The ids are restricted to the conversations in [matched]:
 * an archived conversation never lands in a tab's action set (the
 * list only ever shows one archive view at a time). Categories with no
 * conversation in [matched] are absent.
 */
internal fun customCategoryConversationIds(
    matched: List<Conversation>,
    assignments: Map<Long, List<Long>>,
): Map<Long, List<Long>> {
    if (matched.isEmpty() || assignments.isEmpty()) return emptyMap()
    val present = matched.mapTo(HashSet(matched.size)) { it.id }
    return assignments.mapValues { (_, ids) -> ids.filter { it in present } }
        .filterValues { it.isNotEmpty() }
}

/**
 * Round 64 — the visible conversations when a custom tab is selected:
 * exactly the conversations assigned to that category, in the list's
 * existing order (each category keeps its encounter order in
 * [matched]). Round 67 — the custom tab is still an additional view,
 * but the explicit assignment behind it now also removes the
 * conversation from its classifier tab (see
 * [effectiveBuiltinCategories]): assigning to "test" no longer
 * leaves the conversation in Personal as well.
 */
internal fun applyCustomCategoryFilter(
    matched: List<Conversation>,
    selectedCustomId: Long?,
    assignments: Map<Long, List<Long>>,
): List<Conversation> {
    if (selectedCustomId == null) return matched
    val ids = assignments[selectedCustomId].orEmpty().toSet()
    return matched.filter { it.id in ids }
}

/**
 * Round 64 — the custom tabs: one per custom category holding at
 * least one conversation in [matched], in the user's sort order (the
 * same empty-category rule as [buildCategoryTabs]: a brand-new
 * category appears in the management screen first, and in the row
 * once it has a conversation). The unread count sums the assigned
 * conversations' unread; [mutedIds] is the persisted
 * `mutedCustomCategoryIds` set.
 */
internal fun buildCustomCategoryTabs(
    categories: List<CustomCategory>,
    categoryConversationIds: Map<Long, List<Long>>,
    matched: List<Conversation>,
    mutedIds: Set<Long>,
    noteCustomCategoryIds: Set<Long> = emptySet(),
): List<CustomCategoryTab> {
    if (categories.isEmpty()) return emptyList()
    if (categoryConversationIds.isEmpty() && noteCustomCategoryIds.isEmpty()) {
        return emptyList()
    }
    val byId = matched.associateBy { it.id }
    return categories.mapNotNull { category ->
        val ids = categoryConversationIds[category.id].orEmpty()
        // A category holding only notes still gets its tab.
        if (ids.isEmpty() && category.id !in noteCustomCategoryIds) return@mapNotNull null
        CustomCategoryTab(
            id = category.id,
            name = category.name,
            colorArgb = category.colorArgb,
            unreadCount = ids.sumOf { byId[it]?.unreadCount ?: 0 },
            muted = category.id in mutedIds,
        )
    }
}

/**
 * Categories overhaul — the selected category's view rules over
 * its conversations: excluded chats are kept out (handled by
 * the tab builders), [onlyUnread] shows only chats with unread
 * messages, and [includeMuted] off hides muted chats. Pure, so
 * the rules are unit-testable without a ViewModel.
 */
internal fun applyCategoryViewRules(
    conversations: List<Conversation>,
    onlyUnread: Boolean,
    includeMuted: Boolean,
): List<Conversation> = conversations.filter { conversation ->
    (!onlyUnread || conversation.unreadCount > 0) &&
        (includeMuted || !conversation.muted)
}

/**
 * Note category/Vault — the built-in category a note effectively
 * belongs to: its explicit built-in, or Personal when it has no
 * category at all (notes have always lived in Personal). Null when
 * the note sits in a CUSTOM category: like a conversation assigned
 * only to customs, it shows in no built-in tab.
 */
internal fun noteEffectiveBuiltinCategory(note: Note): MessageCategory? =
    if (note.customCategoryId != null) null else note.category ?: MessageCategory.PERSONAL

/**
 * Note category/Vault — whether [note] shows under the current tab
 * selection: All (both null) shows every non-vault note; a custom
 * tab shows exactly its notes; a built-in tab shows the notes whose
 * effective built-in it is. Vault notes never show in the main list.
 */
internal fun noteVisibleInSelection(
    note: Note,
    selected: MessageCategory?,
    selectedCustomCategoryId: Long?,
): Boolean = when {
    note.inVault -> false
    selectedCustomCategoryId != null -> note.customCategoryId == selectedCustomCategoryId
    selected == null -> true
    else -> noteEffectiveBuiltinCategory(note) == selected
}
