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
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.MessageWindow
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.e2e.E2eThreadEntryPoint
import com.relay.sms.e2e.PresenceEntryPoint
import com.relay.sms.e2e.PresenceManager
import com.relay.sms.security.AppLockManager
import com.relay.sms.ui.screens.thread.ThreadViewModel
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Round 72 — tap-to-jump for reply quotes: the ViewModel half.
 * [ThreadViewModel.jumpToQuotedMessage] sets [ThreadViewModel
 * .quoteJumpTarget] so the screen scrolls to the quoted message
 * and flashes it. The target is set at once when the quoted
 * message is already in the loaded window; otherwise the window
 * is loaded around it first (the same loader as search and the
 * pin) and the target is set once it lands. A deleted /
 * unresolvable target is a silent no-op — no target, no window
 * move, no crash. The screen-side scroll + flash are Compose
 * behaviour, covered by the shared jump shape (pin/search), not
 * unit-tested here.
 */
class ThreadViewModelQuoteJumpTest {

    private val dispatcher = UnconfinedTestDispatcher()

    // The ViewModel collects in viewModelScope (Main-based), so
    // Main must be the test dispatcher for runCurrent() to drive
    // the message window; the Hilt entry points are faked the
    // same way ThreadViewModelReadReceiptTest does.
    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkStatic(EntryPointAccessors::class)
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(EntryPointAccessors::class)
        Dispatchers.resetMain()
    }

    private class Harness(
        val vm: ThreadViewModel,
        val repo: ConversationRepository,
        val windowFlow: MutableStateFlow<MessageWindow>,
    )

    private fun harness(): Harness {
        val conversation = Conversation(
            id = CONV_ID,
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
        val settings: SettingsRepository = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppSettings())
        }
        val windowFlow = MutableStateFlow(MessageWindow())
        val repo: ConversationRepository = mockk(relaxed = true) {
            every { observeOne(any()) } returns flowOf(conversation)
            every { observeVaultHidden(any()) } returns flowOf(false)
            every { observeMessagesWindow(any(), any()) } returns windowFlow
        }
        val appLock: AppLockManager = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppLockManager.LockState.Unlocked)
        }
        // E2E + presence entry points: relaxed fakes; the
        // ViewModel collects the presence flows, so they must be
        // real (empty) flows, not relaxed mocks.
        val e2e: E2eThreadEntryPoint = mockk(relaxed = true)
        every {
            EntryPointAccessors.fromApplication(any(), E2eThreadEntryPoint::class.java)
        } returns e2e
        val presenceManager: PresenceManager = mockk {
            every { activeConversationIds } returns MutableStateFlow(emptySet<Long>())
            every { lastSeenMs } returns MutableStateFlow(emptyMap<Long, Long>())
            every { isActive(any()) } returns false
            every { lastSeenMsFor(any()) } returns null
            every { groupActiveSenders } returns MutableStateFlow(emptyMap<Long, Set<String>>())
            every { groupLastSeenMs } returns MutableStateFlow(emptyMap<Pair<Long, String>, Long>())
            every { groupActiveSendersFor(any()) } returns emptySet()
            every { bottomConversationIds } returns MutableStateFlow(emptySet<Long>())
            every { groupBottomSenders } returns
                MutableStateFlow(emptyMap<Long, Set<String>>())
            every { isBottom(any()) } returns false
            every { groupBottomSendersFor(any()) } returns emptySet()
        }
        val presence: PresenceEntryPoint = mockk(relaxed = true) {
            every { presenceManager() } returns presenceManager
        }
        every {
            EntryPointAccessors.fromApplication(any(), PresenceEntryPoint::class.java)
        } returns presence
        val vm = ThreadViewModel(
            savedStateHandle = SavedStateHandle(mapOf("conversationId" to CONV_ID)),
            repo = repo,
            envoyer = mockk(relaxed = true),
            sendVoiceMms = mockk(relaxed = true),
            retrySend = mockk(relaxed = true),
            markRead = mockk(relaxed = true),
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
        return Harness(vm, repo, windowFlow)
    }

    private fun message(id: Long, date: Long): Message = Message(
        id = id,
        conversationId = CONV_ID,
        address = "+33612345678",
        body = "msg $id",
        type = Message.Type.SMS,
        direction = Message.Direction.INCOMING,
        date = date,
        dateSent = date,
        read = false,
        starred = false,
        status = Message.Status.RECEIVED,
        errorCode = null,
        attachmentsCount = 0,
        subId = null,
        scheduledAt = null,
        encrypted = false,
    )

    @Test fun `a quoted message already in the window sets the jump target at once`() =
        runTest(dispatcher) {
            val h = harness()
            h.windowFlow.value = MessageWindow(
                messages = listOf(message(11L, 1_000L), message(12L, 2_000L)),
                totalCount = 2,
            )
            runCurrent()

            h.vm.jumpToQuotedMessage(11L)

            assertThat(h.vm.quoteJumpTarget.value).isEqualTo(11L)
        }

    @Test fun `a quoted message outside the window loads the window around it, then targets it`() =
        runTest(dispatcher) {
            val h = harness()
            h.windowFlow.value = MessageWindow(
                messages = listOf(message(11L, 1_000L)),
                totalCount = 2,
            )
            runCurrent()
            coEvery { h.repo.findMessageById(99L) } returns message(99L, 500L)

            h.vm.jumpToQuotedMessage(99L)
            runCurrent()

            // The target is only set after the window anchor lands
            // (see jumpToQuotedMessage), so the target proves the
            // anchor was set too.
            assertThat(h.vm.quoteJumpTarget.value).isEqualTo(99L)
        }

    @Test fun `a deleted quoted message is a silent no-op`() = runTest(dispatcher) {
        val h = harness()
        h.windowFlow.value = MessageWindow(
            messages = listOf(message(11L, 1_000L)),
            totalCount = 1,
        )
        runCurrent()
        coEvery { h.repo.findMessageById(99L) } returns null

        h.vm.jumpToQuotedMessage(99L)
        runCurrent()

        assertThat(h.vm.quoteJumpTarget.value).isNull()
    }

    @Test fun `clearQuoteJumpTarget clears the target`() = runTest(dispatcher) {
        val h = harness()
        h.windowFlow.value = MessageWindow(
            messages = listOf(message(11L, 1_000L)),
            totalCount = 1,
        )
        runCurrent()
        h.vm.jumpToQuotedMessage(11L)
        assertThat(h.vm.quoteJumpTarget.value).isEqualTo(11L)

        h.vm.clearQuoteJumpTarget()

        assertThat(h.vm.quoteJumpTarget.value).isNull()
    }

    private companion object {
        const val CONV_ID = 7L
    }
}
