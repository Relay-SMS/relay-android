/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.di

import com.relay.sms.data.announcements.RelayAnnouncementsRepositoryImpl
import com.relay.sms.data.backup.NotesBackupService
import com.relay.sms.data.categories.CustomCategoryRepositoryImpl
import com.relay.sms.data.notes.NoteAttachmentResolverImpl
import com.relay.sms.data.notes.NoteRepositoryImpl
import com.relay.sms.data.stickers.StickerPackRepositoryImpl
import com.relay.sms.domain.backup.NotesBackupRestorer
import com.relay.sms.domain.notes.NoteAttachmentResolver
import com.relay.sms.domain.repository.CustomCategoryRepository
import com.relay.sms.domain.repository.NoteRepository
import com.relay.sms.domain.repository.RelayAnnouncementsRepository
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPackGate
import com.relay.sms.stickers.StickerPackGateImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * User-content bindings: notes, custom categories and sticker packs.
 *
 * Split out of [RepositoryModule] (Detekt TooManyFunctions — the module sat
 * exactly at the 35-function threshold). Same component, same scopes;
 * moving a binding between two @InstallIn(SingletonComponent::class)
 * modules changes nothing at runtime.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ContentRepositoryModule {

    /** Notes phase 1 — the single write path for notes + the decrypt-on-read seam. */
    @Binds @Singleton
    abstract fun bindNoteRepository(impl: NoteRepositoryImpl): NoteRepository

    /** Round 64 — the single write path for user-created categories. */
    @Binds @Singleton
    abstract fun bindCustomCategoryRepository(
        impl: CustomCategoryRepositoryImpl,
    ): CustomCategoryRepository

    /** Round A — the single write path for custom sticker packs. */
    @Binds @Singleton
    abstract fun bindStickerPackRepository(
        impl: StickerPackRepositoryImpl,
    ): StickerPackRepository

    /**
     * Round A — the install gate hook (v1: always open; the Pro tier
     * replaces [StickerPackGateImpl], nothing else changes).
     */
    @Binds @Singleton
    abstract fun bindStickerPackGate(impl: StickerPackGateImpl): StickerPackGate

    @Binds @Singleton
    abstract fun bindNoteAttachmentResolver(impl: NoteAttachmentResolverImpl): NoteAttachmentResolver

    /** Relay Official — the built-in announcement conversation. */
    @Binds @Singleton
    abstract fun bindRelayAnnouncementsRepository(
        impl: RelayAnnouncementsRepositoryImpl,
    ): RelayAnnouncementsRepository

    /** Notes phase 1 — the `.notebk` restore port, mirroring the `.smsbk` one above. */
    @Binds @Singleton
    abstract fun bindNotesBackupRestorer(impl: NotesBackupService): NotesBackupRestorer
}
