/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.datastore.LastViewedStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Round 67 — Hilt entry point for the presence pieces the thread
 * ViewModel needs: the sender (VIEWING / STOP on thread open and
 * close) and the receive-side store (the header's "Active now" /
 * "Last seen …" subtitle).
 *
 * A separate entry point from [E2eThreadEntryPoint], which is
 * owned by another round-67 slice: the thread ViewModel's
 * constructor is at the Detekt parameter cap, so presence
 * dependencies cannot ride the constructor either. Callers
 * resolve this lazily and treat a failure as "no presence" (JVM
 * unit tests construct the ViewModel with a mocked context, where
 * entry-point resolution throws — the thread must work without
 * presence there).
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface PresenceEntryPoint {

    /** Round 67 — the presence sender (data SMS, 1:1). */
    fun presenceSender(): PresenceSender

    /** Round 67 — the presence store (receive side). */
    fun presenceManager(): PresenceManager

    /**
     * Round 73 — the "last viewed this thread" store (send
     * side): the thread ViewModel records the view here when
     * its VIEWING goes out, so the boot answer can report the
     * real last-viewed time.
     */
    fun lastViewedStore(): LastViewedStore
}
