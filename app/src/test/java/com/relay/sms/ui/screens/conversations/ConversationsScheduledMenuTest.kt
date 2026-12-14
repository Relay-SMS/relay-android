/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.sync.TelephonySyncManager
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.MessageSearchHit
import com.relay.sms.domain.model.Note
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.NoteRepository
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.security.AppLockManager
import com.relay.sms.sync.client.ClientSyncEngine
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Round 71 — "Scheduled" moved from the overflow menu to the bottom
 * menu: the ViewModel's [ConversationsViewModel.hasScheduledMessages]
 * follows the scheduled-messages count (same shape as
 * `vaultHasContent`). True while at least one scheduled message is
 * actionable, false when the count drops to zero — which is what
 * makes the bottom-menu item disappear when the last scheduled
 * message is sent, cancelled or deleted.
 */
class ConversationsScheduledMenuTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `hasScheduledMessages is true when a scheduled message exists`(): Unit = runTest(dispatcher) {
        val vm = viewModel(scheduledCount = MutableStateFlow(1), backgroundScope)
        vm.hasScheduledMessages.test {
            var current = awaitItem()
            while (!current) current = awaitItem()
            assertThat(current).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `hasScheduledMessages is false when no scheduled message exists`(): Unit =
        runTest(dispatcher) {
            val vm = viewModel(scheduledCount = MutableStateFlow(0), backgroundScope)
            vm.hasScheduledMessages.test {
                assertThat(awaitItem()).isFalse()
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `hasScheduledMessages turns false when the last scheduled message goes away`(): Unit =
        runTest(dispatcher) {
            val scheduledCount = MutableStateFlow(1)
            val vm = viewModel(scheduledCount = scheduledCount, backgroundScope)
            vm.hasScheduledMessages.test {
                var current = awaitItem()
                while (!current) current = awaitItem()
                assertThat(current).isTrue()
                scheduledCount.value = 0
                assertThat(awaitItem()).isFalse()
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `hasScheduledMessages is false without a scheduled repository`(): Unit =
        runTest(dispatcher) {
            val vm = viewModel(scheduledCount = null, backgroundScope)
            vm.hasScheduledMessages.test {
                assertThat(awaitItem()).isFalse()
                cancelAndIgnoreRemainingEvents()
            }
        }

    private fun viewModel(
        scheduledCount: MutableStateFlow<Int>?,
        appScope: CoroutineScope,
    ): ConversationsViewModel {
        val settingsFlow = MutableStateFlow(AppSettings())
        val repo: ConversationRepository = mockk(relaxed = true) {
            every { observeAll(any()) } returns flowOf(emptyList<Conversation>())
            every { observeMessageSearch(any(), any()) } returns
                flowOf<List<MessageSearchHit>>(emptyList())
            every { observeVaultCount() } returns flowOf(0)
        }
        val settings: SettingsRepository = mockk(relaxed = true) {
            every { flow } returns settingsFlow
            every { state } returns settingsFlow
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
            every { observeAllNotes() } returns flowOf(emptyList<Note>())
        }
        // Round 71 — null means the ViewModel is built without the
        // new dependency (old call sites): the item never shows.
        val scheduledRepo: ScheduledMessageRepository? = scheduledCount?.let { count ->
            mockk(relaxed = true) {
                every { observeVisibleCount() } returns count
            }
        }
        return ConversationsViewModel(
            savedStateHandle = SavedStateHandle(),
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
            // only the scheduled-messages repo is wired here.
            optionalDeps = ConversationsOptionalDeps(
                typingManager = null,
                blockedRepo = null,
                customCategoryRepo = null,
                scheduledRepo = scheduledRepo,
                peerProfileStore = null,
                probeManager = null,
                announcementsRepo = null,
            ),
        )
    }
}
