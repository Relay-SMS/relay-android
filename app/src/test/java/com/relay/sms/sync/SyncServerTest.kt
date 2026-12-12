/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.sync.calls.FakeCallStateObserver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.netty.handler.ssl.util.SelfSignedCertificate
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.security.KeyStore

/**
 * The server's default-SMS re-check: [SyncServer.refreshHubStatus]
 * is what drives the desktop's warning banner — called instantly
 * from the default-SMS-change broadcast, and every 30 s by the
 * watchdog as a safety net. The broadcast itself cannot be tested
 * on the JVM (no system to send it), so these tests pin the
 * re-check/broadcast logic: broadcast on a change, silence when
 * nothing changed. The other three constructor dependencies are
 * never touched by the re-check, so relaxed mocks stand in for
 * them.
 *
 * Plus the start-failure diagnostic (§6 of the release
 * investigation): a failed start records its step + exception in
 * the store (and still rethrows, so the service stops itself), and
 * a successful start clears the recorded error.
 *
 * Plus the tunnel re-check ([SyncServer.refreshTunnelAdvertisement]):
 * re-advertise + push on a change, silence when nothing changed —
 * the same shape as the role re-check, driven by the VPN network
 * callback and the throttled watchdog safety check.
 *
 * Plus the battery shape: the watchdog tick never re-reads
 * contacts (the ContentObserver owns the delta), the hub/tunnel
 * safety re-checks run only every 10th tick, the contact snapshot
 * seeds once at start so the first provider change diffs, and an
 * unseeded notify broadcasts the fresh set instead of swallowing
 * the change that woke it.
 */
class SyncServerTest {

    @Test fun `refreshHubStatus broadcasts the first time it is checked`() = runTest {
        val source = FakeSyncMessageSource()
        val server = spyk(serverWith(source))
        server.refreshHubStatus()
        coVerify(exactly = 1) { server.broadcastHubStatus(true) }
    }

    @Test fun `refreshHubStatus stays silent when the role did not change`() = runTest {
        val source = FakeSyncMessageSource()
        val server = spyk(serverWith(source))
        server.refreshHubStatus()
        server.refreshHubStatus()
        coVerify(exactly = 1) { server.broadcastHubStatus(true) }
    }

    @Test fun `refreshHubStatus broadcasts again when the role flips`() = runTest {
        val source = FakeSyncMessageSource()
        val server = spyk(serverWith(source))
        server.refreshHubStatus()
        source.isDefaultSms = false
        server.refreshHubStatus()
        coVerify(exactly = 1) { server.broadcastHubStatus(true) }
        coVerify(exactly = 1) { server.broadcastHubStatus(false) }
    }

    @Test fun `refreshHubStatus force broadcasts even when the role did not change`() = runTest {
        val source = FakeSyncMessageSource()
        source.isDefaultSms = false
        val server = spyk(serverWith(source))
        server.refreshHubStatus()
        // A session connecting after the change missed the first push;
        // the forced re-push is how it learns the warning state.
        server.refreshHubStatus(force = true)
        coVerify(exactly = 2) { server.broadcastHubStatus(false) }
    }

    @Test fun `refreshTunnelAdvertisement is a no-op when the server never started`() = runTest {
        val provider = mockk<VpnAddressProvider>()
        val server = serverWith(FakeSyncMessageSource(), provider)
        server.refreshTunnelAdvertisement()
        verify(exactly = 0) { provider.currentTunnelIpv4() }
    }

    @Test fun `start advertises the tunnel IP when one is up`() = runTest {
        val store = mockk<LinkedDeviceStore>(relaxed = true)
        coEvery { store.hubId() } returns "test-hub"
        every { store.hubName() } returns "Pixel 8"
        val identity = testIdentity()
        val tlsProvider = mockk<TlsCertificateProvider>()
        coEvery { tlsProvider.ensureIdentity(any()) } returns TlsIdentity(
            identity.keyStore,
            identity.alias,
            identity.password,
            identity.password,
        )
        val advertiser = mockk<MdnsAdvertiser>(relaxed = true)
        val provider = mockk<VpnAddressProvider>()
        every { provider.currentTunnelIpv4() } returns "10.6.0.2"
        val server = SyncServer(
            store = store,
            tlsProvider = tlsProvider,
            mdnsAdvertiser = advertiser,
            messageSource = FakeSyncMessageSource(),
            syncWakelock = NoOpSyncWakelock,
            vpnAddressProvider = provider,
        )
        try {
            server.start()
            assertThat(server.running.value).isTrue()
        } finally {
            runCatching { server.stop() }
        }
        verify { advertiser.start("test-hub", "Pixel 8", "10.6.0.2") }
    }

    @Test fun `refreshTunnelAdvertisement re-advertises and pushes hub_status on change`() = runTest {
        val store = mockk<LinkedDeviceStore>(relaxed = true)
        coEvery { store.hubId() } returns "test-hub"
        every { store.hubName() } returns "Pixel 8"
        val identity = testIdentity()
        val tlsProvider = mockk<TlsCertificateProvider>()
        coEvery { tlsProvider.ensureIdentity(any()) } returns TlsIdentity(
            identity.keyStore,
            identity.alias,
            identity.password,
            identity.password,
        )
        val advertiser = mockk<MdnsAdvertiser>(relaxed = true)
        val provider = mockk<VpnAddressProvider>()
        every { provider.currentTunnelIpv4() } returns null
        val server = spyk(
            SyncServer(
                store = store,
                tlsProvider = tlsProvider,
                mdnsAdvertiser = advertiser,
                messageSource = FakeSyncMessageSource(),
                syncWakelock = NoOpSyncWakelock,
                vpnAddressProvider = provider,
            ),
        )
        try {
            server.start()
            every { provider.currentTunnelIpv4() } returns "10.6.0.2"
            server.refreshTunnelAdvertisement()
            verify { advertiser.restart("test-hub", "10.6.0.2") }
            coVerify(exactly = 1) { server.broadcastHubStatus(true, "10.6.0.2") }
            // No change on the second refresh: silence.
            server.refreshTunnelAdvertisement()
            verify(exactly = 1) { advertiser.restart("test-hub", "10.6.0.2") }
            coVerify(exactly = 1) { server.broadcastHubStatus(true, "10.6.0.2") }
        } finally {
            runCatching { server.stop() }
        }
    }

    @Test fun `a failed identity step records the step and exception`() = runTest {
        val store = mockk<LinkedDeviceStore>(relaxed = true)
        coEvery { store.hubId() } returns "test-hub"
        val failure = IllegalStateException("no identity")
        val tlsProvider = mockk<TlsCertificateProvider>()
        coEvery { tlsProvider.ensureIdentity(any()) } throws failure
        val server = SyncServer(
            store = store,
            tlsProvider = tlsProvider,
            mdnsAdvertiser = mockk(),
            messageSource = FakeSyncMessageSource(),
            syncWakelock = NoOpSyncWakelock,
        )
        val thrown = runCatching { server.start() }.exceptionOrNull()
        assertThat(thrown).isSameInstanceAs(failure)
        coVerify { store.recordStartError("identity", failure) }
    }

    @Test fun `a successful start clears a previously recorded error`() = runTest {
        val store = mockk<LinkedDeviceStore>(relaxed = true)
        coEvery { store.hubId() } returns "test-hub"
        every { store.hubName() } returns "Pixel 8"
        val identity = testIdentity()
        val tlsProvider = mockk<TlsCertificateProvider>()
        coEvery { tlsProvider.ensureIdentity(any()) } returns TlsIdentity(
            identity.keyStore,
            identity.alias,
            identity.password,
            identity.password,
        )
        val advertiser = mockk<MdnsAdvertiser>(relaxed = true)
        val server = SyncServer(
            store = store,
            tlsProvider = tlsProvider,
            mdnsAdvertiser = advertiser,
            messageSource = FakeSyncMessageSource(),
            syncWakelock = NoOpSyncWakelock,
        )
        try {
            server.start()
            assertThat(server.running.value).isTrue()
        } finally {
            runCatching { server.stop() }
        }
        coVerify { store.clearStartError() }
        // The mDNS instance name is the hub's display name (the
        // device model), so two hubs on one network are
        // distinguishable.
        verify { advertiser.start("test-hub", "Pixel 8") }
    }

    @Test fun `starting the server starts the call observer and stopping stops it`() = runTest {
        val store = mockk<LinkedDeviceStore>(relaxed = true)
        coEvery { store.hubId() } returns "test-hub"
        every { store.hubName() } returns "Pixel 8"
        val identity = testIdentity()
        val tlsProvider = mockk<TlsCertificateProvider>()
        coEvery { tlsProvider.ensureIdentity(any()) } returns TlsIdentity(
            identity.keyStore,
            identity.alias,
            identity.password,
            identity.password,
        )
        val observer = FakeCallStateObserver()
        val server = SyncServer(
            store = store,
            tlsProvider = tlsProvider,
            mdnsAdvertiser = mockk(relaxed = true),
            messageSource = FakeSyncMessageSource(),
            syncWakelock = NoOpSyncWakelock,
            callStateObserver = observer,
        )
        try {
            server.start()
            assertThat(server.running.value).isTrue()
            assertThat(observer.startCount).isEqualTo(1)
        } finally {
            runCatching { server.stop() }
        }
        assertThat(observer.stopCount).isEqualTo(1)
        assertThat(server.running.value).isFalse()
    }

    // -- Battery: watchdog + contact-delta shape ----------------------

    @Test fun `watchdog ticks never read contacts and safety checks run every tenth tick`() =
        runBlocking {
            val source = FakeSyncMessageSource()
            source.contactsSnapshot = listOf(sampleContact(id = 1L))
            val provider = mockk<VpnAddressProvider>()
            every { provider.currentTunnelIpv4() } returns null
            val server = startedServer(source, provider)
            try {
                awaitSeed(source)
                val contactsBaseline = source.contactsCalls
                val readinessBaseline = source.contactsReadinessCalls
                val hubBaseline = source.isDefaultSmsCalls
                // Ticks 1-9: silence only — no contacts, no hub, no tunnel.
                for (tick in 1L..9L) server.watchdogTick(tick)
                assertThat(source.contactsCalls).isEqualTo(contactsBaseline)
                assertThat(source.contactsReadinessCalls).isEqualTo(readinessBaseline)
                assertThat(source.isDefaultSmsCalls).isEqualTo(hubBaseline)
                verify(exactly = 1) { provider.currentTunnelIpv4() } // the start read only
                // Tick 10: the 5-minute safety net — hub + tunnel, still no contacts.
                server.watchdogTick(10L)
                assertThat(source.isDefaultSmsCalls).isEqualTo(hubBaseline + 1)
                verify(exactly = 2) { provider.currentTunnelIpv4() }
                assertThat(source.contactsCalls).isEqualTo(contactsBaseline)
                assertThat(source.contactsReadinessCalls).isEqualTo(readinessBaseline)
            } finally {
                runCatching { server.stop() }
            }
        }

    @Test fun `start seeds the contact snapshot so the first change diffs update and delete`() =
        runBlocking {
            val source = FakeSyncMessageSource()
            source.contactsSnapshot = listOf(
                sampleContact(id = 1L, displayName = "Marie"),
                sampleContact(id = 2L, displayName = "Curt", phones = listOf("+15557654321")),
            )
            val server = startedServer(source)
            try {
                awaitSeed(source)
                assertThat(source.contactsCalls).isEqualTo(1)
                // A second seed attempt does not re-scan.
                assertThat(server.recheckContacts(seedOnly = true)).isEmpty()
                assertThat(source.contactsCalls).isEqualTo(1)
                // Marie renamed, Curt deleted: the notify diffs both.
                source.contactsSnapshot = listOf(
                    sampleContact(id = 1L, displayName = "Marie-Claire"),
                )
                val frames = server.recheckContacts(seedOnly = false)
                assertThat(frames).hasSize(2)
                assertThat(frames[0]).contains("contact_deleted")
                assertThat(frames[0]).contains("+15557654321")
                assertThat(frames[1]).contains("contact_updated")
                assertThat(frames[1]).contains("Marie-Claire")
                // No further change: silence.
                assertThat(server.recheckContacts(seedOnly = false)).isEmpty()
            } finally {
                runCatching { server.stop() }
            }
        }

    @Test fun `unseeded notify broadcasts the fresh set instead of swallowing the change`() =
        runBlocking {
            val source = FakeSyncMessageSource()
            // Permission denied at start: the seed cannot read.
            source.contactsReadiness = ContactReadiness.NoContactsPermission
            source.contactsSnapshot = listOf(sampleContact(id = 1L, displayName = "Marie"))
            val server = startedServer(source)
            try {
                // Give the failed seed its chance to run.
                withTimeout(5_000) {
                    while (source.contactsReadinessCalls == 0) delay(10)
                }
                assertThat(source.contactsCalls).isEqualTo(0)
                // Granted since; a provider change wakes the notify.
                source.contactsReadiness = ContactReadiness.Ready
                val frames = server.recheckContacts(seedOnly = false)
                assertThat(frames).hasSize(1)
                assertThat(frames.single()).contains("contact_updated")
                assertThat(frames.single()).contains("Marie")
                // Now seeded: the next change diffs normally.
                source.contactsSnapshot = emptyList()
                val deleted = server.recheckContacts(seedOnly = false)
                assertThat(deleted).hasSize(1)
                assertThat(deleted.single()).contains("contact_deleted")
            } finally {
                runCatching { server.stop() }
            }
        }

    @Test fun `notifyContactsChanged debounces then re-checks once`() = runBlocking {
        val source = FakeSyncMessageSource()
        source.contactsSnapshot = listOf(sampleContact(id = 1L))
        val server = startedServer(source)
        try {
            awaitSeed(source)
            source.contactsSnapshot = listOf(sampleContact(id = 1L, displayName = "Renamed"))
            val job = server.notifyContactsChanged()
            assertThat(job).isNotNull()
            withTimeout(10_000) { job!!.join() }
            // The debounced re-check consumed the change: a direct
            // re-check now finds nothing left to broadcast.
            assertThat(server.recheckContacts(seedOnly = false)).isEmpty()
        } finally {
            runCatching { server.stop() }
        }
    }

    /** Waits for the async start seed to land its one contacts read. */
    private suspend fun awaitSeed(source: FakeSyncMessageSource) {
        withTimeout(5_000) {
            while (source.contactsCalls == 0) delay(10)
        }
    }

    /** A started server over [source] with mocked store/TLS/mDNS. */
    private suspend fun startedServer(
        source: FakeSyncMessageSource,
        provider: VpnAddressProvider? = null,
    ): SyncServer {
        val store = mockk<LinkedDeviceStore>(relaxed = true)
        coEvery { store.hubId() } returns "test-hub"
        every { store.hubName() } returns "Pixel 8"
        val identity = testIdentity()
        val tlsProvider = mockk<TlsCertificateProvider>()
        coEvery { tlsProvider.ensureIdentity(any()) } returns TlsIdentity(
            identity.keyStore,
            identity.alias,
            identity.password,
            identity.password,
        )
        val server = SyncServer(
            store = store,
            tlsProvider = tlsProvider,
            mdnsAdvertiser = mockk(relaxed = true),
            messageSource = source,
            syncWakelock = NoOpSyncWakelock,
            vpnAddressProvider = provider,
        )
        server.start()
        return server
    }

    private fun serverWith(
        source: FakeSyncMessageSource,
        provider: VpnAddressProvider? = null,
    ): SyncServer = SyncServer(
        store = mockk(),
        tlsProvider = mockk(),
        mdnsAdvertiser = mockk(),
        messageSource = source,
        syncWakelock = NoOpSyncWakelock,
        vpnAddressProvider = provider,
    )

    /** A real TLS identity (Netty's self-signed certificate), as in [SyncEngineTlsTest]. */
    private fun testIdentity(): TestIdentity {
        val cert = SelfSignedCertificate.builder().build()
        val password = "test".toCharArray()
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry(ALIAS, cert.key(), password, arrayOf(cert.cert()))
        }
        return TestIdentity(keyStore, ALIAS, password)
    }

    private data class TestIdentity(
        val keyStore: KeyStore,
        val alias: String,
        val password: CharArray,
    )

    companion object {
        private const val ALIAS = "test"
    }
}
