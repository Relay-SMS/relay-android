/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.SyncedPresenceEntry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer

/**
 * Client mode — what the client makes of one incoming text frame.
 * The inverse of [SyncProtocol.Parsed] (which handles client→hub
 * frames): [Unknown] keeps the connection (a newer hub may send
 * types this build does not know yet); [Malformed] is ignored
 * mid-session, channel stays up (the desktop rule — the hub never
 * closes us for a frame it sent badly).
 *
 * The full server→client inventory is parsed here, including the
 * sync/send/contacts frames the C2 engine consumes — the transport
 * forwards typed frames and ignores what it does not handle itself.
 */
sealed interface ServerFrame {
    data class Challenge(val value: SyncProtocol.Challenge) : ServerFrame
    data class AuthOk(val value: SyncProtocol.AuthOk) : ServerFrame
    data class AuthFailed(val value: SyncProtocol.AuthFailed) : ServerFrame
    data class Ping(val value: SyncProtocol.Ping) : ServerFrame
    data class Pong(val value: SyncProtocol.Ping) : ServerFrame
    data object Revoked : ServerFrame
    data class Error(val value: SyncProtocol.Error) : ServerFrame
    data class SyncStarted(val value: SyncProtocol.SyncStarted) : ServerFrame
    data class Conversations(val value: SyncProtocol.Conversations) : ServerFrame
    data class MessagesBatch(val value: SyncProtocol.MessagesBatch) : ServerFrame
    data class SyncComplete(val value: SyncProtocol.SyncComplete) : ServerFrame
    data class MessageNew(val value: SyncProtocol.MessageNew) : ServerFrame
    data class MessageUpdated(val value: SyncProtocol.MessageUpdated) : ServerFrame

    /** E2E edit/delete — a message was deleted on the hub; drop the local copy. */
    data class MessageDeleted(val value: SyncProtocol.MessageDeleted) : ServerFrame

    /** Batch deletion — every chunk/member row of a media delete, one frame. */
    data class MessagesDeleted(val value: SyncProtocol.MessagesDeleted) : ServerFrame
    data class ConversationUpdated(val value: SyncProtocol.ConversationUpdated) : ServerFrame
    data class ConversationDeleted(val value: SyncProtocol.ConversationDeleted) : ServerFrame
    data class SyncError(val value: SyncProtocol.SyncError) : ServerFrame
    data class HubStatus(val value: SyncProtocol.HubStatus) : ServerFrame
    data class MessageSent(val value: SyncProtocol.MessageSent) : ServerFrame
    data class MessageFailed(val value: SyncProtocol.MessageFailed) : ServerFrame
    data class ActionResult(val value: SyncProtocol.ActionResult) : ServerFrame
    data class AttachmentChunk(val value: SyncProtocol.AttachmentChunk) : ServerFrame
    data class AttachmentError(val value: SyncProtocol.AttachmentError) : ServerFrame
    data class AttachmentUploadReady(val value: SyncProtocol.AttachmentUploadReady) : ServerFrame
    data class AttachmentUploadDone(val value: SyncProtocol.AttachmentUploadDone) : ServerFrame
    data class AttachmentUploadError(val value: SyncProtocol.AttachmentUploadError) : ServerFrame
    data class MessageScheduled(val value: SyncProtocol.MessageScheduled) : ServerFrame
    data class ScheduleCancelled(val value: SyncProtocol.ScheduleCancelled) : ServerFrame
    data class Contacts(val value: SyncProtocol.Contacts) : ServerFrame
    data class ContactUpdated(val value: SyncProtocol.ContactUpdated) : ServerFrame
    data class ContactDeleted(val value: SyncProtocol.ContactDeleted) : ServerFrame
    data class ContactsError(val value: SyncProtocol.ContactsError) : ServerFrame
    data class ConversationCreated(val value: SyncProtocol.ConversationCreated) : ServerFrame
    data class IncomingCall(val value: SyncProtocol.IncomingCall) : ServerFrame
    data class CallState(val value: SyncProtocol.CallState) : ServerFrame
    data class DialResult(val value: SyncProtocol.DialResult) : ServerFrame
    data class EndCallResult(val value: SyncProtocol.EndCallResult) : ServerFrame
    data class Typing(val value: SyncProtocol.Typing) : ServerFrame
    data class Presence(val value: SyncProtocol.Presence) : ServerFrame

    /** Direct-state sync — the hub's per-peer direct-connection state. */
    data class DirectState(val value: SyncProtocol.DirectState) : ServerFrame
    data class PresenceSnapshot(val value: SyncProtocol.PresenceSnapshot) : ServerFrame
    data class CustomCategories(val value: SyncProtocol.CustomCategories) : ServerFrame

    /** Relay Pro — the hub's full filter-rule set (`custom_filters`). */
    data class CustomFilters(val value: SyncProtocol.CustomFilters) : ServerFrame
    data class CategoryMutes(val value: SyncProtocol.CategoryMutes) : ServerFrame

    /** Round 72 — one chat background, live or from the snapshot (the hub just set it). */
    data class SetChatBackground(val value: SyncProtocol.SetChatBackground) : ServerFrame

    /** Round 72 — the hub's pending-schedule snapshot (after every snapshot). */
    data class ScheduledMessages(val value: SyncProtocol.ScheduledMessages) : ServerFrame

    /** Round 72 — one phone-created schedule, live (the hub just created it). */
    data class ScheduledMessageNew(val value: SyncProtocol.ScheduledMessageNew) : ServerFrame

    /** Round 72 — one phone-created schedule is gone, live (cancelled or deleted). */
    data class ScheduledMessageCancelled(val value: SyncProtocol.ScheduledMessageCancelled) : ServerFrame

    /** Gap 3 — the hub's full E2E safety-number set (after every snapshot). */
    data class E2eSafetyNumbers(val value: SyncProtocol.E2eSafetyNumbers) : ServerFrame

    /** Gap 3 — the hub's full in-thread E2E notice set (after every snapshot). */
    data class E2eNotices(val value: SyncProtocol.E2eNotices) : ServerFrame

    /**
     * Display-settings sync — the hub's conversation-list
     * display choices (after every snapshot, right after
     * `encryption_settings`, and live whenever any of the three
     * changes on the phone). The tablet applies it wholesale
     * to its local settings, like the hub's own Appearance
     * screen would.
     */
    data class DisplaySettings(val value: SyncProtocol.DisplaySettings) : ServerFrame

    /** Carrier-safe mode from the hub encryption-settings frame. */
    data class EncryptionSettings(val value: SyncProtocol.EncryptionSettings) : ServerFrame

    /**
     * Messaging diagnostics — the hub's counts. The tablet
     * keeps the latest frame for the thread header's
     * per-thread SMS segment pill (the hub counter is
     * authoritative; the tablet's own counter never sends
     * SMS). Its Diagnostics screen still reads the local
     * counter.
     */
    data class MessagingDiagnostics(
        val value: SyncProtocol.MessagingDiagnostics,
    ) : ServerFrame

    /**
     * Vault-PIN sync — the hub's Vault PIN gate state (after
     * every snapshot, right after `display_settings`, and live
     * whenever the PIN is set, changed, or disabled on the
     * phone). The tablet stores the verifier wholesale so its
     * Vault gate checks the same PIN; a disabled frame clears
     * the stored verifier. The raw PIN never crosses the link.
     */
    data class VaultPin(val value: SyncProtocol.VaultPin) : ServerFrame

    /**
     * Licensing — the hub's Pro/Cloud grant (after every snapshot and
     * live on change). The tablet applies it wholesale to its license
     * store; a free grant clears a previous one.
     */
    data class LicenseEntitlement(
        val value: SyncProtocol.LicenseEntitlement,
    ) : ServerFrame

    /**
     * Round 74 — profile sync: the hub's own profile (after
     * every snapshot, right after `display_settings`, and live
     * whenever the name or avatar changes on the phone). The
     * tablet applies it wholesale to its local profile store —
     * the hub is the source of truth, so a newer frame always
     * wins over a local edit in flight (the local edit's
     * `set_profile` answer arrives first; the broadcast that
     * follows is the confirmation).
     */
    data class OwnProfile(val value: SyncProtocol.OwnProfile) : ServerFrame

    /**
     * Round 74 — profile sync: every peer profile the hub
     * holds (after every snapshot, right after `own_profile`,
     * and live whenever any peer profile changes on the phone).
     * The tablet applies it wholesale to its local peer
     * profile store — thumbnails ride inline as base64, so a
     * tablet that never receives the 0x10 data-SMS chunks
     * still shows the face.
     */
    data class PeerProfiles(val value: SyncProtocol.PeerProfiles) : ServerFrame

    /**
     * Sticker Round B — the hub's full custom sticker-pack set
     * (after every snapshot, and live whenever a pack is
     * installed or removed on the phone). The tablet merges it
     * into its local pack store and requests the files it is
     * missing, exactly like the desktop.
     */
    data class StickerPacks(val value: SyncProtocol.StickerPacks) : ServerFrame

    /** Sticker recents sync — the hub's Recently used sticker row. */
    data class StickerRecents(val value: SyncProtocol.StickerRecents) : ServerFrame

    /** Sticker Round B — one chunk of a synced pack file the tablet requested. */
    data class StickerPackFileChunk(val value: SyncProtocol.StickerPackFileChunk) : ServerFrame

    /**
     * Sticker Round B — a pack file the hub could not serve:
     * the sticker keeps its placeholder; the next snapshot
     * re-requests it. Nothing user-facing to do.
     */
    data class StickerPackFileError(val value: SyncProtocol.StickerPackFileError) : ServerFrame

    /**
     * Tablet pack upload — the hub pulling one file of a pack
     * this device announced (the Round B request frame,
     * reversed). Only announced packs are served.
     */
    data class StickerPackFileRequest(val value: SyncProtocol.StickerPackFileRequest) :
        ServerFrame

    /**
     * Tablet pack upload — the hub's answer to an announced
     * pack: installed / already present, or refused
     * (conflict / invalid / unreadable / internal).
     */
    data class StickerPackUploadResult(val value: SyncProtocol.StickerPackUploadResult) :
        ServerFrame
    data class Notes(val value: SyncProtocol.Notes) : ServerFrame
    data class NoteMessagesBatch(val value: SyncProtocol.NoteMessagesBatch) : ServerFrame
    data class NoteCreated(val value: SyncProtocol.NoteCreated) : ServerFrame
    data class NoteNew(val value: SyncProtocol.NoteNew) : ServerFrame
    data class NoteUpdated(val value: SyncProtocol.NoteUpdated) : ServerFrame
    data class NoteDeleted(val value: SyncProtocol.NoteDeleted) : ServerFrame
    data class NoteMessageNew(val value: SyncProtocol.NoteMessageNew) : ServerFrame
    data class NoteMessageDeleted(val value: SyncProtocol.NoteMessageDeleted) : ServerFrame
    data class NoteMessageUpdated(val value: SyncProtocol.NoteMessageUpdated) : ServerFrame
    data class NoteMessageSaved(val value: SyncProtocol.NoteMessageSaved) : ServerFrame
    data class NoteMessageFailed(val value: SyncProtocol.NoteMessageFailed) : ServerFrame
    data class NoteMessageIds(val value: SyncProtocol.NoteMessageIds) : ServerFrame
    data class Unknown(val type: String?) : ServerFrame
    data object Malformed : ServerFrame
}

/**
 * Client mode — parses one incoming text frame. Never throws: bad
 * JSON, a missing `type`, or a wrongly-shaped known message all come
 * back as [ServerFrame.Malformed]; a well-formed message of an
 * unknown type comes back as [ServerFrame.Unknown].
 */
object ServerFrameParser {

    fun parse(text: String): ServerFrame {
        val element = runCatching { SyncProtocol.json.parseToJsonElement(text) }.getOrNull()
            ?: return ServerFrame.Malformed
        val obj: JsonObject = runCatching { element.jsonObject }.getOrNull()
            ?: return ServerFrame.Malformed
        val type = obj["type"]?.jsonPrimitive?.content
        return when (type) {
            "challenge" -> decode<SyncProtocol.Challenge>(obj)?.let(ServerFrame::Challenge)
                ?: ServerFrame.Malformed
            "auth_ok" -> decode<SyncProtocol.AuthOk>(obj)?.let(ServerFrame::AuthOk)
                ?: ServerFrame.Malformed
            "auth_failed" -> decode<SyncProtocol.AuthFailed>(obj)?.let(ServerFrame::AuthFailed)
                ?: ServerFrame.Malformed
            "ping" -> decode<SyncProtocol.Ping>(obj)?.let(ServerFrame::Ping)
                ?: ServerFrame.Malformed
            "pong" -> decode<SyncProtocol.Ping>(obj)?.let(ServerFrame::Pong)
                ?: ServerFrame.Malformed
            "revoked" -> ServerFrame.Revoked
            "error" -> decode<SyncProtocol.Error>(obj)?.let(ServerFrame::Error)
                ?: ServerFrame.Malformed
            null -> ServerFrame.Malformed
            // The remaining frames live in [parseRemaining]: one `when`
            // for all of them pushed `parse` over the Detekt
            // complexity cap (40) — the same split as [SyncProtocol].
            else -> parseRemaining(type, obj)
        }
    }

    /**
     * The second half of [parse]: the sync and send-ack frames. The
     * attachment, schedule, contact and create-conversation frames
     * live in [parseLiveFrames]: one `when` for all of them pushed
     * this function over the Detekt complexity cap (40).
     */
    private fun parseRemaining(type: String, obj: JsonObject): ServerFrame = when (type) {
        "sync_started" -> decode<SyncProtocol.SyncStarted>(obj)?.let(ServerFrame::SyncStarted)
            ?: ServerFrame.Malformed
        "conversations" -> decode<SyncProtocol.Conversations>(obj)?.let(ServerFrame::Conversations)
            ?: ServerFrame.Malformed
        "messages_batch" -> decode<SyncProtocol.MessagesBatch>(obj)?.let(ServerFrame::MessagesBatch)
            ?: ServerFrame.Malformed
        "sync_complete" -> decode<SyncProtocol.SyncComplete>(obj)?.let(ServerFrame::SyncComplete)
            ?: ServerFrame.Malformed
        "message_new" -> decode<SyncProtocol.MessageNew>(obj)?.let(ServerFrame::MessageNew)
            ?: ServerFrame.Malformed
        "message_updated" -> decode<SyncProtocol.MessageUpdated>(obj)?.let(ServerFrame::MessageUpdated)
            ?: ServerFrame.Malformed
        "message_deleted" -> decode<SyncProtocol.MessageDeleted>(obj)?.let(ServerFrame::MessageDeleted)
            ?: ServerFrame.Malformed
        "messages_deleted" -> decode<SyncProtocol.MessagesDeleted>(obj)?.let(ServerFrame::MessagesDeleted)
            ?: ServerFrame.Malformed
        "conversation_updated" -> decode<SyncProtocol.ConversationUpdated>(obj)
            ?.let(ServerFrame::ConversationUpdated) ?: ServerFrame.Malformed
        "conversation_deleted" -> decode<SyncProtocol.ConversationDeleted>(obj)
            ?.let(ServerFrame::ConversationDeleted) ?: ServerFrame.Malformed
        "sync_error" -> decode<SyncProtocol.SyncError>(obj)?.let(ServerFrame::SyncError)
            ?: ServerFrame.Malformed
        "hub_status" -> decode<SyncProtocol.HubStatus>(obj)?.let(ServerFrame::HubStatus)
            ?: ServerFrame.Malformed
        "message_sent" -> decode<SyncProtocol.MessageSent>(obj)?.let(ServerFrame::MessageSent)
            ?: ServerFrame.Malformed
        "message_failed" -> decode<SyncProtocol.MessageFailed>(obj)?.let(ServerFrame::MessageFailed)
            ?: ServerFrame.Malformed
        "action_result" -> decode<SyncProtocol.ActionResult>(obj)?.let(ServerFrame::ActionResult)
            ?: ServerFrame.Malformed
        "e2e_safety_numbers" -> decode<SyncProtocol.E2eSafetyNumbers>(obj)
            ?.let(ServerFrame::E2eSafetyNumbers) ?: ServerFrame.Malformed
        "e2e_notices" -> decode<SyncProtocol.E2eNotices>(obj)?.let(ServerFrame::E2eNotices)
            ?: ServerFrame.Malformed
        else -> parseLiveFrames(type, obj)
    }

    /**
     * The third part of [parse]: the attachment, schedule, contact
     * and create-conversation frames. The note frames live in
     * [parseNoteFrames]: one `when` for all of them pushed this
     * function over the Detekt complexity cap (40).
     */
    private fun parseLiveFrames(type: String, obj: JsonObject): ServerFrame = when (type) {
        "attachment_chunk" -> decode<SyncProtocol.AttachmentChunk>(obj)
            ?.let(ServerFrame::AttachmentChunk) ?: ServerFrame.Malformed
        "attachment_error" -> decode<SyncProtocol.AttachmentError>(obj)
            ?.let(ServerFrame::AttachmentError) ?: ServerFrame.Malformed
        "attachment_upload_ready" -> decode<SyncProtocol.AttachmentUploadReady>(obj)
            ?.let(ServerFrame::AttachmentUploadReady) ?: ServerFrame.Malformed
        "attachment_upload_done" -> decode<SyncProtocol.AttachmentUploadDone>(obj)
            ?.let(ServerFrame::AttachmentUploadDone) ?: ServerFrame.Malformed
        "attachment_upload_error" -> decode<SyncProtocol.AttachmentUploadError>(obj)
            ?.let(ServerFrame::AttachmentUploadError) ?: ServerFrame.Malformed
        "message_scheduled" -> decode<SyncProtocol.MessageScheduled>(obj)
            ?.let(ServerFrame::MessageScheduled) ?: ServerFrame.Malformed
        "schedule_cancelled" -> decode<SyncProtocol.ScheduleCancelled>(obj)
            ?.let(ServerFrame::ScheduleCancelled) ?: ServerFrame.Malformed
        "contacts" -> decode<SyncProtocol.Contacts>(obj)?.let(ServerFrame::Contacts)
            ?: ServerFrame.Malformed
        "contact_updated" -> decode<SyncProtocol.ContactUpdated>(obj)?.let(ServerFrame::ContactUpdated)
            ?: ServerFrame.Malformed
        "contact_deleted" -> decode<SyncProtocol.ContactDeleted>(obj)?.let(ServerFrame::ContactDeleted)
            ?: ServerFrame.Malformed
        "contacts_error" -> decode<SyncProtocol.ContactsError>(obj)?.let(ServerFrame::ContactsError)
            ?: ServerFrame.Malformed
        "conversation_created" -> decode<SyncProtocol.ConversationCreated>(obj)
            ?.let(ServerFrame::ConversationCreated) ?: ServerFrame.Malformed
        else -> parseNoteFrames(type, obj)
    }

    /**
     * The fourth part of [parse]: the round-36 phase-2 note frames.
     * The call frames live in [parseCallFrames]. A well-formed
     * message of an unknown type comes back as [ServerFrame.Unknown],
     * like in [parse].
     */
    private fun parseNoteFrames(type: String, obj: JsonObject): ServerFrame = when (type) {
        "notes" -> decode<SyncProtocol.Notes>(obj)?.let(ServerFrame::Notes)
            ?: ServerFrame.Malformed
        "note_messages_batch" -> decode<SyncProtocol.NoteMessagesBatch>(obj)
            ?.let(ServerFrame::NoteMessagesBatch) ?: ServerFrame.Malformed
        "note_created" -> decode<SyncProtocol.NoteCreated>(obj)?.let(ServerFrame::NoteCreated)
            ?: ServerFrame.Malformed
        "note_new" -> decode<SyncProtocol.NoteNew>(obj)?.let(ServerFrame::NoteNew)
            ?: ServerFrame.Malformed
        "note_updated" -> decode<SyncProtocol.NoteUpdated>(obj)?.let(ServerFrame::NoteUpdated)
            ?: ServerFrame.Malformed
        "note_deleted" -> decode<SyncProtocol.NoteDeleted>(obj)?.let(ServerFrame::NoteDeleted)
            ?: ServerFrame.Malformed
        "note_message_new" -> decode<SyncProtocol.NoteMessageNew>(obj)
            ?.let(ServerFrame::NoteMessageNew) ?: ServerFrame.Malformed
        "note_message_deleted" -> decode<SyncProtocol.NoteMessageDeleted>(obj)
            ?.let(ServerFrame::NoteMessageDeleted) ?: ServerFrame.Malformed
        "note_message_updated" -> decode<SyncProtocol.NoteMessageUpdated>(obj)
            ?.let(ServerFrame::NoteMessageUpdated) ?: ServerFrame.Malformed
        "note_message_saved" -> decode<SyncProtocol.NoteMessageSaved>(obj)
            ?.let(ServerFrame::NoteMessageSaved) ?: ServerFrame.Malformed
        "note_message_failed" -> decode<SyncProtocol.NoteMessageFailed>(obj)
            ?.let(ServerFrame::NoteMessageFailed) ?: ServerFrame.Malformed
        "note_message_ids" -> decode<SyncProtocol.NoteMessageIds>(obj)
            ?.let(ServerFrame::NoteMessageIds) ?: ServerFrame.Malformed
        else -> parseCallFrames(type, obj)
    }

    /**
     * The fifth part of [parse]: the live-call frames
     * (`incoming_call`, `call_state`, `dial_result`,
     * `end_call_result`), the round-66 typing frame (`typing`),
     * the round-69 presence frame (`presence`), the round-71
     * presence backfill (`presence_snapshot`), and the round-67
     * item-14 custom-category frame (`custom_categories`), plus
     * the round-72 scheduled frames (`scheduled_messages`,
     * `scheduled_message_new`, `scheduled_message_cancelled`)
     * and the display-settings frame (`display_settings`).
     * A well-formed message of an unknown type comes back as
     * [ServerFrame.Unknown], like in [parse].
     */
    private fun parseCallFrames(type: String, obj: JsonObject): ServerFrame = when (type) {
        "incoming_call" -> decode<SyncProtocol.IncomingCall>(obj)?.let(ServerFrame::IncomingCall)
            ?: ServerFrame.Malformed
        "call_state" -> decode<SyncProtocol.CallState>(obj)?.let(ServerFrame::CallState)
            ?: ServerFrame.Malformed
        "dial_result" -> decode<SyncProtocol.DialResult>(obj)?.let(ServerFrame::DialResult)
            ?: ServerFrame.Malformed
        "end_call_result" -> decode<SyncProtocol.EndCallResult>(obj)?.let(ServerFrame::EndCallResult)
            ?: ServerFrame.Malformed
        "typing" -> decode<SyncProtocol.Typing>(obj)?.let(ServerFrame::Typing)
            ?: ServerFrame.Malformed
        "presence" -> decode<SyncProtocol.Presence>(obj)?.let(ServerFrame::Presence)
            ?: ServerFrame.Malformed
        "presence_snapshot" -> decodePresenceSnapshot(obj) ?: ServerFrame.Malformed
        "direct_state" -> decode<SyncProtocol.DirectState>(obj)
            ?.let(ServerFrame::DirectState) ?: ServerFrame.Malformed
        "custom_categories" -> decode<SyncProtocol.CustomCategories>(obj)
            ?.let(ServerFrame::CustomCategories) ?: ServerFrame.Malformed
        // Relay Pro — a frame with no rules array is not a
        // snapshot: drop it whole and keep the last-known set
        // (the desktop's rule), never clear the mirror.
        "custom_filters" -> if (obj["rules"] is kotlinx.serialization.json.JsonArray) {
            decode<SyncProtocol.CustomFilters>(obj)
                ?.let(ServerFrame::CustomFilters) ?: ServerFrame.Malformed
        } else {
            ServerFrame.Unknown(type)
        }
        "category_mutes" -> decode<SyncProtocol.CategoryMutes>(obj)
            ?.let(ServerFrame::CategoryMutes) ?: ServerFrame.Malformed
        "scheduled_messages" -> decode<SyncProtocol.ScheduledMessages>(obj)
            ?.let(ServerFrame::ScheduledMessages) ?: ServerFrame.Malformed
        "scheduled_message_new" -> decode<SyncProtocol.ScheduledMessageNew>(obj)
            ?.let(ServerFrame::ScheduledMessageNew) ?: ServerFrame.Malformed
        "scheduled_message_cancelled" -> decode<SyncProtocol.ScheduledMessageCancelled>(obj)
            ?.let(ServerFrame::ScheduledMessageCancelled) ?: ServerFrame.Malformed
        "set_chat_background" -> decode<SyncProtocol.SetChatBackground>(obj)
            ?.let(ServerFrame::SetChatBackground) ?: ServerFrame.Malformed
        else -> parseSettingsFrames(type, obj)
    }

    /** Settings/profile/entitlement frames, split from [parseCallFrames]. */
    private fun parseSettingsFrames(type: String, obj: JsonObject): ServerFrame = when (type) {
        // Display-settings sync — a `preview_lines` outside
        // 1..2 is malformed (the desktop drops it the same way):
        // the hub only ever sends 1 or 2, so a value outside
        // the range means a corrupt frame, not a new choice.
        "encryption_settings" -> decode<SyncProtocol.EncryptionSettings>(obj)
            ?.let(ServerFrame::EncryptionSettings) ?: ServerFrame.Malformed
        "messaging_diagnostics" -> decode<SyncProtocol.MessagingDiagnostics>(obj)
            ?.takeIf { it.isValid() }
            ?.let(ServerFrame::MessagingDiagnostics) ?: ServerFrame.Malformed
        "display_settings" -> decode<SyncProtocol.DisplaySettings>(obj)
            ?.takeIf { it.previewLines in 1..2 }
            ?.let(ServerFrame::DisplaySettings) ?: ServerFrame.Malformed
        // Vault-PIN sync — the hub only ever sends a well-formed
        // gate state (verifier present exactly when enabled,
        // PBKDF2-HMAC-SHA512, 16-byte salt, 32-byte hash,
        // 210,000..4,000,000 iterations): a frame that fails
        // the DTO's own `isValid()` is malformed, never a gate
        // state to half-apply.
        "vault_pin" -> decode<SyncProtocol.VaultPin>(obj)
            ?.takeIf { it.isValid() }
            ?.let(ServerFrame::VaultPin) ?: ServerFrame.Malformed
        "license_entitlement" -> decode<SyncProtocol.LicenseEntitlement>(obj)
            ?.takeIf { it.isValid() }
            ?.let(ServerFrame::LicenseEntitlement) ?: ServerFrame.Malformed
        // Round 74 — profile sync: the hub only ever sends a
        // well-formed profile frame (the name is already capped
        // at 50 chars, the avatar at 8 KB decoded) — a frame
        // that fails the DTO's own `isValid()` is malformed,
        // not a new profile.
        "own_profile" -> decode<SyncProtocol.OwnProfile>(obj)
            ?.takeIf { it.isValid() }
            ?.let(ServerFrame::OwnProfile) ?: ServerFrame.Malformed
        "peer_profiles" -> decode<SyncProtocol.PeerProfiles>(obj)
            ?.takeIf { it.isValid() }
            ?.let(ServerFrame::PeerProfiles) ?: ServerFrame.Malformed
        else -> parseStickerFrames(type, obj)
    }

    /**
     * Sticker Round B — pack sync: the hub only ever sends a
     * well-formed snapshot / chunk (safe names, bounded counts
     * and sizes) — a frame that fails the DTO's own `isValid()`
     * is malformed, not a pack set to merge. Split out of
     * [parseCallFrames] to keep it under the complexity cap.
     */
    private fun parseStickerFrames(type: String, obj: JsonObject): ServerFrame = when (type) {
        "sticker_packs" -> decode<SyncProtocol.StickerPacks>(obj)
            ?.takeIf { it.isValid() }
            ?.let(ServerFrame::StickerPacks) ?: ServerFrame.Malformed
        "sticker_recents" -> decode<SyncProtocol.StickerRecents>(obj)
            ?.takeIf { it.isValid() }
            ?.let(ServerFrame::StickerRecents) ?: ServerFrame.Malformed
        "sticker_pack_file_chunk" -> decode<SyncProtocol.StickerPackFileChunk>(obj)
            ?.takeIf { it.isValid() }
            ?.let(ServerFrame::StickerPackFileChunk) ?: ServerFrame.Malformed
        "sticker_pack_file_error" -> decode<SyncProtocol.StickerPackFileError>(obj)
            ?.let(ServerFrame::StickerPackFileError) ?: ServerFrame.Malformed
        "sticker_pack_file_request" -> decode<SyncProtocol.StickerPackFileRequest>(obj)
            ?.let(ServerFrame::StickerPackFileRequest) ?: ServerFrame.Malformed
        "sticker_pack_upload_result" -> decode<SyncProtocol.StickerPackUploadResult>(obj)
            ?.let(ServerFrame::StickerPackUploadResult) ?: ServerFrame.Malformed
        else -> ServerFrame.Unknown(type)
    }

    /**
     * Round 71 — the `presence_snapshot` frame: the canonical
     * entries array first ([SyncProtocol.PresenceSnapshot]); the
     * `last_seen` object map second ([SyncProtocol
     * .PresenceSnapshotMap]) — the fallback shape the protocol
     * doc asks receivers to accept for robustness. Both
     * normalize to [ServerFrame.PresenceSnapshot], so the engine
     * never sees the difference. A frame matching neither shape
     * is null (the caller reports Malformed) — a corrupt frame
     * must not wipe the presence map.
     */
    private fun decodePresenceSnapshot(obj: JsonObject): ServerFrame.PresenceSnapshot? {
        decode<SyncProtocol.PresenceSnapshot>(obj)?.let { return ServerFrame.PresenceSnapshot(it) }
        return decode<SyncProtocol.PresenceSnapshotMap>(obj)?.let { map ->
            ServerFrame.PresenceSnapshot(
                SyncProtocol.PresenceSnapshot(
                    map.lastSeen.map { (id, seen) -> SyncedPresenceEntry(id, seen) },
                ),
            )
        }
    }

    private inline fun <reified T> decode(obj: JsonObject): T? =
        runCatching { SyncProtocol.json.decodeFromJsonElement<T>(obj) }.getOrNull()
}

/**
 * Client mode — encoders for the client→server frames the hub never
 * sends (so [SyncProtocol] has no encoder for them): the `type` field
 * is merged in at encode time, the same way [SyncProtocol] does it.
 * `hello`, `ping` and `pong` already have encoders in [SyncProtocol]
 * and are used directly. C2/C3 add their frames here
 * (`sync_request`, `send_message`, …).
 */
object ClientFrames {

    /** Encodes an `auth` message with its `type` field, ready to send. */
    fun encodeAuth(value: SyncProtocol.Auth): String = withType(value, "auth").toString()

    /**
     * Client mode C2 — encodes a `sync_request` (`full` or `new_only`,
     * with the stored cursor when this is a delta). A null cursor is
     * omitted, which the hub reads as `"0"` (first sync). Round 36
     * phase 2 — [sinceNoteMessageId] is the note cursor, same rule.
     *
     * Vault conversation sync — the tablet always declares
     * `supports_vault_conversations`: Vault conversations
     * mirror into this device's Vault behind the synced PIN,
     * exactly like Vault notes.
     */
    fun encodeSyncRequest(
        mode: String,
        sinceMessageId: String?,
        sinceNoteMessageId: String? = null,
    ): String =
        withType(
            SyncProtocol.SyncRequest(
                mode = mode,
                sinceMessageId = sinceMessageId,
                sinceNoteMessageId = sinceNoteMessageId,
                supportsVaultConversations = true,
            ),
            "sync_request",
        ).toString()

    /**
     * Client mode C2 — encodes a `messages_request`: one page of one
     * conversation, newest first below [beforeId] (`"0"` = newest
     * page), at most [limit] messages (the hub caps at 200).
     */
    fun encodeMessagesRequest(conversationId: String, beforeId: String?, limit: Int): String =
        withType(
            SyncProtocol.MessagesRequest(conversationId, beforeId, limit),
            "messages_request",
        ).toString()

    /** Client mode C3 — encodes a `send_message` (text send from a linked device). */
    fun encodeSendMessage(value: SyncProtocol.SendMessage): String =
        withType(value, "send_message").toString()

    /** Client mode C3 — encodes a `mark_read` (one conversation read). */
    fun encodeMarkRead(value: SyncProtocol.MarkRead): String =
        withType(value, "mark_read").toString()

    /** Encodes a `mark_unread` (one conversation unread — the mirror of [encodeMarkRead]). */
    fun encodeMarkUnread(value: SyncProtocol.MarkUnread): String =
        withType(value, "mark_unread").toString()

    /** Client mode C3 — encodes a `mark_all_read` (every conversation read, no payload). */
    fun encodeMarkAllRead(): String =
        withType(SyncProtocol.MarkAllRead, "mark_all_read").toString()

    /** Client mode C3 — encodes a `set_pin`. */
    fun encodeSetPin(value: SyncProtocol.SetPin): String =
        withType(value, "set_pin").toString()

    /** Client mode C3 — encodes a `set_archived`. */
    fun encodeSetArchived(value: SyncProtocol.SetArchived): String =
        withType(value, "set_archived").toString()

    /** Client mode C3 — encodes a `set_muted`. */
    fun encodeSetMuted(value: SyncProtocol.SetMuted): String =
        withType(value, "set_muted").toString()

    /**
     * Disappearing messages — encodes a
     * `set_disappearing_timer` (`timer_ms` `0` = off, always
     * present on the wire).
     */
    fun encodeSetDisappearingTimer(value: SyncProtocol.SetDisappearingTimer): String =
        withType(value, "set_disappearing_timer").toString()

    /**
     * Vault conversation sync — encodes a `set_vault`
     * (move a conversation into or out of the Vault on the
     * hub; both directions).
     */
    fun encodeSetVault(value: SyncProtocol.SetVault): String =
        withType(value, "set_vault").toString()

    /** Client mode C3 — encodes a `set_blocked`. */
    fun encodeSetBlocked(value: SyncProtocol.SetBlocked): String =
        withType(value, "set_blocked").toString()

    fun encodeLeaveGroup(value: SyncProtocol.LeaveGroup): String =
        withType(value, "leave_group").toString()

    fun encodeLeavePlainGroup(value: SyncProtocol.LeavePlainGroup): String =
        withType(value, "leave_plain_group").toString()

    /** Round 62 — encodes a `set_chat_color` (a null color clears). */
    fun encodeSetChatColor(value: SyncProtocol.SetChatColor): String =
        withType(value, "set_chat_color").toString()

    /** Round 72 — encodes a `set_chat_background` (image, colour, or clear). */
    fun encodeSetChatBackground(value: SyncProtocol.SetChatBackground): String =
        withType(value, "set_chat_background").toString()

    /** Client mode C3 — encodes a `set_reaction` (a null emoji removes the reaction). */
    fun encodeSetReaction(value: SyncProtocol.SetReaction): String =
        withType(value, "set_reaction").toString()

    /** Client mode C3 — encodes a `set_pinned_message` (a null message id unpins). */
    fun encodeSetPinnedMessage(value: SyncProtocol.SetPinnedMessage): String =
        withType(value, "set_pinned_message").toString()

    /** E2E edit/delete — encodes an `edit_message` (hub message id + new body). */
    fun encodeEditMessage(value: SyncProtocol.EditMessage): String =
        withType(value, "edit_message").toString()

    /** E2E edit/delete — encodes a `delete_message` (hub message id + scope). */
    fun encodeDeleteMessage(value: SyncProtocol.DeleteMessage): String =
        withType(value, "delete_message").toString()

    /** Encodes a `delete_messages` batch frame (grouped member leaders + scope). */
    fun encodeDeleteMessages(value: SyncProtocol.DeleteMessages): String =
        withType(value, "delete_messages").toString()

    /** HD-send recovery — encodes a `chunk_recovery_request` write-back. */
    fun encodeChunkRecoveryRequest(value: SyncProtocol.ChunkRecoveryRequest): String =
        withType(value, "chunk_recovery_request").toString()

    /** Encodes a `chunked_transfer_cancel` write-back. */
    fun encodeChunkedTransferCancel(
        value: SyncProtocol.ChunkedTransferCancel,
    ): String = withType(value, "chunked_transfer_cancel").toString()

    /** Client mode C3 — encodes a `create_conversation` (1:1 or group, with an optional name). */
    fun encodeCreateConversation(value: SyncProtocol.CreateConversation): String =
        withType(value, "create_conversation").toString()

    /** Client mode C3 — encodes a `schedule_message`. */
    fun encodeScheduleMessage(value: SyncProtocol.ScheduleMessage): String =
        withType(value, "schedule_message").toString()

    /** Relay Pro — encodes a `set_custom_filter_rules` (whole-set replace). */
    fun encodeSetCustomFilterRules(value: SyncProtocol.SetCustomFilterRules): String =
        withType(value, "set_custom_filter_rules").toString()

    /** Client mode C3 — encodes a `cancel_scheduled`. */
    fun encodeCancelScheduled(value: SyncProtocol.CancelScheduled): String =
        withType(value, "cancel_scheduled").toString()

    /**
     * Round 72 — encodes a `cancel_scheduled_by_id` (cancel a
     * phone-created schedule by the phone's row id — a mirrored
     * row has no client key to cancel by).
     */
    fun encodeCancelScheduledById(value: SyncProtocol.CancelScheduledById): String =
        withType(value, "cancel_scheduled_by_id").toString()

    /**
     * Messaging diagnostics — encodes a
     * `request_messaging_diagnostics` (fresh hub counts for
     * the thread header pill while a thread is open).
     */
    fun encodeRequestMessagingDiagnostics(): String =
        withType(
            SyncProtocol.RequestMessagingDiagnostics(),
            "request_messaging_diagnostics",
        ).toString()

    /** Client mode C4 — encodes a `contacts_request` (re-fetch the contact snapshot). */
    fun encodeContactsRequest(): String =
        withType(SyncProtocol.ContactsRequest, "contacts_request").toString()

    /** Client mode C4 — encodes an `avatar_request` (one contact photo, by normalized number). */
    fun encodeAvatarRequest(value: SyncProtocol.AvatarRequest): String =
        withType(value, "avatar_request").toString()

    /** Client mode C5 — encodes an `attachment_request` (one attachment's bytes, by id + message). */
    fun encodeAttachmentRequest(value: SyncProtocol.AttachmentRequest): String =
        withType(value, "attachment_request").toString()

    /** Client mode — tablet calls: encodes a `dial_request` (place a cellular call on the hub). */
    fun encodeDialRequest(value: SyncProtocol.DialRequest): String =
        withType(value, "dial_request").toString()

    /** Client mode — tablet calls: encodes an `end_call_request` (end the current call on the hub). */
    fun encodeEndCallRequest(): String =
        withType(SyncProtocol.EndCallRequest, "end_call_request").toString()

    /** Round 71 — encodes a `send_typing` (this linked device's user is typing in a thread). */
    fun encodeSendTyping(value: SyncProtocol.SendTyping): String =
        withType(value, "send_typing").toString()

    /**
     * Round 72 — encodes a `send_presence` (this linked device's
     * user is viewing a thread). The shape mirrors
     * `send_typing`, plus the sender's time `t` (epoch millis,
     * informational only — the phone forwards immediately and
     * the receiver expires on its own clock).
     */
    fun encodeSendPresence(value: SyncProtocol.SendPresence): String =
        withType(value, "send_presence").toString()

    /**
     * Round 72 — encodes a `rename_conversation` (this linked
     * device's user renamed a group). The shape is the
     * desktop's, unchanged: hub conversation id as a decimal
     * string + `custom_name` (null / absent clears the name).
     */
    fun encodeRenameConversation(value: SyncProtocol.RenameConversation): String =
        withType(value, "rename_conversation").toString()

    /**
     * Round 71 item 3 — encodes a `send_read_receipt` (a linked
     * device asks the hub to send the 1:1 read receipt for the
     * thread it just marked read). The shape is the desktop's,
     * unchanged: hub conversation id as a decimal string +
     * `read_up_to` watermark in epoch millis.
     */
    fun encodeSendReadReceipt(value: SyncProtocol.SendReadReceipt): String =
        withType(value, "send_read_receipt").toString()

    /**
     * Gap 4c — encodes a `send_group_read_receipt` (a linked
     * device asks the hub to send the GROUP read receipt for
     * the thread it just marked read). The mirror of
     * [encodeSendReadReceipt]: hub conversation id as a decimal
     * string + `read_up_to` watermark in epoch millis. The hub
     * gates it (its own toggle, group only, live E2E session)
     * and sends the 0x08 group frame; a gated frame is dropped
     * silently, so the sender is fire-and-forget.
     */
    fun encodeSendGroupReadReceipt(value: SyncProtocol.SendGroupReadReceipt): String =
        withType(value, "send_group_read_receipt").toString()

    /**
     * Gap 8 — encodes a `set_e2e_verified` (a linked device marks
     * — or unmarks — one peer verified on the hub). The shape is
     * the phone's own: the peer's normalized address + the flag
     * (REQUIRED — a missing flag is malformed, never a silent
     * unverify). The hub answers `action_result` (the address
     * echoed); the collector's re-send of the full safety-number
     * set is the confirmation.
     */
    fun encodeSetE2eVerified(value: SyncProtocol.SetE2eVerified): String =
        withType(value, "set_e2e_verified").toString()

    /**
     * Gap 8 — encodes a `retry_e2e_probe` (a linked device asks
     * the hub to retry the key exchange with one peer). The
     * shape is the phone's own: the peer's normalized address +
     * the method (`"standard"` = data SMS, `"alternate"` = one
     * `RLYH:` text; absent means `"standard"` — the encoder
     * drops a null, `encodeDefaults = false`). The hub answers
     * `action_result` (the address echoed): `ok: true` when the
     * probe went out (possibly with `budget_exhausted: true`),
     * `ok: false` with a code per refusal.
     */
    fun encodeRetryE2eProbe(value: SyncProtocol.RetryE2eProbe): String =
        withType(value, "retry_e2e_probe").toString()

    /**
     * Direct-state sync — encodes a `direct_retry` (a linked
     * device's manual Retry connection tap for one encrypted
     * 1:1 conversation). The hub runs its own manual retry
     * path and answers `action_result` (action `direct_retry`,
     * conversation id + address echoed); the resulting state
     * follows as `direct_state` frames. An older hub answers
     * `error` (unknown message type) and keeps the
     * connection — the retry simply does not happen.
     */
    fun encodeDirectRetry(value: SyncProtocol.DirectRetry): String =
        withType(value, "direct_retry").toString()

    /**
     * Display-settings sync — encodes a `set_display_setting`
     * (a linked device sets one display value on the hub). The
     * shape is the phone's own: the setting key + the value (a
     * boolean for the two toggles, 1 or 2 for `preview_lines`).
     * The hub answers `action_result`: `ok: true` when applied,
     * `ok: false` with code `unknown_setting` for a key it does
     * not know.
     */
    fun encodeSetDisplaySetting(value: SyncProtocol.SetDisplaySetting): String =
        withType(value, "set_display_setting").toString()

    /** Encodes a `set_category_muted` (built-in wire name or `custom:<id>`). */
    fun encodeSetCategoryMuted(value: SyncProtocol.SetCategoryMuted): String =
        withType(value, "set_category_muted").toString()

    /**
     * Round 74 — profile sync: encodes a `set_profile` (a
     * linked device edits the hub's OWN profile). The shape is
     * the phone's own: the display name (≤ 50 chars) + the
     * avatar tri-state — the 96 px thumbnail as base64 to set
     * it, `clear_avatar: true` to remove it, or neither to
     * leave it unchanged (the flag is omitted when false).
     * The hub answers `action_result`: `ok: true`
     * when applied; the re-sent `own_profile` frame is the
     * confirmation.
     */
    fun encodeSetProfile(value: SyncProtocol.SetProfile): String =
        withType(value, "set_profile").toString()

    /**
     * Sticker Round B — encodes a `sticker_pack_file_request`
     * (one pack file the tablet is missing). The hub answers
     * with `sticker_pack_file_chunk` frames or one
     * `sticker_pack_file_error`.
     */
    fun encodeStickerPackFileRequest(value: SyncProtocol.StickerPackFileRequest): String =
        withType(value, "sticker_pack_file_request").toString()

    /**
     * Tablet pack upload — encodes a `sticker_pack_upload`
     * (announces a locally installed pack to the hub). The hub
     * pulls the files it needs or answers
     * `sticker_pack_upload_result` at once.
     */
    fun encodeStickerPackUpload(value: SyncProtocol.StickerPackUpload): String =
        withType(value, "sticker_pack_upload").toString()

    /**
     * Tablet pack upload — encodes a `sticker_pack_file_chunk`
     * (one slice of an announced pack's file, answering the
     * hub's pull; the Round B chunk frame, reversed).
     */
    fun encodeStickerPackFileChunk(value: SyncProtocol.StickerPackFileChunk): String =
        withType(value, "sticker_pack_file_chunk").toString()

    /**
     * Tablet pack upload — encodes a `sticker_pack_file_error`
     * (an announced pack's file could not be served; the hub
     * aborts the upload).
     */
    fun encodeStickerPackFileError(value: SyncProtocol.StickerPackFileError): String =
        withType(value, "sticker_pack_file_error").toString()

    /** Tablet pack upload — encodes a `rename_sticker_pack` write-back. */
    fun encodeRenameStickerPack(value: SyncProtocol.RenameStickerPack): String =
        withType(value, "rename_sticker_pack").toString()

    /** Tablet pack upload — encodes a `remove_sticker_pack` write-back. */
    fun encodeRemoveStickerPack(value: SyncProtocol.RemoveStickerPack): String =
        withType(value, "remove_sticker_pack").toString()

    /** Tablet pack upload — encodes a `reorder_sticker_packs` write-back. */
    fun encodeReorderStickerPacks(value: SyncProtocol.ReorderStickerPacks): String =
        withType(value, "reorder_sticker_packs").toString()

    /** Encodes a `set_active_sticker_packs` write-back. */
    fun encodeSetActiveStickerPacks(
        value: SyncProtocol.SetActiveStickerPacks,
    ): String = withType(value, "set_active_sticker_packs").toString()

    /** Encodes a `set_sticker_recents` write-back. */
    fun encodeSetStickerRecents(
        value: SyncProtocol.SetStickerRecents,
    ): String = withType(value, "set_sticker_recents").toString()

    /** Client mode C5 — encodes an `attachment_upload_start` (begin an upload). */
    fun encodeAttachmentUploadStart(value: SyncProtocol.AttachmentUploadStart): String =
        withType(value, "attachment_upload_start").toString()

    /** Client mode C5 — encodes an `attachment_upload_chunk` (one streamed upload chunk). */
    fun encodeAttachmentUploadChunk(value: SyncProtocol.AttachmentUploadChunk): String =
        withType(value, "attachment_upload_chunk").toString()

    // -- Round 36 phase 2: notes sync ----------------------------------

    /** Encodes a `create_note` (the client UUID dedup key + the title). */
    fun encodeCreateNote(value: SyncProtocol.CreateNote): String =
        withType(value, "create_note").toString()

    /** Encodes a `save_note_message` (one entry, with its upload references). */
    fun encodeSaveNoteMessage(value: SyncProtocol.SaveNoteMessage): String =
        withType(value, "save_note_message").toString()

    /** Encodes an `edit_note_message` (an entry's new text). */
    fun encodeEditNoteMessage(value: SyncProtocol.EditNoteMessage): String =
        withType(value, "edit_note_message").toString()

    /** Encodes a `rename_note`. */
    fun encodeRenameNote(value: SyncProtocol.RenameNote): String =
        withType(value, "rename_note").toString()

    /** Encodes a `delete_note`. */
    fun encodeDeleteNote(value: SyncProtocol.DeleteNote): String =
        withType(value, "delete_note").toString()

    /** Encodes a `delete_note_message`. */
    fun encodeDeleteNoteMessage(value: SyncProtocol.DeleteNoteMessage): String =
        withType(value, "delete_note_message").toString()

    /** Encodes a `set_note_pin`. */
    fun encodeSetNotePin(value: SyncProtocol.SetNotePin): String =
        withType(value, "set_note_pin").toString()

    /** Round 63 — encodes a `set_note_pinned_message` (a null message id unpins). */
    fun encodeSetNotePinnedMessage(value: SyncProtocol.SetNotePinnedMessage): String =
        withType(value, "set_note_pinned_message").toString()

    /** Encodes a `set_note_archived`. */
    fun encodeSetNoteArchived(value: SyncProtocol.SetNoteArchived): String =
        withType(value, "set_note_archived").toString()

    /** Encodes a `set_note_vault`. */
    fun encodeSetNoteVault(value: SyncProtocol.SetNoteVault): String =
        withType(value, "set_note_vault").toString()

    /** Encodes a `set_note_category`. */
    fun encodeSetNoteCategory(value: SyncProtocol.SetNoteCategory): String =
        withType(value, "set_note_category").toString()

    /** Encodes a `set_note_color`. */
    fun encodeSetNoteColor(value: SyncProtocol.SetNoteColor): String =
        withType(value, "set_note_color").toString()

    /** Encodes a `note_messages_request` (one page of one note's entries). */
    fun encodeNoteMessagesRequest(value: SyncProtocol.NoteMessagesRequest): String =
        withType(value, "note_messages_request").toString()

    private inline fun <reified T> withType(value: T, type: String): JsonObject {
        val obj = SyncProtocol.json.encodeToJsonElement(serializer(), value).jsonObject
        return JsonObject(obj + ("type" to JsonPrimitive(type)))
    }
}
