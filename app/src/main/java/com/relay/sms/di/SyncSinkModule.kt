/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.di

import com.relay.sms.domain.sync.ChatBackgroundSyncSink
import com.relay.sms.domain.sync.DuplicateDeletionSink
import com.relay.sms.domain.sync.ScheduledSyncSink
import com.relay.sms.e2e.TypingSyncSink
import com.relay.sms.sync.ChatBackgroundSyncForwarder
import com.relay.sms.sync.DirectStateSyncSource
import com.relay.sms.sync.DuplicateDeletionForwarder
import com.relay.sms.sync.ScheduledSyncForwarder
import com.relay.sms.sync.TypingSyncForwarder
import com.relay.sms.system.sync.RepositoryDirectStateSyncSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * The hub's live-forward seams to linked devices (SYNC_PROTOCOL.md):
 * the use cases and the E2E receive path depend on the sink
 * interfaces only, and these bind them to the server-backed
 * forwarders. The forwarders take the server as a [dagger.Lazy]:
 * a forwarder's use case is reached back from the server's own
 * sources, so an eager server would be a Dagger dependency
 * cycle. They live here, not in [RepositoryModule]: that module
 * is at the Detekt function ceiling (35 per class), and a fourth
 * sink binding would push it over.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SyncSinkModule {

    /**
     * Round 66 — the hub's peer-typing forward to linked devices
     * (SYNC_PROTOCOL.md, `typing`): the E2E receive path depends
     * on the [TypingSyncSink] seam only, and this binds it to the
     * server-backed forwarder — no dependency cycle (the server's
     * own E2E seam never points back at the handler).
     */
    @Binds @Singleton
    abstract fun bindTypingSyncSink(impl: TypingSyncForwarder): TypingSyncSink

    /**
     * Round 72 — the hub's live scheduled-message forward to linked
     * devices (SYNC_PROTOCOL.md, `scheduled_message_new` /
     * `scheduled_message_cancelled`): the scheduling use cases
     * depend on the [ScheduledSyncSink] seam only, and this binds
     * it to the server-backed forwarder. The forwarder takes the
     * server lazily, so the use case → forwarder → server → use
     * case loop is not a Dagger cycle (CI: DependencyCycle).
     */
    @Binds @Singleton
    abstract fun bindScheduledSyncSink(impl: ScheduledSyncForwarder): ScheduledSyncSink

    /**
     * Round 72 — the hub's live chat-background forward to linked
     * devices (SYNC_PROTOCOL.md, `set_chat_background`): the
     * background use case depends on the [ChatBackgroundSyncSink]
     * seam only, and this binds it to the server-backed
     * forwarder. The forwarder takes the server lazily, so the
     * use case → forwarder → server → use case loop is not a
     * Dagger cycle (CI: DependencyCycle).
     */
    @Binds @Singleton
    abstract fun bindChatBackgroundSyncSink(impl: ChatBackgroundSyncForwarder): ChatBackgroundSyncSink

    /**
     * Duplicate-heal deletions (2026-12-12): the healer in
     * `:data` reports removed echo rows through the
     * [DuplicateDeletionSink] seam; this binds it to the
     * forwarder that broadcasts `message_deleted` + records
     * hub tombstones, so desktop/tablet drop the duplicate too.
     */
    @Binds @Singleton
    abstract fun bindDuplicateDeletionSink(impl: DuplicateDeletionForwarder): DuplicateDeletionSink

    /**
     * Direct-state sync (2026-12-29) — the hub's per-peer
     * direct-connection state for linked devices
     * (SYNC_PROTOCOL.md, `direct_state` / `direct_retry`):
     * the sync server depends on the [DirectStateSyncSource]
     * seam only, and this binds it to the repository-backed
     * source. The source takes the direct manager lazily, so
     * the server → source → manager → forwarder → server loop
     * is not a Dagger cycle.
     */
    @Binds @Singleton
    abstract fun bindDirectStateSyncSource(
        impl: RepositoryDirectStateSyncSource,
    ): DirectStateSyncSource
}
