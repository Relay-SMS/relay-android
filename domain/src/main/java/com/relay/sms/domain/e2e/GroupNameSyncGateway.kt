/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

/**
 * Round 71 — group name sync (Relay-to-Relay): the seam the
 * rename use case broadcasts through. The domain layer owns
 * the rename (normalize + store the name); the app layer owns
 * the data-SMS fan-out ([com.relay.sms.e2e.GroupNameSender]),
 * so the seam is the boundary — the same shape as
 * [com.relay.sms.domain.clientmode.ClientActionGateway] in the
 * same use case. Hilt binds the real implementation; unit
 * tests use [NoOpGroupNameSyncGateway].
 */
interface GroupNameSyncGateway {

    /**
     * Broadcasts [name] (null = un-named) for [conversationId]
     * to the group's other members, stamped [updatedAtMs] (the
     * last-writer-wins ordering key). Returns `true` when at
     * least one member's send was accepted, `false` when the
     * conversation is not a group, has no members, or every
     * send failed — the local rename already landed either way,
     * so the caller never fails on this.
     */
    suspend fun broadcast(conversationId: Long, name: String?, updatedAtMs: Long): Boolean
}

/** No-op gateway: the rename stays local (unit tests, and any build without the sender). */
object NoOpGroupNameSyncGateway : GroupNameSyncGateway {
    override suspend fun broadcast(conversationId: Long, name: String?, updatedAtMs: Long): Boolean =
        false
}
