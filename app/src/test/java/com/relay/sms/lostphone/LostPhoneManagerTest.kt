/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.lostphone

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SecurityStore
import com.relay.sms.data.location.LocationResolver
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.sender.SmsSender
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * The trigger path end to end at the manager seam: setup save, then
 * the exact-phrase text. Kristin’s first device test (2026-12-28)
 * got silence with no way to tell which gate said no, so every
 * matched outcome is pinned here: reply, gate-blocked (hidden +
 * recorded), location failure (unavailable reply, never silence),
 * and send failure (hidden + recorded, phrase never rendered).
 */
class LostPhoneManagerTest {

    private val phrase = "correct horse battery staple"

    private class FakeSettings(initial: AppSettings) : AppSettingsSource {
        private val mutable = MutableStateFlow(initial)
        var unreadable: Boolean = false
        override val flow: Flow<AppSettings> = mutable
        override val state: StateFlow<AppSettings> = mutable
        override suspend fun hydratedOrNull(): AppSettings? =
            if (unreadable) null else mutable.value
        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            mutable.value = transform(mutable.value)
        }
    }

    private class FakeSender(var fail: Boolean = false) : SmsSender {
        val sent = mutableListOf<Pair<String, String>>()
        override fun send(
            localMessageId: Long,
            destination: String,
            text: String,
            subId: Int?,
            requestDeliveryReport: Boolean,
            attempt: Int,
        ): Outcome<Unit> {
            if (fail) return Outcome.Failure(AppError.Telephony("no radio"))
            sent += destination to text
            return Outcome.Success(Unit)
        }
    }

    private class Harness(
        val manager: LostPhoneManager,
        val settings: FakeSettings,
        val sender: FakeSender,
        val attempts: MutableList<String>,
        val location: LocationResolver,
    )

    private fun harness(
        enabled: Boolean = false,
        mode: DeviceMode = DeviceMode.HUB,
        pro: Boolean = true,
        replyTimes: List<Long> = emptyList(),
        gate: E2eSendGate? = null,
    ): Harness {
        ProEntitlement.publish(Entitlement(pro = pro))
        val settings = FakeSettings(
            AppSettings(
                mode = mode,
                security = AppSettings().security.copy(lostPhoneEnabled = enabled),
            ),
        )
        var verifier: SecurityStore.PinSnapshot? = null
        val attempts = mutableListOf<String>()
        val securityStore = mockk<SecurityStore>()
        every { securityStore.lostPhoneFlow } returns
            MutableStateFlow(SecurityStore.LostPhoneState(false, 0L, null))
        coEvery { securityStore.setLostPhonePhrase(any(), any(), any()) } answers {
            verifier = SecurityStore.PinSnapshot(
                firstArg(),
                secondArg(),
                thirdArg(),
            )
        }
        coEvery { securityStore.lostPhoneSnapshot() } answers { verifier }
        coEvery { securityStore.lostPhoneReplyTimes() } returns replyTimes
        coEvery { securityStore.recordLostPhoneTrigger(any(), any(), any()) } just Runs
        coEvery { securityStore.recordLostPhoneAttempt(any(), any()) } answers {
            attempts += secondArg<String>()
        }
        val location = mockk<LocationResolver>()
        coEvery { location.getCurrentLocation(any()) } returns null
        every { location.lastKnownLocation() } returns null
        val wakeLock = mockk<PowerManager.WakeLock>()
        every { wakeLock.setReferenceCounted(false) } just Runs
        every { wakeLock.acquire(any<Long>()) } just Runs
        every { wakeLock.isHeld } returns true
        every { wakeLock.release() } just Runs
        val powerManager = mockk<PowerManager>()
        every {
            powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, any())
        } returns wakeLock
        val context = mockk<Context>()
        every { context.getSystemService(PowerManager::class.java) } returns powerManager
        every { context.getSystemService(BatteryManager::class.java) } returns null
        val sender = FakeSender()
        return Harness(
            manager = LostPhoneManager(
                context,
                settings,
                securityStore,
                location,
                sender,
                gate?.let { g -> dagger.Lazy { g } },
            ),
            settings = settings,
            sender = sender,
            attempts = attempts,
            location = location,
        )
    }

    @AfterEach
    fun resetEntitlement() {
        ProEntitlement.publish(Entitlement.FREE)
    }

    @Test
    fun `setup save then exact phrase replies and is handled`() = runTest {
        val h = harness(enabled = false)
        h.manager.savePhrase(phrase, enableAfter = true)
        assertThat(h.settings.state.value.security.lostPhoneEnabled).isTrue()

        val handled = h.manager.handleIncoming("+15551234567", phrase, null)

        assertThat(handled).isTrue()
        assertThat(h.sender.sent).hasSize(1)
        assertThat(h.sender.sent.single().first).isEqualTo("+15551234567")
        assertThat(h.sender.sent.single().second).contains("location unavailable")
        assertThat(h.attempts).containsExactly("REPLIED_LOCATION_UNAVAILABLE")
    }

    @Test
    fun `wrong phrase is ordinary text and sends nothing`() = runTest {
        val h = harness()
        h.manager.savePhrase(phrase, enableAfter = true)

        val handled = h.manager.handleIncoming(
            "+15551234567",
            "wrong phrase entirely here now",
            null,
        )

        assertThat(handled).isFalse()
        assertThat(h.sender.sent).isEmpty()
        assertThat(h.attempts).isEmpty()
    }

    @Test
    fun `matched phrase while disabled is hidden and recorded, no reply`() = runTest {
        val h = harness(enabled = false)
        h.manager.savePhrase(phrase, enableAfter = false)

        val handled = h.manager.handleIncoming("+15551234567", phrase, null)

        assertThat(handled).isTrue()
        assertThat(h.sender.sent).isEmpty()
        assertThat(h.attempts).containsExactly("DISABLED")
    }

    @Test
    fun `matched phrase without pro is hidden and recorded, no reply`() = runTest {
        val h = harness(pro = false)
        h.manager.savePhrase(phrase, enableAfter = true)

        val handled = h.manager.handleIncoming("+15551234567", phrase, null)

        assertThat(handled).isTrue()
        assertThat(h.sender.sent).isEmpty()
        assertThat(h.attempts).containsExactly("NOT_PRO")
    }

    @Test
    fun `location failure still replies unavailable, never silence`() = runTest {
        val h = harness()
        h.manager.savePhrase(phrase, enableAfter = true)
        coEvery { h.location.getCurrentLocation(any()) } throws
            IllegalArgumentException("unknown provider")

        val handled = h.manager.handleIncoming("+15551234567", phrase, null)

        assertThat(handled).isTrue()
        assertThat(h.sender.sent).hasSize(1)
        assertThat(h.sender.sent.single().second).contains("location unavailable")
    }

    @Test
    fun `matched phrase with unreadable settings is hidden and recorded`() = runTest {
        val h = harness()
        h.manager.savePhrase(phrase, enableAfter = true)
        // Settings store unreadable at trigger time: the match is
        // checked first and fails closed (hidden + DISABLED), never
        // rendered as an ordinary text with no status.
        h.settings.unreadable = true

        val handled = h.manager.handleIncoming("+15551234567", phrase, null)

        assertThat(handled).isTrue()
        assertThat(h.sender.sent).isEmpty()
        assertThat(h.attempts).containsExactly("DISABLED")
    }

    @Test
    fun `phrase with a keyboard-added full stop still triggers`() = runTest {
        val h = harness()
        h.manager.savePhrase(phrase, enableAfter = true)

        val handled = h.manager.handleIncoming("+15551234567", "$phrase.", null)

        assertThat(handled).isTrue()
        assertThat(h.sender.sent).hasSize(1)
    }

    @Test
    fun `save finishes even when the calling scope is cancelled`() = runTest {
        val h = harness(enabled = false)
        // The setup screen clears its fields at tap time; backing
        // out cancels the view-model scope mid-save. The save must
        // still land — otherwise the old phrase stays armed while
        // the owner believes the new one is set.
        val job = async {
            h.manager.savePhrase(phrase, enableAfter = true)
        }
        // Let the save actually start (enter its NonCancellable
        // sequence and suspend on the PBKDF2) before cancelling,
        // like backing out of the setup screen mid-save.
        runCurrent()
        job.cancel()
        job.join()

        assertThat(h.settings.state.value.security.lostPhoneEnabled).isTrue()
        val handled = h.manager.handleIncoming("+15551234567", phrase, null)
        assertThat(handled).isTrue()
        assertThat(h.sender.sent).hasSize(1)
    }

    @Test
    fun `send failure is hidden and recorded, phrase never rendered`() = runTest {
        val h = harness()
        h.manager.savePhrase(phrase, enableAfter = true)
        h.sender.fail = true

        val handled = h.manager.handleIncoming("+15551234567", phrase, null)

        assertThat(handled).isTrue()
        assertThat(h.attempts).containsExactly("SEND_FAILED")
    }

    @Test
    fun `reply to encrypted peer goes encrypted, never plain`() = runTest {
        val gate = mockk<E2eSendGate>()
        coEvery { gate.decideSend(any(), any()) } returns
            E2eSendGate.Decision.Encrypted()
        coEvery {
            gate.sendEncrypted(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Outcome.Success(Unit)
        val h = harness(gate = gate)
        h.manager.savePhrase(phrase, enableAfter = true)

        val handled = h.manager.handleIncoming("+15551234567", phrase, null)

        assertThat(handled).isTrue()
        assertThat(h.sender.sent).isEmpty()
        assertThat(h.attempts).containsExactly("REPLIED_LOCATION_UNAVAILABLE")
    }

    @Test
    fun `second phrase inside interval reads already replied, not rate limited`() =
        runTest {
            val h = harness(
                replyTimes = listOf(System.currentTimeMillis() - 60_000L),
            )
            h.manager.savePhrase(phrase, enableAfter = true)

            val handled = h.manager.handleIncoming("+15551234567", phrase, null)

            assertThat(handled).isTrue()
            assertThat(h.sender.sent).isEmpty()
            assertThat(h.attempts).containsExactly("ALREADY_REPLIED_RECENTLY")
        }
}
