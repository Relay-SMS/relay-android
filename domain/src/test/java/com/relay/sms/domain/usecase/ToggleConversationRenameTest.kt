/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.e2e.GroupNameSyncGateway
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

/**
 * Round 71 — group name sync: [ToggleConversationStateUseCase
 * .rename] normalizes the name once, stores it locally, and
 * broadcasts it to the group's other members — best-effort, so
 * a refused broadcast never fails the local rename, and never
 * from a linked device (the hub is the only source of
 * renames).
 */
class ToggleConversationRenameTest {

    /** Recording [GroupNameSyncGateway] (the domain module has no mocking library by design). */
    private class FakeGroupNameSyncGateway(var result: Boolean = true) : GroupNameSyncGateway {
        val broadcasts = mutableListOf<Triple<Long, String?, Long>>()

        override suspend fun broadcast(conversationId: Long, name: String?, updatedAtMs: Long): Boolean {
            broadcasts += Triple(conversationId, name, updatedAtMs)
            return result
        }
    }

    private fun useCase(
        repo: FakeConversationRepository,
        gateway: GroupNameSyncGateway,
        clientMode: Boolean = false,
    ) = ToggleConversationStateUseCase(
        repo,
        FakeVaultMover(),
        FakeBlockedNumberRepository(),
        FakeClientActionGateway(clientMode = clientMode),
        gateway,
    )

    @Test
    fun `rename stores the normalized name and broadcasts it`() {
        runBlocking {
            val repo = FakeConversationRepository()
            val gateway = FakeGroupNameSyncGateway()

            useCase(repo, gateway).rename(7L, "  Famille  ")

            assertThat(repo.customNames).containsExactly(7L to "Famille")
            assertThat(gateway.broadcasts).hasSize(1)
            assertThat(gateway.broadcasts.single().first).isEqualTo(7L)
            assertThat(gateway.broadcasts.single().second).isEqualTo("Famille")
            assertThat(gateway.broadcasts.single().third).isGreaterThan(0L)
        }
    }

    @Test
    fun `rename broadcasts a clear for an empty name`() {
        runBlocking {
            val repo = FakeConversationRepository()
            val gateway = FakeGroupNameSyncGateway()

            useCase(repo, gateway).rename(7L, "   ")

            assertThat(repo.customNames).containsExactly(7L to null)
            assertThat(gateway.broadcasts).hasSize(1)
            assertThat(gateway.broadcasts.single().second).isNull()
        }
    }

    @Test
    fun `a refused broadcast still stores the local rename`() {
        runBlocking {
            val repo = FakeConversationRepository()
            val gateway = FakeGroupNameSyncGateway(result = false)

            useCase(repo, gateway).rename(7L, "Family")

            assertThat(repo.customNames).containsExactly(7L to "Family")
            assertThat(gateway.broadcasts).hasSize(1)
        }
    }

    @Test
    fun `a throwing broadcast still stores the local rename`() {
        runBlocking {
            val repo = FakeConversationRepository()
            val gateway = object : GroupNameSyncGateway {
                override suspend fun broadcast(
                    conversationId: Long,
                    name: String?,
                    updatedAtMs: Long,
                ): Boolean = error("radio down")
            }

            useCase(repo, gateway).rename(7L, "Family")

            assertThat(repo.customNames).containsExactly(7L to "Family")
        }
    }

    @Test
    fun `rename in client mode stores locally and never broadcasts`() {
        runBlocking {
            val repo = FakeConversationRepository()
            val gateway = FakeGroupNameSyncGateway()

            useCase(repo, gateway, clientMode = true).rename(7L, "Family")

            assertThat(repo.customNames).containsExactly(7L to "Family")
            assertThat(gateway.broadcasts).isEmpty()
        }
    }
}
