/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.dao.NoteDao
import com.relay.sms.data.local.db.dao.NoteMessageDao
import com.relay.sms.domain.clientmode.ClientAction
import com.relay.sms.sync.SyncProtocol
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Encodes a [ClientAction] into its hub frame plus the
 * [ActionKey] the hub's `action_result` answers with, resolving
 * local ids to hub ids (null when an id has no hub id — the
 * frame cannot go out). Split out of [ClientActionSender] when
 * that class crossed Detekt's LargeClass threshold again; the
 * sender keeps the pending-revert bookkeeping.
 */
@Singleton
class ClientActionEncoder @Inject constructor(
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val noteDao: NoteDao,
    private val noteMessageDao: NoteMessageDao,
) {

    /** The identity an `action_result` answers with: action + hub ids. */
    data class ActionKey(val action: String, val hubConversationId: String?, val hubMessageId: String?)

    data class EncodedAction(val text: String, val key: ActionKey)

    suspend fun hubConversationId(localConversationId: Long): Long? =
        conversationDao.findById(localConversationId)?.hubConversationId

    suspend fun encode(action: ClientAction): EncodedAction? = when (action) {
        is ClientAction.MarkRead -> {
            val hubId = hubConversationId(action.localConversationId) ?: return null
            EncodedAction(
                ClientFrames.encodeMarkRead(SyncProtocol.MarkRead(hubId.toString())),
                ActionKey(ACTION_MARK_READ, hubId.toString(), null),
            )
        }
        is ClientAction.MarkUnread -> {
            val hubId = hubConversationId(action.localConversationId) ?: return null
            EncodedAction(
                ClientFrames.encodeMarkUnread(SyncProtocol.MarkUnread(hubId.toString())),
                ActionKey(ACTION_MARK_UNREAD, hubId.toString(), null),
            )
        }
        ClientAction.MarkAllRead -> EncodedAction(
            ClientFrames.encodeMarkAllRead(),
            ActionKey(ACTION_MARK_ALL_READ, null, null),
        )
        is ClientAction.SetPin -> flagAction(action.localConversationId, action.value, ACTION_SET_PIN) { id, v ->
            ClientFrames.encodeSetPin(SyncProtocol.SetPin(id, v))
        }
        is ClientAction.SetArchived -> flagAction(
            action.localConversationId,
            action.value,
            ACTION_SET_ARCHIVED,
        ) { id, v ->
            ClientFrames.encodeSetArchived(SyncProtocol.SetArchived(id, v))
        }
        is ClientAction.SetMuted -> flagAction(action.localConversationId, action.value, ACTION_SET_MUTED) { id, v ->
            ClientFrames.encodeSetMuted(SyncProtocol.SetMuted(id, v))
        }
        is ClientAction.SetVault -> flagAction(
            action.localConversationId,
            action.value,
            ACTION_SET_VAULT,
        ) { id, v ->
            ClientFrames.encodeSetVault(SyncProtocol.SetVault(id, v))
        }
        is ClientAction.SetBlocked -> flagAction(
            action.localConversationId,
            action.value,
            ACTION_SET_BLOCKED,
        ) { id, v ->
            ClientFrames.encodeSetBlocked(SyncProtocol.SetBlocked(id, v))
        }
        is ClientAction.LeaveGroup -> {
            val hubId = hubConversationId(action.localConversationId) ?: return null
            EncodedAction(
                ClientFrames.encodeLeaveGroup(SyncProtocol.LeaveGroup(hubId.toString())),
                ActionKey(ACTION_LEAVE_GROUP, hubId.toString(), null),
            )
        }
        is ClientAction.LeavePlainGroup -> {
            val hubId = hubConversationId(action.localConversationId) ?: return null
            EncodedAction(
                ClientFrames.encodeLeavePlainGroup(
                    SyncProtocol.LeavePlainGroup(hubId.toString()),
                ),
                ActionKey(ACTION_LEAVE_PLAIN_GROUP, hubId.toString(), null),
            )
        }
        is ClientAction.SetChatColor -> {
            val hubId = hubConversationId(action.localConversationId) ?: return null
            EncodedAction(
                ClientFrames.encodeSetChatColor(
                    SyncProtocol.SetChatColor(hubId.toString(), action.color, action.gradient),
                ),
                ActionKey(ACTION_SET_CHAT_COLOR, hubId.toString(), null),
            )
        }
        is ClientAction.SetChatBackground -> {
            val hubId = hubConversationId(action.localConversationId) ?: return null
            EncodedAction(
                ClientFrames.encodeSetChatBackground(
                    SyncProtocol.SetChatBackground(
                        hubId.toString(),
                        action.kind,
                        action.color,
                        action.imageBase64,
                        action.brightness,
                    ),
                ),
                ActionKey(ACTION_SET_CHAT_BACKGROUND, hubId.toString(), null),
            )
        }
        is ClientAction.SetReaction -> {
            val hubConvId = hubConversationId(action.localConversationId) ?: return null
            val hubMsgId = messageDao.findById(action.localMessageId)?.hubMessageId ?: return null
            EncodedAction(
                ClientFrames.encodeSetReaction(
                    SyncProtocol.SetReaction(hubConvId.toString(), hubMsgId.toString(), action.emoji),
                ),
                ActionKey(ACTION_SET_REACTION, hubConvId.toString(), hubMsgId.toString()),
            )
        }
        is ClientAction.SetPinnedMessage -> {
            val hubConvId = hubConversationId(action.localConversationId) ?: return null
            val hubMsgId = action.localMessageId?.let { messageDao.findById(it)?.hubMessageId }
            if (action.localMessageId != null && hubMsgId == null) return null
            EncodedAction(
                ClientFrames.encodeSetPinnedMessage(
                    SyncProtocol.SetPinnedMessage(hubConvId.toString(), hubMsgId?.toString()),
                ),
                ActionKey(ACTION_SET_PINNED_MESSAGE, hubConvId.toString(), hubMsgId?.toString()),
            )
        }
        else -> encodeNoteAction(action)
    }

    /** The note half of [encodeAction] — split out for Detekt complexity. */
    private suspend fun encodeNoteAction(action: ClientAction): EncodedAction? = when (action) {
        is ClientAction.SetNotePin -> flagNoteAction(
            action.localNoteId,
            action.value,
            ACTION_SET_NOTE_PIN,
        ) { id, v ->
            ClientFrames.encodeSetNotePin(SyncProtocol.SetNotePin(id, v))
        }
        is ClientAction.SetNotePinnedMessage -> {
            val hubNoteId = hubNoteId(action.localNoteId) ?: return null
            val hubMsgId = action.localMessageId?.let { hubNoteMessageId(it) }
            if (action.localMessageId != null && hubMsgId == null) return null
            EncodedAction(
                ClientFrames.encodeSetNotePinnedMessage(
                    SyncProtocol.SetNotePinnedMessage(hubNoteId.toString(), hubMsgId?.toString()),
                ),
                ActionKey(ACTION_SET_NOTE_PINNED_MESSAGE, hubNoteId.toString(), hubMsgId?.toString()),
            )
        }
        is ClientAction.SetNoteArchived -> flagNoteAction(
            action.localNoteId,
            action.value,
            ACTION_SET_NOTE_ARCHIVED,
        ) { id, v ->
            ClientFrames.encodeSetNoteArchived(SyncProtocol.SetNoteArchived(id, v))
        }
        is ClientAction.SetNoteVault -> flagNoteAction(
            action.localNoteId,
            action.value,
            ACTION_SET_NOTE_VAULT,
        ) { id, v ->
            ClientFrames.encodeSetNoteVault(SyncProtocol.SetNoteVault(id, v))
        }
        is ClientAction.SetNoteCategory -> {
            val hubNoteId = hubNoteId(action.localNoteId) ?: return null
            EncodedAction(
                ClientFrames.encodeSetNoteCategory(
                    SyncProtocol.SetNoteCategory(
                        hubNoteId.toString(),
                        action.category?.wireKey,
                        action.customCategoryId?.toString(),
                    ),
                ),
                ActionKey(ACTION_SET_NOTE_CATEGORY, hubNoteId.toString(), null),
            )
        }
        is ClientAction.SetNoteColor -> {
            val hubNoteId = hubNoteId(action.localNoteId) ?: return null
            EncodedAction(
                ClientFrames.encodeSetNoteColor(
                    SyncProtocol.SetNoteColor(
                        hubNoteId.toString(),
                        action.colorArgb?.let { "#%06X".format(it and 0xFFFFFF) },
                    ),
                ),
                ActionKey(ACTION_SET_NOTE_COLOR, hubNoteId.toString(), null),
            )
        }
        is ClientAction.RenameNote -> {
            val hubNoteId = hubNoteId(action.localNoteId) ?: return null
            EncodedAction(
                ClientFrames.encodeRenameNote(
                    SyncProtocol.RenameNote(hubNoteId.toString(), action.title),
                ),
                ActionKey(ACTION_RENAME_NOTE, hubNoteId.toString(), null),
            )
        }
        is ClientAction.EditNoteMessage -> {
            val hubNoteId = hubNoteId(action.localNoteId) ?: return null
            val hubMsgId = hubNoteMessageId(action.localMessageId) ?: return null
            EncodedAction(
                ClientFrames.encodeEditNoteMessage(
                    SyncProtocol.EditNoteMessage(
                        hubNoteId.toString(),
                        hubMsgId.toString(),
                        action.body,
                    ),
                ),
                ActionKey(
                    ACTION_EDIT_NOTE_MESSAGE,
                    hubNoteId.toString(),
                    hubMsgId.toString(),
                ),
            )
        }
        else -> null
    }

    private suspend fun flagAction(
        localConversationId: Long,
        value: Boolean,
        action: String,
        encode: (String, Boolean) -> String,
    ): EncodedAction? {
        val hubId = hubConversationId(localConversationId) ?: return null
        return EncodedAction(encode(hubId.toString(), value), ActionKey(action, hubId.toString(), null))
    }

    /** Round 36 phase 2 — the note half of [flagAction]: pin / archive by hub note id. */
    private suspend fun flagNoteAction(
        localNoteId: Long,
        value: Boolean,
        action: String,
        encode: (String, Boolean) -> String,
    ): EncodedAction? {
        val hubId = hubNoteId(localNoteId) ?: return null
        return EncodedAction(encode(hubId.toString(), value), ActionKey(action, hubId.toString(), null))
    }

    private suspend fun hubNoteId(localNoteId: Long): Long? =
        noteDao.findById(localNoteId)?.hubNoteId

    private suspend fun hubNoteMessageId(localMessageId: Long): Long? =
        noteMessageDao.findById(localMessageId)?.hubNoteMessageId

    companion object {
        const val ACTION_MARK_READ = "mark_read"
        const val ACTION_MARK_UNREAD = "mark_unread"
        const val ACTION_MARK_ALL_READ = "mark_all_read"
        const val ACTION_SET_PIN = "set_pin"
        const val ACTION_SET_ARCHIVED = "set_archived"
        const val ACTION_SET_MUTED = "set_muted"
        const val ACTION_SET_BLOCKED = "set_blocked"
        const val ACTION_SET_VAULT = "set_vault"
        const val ACTION_LEAVE_GROUP = "leave_group"
        const val ACTION_LEAVE_PLAIN_GROUP = "leave_plain_group"
        const val ACTION_SET_CHAT_COLOR = "set_chat_color"
        const val ACTION_SET_CHAT_BACKGROUND = "set_chat_background"
        const val ACTION_SET_REACTION = "set_reaction"
        const val ACTION_SET_PINNED_MESSAGE = "set_pinned_message"
        const val ACTION_CREATE_CONVERSATION = "create_conversation"
        const val ACTION_CREATE_NOTE = "create_note"
        const val ACTION_CHUNKED_TRANSFER_CANCEL = "chunked_transfer_cancel"
        const val ACTION_DELETE_NOTE = "delete_note"
        const val ACTION_DELETE_NOTE_MESSAGE = "delete_note_message"
        const val ACTION_SET_NOTE_PIN = "set_note_pin"
        const val ACTION_SET_NOTE_PINNED_MESSAGE = "set_note_pinned_message"
        const val ACTION_SET_NOTE_ARCHIVED = "set_note_archived"
        const val ACTION_SET_NOTE_VAULT = "set_note_vault"
        const val ACTION_SET_NOTE_CATEGORY = "set_note_category"
        const val ACTION_SET_NOTE_COLOR = "set_note_color"
        const val ACTION_RENAME_NOTE = "rename_note"
        const val ACTION_EDIT_NOTE_MESSAGE = "edit_note_message"
        const val ACTION_EDIT_MESSAGE = "edit_message"
        const val ACTION_DELETE_MESSAGE = "delete_message"
        const val ACTION_DELETE_MESSAGES = "delete_messages"
    }
}
