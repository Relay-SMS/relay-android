/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.relay.sms.R
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.voice.VoiceRecorder
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.SendReport
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.usecase.CancelScheduledMessageUseCase
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.ScheduleMessageUseCase
import com.relay.sms.domain.usecase.SendVoiceMmsUseCase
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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * Round 71 — the length limit is OFF by default, so a recording
 * can grow past the carrier's 280 KB MMS cap. Sending it refuses
 * up front with the specific snackbar and dispatches nothing;
 * the draft stays in Reviewing (still playable) so the user can
 * listen, then discard and re-record shorter. A clip under the
 * cap sends as before.
 */
class ThreadViewModelVoiceOversizeTest {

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
    fun `oversize voice clip - snackbar, no dispatch, draft kept`() = runTest(dispatcher) {
        val sendVoiceMmsUseCase: SendVoiceMmsUseCase = mockk(relaxed = true)
        val harness = harness(sendVoiceMms = sendVoiceMmsUseCase)
        harness.vm.state.first { it.conversation != null }
        val events = mutableListOf<ThreadViewModel.Event>()
        backgroundScope.launch { harness.vm.events.toList(events) }

        recordClip(harness, sizeBytes = 300L * 1024L)
        assertThat(harness.vm.state.value.voice)
            .isInstanceOf(ThreadViewModel.VoiceState.Reviewing::class.java)

        harness.vm.sendVoiceMms()
        runCurrent()

        assertThat(snackbars(events)).containsExactly("VOICE_TOO_LARGE")
        coVerify(exactly = 0) {
            sendVoiceMmsUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
        // The draft is preserved — the user can still listen to it.
        assertThat(harness.vm.state.value.voice)
            .isInstanceOf(ThreadViewModel.VoiceState.Reviewing::class.java)
        assertThat(harness.vm.state.value.isSendingVoice).isFalse()
    }

    @Test
    fun `under-cap voice clip - sends as before`() = runTest(dispatcher) {
        val sendVoiceMmsUseCase: SendVoiceMmsUseCase = mockk(relaxed = true)
        coEvery {
            sendVoiceMmsUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Success(SendReport(listOf(1L), emptyList(), emptyList()))
        val harness = harness(sendVoiceMms = sendVoiceMmsUseCase)
        harness.vm.state.first { it.conversation != null }
        val events = mutableListOf<ThreadViewModel.Event>()
        backgroundScope.launch { harness.vm.events.toList(events) }

        recordClip(harness, sizeBytes = 100L * 1024L)
        harness.vm.sendVoiceMms()
        runCurrent()

        coVerify(exactly = 1) {
            sendVoiceMmsUseCase.invoke(any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(snackbars(events)).containsExactly("VOICE_SENT")
        assertThat(harness.vm.state.value.voice)
            .isEqualTo(ThreadViewModel.VoiceState.Idle)
    }

    /** Drives the VM into Reviewing with a clip of [sizeBytes]. */
    private fun kotlinx.coroutines.test.TestScope.recordClip(harness: Harness, sizeBytes: Long) {
        val clip = File.createTempFile("voice-", ".3gp").apply {
            deleteOnExit()
            RandomAccessFile(this, "rw").use { it.setLength(sizeBytes) }
        }
        every { harness.voiceRecorder.record() } returns flowOf(
            VoiceRecorder.Event.Completed(
                VoiceRecorder.Result(clip, 200_000L, sizeBytes, "audio/3gpp"),
                cappedByLimit = false,
            ),
        )
        harness.vm.startVoiceRecording()
        runCurrent()
    }

    private fun snackbars(events: List<ThreadViewModel.Event>): List<String> =
        events.filterIsInstance<ThreadViewModel.Event.ShowSnackbar>().map { it.message }

    private class Harness(
        val vm: ThreadViewModel,
        val envoyer: EnvoyerMessageUseCase,
        val voiceRecorder: VoiceRecorder,
    )

    private fun harness(
        sendVoiceMms: SendVoiceMmsUseCase = mockk(relaxed = true),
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
            every { state } returns MutableStateFlow(AppSettings())
        }
        val appLock: AppLockManager = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(AppLockManager.LockState.Unlocked)
        }
        val envoyer: EnvoyerMessageUseCase = mockk(relaxed = true)
        val voiceRecorder: VoiceRecorder = mockk(relaxed = true)
        val context: Context = mockk(relaxed = true) {
            every { getString(R.string.snack_thread_voice_too_large) } returns "VOICE_TOO_LARGE"
            every { getString(R.string.snack_thread_voice_sent) } returns "VOICE_SENT"
        }
        val vm = ThreadViewModel(
            savedStateHandle = SavedStateHandle(mapOf("conversationId" to conversation.id)),
            repo = repo,
            envoyer = envoyer,
            sendVoiceMms = sendVoiceMms,
            retrySend = mockk(relaxed = true),
            markRead = mockk(relaxed = true),
            segCounter = mockk(relaxed = true),
            exportPdf = mockk(relaxed = true),
            voiceRecorder = voiceRecorder,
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
            context = context,
            io = dispatcher,
            appLock = appLock,
        )
        return Harness(vm, envoyer, voiceRecorder)
    }
}
