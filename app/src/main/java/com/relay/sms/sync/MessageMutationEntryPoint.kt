/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.e2e.E2eGroupLeaveManager
import com.relay.sms.e2e.E2eMessageMutationManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * E2E edit/delete — Hilt entry point for the mutation pieces
 * whose callers cannot take them on their constructor (the
 * thread ViewModel and the hub sync glue are both at the Detekt
 * 20-parameter cap): the mutation manager (hub-side edit /
 * delete-for-everyone) and the sync forwarder (broadcasting a
 * hub-local mutation to linked devices + recording the deletion
 * tombstone). Resolved from the injected application context
 * like [com.relay.sms.e2e.E2eThreadEntryPoint]. Callers treat a
 * resolution failure as "mutation unavailable" (JVM unit tests
 * construct them with a mocked context, where entry-point
 * resolution throws).
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface MessageMutationEntryPoint {

    /** The hub-side E2E edit / delete-for-everyone manager. */
    fun mutationManager(): E2eMessageMutationManager

    /** Forwards a hub-local mutation to linked devices. */
    fun mutationForwarder(): MessageMutationSyncForwarder

    fun groupLeaveManager(): E2eGroupLeaveManager
}
