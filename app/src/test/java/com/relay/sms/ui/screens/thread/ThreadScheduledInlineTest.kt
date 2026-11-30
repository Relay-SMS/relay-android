/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.relay.sms.R
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.usecase.CancelScheduledMessageUseCase
import com.relay.sms.domain.usecase.ScheduleMessageUseCase
import com.relay.sms.security.AppLockManager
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
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Round 71 item 21 — scheduled messages inline in the thread:
 * the pure rules ([ScheduledInline]) plus the ViewModel's Cancel
 * wiring ([ThreadViewModel.cancelScheduledMessage]).
 *
 * The observation itself (repository → `UiState.pendingScheduled`)
 * cannot run on plain JVM: the repository resolves through a Hilt
 * entry point that throws with a mocked context, and the
 * observation then never starts — the thread shows no inline
 * bubbles there, by design. What IS pinned here is everything
 * around it: which rows qualify, their order, the "Scheduled
 * for …" wording, and the Cancel call.
 */
class ThreadScheduledInlineTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private var previousDefaultTimeZone: TimeZone? = null

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        // The date-format test pins an absolute instant: the
        // formatter reads the default zone, so pin it to UTC for
        // the run (restored in tearDown).
        previousDefaultTimeZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @AfterEach
    fun tearDown() {
        previousDefaultTimeZone?.let { TimeZone.setDefault(it) }
        Dispatchers.resetMain()
    }

    private fun row(
        id: Long,
        conversationId: Long?,
        state: ScheduledMessage.State = ScheduledMessage.State.PENDING,
        scheduledAt: Long = 1_000L,
        clientMessageId: String? = null,
        body: String = "Test",
    ) = ScheduledMessage(
        id = id,
        conversationId = conversationId,
        addresses = listOf(PhoneAddress.of("+33612345678")),
        body = body,
        scheduledAt = scheduledAt,
        subId = null,
        state = state,
        createdAt = 0L,
        clientMessageId = clientMessageId,
    )

    /** Only this conversation's PENDING rows qualify, earliest first. */
    @Test
    fun `only this conversation's pending rows qualify, earliest first`() {
        val rows = listOf(
            row(id = 1L, conversationId = 7L, scheduledAt = 3_000L),
            row(id = 2L, conversationId = 7L, scheduledAt = 1_000L),
            // Phone-created and desktop-created alike: both land in
            // the same store, so both show inline.
            row(id = 3L, conversationId = 7L, scheduledAt = 2_000L, clientMessageId = "uuid-1"),
            row(id = 4L, conversationId = 8L, scheduledAt = 500L),
            row(id = 5L, conversationId = null, scheduledAt = 100L),
        )
        val pending = ScheduledInline.pendingScheduledForConversation(rows, 7L, false)
        assertThat(pending.map { it.id }).containsExactly(2L, 3L, 1L).inOrder()
    }

    /** Non-pending rows never render inline. */
    @Test
    fun `non-pending rows never render inline`() {
        val rows = ScheduledMessage.State.entries
            .filter { it != ScheduledMessage.State.PENDING }
            .mapIndexed { index, state ->
                row(id = 10L + index, conversationId = 7L, state = state)
            }
        assertThat(
            ScheduledInline.pendingScheduledForConversation(rows, 7L, false),
        ).isEmpty()
    }

    /** Client mode shows only this device's own schedules. */
    @Test
    fun `client mode keeps only rows created on this device`() {
        val rows = listOf(
            row(id = 1L, conversationId = 7L, clientMessageId = "uuid-1"),
            row(id = 2L, conversationId = 7L, clientMessageId = null),
        )
        val pending = ScheduledInline.pendingScheduledForConversation(rows, 7L, true)
        assertThat(pending.map { it.id }).containsExactly(1L)
    }

    /** Hub mode shows both origins — the phone-created and the desktop-created row. */
    @Test
    fun `hub mode shows phone-created and desktop-created rows alike`() {
        val rows = listOf(
            row(id = 1L, conversationId = 7L, clientMessageId = null),
            row(id = 2L, conversationId = 7L, clientMessageId = "uuid-1"),
        )
        val pending = ScheduledInline.pendingScheduledForConversation(rows, 7L, false)
        assertThat(pending.map { it.id }).containsExactly(1L, 2L).inOrder()
    }

    /** The delayed-send banner's row is excluded — the banner already shows it. */
    @Test
    fun `delayed-send row is excluded from the inline list`() {
        val rows = listOf(
            row(id = 1L, conversationId = 7L, scheduledAt = 1_000L),
            row(id = 42L, conversationId = 7L, scheduledAt = 2_000L),
        )
        val pending = ScheduledInline.pendingScheduledForConversation(
            rows,
            7L,
            false,
            delayedSendId = 42L,
        )
        assertThat(pending.map { it.id }).containsExactly(1L)
    }

    /** The reversed feed puts the latest fire time at the very bottom. */
    @Test
    fun `feed order is latest first`() {
        val rows = listOf(
            row(id = 1L, conversationId = 7L, scheduledAt = 1_000L),
            row(id = 2L, conversationId = 7L, scheduledAt = 3_000L),
            row(id = 3L, conversationId = 7L, scheduledAt = 2_000L),
        )
        assertThat(ScheduledInline.scheduledFeedOrder(rows).map { it.id })
            .containsExactly(2L, 3L, 1L).inOrder()
    }

    /** The inline "Scheduled for …" date reads exactly like the Scheduled list's. */
    @Test
    fun `scheduled-when date matches the Scheduled list screen's format`() {
        val at = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
            set(2026, Calendar.NOVEMBER, 30, 22, 49, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val expected = DateFormat
            .getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, Locale.US)
            .format(Date(at))
        assertThat(ScheduledInline.formatScheduledWhen(at, Locale.US)).isEqualTo(expected)
        // The list screen's MEDIUM/SHORT shape: "Nov 30, 2026, 10:49 PM".
        assertThat(ScheduledInline.formatScheduledWhen(at, Locale.US))
            .isEqualTo("Nov 30, 2026, 10:49 PM")
    }

    /** An empty-body MMS shows its attachment kind, never an empty bubble. */
    @Test
    fun `attachment label follows the first attachment's mime type`() {
        assertThat(ScheduledInline.scheduledAttachmentLabelRes("image/jpeg"))
            .isEqualTo(R.string.attachment_image_label)
        assertThat(ScheduledInline.scheduledAttachmentLabelRes("video/mp4"))
            .isEqualTo(R.string.attachment_video_label)
        assertThat(ScheduledInline.scheduledAttachmentLabelRes("audio/3gpp"))
            .isEqualTo(R.string.attachment_file_label)
        assertThat(ScheduledInline.scheduledAttachmentLabelRes("application/pdf"))
            .isEqualTo(R.string.attachment_file_label)
    }

    /** The scheduled items shift the messages exactly like the other leading items. */
    @Test
    fun `scheduled items shift message indices through the shared leading count`() {
        // Two scheduled bubbles + the typing row: the newest of 50
        // messages sits at LazyColumn index 3, the oldest at 52.
        val leading = 1 + 2
        assertThat(ThreadListIndexing.lazyIndexForMessage(49, 50, leading)).isEqualTo(3)
        assertThat(ThreadListIndexing.lazyIndexForMessage(0, 50, leading)).isEqualTo(52)
        assertThat(ThreadListIndexing.chronoIndexForLazy(0, 50, leading)).isNull()
        assertThat(ThreadListIndexing.chronoIndexForLazy(2, 50, leading)).isNull()
        assertThat(ThreadListIndexing.chronoIndexForLazy(3, 50, leading)).isEqualTo(49)
    }

    /** Cancel calls the cancel use case with the row id. */
    @Test
    fun `cancelScheduledMessage calls the cancel use case with the row id`() =
        runTest(dispatcher) {
            val cancelScheduled: CancelScheduledMessageUseCase = mockk()
            coEvery { cancelScheduled.invoke(any()) } returns Outcome.Success(true)
            val harness = harness(cancelScheduled = cancelScheduled)
            harness.vm.state.first { it.conversation != null }

            harness.vm.cancelScheduledMessage(42L)
            runCurrent()

            coVerify { cancelScheduled.invoke(42L) }
        }

    /** A refused cancel (already claimed by the worker) says so instead of going quiet. */
    @Test
    fun `refused cancel emits an error snackbar`() = runTest(dispatcher) {
        val cancelScheduled: CancelScheduledMessageUseCase = mockk()
        coEvery { cancelScheduled.invoke(any()) } returns Outcome.Success(false)
        val harness = harness(cancelScheduled = cancelScheduled)
        harness.vm.state.first { it.conversation != null }
        val events = mutableListOf<ThreadViewModel.Event>()
        backgroundScope.launch { harness.vm.events.toList(events) }

        harness.vm.cancelScheduledMessage(42L)
        runCurrent()

        val snackbars = events.filterIsInstance<ThreadViewModel.Event.ShowSnackbar>()
        assertThat(snackbars).hasSize(1)
        assertThat(snackbars.single().isError).isTrue()
    }

    private class Harness(val vm: ThreadViewModel)

    private fun harness(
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
        val vm = ThreadViewModel(
            savedStateHandle = SavedStateHandle(mapOf("conversationId" to conversation.id)),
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
            scheduleMessage = scheduleMessage,
            cancelScheduled = cancelScheduled,
            incomingShare = mockk(relaxed = true),
            activeConversationTracker = mockk(relaxed = true),
            context = mockk(relaxed = true),
            io = dispatcher,
            appLock = appLock,
        )
        return Harness(vm)
    }
}
