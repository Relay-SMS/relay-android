/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.e2e.ChunkRecoveryManager
import com.relay.sms.e2e.E2eChunkRetainedStore
import com.relay.sms.e2e.HdTransferCancelStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * HD-send recovery — Hilt entry point for the chunk-recovery
 * pieces whose hub-sync callers cannot take them on their
 * constructor (Detekt parameter cap): the retained-source store
 * (hub retains linked-device chunk parts as they pass through)
 * and the recovery manager (a linked receiver's write-back asks
 * the hub to request missing pieces). Callers treat a resolution
 * failure as "recovery unavailable" (JVM unit tests construct
 * them with a mocked context, where entry-point resolution
 * throws).
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ChunkRecoveryEntryPoint {

    /** The retained chunk-source store. */
    fun chunkRetainedStore(): E2eChunkRetainedStore

    /** The missing-chunk request manager. */
    fun chunkRecoveryManager(): ChunkRecoveryManager

    /** Cancelled-transfer tombstones. */
    fun hdTransferCancelStore(): HdTransferCancelStore
}
