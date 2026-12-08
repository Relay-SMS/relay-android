/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.dao.NoteDao
import com.relay.sms.data.local.db.dao.NoteMessageDao
import com.relay.sms.domain.clientmode.ClientAction
import com.relay.sms.domain.clientmode.ClientActionGateway
import com.relay.sms.domain.clientmode.MessageDeleteScope
import com.relay.sms.domain.model.GroupName
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.ProbeResult
import com.relay.sms.sync.SyncProtocol
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Client mode C3 — the write-back sender for a linked device.
 *
 * Callers apply their optimistic change locally, then hand the action
 * here: the sender resolves the local ids to hub ids, sends the frame,
 * and holds the revert until the hub's `action_result` answers — the
 * hub is authoritative, so `ok:false` runs the revert. When the frame
 * cannot go out at all (offline, or an id that has no hub id), the
 * revert runs immediately and the call returns false.
 *
 * One exception to the revert rule, ported from the desktop: a
 * `set_reaction` refused with `send_failed` does NOT revert — the
 * phone sets the reaction locally first and only the SMS failed, so
 * the reaction stays set on the hub.
 *
 * The sender also owns `create_conversation`: one create at a time
 * (the frame carries no request id, so the next
 * `conversation_created` answers it), awaited up to 20 s. The engine
 * upserts the conversation before delivering the answer, so the local
 * row exists by the time the caller reads it. `dial_request` follows
 * the same shape (one dial at a time, awaited up to 10 s) — the
 * tablet asks the hub to place a cellular call, and the audio stays
 * on the phone. `end_call_request` follows the same shape (one
 * hangup at a time, awaited up to 10 s) — the tablet asks the hub
 * to end the current call, and is answered by `end_call_result`.
 *
 * Round 71 item 3 — `send_read_receipt` is the exception to the awaited shape: the tablet asks
 * the hub to send the 1:1 read receipt for a thread it just marked read, and the phone answers
 * NOTHING either way (it re-gates the frame with its own toggle + live session and drops a
 * gated frame silently), so there is nothing to await and no revert to hold — the frame is
 * fire-and-forget ([sendReadReceipt]), like the desktop's. Gap 4c adds the group mirror
 * (`send_group_read_receipt`, [sendGroupReadReceipt]) — same shape, group threads only.
 *
 * Gap 8 — `set_e2e_verified` and `retry_e2e_probe` are awaited like a dial ([dial]): one
 * at a time, answered by `action_result` (the address echoed — NOT a [ClientAction] key,
 * so the pending deferred lives on its own mutex, not in [pendingActions]). The retry's
 * answer maps to the hub path's own [com.relay.sms.e2e.ProbeResult], so the thread shows
 * the same snackbar either way; a refusal code the hub invents later maps to
 * [com.relay.sms.e2e.ProbeResult.SendFailed].
 * Round 74 — those two, plus `set_display_setting` and `set_profile`, live in
 * [ClientWritebackSender] now (this class crossed Detekt's LargeClass threshold) —
 * the delegates below keep callers unchanged.
 *
 * Round 36 phase 2 — notes follow the same shapes: `create_note`
 * (one at a time, awaited up to 20 s, answered by `note_created`
 * or a refused `action_result`), `delete_note` /
 * `delete_note_message` (awaited up to 20 s, answered by
 * `action_result` — the caller deletes its local row only on
 * success), and the pin / archive / rename / edit actions (optimistic
 * + revert, like the conversation flags). An edit's success is the
 * `note_message_updated` broadcast, which drops the pending revert
 * via [onNoteMessageUpdated] — the `action_result` `ok:true` does
 * the same, whichever arrives first.
 */
@Suppress("TooManyFunctions")
@Singleton
class ClientActionSender @Inject constructor(
    private val channel: ClientSyncChannel,
    private val conversationDao: ConversationDao,
    private val messageDao: MessageDao,
    private val settings: AppSettingsSource,
    private val noteDao: NoteDao,
    private val noteMessageDao: NoteMessageDao,
    private val writebackSender: ClientWritebackSender,
) : ClientActionGateway {

    /** The identity an `action_result` answers with: action + hub ids. */
    private data class ActionKey(val action: String, val hubConversationId: String?, val hubMessageId: String?)

    private data class EncodedAction(val text: String, val key: ActionKey)

    private val mutex = Mutex()
    private val pendingActions = mutableMapOf<ActionKey, (suspend () -> Unit)?>()
    private val createMutex = Mutex()
    private var pendingCreate: CompletableDeferred<Outcome<Long>>? = null
    private val dialMutex = Mutex()
    private var pendingDial: CompletableDeferred<Outcome<Unit>>? = null
    private val endCallMutex = Mutex()
    private var pendingEndCall: CompletableDeferred<Outcome<Unit>>? = null
    private val noteCreateMutex = Mutex()
    private var pendingNoteCreate: CompletableDeferred<Outcome<Long>>? = null

    /** Awaited note deletes, keyed like the reverts — several may be in flight at once. */
    private val pendingDeletes = mutableMapOf<ActionKey, CompletableDeferred<Outcome<Unit>>>()

    override suspend fun isClientMode(): Boolean =
        (settings.hydratedOrNull() ?: AppSettings()).mode == DeviceMode.CLIENT

    override suspend fun sendAction(action: ClientAction, revert: (suspend () -> Unit)?): Boolean {
        val encoded = encodeAction(action)
        if (encoded == null) {
            // An id that could not be resolved to a hub id (a
            // hub-mode leftover row, or a message not yet synced):
            // the frame cannot go out, so the optimistic change is
            // undone right here.
            runRevert(revert)
            return false
        }
        if (!channel.send(encoded.text)) {
            runRevert(revert)
            return false
        }
        mutex.withLock { pendingActions[encoded.key] = revert }
        return true
    }

    override suspend fun createConversation(addresses: List<String>, customName: String?): Outcome<Long> {
        if (addresses.isEmpty()) return Outcome.Failure(AppError.Validation("no recipients"))
        val name = customName?.trim()?.takeIf { it.isNotEmpty() }
        // One create at a time: the frame carries no request id, so
        // the next `conversation_created` is the answer to this one.
        return createMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Long>>()
            mutex.withLock { pendingCreate = deferred }
            val sent = channel.send(
                ClientFrames.encodeCreateConversation(SyncProtocol.CreateConversation(addresses, name)),
            )
            if (!sent) {
                mutex.withLock { if (pendingCreate === deferred) pendingCreate = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(CREATE_TIMEOUT_MS) { deferred.await() }
                ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingCreate === deferred) pendingCreate = null }
            outcome
        }
    }

    /**
     * Round 36 phase 2 — sends `create_note` and awaits the hub's
     * answer (up to 20 s): `note_created` (success) or a refused
     * `action_result`. Returns the LOCAL note id — the engine
     * upserts the note before the answer is delivered, so the row
     * exists by the time this returns. One create at a time (the
     * frame carries a client UUID, but the answer carries no
     * request id, so the next `note_created` is the answer to this
     * one). Offline → [AppError.ClientOffline].
     */
    override suspend fun createNote(title: String): Outcome<Long> {
        if (title.isBlank()) return Outcome.Failure(AppError.Validation("no title"))
        return noteCreateMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Long>>()
            mutex.withLock { pendingNoteCreate = deferred }
            val sent = channel.send(
                ClientFrames.encodeCreateNote(
                    SyncProtocol.CreateNote(UUID.randomUUID().toString(), title),
                ),
            )
            if (!sent) {
                mutex.withLock { if (pendingNoteCreate === deferred) pendingNoteCreate = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(CREATE_TIMEOUT_MS) { deferred.await() }
                ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingNoteCreate === deferred) pendingNoteCreate = null }
            outcome
        }
    }

    /**
     * Round 36 phase 2 — sends `delete_note` and awaits the hub's
     * `action_result` (up to 20 s). The caller deletes its local
     * row only on success — a deleted row cannot be reverted.
     * Several deletes may be in flight at once (keyed by note);
     * a second delete of the SAME note awaits the first instead
     * of sending a second frame. Offline → [AppError.ClientOffline].
     */
    override suspend fun deleteNote(localNoteId: Long): Outcome<Unit> {
        val hubId = noteDao.findById(localNoteId)?.hubNoteId
            ?: return Outcome.Failure(AppError.Validation("note is not synced with the phone"))
        return awaitDelete(ActionKey(ACTION_DELETE_NOTE, hubId.toString(), null)) {
            ClientFrames.encodeDeleteNote(SyncProtocol.DeleteNote(hubId.toString()))
        }
    }

    /**
     * Round 36 phase 2 — sends `delete_note_message` and awaits
     * the hub's `action_result` (up to 20 s). Same shape as
     * [deleteNote]: the caller deletes its local row only on
     * success.
     */
    override suspend fun deleteNoteMessage(localNoteId: Long, localMessageId: Long): Outcome<Unit> {
        val hubNoteId = noteDao.findById(localNoteId)?.hubNoteId
            ?: return Outcome.Failure(AppError.Validation("note is not synced with the phone"))
        val hubMessageId = noteMessageDao.findById(localMessageId)?.hubNoteMessageId
            ?: return Outcome.Failure(AppError.Validation("entry is not synced with the phone"))
        return awaitDelete(
            ActionKey(ACTION_DELETE_NOTE_MESSAGE, hubNoteId.toString(), hubMessageId.toString()),
        ) {
            ClientFrames.encodeDeleteNoteMessage(
                SyncProtocol.DeleteNoteMessage(hubNoteId.toString(), hubMessageId.toString()),
            )
        }
    }

    /**
     * E2E edit/delete — sends `edit_message` and awaits the hub's
     * `action_result` (up to 20 s), the [deleteNote] shape: the
     * composer keeps its edit mode open on failure, so nothing is
     * applied locally first — on success the hub's broadcast
     * `message_updated` carries the new body back. The frame
     * carries only the hub message id; the key still names the
     * hub conversation so the hub's echoed `action_result`
     * matches exactly (a refusal that could not resolve the
     * conversation matches by action + message id instead — see
     * [onActionResultForKey]). Offline → [AppError.ClientOffline].
     */
    override suspend fun editMessage(localMessageId: Long, body: String): Outcome<Unit> {
        val row = messageDao.findById(localMessageId)
        val hubMessageId = row?.hubMessageId
            ?: return Outcome.Failure(AppError.Validation("message is not synced with the phone"))
        val hubConversationId = row.let { hubConversationId(it.conversationId) }
        return awaitDelete(
            ActionKey(ACTION_EDIT_MESSAGE, hubConversationId?.toString(), hubMessageId.toString()),
        ) {
            ClientFrames.encodeEditMessage(
                SyncProtocol.EditMessage(hubMessageId.toString(), body),
            )
        }
    }

    /**
     * E2E edit/delete — sends `delete_message` and awaits the
     * hub's `action_result` (up to 20 s), the [editMessage]
     * shape: the local row goes only when the hub confirms (its
     * broadcast `message_deleted` removes it here and on every
     * other linked device). Offline → [AppError.ClientOffline].
     */
    override suspend fun deleteMessage(
        localMessageId: Long,
        scope: MessageDeleteScope,
    ): Outcome<Unit> {
        val row = messageDao.findById(localMessageId)
        val hubMessageId = row?.hubMessageId
            ?: return Outcome.Failure(AppError.Validation("message is not synced with the phone"))
        val hubConversationId = row.let { hubConversationId(it.conversationId) }
        val wireScope = when (scope) {
            MessageDeleteScope.ME -> SyncProtocol.DeleteMessage.SCOPE_ME
            MessageDeleteScope.EVERYONE -> SyncProtocol.DeleteMessage.SCOPE_EVERYONE
        }
        return awaitDelete(
            ActionKey(ACTION_DELETE_MESSAGE, hubConversationId?.toString(), hubMessageId.toString()),
        ) {
            ClientFrames.encodeDeleteMessage(
                SyncProtocol.DeleteMessage(hubMessageId.toString(), wireScope),
            )
        }
    }

    /**
     * Batch twin of [deleteMessage] for a grouped send's
     * members: one `delete_messages` command, one hub batch
     * erase, one `messages_deleted` broadcast — the group
     * vanishes whole here and on every other device.
     */
    override suspend fun deleteMessages(
        localMessageIds: List<Long>,
        scope: MessageDeleteScope,
    ): Outcome<Unit> {
        val rows = localMessageIds.distinct().map { messageDao.findById(it) }
        val hubMessageIds = rows.map { it?.hubMessageId }
        if (hubMessageIds.isEmpty() || hubMessageIds.any { it == null }) {
            return Outcome.Failure(AppError.Validation("message is not synced with the phone"))
        }
        val hubConversationId = rows.first()?.let { hubConversationId(it.conversationId) }
        val wireScope = when (scope) {
            MessageDeleteScope.ME -> SyncProtocol.DeleteMessage.SCOPE_ME
            MessageDeleteScope.EVERYONE -> SyncProtocol.DeleteMessage.SCOPE_EVERYONE
        }
        return awaitDelete(
            ActionKey(
                ACTION_DELETE_MESSAGES,
                hubConversationId?.toString(),
                hubMessageIds.first().toString(),
            ),
        ) {
            ClientFrames.encodeDeleteMessages(
                SyncProtocol.DeleteMessages(
                    hubMessageIds.map { it.toString() },
                    wireScope,
                ),
            )
        }
    }

    /**
     * HD-send recovery write-back: ask the hub to request the
     * missing pieces of a stalled transfer this linked device is
     * rendering. Fire-and-forget (the hub re-gates stall/backoff
     * from its own rows; the next render re-asks if offline).
     */
    suspend fun requestChunkRecovery(localConversationId: Long, transferId: String) {
        val hubId = hubConversationId(localConversationId) ?: return
        channel.send(
            ClientFrames.encodeChunkRecoveryRequest(
                SyncProtocol.ChunkRecoveryRequest(hubId.toString(), transferId),
            ),
        )
    }

    /**
     * Chunked-transfer cancel write-back: ask the hub to stop
     * the transfer there (dispatch, rows, retained source, peer
     * notice) and await its `action_result`, like a delete.
     * [direction] is the frame's outgoing/incoming tag.
     */
    suspend fun cancelChunkTransfer(
        localConversationId: Long,
        transferId: String,
        direction: String,
    ): Outcome<Unit> {
        val hubId = hubConversationId(localConversationId)
            ?: return Outcome.Failure(AppError.ClientOffline)
        return awaitDelete(
            ActionKey(ACTION_CHUNKED_TRANSFER_CANCEL, hubId.toString(), transferId),
        ) {
            ClientFrames.encodeChunkedTransferCancel(
                SyncProtocol.ChunkedTransferCancel(
                    hubId.toString(),
                    transferId,
                    direction,
                ),
            )
        }
    }

    /**
     * Round 36 phase 2 — the awaited-delete shape: one deferred
     * per key, the frame sent once, the `action_result` completing
     * it. A second caller for the same key awaits the same
     * deferred instead of sending a second frame.
     */
    private suspend fun awaitDelete(
        key: ActionKey,
        encode: () -> String,
    ): Outcome<Unit> {
        var created = false
        val deferred = mutex.withLock {
            pendingDeletes[key]?.let { return@withLock it }
            CompletableDeferred<Outcome<Unit>>().also {
                pendingDeletes[key] = it
                created = true
            }
        }
        if (created) {
            if (!channel.send(encode())) {
                mutex.withLock { pendingDeletes.remove(key) }
                return Outcome.Failure(AppError.ClientOffline)
            }
        }
        val outcome = withTimeoutOrNull(CREATE_TIMEOUT_MS) { deferred.await() }
            ?: Outcome.Failure(AppError.Network())
        mutex.withLock { if (pendingDeletes[key] === deferred) pendingDeletes.remove(key) }
        return outcome
    }

    /**
     * Client mode — tablet calls: sends `dial_request` and awaits
     * the hub's `dial_result` (up to 10 s). Success means the phone
     * placed the call — the off-hook transition follows as
     * `call_state` `dialing`, and the audio stays on the phone.
     * Failure carries the hub's short error code
     * (`permission_denied`, `no_number`, `failed`) as the
     * [AppError.Validation] message, so the caller can explain it.
     * One dial at a time (the frame carries no request id, so the
     * next `dial_result` answers it); a dial and a create may be in
     * flight together — different frames, different answers.
     */
    suspend fun dial(number: String): Outcome<Unit> {
        if (number.isBlank()) return Outcome.Failure(AppError.Validation("no number"))
        return dialMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Unit>>()
            mutex.withLock { pendingDial = deferred }
            val sent = channel.send(
                ClientFrames.encodeDialRequest(SyncProtocol.DialRequest(number)),
            )
            if (!sent) {
                mutex.withLock { if (pendingDial === deferred) pendingDial = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(DIAL_TIMEOUT_MS) { deferred.await() }
                ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingDial === deferred) pendingDial = null }
            outcome
        }
    }

    /**
     * The `dial_result` answer: completes the pending dial. A
     * refused dial fails with the hub's error code — the engine
     * clears the outgoing call state it set for the dial.
     */
    suspend fun onDialResult(result: SyncProtocol.DialResult) {
        val deferred = mutex.withLock { pendingDial?.also { pendingDial = null } } ?: return
        val outcome = if (result.ok) {
            Outcome.Success(Unit)
        } else {
            Outcome.Failure(AppError.Validation(result.error ?: SyncProtocol.DialResult.FAILED))
        }
        deferred.complete(outcome)
    }

    /**
     * Client mode — tablet calls: sends `end_call_request` and
     * awaits the hub's `end_call_result` (up to 10 s). Success
     * means the phone ended the call — the hangup follows as
     * `call_state` `ended`, and the popup dismisses itself.
     * Failure carries the hub's short error code
     * (`permission_denied`, `no_call`, `failed`) as the
     * [AppError.Validation] message, so the caller can explain it.
     * One hangup at a time (the frame carries no request id, so
     * the next `end_call_result` answers it); an end and a dial
     * may be in flight together — different frames, different
     * answers. No number: the phone ends whatever call is in
     * progress, so the button shows even for a withheld number.
     */
    suspend fun endCall(): Outcome<Unit> {
        return endCallMutex.withLock {
            val deferred = CompletableDeferred<Outcome<Unit>>()
            mutex.withLock { pendingEndCall = deferred }
            val sent = channel.send(
                ClientFrames.encodeEndCallRequest(),
            )
            if (!sent) {
                mutex.withLock { if (pendingEndCall === deferred) pendingEndCall = null }
                return@withLock Outcome.Failure(AppError.ClientOffline)
            }
            val outcome = withTimeoutOrNull(END_CALL_TIMEOUT_MS) { deferred.await() }
                ?: Outcome.Failure(AppError.Network())
            mutex.withLock { if (pendingEndCall === deferred) pendingEndCall = null }
            outcome
        }
    }

    /**
     * The `end_call_result` answer: completes the pending hangup.
     * A refused end fails with the hub's error code — the call is
     * still ringing, so the popup stays up and the user can tap
     * the hangup button again.
     */
    suspend fun onEndCallResult(result: SyncProtocol.EndCallResult) {
        val deferred = mutex.withLock { pendingEndCall?.also { pendingEndCall = null } } ?: return
        val outcome = if (result.ok) {
            Outcome.Success(Unit)
        } else {
            Outcome.Failure(AppError.Validation(result.error ?: SyncProtocol.EndCallResult.FAILED))
        }
        deferred.complete(outcome)
    }

    /**
     * Round 71 item 3 — sends a `send_read_receipt` for the thread
     * this device just marked read: the hub conversation id (the
     * protocol rule — a decimal string) + the `read_up_to`
     * watermark in epoch millis, the desktop's shape unchanged.
     * Fire-and-forget, NOT a [ClientAction]: the phone answers
     * nothing either way, so there is no `action_result` to await
     * and no revert to hold — a frame that cannot go out (offline,
     * or a conversation with no hub id) just returns false and the
     * caller retries on the next mark-read episode. Groups never
     * reach here: the caller only sends for 1:1 threads (the hub
     * drops a group on this frame — exactly 1 address); group
     * reads ride [sendGroupReadReceipt] instead.
     */
    suspend fun sendReadReceipt(localConversationId: Long, readUpToMs: Long): Boolean {
        val hubId = hubConversationId(localConversationId) ?: return false
        return channel.send(
            ClientFrames.encodeSendReadReceipt(
                SyncProtocol.SendReadReceipt(hubId.toString(), readUpToMs),
            ),
        )
    }

    /**
     * Gap 4c — sends a `send_group_read_receipt` for the group
     * thread this device just marked read: the hub conversation
     * id (the protocol rule — a decimal string) + the
     * `read_up_to` watermark in epoch millis. The mirror of
     * [sendReadReceipt], which stays 1:1-only. Same
     * fire-and-forget shape, NOT a [ClientAction]: the phone
     * answers nothing either way (it re-gates the frame with
     * its own toggle + live group session and drops a gated
     * frame silently), so there is no `action_result` to await
     * and no revert to hold — a frame that cannot go out
     * (offline, or a conversation with no hub id) just returns
     * false and the caller retries on the next mark-read
     * episode. Group-only: the caller only sends for group
     * threads (the hub drops a 1:1 on this frame).
     */
    suspend fun sendGroupReadReceipt(localConversationId: Long, readUpToMs: Long): Boolean {
        val hubId = hubConversationId(localConversationId) ?: return false
        return channel.send(
            ClientFrames.encodeSendGroupReadReceipt(
                SyncProtocol.SendGroupReadReceipt(hubId.toString(), readUpToMs),
            ),
        )
    }

    suspend fun setE2eVerified(address: String, verified: Boolean): Outcome<Unit> =
        writebackSender.setE2eVerified(address, verified)

    suspend fun setDisplaySetting(value: SyncProtocol.SetDisplaySetting): Outcome<Unit> =
        writebackSender.setDisplaySetting(value)

    suspend fun setCategoryMuted(value: SyncProtocol.SetCategoryMuted): Outcome<Unit> =
        writebackSender.setCategoryMuted(value)

    suspend fun setProfile(value: SyncProtocol.SetProfile): Outcome<Unit> =
        writebackSender.setProfile(value)

    suspend fun retryE2eProbe(localConversationId: Long, method: String): Outcome<ProbeResult> =
        writebackSender.retryE2eProbe(localConversationId, method)

    /**
     * Round 72 — sends a `rename_conversation` for the group
     * this device just renamed: the hub conversation id (the
     * protocol rule — a decimal string) + the new name, or null
     * to clear it. Fire-and-forget, NOT a [ClientAction]: the
     * phone answers NOTHING either way (it normalizes the name
     * with [GroupName] — 40 chars, invisible characters
     * stripped — applies it, and broadcasts it to the group's
     * Relay members as the 0x0B group-name packet), so there is
     * no `action_result` to await and no revert to hold — the
     * renaming device learns the normalized name back through
     * the usual `conversation_updated` push. The caller applies
     * the rename locally first (the optimistic write), so a
     * frame that cannot go out (offline, or a conversation with
     * no hub id) just returns false and the next sync corrects
     * the local name. A blank name normalizes to null (clear),
     * never to an empty string — the frame never carries `""`.
     * Group-only: the caller only sends for group threads (the
     * hub drops a 1:1 on this frame).
     */
    suspend fun renameConversation(localConversationId: Long, raw: String?): Boolean {
        val hubId = hubConversationId(localConversationId) ?: return false
        return channel.send(
            ClientFrames.encodeRenameConversation(
                SyncProtocol.RenameConversation(hubId.toString(), GroupName.normalize(raw)),
            ),
        )
    }

    /** The `action_result` for a write-back (or a refused create): revert on `ok:false`. */
    suspend fun onActionResult(result: SyncProtocol.ActionResult) {
        // Round 74 — the four write-backs live in
        // [ClientWritebackSender] now; it answers first, and
        // anything it does not own falls through here.
        if (writebackSender.onActionResult(result)) return
        when (result.action) {
            ACTION_CREATE_CONVERSATION -> {
                if (!result.ok) {
                    completePending(
                        { pendingCreate?.also { pendingCreate = null } },
                        Outcome.Failure(
                            AppError.Validation(result.message ?: result.code ?: "create failed"),
                        ),
                    )
                }
            }
            // Round 36 phase 2 — a refused `create_note` fails the
            // pending note create (a successful one answers with
            // `note_created`, never an `action_result`).
            ACTION_CREATE_NOTE -> {
                if (!result.ok) {
                    completePending(
                        { pendingNoteCreate?.also { pendingNoteCreate = null } },
                        Outcome.Failure(
                            AppError.Validation(result.message ?: result.code ?: "create failed"),
                        ),
                    )
                }
            }
            else -> onActionResultForKey(result)
        }
    }

    /**
     * Gap 8 — completes a pending single-flight awaited send with
     * its answer: [take] atomically takes and clears the pending
     * deferred under [mutex] (null = already timed out or ended —
     * a no-op). One helper for all of them (create, dial, hangup,
     * note create — each frame type has at most one pending) so
     * the class stays under Detekt's function cap; a refusal is
     * just an [Outcome.Failure] here. The write-backs
     * (`set_e2e_verified` / `set_display_setting` / `set_profile`
     * / `retry_e2e_probe`) have their own copy in
     * [ClientWritebackSender].
     */
    private suspend fun <T> completePending(
        take: () -> CompletableDeferred<Outcome<T>>?,
        outcome: Outcome<T>,
    ) {
        val deferred = mutex.withLock { take() } ?: return
        deferred.complete(outcome)
    }

    /**
     * The `action_result` for a write-back keyed by [ActionKey]:
     * an awaited delete completes here (success or refusal — the
     * caller deletes its local row only on success), otherwise the
     * pending revert runs on `ok:false`.
     */
    private suspend fun onActionResultForKey(result: SyncProtocol.ActionResult) {
        val key = ActionKey(result.action, result.conversationId, result.messageId)
        val deleteDeferred = mutex.withLock {
            pendingDeletes.remove(key) ?: run {
                // E2E edit/delete — the request frames carry only
                // the message id, so a hub refusal that could not
                // resolve the conversation echoes none; match the
                // awaited mutation by action + message id rather
                // than leaving the composer hanging to timeout.
                val fallbackKey = pendingDeletes.keys.firstOrNull {
                    it.action == result.action && it.hubMessageId == result.messageId
                }
                fallbackKey?.let { pendingDeletes.remove(it) }
            }
        }
        if (deleteDeferred != null) {
            deleteDeferred.complete(
                if (result.ok) {
                    Outcome.Success(Unit)
                } else {
                    Outcome.Failure(
                        AppError.Validation(result.message ?: result.code ?: "delete failed"),
                    )
                },
            )
            return
        }
        val revert = mutex.withLock { pendingActions.remove(key) } ?: return
        if (result.ok) return
        // A reaction whose SMS didn't go out stays set on the phone
        // (the phone's own behavior) — nothing to revert.
        if (result.action == ACTION_SET_REACTION && result.code == SyncProtocol.MessageFailed.SEND_FAILED) return
        Timber.w("ClientActionSender: %s refused (%s) — reverting", result.action, result.code)
        runRevert(revert)
    }

    /**
     * The `conversation_created` answer: completes the pending create
     * with the LOCAL conversation id. The engine upserted the
     * conversation before calling here, so the row exists.
     */
    suspend fun onConversationCreated(value: SyncProtocol.ConversationCreated) {
        val deferred = mutex.withLock { pendingCreate } ?: return
        val hubId = parseHubId(value.conversation.id)
        val localId = hubId?.let { conversationDao.findByHubConversationId(it)?.id }
        val outcome = if (localId != null) {
            Outcome.Success(localId)
        } else {
            Outcome.Failure(AppError.NotFound("conversation"))
        }
        mutex.withLock { if (pendingCreate === deferred) pendingCreate = null }
        deferred.complete(outcome)
    }

    /**
     * Round 36 phase 2 — the `note_created` answer: completes the
     * pending note create with the LOCAL note id. The engine
     * upserted the note before calling here, so the row exists.
     */
    suspend fun onNoteCreated(value: SyncProtocol.NoteCreated) {
        val deferred = mutex.withLock { pendingNoteCreate } ?: return
        val hubId = parseHubId(value.note.id)
        val localId = hubId?.let { noteDao.findByHubId(it)?.id }
        val outcome = if (localId != null) {
            Outcome.Success(localId)
        } else {
            Outcome.Failure(AppError.NotFound("note"))
        }
        mutex.withLock { if (pendingNoteCreate === deferred) pendingNoteCreate = null }
        deferred.complete(outcome)
    }

    /**
     * Round 36 phase 2 — the `note_message_updated` broadcast for
     * an edit this device sent: the edit landed on the hub, so the
     * pending revert is dropped (not run). The `action_result`
     * `ok:true` does the same — whichever arrives first wins, and
     * the second is a no-op. A broadcast for an edit another
     * device sent has no pending revert and is a no-op too.
     */
    suspend fun onNoteMessageUpdated(value: SyncProtocol.NoteMessageUpdated) {
        val key = ActionKey(
            ACTION_EDIT_NOTE_MESSAGE,
            value.message.noteId,
            value.message.id,
        )
        mutex.withLock { pendingActions.remove(key) }
    }

    /** The session ended (disconnect, revocation): a create or dial in flight can never answer. */
    suspend fun onSessionEnded() {
        completePending(
            { pendingCreate?.also { pendingCreate = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        completePending(
            { pendingDial?.also { pendingDial = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        completePending(
            { pendingEndCall?.also { pendingEndCall = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        completePending(
            { pendingNoteCreate?.also { pendingNoteCreate = null } },
            Outcome.Failure(AppError.ClientOffline),
        )
        // Round 74 — the four write-backs fail the same way, in
        // their own sender.
        writebackSender.onSessionEnded()
        val deletes = mutex.withLock {
            pendingDeletes.values.toList().also { pendingDeletes.clear() }
        }
        deletes.forEach { it.complete(Outcome.Failure(AppError.ClientOffline)) }
    }

    private suspend fun runRevert(revert: (suspend () -> Unit)?) {
        if (revert == null) return
        runCatching { revert() }.onFailure { Timber.w(it, "ClientActionSender: revert failed") }
    }

    private suspend fun hubConversationId(localConversationId: Long): Long? =
        conversationDao.findById(localConversationId)?.hubConversationId

    private suspend fun encodeAction(action: ClientAction): EncodedAction? = when (action) {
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
        is ClientAction.SetBlocked -> flagAction(
            action.localConversationId,
            action.value,
            ACTION_SET_BLOCKED,
        ) { id, v ->
            ClientFrames.encodeSetBlocked(SyncProtocol.SetBlocked(id, v))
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
        /** A create that hears nothing back in 20 s fails (same as the desktop). */
        const val CREATE_TIMEOUT_MS: Long = 20_000L

        /** A dial that hears no `dial_result` in 10 s fails (the phone answers at once). */
        const val DIAL_TIMEOUT_MS: Long = 10_000L

        /** A hangup that hears no `end_call_result` in 10 s fails (the phone answers at once). */
        const val END_CALL_TIMEOUT_MS: Long = 10_000L

        /** Gap 8 — an E2E write that hears no `action_result` in 20 s fails (the phone answers at once). */
        const val E2E_ACTION_TIMEOUT_MS: Long = 20_000L

        /** Display-settings sync — a display write that hears no `action_result` in 20 s fails. */
        const val DISPLAY_SETTING_TIMEOUT_MS: Long = 20_000L

        private const val ACTION_MARK_READ = "mark_read"
        private const val ACTION_MARK_UNREAD = "mark_unread"
        private const val ACTION_MARK_ALL_READ = "mark_all_read"
        private const val ACTION_SET_PIN = "set_pin"
        private const val ACTION_SET_ARCHIVED = "set_archived"
        private const val ACTION_SET_MUTED = "set_muted"
        private const val ACTION_SET_BLOCKED = "set_blocked"
        private const val ACTION_SET_CHAT_COLOR = "set_chat_color"
        private const val ACTION_SET_CHAT_BACKGROUND = "set_chat_background"
        private const val ACTION_SET_REACTION = "set_reaction"
        private const val ACTION_SET_PINNED_MESSAGE = "set_pinned_message"
        private const val ACTION_CREATE_CONVERSATION = "create_conversation"
        private const val ACTION_CREATE_NOTE = "create_note"
        private const val ACTION_CHUNKED_TRANSFER_CANCEL =
            "chunked_transfer_cancel"
        private const val ACTION_DELETE_NOTE = "delete_note"
        private const val ACTION_DELETE_NOTE_MESSAGE = "delete_note_message"
        private const val ACTION_SET_NOTE_PIN = "set_note_pin"
        private const val ACTION_SET_NOTE_PINNED_MESSAGE = "set_note_pinned_message"
        private const val ACTION_SET_NOTE_ARCHIVED = "set_note_archived"
        private const val ACTION_SET_NOTE_VAULT = "set_note_vault"
        private const val ACTION_SET_NOTE_CATEGORY = "set_note_category"
        private const val ACTION_SET_NOTE_COLOR = "set_note_color"
        private const val ACTION_RENAME_NOTE = "rename_note"
        private const val ACTION_EDIT_NOTE_MESSAGE = "edit_note_message"
        private const val ACTION_EDIT_MESSAGE = "edit_message"
        private const val ACTION_DELETE_MESSAGE = "delete_message"
        private const val ACTION_DELETE_MESSAGES = "delete_messages"
    }
}

/**
 * Round 71 item 3 — the Hilt entry point for [ClientActionSender], for
 * the thread's read-receipt path: `ThreadViewModel` is at its constructor
 * cap, so it reaches the sender this way (same pattern as
 * [ClientSendManagerEntryPoint]).
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ClientActionSenderEntryPoint {
    fun clientActionSender(): ClientActionSender
}
