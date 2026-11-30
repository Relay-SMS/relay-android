/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Round 71 item 21 — Hilt entry point for the scheduled-message
 * store the thread ViewModel observes.
 *
 * Resolved from the injected application context, the same way
 * `E2eThreadEntryPoint` / `ClientSendManagerEntryPoint` are
 * reached: `ThreadViewModel`'s constructor is at the Detekt
 * 20-parameter cap (baselined — adding a parameter would break the
 * baseline), so the repository cannot ride the constructor.
 * Callers resolve this lazily and treat a failure as "no
 * schedules" (JVM unit tests construct the ViewModel with a mocked
 * context, where entry-point resolution throws — the thread must
 * work without the inline bubbles there).
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ScheduledRepositoryEntryPoint {

    /** The scheduled-message store (`observePending` is vault-masked). */
    fun scheduledMessageRepository(): com.relay.sms.domain.repository.ScheduledMessageRepository
}
