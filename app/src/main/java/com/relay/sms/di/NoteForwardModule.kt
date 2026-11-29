/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.di

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.io.File

/**
 * Round 62 — the note-forward URI binding (CI fix). NoteThreadViewModel
 * takes `forwardUriForFile` as a constructor parameter, and Dagger needs
 * a binding for every constructor parameter: Kotlin default arguments
 * are invisible to it, so the default lambda alone left CI failing with
 * MissingBinding. The binding is the same FileProvider standard as
 * ThreadViewModel.stageForward.
 */
@Module
@InstallIn(SingletonComponent::class)
object NoteForwardModule {

    @Provides
    fun forwardUriForFile(): (Context, File) -> Uri = { ctx, file ->
        FileProvider.getUriForFile(
            ctx,
            "${ctx.packageName}.fileprovider",
            file,
        )
    }
}
