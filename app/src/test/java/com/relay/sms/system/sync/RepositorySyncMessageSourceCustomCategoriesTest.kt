/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.CustomCategoryRepository
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.sender.DefaultSmsAppChecker
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.usecase.BlockNumberUseCase
import com.relay.sms.domain.usecase.DeleteScheduledMessageUseCase
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.RetrySendUseCase
import com.relay.sms.domain.usecase.ScheduleMessageUseCase
import com.relay.sms.domain.usecase.SendReactionUseCase
import com.relay.sms.domain.usecase.UnblockNumberUseCase
import com.relay.sms.sync.SyncMessageSource
import com.relay.sms.sync.SyncProtocol
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 67 item 14 — custom category sync: the glue's mapping
 * between the category tables and the `custom_categories` payload,
 * plus the `set_conversation_categories` write-back apply. The
 * categories ride in the user's order with `#RRGGBB` colours;
 * the assignments carry only conversations WITH an explicit
 * assignment, as the effective membership keys
 * (`builtin:<wire>` / `custom:<id>`) — the client renders them
 * verbatim and never re-derives the override. Rows naming a
 * deleted category or a conversation that no longer exists are
 * dropped, never sent. The write-back validates the whole set
 * before applying anything: a refused set leaves the stored
 * assignment untouched.
 */
class RepositorySyncMessageSourceCustomCategoriesTest {

    private val repository = mockk<ConversationRepository>()

    private val categoriesFlow = MutableStateFlow(
        listOf(
            CustomCategory(id = 7L, name = "Work", sortOrder = 1, colorArgb = null),
            CustomCategory(
                id = 12L,
                name = "Family",
                sortOrder = 0,
                colorArgb = 0xFF1E4FD8L.toInt(),
            ),
        ),
    )
    private val assignmentsFlow = MutableStateFlow(
        mapOf(
            12L to listOf(123L),
            7L to listOf(456L),
            // A deleted category's stale rows: dropped, never sent.
            99L to listOf(123L),
        ),
    )
    private val builtinAssignmentsFlow = MutableStateFlow(
        mapOf(
            123L to setOf(MessageCategory.OTP),
            // A conversation that no longer exists: dropped.
            999L to setOf(MessageCategory.PERSONAL),
        ),
    )

    private val categoryRepo = FakeCustomCategoryRepository(
        categoriesFlow = categoriesFlow,
        assignmentsFlow = assignmentsFlow,
        builtinAssignmentsFlow = builtinAssignmentsFlow,
    )

    private val settingsFake = FakeCustomCategoriesSettings()

    private val source: SyncMessageSource = RepositorySyncMessageSource(
        context = mockk<Context>(),
        repository = repository,
        defaultSmsAppChecker = mockk<DefaultSmsAppChecker>(),
        envoyerMessage = mockk<EnvoyerMessageUseCase>(),
        retrySend = mockk<RetrySendUseCase>(),
        sendReaction = mockk<SendReactionUseCase>(),
        settings = settingsFake,
        scheduledMessageRepository = mockk<ScheduledMessageRepository>(),
        scheduleMessageUseCase = mockk<ScheduleMessageUseCase>(),
        deleteScheduledMessage = mockk<DeleteScheduledMessageUseCase>(),
        contactsRepository = mockk<ContactRepository>(),
        blockNumber = mockk<BlockNumberUseCase>(),
        unblockNumber = mockk<UnblockNumberUseCase>(),
        customCategoryRepo = categoryRepo,
    )

    init {
        every { repository.observeAll(false) } returns flowOf(
            listOf(conversation(id = 123L), conversation(id = 456L)),
        )
        every { repository.observeAll(true) } returns flowOf(emptyList<Conversation>())
        // Vault conversation sync — the Vault half of the list;
        // conversation 789 is the Vault row (see findById below).
        every { repository.observeVaultForSync() } returns flowOf(
            listOf(conversation(id = 789L, inVault = true)),
        )
        coEvery { repository.findById(123L) } returns conversation(id = 123L)
        coEvery { repository.findById(456L) } returns conversation(id = 456L)
        coEvery { repository.findById(789L) } returns conversation(id = 789L, inVault = true)
        coEvery { repository.findById(999L) } returns null
    }

    @Test fun `customCategories returns the categories in the user order with hex colours`() = runTest {
        val state = source.customCategories()
        assertThat(state.categories).containsExactly(
            // Categories overhaul — sort_order is the dense
            // position in the ONE unified pill order (the five
            // built-ins first when no order is stored).
            SyncProtocol.SyncedCustomCategory(
                id = "12",
                name = "Family",
                color = "#1E4FD8",
                sortOrder = 5,
            ),
            SyncProtocol.SyncedCustomCategory(
                id = "7",
                name = "Work",
                color = null,
                sortOrder = 6,
            ),
        ).inOrder()
    }

    @Test fun `customCategories carries the effective membership keys`() = runTest {
        val state = source.customCategories()
        assertThat(state.assignments).containsExactly(
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = "123",
                categories = listOf("builtin:otp", "custom:12"),
            ),
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = "456",
                categories = listOf("custom:7"),
            ),
        ).inOrder()
    }

    @Test fun `customCategories is empty without a category repository`() = runTest {
        val bare = RepositorySyncMessageSource(
            context = mockk<Context>(),
            repository = repository,
            defaultSmsAppChecker = mockk<DefaultSmsAppChecker>(),
            envoyerMessage = mockk<EnvoyerMessageUseCase>(),
            retrySend = mockk<RetrySendUseCase>(),
            sendReaction = mockk<SendReactionUseCase>(),
            settings = FakeCustomCategoriesSettings(),
            scheduledMessageRepository = mockk<ScheduledMessageRepository>(),
            scheduleMessageUseCase = mockk<ScheduleMessageUseCase>(),
            deleteScheduledMessage = mockk<DeleteScheduledMessageUseCase>(),
            contactsRepository = mockk<ContactRepository>(),
            blockNumber = mockk<BlockNumberUseCase>(),
            unblockNumber = mockk<UnblockNumberUseCase>(),
        )
        assertThat(bare.customCategories()).isEqualTo(
            SyncProtocol.CustomCategories(emptyList(), emptyList()),
        )
        assertThat(bare.observeCustomCategories().first()).isEqualTo(
            SyncProtocol.CustomCategories(emptyList(), emptyList()),
        )
    }

    @Test fun `observeCustomCategories re-emits when a category is renamed`() = runTest {
        val first = source.observeCustomCategories().first()
        assertThat(first.categories[0].name).isEqualTo("Family")
        categoriesFlow.value = listOf(
            CustomCategory(id = 12L, name = "Famille", sortOrder = 0, colorArgb = null),
        )
        val second = source.observeCustomCategories().first()
        assertThat(second.categories).containsExactly(
            SyncProtocol.SyncedCustomCategory(
                id = "12",
                name = "Famille",
                color = null,
                sortOrder = 5,
            ),
        )
    }

    @Test fun `setConversationCategories replaces the whole explicit set`() = runTest {
        val result = source.setConversationCategories(
            123L,
            listOf("custom:7", "builtin:otp", "custom:12", "builtin:personal", "custom:12"),
        )
        assertThat(result.ok).isTrue()
        // One whole-set save through the phone's own store, both
        // halves at once; the duplicate key collapsed.
        assertThat(categoryRepo.explicitAssignments).containsExactly(
            Triple(
                123L,
                setOf(MessageCategory.PERSONAL, MessageCategory.OTP),
                listOf(7L, 12L),
            ),
        )
        // The payload now carries the new membership (built-ins
        // in enum order, customs in the user's order).
        assertThat(source.customCategories().assignments).containsExactly(
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = "123",
                categories = listOf(
                    "builtin:personal",
                    "builtin:otp",
                    "custom:12",
                    "custom:7",
                ),
            ),
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = "456",
                categories = listOf("custom:7"),
            ),
        ).inOrder()
    }

    @Test fun `setConversationCategories with an empty set clears the explicit assignment`() = runTest {
        val result = source.setConversationCategories(123L, emptyList())
        assertThat(result.ok).isTrue()
        assertThat(categoryRepo.explicitAssignments).containsExactly(
            Triple(123L, emptySet<MessageCategory>(), emptyList<Long>()),
        )
        // 123 is absent now (classifier fallback on the client);
        // the other conversation's assignment is untouched.
        assertThat(source.customCategories().assignments).containsExactly(
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = "456",
                categories = listOf("custom:7"),
            ),
        )
    }

    @Test fun `setConversationCategories refuses an unknown conversation`() = runTest {
        val result = source.setConversationCategories(
            999L,
            listOf("builtin:otp", "custom:12"),
        )
        assertThat(result.ok).isFalse()
        assertThat(result.code).isEqualTo("unknown_conversation")
        assertThat(categoryRepo.explicitAssignments).isEmpty()
    }

    @Test fun `setConversationCategories applies to a vault conversation at the source`() =
        runTest {
            // Vault conversation sync — 789 is the Vault row; the
            // engine gates it per session, the source applies.
            val result = source.setConversationCategories(
                789L,
                listOf("builtin:otp", "custom:12"),
            )
            assertThat(result.ok).isTrue()
            assertThat(categoryRepo.explicitAssignments).containsExactly(
                Triple(789L, setOf(MessageCategory.OTP), listOf(12L)),
            )
        }

    @Test fun `setConversationCategories refuses bad keys and applies nothing`() = runTest {
        val before = source.customCategories()
        val badSets = listOf(
            listOf("builtin:spam"),
            listOf("custom:99"),
            listOf("otp"),
            listOf("builtin:"),
            listOf("custom:"),
            listOf("custom:abc"),
            listOf("custom:-1"),
            listOf("custom:12:3"),
            listOf(""),
            // One bad key poisons the whole set: the valid half
            // must not land on its own.
            listOf("builtin:personal", "custom:99"),
            listOf("custom:12", "builtin:spam"),
        )
        for (categories in badSets) {
            val result = source.setConversationCategories(123L, categories)
            assertThat(result.ok).isFalse()
            assertThat(result.code).isEqualTo("invalid_request")
        }
        assertThat(categoryRepo.explicitAssignments).isEmpty()
        assertThat(source.customCategories()).isEqualTo(before)
    }
    private fun managedBuiltin(
        wire: String,
        name: String,
        onlyUnread: Boolean = false,
        excluded: List<String> = emptyList(),
    ) = SyncProtocol.ManagedCategoryWire(
        key = "builtin:$wire",
        kind = "builtin",
        builtin = wire,
        name = name,
        onlyUnread = onlyUnread,
        excludedConversationIds = excluded,
    )

    private fun managedBuiltins() = listOf(
        managedBuiltin("personal", "Personal"),
        managedBuiltin("otp", "Codes"),
        managedBuiltin("promotional", "Promotional", onlyUnread = true),
        managedBuiltin("transactions", "Transactions"),
        managedBuiltin("other", "Other"),
    )

    @Test fun `setCustomCategories applies order names view rules and exclusions`() = runTest {
        ProEntitlement.publish(Entitlement(pro = true))
        try {
            val family = SyncProtocol.ManagedCategoryWire(
                key = "custom:12",
                kind = "custom",
                id = "12",
                name = "Family",
                color = "#C2185B",
                includeMuted = false,
                muted = true,
                includedConversationIds = listOf("123"),
                excludedConversationIds = listOf("456"),
            )
            // Work (7) is omitted: deleted on the sender.
            val result = source.setCustomCategories(
                listOf(family) + managedBuiltins(),
            )
            assertThat(result.ok).isTrue()
            val conv = settingsFake.backing.value.conversations
            assertThat(conv.categoryOrder.first()).isEqualTo("custom:12")
            assertThat(conv.builtinCategoryNames)
                .containsExactly(MessageCategory.OTP, "Codes")
            assertThat(conv.categoryOnlyUnreadKeys)
                .containsExactly("builtin:PROMOTIONAL")
            assertThat(conv.categoryHideMutedKeys).containsExactly("custom:12")
            assertThat(conv.categoryExcludedConversationIds)
                .containsExactly("custom:12", setOf(456L))
            assertThat(conv.mutedCustomCategoryIds).containsExactly(12L)
            // The snapshot carries the builtins and the view rules.
            val state = source.customCategories()
            assertThat(state.categories.map { it.id }).containsExactly("12")
            assertThat(state.categories.single().includeMuted).isFalse()
            assertThat(state.categories.single().excludedConversationIds)
                .containsExactly("456")
            assertThat(state.builtins).hasSize(5)
            assertThat(state.builtins.first { it.builtin == "otp" }.name)
                .isEqualTo("Codes")
            assertThat(state.builtins.first { it.builtin == "promotional" }.onlyUnread)
                .isTrue()
        } finally {
            ProEntitlement.publish(Entitlement.FREE)
        }
    }

    @Test fun `setCustomCategories creates a sender category and echoes its client id`() =
        runTest {
            ProEntitlement.publish(Entitlement(pro = true))
            try {
                val created = SyncProtocol.ManagedCategoryWire(
                    key = "custom:local-abc",
                    kind = "custom",
                    id = null,
                    clientId = "local-abc",
                    name = "New category",
                    includedConversationIds = listOf("123"),
                )
                val kept = listOf(
                    SyncProtocol.ManagedCategoryWire(
                        key = "custom:12",
                        kind = "custom",
                        id = "12",
                        name = "Family",
                        color = "#1E4FD8",
                        includedConversationIds = listOf("123"),
                    ),
                    SyncProtocol.ManagedCategoryWire(
                        key = "custom:7",
                        kind = "custom",
                        id = "7",
                        name = "Work",
                        includedConversationIds = listOf("456"),
                    ),
                )
                val result = source.setCustomCategories(
                    managedBuiltins() + kept + created,
                )
                assertThat(result.ok).isTrue()
                val state = source.customCategories()
                val echoed = state.categories.first { it.name == "New category" }
                assertThat(echoed.clientId).isEqualTo("local-abc")
                // Its included chat was pinned to it.
                assertThat(
                    state.assignments.first { it.conversationId == "123" }.categories,
                ).contains("custom:${echoed.id}")
            } finally {
                ProEntitlement.publish(Entitlement.FREE)
            }
        }

    @Test fun `setCustomCategories missing a built-in refuses and keeps last known`() =
        runTest {
            val result = source.setCustomCategories(managedBuiltins().drop(1))
            assertThat(result.ok).isFalse()
            assertThat(result.code).isEqualTo("invalid_request")
            assertThat(source.customCategories().categories.map { it.id })
                .containsExactly("12", "7").inOrder()
        }
}

/** A [CustomCategoryRepository] backed by [MutableStateFlow]s, for glue tests. */
private class FakeCustomCategoryRepository(
    private val categoriesFlow: MutableStateFlow<List<CustomCategory>>,
    private val assignmentsFlow: MutableStateFlow<Map<Long, List<Long>>>,
    private val builtinAssignmentsFlow: MutableStateFlow<Map<Long, Set<MessageCategory>>>,
) : CustomCategoryRepository {
    override fun observeAll(): Flow<List<CustomCategory>> = categoriesFlow

    override fun observeAllAssignments(): Flow<Map<Long, List<Long>>> = assignmentsFlow

    override fun observeCategoryIdsForConversation(conversationId: Long): Flow<List<Long>> =
        flowOf(assignmentsFlow.value.entries.filter { conversationId in it.value }.map { it.key })

    override suspend fun conversationIdsForCategory(categoryId: Long): List<Long> =
        assignmentsFlow.value[categoryId].orEmpty()

    override fun observeAllBuiltinAssignments(): Flow<Map<Long, Set<MessageCategory>>> =
        builtinAssignmentsFlow

    override fun observeBuiltinAssignmentsForConversation(
        conversationId: Long,
    ): Flow<Set<MessageCategory>> =
        flowOf(builtinAssignmentsFlow.value[conversationId].orEmpty())

    /** Every whole-set save, in call order. */
    val explicitAssignments =
        mutableListOf<Triple<Long, Set<MessageCategory>, List<Long>>>()

    override suspend fun setExplicitAssignment(
        conversationId: Long,
        builtinCategories: Set<MessageCategory>,
        customCategoryIds: List<Long>,
    ) {
        explicitAssignments += Triple(conversationId, builtinCategories, customCategoryIds)
        builtinAssignmentsFlow.value = builtinAssignmentsFlow.value.toMutableMap().apply {
            if (builtinCategories.isEmpty()) {
                remove(conversationId)
            } else {
                put(conversationId, builtinCategories)
            }
        }
        val custom = assignmentsFlow.value
            .mapValues { (_, ids) -> ids.filter { it != conversationId } }
            .toMutableMap()
        for (categoryId in customCategoryIds) {
            custom[categoryId] = custom[categoryId].orEmpty() + conversationId
        }
        assignmentsFlow.value = custom
    }

    override suspend fun create(name: String, colorArgb: Int?): Long {
        val id = (categoriesFlow.value.maxOfOrNull { it.id } ?: 0L) + 1
        categoriesFlow.value = categoriesFlow.value + CustomCategory(
            id = id,
            name = name,
            sortOrder = categoriesFlow.value.size,
            colorArgb = colorArgb,
        )
        return id
    }

    override suspend fun rename(id: Long, name: String, colorArgb: Int?) {
        categoriesFlow.value = categoriesFlow.value.map {
            if (it.id == id) it.copy(name = name, colorArgb = colorArgb) else it
        }
    }

    override suspend fun move(id: Long, up: Boolean) = Unit

    override suspend fun reorder(ids: List<Long>) {
        val byId = categoriesFlow.value.associateBy { it.id }
        val named = ids.mapNotNull { byId[it] }
        val rest = categoriesFlow.value.filter { it.id !in ids }
        categoriesFlow.value = (named + rest).mapIndexed { index, category ->
            category.copy(sortOrder = index)
        }
    }

    override suspend fun delete(id: Long) {
        categoriesFlow.value = categoriesFlow.value.filter { it.id != id }
        assignmentsFlow.value = assignmentsFlow.value - id
    }

    override suspend fun setAssignments(conversationId: Long, categoryIds: List<Long>) = Unit

    override suspend fun assign(conversationId: Long, categoryId: Long) = Unit

    override suspend fun unassign(conversationId: Long, categoryId: Long) = Unit

    override fun isCustomCategoriesAllowed(): Boolean = true
}

/** An [AppSettingsSource] that never emits settings changes, for glue tests. */
private class FakeCustomCategoriesSettings(
    initial: AppSettings = AppSettings(),
) : AppSettingsSource {
    val backing = MutableStateFlow(initial)
    override val flow: Flow<AppSettings> = backing
    override val state: kotlinx.coroutines.flow.StateFlow<AppSettings> = backing
    override suspend fun hydratedOrNull(): AppSettings? = backing.value
    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        backing.value = transform(backing.value)
    }
}
