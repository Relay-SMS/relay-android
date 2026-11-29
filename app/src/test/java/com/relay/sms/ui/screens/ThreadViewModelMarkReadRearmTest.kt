/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.MessageWindow
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.usecase.MarkConversationReadUseCase
import com.relay.sms.security.AppLockManager
import com.relay.sms.ui.screens.thread.ThreadViewModel
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Round 62 (item 16) — the thread's mark-read is one-shot per
 * VISIBILITY EPISODE, not per ViewModel lifetime: returning to a
 * thread re-arms it, so a notification posted while the thread was
 * stopped (screen off, another app, split-screen tap-away) is
 * cancelled when the user comes back and reads the message.
 *
 * Before the fix the one-shot guard (`readMarked`) meant the
 * return to the SAME thread instance neither re-ran the deferred
 * job nor marked on leave — the notification sat in the shade even
 * after the user read the message and replied. The repository-level
 * cancel itself is covered by
 * `ConversationRepositoryClientBranchTest`; here the ViewModel must
 * invoke the mark-read use case once per episode.
 */
class ThreadViewModelMarkReadRearmTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun `returning to the thread re-arms the one-shot mark-read`() = runTest(dispatcher) {
        val h = harness()
        // First episode: the window emission schedules the deferred
        // mark-read; it fires after the 600 ms delay.
        h.vm.onVisibilityChanged(true)
        advanceTimeBy(601L)
        runCurrent()
        coVerify(exactly = 1) { h.markRead.invoke(7L) }

        // Leave: no second mark (the episode already marked).
        h.vm.onVisibilityChanged(false)
        runCurrent()
        coVerify(exactly = 1) { h.markRead.invoke(7L) }

        // Return: a fresh episode gets its own deferred mark-read —
        // this is the cancel for a notification posted while away.
        h.vm.onVisibilityChanged(true)
        advanceTimeBy(601L)
        runCurrent()
        coVerify(exactly = 2) { h.markRead.invoke(7L) }
    }

    @Test fun `leaving before the delay marks at once and return still re-arms`() =
        runTest(dispatcher) {
            val h = harness()
            h.vm.onVisibilityChanged(true)
            // Leave before the 600 ms job fires: the immediate
            // mark-read runs instead, exactly once.
            h.vm.onVisibilityChanged(false)
            runCurrent()
            coVerify(exactly = 1) { h.markRead.invoke(7L) }

            // Return: the next episode re-arms, as above.
            h.vm.onVisibilityChanged(true)
            advanceTimeBy(601L)
            runCurrent()
            coVerify(exactly = 2) { h.markRead.invoke(7L) }
        }

    @Test fun `first open marks exactly once`() = runTest(dispatcher) {
        val h = harness()
        h.vm.onVisibilityChanged(true)
        advanceTimeBy(601L)
        runCurrent()
        // No double-schedule: the window emission and the
        // visibility callback share the one pending job.
        coVerify(exactly = 1) { h.markRead.invoke(7L) }
        // And the count holds: no second mark without a new episode.
        advanceTimeBy(5_000L)
        runCurrent()
        coVerify(exactly = 1) { h.markRead.invoke(7L) }
        assertThat(h.vm.state.value.messages).isEmpty()
    }

    private class Harness(
        val vm: ThreadViewModel,
        val markRead: MarkConversationReadUseCase,
    )

    private fun harness(): Harness {
        val conversation = Conversation(
            id = 7L,
            threadId = null,
            addresses = listOf(PhoneAddress.of("+33612345678")),
            displayName = null,
            lastMessageAt = 0L,
            lastMessagePreview = null,
            unreadCount = 0,
            pinned = false,
            archived = false,
            muted = false,
            inVault = false,
            draft = null,
        )
        val repo: ConversationRepository = mockk(relaxed = true) {
            every { observeOne(any()) } returns flowOf(conversation)
            every { observeVaultHidden(any()) } returns flowOf(false)
            every { observeMessagesWindow(any(), any()) } returns flowOf(MessageWindow())
        }
        val settings: SettingsRepository = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppSettings())
        }
        val appLock: AppLockManager = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppLockManager.LockState.Unlocked)
        }
        val markRead: MarkConversationReadUseCase = mockk(relaxed = true)
        val vm = ThreadViewModel(
            savedStateHandle = SavedStateHandle(mapOf("conversationId" to conversation.id)),
            repo = repo,
            envoyer = mockk(relaxed = true),
            sendVoiceMms = mockk(relaxed = true),
            retrySend = mockk(relaxed = true),
            markRead = markRead,
            segCounter = mockk(relaxed = true),
            exportPdf = mockk(relaxed = true),
            voiceRecorder = mockk(relaxed = true),
            playbackController = mockk(relaxed = true),
            settings = settings,
            blockNumber = mockk(relaxed = true),
            toggleConvState = mockk(relaxed = true),
            contactRepo = mockk(relaxed = true),
            sendReaction = mockk(relaxed = true),
            scheduleMessage = mockk(relaxed = true),
            cancelScheduled = mockk(relaxed = true),
            incomingShare = mockk(relaxed = true),
            activeConversationTracker = mockk(relaxed = true),
            context = mockk(relaxed = true),
            io = dispatcher,
            appLock = appLock,
        )
        return Harness(vm, markRead)
    }
}
