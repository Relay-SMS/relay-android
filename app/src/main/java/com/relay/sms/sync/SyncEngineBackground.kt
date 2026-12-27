/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

// -- Round 72: chat background ---------------------------------------
// The runners for `set_chat_background`, called by [SyncEngine].
// They live here, not in SyncEngine.kt: they touch no engine state
// beyond the source, the send lambda, and the server broadcast,
// and SyncEngine.kt is at the Detekt function limit (35 per file)
// — the same reason the call runners live in SyncEngineCalls.kt.

/**
 * Round 72 — applies one `set_chat_background` from a linked
 * device: validates the frame ([toBackgroundUpdate] — a bad
 * kind, a bad colour, bad base64, a non-JPEG or oversized image,
 * or a brightness outside 0–100 answers `invalid_request` and
 * never reaches the source; a non-numeric id answers
 * `unknown_conversation`), applies it through the source, and
 * answers `action_result` (`action: "set_chat_background"`,
 * the conversation id echoed). A successful apply is then
 * forwarded through [broadcast] (the server's broadcast —
 * every authenticated session that may see the conversation,
 * so a Vault background reaches declaring sessions only; the
 * originator hears its own frame back as an echo and
 * re-applies it idempotently); a refusal
 * forwards nothing, so the other devices never see a background
 * the hub refused. A throwing source answers `internal` the same
 * way — the socket stays up.
 */
internal suspend fun runSetChatBackground(
    source: SyncMessageSource,
    send: suspend (String) -> Unit,
    broadcast: (suspend (String) -> Unit)?,
    request: SyncProtocol.SetChatBackground,
    supportsVaultConversations: Boolean,
) {
    val conversationId = request.conversationId.toLongOrNull()
    val update = request.toBackgroundUpdate()
    val result = when {
        conversationId == null -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
            message = "Conversation not found.",
        )
        // Vault conversation sync — a Vault conversation's
        // background is unknown to a non-declaring session
        // (fail-closed on a lookup error).
        !supportsVaultConversations &&
            runCatching { source.isVaultConversation(conversationId) }
                .getOrDefault(true) -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
            message = "Conversation not found.",
        )
        update == null -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INVALID_REQUEST,
            message = "That background isn't valid.",
        )
        update is ChatBackgroundUpdate.Image ->
            source.setChatBackground(conversationId, update.bytes, null, update.brightness)
        update is ChatBackgroundUpdate.Color ->
            source.setChatBackground(conversationId, null, update.argb, null)
        update is ChatBackgroundUpdate.Clear ->
            source.setChatBackground(conversationId, null, null, null)
        // Unreachable: the two null checks above leave update
        // non-null, and ChatBackgroundUpdate is sealed to
        // Image/Color/Clear — but a subjectless `when` used as an
        // expression still needs an `else` for the compiler.
        else -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The background couldn't be saved on the phone.",
        )
    }
    send(
        SyncProtocol.encodeActionResult(
            SyncProtocol.ActionResult(
                action = "set_chat_background",
                conversationId = request.conversationId,
                ok = result.ok,
                code = result.code,
                message = result.message,
            ),
        ),
    )
    if (result.ok) {
        runCatching { broadcast?.invoke(SyncProtocol.encodeSetChatBackground(request)) }
    }
}

internal fun setChatBackgroundFailedInternal(conversationId: String): String =
    SyncProtocol.encodeActionResult(
        SyncProtocol.ActionResult(
            action = "set_chat_background",
            conversationId = conversationId,
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The background couldn't be saved on the phone.",
        ),
    )
