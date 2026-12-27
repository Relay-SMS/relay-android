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

private typealias ActionKey = ClientActionEncoder.ActionKey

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
 * the delegates below keep callers unchanged. The action encoding lives in
 * [ClientActionEncoder] and the call/read-receipt/rename write-backs in
 * [ClientCallSender] for the same reason.
 *
 * Disappearing messages — `set_disappearing_timer` is awaited
 * like a delete ([setDisappearingTimer]): nothing is applied
 * locally first, the hub runs the phone UI's own path, and a
 * refusal fails with the hub's code so the thread shows the
 * phone's own dialogs.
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
    private val encoder: ClientActionEncoder,
    private val callSender: ClientCallSender,
) : ClientActionGateway {

    private val mutex = Mutex()
    private val pendingActions = mutableMapOf<ActionKey, (suspend () -> Unit)?>()
    private val createMutex = Mutex()
    private var pendingCreate: CompletableDeferred<Outcome<Long>>? = null
    private val noteCreateMutex = Mutex()
    private var pendingNoteCreate: CompletableDeferred<Outcome<Long>>? = null

    /** Awaited note deletes, keyed like the reverts — several may be in flight at once. */
    private val pendingDeletes = mutableMapOf<ActionKey, CompletableDeferred<Outcome<Unit>>>()

    override suspend fun isClientMode(): Boolean =
        (settings.hydratedOrNull() ?: AppSettings()).mode == DeviceMode.CLIENT

    override suspend fun sendAction(action: ClientAction, revert: (suspend () -> Unit)?): Boolean {
        val encoded = encoder.encode(action)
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
        return awaitDelete(ActionKey(ClientActionEncoder.ACTION_DELETE_NOTE, hubId.toString(), null)) {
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
            ActionKey(ClientActionEncoder.ACTION_DELETE_NOTE_MESSAGE, hubNoteId.toString(), hubMessageId.toString()),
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
            ActionKey(ClientActionEncoder.ACTION_EDIT_MESSAGE, hubConversationId?.toString(), hubMessageId.toString()),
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
            ActionKey(
                ClientActionEncoder.ACTION_DELETE_MESSAGE,
                hubConversationId?.toString(),
                hubMessageId.toString(),
            ),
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
                ClientActionEncoder.ACTION_DELETE_MESSAGES,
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
     * Disappearing messages — sends `set_disappearing_timer`
     * ([timerMs] `0` = off) and awaits the hub's
     * `action_result`, the [deleteMessage] shape: nothing is
     * applied locally first (the hub runs the phone UI's own
     * path, dispatching to the peer / every group member
     * before its timer moves), and on success the hub's
     * `conversation_updated` carries the new timer back. A
     * refusal fails with the hub's code in
     * [AppError.Validation] (`peer_not_capable` /
     * `send_failed` / …), so the thread shows the same
     * dialogs the phone shows. One pick at a time; offline →
     * [AppError.ClientOffline].
     */
    override suspend fun setDisappearingTimer(
        localConversationId: Long,
        timerMs: Long,
    ): Outcome<Unit> = writebackSender.setDisappearingTimer(localConversationId, timerMs)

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
            ActionKey(ClientActionEncoder.ACTION_CHUNKED_TRANSFER_CANCEL, hubId.toString(), transferId),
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

    suspend fun dial(number: String): Outcome<Unit> = callSender.dial(number)

    suspend fun onDialResult(result: SyncProtocol.DialResult) = callSender.onDialResult(result)

    suspend fun endCall(): Outcome<Unit> = callSender.endCall()

    suspend fun onEndCallResult(result: SyncProtocol.EndCallResult) =
        callSender.onEndCallResult(result)

    suspend fun sendReadReceipt(localConversationId: Long, readUpToMs: Long): Boolean =
        callSender.sendReadReceipt(localConversationId, readUpToMs)

    suspend fun sendGroupReadReceipt(localConversationId: Long, readUpToMs: Long): Boolean =
        callSender.sendGroupReadReceipt(localConversationId, readUpToMs)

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

    suspend fun renameConversation(localConversationId: Long, raw: String?): Boolean =
        callSender.renameConversation(localConversationId, raw)

    /** The `action_result` for a write-back (or a refused create): revert on `ok:false`. */
    suspend fun onActionResult(result: SyncProtocol.ActionResult) {
        // Round 74 — the four write-backs live in
        // [ClientWritebackSender] now; it answers first, and
        // anything it does not own falls through here.
        if (writebackSender.onActionResult(result)) return
        when (result.action) {
            ClientActionEncoder.ACTION_CREATE_CONVERSATION -> {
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
            ClientActionEncoder.ACTION_CREATE_NOTE -> {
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
        if (result.action == ClientActionEncoder.ACTION_SET_REACTION &&
            result.code == SyncProtocol.MessageFailed.SEND_FAILED
        ) {
            return
        }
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
            ClientActionEncoder.ACTION_EDIT_NOTE_MESSAGE,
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
        callSender.onSessionEnded()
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
        encoder.hubConversationId(localConversationId)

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

        /**
         * Disappearing messages — a timer pick that hears no
         * `action_result` in 60 s fails: an encrypted group
         * pick dispatches one SMS per member on the hub
         * before it can answer, so it gets longer than the
         * other awaited writes. A late apply still lands on
         * this device through `conversation_updated`.
         */
        const val DISAPPEARING_TIMEOUT_MS: Long = 60_000L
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
