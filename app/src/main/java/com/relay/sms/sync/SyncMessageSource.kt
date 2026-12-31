/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.io.InputStream

/**
 * Slice 2 — the seam between the sync engine and the phone's message
 * store (SYNC_PROTOCOL.md, glue point 4). The sync package defines
 * this contract and never sees Room, the DAOs, or the domain models:
 * the implementation lives outside the sync package and maps domain
 * models to the wire DTOs below. A future port re-implements this
 * one interface and lifts the sync package as-is.
 *
 * All ids on the wire are decimal strings of the phone's Room ids
 * (the desktop's ids are strings everywhere, and this dodges any JS
 * number-precision concern).
 *
 * Slice 3 adds the send + write-back surface below. Reads and writes
 * hit the same store, the same DAOs, and the same glue file, so one
 * seam stays enough — a second interface would be more wiring for no
 * isolation gain.
 *
 * Slice 4 adds the attachment-byte surface below (download + upload
 * staging + the extended send), same argument.
 *
 * Phase 2 adds the scheduled-send surface below ([scheduleMessage]),
 * same argument: the phone's own scheduler does the work, the glue
 * only carries the desktop's key through it.
 *
 * Slice 5 adds the contact-sync surface below ([contacts],
 * [openAvatar], [contactsReadiness]), same argument: the phone's
 * own contacts provider does the work, the glue only maps the
 * provider's rows to the wire DTOs. Contacts failing must never
 * fail message sync — the contact readiness check is separate from
 * [readiness] (which stays SMS-only), and a contacts failure
 * surfaces as `contacts_error`, not `sync_error`.
 *
 * Create conversation adds [createConversation] below, same
 * argument: the phone's own composer path (`findOrCreate` + an
 * optional `setCustomName`) does the work, the glue only maps the
 * desktop's address strings to the phone's `PhoneAddress` values
 * and the created row to the wire DTO.
 *
 * Category mutes add the muted-category surface below
 * ([observeMutedCategories], [mutedCategories],
 * [setCategoryMuted]), same argument: the phone's own
 * AppSettings holds the set, the glue only maps the domain enum
 * to the lowercase wire strings — the sync package never sees the
 * enum itself.
 *
 * Round 57 adds the maps-provider surface below
 * ([observeMapsProvider], [mapsProvider], [setMapsProvider]),
 * same argument: the phone's own AppSettings holds the choice +
 * its write marker, the glue only maps the domain enum to the
 * wire strings ([SyncProtocol.MapsProviderWire]) — the sync
 * package never sees the enum itself. Unlike the mutes, this is
 * NOT phone-wins-always: each side carries a write marker and
 * the newer write wins (ties stay with the phone).
 *
 * The function count is the one-seam decision, not bloat: splitting
 * this interface would mean a second implementation, a second Hilt
 * binding, and a second seam to re-implement on a port, for no
 * isolation gain — the slices share one store, one glue file, and
 * one mutex.
 */
@Suppress("TooManyFunctions")
interface SyncMessageSource {
    /**
     * One-shot snapshot of every conversation (archived and
     * Vault included), most recent first. Vault rows carry
     * [SyncedConversation.inVault]; the ENGINE filters them out
     * for a session that did not declare
     * `supports_vault_conversations` — the source itself never
     * hides a Vault row from a declaring session, and the
     * phone's own Vault-session unlock state plays no part
     * (the linked device's PIN gate is the second factor).
     */
    suspend fun conversations(): List<SyncedConversation>

    /** Live conversation list (same content as [conversations], as a Flow). */
    fun observeConversations(): Flow<List<SyncedConversation>>

    /**
     * One page of one conversation, newest first: ids strictly below
     * [beforeId] (0 = newest), at most [limit] rows, `hidden = 0`.
     */
    suspend fun messagesBefore(conversationId: Long, beforeId: Long, limit: Int): List<SyncedMessage>

    /** Messages with id strictly above [afterId], oldest first — the live path. */
    suspend fun messagesAfter(conversationId: Long, afterId: Long): List<SyncedMessage>

    /** Total message count (all conversations, Vault included) — the progress total. */
    suspend fun totalMessageCount(): Long

    /** Per-conversation message counts — the `message_count` field. */
    suspend fun messageCountsByConversation(): Map<Long, Int>

    /**
     * Current max message id over non-Vault conversations —
     * the "now" cursor for `new_only` mode and for a session
     * that did not declare Vault support.
     */
    suspend fun maxMessageId(): Long

    /**
     * [maxMessageId] over the session's visible scope:
     * [includeVault] `true` (a declaring session) counts Vault
     * messages too, so its cursor never replays them as a
     * delta; `false` is [maxMessageId]. The default delegates
     * (test fakes); the real glue overrides it.
     */
    suspend fun maxMessageId(includeVault: Boolean): Long = maxMessageId()

    /**
     * Whether [conversationId] exists and is in the Vault.
     * The engine's per-session gate reads this before letting
     * a non-declaring session address a conversation. The
     * default answers `false` (test fakes override it when
     * they carry Vault rows); the real glue overrides it.
     */
    suspend fun isVaultConversation(conversationId: Long): Boolean = false

    /**
     * The conversation [messageId] belongs to, or null when
     * the message does not exist. The engine's gate for the
     * message-addressed frames (`edit_message`,
     * `delete_message`, `attachment_request`). The default
     * answers null (test fakes); the real glue overrides it.
     */
    suspend fun conversationIdForMessage(messageId: Long): Long? = null

    /** Live states (status / reaction / read / starred) for a bounded id set. */
    fun observeMessageStates(ids: List<Long>): Flow<List<MessageState>>

    /** Readiness: is there anything to sync, and if not, why? */
    suspend fun readiness(): Readiness

    /**
     * Whether this app is the phone's default SMS app. When it is
     * not, new messages only reach the mirror on app open or the
     * periodic import — so the desktop warns that live sync will lag
     * until the app is made the default.
     */
    suspend fun isDefaultSmsApp(): Boolean

    /**
     * The phone's tunnel IPv4 address, when a VPN tunnel is the
     * phone's active (default) network — the address a linked
     * device dials to reach the phone through the tunnel. Null
     * when no tunnel is up (or the tunnel is not the default
     * route): the desktop then dials the LAN address only. Never
     * an empty string. Rides on every `sync_started`, next to
     * [isDefaultSmsApp].
     */
    suspend fun tunnelIp(): String?

    // -- Slice 3: send + write-back -----------------------------------

    /**
     * Sends a text message in [conversationId]. [clientMessageId] is
     * the desktop's UUID key for this send attempt: a retry reuses
     * the same key, and the implementation MUST dedup on it — a row
     * already carrying the key is never sent twice (pending / sent /
     * delivered → return the stored result; failed → re-dispatch the
     * existing row). The key is stamped on the message row at insert
     * time, before the radio dispatch, so the dedup survives a phone
     * restart. The implementation resolves the recipients from the
     * conversation itself. A Vault conversation sends like any
     * other here — the engine refuses it first for a session
     * that did not declare Vault support.
     *
     * Slice 4 — [attachments] carries the media of the send (upload
     * references and/or stickers); null for a text send. The dedup
     * check runs BEFORE any upload validation: a seen key returns
     * the stored result without consulting the uploads, and only an
     * unseen key whose staged file is gone fails with
     * `upload_expired`.
     */
    suspend fun sendMessage(
        clientMessageId: String,
        conversationId: Long,
        body: String,
        replyToMessageId: Long?,
        attachments: List<SendAttachmentInput>? = null,
    ): SendResult

    // -- Slice 4: attachment bytes --------------------------------------

    /**
     * Opens one attachment's bytes for download. [Unknown] when the
     * attachment doesn't exist or doesn't belong to [messageId]
     * (both look the same to the caller — ids can't be probed;
     * a Vault message is refused by the engine first, for a
     * non-declaring session); [Unreadable] when
     * the row exists but the bytes don't (file gone, part URI won't
     * open). The [AttachmentData.stream] must be closed by the
     * caller; [AttachmentData.sizeBytes] is the stored size (the
     * stream's actual length is verified by the engine against the
     * final chunk's count).
     */
    suspend fun openAttachment(
        attachmentId: Long,
        messageId: Long,
    ): AttachmentOpenResult

    /**
     * Begins an upload session: validates the size, sweeps staging
     * dirs older than 24 h, and creates the staging file for this
     * [index] of the send keyed by [clientMessageId]. A re-begin
     * restarts the upload from scratch. The cap depends on [kind]:
     * `"note"` (round 36 phase 2) allows up to
     * [SyncProtocol.MAX_NOTE_ATTACHMENT_UPLOAD_BYTES]; anything
     * else keeps the 280 KB MMS cap — a file over it could never be
     * sent anyway.
     */
    suspend fun beginUpload(
        clientMessageId: String,
        index: Int,
        mimeType: String,
        fileName: String?,
        sizeBytes: Long,
        sha256: String,
        kind: String? = null,
    ): UploadResult

    /**
     * Appends one chunk to the upload begun by [beginUpload];
     * [offset] must equal the bytes already staged (a gap fails the
     * upload — it can only be restarted, never repaired). On
     * [final], the staged bytes are verified against the size and
     * SHA-256 promised at `beginUpload` before the part becomes the
     * sendable file.
     */
    suspend fun appendUploadChunk(
        clientMessageId: String,
        index: Int,
        offset: Long,
        bytes: ByteArray,
        final: Boolean,
    ): UploadResult

    /** Applies one write-back action; returns whether the phone applied it. */
    suspend fun markRead(conversationId: Long): ActionResult

    /**
     * Applies a `mark_unread` write-back — the mirror of
     * [markRead]: the phone's own mark-unread (latest incoming
     * message back to unread, counter recomputed). The changed
     * count propagates to every session on the usual
     * `conversation_updated` push. The default answers a
     * generic failure so test fakes keep compiling; the real
     * glue overrides it.
     */
    suspend fun markUnread(conversationId: Long): ActionResult =
        ActionResult(ok = false, code = "internal", message = "Mark unread is unavailable.")

    suspend fun markAllRead(): ActionResult
    suspend fun setPinned(conversationId: Long, pinned: Boolean): ActionResult
    suspend fun setArchived(conversationId: Long, archived: Boolean): ActionResult
    suspend fun setMuted(conversationId: Long, muted: Boolean): ActionResult
    suspend fun setBlocked(conversationId: Long, blocked: Boolean): ActionResult

    /**
     * Disappearing messages — applies a `set_disappearing_timer`
     * write-back ([timerMs] `0` = off) through the phone UI's
     * own path: an encrypted conversation dispatches the change
     * to the peer / every group member first (one SMS segment
     * each) and the hub timer moves only when every dispatch
     * was accepted; a not-encrypted conversation applies
     * local-only on the hub (the picking device showed the
     * not-encrypted warning before turning a timer on). A
     * refusal answers `ok: false` with a code
     * (`peer_not_capable` when the peer / a member has not
     * updated Relay yet, `send_failed`, `invalid_request` for
     * a timer outside the offered durations,
     * `unknown_conversation`) and a user-facing message the
     * sender toasts — nothing changed on the hub. The applied
     * timer rides back to every session on the
     * `conversation_updated` the row change emits. The default
     * answers a generic failure so test fakes keep compiling;
     * the real glue overrides it.
     */
    suspend fun setDisappearingTimer(conversationId: Long, timerMs: Long): ActionResult =
        ActionResult(
            ok = false,
            code = "internal",
            message = "Couldn't change disappearing messages. Nothing was changed. Try again.",
        )

    suspend fun leaveGroup(conversationId: Long): ActionResult =
        ActionResult(ok = false, code = "internal", message = "Couldn't leave the group.")

    suspend fun leavePlainGroup(conversationId: Long): ActionResult =
        ActionResult(ok = false, code = "internal", message = "Couldn't leave the group.")

    /**
     * Applies a `set_vault` write-back, both directions.
     * Move-in goes through the phone UI's own guarded path
     * (Pro, app-lock and panic-decoy checks; a group's members'
     * 1:1 conversations move with it). Move-out mirrors the
     * phone's Pro rule (always allowed) and the app-lock /
     * panic-decoy guards, but not the phone's Vault-session
     * unlock — the linked device's PIN gate is the second
     * factor (see [SyncProtocol.SetVault]). An unknown id
     * answers `unknown_conversation`; already in the
     * requested state answers `ok: true` (idempotent). The
     * engine refuses a Vault target first for a non-declaring
     * session, so move-out never reaches here from one. The
     * default answers a generic failure so test fakes keep
     * compiling; the real glue overrides it.
     */
    suspend fun setVault(conversationId: Long, inVault: Boolean): ActionResult =
        ActionResult(
            ok = false,
            code = "internal",
            message = "Couldn't move this conversation to the Vault.",
        )

    /**
     * Round 62 — applies a `set_chat_color` write-back: sets the
     * conversation's per-chat accent from the wire `"#RRGGBB"`
     * ([color] null clears it back to the default accent). A
     * malformed color answers `ok: false` code `invalid_request`;
     * an unknown conversation answers `unknown_conversation`
     * (a Vault conversation too, for a non-declaring session —
     * the engine gates it before this is called).
     * Round 71 item 14 — [gradient] is the preset id from the
     * frame's `gradient` field (`null` clears the gradient); an
     * unknown id is `invalid_request` too. Colour and gradient are
     * mutually exclusive: applying one clears the other on the row,
     * so the frame's two fields are applied together.
     */
    suspend fun setChatColor(conversationId: Long, color: String?, gradient: String? = null): ActionResult

    /**
     * Round 72 — applies a `set_chat_background` write-back: sets
     * the conversation's chat background from the frame. Exactly
     * one of [imageBytes] / [colorArgb] is set at a time (the
     * engine upholds this — see [ChatBackgroundUpdate]); both
     * null clears back to the default background. [imageBytes]
     * are the already-downscaled JPEG bytes, stored verbatim
     * through the background store; [brightness] is the local
     * 0.0–1.0 dimming (null = the per-theme default) and rides
     * only on an image. A non-JPEG or oversized image answers
     * `ok: false` code `invalid_request`; an unknown
     * conversation answers `unknown_conversation` (a Vault
     * one too, for a non-declaring session — engine-gated).
     * The image file is deleted when a colour or a clear
     * replaces it, so no orphaned file lingers.
     */
    suspend fun setChatBackground(
        conversationId: Long,
        imageBytes: ByteArray?,
        colorArgb: Int?,
        brightness: Float?,
    ): ActionResult

    /**
     * Round 72 — the hub's current chat backgrounds, as the
     * `set_chat_background` snapshot entries (one per
     * conversation with a non-default background, Vault
     * included, most recent first; the engine drops Vault
     * entries for a non-declaring session). It THROWS on a
     * read failure — the
     * engine skips the frames then, never sending a partial
     * snapshot. A conversation whose image row names a file
     * that can no longer be read is skipped, not advertised as
     * an image. An empty list is a real state (nothing set) and
     * still sends — as zero frames.
     */
    suspend fun chatBackgrounds(): List<ChatBackgroundEntry>

    // -- Phase 2: scheduled sends --------------------------------------

    /**
     * Schedules a text message in [conversationId] for [sendAt] (epoch
     * millis), through the phone's EXISTING scheduler — this is the
     * desktop asking the phone to schedule, not a second scheduler.
     * [clientMessageId] is the desktop's UUID key for this schedule
     * attempt: a retry reuses the same key, and the implementation
     * MUST dedup on it — a scheduled row already carrying the key is
     * never scheduled twice (return its id), and a key whose message
     * already fired is covered by the Slice 3 row dedup (same key on
     * the sent row). The key is stored on the scheduled row and
     * stamped on the message row at fire time, so the dedup survives
     * a phone restart and the desktop reconciles when `message_new`
     * arrives carrying it. The implementation resolves the recipients
     * from the conversation itself (a Vault conversation
     * schedules like any other; the engine gates it for a
     * non-declaring session).
     *
     * The phone's own scheduler refuses nothing about the default-SMS
     * role at schedule time — a scheduled send is accepted while
     * another app holds the role, and only fails at fire time — so
     * this function does not refuse it either.
     */
    suspend fun scheduleMessage(
        clientMessageId: String,
        conversationId: Long,
        body: String,
        sendAt: Long,
    ): ScheduleResult

    /**
     * Relay Pro — [scheduleMessage] with the wire [recurrence]
     * object (null = one-time). The default drops the rule
     * (test fakes); the real source validates it against the
     * desktop contract, gates it on Pro, and stores it. The
     * result echoes the stored rule so a repeat never silently
     * downgrades to one-time.
     */
    suspend fun scheduleMessage(
        clientMessageId: String,
        conversationId: Long,
        body: String,
        sendAt: Long,
        recurrence: SyncProtocol.RecurrenceWire?,
    ): ScheduleResult = scheduleMessage(clientMessageId, conversationId, body, sendAt)

    /**
     * Cancels the scheduled message keyed by [clientMessageId],
     * through the phone's EXISTING delete path (cancel the scheduled
     * work + delete the row) — the same path the phone's own
     * Scheduled Messages screen deletes with. IDEMPOTENT: an unknown
     * key (already cancelled, deleted, or never scheduled) and a key
     * whose message already fired both ack as cancelled — the
     * schedule is gone either way, and a fired message is already
     * reconciled on the desktop via `message_new`. Only a genuine
     * internal failure (the lookup or the delete itself throwing)
     * answers [CancelResult.Failed]. After a cancel the key is free:
     * the row is gone, so a later `scheduleMessage` with the same key
     * creates a fresh schedule — no tombstone blocks it.
     */
    suspend fun cancelScheduledMessage(clientMessageId: String): CancelResult

    /**
     * Round 71 — the phone's pending scheduled messages, as the
     * `scheduled_messages` snapshot entries (one per pending row,
     * earliest-send first), Vault-masked like the phone's own
     * Scheduled Messages screen. The engine reads the
     * [pendingScheduledMessages] overload with the session's
     * Vault declaration instead; this no-arg form stays the
     * masked read. It THROWS on a read failure —
     * the engine skips the frame then, never sending an empty
     * snapshot that would wrongly clear the desktop's list. An
     * empty list is a real state (nothing pending) and still
     * sends: the desktop clears its phone-originated entries.
     * Only phone-created rows appear here (a desktop-created row
     * carries a client key — the desktop already tracks it, so it
     * is excluded); sent, failed, cancelled and interrupted rows
     * never appear; neither do rows with no conversation (nothing
     * to display them under).
     */
    suspend fun pendingScheduledMessages(): List<SyncProtocol.ScheduledMessageEntry>

    /**
     * [pendingScheduledMessages] for one session's Vault
     * declaration: [includeVault] `true` lists a Vault
     * conversation's schedules too (the receiving device
     * masks them behind its own Vault gate, keyed off the
     * mirrored `in_vault` flag — the tablet's Scheduled
     * screen and the desktop's Vault list both do), `false`
     * is the masked read. The default delegates (test fakes);
     * the real glue overrides it.
     */
    suspend fun pendingScheduledMessages(
        includeVault: Boolean,
    ): List<SyncProtocol.ScheduledMessageEntry> = pendingScheduledMessages()

    /**
     * Round 71 — cancels the scheduled message with the phone's
     * row id ([messageId]), through the phone's EXISTING delete
     * path (cancel the scheduled work + delete the row) — the
     * same path [cancelScheduledMessage] uses. IDEMPOTENT: an
     * unknown id (already cancelled, deleted, or never scheduled)
     * and an id whose message already fired ack as
     * [CancelResult.Cancelled]. Only a genuine internal failure
     * (the lookup or the delete itself throwing) answers
     * [CancelResult.Failed].
     */
    suspend fun cancelScheduledMessageById(messageId: Long): CancelResult

    /**
     * [cancelScheduledMessageById] for one session's Vault
     * declaration: with [includeVault] `false` a Vault
     * conversation's schedule is ignored like an unknown id
     * (the ack reveals nothing about the row); with `true` it
     * cancels for real. The default delegates (test fakes);
     * the real glue overrides it.
     */
    suspend fun cancelScheduledMessageById(
        messageId: Long,
        includeVault: Boolean,
    ): CancelResult = cancelScheduledMessageById(messageId)

    // -- Create conversation from the desktop --------------------------

    /**
     * Creates a conversation for [addresses] (one number = a 1:1
     * conversation, several = a group) and names it [customName]
     * when one was typed — the phone's own composer path
     * (`findOrCreate`, then `setCustomName` when the name is
     * non-blank), so no message is needed to create the thread and
     * a blank name leaves the group unnamed (it shows member
     * names). IDEMPOTENT: `findOrCreate` returns the existing
     * conversation for the same member set, so a retry after a lost
     * ack never creates a duplicate — which is why the wire request
     * carries no client key. An empty list (or one whose entries
     * are all blank) fails with `invalid_request`, never with a
     * created thread.
     */
    suspend fun createConversation(
        addresses: List<String>,
        customName: String?,
    ): CreateConversationResult

    /**
     * Reacts to a message ([emoji] null = remove the reaction). The
     * local reaction is set first, then the reaction SMS is sent —
     * the phone's own order; if the SMS fails, the local reaction
     * stays set and the result carries `send_failed`.
     */
    suspend fun setReaction(conversationId: Long, messageId: Long, emoji: String?): ActionResult

    /** Pins a message in its thread ([messageId] null = unpin). */
    suspend fun setPinnedMessage(conversationId: Long, messageId: Long?): ActionResult

    // -- E2E edit/delete ---------------------------------------------
    // Default bodies answer a generic failure so test fakes and
    // other slices keep compiling; the real glue overrides all
    // three. The hub validates eligibility itself (own
    // SENT/DELIVERED encrypted text carrying an E2E message id);
    // an unknown / ineligible id fails without revealing which
    // (a Vault message is engine-gated for a non-declaring
    // session before this is called).

    /**
     * Edits one message's body (E2E edit). On success the result
     * carries the `message_updated` payload to broadcast to every
     * session, the originator included.
     */
    suspend fun editMessage(messageId: Long, body: String): MessageMutationResult =
        MessageMutationResult(ActionResult(ok = false, code = "internal", message = "Edit is unavailable."))

    /**
     * Deletes one message. [scope] is
     * [SyncProtocol.DeleteMessage.SCOPE_ME] (hub copy only) or
     * [SyncProtocol.DeleteMessage.SCOPE_EVERYONE] (E2E
     * delete-for-everyone). On success the result carries the
     * `message_deleted` payload to broadcast to every session,
     * the originator included, and the hub records a tombstone
     * for offline reconciliation.
     */
    suspend fun deleteMessage(messageId: Long, scope: String): MessageMutationResult =
        MessageMutationResult(ActionResult(ok = false, code = "internal", message = "Delete is unavailable."))

    /**
     * Deletes several messages as one removal (a grouped HD
     * send's members). On success the result carries every
     * erased row in [MessageMutationResult.deletedMessages] for
     * one batch broadcast.
     */
    suspend fun deleteMessages(messageIds: List<Long>, scope: String): MessageMutationResult =
        MessageMutationResult(ActionResult(ok = false, code = "internal", message = "Delete is unavailable."))

    /**
     * HD-send recovery write-back: a linked receiver asks the hub
     * to request missing chunk pieces. The hub recomputes the
     * transfer state from its own rows (see
     * [SyncProtocol.ChunkRecoveryRequest]).
     */
    suspend fun requestChunkRecovery(
        conversationId: Long,
        transferId: String,
    ): ActionResult = ActionResult(
        ok = false,
        code = "internal",
        message = "Chunk recovery is unavailable.",
    )

    /**
     * Chunked-transfer cancel write-back: a linked device asks
     * the hub to stop a transfer (see
     * [SyncProtocol.ChunkedTransferCancel]). The hub tombstones
     * it, deletes its rows + retained source, tells the peer,
     * and broadcasts the deletions.
     */
    suspend fun cancelChunkedTransfer(
        conversationId: Long,
        transferId: String,
        direction: String,
    ): ActionResult = ActionResult(
        ok = false,
        code = "internal",
        message = "Transfer cancel is unavailable.",
    )

    /**
     * The hub's recorded message deletions (tombstones), newest
     * bounded — replayed as `message_deleted` frames after a
     * reconnect sync so a device that was offline while a
     * message was deleted drops its copy instead of keeping it
     * forever. Empty when nothing was deleted (or the glue
     * records none).
     */
    suspend fun deletedMessageTombstones(): List<SyncProtocol.MessageDeleted> = emptyList()

    // -- Slice 5: contact sync ----------------------------------------

    /**
     * One-shot snapshot of every contact with at least one phone
     * number, display-name order (the provider's order — the desktop
     * relies on it for deterministic last-write-wins when two
     * contacts share a number). The engine streams it in batches of
     * 100 after `sync_started` and before the conversations, and the
     * server re-reads it to diff live deltas. The caller checks
     * [contactsReadiness] first; a `SecurityException` here (the
     * permission revoked between the check and the read) is the
     * engine's signal for `hub_no_contacts_access`.
     */
    suspend fun contacts(): List<SyncedContact>

    /**
     * Opens one contact photo's bytes (the thumbnail — what the
     * phone itself displays). [Unknown] when there is no contact
     * for [address], no photo, or an unreadable stream — one answer
     * for all three, so the engine maps them all to
     * `unknown_attachment`. The [AvatarOpenResult.Opened.stream]
     * must be closed by the caller. The size is unknown up front
     * (the provider gives no length) — the engine caps the stream
     * while reading, and the final chunk carries the actual count.
     * No membership guard applies (there is no message and no vault
     * concept for contacts).
     */
    suspend fun openAvatar(address: String): AvatarOpenResult

    /**
     * Contact readiness: can contacts sync at all, and if not, why?
     * Separate from [readiness] by design — contacts failing must
     * never fail message sync. The implementation checks
     * READ_CONTACTS and treats a `SecurityException` from the
     * provider read as not-ready, never a crash.
     */
    suspend fun contactsReadiness(): ContactReadiness

    /**
     * Round 3 — writes a contact photo picked on the desktop: the
     * prepared 512 px JPEG for [address], resolved with the same
     * `PhoneLookup` the UI uses. The photo is written to the
     * contact's PHOTO row (an existing photo row is replaced, never
     * duplicated). `ok: false` with `unknown_contact` when no
     * contact exists for the number — the phone never creates a
     * contact for a photo set — and `hub_no_contacts_write` when
     * WRITE_CONTACTS is not granted. The write bumps the contact's
     * `CONTACT_LAST_UPDATED_TIMESTAMP`, so the next contact snapshot
     * carries the new photo version and the desktop's local choice
     * converges to the synced photo.
     */
    suspend fun setContactPhoto(address: String, photoBytes: ByteArray): ActionResult

    // -- Category mutes ----------------------------------------------

    /**
     * Live set of muted categories, as lowercase wire strings
     * (`"personal"`, `"otp"`, `"promotional"`, `"transactions"`,
     * `"other"`) — the `category_mutes` payload. Re-emitted
     * whenever `conversations.mutedCategories` changes (and on
     * unrelated settings writes — the engine dedupes).
     */
    fun observeMutedCategories(): Flow<Set<String>>

    /**
     * One-shot snapshot of the muted categories, as lowercase wire
     * strings — or null when the settings can't be read (the engine
     * then skips the `category_mutes` frame after the snapshot; the
     * collector sends the set on the next change instead). Never an
     * empty set on failure: an empty set means "nothing muted".
     */
    suspend fun mutedCategories(): Set<String>?

    /**
     * Mutes / unmutes one category ([category] is a lowercase wire
     * string). An unknown category answers `ok: false` with
     * `invalid_request` — nothing is applied, and the desktop
     * reverts its optimistic change. A successful apply goes through
     * AppSettings, so every session's collector sees the change and
     * broadcasts the updated set back via `category_mutes`.
     */
    suspend fun setCategoryMuted(category: String, muted: Boolean): ActionResult

    // -- Round 67 item 14: custom category sync ----------------------

    /**
     * Live custom-category state — the `custom_categories`
     * payload: every custom category in the user's order plus
     * every explicitly assigned conversation's effective
     * membership (the categories the phone's list shows it in,
     * as computed on the hub). Re-emitted whenever anything in
     * it changes (and on unrelated conversation / settings
     * writes — the engine dedupes). Empty when the phone has no
     * custom categories (or no category repository — tests): an
     * empty state means "no custom categories", never a read
     * failure.
     */
    fun observeCustomCategories(): Flow<SyncProtocol.CustomCategories>

    /**
     * One-shot snapshot of the custom-category state — the same
     * payload as [observeCustomCategories]. Never null: there is
     * no unreadable state to skip on (an empty state is a real
     * state — the client clears its tabs), so the engine always
     * sends the frame after the snapshot.
     */
    suspend fun customCategories(): SyncProtocol.CustomCategories

    /**
     * Replaces one conversation's EXPLICIT category assignment
     * wholesale from a linked device's
     * `set_conversation_categories` frame: [categories] holds the
     * `custom_categories` assignment keys (`"builtin:<wire>"` /
     * `"custom:<id>"`), built-ins and customs together, exactly
     * as the phone's own assignment picker saves them. An empty
     * list clears the explicit assignment — the conversation
     * falls back to its classifier category. The whole set is
     * validated BEFORE anything is applied: an unknown
     * conversation answers `ok: false` with
     * `unknown_conversation`, and a malformed key or an unknown
     * built-in / custom category answers `invalid_request` —
     * either way the stored assignment is untouched. A
     * successful apply goes through the phone's category store,
     * so every session's collector sees the change and
     * broadcasts the updated full state back via
     * `custom_categories`.
     */
    suspend fun setConversationCategories(
        conversationId: Long,
        categories: List<String>,
    ): ActionResult

    /**
     * Relay Pro — replaces the hub's custom filter rules
     * wholesale from a linked device's `set_custom_filter_rules`
     * frame (see [SyncProtocol.SetCustomFilterRules] for the
     * validation and the Pro rule). The default refuses; the
     * real source validates and applies, and the categories
     * collector then broadcasts the new state to every session.
     */
    suspend fun setCustomFilterRules(
        rules: List<SyncProtocol.SyncedFilterRule>,
    ): ActionResult = ActionResult(
        ok = false,
        code = SyncProtocol.MessageFailed.INTERNAL,
        message = "Filter rules are not available.",
    )

    /**
     * Relay Pro — the `custom_filters` snapshot payload: the
     * full rule set in the desktop contract's canonical shape.
     * Sent after `sync_complete`, on every change (the
     * categories collector), and as the acknowledgement of a
     * `set_custom_filters` — including after a refusal, so the
     * sender converges. Empty is a real state (no rules).
     */
    suspend fun customFilters(): SyncProtocol.CustomFilters =
        SyncProtocol.CustomFilters(emptyList())

    /** Live [customFilters] state; re-emitted on every rule change. */
    fun observeCustomFilters(): Flow<SyncProtocol.CustomFilters> =
        flowOf(SyncProtocol.CustomFilters(emptyList()))

    /**
     * Relay Pro — replaces the hub's filter rules wholesale
     * from a linked device's `set_custom_filters` frame (see
     * [SyncProtocol.SetCustomFilters] for the semantics and the
     * Pro rule). The default refuses; the real source applies
     * and the engine answers with the authoritative snapshot.
     */
    suspend fun setCustomFilters(
        rules: List<SyncProtocol.CustomFilterWire>,
    ): ActionResult = ActionResult(
        ok = false,
        code = SyncProtocol.MessageFailed.INTERNAL,
        message = "Filter rules are not available.",
    )

    /**
     * Categories overhaul — replaces the hub's whole managed
     * category set from a linked device's
     * `set_custom_categories` frame (see
     * [SyncProtocol.SetCustomCategories]). The default refuses;
     * the real source validates and applies wholesale, and the
     * engine answers with the authoritative `custom_categories`
     * snapshot either way.
     */
    suspend fun setCustomCategories(
        categories: List<SyncProtocol.ManagedCategoryWire>,
    ): ActionResult = ActionResult(
        ok = false,
        code = SyncProtocol.MessageFailed.INTERNAL,
        message = "Categories are not available.",
    )

    // -- Round 57: maps provider sync --------------------------------

    /**
     * Live maps-provider state — the `maps_provider` payload.
     * [provider] is a [SyncProtocol.MapsProviderWire] string;
     * [updatedAt] is the epoch-millis marker of the last write of
     * that value (0 = never written). Re-emitted whenever the
     * smart-actions settings change (and on unrelated settings
     * writes — the engine dedupes).
     */
    fun observeMapsProvider(): Flow<MapsProviderState>

    /**
     * One-shot snapshot of the maps-provider state — or null when
     * the settings can't be read (the engine then skips the
     * `maps_provider` frame after the snapshot; the collector
     * sends the state on the next change instead). Never a default
     * on failure: a default would wrongly overwrite the desktop's
     * newer choice.
     */
    suspend fun mapsProvider(): MapsProviderState?

    /**
     * Sets the maps provider from the desktop ([provider] is a
     * [SyncProtocol.MapsProviderWire] string, [updatedAt] the
     * write marker the frame carried). Applies ONLY when the
     * marker is strictly newer than the phone's stored one — a
     * stale marker answers `ok: false` with code `stale` and the
     * phone keeps its own value; an unknown provider answers
     * `ok: false` with `invalid_request`. A successful apply goes
     * through AppSettings and stamps the RECEIVED marker (never
     * "now"), so every session's collector sees the change and
     * broadcasts the updated value back via `maps_provider`.
     */
    suspend fun setMapsProvider(provider: String, updatedAt: Long): ActionResult
}

/**
 * Round 57 — one side's maps-provider choice plus its write
 * marker: the `maps_provider` payload, and the state
 * [SyncMessageSource.observeMapsProvider] /
 * [SyncMessageSource.mapsProvider] carry. [provider] is a
 * [SyncProtocol.MapsProviderWire] string; [updatedAt] is the
 * epoch-millis marker of the last write of that value (0 = never
 * written, still the default). A data class (not two values) so
 * the engine's `distinctUntilChanged` dedupes on the pair: a
 * provider change without a marker change — impossible through
 * the writers, which always stamp both — would otherwise
 * re-broadcast.
 */
data class MapsProviderState(
    val provider: String,
    val updatedAt: Long,
)

/**
 * Slice 3 — what a send did: the `message_sent` / `message_failed`
 * payload. Codes are [SyncProtocol.MessageFailed]'s.
 */
sealed interface SendResult {
    /**
     * The send was dispatched (or was already dispatched — the dedup
     * returning the stored row). [messageId] is the phone's Room id
     * of the row the desktop shows; [status] is the wire status
     * string at ack time (`"pending"` normally); [blockedCount] is
     * how many recipients were blocked but others were sent (group
     * broadcast only).
     */
    data class Sent(
        val messageId: Long,
        val status: String,
        val blockedCount: Int = 0,
    ) : SendResult

    /** The send was refused or failed. [message] is user-facing and generic. */
    data class Failed(val code: String, val message: String) : SendResult
}

/**
 * Slice 3 — what an action did: the `action_result` payload.
 * [budgetExhausted] (desktop encryption-box update) is true only
 * on a successful `retry_e2e_probe` whose probe consumed the last
 * probe-budget slot; the engine encodes it as the wire field
 * `budget_exhausted` (omitted when false).
 */
data class ActionResult(
    val ok: Boolean,
    val code: String? = null,
    val message: String? = null,
    val budgetExhausted: Boolean = false,
)

/**
 * E2E edit/delete — what a message mutation did: the
 * `action_result` payload ([result]) plus, on success, the frame
 * to broadcast to every session (the originator included, so it
 * reconciles its optimistic state): [updated] after an edit,
 * [deleted] after a delete. [conversationId] is the hub
 * conversation the message belonged to when the hub could
 * resolve it — the client frames carry only the message id, so
 * the engine echoes this on the `action_result`.
 */
data class MessageMutationResult(
    val result: ActionResult,
    val conversationId: Long? = null,
    val updated: SyncProtocol.MessageUpdated? = null,
    val deleted: SyncProtocol.MessageDeleted? = null,
    /** Every erased row of a batch delete, broadcast as one frame. */
    val deletedMessages: List<SyncProtocol.MessageDeleted> = emptyList(),
)

/**
 * Phase 2 — what a schedule did: the `message_scheduled` /
 * `message_failed` payload. Codes are [SyncProtocol.MessageFailed]'s.
 */
sealed interface ScheduleResult {
    /**
     * The message is scheduled (or was already scheduled — the dedup
     * returning the stored row). [messageId] is the phone's
     * scheduled-row id for a fresh or pending schedule, or the sent
     * message row's id when the key already fired; [sendAt] is the
     * scheduled time in epoch millis (the stored row's time for a
     * pending dedup, the requested time for a fired one).
     */
    data class Scheduled(
        val messageId: Long,
        val sendAt: Long,
        /** Relay Pro — the stored repeat rule, echoed in the ack. */
        val recurrence: SyncProtocol.RecurrenceWire? = null,
    ) : ScheduleResult

    /** The schedule was refused or failed. [message] is user-facing and generic. */
    data class Failed(val code: String, val message: String) : ScheduleResult
}

/**
 * Phase 2 — what a cancel did: the `schedule_cancelled` /
 * `message_failed` payload. Codes are [SyncProtocol.MessageFailed]'s.
 * A cancel almost always succeeds: an unknown key and an already
 * fired key both ack as [Cancelled] — only a genuine internal
 * failure is [Failed].
 */
sealed interface CancelResult {
    /** The scheduled message is cancelled (or was already gone). */
    data object Cancelled : CancelResult

    /** The cancel itself failed. [message] is user-facing and generic. */
    data class Failed(val code: String, val message: String) : CancelResult
}

/**
 * Create conversation — what a create did: the `conversation_created`
 * / `action_result` payload. Codes are [SyncProtocol.MessageFailed]'s,
 * plus `invalid_request` for an empty address list.
 */
sealed interface CreateConversationResult {
    /**
     * The conversation was created — or already existed for the
     * same member set (the idempotent `findOrCreate` returning the
     * stored row). [conversation] is the full `SyncedConversation`,
     * the exact same shape as one entry in the `conversations`
     * batches, with the real message count — so the desktop opens
     * an existing group with its history, not an empty thread.
     */
    data class Created(
        val conversation: SyncedConversation,
    ) : CreateConversationResult

    /** The create was refused or failed. [message] is user-facing and generic. */
    data class Failed(val code: String, val message: String) : CreateConversationResult
}

/**
 * Slice 4 — what [SyncMessageSource.openAttachment] found. The two
 * failure flavors exist so the engine picks the right
 * `attachment_error` code: [Unknown] for a missing row / wrong
 * message (one answer, so ids can't be probed), [Unreadable]
 * for a row whose bytes are gone.
 */
sealed interface AttachmentOpenResult {
    /** The bytes are open; [AttachmentData.stream] must be closed by the caller. */
    data class Opened(val data: AttachmentData) : AttachmentOpenResult

    /** No such row, or the wrong message. */
    data object Unknown : AttachmentOpenResult

    /** The row exists, but the bytes don't. */
    data object Unreadable : AttachmentOpenResult
}

/**
 * Slice 4 — an opened attachment: its stored size and a stream over
 * its bytes. [sizeBytes] is -1 when the size is unknown up front
 * (Slice 5 avatar photo streams — the provider gives no length);
 * the engine caps the stream while reading either way, and the
 * final chunk carries the actual byte count.
 */
data class AttachmentData(val sizeBytes: Long, val stream: InputStream)

/**
 * Slice 4 — one entry of a media send: an upload reference
 * ([uploadIndex] + [mimeType] + optional [fileName], [width],
 * [height], [durationMs]), or a built-in sticker ([stickerEmoji]
 * alone — the phone renders it, no bytes cross). Sticker Round
 * B adds the third shape: a custom pack sticker is an upload
 * reference that also carries [stickerEmoji] plus
 * [stickerPackId] / [stickerFile], so the phone applies its
 * sticker send plan to the uploaded bytes (see
 * [SyncProtocol.SendAttachment]). An entry matching none of
 * the three shapes is a client bug.
 */
data class SendAttachmentInput(
    val uploadIndex: Int? = null,
    val stickerEmoji: String? = null,
    val mimeType: String? = null,
    val fileName: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val stickerPackId: String? = null,
    val stickerFile: String? = null,
)

/** Slice 4 — what an upload step did: the ready/done/error payload. Codes are [SyncProtocol.AttachmentUploadError]'s. */
sealed interface UploadResult {
    /** The step succeeded (start validated, or chunk appended / verified). */
    data object Ok : UploadResult

    /** The upload failed. [message] is user-facing and generic. */
    data class Failed(val code: String, val message: String) : UploadResult
}

/**
 * One conversation on the wire (§3.3 CONVERSATION). Plain data — not
 * the domain model. [title] is the phone's computed title (custom
 * name > display name > numbers) and is authoritative for display.
 * Never carries a draft or appearance data. A Vault conversation
 * carries [inVault] and is only sent to a session that declared
 * `supports_vault_conversations`.
 *
 * The nullable fields have no defaults, so they are always encoded
 * (as explicit JSON nulls) — the wire shape of §3.3, not the
 * omit-when-null shape `encodeDefaults = false` would give them.
 *
 * E2E — [encrypted] is true when the 1:1 peer's state is ENCRYPTED
 * (design §9.1): the hub computes it from the peer state, and a flip
 * to ENCRYPTED re-emits the conversation list so the engine pushes a
 * `conversation_updated` (the desktop re-renders the row badge + the
 * composer placeholder). It defaults to `false`, so a frame from an
 * older hub still parses — and with `encodeDefaults = false` it is
 * omitted on the wire while false.
 *
 * Round 62 — [chatColor] is the conversation's per-chat accent as
 * `"#RRGGBB"` (uppercase, no alpha: every color the phone's palette
 * and the desktop's picker can produce is fully opaque), or null
 * when the conversation uses the default accent. Like [encrypted]
 * it has a default, so it is omitted on the wire while null and a
 * frame from an older hub still parses; a newer client ignores the
 * field when it is absent (`ignoreUnknownKeys`). The hub recomputes
 * it from `bubbleColorArgb` on every `toSynced`, so a color change
 * re-emits the conversation list and the engine pushes a
 * `conversation_updated` carrying the new color to every session
 * (desktop and client-mode tablets alike).
 *
 * Round 71 item 14 — [chatGradient] is the same idea for the
 * gradient: the stable preset id (`olive`, `blue`, `violet`,
 * `teal` — see `BubbleGradient`), or null when the conversation
 * uses no gradient. The two colours live in code on both sides,
 * so the wire carries only the id. A gradient and a solid colour
 * are mutually exclusive on a row: when one is set the other is
 * null on the wire too, so a client never has to guess which
 * wins. An unknown id parses to "no gradient" on the client
 * (the mirror mapper drops it, like a malformed colour) — a
 * corrupt gradient must never drop the conversation.
 *
 * Disappearing messages — [disappearingTimerMs] is the
 * conversation's current timer in milliseconds, `0` when off.
 * Like [encrypted] it has a default, so it is omitted on the
 * wire while off (absent reads as off) and a frame from an
 * older hub still parses. The hub recomputes it from the
 * conversation row on every `toSynced`, so a timer change —
 * picked on the phone, received from the peer, or applied
 * from a linked device's `set_disappearing_timer` — re-emits
 * the conversation list and the engine pushes a
 * `conversation_updated` carrying the new timer to every
 * session (desktop and client-mode tablets alike).
 *
 * Vault conversation sync — [inVault] is true when the
 * conversation lives in the Vault. Like [encrypted] it has a
 * default, so it is omitted on the wire while false (absent
 * reads as not-in-Vault) and a frame from an older hub still
 * parses. A move in or out re-emits the conversation list, so
 * a declaring session receives a `conversation_updated`
 * carrying the new flag; a non-declaring session never sees
 * the row at all (move-in reaches it as
 * `conversation_deleted`, move-out as a fresh
 * `conversation_updated` with the flag absent).
 */
@Serializable
data class SyncedConversation(
    @SerialName("id") val id: String,
    @SerialName("thread_id") val threadId: Long?,
    @SerialName("addresses") val addresses: List<String>,
    @SerialName("display_name") val displayName: String?,
    @SerialName("custom_name") val customName: String?,
    @SerialName("title") val title: String,
    @SerialName("last_message_at") val lastMessageAt: Long,
    @SerialName("last_message_preview") val lastMessagePreview: String?,
    @SerialName("unread") val unread: Int,
    @SerialName("pinned") val pinned: Boolean,
    @SerialName("archived") val archived: Boolean,
    @SerialName("muted") val muted: Boolean,
    @SerialName("blocked") val blocked: Boolean,
    @SerialName("message_count") val messageCount: Int,
    @SerialName("pinned_message_id") val pinnedMessageId: String?,
    @SerialName("pinned_message_at") val pinnedMessageAt: Long?,
    @SerialName("encrypted") val encrypted: Boolean = false,
    @SerialName("chat_color") val chatColor: String? = null,
    @SerialName("chat_gradient") val chatGradient: String? = null,
    @SerialName("group_left_at") val groupLeftAt: Long? = null,
    @SerialName("group_blocked_at") val groupBlockedAt: Long? = null,
    @SerialName("plain_group_left") val plainGroupLeft: Boolean = false,
    @SerialName("disappearing_timer_ms") val disappearingTimerMs: Long = 0L,
    @SerialName("in_vault") val inVault: Boolean = false,
)

/**
 * Round 62 — the wire form of a conversation's per-chat accent: the
 * RGB half of an ARGB Int as an uppercase `"#RRGGBB"`. The alpha is
 * dropped on purpose — every color the phone's palette
 * ([BubbleColorPalette]) and the desktop's picker can produce is
 * fully opaque, so the wire form is lossless for all of them.
 */
internal fun Int.toChatColorHex(): String = "#%06X".format(this and 0xFFFFFF)

/**
 * Round 62 — parses a wire `"#RRGGBB"` (or a `null` for "clear") into
 * a fully-opaque ARGB Int, or null when the text is not a valid
 * `#RRGGBB` color. The `#RGB` shorthand is NOT accepted: the wire
 * only ever carries the six-digit form, and a short value is a
 * malformed frame, not a color.
 */
internal fun String?.parseChatColorArgb(): Int? {
    if (this == null) return null
    if (!CHAT_COLOR_REGEX.matches(this)) return null
    val rgb = this.substring(1).toInt(radix = 16)
    return 0xFF000000.toInt() or rgb
}

private val CHAT_COLOR_REGEX = Regex("^#[0-9A-Fa-f]{6}$")

/**
 * Round 72 — one entry of the chat-background snapshot
 * ([SyncMessageSource.chatBackgrounds]): one conversation's
 * current background. Exactly one of [imageBytes] (the stored
 * JPEG, already downscaled) / [colorArgb] (the solid colour) is
 * set; [brightness] is the local 0.0–1.0 dimming and rides only
 * on an image (null = the per-theme default). The engine turns
 * each entry into one `set_chat_background` frame.
 */
data class ChatBackgroundEntry(
    val conversationId: Long,
    val imageBytes: ByteArray?,
    val colorArgb: Int?,
    val brightness: Float?,
)

/**
 * One message on the wire (§3.3 MESSAGE). [type] is `"sms"` | `"mms"`,
 * [direction] is `"incoming"` | `"outgoing"`, [status] is `"pending"` |
 * `"sent"` | `"delivered"` | `"failed"` | `"received"` | `"scheduled"`.
 * [address] is the sender's address (for group messages, the sender,
 * not the group). Attachments are metadata only in Slice 2 — no bytes.
 *
 * Slice 3 — [clientMessageId] is the desktop's UUID key for a send,
 * present only on messages the desktop itself sent (the phone stamps
 * the key on the row at send time). It is the one field with a
 * default, so it is OMITTED when null — unlike the other nullable
 * fields, which encode as explicit nulls.
 *
 * E2E (design §9.1) — [encrypted] is true when this message was
 * encrypted on the wire; [decryptFailed] marks the placeholder row
 * for a message whose ciphertext arrived but could not be decrypted
 * (the desktop renders "This message couldn't be decrypted." instead
 * of a bubble). Both default to `false`, so a frame from an older hub
 * still parses — and with `encodeDefaults = false` they are omitted
 * on the wire while false. The raw ciphertext is NEVER synced (the
 * `ciphertext` column stays on the hub); linked devices get the
 * flags, not the bytes.
 */
@Serializable
data class SyncedMessage(
    @SerialName("id") val id: String,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("address") val address: String,
    @SerialName("body") val body: String,
    @SerialName("type") val type: String,
    @SerialName("direction") val direction: String,
    @SerialName("date") val date: Long,
    @SerialName("date_sent") val dateSent: Long?,
    @SerialName("read") val read: Boolean,
    @SerialName("starred") val starred: Boolean,
    @SerialName("status") val status: String,
    @SerialName("error_code") val errorCode: Int?,
    @SerialName("reply_to_message_id") val replyToMessageId: String?,
    /**
     * Item 7 — the quote snapshot: the quoted message's sender
     * address and its first ~140 characters, as carried on the
     * wire. Both default to null so a frame from an older hub
     * still parses, and with `encodeDefaults = false` they are
     * omitted on the wire while null. The desktop renders from
     * [replyToMessageId] (no desktop change needed); a linked
     * Android device renders the fallback quote from these when
     * the target is missing or deleted.
     */
    @SerialName("reply_quote_sender") val replyQuoteSender: String? = null,
    @SerialName("reply_quote_text") val replyQuoteText: String? = null,
    @SerialName("reaction") val reaction: String?,
    /**
     * Round 54 — who set [reaction]: the reactor's raw address for a
     * peer's tapback, absent when the reaction is the hub user's own
     * or its owner is unknown (a row stored before the author
     * columns). An older hub omits both fields — the desktop reads
     * absent as not-mine (safe default).
     */
    @SerialName("reaction_by") val reactionBy: String? = null,
    /** Round 54 — `true` only when the reaction is the hub user's own. */
    @SerialName("reaction_is_own") val reactionIsOwn: Boolean = false,
    @SerialName("attachments") val attachments: List<SyncedAttachment>,
    @SerialName("client_message_id") val clientMessageId: String? = null,
    @SerialName("encrypted") val encrypted: Boolean = false,
    @SerialName("decrypt_failed") val decryptFailed: Boolean = false,
    /**
     * Round 69 — when the peer first read this outgoing message,
     * epoch millis (the receipt's "read up to" timestamp). `null`
     * = never read; omitted on the wire while null (the field has
     * a default, so `encodeDefaults = false` drops it). Only
     * outgoing messages carry it. First-read only: the hub stamps
     * it once (`read_at IS NULL` in the stamp query) and never
     * rewrites it, so a linked device can store it as-is.
     */
    @SerialName("read_at") val readAt: Long? = null,
    /**
     * E2E edit/delete — the stable E2E identity of an encrypted
     * message (null for plain / legacy rows), when it was last
     * edited (epoch millis, null = never), and its edit revision
     * (0 = never edited, growing per edit). All defaulted so a
     * frame from an older hub still parses, and omitted on the
     * wire while at their defaults. A linked device uses
     * [e2eMessageId] + [editedAt] to offer Edit / Delete for
     * everyone on the user's own encrypted text and to render
     * the "Edited" marker; the hub still validates every
     * mutation itself.
     */
    @SerialName("e2e_message_id") val e2eMessageId: String? = null,
    @SerialName("edited_at") val editedAt: Long? = null,
    @SerialName("edit_revision") val editRevision: Int = 0,
    /**
     * Direct bolt — true only when the hub actually delivered
     * this outgoing message over Relay direct (peer ack).
     * Omitted while false; older hubs omit it (no bolt).
     */
    @SerialName("via_direct") val viaDirect: Boolean = false,
)

/** One attachment's metadata on the wire (§3.3 ATTACHMENT) — no bytes in Slice 2. */
@Serializable
data class SyncedAttachment(
    @SerialName("id") val id: String,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("file_name") val fileName: String?,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("width") val width: Int?,
    @SerialName("height") val height: Int?,
    @SerialName("duration_ms") val durationMs: Long?,
    /** Tiny JPEG preview for HD leaders / ordinary videos; omitted when absent. */
    @SerialName("thumb_base64") val thumbBase64: String? = null,
)

/**
 * Round 36 phase 2 — one note on the wire (§4.1 NOTE). Ids are
 * decimal strings of the hub's Room ids, like the SMS types. The
 * bubble color does NOT sync (it is a per-device display choice),
 * and neither does the draft. [messageCount] is the entry count
 * the list shows; the mobile mirror does not need it (it shows the
 * preview), the desktop does. Round 63 — [pinnedMessageId] /
 * [pinnedMessageAt] are the note's pinned entry (hub Room id as a
 * decimal string) and the pin date, mirroring the conversation
 * frame; both default so a frame from an older hub still parses.
 */
@Serializable
data class SyncedNote(
    @SerialName("id") val id: String,
    @SerialName("title") val title: String,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("last_message_at") val lastMessageAt: Long?,
    @SerialName("last_message_preview") val lastMessagePreview: String?,
    @SerialName("pinned") val pinned: Boolean,
    @SerialName("archived") val archived: Boolean,
    @SerialName("message_count") val messageCount: Int,
    @SerialName("pinned_message_id") val pinnedMessageId: String? = null,
    @SerialName("pinned_message_at") val pinnedMessageAt: Long? = null,
    /**
     * Note category/Vault — the note lives in the Vault. A vault
     * note syncs WITH this flag, like a vault conversation now
     * does for a declaring session: the tablet lists it in its
     * Vault screen, the desktop files it in its Vault list. Defaults
     * false so a frame from an older hub still parses, but always
     * encoded: with `encodeDefaults = false` a moved-out note
     * otherwise arrives with no key, and a receiver keeping a
     * stored placement (the desktop sidecar) never clears it.
     */
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("in_vault") val inVault: Boolean = false,
    /**
     * Note category/Vault — the built-in category as its wire key
     * (`"personal"` / `"otp"` / `"promotional"` / `"transactions"` /
     * `"other"`, the `custom_categories` builtin alphabet), or null
     * for no explicit built-in (Personal default, or a custom
     * category). Unknown strings are dropped at apply time.
     * Always encoded (null included) for the same reason as
     * [inVault]: clearing a category must be visible on the wire.
     */
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("category") val category: String? = null,
    /**
     * Note category/Vault — the custom category id as a decimal
     * string (the hub's `custom_categories.id`; a tablet mirrors hub
     * category ids verbatim, so it lands as-is), or null.
     * Always encoded (null included), like [category].
     */
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    @SerialName("custom_category_id") val customCategoryId: String? = null,
)

/**
 * Round 36 phase 2 — one note entry on the wire (§4.1
 * NOTE_MESSAGE). [attachments] reuses [SyncedAttachment]
 * (metadata only — the bytes download lazily, and a note
 * attachment's download ids carry the `"note:"` prefix, see
 * [NoteSyncEngine.runNoteAttachmentRequest]). [clientMessageId] is the
 * client's UUID key, present only on entries the client itself
 * saved (the hub stamps the key on the row at save time).
 * [edited] is the "Edited" marker — true once the entry's text
 * was edited; it defaults to `false` so a frame from an older hub
 * still parses. [replyToMessageId] is the entry this one replies
 * to, as the hub's Room id in a decimal string (round 71 item
 * 18) — null = not a reply; it defaults to null so a frame from
 * an older hub (or an older desktop) still parses, and with
 * `encodeDefaults = false` it is omitted on the wire while null.
 * The desktop sends it on `save_note_message` and parses it back
 * from `note_messages_batch` / `note_message_new`.
 */
@Serializable
data class SyncedNoteMessage(
    @SerialName("id") val id: String,
    @SerialName("note_id") val noteId: String,
    @SerialName("body") val body: String,
    @SerialName("date") val date: Long,
    @SerialName("attachments") val attachments: List<SyncedAttachment>,
    @SerialName("edited") val edited: Boolean = false,
    @SerialName("client_message_id") val clientMessageId: String? = null,
    @SerialName("reply_to_message_id") val replyToMessageId: String? = null,
)

/**
 * The live-mutable slice of one synced message: what the states
 * watch compares to decide whether a `message_updated` push is due.
 * No attachments — just the fields that can change after a
 * message was first synced. [status] is the wire string (see
 * [SyncedMessage]).
 *
 * E2E edit/delete — [body] / [editedAt] / [editRevision] /
 * [e2eMessageId] join the watch so an edit landing on the hub
 * (from the phone's own UI or a peer) pushes a `message_updated`
 * carrying the new body to connected sessions, and a watched id
 * vanishing from the watch reads as a deletion. The body itself
 * is only pushed when the revision moved — a media caption
 * decrypting differently from the stored body must never
 * overwrite the client's copy.
 */
data class MessageState(
    val id: Long,
    val conversationId: Long,
    val status: String,
    val reaction: String?,
    /** Round 54 — the reactor's raw address (`null` = own or unknown). */
    val reactionBy: String? = null,
    /** Round 54 — `true` only when the reaction is ours. */
    val reactionIsOwn: Boolean = false,
    val read: Boolean,
    val starred: Boolean,
    /**
     * Round 69 — when the peer first read this outgoing message,
     * epoch millis, or null when never read. Part of the states
     * watch, so a receipt landing pushes a `message_updated`
     * carrying it — the first read only, never rewritten.
     */
    val readAt: Long? = null,
    /** E2E edit/delete — the stored body (pushed only on a revision change). */
    val body: String = "",
    /** E2E edit/delete — last edit time, epoch millis; null = never edited. */
    val editedAt: Long? = null,
    /** E2E edit/delete — edit revision; 0 = never edited. */
    val editRevision: Int = 0,
    /** E2E edit/delete — the stable E2E identity, null for plain / legacy rows. */
    val e2eMessageId: String? = null,
    /** Terminal send error; distinguishes May-have-sent from definite Failed on clients. */
    val errorCode: Int? = null,
    /** Direct bolt — part of the watch so the ack pushes `via_direct`. */
    val viaDirect: Boolean = false,
)

/** What [SyncMessageSource.readiness] reports: syncable, or why not. */
sealed interface Readiness {
    /** SMS permission granted and the mirror holds at least one message. */
    data object Ready : Readiness

    /** READ_SMS is missing — the mirror cannot be populated. */
    data object NoSmsPermission : Readiness

    /** Permission granted, but the phone's message import hasn't run yet. */
    data object MirrorEmpty : Readiness
}

/**
 * Slice 5 — one contact on the wire (§3.3 CONTACT). [phones] are
 * normalized (the phone's own `normalizePhone` — the normalized form
 * is the join key on both sides), in the order the provider returned
 * them (first = the contact's primary number as stored).
 * [photoUpdatedAt] is the photo-staleness version
 * (`CONTACT_LAST_UPDATED_TIMESTAMP`), present only when [hasPhoto]
 * is true, else null. [emails] are the contact's address-book
 * email addresses, primary first, for the linked devices' Details
 * Email/Share actions; older hubs omit them and read as none.
 * No contact id, no groups — the wire identity of a contact is
 * its set of normalized numbers.
 *
 * [contactId] is the Android CONTACT_ID, for the server's internal
 * snapshot diff only: it is `@Transient`, so it never crosses the
 * wire (contact ids are reassigned when contacts merge, split, or
 * are restored from a backup — they are not stable identity). It
 * still participates in equality, so two snapshots of the same
 * contact compare equal.
 */
@Serializable
data class SyncedContact(
    @SerialName("display_name") val displayName: String,
    @SerialName("phones") val phones: List<String>,
    @SerialName("emails") val emails: List<String> = emptyList(),
    @SerialName("has_photo") val hasPhoto: Boolean,
    @SerialName("photo_updated_at") val photoUpdatedAt: Long? = null,
    @Transient val contactId: Long = 0L,
)

/**
 * Slice 5 — what [SyncMessageSource.openAvatar] found. The single
 * failure flavor is the design: no contact, no photo, and an
 * unreadable stream all answer `unknown_attachment`, so there is
 * nothing to distinguish.
 */
sealed interface AvatarOpenResult {
    /** The photo bytes are open; [stream] must be closed by the caller. */
    data class Opened(val stream: InputStream) : AvatarOpenResult

    /** No contact for the address, no photo, or an unreadable stream. */
    data object Unknown : AvatarOpenResult
}

/** Slice 5 — what [SyncMessageSource.contactsReadiness] reports: contacts syncable, or why not. */
sealed interface ContactReadiness {
    /** READ_CONTACTS granted and the provider reads. */
    data object Ready : ContactReadiness

    /** READ_CONTACTS is missing (or the provider read threw `SecurityException`). */
    data object NoContactsPermission : ContactReadiness
}
