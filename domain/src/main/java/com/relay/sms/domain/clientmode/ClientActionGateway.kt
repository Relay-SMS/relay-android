/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.clientmode

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.categories.MessageCategory

/**
 * Client mode C3 — one write-back action a linked device sends to the hub
 * phone. Every action carries LOCAL ids: the sender resolves them to hub
 * ids at send time (the domain layer must never see hub ids).
 */
sealed interface ClientAction {
    /** Marks one conversation read (`mark_read`). */
    data class MarkRead(val localConversationId: Long) : ClientAction

    /** Marks one conversation unread (`mark_unread`). */
    data class MarkUnread(val localConversationId: Long) : ClientAction

    /** Marks every conversation read (`mark_all_read`). */
    data object MarkAllRead : ClientAction

    /** Pins or unpins a conversation (`set_pin`). */
    data class SetPin(val localConversationId: Long, val value: Boolean) : ClientAction

    /** Archives or unarchives a conversation (`set_archived`). */
    data class SetArchived(val localConversationId: Long, val value: Boolean) : ClientAction

    /** Mutes or unmutes a conversation (`set_muted`). */
    data class SetMuted(val localConversationId: Long, val value: Boolean) : ClientAction

    /** Blocks or unblocks every address of a conversation (`set_blocked`). */
    data class SetBlocked(val localConversationId: Long, val value: Boolean) : ClientAction

    data class LeaveGroup(val localConversationId: Long) : ClientAction

    data class LeavePlainGroup(val localConversationId: Long) : ClientAction

    /**
     * Round 62 — sets (or clears, with `color == null`) a
     * conversation's per-chat accent (`set_chat_color`). [color] is
     * the wire `"#RRGGBB"` (or null), exactly as the hub's
     * `set_chat_color` frame carries it — the sender resolves only
     * the conversation id to a hub id, never the color. Round 71
     * item 14 — [gradient] is the preset id from the same frame
     * (or null to clear it); colour and gradient are mutually
     * exclusive, so a gradient pick sends `color == null`.
     */
    data class SetChatColor(
        val localConversationId: Long,
        val color: String?,
        val gradient: String? = null,
    ) : ClientAction

    /**
     * Round 72 — sets (or clears, with `kind == "clear"`) a
     * conversation's chat background (`set_chat_background`).
     * [kind] is `"image"` | `"color"` | `"clear"`, exactly as
     * the hub's frame carries it; [color] is the wire
     * `"#RRGGBB"` (image and clear carry none); [imageBase64]
     * is the downscaled JPEG as standard base64 (colour and
     * clear carry none); [brightness] is the wire 0–100 dimming
     * (image only, absent = the default). The sender resolves
     * only the conversation id to a hub id, never the payload.
     * Backgrounds only — a gradient never rides this action.
     */
    data class SetChatBackground(
        val localConversationId: Long,
        val kind: String,
        val color: String?,
        val imageBase64: String?,
        val brightness: Int?,
    ) : ClientAction

    /** Sets (or clears, with `emoji == null`) a message's reaction (`set_reaction`). */
    data class SetReaction(
        val localConversationId: Long,
        val localMessageId: Long,
        val emoji: String?,
    ) : ClientAction

    /** Pins a message in a conversation, or unpins (`localMessageId == null`) (`set_pinned_message`). */
    data class SetPinnedMessage(
        val localConversationId: Long,
        val localMessageId: Long?,
    ) : ClientAction

    /** Phase 2 — pins or unpins a note (`set_note_pin`). */
    data class SetNotePin(val localNoteId: Long, val value: Boolean) : ClientAction

    /**
     * Round 63 — pins one entry of a note, or unpins (`localMessageId == null`)
     * (`set_note_pinned_message`). Mirrors [SetPinnedMessage] for conversations.
     */
    data class SetNotePinnedMessage(
        val localNoteId: Long,
        val localMessageId: Long?,
    ) : ClientAction

    /** Phase 2 — archives or unarchives a note (`set_note_archived`). */
    data class SetNoteArchived(val localNoteId: Long, val value: Boolean) : ClientAction

    /** Moves a note into / out of the Vault (`set_note_vault`). */
    data class SetNoteVault(val localNoteId: Long, val value: Boolean) : ClientAction

    /**
     * Moves a conversation into / out of the Vault
     * (`set_vault`) — the conversation twin of [SetNoteVault].
     * The local move is optimistic; the sender reverts it
     * when the hub refuses (`ok: false`) or the frame cannot
     * go out, like every other flag action.
     */
    data class SetVault(val localConversationId: Long, val value: Boolean) : ClientAction

    /**
     * Moves a note to a category (`set_note_category`): a built-in
     * [category] OR a [customCategoryId] (hub category ids land
     * verbatim on a tablet, so the local id IS the wire id); both
     * null clears back to the Personal default.
     */
    data class SetNoteCategory(
        val localNoteId: Long,
        val category: MessageCategory?,
        val customCategoryId: Long?,
    ) : ClientAction

    /** Sets a note's bubble colour (`set_note_color`); null clears. */
    data class SetNoteColor(val localNoteId: Long, val colorArgb: Int?) : ClientAction

    /** Phase 2 — renames a note (`rename_note`). */
    data class RenameNote(val localNoteId: Long, val title: String) : ClientAction

    /**
     * Phase 2 — edits a note entry's text (`edit_note_message`).
     * The hub answers `action_result` on success AND on failure
     * (like every other write-back action), and ALSO broadcasts
     * `note_message_updated` to all sessions; either success
     * signal drops the pending revert, whichever arrives first.
     * A refusal (`action_result` `ok:false`) runs the revert.
     */
    data class EditNoteMessage(
        val localNoteId: Long,
        val localMessageId: Long,
        val body: String,
    ) : ClientAction
}

/**
 * Client mode C3 — the domain-facing write-back gateway: the repository
 * and use cases apply their optimistic change locally, then hand the
 * action to the sender, which owns the frame and the revert. The hub is
 * authoritative: when it answers `ok:false`, the sender runs [revert].
 *
 * The real implementation is [com.relay.sms.sync.client.ClientActionSender]
 * (app module — the domain layer cannot import app classes, and the gateway
 * is the seam). Bound in `ClientSyncModule`; Hilt always provides the real
 * one in production, so [NoOpClientActionGateway] only exists as a default
 * constructor value so existing tests keep compiling untouched.
 */
interface ClientActionGateway {

    /** True when the device is a linked device (not the hub phone). */
    suspend fun isClientMode(): Boolean

    /**
     * Sends one write-back frame. The caller already applied the
     * optimistic change; [revert] undoes it. Returns false when the
     * frame could not be sent (offline, or an id that could not be
     * resolved to a hub id) — the sender runs [revert] before
     * returning, so the caller never reverts itself. On success the
     * sender holds [revert] until the hub's `action_result` answers:
     * `ok:false` runs it, `ok:true` drops it. Pass no revert only
     * when there is nothing to undo (`mark_all_read` — the hub never
     * refuses it, and the next sync re-aligns the counts anyway).
     */
    suspend fun sendAction(action: ClientAction, revert: (suspend () -> Unit)? = null): Boolean

    /**
     * Sends `create_conversation` and awaits the hub's answer (up to
     * 20 s). Returns the LOCAL conversation id — the engine upserts
     * the conversation before the answer is delivered, so the row
     * exists by the time this returns. Offline → [AppError.ClientOffline].
     */
    suspend fun createConversation(addresses: List<String>, customName: String?): Outcome<Long>

    /**
     * Phase 2 — sends `create_note` and awaits the hub's answer (up
     * to 20 s). Returns the LOCAL note id — the engine upserts the
     * note before the answer is delivered, so the row exists by the
     * time this returns. Offline → [AppError.ClientOffline].
     */
    suspend fun createNote(title: String): Outcome<Long>

    /**
     * Phase 2 — sends `delete_note` and awaits the hub's answer (up
     * to 20 s). The caller deletes its local row only on success —
     * the delete is applied on the hub first. Offline → [AppError.ClientOffline].
     */
    suspend fun deleteNote(localNoteId: Long): Outcome<Unit>

    /**
     * Phase 2 — sends `delete_note_message` and awaits the hub's
     * answer (up to 20 s). The caller deletes its local row only on
     * success. Offline → [AppError.ClientOffline].
     */
    suspend fun deleteNoteMessage(localNoteId: Long, localMessageId: Long): Outcome<Unit>

    /**
     * E2E edit/delete — sends `edit_message` and awaits the hub's
     * answer. Awaited, not optimistic: the composer keeps its
     * edit mode open on failure, so the caller needs the verdict
     * before touching local state — on success the hub's
     * broadcast `message_updated` applies the new body locally.
     * Offline → [AppError.ClientOffline]. The default keeps
     * existing fakes compiling; the real sender overrides it.
     */
    suspend fun editMessage(localMessageId: Long, body: String): Outcome<Unit> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))

    /**
     * E2E edit/delete — sends `delete_message` and awaits the
     * hub's answer. [MessageDeleteScope.ME] deletes the hub copy
     * (the deletion syncs back to every linked device, this one
     * included, as `message_deleted`); [MessageDeleteScope.EVERYONE]
     * is the E2E delete-for-everyone the hub validates. Awaited
     * like [editMessage]: the local row goes only when the hub
     * confirms (its broadcast removes it). Offline →
     * [AppError.ClientOffline].
     */
    suspend fun deleteMessage(
        localMessageId: Long,
        scope: MessageDeleteScope,
    ): Outcome<Unit> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))

    /**
     * Deletes several messages as one removal (a grouped HD
     * send's members): one hub command, one batch broadcast, so
     * the group vanishes whole on every device.
     */
    suspend fun deleteMessages(
        localMessageIds: List<Long>,
        scope: MessageDeleteScope,
    ): Outcome<Unit> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))

    /**
     * Disappearing messages — sends `set_disappearing_timer`
     * ([timerMs] `0` = off) and awaits the hub's answer. Awaited,
     * not optimistic, like [editMessage]: the hub runs the phone
     * UI's own path (an encrypted change dispatches to the peer /
     * every group member first and only then moves the hub timer;
     * a not-encrypted change is local-only on the hub), so nothing
     * is applied on this device first — on success the hub's
     * `conversation_updated` carries the new timer back. A refusal
     * fails with [AppError.Validation] carrying the hub's
     * `action_result` code (`peer_not_capable` when everyone has
     * not updated Relay yet, `send_failed` / `invalid_request` /
     * `unknown_conversation` otherwise), so the caller can show
     * the same dialogs the phone shows. Offline →
     * [AppError.ClientOffline]. The default keeps existing fakes
     * compiling; the real sender overrides it.
     */
    suspend fun setDisappearingTimer(
        localConversationId: Long,
        timerMs: Long,
    ): Outcome<Unit> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))
}

/** E2E edit/delete — how far a message deletion reaches. */
enum class MessageDeleteScope {
    /** Delete the hub copy; the deletion syncs to the user's linked devices. */
    ME,

    /** E2E delete-for-everyone (own sent/delivered encrypted text only). */
    EVERYONE,
}

/**
 * The no-op [ClientActionGateway] used as a default constructor value.
 * Reports hub mode, so every client branch that consults it keeps the
 * hub path — and fails loudly if a client action is ever attempted.
 */
object NoOpClientActionGateway : ClientActionGateway {
    override suspend fun isClientMode(): Boolean = false

    override suspend fun sendAction(action: ClientAction, revert: (suspend () -> Unit)?): Boolean = false

    override suspend fun createConversation(addresses: List<String>, customName: String?): Outcome<Long> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))

    override suspend fun createNote(title: String): Outcome<Long> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))

    override suspend fun deleteNote(localNoteId: Long): Outcome<Unit> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))

    override suspend fun deleteNoteMessage(localNoteId: Long, localMessageId: Long): Outcome<Unit> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))

    override suspend fun editMessage(localMessageId: Long, body: String): Outcome<Unit> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))

    override suspend fun deleteMessage(
        localMessageId: Long,
        scope: MessageDeleteScope,
    ): Outcome<Unit> =
        Outcome.Failure(AppError.Validation("client action gateway not provided"))
}
