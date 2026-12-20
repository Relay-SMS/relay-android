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
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.MessageWindow
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.settings.EncryptionSettings
import com.relay.sms.domain.usecase.MarkConversationReadUseCase
import com.relay.sms.e2e.E2eGroupStateProvider
import com.relay.sms.e2e.E2eNoticeStore
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eThreadEntryPoint
import com.relay.sms.e2e.GroupEncryptionState
import com.relay.sms.e2e.PlainReason
import com.relay.sms.e2e.PresenceEntryPoint
import com.relay.sms.e2e.PresenceManager
import com.relay.sms.e2e.PresenceSender
import com.relay.sms.e2e.PresenceSignal
import com.relay.sms.e2e.PresenceState
import com.relay.sms.e2e.ReadReceiptSender
import com.relay.sms.e2e.TypingIndicatorManager
import com.relay.sms.security.AppLockManager
import com.relay.sms.sync.client.ClientActionSender
import com.relay.sms.sync.client.ClientActionSenderEntryPoint
import com.relay.sms.ui.screens.thread.ThreadViewModel
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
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
 * Round 70 — read receipts (Kristin's redesign), ViewModel level.
 *
 * (a) LIVE READ WHILE VIEWING: the ViewModel folds the peer's
 * presence (ACTIVE for this conversation) and the read-receipts
 * toggle into [ThreadViewModel.UiState.peerViewingLiveRead],
 * which the thread screen reads to show outgoing encrypted
 * messages as "Read" in real time. The toggle being off kills
 * it even while the peer is viewing; the peer stopping viewing
 * kills it too.
 *
 * (b) LEAVE RECEIPT: leaving the thread sends ONE 0x07 receipt
 * covering everything read up to the leave — including a
 * message that arrived while the reader was ALREADY viewing,
 * after the open receipt went out (the bug: the old leave path
 * never sent a receipt once the episode had already marked
 * read, so the latecomer stayed "Delivered" on the sender's
 * phone even after the reader replied to it). Leaving with
 * nothing new sends no second receipt.
 *
 * The Hilt entry points are faked with `mockkStatic` on
 * [EntryPointAccessors] (the ViewModel resolves them lazily
 * from the context, and its constructor is at the parameter
 * cap) — the same seam the production code already treats as
 * "entry point unavailable" when resolution throws.
 */
class ThreadViewModelReadReceiptTest {

    private val dispatcher = UnconfinedTestDispatcher()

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

    // (a) — live Read from presence.

    @Test fun `peer viewing with receipts on shows live Read`() = runTest(dispatcher) {
        val h = harness(initialActiveIds = setOf(CONV_ID), initialBottomIds = setOf(CONV_ID))
        runCurrent()
        assertThat(h.vm.state.value.peerPresence).isEqualTo(ThreadViewModel.PeerPresence.Active)
        assertThat(h.vm.state.value.peerViewingLiveRead).isTrue()
    }

    @Test fun `live Read stays off when the read-receipts toggle is off`() = runTest(dispatcher) {
        val h = harness(initialActiveIds = setOf(CONV_ID), initialBottomIds = setOf(CONV_ID))
        runCurrent()
        assertThat(h.vm.state.value.peerViewingLiveRead).isTrue()
        // The header still shows the peer viewing — only the
        // live-Read derivation respects the receipts toggle.
        h.settingsFlow.value = AppSettings(
            encryption = EncryptionSettings(readReceipts = false),
        )
        runCurrent()
        assertThat(h.vm.state.value.peerPresence).isEqualTo(ThreadViewModel.PeerPresence.Active)
        assertThat(h.vm.state.value.peerViewingLiveRead).isFalse()
    }

    @Test fun `live Read turns off when the peer stops viewing`() = runTest(dispatcher) {
        val h = harness(initialActiveIds = setOf(CONV_ID), initialBottomIds = setOf(CONV_ID))
        runCurrent()
        assertThat(h.vm.state.value.peerViewingLiveRead).isTrue()
        h.activeIdsFlow.value = emptySet()
        h.bottomIdsFlow.value = emptySet()
        runCurrent()
        assertThat(h.vm.state.value.peerViewingLiveRead).isFalse()
    }

    @Test fun `scrolled peer is active but shows no live Read`() = runTest(dispatcher) {
        val h = harness(initialActiveIds = setOf(CONV_ID))
        runCurrent()
        assertThat(h.vm.state.value.peerPresence)
            .isEqualTo(ThreadViewModel.PeerPresence.Active)
        assertThat(h.vm.state.value.peerViewingLiveRead).isFalse()
    }

    @Test fun `presence on suppresses standalone receipts, claim rides presence`() =
        runTest(dispatcher) {
            val h = harness(
                settings = AppSettings(
                    encryption = EncryptionSettings(
                        presenceIndicators = true,
                        readReceipts = true,
                    ),
                ),
            )
            h.seedReadableIncoming()
            h.vm.onVisibilityChanged(true)
            advanceTimeBy(601L)
            runCurrent()
            h.vm.onVisibilityChanged(false)
            runCurrent()
            verify(exactly = 0) { h.receiptSender.sendReadReceipt(any(), any(), any()) }
            // Enter bottom + leave away, both carrying the claim.
            assertThat(h.sentPresenceSignals.map { it.state }).containsExactly(
                PresenceState.ViewingBottom,
                PresenceState.Away,
            ).inOrder()
            assertThat(h.sentPresenceSignals.all { it.readUpToMs > 0L }).isTrue()
        }

    // (b) — the leave receipt.

    @Test fun `leaving sends a receipt covering a message that arrived while viewing`() =
        runTest(dispatcher) {
            val h = harness()
            h.seedReadableIncoming()
            h.vm.onVisibilityChanged(true)
            // The open receipt goes out after the 600 ms deferred
            // mark-read.
            advanceTimeBy(601L)
            runCurrent()
            verify(exactly = 1) { h.receiptSender.sendReadReceipt(any(), any(), any()) }
            val openReadUpToMs = h.sentReadUpTos.single()
            // "Ok cool" arrives while the reader is already
            // viewing — after the open receipt went out. Its date
            // is past the open watermark (the wall clock cannot
            // advance under virtual time, so the date stands in
            // for "arrived after the open receipt").
            val lateIncoming = incomingMessage(date = openReadUpToMs + 10_000L)
            h.windowFlow.value = MessageWindow(messages = listOf(lateIncoming), totalCount = 1)
            runCurrent()
            // Leaving sends exactly one more receipt, covering
            // the latecomer — and still marks read exactly once
            // for the episode.
            h.vm.onVisibilityChanged(false)
            runCurrent()
            verify(exactly = 2) { h.receiptSender.sendReadReceipt(any(), any(), any()) }
            assertThat(h.sentReadUpTos.last()).isAtLeast(lateIncoming.date)
            coVerify(exactly = 1) { h.markRead.invoke(CONV_ID) }
        }

    @Test fun `leaving with nothing new sends no second receipt`() = runTest(dispatcher) {
        val h = harness()
        h.seedReadableIncoming()
        h.vm.onVisibilityChanged(true)
        advanceTimeBy(601L)
        runCurrent()
        verify(exactly = 1) { h.receiptSender.sendReadReceipt(any(), any(), any()) }
        h.vm.onVisibilityChanged(false)
        runCurrent()
        // The open receipt already made the reads durable — the
        // leave is a duplicate, not a second receipt.
        verify(exactly = 1) { h.receiptSender.sendReadReceipt(any(), any(), any()) }
        coVerify(exactly = 1) { h.markRead.invoke(CONV_ID) }
    }

    @Test fun `leaving before the deferred mark-read still sends one receipt`() =
        runTest(dispatcher) {
            val h = harness()
            h.vm.onVisibilityChanged(true)
            val incoming = incomingMessage(date = System.currentTimeMillis())
            h.windowFlow.value = MessageWindow(messages = listOf(incoming), totalCount = 1)
            runCurrent()
            // Leave before the 600 ms job fires: the immediate
            // mark-read runs instead, and the leave receipt goes
            // out with it — one receipt, covering the message.
            h.vm.onVisibilityChanged(false)
            runCurrent()
            verify(exactly = 1) { h.receiptSender.sendReadReceipt(any(), any(), any()) }
            assertThat(h.sentReadUpTos.single()).isAtLeast(incoming.date)
            coVerify(exactly = 1) { h.markRead.invoke(CONV_ID) }
        }

    // (c) — Gap 4c: group receipts in client mode.

    @Test fun `client mode group sends the group receipt through the client sender, not the hub radio`() =
        runTest(dispatcher) {
            val clientSender = clientSenderReturning(true)
            val h = harness(
                conversation = groupConversation(),
                settings = AppSettings(
                    mode = DeviceMode.CLIENT,
                    encryption = EncryptionSettings(presenceIndicators = false),
                ),
                groupState = GroupEncryptionState.Encrypted,
                clientSender = clientSender,
            )
            h.seedReadableIncoming()
            runCurrent()
            h.vm.onVisibilityChanged(true)
            advanceTimeBy(601L)
            runCurrent()
            coVerify(exactly = 1) { clientSender.sendGroupReadReceipt(CONV_ID, any()) }
            coVerify(exactly = 0) { h.receiptSender.sendGroupReadReceipt(any(), any(), any()) }
            verify(exactly = 0) { h.receiptSender.sendReadReceipt(any(), any(), any()) }
            // Leaving stops the presence heartbeat: without it
            // runTest's terminal advanceUntilIdle would spin the
            // 1 s ticker forever (the window is empty, so leaving
            // sends no second receipt).
            h.vm.onVisibilityChanged(false)
            runCurrent()
        }

    @Test fun `client mode group leaving with nothing new sends no second receipt`() =
        runTest(dispatcher) {
            val clientSender = clientSenderReturning(true)
            val h = harness(
                conversation = groupConversation(),
                settings = AppSettings(
                    mode = DeviceMode.CLIENT,
                    encryption = EncryptionSettings(presenceIndicators = false),
                ),
                groupState = GroupEncryptionState.Encrypted,
                clientSender = clientSender,
            )
            h.windowFlow.value = MessageWindow(
                messages = listOf(incomingMessage(date = System.currentTimeMillis())),
                totalCount = 1,
            )
            runCurrent()
            h.vm.onVisibilityChanged(true)
            advanceTimeBy(601L)
            runCurrent()
            coVerify(exactly = 1) { clientSender.sendGroupReadReceipt(CONV_ID, any()) }
            // The open receipt recorded the watermark, so the
            // leave gate sees nothing new and sends nothing.
            h.vm.onVisibilityChanged(false)
            runCurrent()
            coVerify(exactly = 1) { clientSender.sendGroupReadReceipt(CONV_ID, any()) }
        }

    @Test fun `client mode group send failure leaves the watermark unrecorded, so leaving retries`() =
        runTest(dispatcher) {
            val clientSender = clientSenderReturning(false)
            val h = harness(
                conversation = groupConversation(),
                settings = AppSettings(
                    mode = DeviceMode.CLIENT,
                    encryption = EncryptionSettings(presenceIndicators = false),
                ),
                groupState = GroupEncryptionState.Encrypted,
                clientSender = clientSender,
            )
            h.windowFlow.value = MessageWindow(
                messages = listOf(incomingMessage(date = System.currentTimeMillis())),
                totalCount = 1,
            )
            runCurrent()
            h.vm.onVisibilityChanged(true)
            advanceTimeBy(601L)
            runCurrent()
            coVerify(exactly = 1) { clientSender.sendGroupReadReceipt(CONV_ID, any()) }
            // The failed send recorded no watermark, so the
            // leave gate still sees the incoming as new and the
            // receipt goes out again.
            h.vm.onVisibilityChanged(false)
            runCurrent()
            coVerify(exactly = 2) { clientSender.sendGroupReadReceipt(CONV_ID, any()) }
        }

    @Test fun `client mode group without a client sender sends nothing`() =
        runTest(dispatcher) {
            val h = harness(
                conversation = groupConversation(),
                settings = AppSettings(
                    mode = DeviceMode.CLIENT,
                    encryption = EncryptionSettings(presenceIndicators = false),
                ),
                groupState = GroupEncryptionState.Encrypted,
            )
            h.seedReadableIncoming()
            runCurrent()
            h.vm.onVisibilityChanged(true)
            advanceTimeBy(601L)
            runCurrent()
            coVerify(exactly = 0) { h.receiptSender.sendGroupReadReceipt(any(), any(), any()) }
            verify(exactly = 0) { h.receiptSender.sendReadReceipt(any(), any(), any()) }
            // Leaving stops the presence heartbeat: without it
            // runTest's terminal advanceUntilIdle would spin the
            // 1 s ticker forever (the window is empty, so leaving
            // sends no second receipt).
            h.vm.onVisibilityChanged(false)
            runCurrent()
        }

    @Test fun `hub mode group still sends through the local receipt sender`() =
        runTest(dispatcher) {
            val h = harness(
                conversation = groupConversation(),
                groupState = GroupEncryptionState.Encrypted,
            )
            // Honest watermark: a receipt needs a readable
            // incoming message to cover — an empty window (or
            // only decrypt-failed rows) sends nothing.
            h.seedReadableIncoming()
            runCurrent()
            h.vm.onVisibilityChanged(true)
            advanceTimeBy(601L)
            runCurrent()
            coVerify(exactly = 1) { h.receiptSender.sendGroupReadReceipt(any(), any(), any()) }
            // Leaving stops the presence heartbeat: without it
            // runTest's terminal advanceUntilIdle would spin the
            // 1 s ticker forever (the window is empty, so leaving
            // sends no second receipt).
            h.vm.onVisibilityChanged(false)
            runCurrent()
        }

    @Test fun `hub mode group with only a decrypt-failed incoming sends no receipt`() =
        runTest(dispatcher) {
            val h = harness(
                conversation = groupConversation(),
                groupState = GroupEncryptionState.Encrypted,
            )
            h.windowFlow.value = MessageWindow(
                messages = listOf(
                    incomingMessage(
                        date = System.currentTimeMillis(),
                        decryptFailed = true,
                    ),
                ),
                totalCount = 1,
            )
            runCurrent()
            h.vm.onVisibilityChanged(true)
            advanceTimeBy(601L)
            runCurrent()
            coVerify(exactly = 0) { h.receiptSender.sendGroupReadReceipt(any(), any(), any()) }
            h.vm.onVisibilityChanged(false)
            runCurrent()
        }

    // (d) — Gap 7: tablet encryption details panel. The screen
    // used to null both E2E states out in client mode, so the
    // details panel showed no encryption row on a linked device.
    // The states themselves were already there: the peer state is
    // derived from the mirrored peer store and the group state
    // from the mirrored group state (gap 1), so the screen now
    // passes them through in client mode too. These tests pin
    // the premise — the ViewModel exposes the mirrored states
    // while in client mode — so the panel has a row to render.

    @Test fun `client mode 1to1 thread exposes the mirrored peer state`() =
        runTest(dispatcher) {
            val h = harness(settings = AppSettings(mode = DeviceMode.CLIENT))
            runCurrent()
            assertThat(h.vm.state.value.isClientMode).isTrue()
            assertThat(h.vm.state.value.e2ePeerState).isEqualTo(E2ePeerState.ENCRYPTED)
        }

    @Test fun `client mode group thread exposes the mirrored group state and no peer state`() =
        runTest(dispatcher) {
            val h = harness(
                conversation = groupConversation(),
                settings = AppSettings(
                    mode = DeviceMode.CLIENT,
                    encryption = EncryptionSettings(presenceIndicators = false),
                ),
                groupState = GroupEncryptionState.Encrypted,
            )
            runCurrent()
            assertThat(h.vm.state.value.isClientMode).isTrue()
            assertThat(h.vm.state.value.e2eGroupState).isEqualTo(GroupEncryptionState.Encrypted)
            // Groups have no single peer: the peer row stays
            // UNKNOWN, so the panel shows the group row only.
            assertThat(h.vm.state.value.e2ePeerState).isEqualTo(E2ePeerState.UNKNOWN)
        }

    private fun clientSenderReturning(result: Boolean): ClientActionSender = mockk {
        coEvery { sendGroupReadReceipt(any(), any()) } returns result
    }

    private fun groupConversation(): Conversation = Conversation(
        id = CONV_ID,
        threadId = null,
        addresses = listOf(PhoneAddress.of("+33612345678"), PhoneAddress.of("+33687654321")),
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

    private fun incomingMessage(date: Long, decryptFailed: Boolean = false): Message = Message(
        id = 11L,
        conversationId = CONV_ID,
        address = "+33612345678",
        body = "Ok cool",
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
        encrypted = true,
        decryptFailed = decryptFailed,
    )

    /** Seed one readable incoming message for the honest watermark to cover. */
    private fun Harness.seedReadableIncoming() {
        windowFlow.value = MessageWindow(
            messages = listOf(incomingMessage(date = System.currentTimeMillis())),
            totalCount = 1,
        )
    }

    private class Harness(
        val vm: ThreadViewModel,
        val markRead: MarkConversationReadUseCase,
        val receiptSender: ReadReceiptSender,
        val sentReadUpTos: MutableList<Long>,
        val settingsFlow: MutableStateFlow<AppSettings>,
        val windowFlow: MutableStateFlow<MessageWindow>,
        val activeIdsFlow: MutableStateFlow<Set<Long>>,
        val bottomIdsFlow: MutableStateFlow<Set<Long>>,
        val sentPresenceSignals: MutableList<PresenceSignal>,
        val clientSender: ClientActionSender?,
    )

    private fun harness(
        initialActiveIds: Set<Long> = emptySet(),
        initialBottomIds: Set<Long> = emptySet(),
        conversation: Conversation = Conversation(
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
        ),
        // Presence off by default: the receipt tests exercise
        // the fallback open/leave receipts. Presence-on
        // suppression has its own test above.
        settings: AppSettings = AppSettings(
            encryption = EncryptionSettings(presenceIndicators = false),
        ),
        groupState: GroupEncryptionState =
            GroupEncryptionState.Plain(PlainReason.NOT_A_GROUP, emptyList()),
        clientSender: ClientActionSender? = null,
    ): Harness {
        val settingsFlow = MutableStateFlow(settings)
        val settings: SettingsRepository = mockk(relaxed = true) {
            every { state } returns settingsFlow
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
        val markRead: MarkConversationReadUseCase = mockk(relaxed = true)

        // E2E entry point: an ENCRYPTED peer (so the receipt gate
        // is open), no typing, no notices, a group state of "not
        // a group", and a recording receipt sender.
        val sentReadUpTos = mutableListOf<Long>()
        val receiptSender: ReadReceiptSender = mockk {
            every { sendReadReceipt(any(), any(), capture(sentReadUpTos)) } returns true
        }
        coEvery { receiptSender.sendGroupReadReceipt(any(), any(), any()) } returns true
        val peerRepository: E2ePeerRepository = mockk {
            every { observeAllPeers() } returns flowOf(emptyList())
            every { observePeer(any()) } returns flowOf(
                E2ePeerEntity(address = "+33612345678", state = E2ePeerState.ENCRYPTED, updatedAt = 0L),
            )
        }
        val typingManager: TypingIndicatorManager = mockk {
            every { typingConversationIds } returns MutableStateFlow<Set<Long>>(emptySet())
            every { typingSenders } returns MutableStateFlow<Map<Long, Set<String>>>(emptyMap())
        }
        val groupStateProvider: E2eGroupStateProvider = mockk {
            every { observeGroupState(any()) } returns flowOf(groupState)
        }
        val noticeStore: E2eNoticeStore = mockk {
            every { observeNotices(any()) } returns flowOf(emptyList())
        }
        val e2e: E2eThreadEntryPoint = mockk(relaxed = true) {
            every { peerRepository() } returns peerRepository
            every { typingManager() } returns typingManager
            every { groupStateProvider() } returns groupStateProvider
            every { noticeStore() } returns noticeStore
            every { readReceiptSender() } returns receiptSender
        }
        every {
            EntryPointAccessors.fromApplication(any(), E2eThreadEntryPoint::class.java)
        } returns e2e

        // Presence entry point: the store's active set is driven
        // by the harness flow, so tests can flip the peer
        // between viewing and gone.
        val activeIdsFlow = MutableStateFlow(initialActiveIds)
        val bottomIdsFlow = MutableStateFlow(initialBottomIds)
        val lastSeenFlow = MutableStateFlow(
            mapOf(CONV_ID to System.currentTimeMillis()),
        )
        val presenceManager: PresenceManager = mockk {
            every { activeConversationIds } returns activeIdsFlow
            every { lastSeenMs } returns lastSeenFlow
            every { isActive(any()) } answers { activeIdsFlow.value.contains(firstArg<Long>()) }
            every { lastSeenMsFor(any()) } answers { lastSeenFlow.value[firstArg<Long>()] }
            // Round 72 — group presence: the ViewModel also
            // collects the per-member flows; these are 1:1 tests,
            // so both stay empty.
            every { groupActiveSenders } returns MutableStateFlow(emptyMap<Long, Set<String>>())
            every { groupLastSeenMs } returns MutableStateFlow(emptyMap<Pair<Long, String>, Long>())
            every { groupActiveSendersFor(any()) } returns emptySet()
            every { bottomConversationIds } returns bottomIdsFlow
            every { groupBottomSenders } returns
                MutableStateFlow(emptyMap<Long, Set<String>>())
            every { isBottom(any()) } answers {
                bottomIdsFlow.value.contains(firstArg<Long>())
            }
            every { groupBottomSendersFor(any()) } returns emptySet()
        }
        val sentPresenceSignals = mutableListOf<PresenceSignal>()
        val presenceSender: PresenceSender = mockk {
            every {
                sendPresence(any(), any(), capture(sentPresenceSignals), any(), any())
            } returns true
            // Hub group presence (quick re-enter grace): entering
            // cancels a held group STOP synchronously, leaving
            // schedules one, and the VIEWING itself rides the
            // suspend group send.
            every { cancelPendingGroupStop(any()) } returns true
            every { scheduleGroupPresenceStop(any(), any(), any()) } returns true
            coEvery {
                sendGroupPresence(any(), any(), any<PresenceSignal>(), any())
            } returns true
        }
        val presence: PresenceEntryPoint = mockk(relaxed = true) {
            every { presenceManager() } returns presenceManager
            every { presenceSender() } returns presenceSender
        }
        every {
            EntryPointAccessors.fromApplication(any(), PresenceEntryPoint::class.java)
        } returns presence

        // Gap 4c — the client write-back sender, only when the
        // test supplies one: without it the entry-point lookup
        // throws, which is the production "sender unavailable"
        // path (the receipt is simply not sent).
        if (clientSender != null) {
            val clientEntryPoint: ClientActionSenderEntryPoint = mockk {
                every { clientActionSender() } returns clientSender
            }
            every {
                EntryPointAccessors.fromApplication(
                    any(),
                    ClientActionSenderEntryPoint::class.java,
                )
            } returns clientEntryPoint
        }

        val vm = ThreadViewModel(
            savedStateHandle = SavedStateHandle(mapOf("conversationId" to CONV_ID)),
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
        return Harness(
            vm = vm,
            markRead = markRead,
            receiptSender = receiptSender,
            sentReadUpTos = sentReadUpTos,
            settingsFlow = settingsFlow,
            windowFlow = windowFlow,
            activeIdsFlow = activeIdsFlow,
            bottomIdsFlow = bottomIdsFlow,
            sentPresenceSignals = sentPresenceSignals,
            clientSender = clientSender,
        )
    }

    private companion object {
        const val CONV_ID = 7L
    }
}
