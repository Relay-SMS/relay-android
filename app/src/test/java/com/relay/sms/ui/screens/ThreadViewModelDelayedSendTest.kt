/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.SendingSettings
import com.relay.sms.domain.usecase.CancelScheduledMessageUseCase
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.ScheduleMessageUseCase
import com.relay.sms.security.AppLockManager
import com.relay.sms.ui.screens.thread.ThreadViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
 * Round 62 — delayed sending: with a delay set, a composer send
 * schedules instead of sending immediately (and the banner state
 * records it); cancelling inside the window cancels the schedule
 * and restores the text to the composer. With the delay off, the
 * send goes out immediately as before.
 *
 * `runCurrent` (not `advanceUntilIdle`) flushes the send: the
 * banner's self-clear job waits out the real delay on virtual
 * time, and advancing the clock would clear the banner under test.
 */
class ThreadViewModelDelayedSendTest {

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
    fun `delay on - send schedules instead of sending immediately`() = runTest(dispatcher) {
        val scheduleMessage: ScheduleMessageUseCase = mockk()
        coEvery {
            scheduleMessage.invoke(any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Success(42L)
        val harness = harness(sendDelaySeconds = 3, scheduleMessage = scheduleMessage)
        harness.vm.state.first { it.conversation != null }
        harness.vm.updateDraft("hello")
        harness.vm.send()
        runCurrent()
        assertThat(harness.vm.state.value.delayedSend?.id).isEqualTo(42L)
        assertThat(harness.vm.state.value.delayedSend?.body).isEqualTo("hello")
        assertThat(harness.vm.state.value.draft).isEmpty()
        coVerify(exactly = 0) {
            harness.envoyer.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `cancelDelayedSend cancels the schedule and restores the draft`() = runTest(dispatcher) {
        val scheduleMessage: ScheduleMessageUseCase = mockk()
        coEvery {
            scheduleMessage.invoke(any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Success(42L)
        val cancelScheduled: CancelScheduledMessageUseCase = mockk()
        coEvery { cancelScheduled.invoke(any()) } returns Outcome.Success(true)
        val harness = harness(
            sendDelaySeconds = 3,
            scheduleMessage = scheduleMessage,
            cancelScheduled = cancelScheduled,
        )
        harness.vm.state.first { it.conversation != null }
        harness.vm.updateDraft("hello")
        harness.vm.send()
        runCurrent()
        assertThat(harness.vm.state.value.delayedSend?.id).isEqualTo(42L)
        harness.vm.cancelDelayedSend()
        runCurrent()
        assertThat(harness.vm.state.value.delayedSend).isNull()
        assertThat(harness.vm.state.value.draft).isEqualTo("hello")
        coVerify { cancelScheduled.invoke(42L) }
    }

    @Test
    fun `delay off - send goes out immediately`() = runTest(dispatcher) {
        val harness = harness(sendDelaySeconds = 0)
        harness.vm.state.first { it.conversation != null }
        harness.vm.updateDraft("hello")
        harness.vm.send()
        runCurrent()
        assertThat(harness.vm.state.value.delayedSend).isNull()
        coVerify {
            harness.envoyer.invoke(any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    private class Harness(
        val vm: ThreadViewModel,
        val envoyer: EnvoyerMessageUseCase,
    )

    private fun harness(
        sendDelaySeconds: Int,
        scheduleMessage: ScheduleMessageUseCase = mockk(relaxed = true),
        cancelScheduled: CancelScheduledMessageUseCase = mockk(relaxed = true),
    ): Harness {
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
            every { state } returns MutableStateFlow(
                AppSettings().copy(sending = SendingSettings(sendDelaySeconds = sendDelaySeconds)),
            )
        }
        val appLock: AppLockManager = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppLockManager.LockState.Unlocked)
        }
        val envoyer: EnvoyerMessageUseCase = mockk(relaxed = true)
        val vm = ThreadViewModel(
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
            scheduleMessage = scheduleMessage,
            cancelScheduled = cancelScheduled,
            incomingShare = mockk(relaxed = true),
            activeConversationTracker = mockk(relaxed = true),
            context = mockk(relaxed = true),
            io = dispatcher,
            appLock = appLock,
        )
        return Harness(vm, envoyer)
    }
}
