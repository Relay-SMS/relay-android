/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.data.local.datastore.ViewerChoices
import com.relay.sms.ui.components.RelayGroupScope
import com.relay.sms.ui.components.RelaySettingRow
import com.relay.sms.ui.components.ViewerChoiceStoreEntryPoint
import com.relay.sms.ui.components.appLabelFor
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.launch

/**
 * The Appearance row for viewers remembered with "Always" in Relay's own
 * picker, per media type; tapping clears them all. It sits beside Maps app
 * because both choose which app opens something.
 */
internal fun RelayGroupScope.savedAppChoicesRow(state: ViewerChoicesState) {
    item(onClick = { state.clearIfAny() }) {
        RelaySettingRow(
            icon = Icons.Outlined.OpenInNew,
            title = stringResource(R.string.settings_viewer_title),
            subtitle = state.subtitle,
            chevron = state.choices.anyRemembered,
        )
    }
}

internal class ViewerChoicesState(
    val choices: ViewerChoices,
    val subtitle: String,
    val clearIfAny: () -> Unit,
)

/**
 * Reached through the entry point, like the attachment opener — the
 * SettingsViewModel is not involved. Clearing needs no confirm: the picker
 * simply shows again on the next open, so the choice is one tap away.
 * Nothing to clear, nothing happens — no snackbar for a no-op.
 */
@Composable
internal fun rememberViewerChoicesState(snackbarHost: SnackbarHostState): ViewerChoicesState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val viewerStore = remember(context) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            ViewerChoiceStoreEntryPoint::class.java,
        ).viewerChoiceStore()
    }
    val viewerChoices by viewerStore.flow.collectAsStateWithLifecycle(ViewerChoices())
    val imagesLabel = stringResource(R.string.viewer_kind_images)
    val videosLabel = stringResource(R.string.viewer_kind_videos)
    val audioLabel = stringResource(R.string.viewer_kind_audio)
    val noneLabel = stringResource(R.string.settings_viewer_none)
    val clearedMessage = stringResource(R.string.settings_viewer_cleared)
    val subtitle = remember(viewerChoices) {
        val parts = listOfNotNull(
            viewerChoices.image?.let { "$imagesLabel: ${appLabelFor(context, it)}" },
            viewerChoices.video?.let { "$videosLabel: ${appLabelFor(context, it)}" },
            viewerChoices.audio?.let { "$audioLabel: ${appLabelFor(context, it)}" },
        )
        if (parts.isEmpty()) noneLabel else parts.joinToString(" · ")
    }
    return ViewerChoicesState(
        choices = viewerChoices,
        subtitle = subtitle,
        clearIfAny = {
            if (viewerChoices.anyRemembered) {
                scope.launch {
                    viewerStore.clearAll()
                    snackbarHost.showSnackbar(clearedMessage)
                }
            }
        },
    )
}
