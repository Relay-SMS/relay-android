/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.domain.model.Contact
import com.relay.sms.domain.purge.MS_PER_DAY
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The saved-contacts auto-probe sweep: only recent 1:1
 * conversations with saved contacts qualify (never temporary
 * numbers, groups, vault, or our own number), one probe per run,
 * and the chain stops when discovery is off, on a linked device,
 * or when nobody recent remains.
 */
class AutoProbeSweepTest {

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val ALICE = "+33611111111"
        const val BOB = "+33622222222"
        const val CAROL = "+33633333333"
    }

    private class Settings(
        autoDiscover: Boolean = true,
        mode: DeviceMode = DeviceMode.HUB,
    ) : AppSettingsSource {
        private val value = AppSettings(
            mode = mode,
            encryption = EncryptionSettings(autoDiscoverRelayContacts = autoDiscover),
        )
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    private fun conversation(
        addressesCsv: String,
        lastMessageAt: Long,
        inVault: Boolean = false,
    ) = ConversationEntity(
        threadId = null,
        addressesCsv = addressesCsv,
        displayName = null,
        lastMessageAt = lastMessageAt,
        lastMessagePreview = null,
        inVault = inVault,
    )

    @Test
    fun `candidates are recent one-to-one real numbers, newest first`() {
        val candidates = AutoProbeSweep.candidateAddresses(
            listOf(
                conversation(ALICE, NOW - 2 * MS_PER_DAY),
                conversation(BOB, NOW - MS_PER_DAY),
                // Too old.
                conversation(CAROL, NOW - 31 * MS_PER_DAY),
                // Group.
                conversation("$ALICE;$BOB", NOW),
                // Vault.
                conversation(CAROL, NOW, inVault = true),
                // Short code / temporary sender.
                conversation("12345", NOW),
                conversation("BANK-ALERT", NOW),
            ),
            now = NOW,
            ownCanonical = null,
        )

        assertThat(candidates).containsExactly(BOB, ALICE).inOrder()
    }

    @Test
    fun `candidates exclude our own number and dedupe spellings`() {
        val candidates = AutoProbeSweep.candidateAddresses(
            listOf(
                conversation(ALICE, NOW),
                conversation("+33 6 11 11 11 11", NOW - MS_PER_DAY),
                conversation(BOB, NOW),
            ),
            now = NOW,
            ownCanonical = BOB,
        )

        assertThat(candidates).containsExactly(ALICE)
    }

    private fun sweep(
        conversations: List<ConversationEntity>,
        saved: Set<String>,
        probeManager: E2eProbeManager,
        settings: AppSettingsSource = Settings(),
    ): AutoProbeSweep {
        val conversationDao = mockk<ConversationDao>()
        coEvery { conversationDao.snapshotAllNonVault() } returns conversations
        val contacts = mockk<ContactRepository>()
        coEvery { contacts.lookupByPhone(any()) } answers {
            if (firstArg<String>() in saved) mockk<Contact>() else null
        }
        return AutoProbeSweep(conversationDao, contacts, probeManager, settings)
    }

    @Test
    fun `one probe per run, unsaved numbers skipped`() = runTest {
        val probeManager = mockk<E2eProbeManager>()
        coEvery { probeManager.probeForSweep(any(), any()) } returns
            ProbeResult.Sent()
        val sweep = sweep(
            conversations = listOf(
                conversation(ALICE, NOW),
                conversation(BOB, NOW - MS_PER_DAY),
            ),
            saved = setOf(BOB),
            probeManager = probeManager,
        )

        val outcome = sweep.runOnce(NOW)

        assertThat(outcome)
            .isEqualTo(AutoProbeSweep.Outcome.Next(AutoProbeSweep.STAGGER_MINUTES))
        coVerify(exactly = 1) { probeManager.probeForSweep(BOB, null) }
        coVerify(exactly = 0) { probeManager.probeForSweep(ALICE, null) }
    }

    @Test
    fun `all gated candidates recheck in a day`() = runTest {
        val probeManager = mockk<E2eProbeManager>()
        coEvery { probeManager.probeForSweep(any(), any()) } returns
            ProbeResult.Gated(ProbeGate.AlreadyEncrypted)
        val sweep = sweep(
            conversations = listOf(conversation(ALICE, NOW)),
            saved = setOf(ALICE),
            probeManager = probeManager,
        )

        val outcome = sweep.runOnce(NOW)

        assertThat(outcome)
            .isEqualTo(AutoProbeSweep.Outcome.Next(AutoProbeSweep.RECHECK_MINUTES))
    }

    @Test
    fun `discovery off and client mode stop the sweep`() = runTest {
        val probeManager = mockk<E2eProbeManager>()
        val conversations = listOf(conversation(ALICE, NOW))

        val off = sweep(
            conversations,
            setOf(ALICE),
            probeManager,
            Settings(autoDiscover = false),
        )
        assertThat(off.runOnce(NOW)).isEqualTo(AutoProbeSweep.Outcome.Done)

        val client = sweep(
            conversations,
            setOf(ALICE),
            probeManager,
            Settings(mode = DeviceMode.CLIENT),
        )
        assertThat(client.runOnce(NOW)).isEqualTo(AutoProbeSweep.Outcome.Done)

        coVerify(exactly = 0) { probeManager.probeForSweep(any(), any()) }
    }

    @Test
    fun `no saved recent contacts stops the sweep`() = runTest {
        val probeManager = mockk<E2eProbeManager>()
        val sweep = sweep(
            conversations = listOf(conversation(ALICE, NOW)),
            saved = emptySet(),
            probeManager = probeManager,
        )

        assertThat(sweep.runOnce(NOW)).isEqualTo(AutoProbeSweep.Outcome.Done)
        coVerify(exactly = 0) { probeManager.probeForSweep(any(), any()) }
    }
}
