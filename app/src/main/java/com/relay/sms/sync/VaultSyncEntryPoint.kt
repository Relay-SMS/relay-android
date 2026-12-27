/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.domain.usecase.ToggleConversationStateUseCase
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Desktop Details "Move to vault" — Hilt entry point for the
 * conversation-state use case whose hub sync glue caller cannot
 * take it on its constructor (the glue is at the Detekt
 * 20-parameter cap). The use case carries the phone UI's own
 * guarded Vault path (Pro, app-lock and panic-decoy checks,
 * group members moving with the group, shortcut removal), so a
 * linked device's `set_vault` can never bypass it. Resolved
 * from the injected application context like
 * [MessageMutationEntryPoint]; a resolution failure reads as
 * "move unavailable" (JVM unit tests construct the glue with a
 * mocked context, where entry-point resolution throws).
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface VaultSyncEntryPoint {

    /** The guarded conversation-state use case (Vault move-in). */
    fun toggleConversationState(): ToggleConversationStateUseCase
}
