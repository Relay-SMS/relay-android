/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.R
import com.relay.sms.ui.components.showError

/**
 * Item 8 — the snackbar for one category "Delete all messages"
 * outcome. Lives here, not in [ConversationsScreen], for the same
 * reason [MessagesDErreur] does: the screen sits at Detekt's
 * cyclomatic complexity ceiling AND its file function ceiling (35),
 * so the collector covers all three outcomes in a single branch
 * through [ConversationsViewModel.Event.CategoryDeleteAll] and this
 * function does the per-outcome work.
 */
internal suspend fun showCategoryDeleteAllResult(
    event: ConversationsViewModel.Event.CategoryDeleteAll,
    snackbarHost: androidx.compose.material3.SnackbarHostState,
    ctx: android.content.Context,
) {
    when (event) {
        ConversationsViewModel.Event.CategoryDeleteAllEmpty ->
            snackbarHost.showSnackbar(ctx.getString(R.string.category_delete_all_empty))
        is ConversationsViewModel.Event.CategoryDeleteAllDeleted -> {
            val msg = ctx.resources.getQuantityString(
                R.plurals.category_delete_all_done,
                event.count,
                event.count,
            )
            snackbarHost.showSnackbar(msg)
        }
        ConversationsViewModel.Event.CategoryDeleteAllFailed ->
            snackbarHost.showError(ctx.getString(R.string.category_delete_all_failed))
    }
}
