/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.SendReport
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.security.AppLockManager
import com.relay.sms.ui.screens.thread.ThreadViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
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
 * The optimistic composer: a text send clears the draft at tap
 * time, not when the dispatch returns (an encrypted send
 * encrypts, fragments and fans out in between — the composer
 * used to sit on the sent text for that whole window). A failed
 * dispatch restores the draft when the composer is still empty,
 * so the failure semantics of clear-on-success are kept.
 */
class ThreadViewModelOptimisticSendTest {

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
    fun `draft clears while the dispatch is still in flight`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Outcome<SendReport>>()
        val vm = harness(gate)
        vm.state.first { it.conversation != null }
        vm.updateDraft("hello")
        vm.send()
        runCurrent()
        // The dispatch has not returned, but the composer is
        // already clear.
        assertThat(vm.state.value.isSending).isTrue()
        assertThat(vm.state.value.draft).isEmpty()
        gate.complete(
            Outcome.Success(
                SendReport(dispatched = listOf(1L), failed = emptyList(), blocked = emptyList()),
            ),
        )
        runCurrent()
        assertThat(vm.state.value.isSending).isFalse()
        assertThat(vm.state.value.draft).isEmpty()
    }

    @Test
    fun `failed dispatch restores the draft`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Outcome<SendReport>>()
        val vm = harness(gate)
        vm.state.first { it.conversation != null }
        vm.updateDraft("hello")
        vm.send()
        runCurrent()
        assertThat(vm.state.value.draft).isEmpty()
        gate.complete(Outcome.Failure(AppError.Telephony("no radio")))
        runCurrent()
        assertThat(vm.state.value.isSending).isFalse()
        assertThat(vm.state.value.draft).isEqualTo("hello")
    }

    @Test
    fun `failed dispatch never clobbers a newer draft`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Outcome<SendReport>>()
        val vm = harness(gate)
        vm.state.first { it.conversation != null }
        vm.updateDraft("hello")
        vm.send()
        runCurrent()
        vm.updateDraft("next message")
        gate.complete(Outcome.Failure(AppError.Telephony("no radio")))
        runCurrent()
        assertThat(vm.state.value.draft).isEqualTo("next message")
    }

    private fun harness(gate: CompletableDeferred<Outcome<SendReport>>): ThreadViewModel {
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
            every { observeMessagesWindow(any(), any()) } returns emptyFlow()
        }
        val settings: SettingsRepository = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppSettings())
        }
        val appLock: AppLockManager = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppLockManager.LockState.Unlocked)
        }
        val envoyer: EnvoyerMessageUseCase = mockk(relaxed = true)
        coEvery {
            envoyer.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers { gate.await() }
        return ThreadViewModel(
            savedStateHandle = SavedStateHandle(mapOf("conversationId" to conversation.id)),
            repo = repo,
            envoyer = envoyer,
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
    }
}
