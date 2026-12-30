/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import java.security.SecureRandom
import java.util.Base64

/**
 * One client's auth + heartbeat state machine (SYNC_PROTOCOL.md),
 * kept free of any transport: the Ktor session feeds it text frames
 * and carries its outbound messages. That split is what makes the auth
 * flow unit-testable without a socket.
 *
 * States: awaiting `hello` → awaiting `auth` (challenge issued) →
 * authenticated. A message out of order, or a malformed frame, is a
 * protocol violation: `auth_failed` + close before auth, an `error` +
 * close after it. The challenge is issued to any client — the device
 * check happens at `auth`, against the stored public key.
 *
 * After auth, the sync frames (`sync_request`, `messages_request`)
 * and the Slice 3 send + write-back frames (`send_message`,
 * `mark_read`, `mark_all_read`, `set_pin`, `set_archived`,
 * `set_muted`, `set_blocked`, `set_reaction`, `set_pinned_message`) are dispatched
 * to the per-session [SyncEngine]; the engine starts its live
 * collectors the moment auth succeeds. Slice 4 adds the
 * attachment-byte frames (`attachment_request`,
 * `attachment_upload_start`, `attachment_upload_chunk`), dispatched
 * the same way. Phase 2 adds the scheduled-send frame
 * (`schedule_message`) and the scheduled-cancel frame
 * (`cancel_scheduled`), dispatched the same way. Slice 5 adds the
 * contact frames (`contacts_request`, `avatar_request`), dispatched
 * the same way. Create conversation adds the `create_conversation`
 * frame, dispatched the same way. Round 3 adds the contact-photo
 * frame (`set_contact_photo`), dispatched the same way. Live calls
 * add the dial frame (`dial_request`) and the end-call frame
 * (`end_call_request`), dispatched the same way.
 * Category mutes add the `set_category_muted` frame, dispatched
 * the same way, as does the conversation-categories write-back
 * (`set_conversation_categories`). Round 57 adds the maps-provider frame
 * (`set_maps_provider`); the two settings frames share one
 * dispatch arm (`SettingsCommand`, see [dispatchSettings]).
 * Round 62 adds the chat-color frame (`set_chat_color`) to the
 * same arm. Round 72 adds the chat-background frame
 * (`set_chat_background`) to the same arm.
 * Round 36 phase 2 adds the note frames
 * (`create_note`, `save_note_message`, `edit_note_message`,
 * `rename_note`, `delete_note`, `delete_note_message`,
 * `set_note_pin`, `set_note_pinned_message` (round 63),
 * `set_note_archived`, `note_messages_request`),
 * dispatched through the session engine's note engine. Round 42
 * adds the E2E frames (`set_e2e_verified`, `retry_e2e_probe`),
 * dispatched the same way. Round 69 adds the read-receipt frame
 * (`send_read_receipt`) to the E2E group, dispatched the same
 * way — but answered with nothing (a gated frame is dropped
 * silently; see [SyncEngine.onSendReadReceipt]). Round 70 adds
 * the typing frame (`send_typing`) to the E2E group, dispatched
 * the same way — answered with nothing too (see
 * [SyncEngine.onSendTyping]). Round 72 adds the presence frame
 * (`send_presence`) to the E2E group, dispatched the same way
 * — answered with nothing too (see [SyncEngine.onSendPresence]).
 * Round 73 adds the group read-receipt frame
 * (`send_group_read_receipt`) to the E2E group, dispatched the
 * same way — answered with nothing too (see
 * [SyncEngine.onSendGroupReadReceipt]) — and the
 * encryption-setting frame (`set_encryption_setting`), answered
 * with `action_result` (see [SyncEngine.onSetEncryptionSetting]).
 * The display-settings sync adds the display-setting frame
 * (`set_display_setting`) to the E2E group the same way,
 * answered with `action_result` (see
 * [SyncEngine.onSetDisplaySetting]). Disappearing-messages
 * sync adds the timer write-back frame
 * (`set_disappearing_timer`) to the E2E group the same way,
 * answered with `action_result` (see
 * [SyncEngine.onSetDisappearingTimer]). Sticker Round B adds the
 * pack-file request frame (`sticker_pack_file_request`),
 * dispatched through the session engine's sticker-pack engine
 * the same way. Tablet pack upload adds the pack write-back
 * frames (`sticker_pack_upload`, the reversed chunk/error
 * answers, `rename_sticker_pack`, `remove_sticker_pack`,
 * `reorder_sticker_packs`) to the same engine, behind the
 * same auth gate — only an authenticated linked device may
 * change the hub's pack set.
 *
 * @param send carries one outbound text frame to the client.
 * @param close closes the socket; [reason] is a short human-readable
 * cause (never a secret) for the close frame.
 * @param engine the session's sync engine, or null when the session
 * has none (tests): sync frames then answer `error` instead of
 * crashing.
 */
class SyncSessionHandler(
    private val lookup: LinkedDeviceLookup,
    private val hubId: String,
    /** This hub's display name (the device model) — the `hub_name` in `auth_ok`. */
    private val hubName: String,
    private val send: suspend (String) -> Unit,
    private val close: suspend (String) -> Unit,
    private val engine: SyncEngine? = null,
) {
    /** The linked device id once auth has succeeded, null before. */
    var deviceId: String? = null
        private set

    val isAuthenticated: Boolean
        get() = deviceId != null

    /**
     * Vault conversation sync — whether this session declared
     * `supports_vault_conversations` on its latest
     * `sync_request`. The server's broadcast filter withholds
     * Vault-conversation frames from a session that did not.
     */
    val supportsVaultConversations: Boolean
        get() = engine?.supportsVaultConversations ?: false

    /** Unix ms of the last frame received (any kind); the silence watchdog reads it. */
    @Volatile
    var lastReceivedAtMs: Long = System.currentTimeMillis()
        private set

    private var pendingChallenge: ByteArray? = null
    private var pendingHelloDeviceId: String? = null

    /** Feeds one incoming text frame into the state machine. Never throws. */
    suspend fun onText(text: String) {
        lastReceivedAtMs = System.currentTimeMillis()
        when (val parsed = SyncProtocol.parse(text)) {
            is SyncProtocol.Parsed.Hello -> onHello(parsed.value)
            is SyncProtocol.Parsed.Auth -> onAuth(parsed.value)
            is SyncProtocol.Parsed.Ping -> onPing(parsed.value)
            is SyncProtocol.Parsed.Pong -> Unit // the server never pings; a stray pong is harmless
            is SyncProtocol.Parsed.SyncRequest -> onSyncRequest(parsed.value)
            is SyncProtocol.Parsed.MessagesRequest -> onMessagesRequest(parsed.value)
            is SyncProtocol.Parsed.SendMessage -> onSendMessage(parsed.value)
            is SyncProtocol.Parsed.MarkRead -> onMarkRead(parsed.value)
            is SyncProtocol.Parsed.MarkUnread -> onMarkUnread(parsed.value)
            is SyncProtocol.Parsed.MarkAllRead -> onMarkAllRead()
            is SyncProtocol.Parsed.SetPin -> onSetPin(parsed.value)
            is SyncProtocol.Parsed.SetArchived -> onSetArchived(parsed.value)
            is SyncProtocol.Parsed.SetMuted -> onSetMuted(parsed.value)
            // Settings commands share one arm — the sub-interface
            // keeps this dispatch under the Detekt complexity cap (40).
            is SyncProtocol.Parsed.SettingsCommand -> dispatchSettings(parsed)
            is SyncProtocol.Parsed.SetBlocked -> onSetBlocked(parsed.value)
            is SyncProtocol.Parsed.SetReaction -> onSetReaction(parsed.value)
            is SyncProtocol.Parsed.SetPinnedMessage -> onSetPinnedMessage(parsed.value)
            is SyncProtocol.Parsed.AttachmentRequest -> onAttachmentRequest(parsed.value)
            is SyncProtocol.Parsed.AttachmentUploadStart -> onUploadStart(parsed.value)
            is SyncProtocol.Parsed.AttachmentUploadChunk -> onUploadChunk(parsed.value)
            is SyncProtocol.Parsed.ScheduleMessage -> onScheduleMessage(parsed.value)
            is SyncProtocol.Parsed.CancelScheduled -> onCancelScheduled(parsed.value)
            is SyncProtocol.Parsed.CancelScheduledById -> onCancelScheduledById(parsed.value)
            is SyncProtocol.Parsed.ContactsRequest -> onContactsRequest()
            is SyncProtocol.Parsed.AvatarRequest -> onAvatarRequest(parsed.value)
            is SyncProtocol.Parsed.StickerPackFileRequest -> onStickerPackFileRequest(parsed.value)
            is SyncProtocol.Parsed.CreateConversation -> onCreateConversation(parsed.value)
            is SyncProtocol.Parsed.SetContactPhoto -> onSetContactPhoto(parsed.value)
            // Live-calls commands share one arm — the sub-interface
            // keeps this dispatch under the Detekt complexity cap (40).
            is SyncProtocol.Parsed.CallCommand -> dispatchCalls(parsed)
            // Notes commands share one arm — the sub-interface
            // keeps this dispatch under the Detekt complexity cap (40).
            is SyncProtocol.Parsed.NotesCommand -> dispatchNotes(parsed)
            // E2E commands (round 42) share one arm — the sub-interface
            // keeps this dispatch under the Detekt complexity cap (40).
            is SyncProtocol.Parsed.E2eCommand -> dispatchE2e(parsed)
            // Message-mutation commands (E2E edit/delete) share
            // one arm — the sub-interface keeps this dispatch
            // under the Detekt complexity cap (40).
            is SyncProtocol.Parsed.MessageCommand -> dispatchMessage(parsed)
            // Tablet pack-upload commands share one arm — the
            // sub-interface keeps this dispatch under the
            // Detekt complexity cap (40).
            is SyncProtocol.Parsed.StickerPackCommand -> dispatchStickerPack(parsed)
            is SyncProtocol.Parsed.Unknown -> onUnknown(parsed.type)
            SyncProtocol.Parsed.Malformed -> onProtocolViolation()
        }
    }

    /** E2E command dispatch (round 42): one arm in [onText], split out here. */
    private suspend fun dispatchE2e(parsed: SyncProtocol.Parsed.E2eCommand) {
        when (parsed) {
            is SyncProtocol.Parsed.SetE2eVerified -> onSetE2eVerified(parsed.value)
            is SyncProtocol.Parsed.RetryE2eProbe -> onRetryE2eProbe(parsed.value)
            is SyncProtocol.Parsed.DirectRetry -> onDirectRetry(parsed.value)
            is SyncProtocol.Parsed.SendReadReceipt -> onSendReadReceipt(parsed.value)
            is SyncProtocol.Parsed.SendGroupReadReceipt -> onSendGroupReadReceipt(parsed.value)
            is SyncProtocol.Parsed.SendTyping -> onSendTyping(parsed.value)
            is SyncProtocol.Parsed.SendPresence -> onSendPresence(parsed.value)
            is SyncProtocol.Parsed.RenameConversation -> onRenameConversation(parsed.value)
            is SyncProtocol.Parsed.SetDisappearingTimer -> onSetDisappearingTimer(parsed.value)
            is SyncProtocol.Parsed.SetEncryptionSetting -> onSetEncryptionSetting(parsed.value)
            is SyncProtocol.Parsed.SetDisplaySetting -> onSetDisplaySetting(parsed.value)
            is SyncProtocol.Parsed.SetProfile -> onSetProfile(parsed.value)
            is SyncProtocol.Parsed.RequestMessagingDiagnostics ->
                onRequestMessagingDiagnostics()
            is SyncProtocol.Parsed.SetDiagnosticsResetDay ->
                onSetDiagnosticsResetDay(parsed.value)
            is SyncProtocol.Parsed.ResetMessagingDiagnostics ->
                onResetMessagingDiagnostics()
        }
    }

    /** Tablet pack-upload dispatch: one arm in [onText], split out here. */
    private suspend fun dispatchStickerPack(parsed: SyncProtocol.Parsed.StickerPackCommand) {
        if (!isAuthenticated) {
            onProtocolViolation()
            return
        }
        val syncEngine = engine
        if (syncEngine == null) {
            send(SyncProtocol.encodeError("sync unavailable"))
            return
        }
        val packEngine = syncEngine.stickerPackEngine
        if (packEngine == null) {
            // No pack source (tests): an upload answers a
            // refusal result, the write-backs answer
            // `action_result` refusals — never silence, so the
            // device keeps its pending change for a hub that
            // can apply it.
            when (parsed) {
                is SyncProtocol.Parsed.StickerPackUpload -> send(
                    SyncProtocol.encodeStickerPackUploadResult(
                        SyncProtocol.StickerPackUploadResult(
                            packId = parsed.value.pack.id,
                            ok = false,
                            code = SyncProtocol.StickerPackUploadResult.INTERNAL,
                            message = "This pack couldn't be added to the phone.",
                        ),
                    ),
                )
                is SyncProtocol.Parsed.RenameStickerPack -> send(
                    SyncProtocol.encodeActionResult(
                        SyncProtocol.ActionResult(
                            action = "rename_sticker_pack",
                            ok = false,
                            code = "internal",
                            packId = parsed.value.packId,
                        ),
                    ),
                )
                is SyncProtocol.Parsed.RemoveStickerPack -> send(
                    SyncProtocol.encodeActionResult(
                        SyncProtocol.ActionResult(
                            action = "remove_sticker_pack",
                            ok = false,
                            code = "internal",
                            packId = parsed.value.packId,
                        ),
                    ),
                )
                is SyncProtocol.Parsed.ReorderStickerPacks -> send(
                    SyncProtocol.encodeActionResult(
                        SyncProtocol.ActionResult(
                            action = "reorder_sticker_packs",
                            ok = false,
                            code = "internal",
                        ),
                    ),
                )
                is SyncProtocol.Parsed.SetActiveStickerPacks -> send(
                    SyncProtocol.encodeActionResult(
                        SyncProtocol.ActionResult(
                            action = "set_active_sticker_packs",
                            ok = false,
                            code = "internal",
                        ),
                    ),
                )
                is SyncProtocol.Parsed.SetStickerRecents -> send(
                    SyncProtocol.encodeActionResult(
                        SyncProtocol.ActionResult(
                            action = "set_sticker_recents",
                            ok = false,
                            code = "internal",
                        ),
                    ),
                )
                // Chunk / error answers for a pull that never
                // started: nothing to abort.
                is SyncProtocol.Parsed.StickerPackFileChunk,
                is SyncProtocol.Parsed.StickerPackFileError,
                -> Unit
            }
            return
        }
        when (parsed) {
            is SyncProtocol.Parsed.StickerPackUpload ->
                packEngine.onStickerPackUpload(parsed.value)
            is SyncProtocol.Parsed.StickerPackFileChunk ->
                packEngine.onStickerPackUploadChunk(parsed.value)
            is SyncProtocol.Parsed.StickerPackFileError ->
                packEngine.onStickerPackUploadError(parsed.value)
            is SyncProtocol.Parsed.RenameStickerPack ->
                packEngine.onRenameStickerPack(parsed.value)
            is SyncProtocol.Parsed.RemoveStickerPack ->
                packEngine.onRemoveStickerPack(parsed.value)
            is SyncProtocol.Parsed.ReorderStickerPacks ->
                packEngine.onReorderStickerPacks(parsed.value)
            is SyncProtocol.Parsed.SetActiveStickerPacks ->
                packEngine.onSetActiveStickerPacks(parsed.value)
            is SyncProtocol.Parsed.SetStickerRecents ->
                packEngine.onSetStickerRecents(parsed.value)
        }
    }

    /** Message-mutation dispatch (E2E edit/delete): one arm in [onText], split out here. */
    private suspend fun dispatchMessage(parsed: SyncProtocol.Parsed.MessageCommand) {
        withEngine { it.onMessageCommand(parsed) }
    }

    /** Notes command dispatch (round 63): one arm in [onText], split out here. */
    private suspend fun dispatchNotes(parsed: SyncProtocol.Parsed.NotesCommand) {
        when (parsed) {
            is SyncProtocol.Parsed.CreateNote -> onCreateNote(parsed.value)
            is SyncProtocol.Parsed.SaveNoteMessage -> onSaveNoteMessage(parsed.value)
            is SyncProtocol.Parsed.EditNoteMessage -> onEditNoteMessage(parsed.value)
            is SyncProtocol.Parsed.RenameNote -> onRenameNote(parsed.value)
            is SyncProtocol.Parsed.DeleteNote -> onDeleteNote(parsed.value)
            is SyncProtocol.Parsed.DeleteNoteMessage -> onDeleteNoteMessage(parsed.value)
            is SyncProtocol.Parsed.SetNotePin -> onSetNotePin(parsed.value)
            is SyncProtocol.Parsed.SetNotePinnedMessage -> onSetNotePinnedMessage(parsed.value)
            is SyncProtocol.Parsed.SetNoteArchived -> onSetNoteArchived(parsed.value)
            is SyncProtocol.Parsed.SetNoteVault -> onSetNoteVault(parsed.value)
            is SyncProtocol.Parsed.SetNoteCategory -> onSetNoteCategory(parsed.value)
            is SyncProtocol.Parsed.SetNoteColor -> onSetNoteColor(parsed.value)
            is SyncProtocol.Parsed.NoteMessagesRequest -> onNoteMessagesRequest(parsed.value)
        }
    }

    /** Settings command dispatch (round 57): one arm in [onText], split out here. */
    private suspend fun dispatchSettings(parsed: SyncProtocol.Parsed.SettingsCommand) {
        when (parsed) {
            is SyncProtocol.Parsed.SetCategoryMuted -> onSetCategoryMuted(parsed.value)
            is SyncProtocol.Parsed.SetConversationCategories ->
                onSetConversationCategories(parsed.value)
            is SyncProtocol.Parsed.SetCustomFilterRules ->
                withEngine { it.onSetCustomFilterRules(parsed.value) }
            is SyncProtocol.Parsed.SetCustomFilters ->
                withEngine { it.onSetCustomFilters(parsed.value) }
            is SyncProtocol.Parsed.SetCustomCategories ->
                withEngine { it.onSetCustomCategories(parsed.value) }
            is SyncProtocol.Parsed.SetMapsProvider -> onSetMapsProvider(parsed.value)
            is SyncProtocol.Parsed.SetChatColor -> onSetChatColor(parsed.value)
            is SyncProtocol.Parsed.SetChatBackground -> onSetChatBackground(parsed.value)
            is SyncProtocol.Parsed.LeaveGroup -> withEngine { it.onLeaveGroup(parsed.value) }
            is SyncProtocol.Parsed.LeavePlainGroup ->
                withEngine { it.onLeavePlainGroup(parsed.value) }
            is SyncProtocol.Parsed.SetVault ->
                withEngine { it.onSetVault(parsed.value) }
        }
    }

    /** Live-calls command dispatch (round 51): one arm in [onText], split out here. */
    private suspend fun dispatchCalls(parsed: SyncProtocol.Parsed.CallCommand) {
        when (parsed) {
            is SyncProtocol.Parsed.DialRequest -> onDialRequest(parsed.value)
            is SyncProtocol.Parsed.EndCallRequest -> onEndCallRequest()
        }
    }

    /** The server's 10 s auth watchdog calls this when the socket never authenticated. */
    suspend fun onAuthTimeout() {
        if (!isAuthenticated) {
            close("auth timeout")
        }
    }

    /** Revocation: the device is told first, then its socket is closed. */
    suspend fun revoke() {
        runCatching { send(SyncProtocol.REVOKED_JSON) }
        close("revoked")
    }

    /** Drops the socket without a protocol message (silence watchdog). */
    suspend fun drop(reason: String) {
        close(reason)
    }

    /** Sends one outbound frame (the server's broadcasts use this). */
    internal suspend fun sendText(text: String) {
        send(text)
    }

    private suspend fun onHello(hello: SyncProtocol.Hello) {
        if (isAuthenticated || pendingChallenge != null) {
            // A second hello is a protocol violation, not a re-auth.
            onProtocolViolation()
            return
        }
        if (hello.protocol != SyncProtocol.PROTOCOL_VERSION) {
            failAuth(SyncProtocol.AuthFailed.PROTOCOL)
            return
        }
        pendingHelloDeviceId = hello.deviceId
        val challenge = ByteArray(SyncProtocol.CHALLENGE_BYTES).also { secureRandom.nextBytes(it) }
        pendingChallenge = challenge
        send(SyncProtocol.encodeChallenge(SyncProtocol.Challenge(base64Url(challenge))))
    }

    private suspend fun onAuth(auth: SyncProtocol.Auth) {
        val challenge = pendingChallenge
        val helloDeviceId = pendingHelloDeviceId
        if (challenge == null || helloDeviceId == null || auth.deviceId != helloDeviceId) {
            // Auth before hello, or for a different device than the hello named.
            failAuth(SyncProtocol.AuthFailed.PROTOCOL)
            return
        }
        val device = lookup.findDevice(auth.deviceId)
        if (device == null) {
            failAuth(SyncProtocol.AuthFailed.UNKNOWN_DEVICE)
            return
        }
        val publicKey = decodeBase64Url(device.publicKeyBase64Url)
        val signature = decodeBase64Url(auth.signature)
        val verified = publicKey != null && signature != null &&
            Ed25519.verify(publicKey, challenge, signature)
        if (!verified) {
            failAuth(SyncProtocol.AuthFailed.BAD_SIGNATURE)
            return
        }
        pendingChallenge = null
        pendingHelloDeviceId = null
        deviceId = device.deviceId
        lookup.touchLastSeen(device.deviceId, System.currentTimeMillis())
        // Live push runs from auth onwards, concurrently with the
        // initial stream the client is about to request.
        engine?.start()
        send(
            SyncProtocol.encodeAuthOk(
                SyncProtocol.AuthOk(hubId = hubId, hubName = hubName),
            ),
        )
    }

    private suspend fun onPing(ping: SyncProtocol.Ping) {
        val id = deviceId
        if (id == null) {
            onProtocolViolation()
            return
        }
        lookup.touchLastSeen(id, System.currentTimeMillis())
        send(SyncProtocol.encodePong(ping))
    }

    /**
     * Sync frames need auth, like `ping`. The engine only starts the
     * stream job here — the stream itself runs in the engine's scope,
     * never on the frame loop.
     */
    private suspend fun onSyncRequest(request: SyncProtocol.SyncRequest) {
        withEngine { it.onSyncRequest(request) }
    }

    private suspend fun onMessagesRequest(request: SyncProtocol.MessagesRequest) {
        withEngine { it.onMessagesRequest(request) }
    }

    /**
     * Slice 3 — send + write-back frames need auth too: an
     * unauthenticated send frame is a protocol violation, like an
     * unauthenticated sync frame. The engine runs each in its own
     * job, never on the frame loop.
     */
    private suspend fun onSendMessage(request: SyncProtocol.SendMessage) {
        withEngine { it.onSendMessage(request) }
    }

    private suspend fun onMarkRead(request: SyncProtocol.MarkRead) {
        withEngine { it.onMarkRead(request) }
    }

    private suspend fun onMarkUnread(request: SyncProtocol.MarkUnread) {
        withEngine { it.onMarkUnread(request) }
    }

    private suspend fun onMarkAllRead() {
        withEngine { it.onMarkAllRead() }
    }

    private suspend fun onSetPin(request: SyncProtocol.SetPin) {
        withEngine { it.onSetPin(request) }
    }

    private suspend fun onSetArchived(request: SyncProtocol.SetArchived) {
        withEngine { it.onSetArchived(request) }
    }

    private suspend fun onSetMuted(request: SyncProtocol.SetMuted) {
        withEngine { it.onSetMuted(request) }
    }

    /**
     * Category mutes — the category-mute frame needs auth too: an
     * unauthenticated frame is a protocol violation, like an
     * unauthenticated send. The engine runs it in its own job,
     * never on the frame loop.
     */
    private suspend fun onSetCategoryMuted(request: SyncProtocol.SetCategoryMuted) {
        withEngine { it.onSetCategoryMuted(request) }
    }

    /**
     * Conversation categories — the write-back frame needs auth
     * too: an unauthenticated frame is a protocol violation, like
     * an unauthenticated send. The engine runs it in its own job,
     * never on the frame loop.
     */
    private suspend fun onSetConversationCategories(
        request: SyncProtocol.SetConversationCategories,
    ) {
        withEngine { it.onSetConversationCategories(request) }
    }

    /**
     * Round 57 — maps provider: the write frame needs auth too:
     * an unauthenticated frame is a protocol violation, like an
     * unauthenticated send. The engine runs it in its own job,
     * never on the frame loop.
     */
    private suspend fun onSetMapsProvider(request: SyncProtocol.SetMapsProvider) {
        withEngine { it.onSetMapsProvider(request) }
    }

    /**
     * Round 62 — chat color: the write frame needs auth too: an
     * unauthenticated frame is a protocol violation, like an
     * unauthenticated send. The engine runs it in its own job,
     * never on the frame loop.
     */
    private suspend fun onSetChatColor(request: SyncProtocol.SetChatColor) {
        withEngine { it.onSetChatColor(request) }
    }

    /**
     * Round 72 — chat background: the write frame needs auth
     * too: an unauthenticated frame is a protocol violation, like
     * an unauthenticated send. The engine runs it in its own job,
     * never on the frame loop — and answers with `action_result`,
     * then forwards the applied frame to every session (see
     * [SyncEngine.onSetChatBackground]).
     */
    private suspend fun onSetChatBackground(request: SyncProtocol.SetChatBackground) {
        withEngine { it.onSetChatBackground(request) }
    }

    private suspend fun onSetBlocked(request: SyncProtocol.SetBlocked) {
        withEngine { it.onSetBlocked(request) }
    }

    private suspend fun onSetReaction(request: SyncProtocol.SetReaction) {
        withEngine { it.onSetReaction(request) }
    }

    private suspend fun onSetPinnedMessage(request: SyncProtocol.SetPinnedMessage) {
        withEngine { it.onSetPinnedMessage(request) }
    }

    /**
     * Slice 4 — attachment-byte frames need auth too: an
     * unauthenticated download or upload frame is a protocol
     * violation, like an unauthenticated send. The engine runs each
     * in its own job, never on the frame loop.
     */
    private suspend fun onAttachmentRequest(request: SyncProtocol.AttachmentRequest) {
        withEngine { it.onAttachmentRequest(request) }
    }

    private suspend fun onUploadStart(request: SyncProtocol.AttachmentUploadStart) {
        withEngine { it.onUploadStart(request) }
    }

    private suspend fun onUploadChunk(request: SyncProtocol.AttachmentUploadChunk) {
        withEngine { it.onUploadChunk(request) }
    }

    /**
     * Phase 2 — the scheduled-send frame needs auth too: an
     * unauthenticated schedule frame is a protocol violation, like an
     * unauthenticated send. The engine runs it in its own job, never
     * on the frame loop.
     */
    private suspend fun onScheduleMessage(request: SyncProtocol.ScheduleMessage) {
        withEngine { it.onScheduleMessage(request) }
    }

    /**
     * Phase 2 — the scheduled-cancel frame needs auth too, like the
     * schedule frame. The engine runs it in its own job, never on
     * the frame loop.
     */
    private suspend fun onCancelScheduled(request: SyncProtocol.CancelScheduled) {
        withEngine { it.onCancelScheduled(request) }
    }

    /**
     * Round 71 — the cancel-by-row-id frame needs auth too, like
     * the cancel-by-key frame. The engine runs it in its own job,
     * never on the frame loop.
     */
    private suspend fun onCancelScheduledById(request: SyncProtocol.CancelScheduledById) {
        withEngine { it.onCancelScheduledById(request) }
    }

    /**
     * Slice 5 — the contact frames need auth too: an unauthenticated
     * contacts or avatar frame is a protocol violation, like an
     * unauthenticated send. The engine runs each in its own job,
     * never on the frame loop.
     */
    private suspend fun onContactsRequest() {
        withEngine { it.onContactsRequest() }
    }

    private suspend fun onAvatarRequest(request: SyncProtocol.AvatarRequest) {
        withEngine { it.onAvatarRequest(request) }
    }

    /**
     * Sticker Round B — the pack-file request frame needs auth
     * too: an unauthenticated request is a protocol violation,
     * like an unauthenticated download. The pack engine runs it
     * in its own job, never on the frame loop. A session
     * without a pack source (tests) answers
     * `sticker_pack_file_error` `unknown_sticker_file` — the
     * contract's answer for a file the hub cannot serve — not
     * silence.
     */
    private suspend fun onStickerPackFileRequest(request: SyncProtocol.StickerPackFileRequest) {
        if (!isAuthenticated) {
            onProtocolViolation()
            return
        }
        val syncEngine = engine
        if (syncEngine == null) {
            send(SyncProtocol.encodeError("sync unavailable"))
            return
        }
        val packEngine = syncEngine.stickerPackEngine
        if (packEngine == null) {
            send(
                SyncProtocol.encodeStickerPackFileError(
                    SyncProtocol.StickerPackFileError(
                        packId = request.packId,
                        file = request.file,
                        code = SyncProtocol.StickerPackFileError.UNKNOWN_STICKER_FILE,
                        message = "This sticker couldn't be found.",
                    ),
                ),
            )
            return
        }
        packEngine.onStickerPackFileRequest(request)
    }

    /**
     * Create conversation — the new-conversation frame needs auth
     * too: an unauthenticated create frame is a protocol violation,
     * like an unauthenticated send. The engine runs it in its own
     * job, never on the frame loop.
     */
    private suspend fun onCreateConversation(request: SyncProtocol.CreateConversation) {
        withEngine { it.onCreateConversation(request) }
    }

    /**
     * Round 3 — the contact-photo frame needs auth too: an
     * unauthenticated photo frame is a protocol violation, like an
     * unauthenticated send. The engine runs it in its own job, never
     * on the frame loop.
     */
    private suspend fun onSetContactPhoto(request: SyncProtocol.SetContactPhoto) {
        withEngine { it.onSetContactPhoto(request) }
    }

    /**
     * Live calls — the dial frame needs auth too: an
     * unauthenticated dial frame is a protocol violation, like an
     * unauthenticated send. The engine runs it in its own job,
     * never on the frame loop.
     */
    private suspend fun onDialRequest(request: SyncProtocol.DialRequest) {
        withEngine { it.onDialRequest(request) }
    }

    /**
     * Live calls — the end-call frame needs auth too: an
     * unauthenticated end frame is a protocol violation, like an
     * unauthenticated send. The engine runs it in its own job,
     * never on the frame loop. No payload (like `mark_all_read`),
     * so there is nothing to pass through.
     */
    private suspend fun onEndCallRequest() {
        withEngine { it.onEndCallRequest() }
    }

    /**
     * Round 36 phase 2 — the note frames need auth too: an
     * unauthenticated note frame is a protocol violation, like an
     * unauthenticated send. They dispatch through the session
     * engine's note engine (null in tests without a note source —
     * the frame is then ignored, never a crash).
     */
    private suspend fun onCreateNote(request: SyncProtocol.CreateNote) {
        withEngine { it.noteEngine?.onCreateNote(request) }
    }

    private suspend fun onSaveNoteMessage(request: SyncProtocol.SaveNoteMessage) {
        withEngine { it.noteEngine?.onSaveNoteMessage(request) }
    }

    private suspend fun onEditNoteMessage(request: SyncProtocol.EditNoteMessage) {
        withEngine { it.noteEngine?.onEditNoteMessage(request) }
    }

    private suspend fun onRenameNote(request: SyncProtocol.RenameNote) {
        withEngine { it.noteEngine?.onRenameNote(request) }
    }

    private suspend fun onDeleteNote(request: SyncProtocol.DeleteNote) {
        withEngine { it.noteEngine?.onDeleteNote(request) }
    }

    private suspend fun onDeleteNoteMessage(request: SyncProtocol.DeleteNoteMessage) {
        withEngine { it.noteEngine?.onDeleteNoteMessage(request) }
    }

    private suspend fun onSetNotePin(request: SyncProtocol.SetNotePin) {
        withEngine { it.noteEngine?.onSetNotePin(request) }
    }

    private suspend fun onSetNotePinnedMessage(request: SyncProtocol.SetNotePinnedMessage) {
        withEngine { it.noteEngine?.onSetNotePinnedMessage(request) }
    }

    private suspend fun onSetNoteArchived(request: SyncProtocol.SetNoteArchived) {
        withEngine { it.noteEngine?.onSetNoteArchived(request) }
    }

    private suspend fun onSetNoteVault(request: SyncProtocol.SetNoteVault) {
        withEngine { it.noteEngine?.onSetNoteVault(request) }
    }

    private suspend fun onSetNoteCategory(request: SyncProtocol.SetNoteCategory) {
        withEngine { it.noteEngine?.onSetNoteCategory(request) }
    }

    private suspend fun onSetNoteColor(request: SyncProtocol.SetNoteColor) {
        withEngine { it.noteEngine?.onSetNoteColor(request) }
    }

    private suspend fun onNoteMessagesRequest(request: SyncProtocol.NoteMessagesRequest) {
        withEngine { it.noteEngine?.onNoteMessagesRequest(request) }
    }

    /**
     * Round 42 — the E2E frames need auth too: an unauthenticated
     * verified-set or probe-retry frame is a protocol violation,
     * like an unauthenticated send. The engine runs each in its
     * own job, never on the frame loop.
     */
    private suspend fun onSetE2eVerified(request: SyncProtocol.SetE2eVerified) {
        withEngine { it.onSetE2eVerified(request) }
    }

    private suspend fun onRetryE2eProbe(request: SyncProtocol.RetryE2eProbe) {
        withEngine { it.onRetryE2eProbe(request) }
    }

    /**
     * Direct-state sync — the direct-retry frame needs auth
     * too: an unauthenticated retry is a protocol violation,
     * like an unauthenticated send. The engine runs it in its
     * own job, never on the frame loop, and answers
     * `action_result`.
     */
    private suspend fun onDirectRetry(request: SyncProtocol.DirectRetry) {
        withEngine { it.onDirectRetry(request) }
    }

    /**
     * Round 69 — the read-receipt frame needs auth too: an
     * unauthenticated receipt frame is a protocol violation, like
     * an unauthenticated send. The engine runs it in its own job,
     * never on the frame loop — and answers nothing, either way
     * (a gated frame is dropped silently; a sent receipt needs
     * no ack — see [SyncEngine.onSendReadReceipt]).
     */
    private suspend fun onSendReadReceipt(request: SyncProtocol.SendReadReceipt) {
        withEngine { it.onSendReadReceipt(request) }
    }

    /**
     * Round 73 — the group read-receipt frame needs auth too: an
     * unauthenticated group receipt frame is a protocol violation,
     * like an unauthenticated send. The engine runs it in its own
     * job, never on the frame loop — and answers nothing, either
     * way (a gated frame is dropped silently; a sent receipt needs
     * no ack — see [SyncEngine.onSendGroupReadReceipt]).
     */
    private suspend fun onSendGroupReadReceipt(request: SyncProtocol.SendGroupReadReceipt) {
        withEngine { it.onSendGroupReadReceipt(request) }
    }

    /**
     * Round 70 — the typing frame needs auth too: an
     * unauthenticated typing frame is a protocol violation, like
     * an unauthenticated send. The engine runs it in its own job,
     * never on the frame loop — and answers nothing, either way
     * (a gated frame is dropped silently; a sent typing packet
     * needs no ack — see [SyncEngine.onSendTyping]).
     */
    private suspend fun onSendTyping(request: SyncProtocol.SendTyping) {
        withEngine { it.onSendTyping(request) }
    }

    /**
     * Round 72 — the presence frame needs auth too: an
     * unauthenticated presence frame is a protocol violation, like
     * an unauthenticated send. The engine runs it in its own job,
     * never on the frame loop — and answers nothing, either way
     * (a gated frame is dropped silently; a sent presence packet
     * needs no ack — see [SyncEngine.onSendPresence]).
     */
    private suspend fun onSendPresence(request: SyncProtocol.SendPresence) {
        withEngine { it.onSendPresence(request) }
    }

    /**
     * Round 71 — the rename frame needs auth too: an
     * unauthenticated rename frame is a protocol violation, like
     * an unauthenticated send. The engine runs it in its own job,
     * never on the frame loop — and answers nothing, either way
     * (a gated frame is dropped silently; an applied rename
     * needs no ack — see [SyncEngine.onRenameConversation]).
     */
    private suspend fun onRenameConversation(request: SyncProtocol.RenameConversation) {
        withEngine { it.onRenameConversation(request) }
    }

    /**
     * Disappearing messages — the timer write-back frame needs
     * auth too: an unauthenticated frame is a protocol
     * violation, like an unauthenticated send. The engine runs
     * it in its own job, never on the frame loop — and answers
     * with `action_result` (see
     * [SyncEngine.onSetDisappearingTimer]).
     */
    private suspend fun onSetDisappearingTimer(request: SyncProtocol.SetDisappearingTimer) {
        withEngine { it.onSetDisappearingTimer(request) }
    }

    /**
     * Round 73 — the encryption-setting frame needs auth too: an
     * unauthenticated setting frame is a protocol violation, like
     * an unauthenticated send. The engine runs it in its own job,
     * never on the frame loop — and answers with `action_result`
     * (see [SyncEngine.onSetEncryptionSetting]).
     */
    private suspend fun onSetEncryptionSetting(request: SyncProtocol.SetEncryptionSetting) {
        withEngine { it.onSetEncryptionSetting(request) }
    }

    /** Messaging diagnostics — fresh-counts request (see [SyncEngine.onRequestMessagingDiagnostics]). */
    private suspend fun onRequestMessagingDiagnostics() {
        withEngine { it.onRequestMessagingDiagnostics() }
    }

    /** Messaging diagnostics — reset-day write-back (see [SyncEngine.onSetDiagnosticsResetDay]). */
    private suspend fun onSetDiagnosticsResetDay(
        request: SyncProtocol.SetDiagnosticsResetDay,
    ) {
        withEngine { it.onSetDiagnosticsResetDay(request) }
    }

    /** Messaging diagnostics — reset-now write-back (see [SyncEngine.onResetMessagingDiagnostics]). */
    private suspend fun onResetMessagingDiagnostics() {
        withEngine { it.onResetMessagingDiagnostics() }
    }

    /**
     * Display-settings sync — the display-setting frame needs
     * auth too: an unauthenticated setting frame is a protocol
     * violation, like an unauthenticated send. The engine runs
     * it in its own job, never on the frame loop — and answers
     * with `action_result` (see [SyncEngine.onSetDisplaySetting]).
     */
    private suspend fun onSetDisplaySetting(request: SyncProtocol.SetDisplaySetting) {
        withEngine { it.onSetDisplaySetting(request) }
    }

    /**
     * Round 74 — profile sync: the `set_profile` frame needs
     * auth too: an unauthenticated profile frame is a protocol
     * violation, like an unauthenticated send. The engine runs
     * it in its own job, never on the frame loop — and answers
     * with `action_result` (see [SyncEngine.onSetProfile]).
     */
    private suspend fun onSetProfile(request: SyncProtocol.SetProfile) {
        withEngine { it.onSetProfile(request) }
    }

    /**
     * The shared auth + engine gate for every post-auth frame: unauthenticated
     * frames are protocol violations; a session without an engine (tests)
     * answers `error` instead of crashing.
     */
    private suspend fun withEngine(block: (SyncEngine) -> Unit) {
        if (!isAuthenticated) {
            onProtocolViolation()
            return
        }
        val syncEngine = engine
        if (syncEngine == null) {
            send(SyncProtocol.encodeError("sync unavailable"))
            return
        }
        block(syncEngine)
    }

    private suspend fun onUnknown(type: String?) {
        if (!isAuthenticated) {
            onProtocolViolation()
        } else {
            send(SyncProtocol.encodeError("unknown message type: ${type ?: "?"}"))
        }
    }

    private suspend fun onProtocolViolation() {
        if (!isAuthenticated) {
            failAuth(SyncProtocol.AuthFailed.PROTOCOL)
        } else {
            runCatching { send(SyncProtocol.encodeError("protocol violation")) }
            close("protocol violation")
        }
    }

    private suspend fun failAuth(reason: String) {
        runCatching { send(SyncProtocol.encodeAuthFailed(SyncProtocol.AuthFailed(reason))) }
        close("auth failed: $reason")
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun decodeBase64Url(value: String): ByteArray? =
        runCatching { Base64.getUrlDecoder().decode(QrPairing.padBase64(value)) }.getOrNull()

    companion object {
        /** One shared generator: constructing SecureRandom per hello would be wasteful. */
        private val secureRandom = SecureRandom()
    }
}
