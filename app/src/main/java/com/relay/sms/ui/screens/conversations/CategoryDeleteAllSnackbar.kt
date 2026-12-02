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

/**
 * The snackbar for one [ConversationsViewModel.Event], extracted from
 * [ConversationsScreen] so its `when` (seven branches, plus the two
 * `if`s inside) does not push that function over Detekt's complexity
 * threshold. Lives here, not in ConversationsScreen.kt, for the same
 * reason [showCategoryDeleteAllResult] does: that file already holds
 * 34 functions against Detekt's 35-per-file threshold, so a new
 * top-level helper there trades the CyclomaticComplexMethod finding
 * for a TooManyFunctions one (verified: a top-level version in that
 * file cleared the complexity but failed at exactly 35 functions,
 * and a local function inside the screen does not help either —
 * Detekt still counts its branches toward the screen, 45 → 46).
 * Pure move: every branch, string and call is unchanged. Suspend
 * because [androidx.compose.material3.SnackbarHostState.showSnackbar]
 * is suspend.
 */
internal suspend fun handleConversationsEvent(
    event: ConversationsViewModel.Event,
    snackbarHost: androidx.compose.material3.SnackbarHostState,
    ctx: android.content.Context,
    messagesDErreur: MessagesDErreur,
    blockPartialFormat: String,
) {
    when (event) {
        is ConversationsViewModel.Event.MovedToVault -> {
            val msg = if (event.count <= 1) {
                ctx.getString(R.string.vault_move_in_done)
            } else {
                ctx.resources.getQuantityString(
                    R.plurals.vault_bulk_move_in_done,
                    event.count,
                    event.count,
                )
            }
            snackbarHost.showSnackbar(msg)
        }
        is ConversationsViewModel.Event.MoveToVaultFailed ->
            snackbarHost.showError(ctx.getString(R.string.vault_move_in_failed))
        is ConversationsViewModel.Event.Erreur ->
            snackbarHost.showError(messagesDErreur.pour(event))
        is ConversationsViewModel.Event.BlockPartial ->
            snackbarHost.showError(
                String.format(
                    java.util.Locale.getDefault(),
                    blockPartialFormat,
                    event.blocked,
                    event.total,
                ),
            )
        is ConversationsViewModel.Event.IAmOkDoneWithSms -> {
            // v1.14.0 audit SEC-2 — différencier succès partiel vs
            // échec total. Si sent=0 mais failed>0, le reset a eu
            // lieu mais aucun contact n'a reçu le SMS → l'user doit
            // savoir pour relancer manuellement.
            if (event.sent > 0) {
                snackbarHost.showSnackbar(ctx.getString(R.string.emergency_i_am_ok_done))
            } else {
                snackbarHost.showError(ctx.getString(R.string.emergency_i_am_ok_send_failed))
            }
        }
        is ConversationsViewModel.Event.IAmOkDoneNoSms ->
            snackbarHost.showSnackbar(ctx.getString(R.string.emergency_i_am_ok_reset_only))
        // Item 8 — the category "Delete all messages" outcomes:
        // every outcome shows a snackbar now, so a silent
        // no-op can never again look like "nothing happens".
        // One branch for all three (see
        // [ConversationsViewModel.Event.CategoryDeleteAll]):
        // this screen is at Detekt's complexity ceiling.
        is ConversationsViewModel.Event.CategoryDeleteAll ->
            showCategoryDeleteAllResult(event, snackbarHost, ctx)
    }
}
