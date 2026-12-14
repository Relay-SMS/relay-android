/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.sync.TelephonySyncManager
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.MessageSearchHit
import com.relay.sms.domain.model.Note
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.CustomCategoryRepository
import com.relay.sms.domain.repository.NoteRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.security.AppLockManager
import com.relay.sms.sync.client.ClientSyncEngine
import com.relay.sms.system.scheduler.categoryAutoDeleteConversationIds
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Round 62 — the category long-press menu: the pure membership rules
 * ([categoryConversationIds], [categoryAutoDeleteConversationIds])
 * and the ViewModel wiring for its three mutating rows (Mark all as
 * read, Delete all messages, Auto delete after 24 hours). Mute reuses
 * the existing [ConversationsViewModel.toggleCategoryMute] path and
 * is covered by the mute tests.
 *
 * Round 72 — the management screen's delete-all ([CustomCategoriesViewModel.deleteAllMessages]):
 * the custom path had zero coverage and silently no-op'd on a never-collected
 * `stateIn` map; the tests below pin the authoritative resolution for
 * both the custom and the built-in boxes, plus the pill's custom path.
 *
 * Item 8 — the pill path ([ConversationsViewModel.categoryActions] /
 * [ConversationsViewModel.customCategoryActions]) gets the same
 * authoritative resolution: the tests below invoke the delete WITHOUT
 * collecting `state` first (the gap the round-62 tests did not cover —
 * they all awaited `state.first { !it.isLoading }`, so they only
 * exercised the populated path), and pin the snackbar events for the
 * empty / deleted / failed outcomes.
 */
class CategoryMenuTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // — categoryConversationIds —

    @Test
    fun `categoryConversationIds groups by live classification`() {
        val result = categoryConversationIds(listOf(personalConversation(), otpConversation()))
        assertThat(result[MessageCategory.PERSONAL]).containsExactly(PERSONAL_ID)
        assertThat(result[MessageCategory.OTP]).containsExactly(OTP_ID)
    }

    @Test
    fun `categoryConversationIds is empty for no conversations`() {
        assertThat(categoryConversationIds(emptyList())).isEmpty()
    }

    // — categoryAutoDeleteConversationIds —

    @Test
    fun `categoryAutoDelete returns nothing when nothing is enabled`() {
        assertThat(
            categoryAutoDeleteConversationIds(
                listOf(personalConversation(), otpConversation()),
                emptySet(),
            ),
        ).isEmpty()
    }

    @Test
    fun `categoryAutoDelete returns only the enabled category ids`() {
        assertThat(
            categoryAutoDeleteConversationIds(
                listOf(personalConversation(), otpConversation()),
                setOf(MessageCategory.OTP),
            ),
        ).containsExactly(OTP_ID)
    }

    @Test
    fun `categoryAutoDelete spares vault conversations`() {
        assertThat(
            categoryAutoDeleteConversationIds(
                listOf(otpConversation().copy(inVault = true)),
                setOf(MessageCategory.OTP),
            ),
        ).isEmpty()
    }

    @Test
    fun `categoryAutoDelete keeps archived conversations`() {
        // Archived is NOT excluded: the toggle is about the category,
        // not the archive state, like the global retention.
        assertThat(
            categoryAutoDeleteConversationIds(
                listOf(otpConversation().copy(archived = true)),
                setOf(MessageCategory.OTP),
            ),
        ).containsExactly(OTP_ID)
    }

    @Test
    fun `categoryAutoDelete spares a conversation moved out of the enabled category`() {
        // Round 67 — the explicit assignment overrides the classifier:
        // this conversation classifies as Personal but was moved to a
        // custom category, so Personal's toggle must not purge it.
        assertThat(
            categoryAutoDeleteConversationIds(
                listOf(personalConversation()),
                setOf(MessageCategory.PERSONAL),
                explicitBuiltins = emptyMap(),
                explicitCustomIds = setOf(PERSONAL_ID),
            ),
        ).isEmpty()
    }

    @Test
    fun `categoryAutoDelete purges a conversation moved into the enabled category`() {
        // Round 67 — the reverse: explicitly assigned to OTP, so OTP's
        // toggle purges it even though it classifies as Personal.
        assertThat(
            categoryAutoDeleteConversationIds(
                listOf(personalConversation()),
                setOf(MessageCategory.OTP),
                explicitBuiltins = mapOf(PERSONAL_ID to setOf(MessageCategory.OTP)),
                explicitCustomIds = emptySet(),
            ),
        ).containsExactly(PERSONAL_ID)
    }

    // — ViewModel: Mark all as read —

    @Test
    fun `markCategoryAsRead marks every conversation of the category read`() = runTest(dispatcher) {
        val harness = harness(
            MutableStateFlow(listOf(personalConversation(), otpConversation())),
            backgroundScope,
        )
        harness.vm.state.first { !it.isLoading }
        harness.vm.categoryActions.markCategoryAsRead(MessageCategory.OTP)
        advanceUntilIdle()
        coVerify { harness.repo.markRead(OTP_ID) }
        coVerify(exactly = 0) { harness.repo.markRead(PERSONAL_ID) }
    }

    // — ViewModel: Delete all messages —

    @Test
    fun `deleteAllMessagesInCategory deletes the category's conversations`() = runTest(dispatcher) {
        val harness = harness(
            MutableStateFlow(listOf(personalConversation(), otpConversation())),
            backgroundScope,
        )
        harness.vm.state.first { !it.isLoading }
        harness.vm.categoryActions.deleteAllMessagesInCategory(MessageCategory.OTP)
        advanceUntilIdle()
        coVerify { harness.repo.deleteAllMessagesInConversations(listOf(OTP_ID)) }
    }

    @Test
    fun `deleteAllMessagesInCategory is a no-op for an empty category`() = runTest(dispatcher) {
        val harness = harness(
            MutableStateFlow(listOf(personalConversation(), otpConversation())),
            backgroundScope,
        )
        harness.vm.state.first { !it.isLoading }
        harness.vm.categoryActions.deleteAllMessagesInCategory(MessageCategory.TRANSACTIONS)
        advanceUntilIdle()
        coVerify(exactly = 0) { harness.repo.deleteAllMessagesInConversations(any()) }
    }

    @Test
    fun `deleteAllMessagesInCustomCategory deletes the custom category's conversations`() =
        runTest(dispatcher) {
            val customRepo: CustomCategoryRepository = mockk(relaxed = true) {
                every { observeAll() } returns flowOf(listOf(customCategory()))
                every { observeAllAssignments() } returns
                    flowOf(mapOf(CUSTOM_ID to listOf(OTP_ID)))
                every { observeAllBuiltinAssignments() } returns
                    flowOf<Map<Long, Set<MessageCategory>>>(emptyMap())
                every { observeFilterRules() } returns flowOf(emptyList())
            }
            // Item 8 — the pill's custom path resolves through the
            // DAO query now, not the assignment flows.
            coEvery { customRepo.conversationIdsForCategory(CUSTOM_ID) } returns listOf(OTP_ID)
            val harness = harness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
                backgroundScope,
                customCategoryRepo = customRepo,
            )
            harness.vm.state.first { !it.isLoading }
            harness.vm.customCategoryActions.deleteAllMessagesInCustomCategory(CUSTOM_ID)
            advanceUntilIdle()
            coVerify { harness.repo.deleteAllMessagesInConversations(listOf(OTP_ID)) }
        }

    // — ViewModel: Delete all messages WITHOUT collecting state (item 8) —

    @Test
    fun `deleteAllMessagesInCategory deletes without collecting state first`() =
        runTest(dispatcher) {
            val harness = harness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
                backgroundScope,
            )
            // Item 8 — deliberately NO `state.first { !it.isLoading }`:
            // the pill path must resolve its ids with no UI collection.
            harness.vm.categoryActions.deleteAllMessagesInCategory(MessageCategory.OTP)
            advanceUntilIdle()
            coVerify { harness.repo.deleteAllMessagesInConversations(listOf(OTP_ID)) }
        }

    @Test
    fun `deleteAllMessagesInCustomCategory deletes without collecting state first`() =
        runTest(dispatcher) {
            val customRepo: CustomCategoryRepository = mockk(relaxed = true)
            coEvery { customRepo.conversationIdsForCategory(CUSTOM_ID) } returns listOf(OTP_ID)
            val harness = harness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
                backgroundScope,
                customCategoryRepo = customRepo,
            )
            // Item 8 — deliberately NO `state.first { !it.isLoading }`.
            harness.vm.customCategoryActions.deleteAllMessagesInCustomCategory(CUSTOM_ID)
            advanceUntilIdle()
            coVerify { harness.repo.deleteAllMessagesInConversations(listOf(OTP_ID)) }
        }

    @Test
    fun `markCategoryAsRead marks read without collecting state first`() = runTest(dispatcher) {
        val harness = harness(
            MutableStateFlow(listOf(personalConversation(), otpConversation())),
            backgroundScope,
        )
        // Item 8 — mark-all-as-read shares the resolver lambda, so
        // it gets the same no-collection guarantee.
        harness.vm.categoryActions.markCategoryAsRead(MessageCategory.OTP)
        advanceUntilIdle()
        coVerify { harness.repo.markRead(OTP_ID) }
        coVerify(exactly = 0) { harness.repo.markRead(PERSONAL_ID) }
    }

    // — ViewModel: Delete all messages feedback events (item 8) —

    @Test
    fun `deleteAllMessagesInCategory emits Empty for an empty category`() = runTest(dispatcher) {
        val harness = harness(
            MutableStateFlow(listOf(personalConversation(), otpConversation())),
            backgroundScope,
        )
        harness.vm.events.test {
            harness.vm.categoryActions.deleteAllMessagesInCategory(MessageCategory.TRANSACTIONS)
            advanceUntilIdle()
            assertThat(awaitItem())
                .isEqualTo(ConversationsViewModel.Event.CategoryDeleteAllEmpty)
            coVerify(exactly = 0) { harness.repo.deleteAllMessagesInConversations(any()) }
        }
    }

    @Test
    fun `deleteAllMessagesInCustomCategory emits Empty for an empty custom category`() =
        runTest(dispatcher) {
            val customRepo: CustomCategoryRepository = mockk(relaxed = true)
            coEvery { customRepo.conversationIdsForCategory(CUSTOM_ID) } returns emptyList()
            val harness = harness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
                backgroundScope,
                customCategoryRepo = customRepo,
            )
            harness.vm.events.test {
                harness.vm.customCategoryActions.deleteAllMessagesInCustomCategory(CUSTOM_ID)
                advanceUntilIdle()
                assertThat(awaitItem())
                    .isEqualTo(ConversationsViewModel.Event.CategoryDeleteAllEmpty)
                coVerify(exactly = 0) { harness.repo.deleteAllMessagesInConversations(any()) }
            }
        }

    @Test
    fun `deleteAllMessagesInCategory emits Deleted with the erased count`() =
        runTest(dispatcher) {
            val harness = harness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
                backgroundScope,
            )
            coEvery { harness.repo.deleteAllMessagesInConversations(listOf(OTP_ID)) } returns 3
            harness.vm.events.test {
                harness.vm.categoryActions.deleteAllMessagesInCategory(MessageCategory.OTP)
                advanceUntilIdle()
                assertThat(awaitItem()).isEqualTo(
                    ConversationsViewModel.Event.CategoryDeleteAllDeleted(3),
                )
            }
        }

    @Test
    fun `deleteAllMessagesInCategory emits Failed when the delete throws`() =
        runTest(dispatcher) {
            val harness = harness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
                backgroundScope,
            )
            coEvery { harness.repo.deleteAllMessagesInConversations(any()) } throws
                RuntimeException("boom")
            harness.vm.events.test {
                harness.vm.categoryActions.deleteAllMessagesInCategory(MessageCategory.OTP)
                advanceUntilIdle()
                assertThat(awaitItem())
                    .isEqualTo(ConversationsViewModel.Event.CategoryDeleteAllFailed)
            }
        }

    // — Authoritative resolution, direct (item 8) —

    @Test
    fun `resolveBuiltinCategoryConversationIds resolves without collecting state`() =
        runTest(dispatcher) {
            val repo: ConversationRepository = mockk(relaxed = true) {
                every { observeAll(any()) } returns
                    flowOf(listOf(personalConversation(), otpConversation()))
            }
            assertThat(
                resolveBuiltinCategoryConversationIds(repo, null, false, MessageCategory.OTP),
            ).containsExactly(OTP_ID)
        }

    @Test
    fun `resolveBuiltinCategoryConversationIds honours explicit assignments`() =
        runTest(dispatcher) {
            val customRepo: CustomCategoryRepository = mockk(relaxed = true) {
                every { observeAllBuiltinAssignments() } returns
                    flowOf(mapOf(PERSONAL_ID to setOf(MessageCategory.OTP)))
                every { observeAllAssignments() } returns
                    flowOf<Map<Long, List<Long>>>(emptyMap())
            }
            val repo: ConversationRepository = mockk(relaxed = true) {
                every { observeAll(any()) } returns
                    flowOf(listOf(personalConversation(), otpConversation()))
            }
            assertThat(
                resolveBuiltinCategoryConversationIds(repo, customRepo, false, MessageCategory.OTP),
            ).containsExactly(PERSONAL_ID, OTP_ID)
        }

    @Test
    fun `resolveCustomCategoryConversationIds uses the DAO query`() = runTest(dispatcher) {
        val customRepo: CustomCategoryRepository = mockk(relaxed = true)
        coEvery { customRepo.conversationIdsForCategory(CUSTOM_ID) } returns listOf(OTP_ID)
        assertThat(resolveCustomCategoryConversationIds(customRepo, CUSTOM_ID))
            .containsExactly(OTP_ID)
    }

    @Test
    fun `resolveCustomCategoryConversationIds is empty without a custom repo`() =
        runTest(dispatcher) {
            assertThat(resolveCustomCategoryConversationIds(null, CUSTOM_ID)).isEmpty()
        }

    // — Management screen: Delete all messages (round 72) —

    @Test
    fun `manageDeleteAllMessagesInCustomCategory deletes the category's conversations`() =
        runTest(dispatcher) {
            val harness = manageHarness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
            )
            coEvery { harness.customRepo.conversationIdsForCategory(CUSTOM_ID) } returns
                listOf(OTP_ID)
            harness.vm.deleteAllMessages(customManageItem())
            advanceUntilIdle()
            coVerify { harness.repo.deleteAllMessagesInConversations(listOf(OTP_ID)) }
        }

    @Test
    fun `manageDeleteAllMessagesInCustomCategory is a no-op for an empty custom category`() =
        runTest(dispatcher) {
            val harness = manageHarness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
            )
            coEvery { harness.customRepo.conversationIdsForCategory(CUSTOM_ID) } returns
                emptyList()
            harness.vm.deleteAllMessages(customManageItem())
            advanceUntilIdle()
            coVerify(exactly = 0) { harness.repo.deleteAllMessagesInConversations(any()) }
        }

    @Test
    fun `manageDeleteAllMessagesInCategory deletes the built-in category's conversations`() =
        runTest(dispatcher) {
            val harness = manageHarness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
            )
            harness.vm.deleteAllMessages(builtinManageItem())
            advanceUntilIdle()
            coVerify { harness.repo.deleteAllMessagesInConversations(listOf(OTP_ID)) }
        }

    // — ViewModel: Auto delete after 24 hours —

    @Test
    fun `toggleCategoryAutoDelete24h enables then disables the category`() = runTest(dispatcher) {
        // Enabling is Pro-gated (2026-12-13); grant it for this test and
        // restore Free after so no other test inherits the entitlement.
        ProEntitlement.publish(Entitlement(pro = true))
        try {
            val harness = harness(
                MutableStateFlow(listOf(personalConversation(), otpConversation())),
                backgroundScope,
            )
            harness.vm.state.first { !it.isLoading }
            harness.vm.categoryActions.toggleCategoryAutoDelete24h(MessageCategory.OTP)
            advanceUntilIdle()
            assertThat(harness.settingsFlow.value.conversations.autoDelete24hCategories)
                .containsExactly(MessageCategory.OTP)
            harness.vm.categoryActions.toggleCategoryAutoDelete24h(MessageCategory.OTP)
            advanceUntilIdle()
            assertThat(harness.settingsFlow.value.conversations.autoDelete24hCategories).isEmpty()
        } finally {
            ProEntitlement.publish(Entitlement.FREE)
        }
    }

    private class Harness(
        val vm: ConversationsViewModel,
        val repo: ConversationRepository,
        val settingsFlow: MutableStateFlow<AppSettings>,
    )

    private class ManageHarness(
        val vm: CustomCategoriesViewModel,
        val repo: ConversationRepository,
        val customRepo: CustomCategoryRepository,
    )

    private fun manageHarness(
        conversations: MutableStateFlow<List<Conversation>>,
    ): ManageHarness {
        val settingsFlow = MutableStateFlow(AppSettings())
        val repo: ConversationRepository = mockk(relaxed = true) {
            every { observeAll(any()) } returns conversations
        }
        val customRepo: CustomCategoryRepository = mockk(relaxed = true) {
            every { observeAll() } returns flowOf<List<CustomCategory>>(emptyList())
            every { observeAllAssignments() } returns
                flowOf<Map<Long, List<Long>>>(emptyMap())
            every { observeAllBuiltinAssignments() } returns
                flowOf<Map<Long, Set<MessageCategory>>>(emptyMap())
            every { observeFilterRules() } returns flowOf(emptyList())
        }
        val settings: SettingsRepository = mockk(relaxed = true) {
            every { flow } returns settingsFlow
            every { state } returns settingsFlow
            // Apply the transform to the flow, like the real DataStore
            // repository, so a toggle is observable in the state.
            coEvery { update(any()) } answers {
                settingsFlow.value =
                    firstArg<(AppSettings) -> AppSettings>().invoke(settingsFlow.value)
            }
        }
        val vm = CustomCategoriesViewModel(
            repo = customRepo,
            conversationRepo = repo,
            settings = settings,
            context = mockk(relaxed = true),
        )
        return ManageHarness(vm, repo, customRepo)
    }

    private fun harness(
        conversations: MutableStateFlow<List<Conversation>>,
        appScope: CoroutineScope,
        customCategoryRepo: CustomCategoryRepository? = null,
    ): Harness {
        val settingsFlow = MutableStateFlow(AppSettings())
        val repo: ConversationRepository = mockk(relaxed = true) {
            every { observeAll(any()) } returns conversations
            every { observeMessageSearch(any(), any()) } returns
                flowOf<List<MessageSearchHit>>(emptyList())
        }
        val settings: SettingsRepository = mockk(relaxed = true) {
            every { flow } returns settingsFlow
            every { state } returns settingsFlow
            // Apply the transform to the flow, like the real DataStore
            // repository, so a toggle is observable in the state.
            coEvery { update(any()) } answers {
                settingsFlow.value =
                    firstArg<(AppSettings) -> AppSettings>().invoke(settingsFlow.value)
            }
        }
        val syncManager: TelephonySyncManager = mockk(relaxed = true) {
            every { state } returns
                MutableStateFlow<TelephonySyncManager.State>(TelephonySyncManager.State.Idle)
        }
        val appLock: AppLockManager = mockk(relaxed = true) {
            every { state } returns
                MutableStateFlow<AppLockManager.LockState>(AppLockManager.LockState.Unlocked)
        }
        val noteRepo: NoteRepository = mockk(relaxed = true) {
            every { observeAllNotes() } returns MutableStateFlow<List<Note>>(emptyList())
        }
        val vm = ConversationsViewModel(
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            repo = repo,
            settings = settings,
            toggle = mockk(relaxed = true),
            mirror = mockk(relaxed = true),
            contacts = mockk<ContactRepository>(relaxed = true),
            syncManager = syncManager,
            appLock = appLock,
            iAmOk = mockk(relaxed = true),
            defaultAppManager = mockk(relaxed = true),
            io = dispatcher,
            appScope = appScope,
            // Client mode C2 — hub-mode tests never touch the engine
            // (the ViewModel only calls syncEngine.get() in client
            // mode); a relaxed mock behind a Lazy is enough.
            syncEngine = dagger.Lazy { mockk<ClientSyncEngine>(relaxed = true) },
            noteRepo = noteRepo,
            // E2E — the relaxed mock never emits an encrypted set, so no
            // row shows a lock badge in these tests.
            e2ePeers = mockk(relaxed = true),
            // Round 74 — the optional deps ride in one holder;
            // only the custom-category repo is wired here.
            optionalDeps = ConversationsOptionalDeps(
                typingManager = null,
                blockedRepo = null,
                customCategoryRepo = customCategoryRepo,
                scheduledRepo = null,
                peerProfileStore = null,
                probeManager = null,
                announcementsRepo = null,
            ),
        )
        return Harness(vm, repo, settingsFlow)
    }

    private fun customCategory() = CustomCategory(
        id = CUSTOM_ID,
        name = "Test",
        sortOrder = 0,
    )

    private fun customManageItem() = CategoryManageItem(
        key = CategoryManageKey.Custom(CUSTOM_ID),
        builtin = null,
        name = "Test",
        descriptionRes = null,
        colorArgb = null,
        muted = false,
        autoDeleteEnabled = false,
        isOtp = false,
        canDelete = true,
    )

    private fun builtinManageItem() = CategoryManageItem(
        key = CategoryManageKey.Builtin(MessageCategory.OTP),
        builtin = MessageCategory.OTP,
        name = null,
        descriptionRes = null,
        colorArgb = null,
        muted = false,
        autoDeleteEnabled = false,
        isOtp = true,
        canDelete = false,
    )

    private fun personalConversation() = Conversation(
        id = PERSONAL_ID,
        threadId = PERSONAL_ID,
        addresses = listOf(PhoneAddress.of("+15551234567")),
        displayName = "Alice",
        lastMessageAt = 1000L,
        lastMessagePreview = "hello",
        unreadCount = 0,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
    )

    private fun otpConversation() = Conversation(
        id = OTP_ID,
        threadId = OTP_ID,
        addresses = listOf(PhoneAddress.of("+15557654321")),
        displayName = null,
        lastMessageAt = 2000L,
        lastMessagePreview = "Your verification code is 123456",
        unreadCount = 0,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
    )

    companion object {
        private const val PERSONAL_ID: Long = 1L
        private const val OTP_ID: Long = 2L
        private const val CUSTOM_ID: Long = 3L
    }
}
