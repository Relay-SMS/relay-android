/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.SendingSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 71 — group name sync (broadcast gateway): the rename
 * use case's seam loads the group, refuses anything that is
 * not a group, and fans the rename out through
 * [GroupNameSender] on the default SMS subscription — fail-soft
 * throughout, so the local rename never fails on the broadcast.
 */
class GroupNameSyncGatewayImplTest {

    private val bob = "+33612345678"
    private val carol = "+33687654321"
    private val updatedAtMs = 1_800_000_000_000L

    private fun conversation(id: Long, addresses: List<String>): Conversation =
        Conversation(
            id = id,
            threadId = null,
            addresses = addresses.map { PhoneAddress.of(it) },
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

    private fun gateway(
        repo: ConversationRepository,
        settings: AppSettingsSource,
        sender: GroupNameSender,
    ) = GroupNameSyncGatewayImpl(repo, settings, sender)

    @Test
    fun `broadcasts a group rename to its members on the default subscription`() = runTest {
        val repo = mockk<ConversationRepository>()
        val settings = mockk<AppSettingsSource>()
        val sender = mockk<GroupNameSender>()
        coEvery { repo.findById(11L) } returns conversation(11L, listOf(bob, carol))
        coEvery { settings.hydratedOrNull() } returns
            AppSettings(sending = SendingSettings(defaultSubId = 3))
        coEvery { sender.sendGroupName(listOf(bob, carol), 3, "Family", updatedAtMs) } returns true

        assertThat(gateway(repo, settings, sender).broadcast(11L, "Family", updatedAtMs)).isTrue()
        coVerify(exactly = 1) {
            sender.sendGroupName(listOf(bob, carol), 3, "Family", updatedAtMs)
        }
    }

    @Test
    fun `broadcasts with a null subscription when settings are unreadable`() = runTest {
        val repo = mockk<ConversationRepository>()
        val settings = mockk<AppSettingsSource>()
        val sender = mockk<GroupNameSender>()
        coEvery { repo.findById(11L) } returns conversation(11L, listOf(bob, carol))
        coEvery { settings.hydratedOrNull() } returns null
        coEvery { sender.sendGroupName(listOf(bob, carol), null, "Family", updatedAtMs) } returns true

        assertThat(gateway(repo, settings, sender).broadcast(11L, "Family", updatedAtMs)).isTrue()
        coVerify(exactly = 1) {
            sender.sendGroupName(listOf(bob, carol), null, "Family", updatedAtMs)
        }
    }

    @Test
    fun `refuses a 1-1 conversation without sending`() = runTest {
        val repo = mockk<ConversationRepository>()
        val settings = mockk<AppSettingsSource>()
        val sender = mockk<GroupNameSender>()
        coEvery { repo.findById(11L) } returns conversation(11L, listOf(bob))

        assertThat(gateway(repo, settings, sender).broadcast(11L, "Family", updatedAtMs)).isFalse()
        coVerify(exactly = 0) { sender.sendGroupName(any(), any(), any(), any()) }
    }

    @Test
    fun `refuses an unknown conversation without sending`() = runTest {
        val repo = mockk<ConversationRepository>()
        val settings = mockk<AppSettingsSource>()
        val sender = mockk<GroupNameSender>()
        coEvery { repo.findById(11L) } returns null

        assertThat(gateway(repo, settings, sender).broadcast(11L, "Family", updatedAtMs)).isFalse()
        coVerify(exactly = 0) { sender.sendGroupName(any(), any(), any(), any()) }
    }

    @Test
    fun `a throwing sender answers false`() = runTest {
        val repo = mockk<ConversationRepository>()
        val settings = mockk<AppSettingsSource>()
        val sender = mockk<GroupNameSender>()
        coEvery { repo.findById(11L) } returns conversation(11L, listOf(bob, carol))
        coEvery { settings.hydratedOrNull() } returns AppSettings()
        coEvery {
            sender.sendGroupName(any(), any(), any(), any())
        } throws IllegalStateException("radio down")

        assertThat(gateway(repo, settings, sender).broadcast(11L, "Family", updatedAtMs)).isFalse()
    }
}
