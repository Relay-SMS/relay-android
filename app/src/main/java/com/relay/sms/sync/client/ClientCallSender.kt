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
import com.relay.sms.domain.model.GroupName
import com.relay.sms.sync.SyncProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The linked device's call + fire-and-forget write-backs:
 * `dial_request` / `end_call_request` (awaited, one at a time),
 * the read-receipt frames, and `rename_conversation` (the hub
 * answers nothing). Split out of [ClientActionSender] when that
 * class crossed Detekt's LargeClass threshold again; the sender
 * keeps thin delegates so callers do not change. The timeouts
 * stay on [ClientActionSender] (the tests read them there).
 */
@Singleton
class ClientCallSender @Inject constructor(
    private val channel: ClientSyncChannel,
    private val conversationDao: ConversationDao,
) {
    private val mutex = Mutex()
    private val dialMutex = Mutex()
    private var pendingDial: CompletableDeferred<Outcome<Unit>>? = null
    private val endCallMutex = Mutex()
    private var pendingEndCall: CompletableDeferred<Outcome<Unit>>? = null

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
            val outcome = withTimeoutOrNull(ClientActionSender.DIAL_TIMEOUT_MS) { deferred.await() }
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
            val outcome = withTimeoutOrNull(ClientActionSender.END_CALL_TIMEOUT_MS) { deferred.await() }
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

    /** The session ended: a dial or hangup in flight can never answer. */
    suspend fun onSessionEnded() {
        val dial = mutex.withLock { pendingDial?.also { pendingDial = null } }
        dial?.complete(Outcome.Failure(AppError.ClientOffline))
        val endCall = mutex.withLock { pendingEndCall?.also { pendingEndCall = null } }
        endCall?.complete(Outcome.Failure(AppError.ClientOffline))
    }

    private suspend fun hubConversationId(localConversationId: Long): Long? =
        conversationDao.findById(localConversationId)?.hubConversationId
}
