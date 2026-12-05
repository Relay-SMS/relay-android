/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.relay.sms.e2e.ChunkRecoveryManager
import com.relay.sms.e2e.E2eMediaKeyRequester
import com.relay.sms.e2e.E2eMediaResolver
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * The Hilt entry point for [E2eMediaResolver], for the
 * encrypted-media thread bubble ([EncryptedMediaBubble]) — the
 * same pattern as `ViewerChoiceStoreEntryPoint`
 * ([com.relay.sms.ui.components.rememberAttachmentOpener]).
 * The resolver cannot come through the ViewModel: its constructor
 * is at the Detekt 20-parameter limit.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface E2eMediaResolverEntryPoint {
    fun mediaResolver(): E2eMediaResolver

    /**
     * Round 67 — the 1:1 media-key requester, for the same
     * bubble: a pending part asks its sender to re-send the
     * retained key when the thread renders it.
     */
    fun mediaKeyRequester(): E2eMediaKeyRequester

    /**
     * Chunk recovery — the stall detector, for the chunked
     * transfer bubble: an incomplete incoming transfer with no
     * recent chunk asks its sender to re-send the missing
     * parts when the receiving card renders.
     */
    fun chunkRecoveryManager(): ChunkRecoveryManager
}
