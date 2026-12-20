/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.repository.ConversationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Bottom/scrolled presence (Kristin 2026-12-19): viewing at
 * the bottom (within two screen lengths) auto-reads, scrolled
 * beyond that does not, and state-change packets carry the
 * read claim instead of a read SMS per text.
 */
class PresenceBottomTest {

    private val address = "+33612345678"
    private val now = 1_800_000_000_000L

    // -- leeway + debounce policy ------------------------------

    @Test
    fun `within two screen lengths is still bottom`() {
        assertThat(PresencePolicy.withinBottomLeeway(false, 0f, 1000)).isTrue()
        assertThat(PresencePolicy.withinBottomLeeway(false, 1999f, 1000)).isTrue()
        assertThat(PresencePolicy.withinBottomLeeway(false, 2000f, 1000)).isTrue()
        assertThat(PresencePolicy.withinBottomLeeway(false, 2001f, 1000)).isFalse()
        assertThat(PresencePolicy.withinBottomLeeway(false, 5000f, 1000)).isFalse()
        // Newest visible always counts, whatever the estimate says.
        assertThat(PresencePolicy.withinBottomLeeway(true, 5000f, 1000)).isTrue()
        // Unmeasured first frame: thread opens at the bottom.
        assertThat(PresencePolicy.withinBottomLeeway(false, 5000f, 0)).isTrue()
    }

    @Test
    fun `a transition commits only after the debounce`() {
        assertThat(PresencePolicy.STATE_DEBOUNCE_MS).isEqualTo(2_000L)
        assertThat(PresencePolicy.stateTransitionDue(now, now)).isFalse()
        assertThat(PresencePolicy.stateTransitionDue(now, now + 1_999L)).isFalse()
        assertThat(PresencePolicy.stateTransitionDue(now, now + 2_000L)).isTrue()
    }

    @Test
    fun `effective state is any bottom else any scrolled else away`() {
        assertThat(
            PresenceState.effective(
                listOf(PresenceState.ViewingScrolled, PresenceState.ViewingBottom),
            ),
        ).isEqualTo(PresenceState.ViewingBottom)
        assertThat(
            PresenceState.effective(
                listOf(PresenceState.Away, PresenceState.ViewingScrolled),
            ),
        ).isEqualTo(PresenceState.ViewingScrolled)
        assertThat(PresenceState.effective(emptyList())).isEqualTo(PresenceState.Away)
    }

    // -- manager ------------------------------------------------

    @Test
    fun `bottom and scrolled are both active, only bottom is bottom`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(7L, true, now, state = PresenceState.ViewingScrolled)
        assertThat(manager.isActive(7L)).isTrue()
        assertThat(manager.isBottom(7L)).isFalse()
        manager.onPresenceReceived(7L, true, now, state = PresenceState.ViewingBottom)
        assertThat(manager.isBottom(7L)).isTrue()
        manager.onPresenceReceived(7L, false, now, state = PresenceState.Away)
        assertThat(manager.isActive(7L)).isFalse()
        assertThat(manager.isBottom(7L)).isFalse()
    }

    @Test
    fun `expiry clears bottom with active`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(7L, true, now, state = PresenceState.ViewingBottom)
        assertThat(manager.isBottom(7L)).isTrue()
        advanceTimeBy(PresencePolicy.ACTIVE_WINDOW_MS + 1L)
        runCurrent()
        assertThat(manager.isActive(7L)).isFalse()
        assertThat(manager.isBottom(7L)).isFalse()
    }

    @Test
    fun `group bottom is per member`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onGroupPresenceReceived(
            7L,
            address,
            true,
            now,
            state = PresenceState.ViewingBottom,
        )
        manager.onGroupPresenceReceived(
            7L,
            "+33699999999",
            true,
            now,
            state = PresenceState.ViewingScrolled,
        )
        assertThat(manager.isGroupMemberBottom(7L, address)).isTrue()
        assertThat(manager.isGroupMemberBottom(7L, "+33699999999")).isFalse()
        assertThat(manager.anyGroupMemberBottom(7L)).isTrue()
        manager.onGroupPresenceReceived(
            7L,
            address,
            false,
            now,
            state = PresenceState.Away,
        )
        assertThat(manager.anyGroupMemberBottom(7L)).isFalse()
        assertThat(manager.isGroupMemberActive(7L, "+33699999999")).isTrue()
    }

    @Test
    fun `snapshot state restores bottom only when explicit`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.applySnapshot(
            mapOf(7L to now, 8L to now),
            nowMs = now,
            states = mapOf(7L to PresenceState.ViewingBottom),
        )
        assertThat(manager.isBottom(7L)).isTrue()
        // Stateless (old hub) entry: active, never bottom.
        assertThat(manager.isActive(8L)).isTrue()
        assertThat(manager.isBottom(8L)).isFalse()
        assertThat(manager.activeStateFor(7L)).isEqualTo(PresenceState.ViewingBottom)
        assertThat(manager.activeStateFor(8L)).isEqualTo(PresenceState.ViewingScrolled)
    }

    // -- sender --------------------------------------------------

    private fun senderPair(): Pair<RecordingDataSmsSender, PresenceSender> {
        val sender = RecordingDataSmsSender()
        var clock = now
        val presence = PresenceSender(sender, mockk()).apply {
            nowMs = { clock }
            stopGraceMs = 50L
        }
        return sender to presence
    }

    @Test
    fun `bottom to scrolled transition is never coalesced`() {
        val (sender, presence) = senderPair()
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.ViewingBottom, now - 1000L),
        )
        // Seconds later, well inside the coalesce window.
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.ViewingScrolled, now - 1000L),
        )
        assertThat(sender.sent).hasSize(2)
        assertThat(PresencePacket.decodeSignal(sender.sent[1].data)?.state)
            .isEqualTo(PresenceState.ViewingScrolled)
        // Same-state repeat coalesces; return to bottom sends.
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.ViewingScrolled, now - 1000L),
        )
        assertThat(sender.sent).hasSize(2)
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.ViewingBottom, now),
        )
        assertThat(sender.sent).hasSize(3)
        assertThat(PresencePacket.decodeSignal(sender.sent[2].data)?.readUpToMs)
            .isEqualTo(now)
    }

    @Test
    fun `phone bottom wins over linked scrolled, leaving sends scrolled`() {
        val (sender, presence) = senderPair()
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.ViewingBottom, now),
        )
        // Desktop scrolled: effective stays bottom, no packet.
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.ViewingScrolled, now),
            linkedOrigin = true,
        )
        assertThat(sender.sent).hasSize(1)
        // Phone leaves: desktop is still scrolled there, so
        // the peer gets the scrolled transition, not away.
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.Away, now),
        )
        assertThat(sender.sent).hasSize(2)
        assertThat(PresencePacket.decodeSignal(sender.sent[1].data)?.state)
            .isEqualTo(PresenceState.ViewingScrolled)
        // Desktop leaves too: away, with the claim.
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.Away, now),
            linkedOrigin = true,
        )
        assertThat(sender.sent).hasSize(3)
        val away = PresencePacket.decodeSignal(sender.sent[2].data)
        assertThat(away?.state).isEqualTo(PresenceState.Away)
        assertThat(away?.readUpToMs).isEqualTo(now)
    }

    @Test
    fun `linked away while phone at bottom sends nothing`() {
        val (sender, presence) = senderPair()
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.ViewingBottom, now),
        )
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.Away, now),
            linkedOrigin = true,
        )
        assertThat(sender.sent).hasSize(1)
    }

    @Test
    fun `held away packet carries the latest read claim`() {
        val (sender, presence) = senderPair()
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.ViewingBottom, now - 5000L),
        )
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.Away, now - 4000L),
            stopGrace = true,
        )
        // A later leave (linked) updates the held claim.
        presence.sendPresence(
            address,
            null,
            PresenceSignal(PresenceState.Away, now),
            linkedOrigin = true,
            stopGrace = true,
        )
        assertThat(sender.sent).hasSize(1)
        Thread.sleep(200L)
        assertThat(sender.sent).hasSize(2)
        val away = PresencePacket.decodeSignal(sender.sent[1].data)
        assertThat(away?.state).isEqualTo(PresenceState.Away)
        assertThat(away?.readUpToMs).isEqualTo(now)
    }

    @Test
    fun `boot answer away carries no read claim`() {
        val (sender, presence) = senderPair()
        presence.sendBootAnswerStop(address, null)
        assertThat(sender.sent).hasSize(1)
        val decoded = PresencePacket.decodeSignal(sender.sent.single().data)
        assertThat(decoded?.state).isEqualTo(PresenceState.Away)
        assertThat(decoded?.readUpToMs).isEqualTo(0L)
    }

    // -- receiver read marking -----------------------------------

    @Test
    fun `a state packet read claim marks outgoing read like a receipt`() = runTest {
        val manager = PresenceManager(this, null, null)
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
        val harness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            conversationRepo = repo,
        )
        coEvery { harness.messageDao.findByE2eMessageId(any()) } returns emptyList()
        coEvery {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        } returns 1

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(
                PresenceSignal(PresenceState.ViewingScrolled, now - 60_000L),
            ),
            3,
            now,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isTrue()
        assertThat(manager.isBottom(HANDLER_CONV_ID)).isFalse()
        // Watermark-only claim gets the carrier-second tolerance.
        coVerify {
            harness.messageDao.markOutgoingReadUpTo(
                HANDLER_CONV_ID,
                now - 60_000L + 999L,
                now,
            )
        }
    }

    @Test
    fun `a state packet with no claim marks nothing`() = runTest {
        val manager = PresenceManager(this, null, null)
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
        val harness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            conversationRepo = repo,
        )
        harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(PresenceSignal(PresenceState.ViewingBottom)),
            3,
            now,
        )
        assertThat(manager.isBottom(HANDLER_CONV_ID)).isTrue()
        coVerify(exactly = 0) {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        }
    }
}
