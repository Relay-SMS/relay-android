/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer

/**
 * Slice 1 wire protocol — the JSON messages of SYNC_PROTOCOL.md, nothing
 * more. This file is standalone: it imports no app code, so the sync
 * layer can be lifted out of this codebase as-is (see the glue-points
 * section at the end of SYNC_PROTOCOL.md).
 *
 * Every message is a JSON object with a `type` field. The client speaks
 * first (`hello`), the server answers with a `challenge`, the client
 * proves it holds the linked device's private key (`auth`), and the
 * server answers `auth_ok` (or `auth_failed` and closes the socket).
 * After auth, the client sends `ping` every 30 s and the server answers
 * `pong`; a client silent for more than 90 s is dropped.
 *
 * Slice 2 adds the sync types below (`sync_request` … `sync_error`) in
 * the same envelope; the protocol version stays 1.
 *
 * Slice 3 adds the send + write-back types (`send_message` …
 * `action_result`) in the same envelope; the protocol version stays 1.
 *
 * Slice 4 adds the attachment-byte types (`attachment_request` …
 * `attachment_upload_error`) in the same envelope, and extends
 * `send_message` with an optional `attachments` array; the protocol
 * version stays 1.
 *
 * Phase 2 adds the scheduled-send types (`schedule_message`,
 * `message_scheduled`) in the same envelope; failures reuse
 * `message_failed`. The protocol version stays 1.
 *
 * Phase 2 also adds the scheduled-cancel types (`cancel_scheduled`,
 * `schedule_cancelled`) in the same envelope; failures reuse
 * `message_failed` with an empty `conversation_id` (a cancel
 * carries no conversation — the desktop matches by
 * `client_message_id`). The protocol version stays 1.
 *
 * Round 71 adds the scheduled-listing types (`scheduled_messages`,
 * `cancel_scheduled_by_id`) in the same envelope: the phone sends
 * its pending schedules after every snapshot, and the desktop
 * cancels a phone-created schedule by the phone's row id. The ack
 * reuses `schedule_cancelled`, matched by `message_id` when
 * present (else by `client_message_id`, as before); failures reuse
 * `message_failed` with an empty `client_message_id` (a cancel by
 * row id carries no client key — the desktop matches by its
 * outstanding request, via the `message_id` the failure carries)
 * and an empty `conversation_id`. The protocol version stays 1.
 *
 * Round 72 adds the live scheduled-message types
 * (`scheduled_message_new`, `scheduled_message_cancelled`) in the
 * same envelope: the phone broadcasts a `scheduled_message_new`
 * when it creates a schedule and a `scheduled_message_cancelled`
 * when one is cancelled or deleted, so a linked device learns the
 * change without waiting for the next (re)connect — the
 * `scheduled_messages` snapshot stays as the reconciler, and the
 * tablet mirrors the snapshot into its own scheduled table (see
 * SYNC_PROTOCOL.md). Only phone-created schedules cross live,
 * the same set the snapshot lists; a `scheduled_message_new`
 * carries no `has_attachments` flag (the snapshot corrects that
 * on the next connect). A session may receive both the
 * `schedule_cancelled` ack and the broadcast for its own cancel
 * — both mean "gone", and the receiver removes the entry either
 * way. The protocol version stays 1.
 *
 * Slice 5 adds the contact-sync types (`contacts_request` …
 * `contacts_error`) in the same envelope, plus one optional field
 * on `sync_started` (`total_contacts`); avatars travel through the
 * Slice 4 chunk frames under the `avatar:<number>` id, with their
 * own request type (`avatar_request`). The protocol version stays 1.
 *
 * Create conversation adds the desktop's new-conversation types
 * (`create_conversation`, `conversation_created`) in the same
 * envelope; failures reuse `action_result`. The protocol version
 * stays 1.
 *
 * Round 3 adds the contact-photo type (`set_contact_photo`) in the
 * same envelope; the answer reuses `action_result` (with the
 * address echoed, so the desktop attributes the reply to one pick).
 * The protocol version stays 1.
 *
 * Live calls add the call-signaling types (`incoming_call`,
 * `call_state`, `dial_request`, `dial_result`) in the same
 * envelope; the audio itself travels over Bluetooth HFP on the
 * desktop side — these frames are signaling + dial only. The
 * protocol version stays 1.
 *
 * Category mutes add the mute-sync types (`category_mutes`,
 * `set_category_muted`) in the same envelope, plus one optional
 * field on `action_result` (`category`, the echo for
 * `set_category_muted`). The protocol version stays 1.
 *
 * Round 42 adds the E2E safety-number + notice types
 * (`e2e_safety_numbers`, `e2e_notices`, `set_e2e_verified`,
 * `retry_e2e_probe`) in the same envelope; the answers reuse
 * `action_result` (with the address echoed, like
 * `set_contact_photo`). The protocol version stays 1.
 *
 * Round 57 adds the maps-provider sync types (`maps_provider`,
 * `set_maps_provider`) in the same envelope — the first synced
 * setting with a last-write-wins rule (SYNC_PROTOCOL.md, "Maps
 * provider sync"): each side carries its value plus a write
 * marker (`updated_at`), the phone wins on first sync and on a
 * tie, and a stale write is refused with `action_result`
 * `ok: false` code `stale`. The protocol version stays 1.
 *
 * Round 66 adds the typing-indicator type (`typing`) in the same
 * envelope: the hub forwards peer typing state to linked devices
 * (display only — a linked device never sends typing). The
 * protocol version stays 1.
 *
 * Round 67 item 14 adds the custom-category sync type
 * (`custom_categories`) in the same envelope: the hub sends its
 * full custom-category state — every custom category in the
 * user's order plus every explicitly assigned conversation's
 * effective membership — after every snapshot and on every change.
 * A linked device writes one conversation's whole explicit set
 * back with `set_conversation_categories` (answered with
 * `action_result`); the applied set then re-broadcasts in the
 * next `custom_categories` to every session. The protocol
 * version stays 1.
 *
 * Round 69 adds the presence type (`presence`) in the same
 * envelope: the hub forwards peer presence state to linked
 * devices (display only — the send side is the round-72
 * `send_presence` request below), the mirror of the round-66
 * `typing` forward. The protocol version stays 1.
 *
 * Round 69 also adds the read-receipt request type
 * (`send_read_receipt`) in the same envelope: a linked device
 * asks the hub to send a 1:1 read receipt (the 0x07 data SMS)
 * for a conversation it just marked read. The phone gates it
 * (its own read-receipts toggle, 1:1 only, live E2E session)
 * and answers nothing — a gated frame is dropped silently.
 * The protocol version stays 1.
 *
 * Round 70 adds the typing request type (`send_typing`) in the
 * same envelope: a linked device asks the hub to forward its
 * user's typing state to the peer (the 0x04 data SMS for 1:1,
 * the 0x05 group frame for a group) — the mirror of the
 * round-66 `typing` forward, which only ever carried the hub
 * phone's own typing to linked devices. The phone gates it
 * (its own typing-indicators toggle, live E2E session — group
 * state for groups) and answers nothing — a gated frame is
 * dropped silently. The protocol version stays 1.
 *
 * Round 71 adds the presence backfill type
 * (`presence_snapshot`) in the same envelope: the hub sends its
 * full per-conversation last-seen map after every snapshot, on
 * every (re)connect, so a linked device that missed the
 * fire-and-forget `presence` heartbeats still learns the current
 * values. The receiver replaces its presence map wholesale and
 * uses the snapshot's timestamps verbatim (never re-stamped).
 * The protocol version stays 1.
 *
 * Round 72 adds the presence request type (`send_presence`) in
 * the same envelope: a linked device asks the hub to forward
 * its user's viewing state to the peer (the 0x06 data SMS) —
 * the mirror of the round-70 `send_typing` request, and of the
 * round-69 `presence` forward, which only ever carried the hub
 * phone's own viewing to linked devices. The phone gates it
 * (its own presence-indicators toggle, 1:1 only, live E2E
 * session) and answers nothing — a gated frame is dropped
 * silently. The protocol version stays 1. Round 73 extends
 * it to groups (the 0x0C group frame) — the "1:1 only" gate is
 * gone — and adds the group read-receipt request type
 * (`send_group_read_receipt`, the 0x08 group frame, the mirror
 * of `send_read_receipt` for groups) plus the Encryption-settings
 * snapshot (`encryption_settings`, hub → client) and its
 * write-back (`set_encryption_setting`, answered with
 * `action_result`). The protocol version stays 1.
 *
 * The display-settings sync adds the display-settings snapshot
 * (`display_settings`, hub → client) and its write-back
 * (`set_display_setting`, answered with `action_result`) — the
 * mirror of the Encryption-settings pair: the phone's three
 * conversation-list display choices (show avatars, show
 * categories, preview lines) after every snapshot and whenever
 * any of them changes on the phone. The protocol version stays 1.
 *
 * The vault-PIN sync adds the vault-PIN snapshot
 * (`vault_pin`, hub → client only, no write-back): whether the
 * phone's Vault PIN gate is on and, when it is, the salted
 * PBKDF2 verifier material a linked device checks the same PIN
 * against — never the PIN itself. Sent after every snapshot
 * (right after `display_settings`) and whenever the PIN is set,
 * changed, or disabled on the phone. The protocol version
 * stays 1.
 *
 * Round 74 adds the profile sync in the same envelope: the
 * phone's own profile (`own_profile`, hub → client) and the
 * peer profiles it holds (`peer_profiles`, hub → client),
 * each sent after every snapshot and whenever they change on
 * the phone, plus the write-back (`set_profile`, answered
 * with `action_result`) by which a linked device edits the
 * phone's own profile. The phone is the source of truth; the
 * collector's re-send of the full frames is the confirmation.
 * The protocol version stays 1.
 *
 * Round 72 adds the chat-background type
 * (`set_chat_background`) in the same envelope: a linked
 * device sets a conversation's background on the hub (image,
 * solid colour, or clear), the hub applies it and forwards it
 * to every other linked device, and the hub sends one frame
 * per conversation with a non-default background after every
 * snapshot, so a reconnecting device picks the current
 * backgrounds up. The hub answers with `action_result`
 * (`action: "set_chat_background"`). The protocol version
 * stays 1.
 *
 * Round 69 item 12 adds the read-receipt field (`read_at`) in
 * the same envelope: an optional epoch-millis field on
 * `SyncedMessage` (messages_batch / message_new) and on the
 * partial `MessageUpdated`, carrying the peer's first-read time
 * for an outgoing message — never rewritten, omitted while
 * unread. The protocol version stays 1.
 *
 * Sticker Round B adds the sticker-pack sync types
 * (`sticker_packs`, `sticker_pack_file_request`,
 * `sticker_pack_file_chunk`, `sticker_pack_file_error`) in the
 * same envelope: the hub sends its full custom-pack set
 * (metadata only) after every snapshot and on any phone-side
 * pack change, a linked device requests the pack files it is
 * missing one by one, and the hub answers with 64 KiB chunks
 * (the `attachment_chunk` shape) or one error frame. A pack
 * sticker send is an upload entry carrying the
 * `sticker_emoji` / `sticker_pack_id` / `sticker_file`
 * markers next to its `upload_index` (see [SendAttachment]).
 * The protocol version stays 1.
 *
 * Tablet pack upload adds the reverse direction in the same
 * envelope: a linked device announces a locally installed
 * pack (`sticker_pack_upload`), the hub pulls the files it
 * needs with the same `sticker_pack_file_request` frame (now
 * hub → client) and the device answers with the same
 * `sticker_pack_file_chunk` / `sticker_pack_file_error`
 * frames (now client → hub), and the hub confirms with
 * `sticker_pack_upload_result`. Rename / remove / reorder
 * write back as `rename_sticker_pack` /
 * `remove_sticker_pack` / `reorder_sticker_packs`, answered
 * with `action_result` (the pack id echoed in `pack_id`), and
 * the snapshot gains the hub's display `order`. The hub stays
 * the source of truth: every applied change re-broadcasts in
 * the next `sticker_packs` snapshot to all linked devices.
 * The protocol version stays 1.
 *
 * Sticker recents sync adds `sticker_recents` (hub → client)
 * and `set_sticker_recents` (client → hub) in the same
 * envelope: the Recently used sticker row, full list plus a
 * last-write marker, newest write wins and the hub wins a
 * tie — so tablet and desktop show the phone's row, and a
 * sticker sent from any linked device updates every row.
 * The protocol version stays 1.
 *
 * Disappearing-messages sync adds the write-back type
 * (`set_disappearing_timer`, answered with `action_result`)
 * in the same envelope, plus one optional field on the
 * conversation DTO (`disappearing_timer_ms`, `0` / absent =
 * off — see [SyncedConversation]): a linked device picks a
 * timer, the hub runs the phone UI's own path (an encrypted
 * change dispatches to the peer / every group member first;
 * a not-encrypted change is local-only on the hub), and the
 * applied timer rides back to every session on
 * `conversation_updated`. The protocol version stays 1.
 */
object SyncProtocol {

    /** Fixed LAN port from the spec — discovery and the server agree on it. */
    const val PORT = 47831

    /** mDNS service type from the spec. */
    const val SERVICE_TYPE = "_relay._tcp."

    /**
     * The hub name when the device model is unknown: the fallback
     * [LinkedDeviceStore.hubDisplayName] returns, and the name
     * clients saw before hub names became the device model.
     */
    const val HUB_NAME = "Relay"

    /** Protocol version carried in `hello` and in the mDNS TXT record. */
    const val PROTOCOL_VERSION = 1

    /** A socket that has not completed auth within this long is closed. */
    const val AUTH_TIMEOUT_MS = 10_000L

    /** The client pings this often; the server drops clients silent longer than [SILENCE_LIMIT_MS]. */
    const val PING_INTERVAL_MS = 30_000L
    const val SILENCE_LIMIT_MS = 90_000L

    /** How often the server sweeps for silent clients. */
    const val SILENCE_CHECK_MS = 30_000L

    /** Challenge, key and signature sizes from the spec. */
    const val CHALLENGE_BYTES = 32
    const val PUBLIC_KEY_BYTES = 32
    const val SIGNATURE_BYTES = 64

    /** TLS 1.2 minimum, per the spec. */
    val TLS_PROTOCOLS = listOf("TLSv1.2", "TLSv1.3")

    /** Slice 3 — the largest `send_message` body the server accepts, in UTF-8 bytes. */
    const val MAX_SEND_BODY_BYTES = 64 * 1024

    /**
     * Round 3 — the largest `set_contact_photo` photo the server
     * accepts, in decoded bytes. A 512 px JPEG is tens of KB; the
     * cap guards against an abusive frame, not a real photo.
     */
    const val MAX_CONTACT_PHOTO_BYTES = 512 * 1024

    /** Slice 4 — one attachment chunk carries this many raw bytes (~87 KB as base64url in JSON). */
    const val ATTACHMENT_CHUNK_BYTES = 64 * 1024

    /**
     * Slice 4 — the phone refuses a download whose stored size exceeds
     * this. A guard against a corrupt row claiming gigabytes, not a
     * limit anyone should hit (real MMS parts are far smaller).
     */
    const val MAX_ATTACHMENT_DOWNLOAD_BYTES = 25L * 1024 * 1024

    /**
     * Round 36 phase 2 — the largest `attachment_upload_start`
     * with `kind: "note"` the phone accepts, in decoded bytes.
     * Notes store originals (unlike MMS, which is capped at the
     * 280 KB carrier payload), so the note cap matches the
     * download cap and the note thread's own staging cap (25 MB)
     * instead. An upload without `kind` keeps the MMS cap.
     */
    const val MAX_NOTE_ATTACHMENT_UPLOAD_BYTES = 25L * 1024 * 1024

    /**
     * Round 36 phase 2 — the prefix on a note attachment's
     * download ids: `attachment_id` and `message_id` of an
     * `attachment_request` for a note attachment are
     * `"note:<hub id>"` (hub note-attachment ids and MMS
     * attachment ids are independent autoincrement sequences, so
     * a bare id is ambiguous across the two tables). Chunk frames
     * echo the prefixed id, so the client routes them back to the
     * note download. Mirrors the `avatar:<number>` convention.
     */
    const val NOTE_ATTACHMENT_ID_PREFIX = "note:"

    /**
     * Round 36 phase 2 — the `kind` value on an
     * `attachment_upload_start` for a note attachment. A note
     * upload is capped at [MAX_NOTE_ATTACHMENT_UPLOAD_BYTES];
     * an upload without `kind` keeps the MMS cap.
     */
    const val UPLOAD_KIND_NOTE = "note"

    /**
     * Sticker Round B — the phone refuses to stream a pack file
     * larger than this, and a linked device refuses to assemble
     * one. A pack sticker is capped at 300 KB at import, so this
     * is headroom against a corrupt pack dir, not a limit anyone
     * should hit.
     */
    const val MAX_STICKER_PACK_FILE_BYTES = 4L * 1024 * 1024

    /** Sticker Round B — the most packs one `sticker_packs` frame may list. */
    const val MAX_SYNCED_STICKER_PACKS = 512

    /** Sticker Round B — the most stickers one synced pack may list (the import cap). */
    const val MAX_SYNCED_STICKERS_PER_PACK = 200

    /** Sticker Round B — the longest synced pack title a receiver accepts. */
    const val MAX_SYNCED_STICKER_PACK_TITLE_CHARS = 200

    /** Sticker recents sync — the most entries one recents frame may list (the row cap). */
    const val MAX_SYNCED_STICKER_RECENTS = 16

    /**
     * Tablet pack upload — the largest whole pack a linked
     * device may announce (200 stickers x 300 KB, with
     * headroom — the desktop's whole-pack download cap). The
     * hub refuses an announcement claiming more, so it never
     * buffers unbounded upload bytes.
     */
    const val MAX_SYNCED_STICKER_PACK_BYTES = 64L * 1024 * 1024

    /** Sticker Round B — the sticker file extensions a synced pack may carry (the import set). */
    val STICKER_FILE_EXTENSIONS: Set<String> = setOf("webp", "png", "tgs", "jpg", "jpeg", "gif")

    /** A Telegram sticker-set name's exact shape (case-sensitive). */
    private val TELEGRAM_SET_NAME = Regex("[A-Za-z0-9_]{1,64}")

    /** A Relay catalog slug's exact shape (see [SyncedStickerPack.validRelayCatalogSlug]). */
    private val RELAY_CATALOG_SLUG = Regex("[a-z0-9][a-z0-9-]{0,63}")

    /** Sticker Round B — one 64 KiB chunk as unpadded base64url, in chars (with slack). */
    const val MAX_CHUNK_BASE64URL_CHARS = 90_000

    /** Lenient JSON: unknown fields are ignored, so a newer client stays readable. */
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    /** Client → server, first message on a new socket. */
    @Serializable
    data class Hello(
        @SerialName("protocol") val protocol: Int,
        @SerialName("device_id") val deviceId: String,
        @SerialName("kind") val kind: String,
        @SerialName("name") val name: String,
    )

    /** Server → client: 32 random bytes, base64url, to be signed. */
    @Serializable
    data class Challenge(
        @SerialName("challenge") val challenge: String,
    )

    /** Client → server: Ed25519 signature over the raw challenge bytes, base64url. */
    @Serializable
    data class Auth(
        @SerialName("device_id") val deviceId: String,
        @SerialName("signature") val signature: String,
    )

    /** Server → client: auth succeeded. */
    @Serializable
    data class AuthOk(
        @SerialName("hub_id") val hubId: String,
        @SerialName("hub_name") val hubName: String,
    )

    /** Server → client: auth failed; the socket is closed after this. */
    @Serializable
    data class AuthFailed(
        @SerialName("reason") val reason: String,
    ) {
        companion object {
            const val UNKNOWN_DEVICE = "unknown_device"
            const val BAD_SIGNATURE = "bad_signature"
            const val REVOKED = "revoked"
            const val PROTOCOL = "protocol"
        }
    }

    /** Either way: heartbeat. `pong` echoes the `t` it received. */
    @Serializable
    data class Ping(
        @SerialName("t") val t: Long,
    )

    /** Either way: free-form error. Never carries secrets. */
    @Serializable
    data class Error(
        @SerialName("message") val message: String,
    )

    // -- Slice 2: sync types (SYNC_PROTOCOL.md, §3) --------------------

    /**
     * Client → server: starts (or restarts) a sync after auth.
     * [sinceMessageId] is the desktop's stored global cursor (max
     * message id it has stored), or `"0"` / omitted on a first sync;
     * ignored for [NEW_ONLY] (the cursor is set to "now").
     * [sinceNoteMessageId] is the same cursor for note messages
     * (round 36 phase 2): the note LIST always streams in full, but
     * the per-note message pages page on this cursor.
     *
     * Vault conversation sync — [supportsVaultConversations]
     * declares that this client can hold Vault conversations
     * behind its own Vault PIN gate (the tablet and current
     * desktop send `true`). Absent / `false` (an older client)
     * keeps the pre-vault-sync behaviour exactly: Vault
     * conversations are excluded from the snapshot, the live
     * updates and the message stream/pages, totals and the
     * cursor do not count them, and any frame addressing one
     * answers `unknown_conversation` — except `set_vault`
     * move-in, which stays available so an older desktop can
     * still move a conversation into the Vault (it then
     * disappears for that session via `conversation_deleted`).
     * A declaring session receives Vault conversations flagged
     * `in_vault: true` with their messages and may address them
     * in actions, including `set_vault` move-out. The flag is
     * per session and is read from every `sync_request`; until
     * the first one arrives the session is treated as
     * non-declaring, so the live collectors that start at auth
     * can never push Vault content to a client that has not
     * declared support.
     */
    @Serializable
    data class SyncRequest(
        @SerialName("mode") val mode: String,
        @SerialName("since_message_id") val sinceMessageId: String? = null,
        @SerialName("since_note_message_id") val sinceNoteMessageId: String? = null,
        @SerialName("supports_vault_conversations")
        val supportsVaultConversations: Boolean = false,
    ) {
        companion object {
            /** The entire message history comes over. */
            const val FULL = "full"

            /** Only new messages from now on arrive (the list still syncs). */
            const val NEW_ONLY = "new_only"
        }
    }

    /**
     * Client → server: targeted fetch — gap-fill after a dropped
     * connection, repair of one conversation, or on-demand fetch.
     * [beforeId] fetches messages with id strictly below it, newest
     * first (`"0"` / omitted = newest); [limit] is capped at 200 by
     * the server.
     */
    @Serializable
    data class MessagesRequest(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("before_id") val beforeId: String? = null,
        @SerialName("limit") val limit: Int? = null,
    )

    /**
     * Server → client: first reply to `sync_request` — totals +
     * cursor. [hubIsDefaultSms] tells the desktop whether the hub app
     * is the phone's default SMS app: when it is not, new messages
     * only reach the mirror on app open or the periodic import, so
     * the desktop warns that live sync will lag. [hubTunnelIp] is
     * the phone's tunnel IPv4 address, when a VPN tunnel is the
     * phone's active network — the address the desktop dials to
     * reach the phone through the tunnel; absent (null) means no
     * tunnel path right now, and the desktop keeps dialing the LAN
     * address (and keeps any tunnel address it stored earlier — the
     * tunnel may come back with the same address).
     *
     * Slice 5 — [totalContacts] is the contact snapshot size (the
     * `contacts` batches that follow `sync_started` carry that many
     * contacts). Optional, default 0: 0 means "no contacts synced"
     * (none on the phone, or the contacts read failed — the failure
     * itself rides as `contacts_error`, never as `sync_error`, so
     * message sync proceeds regardless).
     *
     * Round 36 phase 2 — [cursorNoteMessageId] is the note cursor
     * (the max note-message id on the phone when the stream
     * started) and [totalNotes] the note count; both default to
     * their empty values so an older hub's frame still parses.
     */
    @Serializable
    data class SyncStarted(
        @SerialName("mode") val mode: String,
        @SerialName("total_conversations") val totalConversations: Int,
        @SerialName("total_messages") val totalMessages: Long,
        @SerialName("cursor_message_id") val cursorMessageId: String,
        @SerialName("hub_is_default_sms") val hubIsDefaultSms: Boolean,
        @SerialName("hub_tunnel_ip") val hubTunnelIp: String? = null,
        @SerialName("total_contacts") val totalContacts: Int = 0,
        @SerialName("cursor_note_message_id") val cursorNoteMessageId: String = "0",
        @SerialName("total_notes") val totalNotes: Int = 0,
    )

    /** Server → client: one batch of the conversation snapshot (100 per batch). */
    @Serializable
    data class Conversations(
        @SerialName("conversations") val conversations: List<SyncedConversation>,
        @SerialName("has_more") val hasMore: Boolean,
    )

    /**
     * Server → client: one page of one conversation, newest first.
     * [nextBeforeId] is passed back as `before_id` for the next page;
     * absent when [hasMore] is false.
     */
    @Serializable
    data class MessagesBatch(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("messages") val messages: List<SyncedMessage>,
        @SerialName("has_more") val hasMore: Boolean,
        @SerialName("next_before_id") val nextBeforeId: String? = null,
    )

    /**
     * Server → client: the initial stream is finished.
     * [cursorNoteMessageId] (round 36 phase 2) is the note cursor
     * the client persists alongside the message cursor; `"0"` when
     * the phone holds no note messages yet.
     */
    @Serializable
    data class SyncComplete(
        @SerialName("cursor_message_id") val cursorMessageId: String,
        @SerialName("cursor_note_message_id") val cursorNoteMessageId: String = "0",
    )

    /** Server → client: one live message (a burst arrives as several frames). */
    @Serializable
    data class MessageNew(
        @SerialName("message") val message: SyncedMessage,
    )

    /**
     * Server → client: a synced message changed (status, reaction,
     * read, starred). Partial — only changed fields are present. A
     * removed reaction cannot ride as a null `reaction` (nulls are
     * omitted on encode), so it has its own flag: [reactionRemoved].
     * Round 54 — the reaction's author rides with it: [reactionBy]
     * is the reactor's raw address (absent when the reaction is the
     * hub user's own or its owner is unknown) and [reactionIsOwn] is
     * true only for the hub user's own reaction. Both are nullable
     * so "unchanged" stays omissible; a removal clears the author's
     * fields on the client via [reactionRemoved].
     * Round 69 — [readAt] is the peer's first-read time for an
     * outgoing message (epoch millis), sent when a read receipt
     * lands; absent means "unchanged" (a null never clears a
     * stored read time — the hub stamps it once and never
     * rewrites it).
     */
    @Serializable
    data class MessageUpdated(
        @SerialName("message_id") val messageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("status") val status: String? = null,
        @SerialName("reaction") val reaction: String? = null,
        @SerialName("reaction_by") val reactionBy: String? = null,
        @SerialName("reaction_is_own") val reactionIsOwn: Boolean? = null,
        @SerialName("reaction_removed") val reactionRemoved: Boolean = false,
        @SerialName("read") val read: Boolean? = null,
        @SerialName("starred") val starred: Boolean? = null,
        @SerialName("read_at") val readAt: Long? = null,
        // E2E edit (edit/delete slice): an edited own encrypted
        // message carries its new [body] with [editedAt] (epoch
        // millis of the latest edit), [editRevision] (1 for the
        // first edit, growing per edit — receivers ignore a
        // revision older than the one they hold) and
        // [e2eMessageId] (the stable E2E identity of the message,
        // also present on SyncedMessage). All absent on a
        // non-edit update; absent means "unchanged".
        @SerialName("body") val body: String? = null,
        @SerialName("edited_at") val editedAt: Long? = null,
        @SerialName("edit_revision") val editRevision: Int? = null,
        @SerialName("e2e_message_id") val e2eMessageId: String? = null,
        // Terminal send error (SendErrorCode): -2 watchdog / -4
        // ambiguous MMS = May have sent; anything else = definite
        // failure. Absent = unchanged; [errorCodeCleared] signals a
        // promotion (e.g. read receipt) clearing a prior error.
        @SerialName("error_code") val errorCode: Int? = null,
        @SerialName("error_code_cleared") val errorCodeCleared: Boolean = false,
        // Direct bolt: literal true only, on the direct ack;
        // absent = unchanged, never clears a stored bolt.
        @SerialName("via_direct") val viaDirect: Boolean? = null,
    )

    /**
     * Server → client: a message was deleted on the phone — for
     * the user only ("delete for me", from the phone or a linked
     * device) or for everyone (E2E delete-for-everyone, including
     * a peer's). Receivers drop the row and remember a tombstone
     * so a stale batch cannot resurrect it. [messageId] is the
     * hub Room id as a decimal string; [conversationId] likewise.
     */
    @Serializable
    data class MessageDeleted(
        @SerialName("message_id") val messageId: String,
        @SerialName("conversation_id") val conversationId: String,
    )

    /**
     * Server → client: several rows deleted as ONE removal —
     * every chunk of an HD transfer and every member of a
     * grouped send. One frame, applied in one local transaction
     * / one state update, so a linked device never renders the
     * half-deleted transfer (grey loader running backwards,
     * "attachment not restored" bubbles) the per-row
     * [MessageDeleted] stream produced (Kristin 2026-12-07).
     */
    @Serializable
    data class MessagesDeleted(
        @SerialName("messages") val messages: List<MessageDeleted>,
    )

    /** Server → client: a conversation row changed — the full row is sent. */
    @Serializable
    data class ConversationUpdated(
        @SerialName("conversation") val conversation: SyncedConversation,
    )

    /** Server → client: a conversation disappeared from the phone. */
    @Serializable
    data class ConversationDeleted(
        @SerialName("conversation_id") val conversationId: String,
    )

    /** Server → client: the phone cannot sync right now. */
    @Serializable
    data class SyncError(
        @SerialName("code") val code: String,
        @SerialName("message") val message: String,
    ) {
        companion object {
            /** READ_SMS missing on the phone. */
            const val HUB_NO_SMS_ACCESS = "hub_no_sms_access"

            /** Permission granted, but the phone's message import hasn't run yet. */
            const val HUB_MIRROR_EMPTY = "hub_mirror_empty"

            /** Anything else; [SyncError.message] stays generic, never a stack trace. */
            const val INTERNAL = "internal"
        }
    }

    /**
     * Server → client: the hub's default-SMS status changed (the user
     * switched the default app in Settings). Pushed to every
     * authenticated session so the desktop's warning clears — or
     * appears — without waiting for the next sync; the server
     * re-checks the role every 30 s and pushes on change. The same
     * value rides on every `sync_started`, which is how a fresh
     * connection learns it first. [tunnelIp] is the phone's tunnel
     * IPv4 address, pushed the same way when the tunnel comes up or
     * goes down mid-session; absent (null) means no tunnel path
     * right now, and the desktop keeps any tunnel address it stored
     * earlier.
     */
    @Serializable
    data class HubStatus(
        @SerialName("is_default_sms") val isDefaultSms: Boolean,
        @SerialName("tunnel_ip") val tunnelIp: String? = null,
    )

    /**
     * Round 66 — server → client: a peer is typing (or stopped).
     * The hub forwards PEER typing state to every authenticated
     * session when it receives a typing packet (round 62/65 data
     * SMS, 1:1 type 0x04 / group type 0x05) — the hub's own user
     * typing is local to the hub phone and never crosses the link.
     * [conversationId] is the hub conversation id as a decimal
     * string (the protocol rule: ids as decimal strings);
     * [sender] is the canonical sender address (the 1:1 peer, or
     * the typing member in a group); [typing] `true` is START /
     * heartbeat, `false` is STOP. [t] is the hub receipt time in
     * epoch millis — INFORMATIONAL ONLY: receivers expire on
     * their OWN clock from receipt (10 s, same as the phone) and
     * never use `t` for expiry (clock skew). A linked device
     * that does not know the conversation drops the frame
     * silently (best-effort, like the phone).
     */
    @Serializable
    data class Typing(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("sender") val sender: String,
        @SerialName("typing") val typing: Boolean,
        @SerialName("t") val t: Long,
    )

    /**
     * Round 69 — server → client: a peer is viewing a thread
     * (or stopped). The hub forwards PEER presence state to
     * every authenticated session when it receives a presence
     * packet (round 67 data SMS, type 0x06) — the hub's own user
     * viewing is local to the hub phone and never crosses the
     * link. Round 72 — groups too: a group presence packet
     * (type 0x0C) forwards the same way, and [sender] is then
     * the viewing member. The mirror of [Typing]: [conversationId] is the hub
     * conversation id as a decimal string (the protocol rule:
     * ids as decimal strings); [sender] is the CANONICAL peer
     * address (unlike typing, where the client canonicalises —
     * the presence contract fixes the form so a linked device
     * can match it against its synced conversation addresses
     * directly); [viewing] `true` is VIEWING / heartbeat,
     * `false` is STOP. [t] is the hub receipt time in epoch
     * millis — INFORMATIONAL ONLY: receivers expire on their
     * OWN clock from receipt (45 s, same as the phone) and never
     * use `t` for expiry (clock skew). A linked device that
     * does not know the conversation drops the frame silently
     * (best-effort, like the phone).
     */
    @Serializable
    data class Presence(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("sender") val sender: String,
        @SerialName("viewing") val viewing: Boolean,
        @SerialName("t") val t: Long,
        // State + read claim (2026-12-19): "away" | "bottom" |
        // "scrolled", the read-up-to watermark and the newest
        // readable message id. Optional: an old hub sends only
        // [viewing] (bottom/away), an old client ignores these.
        @SerialName("state") val state: String? = null,
        @SerialName("read_up_to") val readUpTo: Long? = null,
        @SerialName("e2e_message_id") val e2eMessageId: String? = null,
    )

    /**
     * Round 71 — server → client: the FULL per-conversation
     * last-seen snapshot (the presence backfill). Sent after
     * every snapshot (right after `sync_complete`, next to the
     * E2E sets — after `e2e_notices`, before
     * `custom_categories`), on every `sync_request`, so a
     * linked device that missed the fire-and-forget `presence`
     * heartbeats while it was away still learns the phone's
     * current last-seen values. The phone is the source of
     * truth, so the receiver replaces its presence map with
     * this one wholesale — an empty list means no conversation
     * has a last-seen yet, and clears the receiver's map.
     * [entries] is most-recently-seen first; each entry's
     * `last_seen` is the peer's last activity time in epoch
     * millis, used verbatim by the receiver — never re-stamped
     * with the receipt time (clock skew).
     *
     * Round 72 — entries carry an optional `sender`: a group
     * entry names the member it is about (see
     * [SyncedPresenceEntry]), so a linked device backfills
     * per-member group last-seen too; an entry without a
     * sender stays 1:1. A receiver that predates the field
     * ignores it (unknown keys) and drops the group entry at
     * its group check — the live `presence` frames still carry
     * the member's state.
     */
    @Serializable
    data class PresenceSnapshot(
        @SerialName("entries") val entries: List<SyncedPresenceEntry>,
    )

    /**
     * Round 71 — the `presence_snapshot` fallback shape, decode
     * only: the same snapshot as an object map (`last_seen`:
     * hub conversation id → last activity epoch millis). The
     * phone sends ONLY the entries array ([PresenceSnapshot]);
     * receivers accept this shape for robustness (SYNC_PROTOCOL
     * .md) — a sender that only ever builds the map still lands.
     * There is deliberately no encoder: nothing we send uses it.
     */
    @Serializable
    data class PresenceSnapshotMap(
        @SerialName("last_seen") val lastSeen: Map<String, Long>,
    )

    /**
     * Direct-state sync (2026-12-29) — server → client: the hub
     * phone's per-peer direct (WebRTC extras) connection state
     * for ONE encrypted 1:1 conversation, so a linked device
     * shows the same "Relay direct" composer placeholder and
     * Details direct-connection row as the phone. Sent for
     * every known encrypted 1:1 peer in the snapshot after
     * every sync, and live whenever a peer's state changes.
     * Groups and non-Relay peers never get a frame (direct is
     * 1:1 encrypted only); a peer that stops qualifying, or
     * the direct toggle turning off, is answered with a
     * `not_connected` frame carrying `direct_enabled: false`
     * so the receiver hides the row and clears any stale
     * connected state.
     *
     * [conversationId] is the hub conversation id as a decimal
     * string (the protocol rule); [address] is the peer's
     * canonical address. [state] is one of the companion
     * constants — a receiver that does not know a future state
     * value ignores the frame. [retryAfterSeconds] is set only
     * while [state] is `reconnecting`: whole seconds (rounded
     * up) until the next automatic attempt is due, counted
     * from the receiver's receipt time (never an absolute hub
     * clock — clock skew). It is always present on the wire,
     * null outside `reconnecting`. [directEnabled] mirrors
     * the hub's "Send extras directly phone-to-phone" toggle.
     * A linked device that predates this frame parses it as
     * unknown and ignores it, connection kept.
     */
    @Serializable
    data class DirectState(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("address") val address: String,
        @SerialName("state") val state: String,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("retry_after_seconds")
        val retryAfterSeconds: Long? = null,
        @SerialName("direct_enabled") val directEnabled: Boolean,
    ) {
        companion object {
            const val CONNECTED = "connected"
            const val CONNECTING = "connecting"
            const val NOT_CONNECTED = "not_connected"
            const val RECONNECTING = "reconnecting"
        }
    }

    /**
     * Direct-state sync (2026-12-29) — client → server: a
     * linked device's manual Retry connection tap for one
     * encrypted 1:1 conversation. The hub runs the same manual
     * retry path as its own Details button (one offer at most,
     * the 30-second manual floor and every other guard still
     * apply) and answers `action_result` with action
     * `direct_retry`, the conversation id and address echoed;
     * the resulting state follows as `direct_state` frames. A
     * hub that predates this frame answers `error` (unknown
     * message type) and keeps the connection — the retry
     * simply does not happen.
     */
    @Serializable
    data class DirectRetry(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("address") val address: String,
    )

    // -- Slice 3: send + write-back types (SYNC_PROTOCOL.md, Slice 3) --

    /**
     * Client → server: send a text message in an existing conversation.
     * [clientMessageId] is a UUID v4 generated by the desktop per send
     * attempt — a retry of the same send REUSES it, which is what makes
     * the retry safe (the phone dedups on it; see SyncMessageSource).
     * [replyToMessageId] is a phone Room id for a quoted reply, or
     * absent. The phone appends the user's signature, exactly as its
     * own composer does — the desktop sends the body as typed.
     *
     * Slice 4 — [attachments] carries the media of the send (upload
     * references and/or stickers). Absent for a text send, which is
     * byte-identical to Slice 3.
     */
    @Serializable
    data class SendMessage(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("body") val body: String,
        @SerialName("reply_to_message_id") val replyToMessageId: String? = null,
        @SerialName("attachments") val attachments: List<SendAttachment>? = null,
    )

    /** Client → server: mark one conversation read on the phone. */
    @Serializable
    data class MarkRead(
        @SerialName("conversation_id") val conversationId: String,
    )

    /**
     * Client → server: mark one conversation unread on the
     * phone — the mirror of [MarkRead]. The hub applies its
     * own mark-unread (latest incoming message back to
     * unread, counter recomputed) and answers
     * `action_result`; the changed unread count rides back to
     * every session on the usual `conversation_updated` push,
     * so the badge converges on the other linked devices too.
     * An older hub does not know the type and answers
     * `Unknown` (connection kept, no ack) — the sender's
     * optimistic mark then stands until the next sync
     * re-aligns the count, exactly the pre-frame behavior.
     */
    @Serializable
    data class MarkUnread(
        @SerialName("conversation_id") val conversationId: String,
    )

    /** Client → server: mark every conversation read on the phone. No payload. */
    @Serializable
    data object MarkAllRead

    /**
     * Client → server: pin / unpin one conversation. The flag types are
     * separate (not one generic action type): each maps 1:1 to a
     * repository call and stays self-describing in logs.
     */
    @Serializable
    data class SetPin(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("value") val value: Boolean,
    )

    /** Client → server: archive / unarchive one conversation. */
    @Serializable
    data class SetArchived(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("value") val value: Boolean,
    )

    /** Client → server: mute / unmute one conversation. */
    @Serializable
    data class SetMuted(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("value") val value: Boolean,
    )

    /**
     * Client → server: set one conversation's
     * disappearing-messages timer. [timerMs] is the picked
     * duration in milliseconds — one of the offered durations
     * (30 s … 4 weeks) — or `0` for off. The hub runs the
     * phone UI's own path: an encrypted change dispatches to
     * the peer / every group member first (one SMS segment
     * each) and the hub timer moves only when every dispatch
     * was accepted; a not-encrypted change is local-only on
     * the hub (the picking device shows the not-encrypted
     * warning before turning a timer on, exactly as the phone
     * does). Answered with `action_result` like `set_muted`:
     * `ok: false` carries a code (`peer_not_capable` when the
     * peer / a member has not updated Relay yet, `send_failed`,
     * `invalid_request` for a timer outside the offered
     * durations) and a user-facing message to toast — nothing
     * changed on the hub. The applied timer rides back to
     * every session on `conversation_updated`
     * (`disappearing_timer_ms`); the sender does not apply the
     * pick locally first. [timerMs] defaults to `0` so an
     * absent field reads as off, and encodes always, so
     * turning the timer off never drops the field the hub
     * reads the pick from (`encodeDefaults = false` would
     * otherwise omit the `0`).
     */
    @Serializable
    data class SetDisappearingTimer(
        @SerialName("conversation_id") val conversationId: String,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("timer_ms") val timerMs: Long = 0L,
    )

    /** Client → server: block / unblock one conversation. */
    @Serializable
    data class SetBlocked(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("value") val value: Boolean,
    )

    /**
     * Client → server: move one conversation into or out of
     * the Vault ([value] `true` = in, `false` = out).
     *
     * Move-in applies the phone UI's own guarded Vault path
     * (Pro, app-lock and panic-decoy guards, group members'
     * 1:1 conversations move with the group) and stays
     * available to a session that did not declare
     * `supports_vault_conversations` — on success the
     * conversation leaves that session's synced set, so it
     * receives `conversation_deleted` and purges its cached
     * copy, while a declaring session receives
     * `conversation_updated` with `in_vault: true`.
     *
     * Move-out mirrors the phone's Pro rule (moving out is
     * always allowed, downgrade keeps the data) and the
     * app-lock / panic-decoy guards, but not the phone's
     * Vault-session unlock: the linked device's own Vault PIN
     * gate is the second factor there, exactly as for Vault
     * notes. Only a declaring session may move out — for a
     * non-declaring session a Vault conversation does not
     * exist, so move-out (and move-in of an already-Vault
     * conversation) answers `unknown_conversation`. An
     * unknown id answers `unknown_conversation` either way.
     * Already in the requested state answers `ok: true` for a
     * declaring session (idempotent, like `set_pin` and
     * `set_note_vault`).
     */
    @Serializable
    data class SetVault(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("value") val value: Boolean,
    )

    /** Client → server: leave an encrypted group. */
    @Serializable
    data class LeaveGroup(
        @SerialName("conversation_id") val conversationId: String,
    )

    /** Client → server: leave a plain group (delete + exact-group block, no notice). */
    @Serializable
    data class LeavePlainGroup(
        @SerialName("conversation_id") val conversationId: String,
    )

    /**
     * Client → server: react to a message, or remove the reaction
     * (`emoji` null / absent). A reaction from the desktop sends a
     * real SMS from the phone, exactly as reacting on the phone does.
     */
    @Serializable
    data class SetReaction(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("message_id") val messageId: String,
        @SerialName("emoji") val emoji: String? = null,
    )

    /**
     * Client → server: pin a message in its thread, or unpin
     * (`message_id` null / absent).
     */
    @Serializable
    data class SetPinnedMessage(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("message_id") val messageId: String? = null,
    )

    /**
     * Client → server: edit one of the user's own sent/delivered
     * encrypted text messages (E2E edit). [messageId] is the hub
     * Room id as a decimal string; the hub resolves the
     * conversation itself and validates eligibility (own,
     * encrypted, SENT/DELIVERED, carrying an E2E message id) —
     * an ineligible or unknown id is answered with a failed
     * `action_result`, never a protocol violation. On success
     * the hub broadcasts `message_updated` with the new body to
     * every session, the originator included.
     */
    @Serializable
    data class EditMessage(
        @SerialName("message_id") val messageId: String,
        @SerialName("body") val body: String,
    )

    /**
     * Client → server: delete one message. [scope] is
     * [SCOPE_ME] (the hub deletes its copy; the deletion syncs
     * to the user's linked devices) or [SCOPE_EVERYONE] (E2E
     * delete-for-everyone — only for the user's own
     * sent/delivered encrypted text, validated hub-side like
     * [EditMessage]). Answered with `action_result`; on success
     * the hub broadcasts `message_deleted` to every session,
     * the originator included.
     */
    @Serializable
    data class DeleteMessage(
        @SerialName("message_id") val messageId: String,
        @SerialName("scope") val scope: String,
    ) {
        companion object {
            /** Delete the hub copy only; syncs to linked devices. */
            const val SCOPE_ME = "me"

            /** E2E delete-for-everyone (eligible messages only). */
            const val SCOPE_EVERYONE = "everyone"
        }
    }

    /**
     * Client → hub: delete several messages as one removal (a
     * grouped HD send's member leaders). The hub expands every
     * member's chunk transfer, erases the whole set in one
     * transaction and broadcasts one [MessagesDeleted].
     */
    @Serializable
    data class DeleteMessages(
        @SerialName("message_ids") val messageIds: List<String>,
        @SerialName("scope") val scope: String,
    )

    /**
     * Client → hub: a linked receiver asks the hub to request the
     * missing pieces of a stalled chunked transfer (HD-send
     * recovery write-back). Only the conversation + transfer id
     * ride the frame: the hub recomputes sender, present indices,
     * total and last-arrival from its own rows and applies the
     * usual stall/backoff/capability gates, so a linked device
     * cannot make the hub ask for anything it does not hold.
     * Answered with `action_result`.
     */
    @Serializable
    data class ChunkRecoveryRequest(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("transfer_id") val transferId: String,
    ) {
        fun isValid(): Boolean =
            conversationId.toLongOrNull() != null &&
                transferId.matches(Regex("[0-9a-fA-F]{16,64}"))
    }

    /**
     * Client → hub: cancel an in-flight chunked transfer
     * (Kristin 2026-12-08; desktop sends the same frame).
     * [direction] is [DIRECTION_OUTGOING] (we are sending: stop
     * the remaining chunk MMS, drop rows + retained source,
     * tell the peer) or [DIRECTION_INCOMING] (we are receiving:
     * tombstone it, drop later chunks, stop recovery, tell the
     * sender). Only conversation + transfer id + direction ride
     * the frame: the hub recomputes kind/ext/total/peers from
     * its own rows, so a linked device cannot cancel a transfer
     * the hub does not hold. Answered with `action_result`;
     * erased rows broadcast as `messages_deleted`.
     */
    @Serializable
    data class ChunkedTransferCancel(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("transfer_id") val transferId: String,
        @SerialName("direction") val direction: String,
    ) {
        fun isValid(): Boolean =
            conversationId.toLongOrNull() != null &&
                transferId.matches(Regex("[0-9a-fA-F]{16,64}")) &&
                direction in setOf(DIRECTION_OUTGOING, DIRECTION_INCOMING)

        companion object {
            const val DIRECTION_OUTGOING = "outgoing"
            const val DIRECTION_INCOMING = "incoming"
        }
    }

    /**
     * Server → client: the phone accepted and dispatched the send — the
     * ack to `send_message`, matched by [clientMessageId]. [messageId]
     * is the phone's Room id of the row the desktop shows (the sent row
     * for a 1:1 send, the group-thread row for a group send). [status]
     * is the phone-side status at ack time — normally `"pending"`; it
     * is NOT a delivery guarantee. [blockedCount] rides only when some
     * recipients were blocked but others were sent (group broadcast).
     */
    @Serializable
    data class MessageSent(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("message_id") val messageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("status") val status: String,
        @SerialName("blocked_count") val blockedCount: Int = 0,
    )

    /**
     * Server → client: the phone refused or failed the send. The
     * desktop marks the optimistic row failed and offers a retry.
     * Refusals are never protocol violations — the socket stays up.
     *
     * Round 71 — [messageId] is present only for a failure of
     * `cancel_scheduled_by_id`: a cancel by row id carries no
     * client key ([clientMessageId] is empty there), so the
     * desktop matches the failure by `message_id` instead.
     */
    @Serializable
    data class MessageFailed(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("code") val code: String,
        @SerialName("message") val message: String,
        @SerialName("message_id") val messageId: String? = null,
    ) {
        companion object {
            /** The linked app doesn't hold the default SMS role — sending is impossible. */
            const val HUB_NOT_DEFAULT_SMS = "hub_not_default_sms"

            /**
             * The conversation is gone, or is a Vault
             * conversation this session may not address (it
             * did not declare `supports_vault_conversations`).
             */
            const val UNKNOWN_CONVERSATION = "unknown_conversation"

            /** Every recipient is blocked. */
            const val BLOCKED_RECIPIENT = "blocked_recipient"

            /** The body is over the [MAX_SEND_BODY_BYTES] wire cap. */
            const val MESSAGE_TOO_LONG = "message_too_long"

            /** The radio refused synchronously, or the send could not be retried. */
            const val SEND_FAILED = "send_failed"

            /**
             * Slice 4 — the staged upload is gone (TTL sweep, cache
             * clear); the desktop re-uploads, then re-sends with the
             * same key.
             */
            const val UPLOAD_EXPIRED = "upload_expired"

            /** Anything else; [MessageFailed.message] stays generic, never a stack trace. */
            const val INTERNAL = "internal"

            /**
             * The request itself is unusable — an empty address list
             * on `create_conversation` (every address blank, or none
             * at all). A client bug, not a phone failure; the
             * desktop shows the message and lets the user pick again.
             */
            const val INVALID_REQUEST = "invalid_request"

            /**
             * Round 3 — `set_contact_photo`: no contact exists for
             * the number, so there is nothing to attach the photo
             * to. The phone never creates a contact for a photo set.
             */
            const val UNKNOWN_CONTACT = "unknown_contact"

            /**
             * Round 3 — `set_contact_photo`: the phone lacks
             * WRITE_CONTACTS, so it cannot write the photo. The
             * user grants it from the Linked devices screen (or
             * the phone's app settings) and picks again.
             */
            const val HUB_NO_CONTACTS_WRITE = "hub_no_contacts_write"

            /** Round 3 — `set_contact_photo`: the photo exceeds [MAX_CONTACT_PHOTO_BYTES]. */
            const val PHOTO_TOO_LARGE = "photo_too_large"

            /**
             * Desktop encryption-box update — `retry_e2e_probe`:
             * the conversation for the address is not 1:1 (a group,
             * or no address at all).
             */
            const val NOT_ONE_TO_ONE = "not_one_to_one"

            /**
             * Desktop encryption-box update — `retry_e2e_probe`:
             * the address is not a phone number (short code,
             * service, empty).
             */
            const val INVALID_ADDRESS = "invalid_address"

            /**
             * Desktop encryption-box update — `retry_e2e_probe`:
             * the number is blocked.
             */
            const val BLOCKED = "blocked"

            /**
             * Desktop encryption-box update — `retry_e2e_probe`:
             * the peer is already ENCRYPTED — there is nothing to
             * retry.
             */
            const val ALREADY_ENCRYPTED = "already_encrypted"

            /**
             * Desktop encryption-box update — `retry_e2e_probe`:
             * the probe budget for this contact is exhausted. A
             * manual retry can never hit this (manual retries
             * bypass the budget) — the code exists so the mapping
             * is total, and so the desktop can name the reset
             * (Settings → Advanced → "Reset encryption timing")
             * if a future path ever refuses on budget.
             */
            const val RATE_LIMITED = "rate_limited"

            /**
             * Desktop encryption-box update — `retry_e2e_probe`:
             * the discovery toggle is off. Like [RATE_LIMITED],
             * unreachable from a manual retry (the toggle is
             * lifted there too) — the code exists so the mapping
             * is total.
             */
            const val DISCOVERY_OFF = "discovery_off"

            /**
             * Round 57 — `set_maps_provider`: the write's marker
             * is not newer than the phone's stored one, so the
             * phone kept its own value. Not an error the user can
             * act on — the desktop reverts silently to the last
             * phone-confirmed value (the broadcast carries the
             * newer value anyway), never with a dialog.
             */
            const val STALE = "stale"

            /**
             * Round 73 — `set_encryption_setting`: the `setting`
             * key is not one of the four Encryption toggles, so
             * the phone applied nothing. The sender reverts its
             * optimistic toggle to the last phone-confirmed value.
             */
            const val UNKNOWN_SETTING = "unknown_setting"

            /**
             * Relay Pro — the request needs Pro on the hub (a
             * recurring `schedule_message`, or a
             * `set_custom_filter_rules` that creates / enables
             * rules) and the hub's grant is free or lapsed.
             * Nothing was applied; the sender reverts its
             * optimistic change and can offer the Pro screen.
             */
            const val PRO_REQUIRED = "pro_required"

            /**
             * Disappearing messages — `set_disappearing_timer`
             * on an encrypted conversation whose peer (or a
             * group member) has not updated Relay yet and
             * cannot receive the change. Nothing was applied
             * anywhere; the sender keeps the last
             * hub-confirmed timer and tells the user everyone
             * needs to update first.
             */
            const val PEER_NOT_CAPABLE = "peer_not_capable"
        }
    }

    /**
     * Server → client: the ack for every action type (`mark_read`,
     * `mark_all_read`, `set_pin`, `set_archived`, `set_muted`,
     * `set_disappearing_timer`, `set_blocked`, `set_reaction`,
     * `set_pinned_message`). One result type for all of
     * them: [action] echoes the request type. [ok] `false` means the
     * phone did not apply it — the desktop reverts its optimistic
     * change. [messageId] is present for `set_reaction` /
     * `set_pinned_message`; [conversationId] is absent for
     * `mark_all_read`. [address] is present for `set_contact_photo`
     * (round 3): the reply echoes the number, so the desktop
     * attributes it to exactly one in-flight pick — and unlike a
     * write-back, a refusal does NOT revert the desktop's local
     * photo choice. [address] is also present for
     * `set_e2e_verified` / `retry_e2e_probe` (round 42): the reply
     * echoes the peer's number, so the desktop attributes it to
     * the peer it acted on. [category] is present for `set_category_muted`
     * (category mutes): the reply echoes the category, so the
     * desktop attributes it to the category it changed. Codes reuse
     * the [MessageFailed] set where they apply, plus `send_failed`
     * for a reaction whose SMS didn't go out (the local reaction
     * state stays set on the phone in that case, matching the
     * phone's own behavior). [budgetExhausted] is present (and
     * `true`) only on a successful `retry_e2e_probe` whose probe
     * consumed the last probe-budget slot (desktop
     * encryption-box update): automatic checks for that contact
     * are paused until the window elapses, and the desktop tells
     * the user about the reset (Settings → Advanced → "Reset
     * encryption timing"). Absent everywhere else — the phone's
     * JSON drops nulls (`encodeDefaults = false`).
     */
    @Serializable
    data class ActionResult(
        @SerialName("action") val action: String,
        @SerialName("conversation_id") val conversationId: String? = null,
        @SerialName("message_id") val messageId: String? = null,
        @SerialName("address") val address: String? = null,
        @SerialName("ok") val ok: Boolean,
        @SerialName("code") val code: String? = null,
        @SerialName("message") val message: String? = null,
        // Last on purpose: the client tests construct this type
        // positionally, and a new field ahead of `ok` would
        // rebind their arguments. (JSON key order is irrelevant
        // to the desktop — it reads by key.)
        @SerialName("category") val category: String? = null,
        // After `category` for the same reason: positional
        // constructors in the client tests must keep working.
        @SerialName("budget_exhausted") val budgetExhausted: Boolean? = null,
        // After `budget_exhausted` for the same reason. Tablet
        // pack upload: present on `rename_sticker_pack` /
        // `remove_sticker_pack` results, echoing the pack the
        // linked device acted on.
        @SerialName("pack_id") val packId: String? = null,
    )

    // -- Slice 4: attachment bytes (SYNC_PROTOCOL.md, Slice 4) --------

    /**
     * Client → server: fetch one attachment's bytes. [messageId] is
     * the membership guard: the phone verifies the attachment belongs
     * to that message and the message to a conversation this
     * session may address — a session that did not declare
     * `supports_vault_conversations` must not pull Vault bytes
     * by id.
     */
    @Serializable
    data class AttachmentRequest(
        @SerialName("attachment_id") val attachmentId: String,
        @SerialName("message_id") val messageId: String,
    )

    /**
     * Server → client: one slice of an attachment's bytes — at most
     * [ATTACHMENT_CHUNK_BYTES] raw bytes as base64url, [offset] the
     * raw byte offset (chunks are sequential per attachment, so the
     * desktop appends in arrival order and checks `offset` against
     * the bytes accumulated so far). [sha256] (hex) and [sizeBytes]
     * (actual bytes read) appear only on the final chunk: the phone
     * hashes while streaming, so the digest is only known at the end.
     * A file whose size is an exact multiple of the chunk size ends
     * with one empty final chunk.
     */
    @Serializable
    data class AttachmentChunk(
        @SerialName("attachment_id") val attachmentId: String,
        @SerialName("offset") val offset: Long,
        @SerialName("data_base64url") val dataBase64Url: String,
        @SerialName("final") val isFinal: Boolean,
        @SerialName("sha256") val sha256: String? = null,
        @SerialName("size_bytes") val sizeBytes: Long? = null,
    )

    /** Server → client: the download failed, instead of chunks. */
    @Serializable
    data class AttachmentError(
        @SerialName("attachment_id") val attachmentId: String,
        @SerialName("code") val code: String,
        @SerialName("message") val message: String,
    ) {
        companion object {
            /**
             * No such row, or it belongs to a different message / a
             * Vault conversation this session may not address —
             * same answer for all three, so ids can't be probed.
             */
            const val UNKNOWN_ATTACHMENT = "unknown_attachment"

            /** The row exists, but the bytes don't (file gone, part URI won't open). */
            const val ATTACHMENT_UNREADABLE = "attachment_unreadable"

            /** Over the [MAX_ATTACHMENT_DOWNLOAD_BYTES] cap. */
            const val ATTACHMENT_TOO_LARGE = "attachment_too_large"

            /** Anything else; [AttachmentError.message] stays generic, never a stack trace. */
            const val INTERNAL = "internal"
        }
    }

    /**
     * Client → server: begin an upload. [clientMessageId] keys the
     * whole upload session (one send's attachments share it);
     * [index] is the attachment's position in the send (0-based).
     * The phone answers `attachment_upload_ready` or
     * `attachment_upload_error` — the desktop sends no chunks before
     * `ready`. Round 36 phase 2 — [kind] is `"note"` for a note
     * attachment (capped at [MAX_NOTE_ATTACHMENT_UPLOAD_BYTES]);
     * absent means an MMS send (capped at the 280 KB carrier
     * payload). The chunks carry no kind — the start frame sets it
     * for the whole upload session.
     */
    @Serializable
    data class AttachmentUploadStart(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("index") val index: Int,
        @SerialName("mime_type") val mimeType: String,
        @SerialName("file_name") val fileName: String? = null,
        @SerialName("size_bytes") val sizeBytes: Long,
        @SerialName("sha256") val sha256: String,
        @SerialName("kind") val kind: String? = null,
    )

    /**
     * Client → server: one upload chunk, streamed — same
     * [ATTACHMENT_CHUNK_BYTES] chunking and `offset` rule as the
     * download. No per-chunk ack: chunks stream over TCP; only a
     * disconnect can lose one, and a disconnect fails the send
     * anyway.
     */
    @Serializable
    data class AttachmentUploadChunk(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("index") val index: Int,
        @SerialName("offset") val offset: Long,
        @SerialName("data_base64url") val dataBase64Url: String,
        @SerialName("final") val isFinal: Boolean,
    )

    /** Server → client: the upload was validated and the staging file created. */
    @Serializable
    data class AttachmentUploadReady(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("index") val index: Int,
    )

    /** Server → client: all chunks arrived and size + SHA-256 verified. */
    @Serializable
    data class AttachmentUploadDone(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("index") val index: Int,
    )

    /** Server → client: the upload failed. */
    @Serializable
    data class AttachmentUploadError(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("index") val index: Int,
        @SerialName("code") val code: String,
        @SerialName("message") val message: String,
    ) {
        companion object {
            /**
             * Over the upload cap — the 280 KB MMS cap for a send
             * upload, [MAX_NOTE_ATTACHMENT_UPLOAD_BYTES] for a note
             * upload (`kind: "note"`).
             */
            const val UPLOAD_TOO_LARGE = "upload_too_large"

            /** SHA-256 mismatch at `final` — the partial is deleted. */
            const val UPLOAD_BAD_CHECKSUM = "upload_bad_checksum"

            /** Anything else; [AttachmentUploadError.message] stays generic, never a stack trace. */
            const val INTERNAL = "internal"
        }
    }

    /**
     * One entry of `send_message.attachments` (Slice 4): exactly one
     * of an upload reference ([uploadIndex] + [mimeType] + optional
     * [fileName], [width], [height], [durationMs]) or a built-in
     * sticker ([stickerEmoji] alone — the phone renders it, no
     * bytes cross). Sticker Round B adds the third shape: a custom
     * pack sticker is an upload reference that ALSO carries
     * [stickerEmoji] (the sticker's mapped emoji) plus
     * [stickerPackId] / [stickerFile] naming the pack file the
     * uploaded bytes came from, so the phone applies its sticker
     * send plan (first frame as PNG on plain MMS — animated WebP,
     * APNG and `.tgs` included — the original file on an encrypted
     * thread) instead of treating the upload as a generic file.
     * One flat data class with nullable fields, no polymorphic
     * serializer: an entry matching none of the three shapes is a
     * client bug and the send fails with `message_failed`
     * `internal`. The pack markers ride last so positional
     * constructions of the older shapes keep working.
     */
    @Serializable
    data class SendAttachment(
        @SerialName("upload_index") val uploadIndex: Int? = null,
        @SerialName("sticker_emoji") val stickerEmoji: String? = null,
        @SerialName("mime_type") val mimeType: String? = null,
        @SerialName("file_name") val fileName: String? = null,
        @SerialName("width") val width: Int? = null,
        @SerialName("height") val height: Int? = null,
        @SerialName("duration_ms") val durationMs: Long? = null,
        @SerialName("sticker_pack_id") val stickerPackId: String? = null,
        @SerialName("sticker_file") val stickerFile: String? = null,
    )

    // -- Sticker Round B: sticker pack sync ---------------------------

    /**
     * Sticker Round B — whether [name] is safe as one pack path
     * component (a pack id or a sticker file name): non-empty, at
     * most 128 chars, no path separator, never `.` / `..`, never
     * dot-leading. The same rule the desktop's pack store applies
     * before a name touches its filesystem — a synced name must
     * never escape the pack dir on either side.
     */
    fun isSafePackComponent(name: String): Boolean =
        name.isNotEmpty() &&
            name.length <= 128 &&
            !name.contains('/') &&
            !name.contains('\\') &&
            name != "." &&
            name != ".." &&
            !name.startsWith(".")

    /**
     * Sticker Round B — server → client: the hub's FULL custom
     * sticker-pack set (`sticker_packs` frame, sent after every
     * snapshot and whenever a pack is installed or removed on
     * the phone). Metadata only — the sticker bytes follow on
     * request ([StickerPackFileRequest]). The phone is the
     * source of truth for the packs it lists: a receiver merges
     * the snapshot into its local store (a phone pack absent
     * from the snapshot was removed on the phone; a pack the
     * receiver installed itself is adopted when its content
     * is identical and stays local-only on a content conflict;
     * removing a phone pack on the receiver queues a removal
     * the hub applies and re-broadcasts). An empty
     * list is a real state (no custom packs on the phone), so
     * the frame always goes out. The built-in sticker set is
     * not a pack and never appears here.
     */
    @Serializable
    data class StickerPacks(
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("packs") val packs: List<SyncedStickerPack> = emptyList(),
        /**
         * Tablet pack upload — the hub's pack display order
         * (pack ids, first first; the same order [packs] is
         * listed in). A receiver adopts it as its manual order
         * unless its own reorder is still pending. Absent
         * (empty) from an older hub: the receiver keeps its
         * local order.
         */
        @SerialName("order") val order: List<String> = emptyList(),
        /**
         * The hub's active pack ids (Kristin 2026-12-12): Free
         * keeps 3 packs active, the rest dimmed/inaccessible
         * on every device including desktop. Null from an
         * older hub: the receiver keeps its local choice.
         */
        @SerialName("active_pack_ids") val activePackIds: List<String>? = null,
        /**
         * Where the built-in Relay Mix row sits in the
         * installed order: empty = top, otherwise the pack id
         * above it. Null (never dragged on the hub, or an
         * older hub) keeps the receiver's local spot.
         */
        @SerialName("builtin_after_pack_id")
        val builtinAfterPackId: String? = null,
    ) {
        /**
         * Whether this frame is well-formed: a bounded pack
         * count and every pack passing [SyncedStickerPack
         * .isValid]. A bad pack makes the whole frame malformed
         * for a receiver that gates on this — the hub only ever
         * sends valid packs, so a bad entry means a corrupt
         * frame, not a pack to drop silently. (The desktop's
         * own parser drops bad entries instead — a desktop-only
         * leniency, documented there.)
         */
        fun isValid(): Boolean =
            packs.size <= MAX_SYNCED_STICKER_PACKS &&
                packs.all { it.isValid() } &&
                order.size <= MAX_SYNCED_STICKER_PACKS &&
                order.all { isSafePackComponent(it) } &&
                order.distinct().size == order.size &&
                activeIdsValid() &&
                builtinAfterValid()

        private fun builtinAfterValid(): Boolean {
            val after = builtinAfterPackId ?: return true
            return after.isEmpty() || isSafePackComponent(after)
        }

        private fun activeIdsValid(): Boolean {
            val ids = activePackIds ?: return true
            return ids.size <= MAX_SYNCED_STICKER_PACKS &&
                ids.all { isSafePackComponent(it) } &&
                ids.distinct().size == ids.size
        }
    }

    /** Sticker Round B — one pack of the [StickerPacks] snapshot. */
    @Serializable
    data class SyncedStickerPack(
        @SerialName("id") val id: String,
        @SerialName("title") val title: String,
        @SerialName("author") val author: String? = null,
        @SerialName("cover_file") val coverFile: String,
        @SerialName("created_at") val createdAt: Long,
        @SerialName("stickers") val stickers: List<SyncedStickerPackItem> = emptyList(),
        /**
         * A Signal-imported pack's hex pack key, so linked
         * devices can send it on as its source link instead
         * of a pack file. Optional: an older peer omits it
         * (the pack then sends as a file from that device)
         * and ignores it when present.
         */
        @SerialName("signal_pack_key") val signalPackKey: String? = null,
        /**
         * A Telegram-imported pack's case-sensitive
         * sticker-set name (`[A-Za-z0-9_]{1,64}`), so linked
         * devices can send it on as its
         * `https://t.me/addstickers/<name>` source link
         * instead of a pack file. Optional: an older peer
         * omits it (an omission never erases a stored name)
         * and ignores it when present.
         */
        @SerialName("telegram_set_name") val telegramSetName: String? = null,
        /**
         * A Relay-hosted catalog pack's slug
         * (`[a-z0-9][a-z0-9-]{0,63}`), so linked devices can
         * send the pack on as its one
         * `https://getrelaysms.com/stickers/<slug>` link
         * instead of a pack file. Optional: an older peer
         * omits it (an omission never erases a stored slug)
         * and ignores it when present.
         */
        @SerialName("relay_catalog_slug") val relayCatalogSlug: String? = null,
    ) {
        /**
         * Whether this pack entry is well-formed: a safe id, a
         * non-blank title, a safe cover name, and 1..200
         * stickers (the import cap) each passing
         * [SyncedStickerPackItem.isValid], with no duplicate
         * file names.
         */
        fun isValid(): Boolean =
            isSafePackComponent(id) &&
                title.isNotBlank() &&
                title.length <= MAX_SYNCED_STICKER_PACK_TITLE_CHARS &&
                isSafePackComponent(coverFile) &&
                stickers.isNotEmpty() &&
                stickers.size <= MAX_SYNCED_STICKERS_PER_PACK &&
                stickers.all { it.isValid() } &&
                stickers.distinctBy { it.file }.size == stickers.size &&
                signalPackKeyValid()

        /**
         * A carried Signal key is only meaningful with the
         * Signal pack id it belongs to (32 hex chars) and is
         * itself 64 hex chars; anything else is malformed
         * rather than a link a receiver could install from.
         */
        private fun signalPackKeyValid(): Boolean {
            val key = signalPackKey ?: return true
            return id.length == 32 && id.all { it.isHexDigit() } &&
                key.length == 64 && key.all { it.isHexDigit() }
        }

        private fun Char.isHexDigit(): Boolean =
            this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

        /**
         * The carried Telegram set name, only when it is
         * exactly the link shape. A malformed name is
         * dropped by the receiver's mapping, never stored —
         * it does not make the pack (or the whole snapshot
         * frame) malformed: the pack still syncs and simply
         * sends as a file from that device.
         */
        fun validTelegramSetName(): String? =
            telegramSetName?.takeIf { TELEGRAM_SET_NAME.matches(it) }

        /**
         * The carried Relay catalog slug, only when it is
         * exactly the catalog shape. A malformed slug is
         * dropped by the receiver's mapping, never stored —
         * it does not make the pack (or the whole snapshot
         * frame) malformed: the pack still syncs and simply
         * sends as a file from that device.
         */
        fun validRelayCatalogSlug(): String? =
            relayCatalogSlug?.takeIf { RELAY_CATALOG_SLUG.matches(it) }
    }

    /**
     * Sticker Round B — one sticker of a [SyncedStickerPack]:
     * its file name inside the pack dir, its mapped emoji, and
     * the file's size + SHA-256 (hex) so a receiver can tell a
     * missing or stale local copy from a current one without
     * fetching it. [sha256] is optional on the wire (a receiver
     * that has the file keeps it when no digest is claimed);
     * the hub always sends it.
     */
    @Serializable
    data class SyncedStickerPackItem(
        @SerialName("file") val file: String,
        @SerialName("emoji") val emoji: String,
        @SerialName("size_bytes") val sizeBytes: Long = 0L,
        @SerialName("sha256") val sha256: String? = null,
    ) {
        /**
         * Whether this sticker entry is well-formed: a safe
         * file name with a sticker extension (`webp` / `png` /
         * `tgs` — the import set), a non-negative size within
         * [MAX_STICKER_PACK_FILE_BYTES], and a 64-char lowercase
         * hex digest when one is claimed.
         */
        fun isValid(): Boolean =
            isSafePackComponent(file) &&
                file.substringAfterLast('.', "").lowercase() in STICKER_FILE_EXTENSIONS &&
                sizeBytes in 0..MAX_STICKER_PACK_FILE_BYTES &&
                (sha256 == null || isSha256Hex(sha256))
    }

    /**
     * Sticker Round B — client → server: fetch one pack file's
     * bytes. The hub verifies the pack exists and [file] is one
     * of its stickers — a linked device can only pull files the
     * snapshot advertised — and answers with
     * [StickerPackFileChunk] frames or one
     * [StickerPackFileError]. One request per missing file; the
     * next snapshot re-requests whatever is still missing, so a
     * dropped request heals on reconnect.
     */
    @Serializable
    data class StickerPackFileRequest(
        @SerialName("pack_id") val packId: String,
        @SerialName("file") val file: String,
    )

    /**
     * Sticker Round B — server → client: one slice of a pack
     * file's bytes — at most [ATTACHMENT_CHUNK_BYTES] raw bytes
     * as base64url, [offset] the raw byte offset (chunks are
     * sequential per file, so the receiver appends in arrival
     * order and checks `offset` against the bytes accumulated
     * so far). [sha256] (hex) and [sizeBytes] (actual bytes
     * read) appear only on the final chunk: the hub hashes
     * while streaming, so the digest is only known at the end.
     * A file whose size is an exact multiple of the chunk size
     * ends with one empty final chunk. The
     * `attachment_chunk` shape, keyed by pack + file instead of
     * an attachment id.
     */
    @Serializable
    data class StickerPackFileChunk(
        @SerialName("pack_id") val packId: String,
        @SerialName("file") val file: String,
        @SerialName("offset") val offset: Long,
        @SerialName("data_base64url") val dataBase64Url: String,
        @SerialName("final") val isFinal: Boolean,
        @SerialName("sha256") val sha256: String? = null,
        @SerialName("size_bytes") val sizeBytes: Long? = null,
    ) {
        /**
         * Whether this chunk is well-formed: safe pack + file
         * names, a non-negative offset within the pack-file
         * cap, at most one chunk's worth of base64url, and a
         * 64-char lowercase hex digest / in-cap size when
         * claimed.
         */
        fun isValid(): Boolean =
            isSafePackComponent(packId) &&
                isSafePackComponent(file) &&
                offset in 0..MAX_STICKER_PACK_FILE_BYTES &&
                dataBase64Url.length <= MAX_CHUNK_BASE64URL_CHARS &&
                (sha256 == null || isSha256Hex(sha256)) &&
                (sizeBytes == null || sizeBytes in 0..MAX_STICKER_PACK_FILE_BYTES)
    }

    /** Sticker Round B — server → client: the pack file could not be served, instead of chunks. */
    @Serializable
    data class StickerPackFileError(
        @SerialName("pack_id") val packId: String,
        @SerialName("file") val file: String,
        @SerialName("code") val code: String,
        @SerialName("message") val message: String,
    ) {
        companion object {
            /**
             * No such pack, or the file is not one of its
             * stickers (an unsafe name answers the same way) —
             * one answer for all of them, so pack contents can't
             * be probed beyond the snapshot.
             */
            const val UNKNOWN_STICKER_FILE = "unknown_sticker_file"

            /** The pack lists the file, but its bytes don't read (file gone). */
            const val STICKER_FILE_UNREADABLE = "sticker_file_unreadable"

            /** Over the [MAX_STICKER_PACK_FILE_BYTES] cap. */
            const val STICKER_FILE_TOO_LARGE = "sticker_file_too_large"

            /** Anything else; [StickerPackFileError.message] stays generic, never a stack trace. */
            const val INTERNAL = "internal"
        }
    }

    /**
     * Tablet pack upload — client → server: a linked device
     * announces a locally installed pack it wants on the hub
     * (and therefore on every linked device). Metadata only,
     * the [SyncedStickerPack] shape with a claimed size +
     * SHA-256 per sticker. The hub dedups on the pack id:
     * identical content already held answers
     * [StickerPackUploadResult] `already_present` (the
     * announcement's metadata still wins — a rename made
     * before the first upload is not lost), the same id with
     * different content answers `conflict` and is never
     * overwritten — unless [replaceExisting] carries the
     * user's explicit replace choice for that conflict, the
     * one announcement the hub overwrites for — and a new
     * pack makes the hub pull every
     * file with [StickerPackFileRequest] frames (hub →
     * client) answered by [StickerPackFileChunk] frames
     * (client → hub) — the Round B frames, reversed. Only an
     * authenticated linked device may announce; the session
     * handler enforces that like every post-auth frame.
     */
    @Serializable
    data class StickerPackUpload(
        @SerialName("pack") val pack: SyncedStickerPack,
        /**
         * The user's explicit choice to replace the hub's
         * same-id pack with this one (conflict resolution).
         * Absent/false from older clients: a conflict is
         * never overwritten. An older hub ignores the field
         * and answers `conflict` again; the choice stays
         * queued on the announcing device.
         */
        @SerialName("replace_existing") val replaceExisting: Boolean = false,
    ) {
        /**
         * Whether this announcement is well-formed: the pack
         * passes [SyncedStickerPack.isValid] and every sticker
         * claims a size in `1..`[MAX_STICKER_PACK_FILE_BYTES]
         * and a SHA-256, with the claimed total within
         * [MAX_SYNCED_STICKER_PACK_BYTES] — the hub buffers
         * what the announcement claims, so the claims must be
         * complete and bounded before the first pull.
         */
        fun isValid(): Boolean =
            pack.isValid() &&
                pack.stickers.all { item ->
                    item.sizeBytes in 1..MAX_STICKER_PACK_FILE_BYTES &&
                        item.sha256 != null &&
                        isSha256Hex(item.sha256)
                } &&
                pack.stickers.sumOf { it.sizeBytes } <= MAX_SYNCED_STICKER_PACK_BYTES
    }

    /**
     * Tablet pack upload — server → client: the hub's answer
     * to a [StickerPackUpload], sent once the pack is
     * installed (or refused). [ok] true means the hub holds
     * the pack ([INSTALLED] or [ALREADY_PRESENT]): the device
     * marks its copy as a phone pack and stops announcing it.
     * [ok] false carries a [code]: [CONFLICT] (the id is held
     * with different content — the local pack stays
     * local-only), [INVALID] (malformed announcement),
     * [UNREADABLE] (a pulled file could not be served or did
     * not match its claim), or [INTERNAL]. A lost result
     * heals on reconnect: the device re-announces and the hub
     * answers `already_present`.
     */
    @Serializable
    data class StickerPackUploadResult(
        @SerialName("pack_id") val packId: String,
        @SerialName("ok") val ok: Boolean,
        @SerialName("code") val code: String? = null,
        @SerialName("message") val message: String? = null,
    ) {
        companion object {
            /** The pack was pulled and installed on the hub. */
            const val INSTALLED = "installed"

            /** The hub already held this exact pack. */
            const val ALREADY_PRESENT = "already_present"

            /** The id is held with different sticker content. */
            const val CONFLICT = "conflict"

            /** The announcement was malformed. */
            const val INVALID = "invalid"

            /** A sticker file could not be served or verified. */
            const val UNREADABLE = "unreadable"

            /** Anything else; [message] stays generic. */
            const val INTERNAL = "internal"
        }
    }

    /**
     * Tablet pack upload — client → server: rename a pack on
     * the hub. Answered with `action_result`
     * (`action: "rename_sticker_pack"`, `pack_id` echoed);
     * the re-broadcast snapshot is the confirmation every
     * linked device applies. Renaming a pack the hub does
     * not hold answers `ok: false`, code `unknown_pack`.
     */
    @Serializable
    data class RenameStickerPack(
        @SerialName("pack_id") val packId: String,
        @SerialName("title") val title: String,
    ) {
        /** Safe pack id, non-blank bounded title. */
        fun isValid(): Boolean =
            isSafePackComponent(packId) &&
                title.isNotBlank() &&
                title.trim().length <= MAX_SYNCED_STICKER_PACK_TITLE_CHARS
    }

    /**
     * Tablet pack upload — client → server: remove a pack
     * from the hub (and therefore from every linked device,
     * via the re-broadcast snapshot). Answered with
     * `action_result` (`action: "remove_sticker_pack"`,
     * `pack_id` echoed). Idempotent: removing a pack the hub
     * does not hold answers `ok: true` — it is gone either
     * way, which is what an offline-queued removal replayed
     * after another device removed it needs.
     */
    @Serializable
    data class RemoveStickerPack(
        @SerialName("pack_id") val packId: String,
    ) {
        /** Safe pack id. */
        fun isValid(): Boolean = isSafePackComponent(packId)
    }

    /**
     * Tablet pack upload — client → server: the pack display
     * order (pack ids, first first) the user chose on a
     * linked device. The hub drops ids it does not hold,
     * keeps unnamed packs after the named ones in their
     * current relative order, and re-broadcasts the order in
     * the snapshot. Answered with `action_result`
     * (`action: "reorder_sticker_packs"`).
     */
    @Serializable
    data class ReorderStickerPacks(
        @SerialName("order") val order: List<String> = emptyList(),
        /**
         * Relay Mix's spot in the order: empty = top,
         * otherwise the pack id above it. Null from an older
         * linked device: the hub keeps its own spot.
         */
        @SerialName("builtin_after_pack_id")
        val builtinAfterPackId: String? = null,
    ) {
        /** Bounded, safe, duplicate-free ids. */
        fun isValid(): Boolean =
            order.size <= MAX_SYNCED_STICKER_PACKS &&
                order.all { isSafePackComponent(it) } &&
                order.distinct().size == order.size &&
                (
                    builtinAfterPackId == null ||
                        builtinAfterPackId.isEmpty() ||
                        isSafePackComponent(builtinAfterPackId)
                    )
    }

    /**
     * Client → server: the active pack set the user chose on
     * a linked device (Kristin 2026-12-12). The hub drops ids
     * it does not hold, enforces the Free cap, and
     * re-broadcasts `active_pack_ids` in the snapshot.
     * Answered with `action_result`
     * (`action: "set_active_sticker_packs"`).
     */
    @Serializable
    data class SetActiveStickerPacks(
        @SerialName("active_pack_ids") val activePackIds: List<String> = emptyList(),
    ) {
        /** Bounded, safe, duplicate-free ids. */
        fun isValid(): Boolean =
            activePackIds.size <= MAX_SYNCED_STICKER_PACKS &&
                activePackIds.all { isSafePackComponent(it) } &&
                activePackIds.distinct().size == activePackIds.size
    }

    /**
     * Sticker recents sync (Kristin 2026-12-19) — one entry of
     * the Recently used sticker row: a built-in Relay Mix
     * sticker is its [file] alone (`1.webp`..`96.webp`, no
     * [packId] — every Relay Mix sticker maps to the same
     * emoji, so the file is the identity); a pack sticker is
     * its pack + file, with the emoji kept for the label. The
     * legacy built-in shape (both null, the old Twemoji emoji
     * alone) still parses so an older linked device's frame
     * is not malformed, but receivers drop those entries:
     * those stickers no longer exist.
     */
    @Serializable
    data class SyncedStickerRecent(
        @SerialName("pack_id") val packId: String? = null,
        @SerialName("file") val file: String? = null,
        @SerialName("emoji") val emoji: String,
    ) {
        /** Identity key, mirroring the picker's own. */
        val key: String
            get() = if (packId == null) "builtin:${file ?: emoji}" else "$packId/$file"

        /**
         * Emoji present and bounded; a pack sticker carries
         * both ids (safe names), a built-in its file alone
         * (safe name), or the legacy both-absent shape.
         */
        fun isValid(): Boolean =
            emoji.isNotBlank() &&
                emoji.length <= 64 &&
                when {
                    packId == null && file == null -> true
                    packId == null -> isSafePackComponent(file!!)
                    file == null -> false
                    else -> isSafePackComponent(packId) &&
                        isSafePackComponent(file)
                }
    }

    /**
     * Sticker recents sync — server → client: the hub's full
     * Recently used sticker row (`sticker_recents`, after every
     * snapshot and live on any change), with its last-write
     * marker. Last write wins (the maps-provider rule): a
     * receiver applies a frame whose [updatedAt] is newer than
     * its own, the hub wins a tie (a pre-sync list carries
     * marker 0, so the phone's row lands on tablet/desktop at
     * first sync), and a receiver holding a NEWER list pushes
     * it back with [SetStickerRecents]. An empty list is a real
     * state (cleared), so the frame always goes out.
     */
    @Serializable
    data class StickerRecents(
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("recents") val recents: List<SyncedStickerRecent> = emptyList(),
        @SerialName("updated_at") val updatedAt: Long = 0L,
    ) {
        /** Bounded, valid, duplicate-free entries; a sane marker. */
        fun isValid(): Boolean =
            updatedAt >= 0L &&
                recents.size <= MAX_SYNCED_STICKER_RECENTS &&
                recents.all { it.isValid() } &&
                recents.distinctBy { it.key }.size == recents.size
    }

    /**
     * Sticker recents sync — client → server: a linked device's
     * Recently used sticker row after a local send/clear (or a
     * newer-than-hub list pushed back on snapshot). The hub
     * applies it only when its marker is newer than the hub's
     * (a tie keeps the phone's row), answers `action_result`
     * (`action: "set_sticker_recents"`, code `stale` when
     * refused), and re-broadcasts [StickerRecents] to every
     * linked device.
     */
    @Serializable
    data class SetStickerRecents(
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("recents") val recents: List<SyncedStickerRecent> = emptyList(),
        @SerialName("updated_at") val updatedAt: Long = 0L,
    ) {
        /** Same shape rules as [StickerRecents]. */
        fun isValid(): Boolean = StickerRecents(recents, updatedAt).isValid()
    }

    // -- Phase 2: scheduled sends (SYNC_PROTOCOL.md, Phase 2) ----------

    /**
     * Relay Pro — the recurrence object (desktop contract,
     * `docs/pro-filters-recurring-sync.md`): [freq]
     * `daily`/`weekly`/`monthly`, [interval] 1–52, [weekdays]
     * weekly only (0 = Sunday … 6 = Saturday, absent = the first
     * send's weekday), [untilMs] the last allowed occurrence
     * (inclusive), [count] total occurrences including the first
     * (in a snapshot/live entry: the remaining count). [anchorDay]
     * is the hub's monthly anchor extra (see RecurrenceWire.kt).
     * The serializer reads the older string form too; [isValid]
     * is the contract check the hub refuses on.
     */
    @Serializable(with = RecurrenceWireSerializer::class)
    data class RecurrenceWire(
        val freq: String,
        val interval: Int = 1,
        val weekdays: List<Int>? = null,
        val untilMs: Long? = null,
        val count: Int? = null,
        val anchorDay: Int? = null,
    ) {
        /** Whether this value is inside the desktop contract's ranges. */
        fun isValid(): Boolean {
            val weekdaysValid = weekdays == null ||
                (weekdays.isNotEmpty() && weekdays.all { it in 0..6 })
            return freq in FREQS &&
                interval in 1..52 &&
                weekdaysValid &&
                (untilMs == null || untilMs > 0) &&
                (count == null || count in 1..1000) &&
                (anchorDay == null || anchorDay in 1..31)
        }

        companion object {
            private val FREQS = setOf("daily", "weekly", "monthly")
        }
    }

    /**
     * Client → server: schedule a text message in an existing
     * conversation for [sendAt] (epoch millis). [clientMessageId] is
     * a UUID v4 generated by the desktop per schedule attempt — a
     * retry of the same schedule REUSES it, which is what makes the
     * retry safe (the phone dedups on it; see SyncMessageSource).
     * The phone resolves the recipients from the conversation, exactly
     * as for `send_message`, and schedules through its own scheduler.
     */
    @Serializable
    data class ScheduleMessage(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("body") val body: String,
        @SerialName("send_at") val sendAt: Long,
        /**
         * Relay Pro — how the schedule repeats after it sends:
         * the [RecurrenceWire] object. Absent / null = one-time
         * (byte-identical to the pre-Pro frame). A present but
         * out-of-contract value is refused (`message_failed`
         * `invalid_request`), never silently scheduled one-time;
         * a recognised value without Pro on the hub is refused
         * `pro_required`. An older hub ignores the field and
         * schedules one-time — the ack's [MessageScheduled.recurrence]
         * echo is how the sender learns which happened.
         */
        @SerialName("recurrence") val recurrence: RecurrenceWire? = null,
    )

    /**
     * Server → client: the phone scheduled the message — the ack to
     * `schedule_message`, matched by [clientMessageId]. [messageId]
     * is the phone's scheduled-row id for a fresh or pending
     * schedule, or the sent message row's id when the key already
     * fired (the dedup returning the stored row). [sendAt] echoes
     * the scheduled time in epoch millis. The message itself arrives
     * later via `message_new`, carrying [clientMessageId] so the
     * desktop reconciles it with the scheduled row.
     */
    @Serializable
    data class MessageScheduled(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("message_id") val messageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("send_at") val sendAt: Long,
        /**
         * Relay Pro — echo of the recurrence the hub actually
         * stored, or absent for a one-time schedule. A sender
         * that asked for a repeat and sees no (or a different)
         * echo is talking to an older hub that scheduled
         * one-time only, and must not claim a series exists —
         * a repeat never silently downgrades.
         */
        @SerialName("recurrence") val recurrence: RecurrenceWire? = null,
    )

    /**
     * Client → server: cancel the scheduled message keyed by
     * [clientMessageId]. Idempotent: an unknown key (already
     * cancelled, deleted, or never scheduled) and a key whose
     * message already fired both ack as cancelled — the schedule is
     * gone either way. After a cancel the key is free: a later
     * `schedule_message` with the same key creates a fresh schedule.
     */
    @Serializable
    data class CancelScheduled(
        @SerialName("client_message_id") val clientMessageId: String,
    )

    /**
     * Server → client: the scheduled message is cancelled — the ack
     * to `cancel_scheduled`, matched by [clientMessageId]. A genuine
     * internal failure answers `message_failed` instead, with an
     * empty `conversation_id` (a cancel carries no conversation).
     *
     * Round 71 — also the ack to `cancel_scheduled_by_id`,
     * matched by [messageId] when present: a phone-created schedule
     * has no client key, so [clientMessageId] is absent there and
     * the ack carries only `message_id`. The desktop matches by
     * `message_id` when the field is present, else by
     * `client_message_id`.
     */
    @Serializable
    data class ScheduleCancelled(
        @SerialName("client_message_id") val clientMessageId: String? = null,
        @SerialName("message_id") val messageId: String? = null,
    )

    /**
     * Round 71 — server → client: the FULL pending-schedule
     * snapshot (the phone-originated listing). Sent after every
     * snapshot (right after `presence_snapshot`, before
     * `custom_categories`), on every `sync_request`, so a linked
     * device learns the phone's pending schedules without waiting
     * for a change. The phone is the source of truth, so the
     * receiver replaces its view of phone-originated schedules
     * with this one wholesale — an empty list means nothing is
     * pending, and clears the receiver's phone-originated
     * entries. [entries] is earliest-send first. Schedules the
     * desktop itself created are NOT in here: the desktop already
     * tracks those by their client key (reconciled via
     * `message_scheduled` / `message_new`), so the snapshot is
     * exactly the set the desktop cannot otherwise learn.
     */
    @Serializable
    data class ScheduledMessages(
        @SerialName("entries") val entries: List<ScheduledMessageEntry>,
    )

    /**
     * Round 71 — one entry of [ScheduledMessages]: one pending
     * scheduled row the phone created. [messageId] is the phone's
     * scheduled-row id as a decimal string — the key the desktop
     * cancels by, and the key it tracks the entry under.
     * [conversationId] is the hub conversation id as a decimal
     * string; [body] is the text (empty for an image-only MMS
     * schedule); [sendAt] is the scheduled time in epoch millis;
     * [state] is always `"pending"` (sent, failed, cancelled and
     * interrupted rows never appear here). [hasAttachments] is
     * true for an MMS schedule — the desktop shows it as such,
     * it never renders it as a text-only schedule. A schedule
     * with attachments is still cancellable by [messageId],
     * exactly like a text one.
     */
    @Serializable
    data class ScheduledMessageEntry(
        @SerialName("message_id") val messageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("body") val body: String,
        @SerialName("send_at") val sendAt: Long,
        @SerialName("state") val state: String,
        @SerialName("has_attachments") val hasAttachments: Boolean = false,
        /**
         * Relay Pro — the pending occurrence's repeat rule,
         * absent for one-time; [sendAt] is the next occurrence
         * and the rule's count the remaining occurrences. The
         * snapshot is authoritative: absent means one-time. A
         * phone-created series' spawned occurrence is a new row
         * with a new [messageId] and appears here (and in
         * [ScheduledMessageNew]); a linked-device series stays
         * with its originator's own record (it advances it
         * locally) and cancels by its client key. Cancelling
         * the pending occurrence cancels the series.
         */
        @SerialName("recurrence") val recurrence: RecurrenceWire? = null,
    )

    /**
     * Round 71 — client → server: cancel the scheduled message
     * with the phone's row id ([messageId], decimal string) — the
     * cancel for a schedule the PHONE created, which has no client
     * key to cancel by. Idempotent like [CancelScheduled]: an
     * unknown id (already cancelled, deleted, or never scheduled),
     * an id whose message already fired, and — for a session
     * that did not declare `supports_vault_conversations` —
     * an id in a Vault conversation all ack as cancelled: the
     * schedule is gone, or was never that session's to cancel.
     * A declaring session cancels a Vault schedule for real. Only a genuine internal failure
     * answers `message_failed`.
     */
    @Serializable
    data class CancelScheduledById(
        @SerialName("message_id") val messageId: String,
    )

    /**
     * Round 72 — server → client: one phone-created schedule just
     * appeared. The live twin of one [ScheduledMessages] entry —
     * same fields, same meanings — minus `has_attachments` (the
     * live frame carries no attachment flag; the next snapshot
     * corrects it). Broadcast to every authenticated session when
     * the phone creates a schedule, so linked devices learn it
     * without waiting for the next (re)connect. [messageId] is the
     * phone's scheduled-row id as a decimal string — the key the
     * receiver tracks and cancels by; [state] is always
     * `"pending"`. Only phone-created schedules cross: a row
     * carrying a client key is a linked device's own schedule,
     * which it already tracks by that key.
     */
    @Serializable
    data class ScheduledMessageNew(
        @SerialName("message_id") val messageId: String,
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("body") val body: String,
        @SerialName("send_at") val sendAt: Long,
        @SerialName("state") val state: String,
        /**
         * Relay Pro — the repeat rule, as on
         * [ScheduledMessageEntry.recurrence]. When a
         * phone-created recurring occurrence fires, the hub
         * broadcasts `scheduled_message_cancelled` for the
         * fired row id (the pending row is gone; the sent
         * message arrives via `message_new`) and this frame
         * for the spawned next occurrence under its new row id.
         * When the series ends, no new frame follows.
         */
        @SerialName("recurrence") val recurrence: RecurrenceWire? = null,
    )

    /**
     * Round 72 — server → client: the phone-created schedule with
     * the phone's row id [messageId] is gone. Broadcast to every
     * authenticated session when a schedule is cancelled on the
     * phone, deleted from its Scheduled Messages screen, or
     * cancelled by a linked device by row id — so every other
     * linked device drops it without waiting for the next
     * (re)connect. A session may receive this for its own cancel
     * too (the broadcast rides alongside the `schedule_cancelled`
     * ack); both mean "gone". The receiver removes the entry keyed
     * by [messageId] and ignores an unknown id — the snapshot is
     * the reconciler, and the next (re)connect re-sends the full
     * state.
     */
    @Serializable
    data class ScheduledMessageCancelled(
        @SerialName("message_id") val messageId: String,
    )

    // -- Slice 5: contact sync (SYNC_PROTOCOL.md, Slice 5) -----------

    /**
     * Client → server: re-fetch the full contact snapshot without
     * touching messages (Settings retry, or the engine's repair path
     * after a `contacts_error`). No payload. The phone answers with
     * `contacts` batches, or `contacts_error`.
     */
    @Serializable
    data object ContactsRequest

    /**
     * Client → server: one contact photo. [address] is the normalized
     * number, exactly as it appears in the CONTACT payload — the
     * phone resolves it with the same `PhoneLookup` the UI uses. The
     * answer reuses the Slice 4 frames: `attachment_chunk` ×N under
     * the `avatar:<number>` id, or `attachment_error`
     * `unknown_attachment` (one code for no contact / no photo /
     * unreadable stream — the paired desktop already knows
     * `has_photo` from the CONTACT payload, so the error reveals
     * nothing new).
     */
    @Serializable
    data class AvatarRequest(
        @SerialName("address") val address: String,
    )

    /**
     * Server → client: one batch of the contact snapshot (100 per
     * batch), display-name order. The desktop upserts each batch;
     * when a batch has `has_more: false` the snapshot is complete
     * and the desktop prunes local numbers absent from it. An empty
     * snapshot still sends one empty batch — the prune signal.
     */
    @Serializable
    data class Contacts(
        @SerialName("contacts") val contacts: List<SyncedContact>,
        @SerialName("has_more") val hasMore: Boolean,
    )

    /**
     * Server → client: one contact changed (live delta) or was
     * added. Upsert by phones. [removedPhones] appears only when
     * the contact lost numbers — the desktop deletes those rows, so
     * a removed number does not linger until the next full snapshot.
     */
    @Serializable
    data class ContactUpdated(
        @SerialName("contact") val contact: SyncedContact,
        @SerialName("removed_phones") val removedPhones: List<String>? = null,
    )

    /**
     * Server → client: one contact deleted (live delta). [phones]
     * are the contact's last-known numbers; the desktop deletes
     * those rows (and their avatar files).
     */
    @Serializable
    data class ContactDeleted(
        @SerialName("phones") val phones: List<String>,
    )

    /**
     * Server → client: the phone cannot sync contacts right now.
     * Separate from `sync_error` by design — message sync proceeds
     * regardless. The desktop shows the reason in Settings → Linked
     * devices with a Retry (which sends `contacts_request`); it does
     * not touch the SyncDialog state.
     */
    @Serializable
    data class ContactsError(
        @SerialName("code") val code: String,
        @SerialName("message") val message: String,
    ) {
        companion object {
            /** READ_CONTACTS missing on the phone. */
            const val HUB_NO_CONTACTS_ACCESS = "hub_no_contacts_access"

            /** Anything else; [ContactsError.message] stays generic, never a stack trace. */
            const val INTERNAL = "internal"
        }
    }

    // -- Create conversation (SYNC_PROTOCOL.md, Create conversation) ---

    /**
     * Client → server: create a conversation for [addresses] (one
     * number = a 1:1 conversation, several = a group) and name it
     * [customName] when one was typed. [addresses] are normalized
     * number strings; [customName] absent or blank means an unnamed
     * group (it shows member names, as on the phone). There is NO
     * `client_message_id`: the phone's `findOrCreate` is idempotent
     * for the same member set — a retry returns the existing
     * conversation, never a duplicate — so no dedup key is needed.
     */
    @Serializable
    data class CreateConversation(
        @SerialName("addresses") val addresses: List<String>,
        @SerialName("custom_name") val customName: String? = null,
    )

    /**
     * Server → client: the conversation was created (or already
     * existed for the same member set) — the ack to
     * `create_conversation`. [conversation] is the full
     * `SyncedConversation`, the exact same shape as one entry in
     * the `conversations` batches, so the desktop opens it the same
     * way it opens any synced conversation. A failure answers
     * `action_result` with `action: "create_conversation"` and
     * `ok: false` instead — no `conversation_id` (none exists yet).
     */
    @Serializable
    data class ConversationCreated(
        @SerialName("conversation") val conversation: SyncedConversation,
    )

    // -- Round 3: contact photo (SYNC_PROTOCOL.md, Contact photo) -----

    /**
     * Client → server: set one contact's photo. [address] is the
     * normalized number, exactly as it appears in the CONTACT
     * payload — the phone resolves it with the same `PhoneLookup`
     * the UI uses. [photoBase64Url] is the prepared 512 px JPEG as
     * base64url (the protocol's byte alphabet, like the chunk
     * frames), in ONE frame — a 512 px JPEG is small (tens of KB),
     * so the Slice 4 chunking is not needed. The phone answers
     * `action_result` (`action: "set_contact_photo"`, the address
     * echoed, `ok` + `code` / `message` on refusal — no contact for
     * the number, or the phone lacks the contacts-write
     * permission). The desktop applies the photo locally first, so
     * a refusal keeps the local choice and only shows the reason.
     */
    @Serializable
    data class SetContactPhoto(
        @SerialName("address") val address: String,
        @SerialName("photo_base64url") val photoBase64Url: String,
    )

    // -- Live calls: call signaling + dial (SYNC_PROTOCOL.md, Live calls) --

    /**
     * Server → client: the phone started ringing. Sent together
     * with a `call_state` `ringing` for the same transition — the
     * announcement carries the [timestamp] (epoch millis, when
     * the ring was observed), the state frame carries the state.
     * [number] is "" when the number is unknown: a withheld
     * number, or a phone without READ_CALL_LOG (since Android 9
     * the platform passes an empty number to listeners that lack
     * it).
     */
    @Serializable
    data class IncomingCall(
        @SerialName("number") val number: String,
        @SerialName("timestamp") val timestamp: Long,
    )

    /**
     * Server → client: the phone's call state changed — sent on
     * EVERY transition (ringing, active, ended), broadcast to
     * every authenticated session. [number] is the number of the
     * call in progress, "" when unknown (an outgoing call dialed
     * on the phone has no number to report — the platform only
     * reports a number while ringing).
     */
    @Serializable
    data class CallState(
        @SerialName("state") val state: String,
        @SerialName("number") val number: String,
    ) {
        companion object {
            /** The phone is ringing (an incoming call). */
            const val RINGING = "ringing"

            /** The phone dialed out (off-hook, not yet answered). */
            const val DIALING = "dialing"

            /** A call is off-hook (an incoming call answered). */
            const val ACTIVE = "active"

            /** The call ended (hung up, missed, or rejected). */
            const val ENDED = "ended"
        }
    }

    /**
     * Client → server: place a cellular call on the phone. The
     * phone dials [number] with ACTION_CALL + CALL_PHONE and
     * answers `dial_result`. The resulting off-hook transition
     * also arrives as `call_state` `dialing`, so the desktop sees
     * its own dial land (the answer itself comes over Bluetooth
     * HFP, or never — Android reports no answer moment for a
     * dialed call).
     */
    @Serializable
    data class DialRequest(
        @SerialName("number") val number: String,
    )

    /**
     * Server → client: the ack to `dial_request`. [ok] `false`
     * means the phone did not dial — [error] is a short
     * snake_case code, never a stack trace. A refused dial is
     * never a protocol violation — the socket stays up.
     */
    @Serializable
    data class DialResult(
        @SerialName("ok") val ok: Boolean,
        @SerialName("error") val error: String? = null,
    ) {
        companion object {
            /** CALL_PHONE is not granted on the phone. */
            const val PERMISSION_DENIED = "permission_denied"

            /** The request carried no usable number (blank). */
            const val NO_NUMBER = "no_number"

            /** Anything else: no dialer installed, or the OS refused. */
            const val FAILED = "failed"
        }
    }

    /**
     * Client → server: end the current call on the phone. No
     * payload — the phone ends whatever call is in progress (the
     * foreground call, else the first ACTIVE / DIALING / PULLING
     * / RINGING / ON_HOLD call) and answers `end_call_result`.
     * The resulting hangup also arrives as `call_state` `ended`,
     * so the desktop sees its own end land. Needs only
     * ANSWER_PHONE_CALLS on the phone — no default-dialer role,
     * no Bluetooth.
     */
    @Serializable
    data object EndCallRequest

    /**
     * Server → client: the ack to `end_call_request`. [ok] `false`
     * means the phone did not end a call — [error] is a short
     * snake_case code, never a stack trace. A refused end is
     * never a protocol violation — the socket stays up.
     */
    @Serializable
    data class EndCallResult(
        @SerialName("ok") val ok: Boolean,
        @SerialName("error") val error: String? = null,
    ) {
        companion object {
            /** ANSWER_PHONE_CALLS is not granted on the phone. */
            const val PERMISSION_DENIED = "permission_denied"

            /** No call is in progress, so there is nothing to end. */
            const val NO_CALL = "no_call"

            /** Anything else: no telephony, or the OS refused. */
            const val FAILED = "failed"
        }
    }

    // -- Category mutes (SYNC_PROTOCOL.md, Category mutes) ------------

    /**
     * Server → client: the FULL set of muted categories, as
     * lowercase wire strings (`"personal"`, `"otp"`,
     * `"promotional"`, `"transactions"`, `"other"`). Sent after
     * every snapshot (right after `sync_complete`) and whenever
     * the set changes on the phone — the phone is the source of
     * truth, so the desktop replaces its own list with this one
     * wholesale (an empty list means nothing is muted). Sorted,
     * so the frame is stable.
     */
    @Serializable
    data class CategoryMutes(
        @SerialName("muted_categories") val mutedCategories: List<String>,
    )

    /**
     * Client → server: mute / unmute one category. [category] is
     * a lowercase wire string; [muted] is REQUIRED (like
     * `set_muted`'s `value` — a missing flag is malformed, never
     * a silent unmute). An unknown category is refused with
     * `action_result` `ok: false` `invalid_request` — the phone
     * applies nothing and the desktop reverts its optimistic
     * change. A successful apply goes through AppSettings, so
     * every session's collector sees the change and broadcasts
     * the updated set back via `category_mutes`.
     */
    @Serializable
    data class SetCategoryMuted(
        @SerialName("category") val category: String,
        @SerialName("muted") val muted: Boolean,
    )

    // -- Round 67 item 14: custom category sync (SYNC_PROTOCOL.md, Custom category sync) --

    /**
     * Server → client: one user-created category, as the desktop /
     * tablet renders its tab. [id] is the hub's Room id as a
     * decimal string (the wire carries ids as strings, like
     * conversation ids); [color] is the wire `"#RRGGBB"` of the
     * category's ARGB colour, or null when the category has none
     * (the tab renders in the theme colours); [sortOrder] is the
     * dense position in the user's order — the list is in this
     * order, so the tabs render in the same order as the phone's.
     */
    @Serializable
    data class SyncedCustomCategory(
        @SerialName("id") val id: String,
        @SerialName("name") val name: String,
        @SerialName("color") val color: String? = null,
        @SerialName("sort_order") val sortOrder: Int,
        /**
         * Categories overhaul — the view rules + exclusions (see
         * [ManagedCategoryWire]); absent from an older hub reads
         * as today's behaviour. [clientId] echoes a
         * desktop/tablet-created category's `client_id` once, so
         * the creator adopts the hub id without duplicating.
         */
        @SerialName("only_unread") val onlyUnread: Boolean = false,
        @SerialName("include_muted") val includeMuted: Boolean = true,
        @SerialName("excluded_conversation_ids")
        val excludedConversationIds: List<String> = emptyList(),
        @SerialName("client_id") val clientId: String? = null,
    )

    /**
     * Categories overhaul — one category in the management set
     * (the desktop contract, docs/category-manage-sync.md in
     * relay-desktop): built-ins and customs together in pill
     * order. [key] is `builtin:<wire>` / `custom:<id>`; [id] is
     * the hub custom id, or null with [clientId] for a category
     * created on the sending device; [builtin] is the wire key
     * for built-ins. [onlyUnread] / [includeMuted] are the view
     * rules, [excludedConversationIds] the chats kept out even
     * when the classifier or a filter rule files them there,
     * [includedConversationIds] the explicitly included chats,
     * [muted] mirrors the category mute.
     */
    @Serializable
    data class ManagedCategoryWire(
        @SerialName("key") val key: String,
        @SerialName("kind") val kind: String,
        @SerialName("id") val id: String? = null,
        @SerialName("client_id") val clientId: String? = null,
        @SerialName("builtin") val builtin: String? = null,
        @SerialName("name") val name: String,
        @SerialName("color") val color: String? = null,
        @SerialName("sort_order") val sortOrder: Int = 0,
        @SerialName("only_unread") val onlyUnread: Boolean = false,
        @SerialName("include_muted") val includeMuted: Boolean = true,
        @SerialName("muted") val muted: Boolean = false,
        @SerialName("included_conversation_ids")
        val includedConversationIds: List<String> = emptyList(),
        @SerialName("excluded_conversation_ids")
        val excludedConversationIds: List<String> = emptyList(),
    )

    /**
     * Categories overhaul — client → server: replace the hub's
     * whole managed category set (`set_custom_categories`, the
     * twin of `set_custom_filters`). Array order is the pill
     * order across built-ins and customs. A built-in missing
     * from the set is malformed (built-ins are never deleted):
     * the hub refuses the frame and keeps last-known. A known
     * custom the set omits was deleted on the sender. Success
     * answers `action_result` plus the authoritative
     * `custom_categories` snapshot (with `builtins`), which is
     * the acknowledgement every device converges on.
     */
    @Serializable
    data class SetCustomCategories(
        @SerialName("categories") val categories: List<ManagedCategoryWire>,
    )

    /**
     * Server → client: one conversation's EFFECTIVE category
     * membership — the categories the phone's list shows it in,
     * as computed on the hub. [categories] holds storage keys
     * (`"builtin:personal"` / `"custom:<id>"`, the same keys as
     * `conversations.categoryOrder`): the explicitly assigned
     * built-ins plus the explicitly assigned customs for this
     * conversation. Only conversations WITH an explicit
     * assignment appear in [CustomCategories.assignments], so the
     * frame stays small; a conversation with no explicit
     * assignment is absent, and the client falls back to its own
     * classifier for it. A conversation assigned only to custom
     * categories carries no `builtin:` key and shows in no
     * built-in tab. The client renders the membership verbatim
     * and never re-derives the override. The same keys are what a
     * client sends back in [SetConversationCategories].
     */
    @Serializable
    data class SyncedCategoryAssignment(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("categories") val categories: List<String>,
    )

    /**
     * Server → client: the FULL custom-category state — every
     * custom category in the user's order plus every explicitly
     * assigned conversation's effective membership. Sent after
     * every snapshot (right after `sync_complete`, next to
     * `category_mutes`) and whenever anything in it changes on
     * the phone — a create / rename / reorder / delete, or an
     * assign / unassign (including one applied from a linked
     * device's `set_conversation_categories`). The phone is the
     * source of truth, so the client replaces its own state with
     * this one wholesale (an empty list means no custom
     * categories exist).
     */
    @Serializable
    data class CustomCategories(
        @SerialName("categories") val categories: List<SyncedCustomCategory>,
        @SerialName("assignments") val assignments: List<SyncedCategoryAssignment>,
        /**
         * Relay Pro — the user's custom filter rules, in creation
         * order (first matching enabled rule wins). Absent from
         * an older hub = no rules known; older clients ignore
         * the field. The receiver replaces its rule set with
         * this one wholesale, like the categories above it.
         */
        @SerialName("filter_rules") val filterRules: List<SyncedFilterRule> = emptyList(),
        /**
         * Categories overhaul — the built-in categories in the
         * same managed shape (display name, colour, pill order,
         * view rules, exclusions), so a linked device renders
         * the one unified order. Absent from an older hub.
         */
        @SerialName("builtins") val builtins: List<ManagedCategoryWire> = emptyList(),
    )

    /**
     * Relay Pro — one custom filter rule on the wire: a
     * conversation matching [matchType] / [matchValue] files into
     * [target] instead of the classifier's category.
     * [matchType] is `"sender"` (sender name / number fragment),
     * `"keyword"` (text in the latest message), or `"category"`
     * ([matchValue] is then a built-in wire key:
     * `personal` / `otp` / `promotional` / `transactions` /
     * `other`). [target] is a category key in the
     * [SyncedCategoryAssignment] alphabet (`"builtin:<wire>"` /
     * `"custom:<hub category id>"`). [id] is the hub's rule id
     * as a decimal string; a client creating a rule sends its
     * local id (or a fresh positive id) and the hub preserves
     * it. Manual assignment beats rules; rules beat the
     * classifier; the first enabled matching rule wins.
     */
    @Serializable
    data class SyncedFilterRule(
        @SerialName("id") val id: String,
        @SerialName("match_type") val matchType: String,
        @SerialName("match_value") val matchValue: String,
        @SerialName("target") val target: String,
        @SerialName("enabled") val enabled: Boolean = true,
        /** Optional user label; absent from an older peer. */
        @SerialName("name") val name: String? = null,
    )

    /**
     * Relay Pro — client → server: replace the hub's custom
     * filter rules wholesale (last writer wins; the list is in
     * creation order). The hub validates the whole set before
     * applying anything (at most 100 rules; match values
     * non-blank, at most 200 chars; known match type; target a
     * known built-in or an existing custom category; ids
     * positive and unique): any failure answers `action_result`
     * `ok: false` code `invalid_request` and nothing applies.
     * Without Pro on the hub, only a set that creates nothing
     * new — empty, or every rule disabled — is accepted (so a
     * lapsed user can still switch rules off from a linked
     * device); anything else answers `pro_required`. Success
     * answers `action_result` `ok: true`, and the new state
     * then broadcasts to every session via `custom_categories`
     * (with `filter_rules`) — that broadcast is the
     * confirmation every device converges on. An older hub
     * does not know this frame type and ignores it; the sender
     * must treat a missing broadcast as not applied.
     */
    @Serializable
    data class SetCustomFilterRules(
        @SerialName("filter_rules") val filterRules: List<SyncedFilterRule>,
    )

    /**
     * Relay Pro — one custom filter rule in the desktop contract's
     * canonical shape (`custom_filters` / `set_custom_filters`):
     * [kind] `sender`/`keyword`/`category`, [pattern] the match
     * value (a category rule's pattern is a built-in wire key),
     * [targetCategoryKey] `builtin:<wire>` or `custom:<id>`,
     * [sortOrder] the dense position (first match wins), [name]
     * the optional user label. [id] is the hub row id as a string,
     * or a desktop-minted `filter-…` id for a rule the hub has not
     * stored yet (the hub assigns a row id and the snapshot
     * acknowledgement carries it back).
     */
    @Serializable
    data class CustomFilterWire(
        @SerialName("id") val id: String,
        @SerialName("name") val name: String? = null,
        @EncodeDefault @SerialName("enabled") val enabled: Boolean = true,
        @SerialName("kind") val kind: String,
        @SerialName("pattern") val pattern: String,
        @SerialName("target_category_key") val targetCategoryKey: String,
        @EncodeDefault @SerialName("sort_order") val sortOrder: Int = 0,
    )

    /**
     * Relay Pro — server → client: the FULL custom-filter rule
     * set (`custom_filters`), sent on (re)connect after
     * `sync_complete`, on every change, and as the
     * acknowledgement of `set_custom_filters` (including after a
     * refusal, so the sender converges on the hub's set). Replaces
     * the receiver's set wholesale; an empty [rules] list means no
     * rules. The older tablet shape (`filter_rules` inside
     * `custom_categories`) still rides alongside for older peers.
     */
    @Serializable
    data class CustomFilters(
        @SerialName("rules") val rules: List<CustomFilterWire>,
    )

    /**
     * Relay Pro — client → server: replace the hub's filter rules
     * wholesale (`set_custom_filters`, the desktop contract).
     * Malformed entries drop individually and duplicate ids keep
     * the last, mirroring the snapshot parser; the hub persists
     * the rest, applies it to its own filing, and answers
     * `action_result` plus the authoritative `custom_filters`
     * snapshot. Without Pro on the hub, only a set that creates
     * and edits nothing (deletions and switch-offs of existing
     * rules) is accepted; anything else answers `pro_required`
     * with the snapshot still sent.
     */
    @Serializable
    data class SetCustomFilters(
        @SerialName("rules") val rules: List<CustomFilterWire>,
    )

    /**
     * Client → server: replace one conversation's EXPLICIT
     * category assignment wholesale — the same whole set the
     * phone's own assignment picker saves. [categories] holds
     * the [SyncedCategoryAssignment] keys (`"builtin:<wire>"` /
     * `"custom:<id>"`) and is REQUIRED: a missing list is
     * malformed, never a silent clear. An EMPTY list clears the
     * explicit assignment entirely — the conversation falls back
     * to its classifier category. The hub validates the whole
     * set before applying anything: an unknown conversation
     * (or a Vault conversation, for a non-declaring session)
     * answers `action_result` `ok: false` code
     * `unknown_conversation`, and a malformed key or an unknown
     * built-in / custom category answers `invalid_request` —
     * either way nothing is applied and the client reverts its
     * optimistic change. A successful apply is answered with
     * `action_result` (the conversation id echoed), and the new
     * state then broadcasts back to every session via
     * `custom_categories` — that broadcast, not the ack, is the
     * confirmation every linked device converges on.
     */
    @Serializable
    data class SetConversationCategories(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("categories") val categories: List<String>,
    )

    // -- Round 57: maps provider sync (SYNC_PROTOCOL.md, Maps provider sync) --

    /**
     * The maps-provider wire alphabet — the desktop's values, not
     * the phone enum's names: the desktop already stores these
     * (`parseMapsProvider`), so the wire reuses them instead of
     * inventing a second spelling. Explicit, never
     * `name.lowercase()`: the wire alphabet is fixed, and an
     * unknown string is refused at apply time, never a crash.
     */
    object MapsProviderWire {
        /** A plain `geo:` intent — Android resolves it. */
        const val SYSTEM = "system"

        /** The Google Maps app when installed, otherwise the web version. */
        const val GOOGLE = "google"

        /** Apple Maps on the web — there is no Apple Maps app for Android. */
        const val APPLE = "apple"

        /** An OpenStreetMap app when installed, otherwise openstreetmap.org. */
        const val OSM = "osm"
    }

    /**
     * Server → client: the phone's maps-provider choice plus its
     * write marker. [provider] is a [MapsProviderWire] string;
     * [updatedAt] is the epoch-millis marker of the last write of
     * that value (0 = never written, still the default). Sent after
     * every snapshot (right after `sync_complete`, next to
     * `category_mutes`) and whenever the choice changes on the
     * phone — the desktop applies it when the marker is newer than
     * its own, or equal (the phone wins ties), and pushes its own
     * newer value back when its marker is newer.
     */
    @Serializable
    data class MapsProvider(
        @SerialName("provider") val provider: String,
        @SerialName("updated_at") val updatedAt: Long,
    )

    /**
     * Client → server: set the maps provider on the phone.
     * [provider] is a [MapsProviderWire] string; [updatedAt] is
     * REQUIRED (like `set_muted`'s `value` — a missing marker is
     * malformed, never an undated write). The phone applies it
     * only when the marker is strictly newer than its stored one
     * (ties stay with the phone) and answers with `action_result`;
     * a stale marker answers `ok: false` code `stale`, an unknown
     * provider `ok: false` code `invalid_request`. A successful
     * apply goes through AppSettings, so every session's collector
     * sees the change and broadcasts the updated value back via
     * `maps_provider`.
     */
    @Serializable
    data class SetMapsProvider(
        @SerialName("provider") val provider: String,
        @SerialName("updated_at") val updatedAt: Long,
    )

    /**
     * Round 62 — client → server: set (or clear, with `color` null /
     * absent) one conversation's per-chat accent. The color is the
     * wire `"#RRGGBB"` of [com.relay.sms.sync.SyncedConversation.chatColor];
     * the hub answers with `action_result` (`ok: false` code
     * `invalid_request` for a malformed color) and the applied color
     * rides back to every session on the next `conversation_updated`
     * — which is the confirmation, and what carries the color to the
     * other linked devices. Last write wins, no marker: a color
     * change is a single conversation-row write, and the row's
     * `conversation_updated` is the ordering.
     *
     * Round 71 item 14 — [gradient] is the optional gradient preset
     * id (`olive`, `blue`, `violet`, `teal`; null / absent clears
     * the gradient). A malformed (unknown) id is `invalid_request`
     * too. Colour and gradient are mutually exclusive on the row:
     * setting one clears the other, so a frame carrying both
     * applies the gradient and clears the colour — a client that
     * wants a gradient sends `color: null, gradient: <id>`, and a
     * client that wants a solid sends `color: <hex>` with no
     * gradient. An older hub ignores the unknown `gradient` key
     * (`ignoreUnknownKeys`) and applies the colour only.
     */
    @Serializable
    data class SetChatColor(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("color") val color: String? = null,
        @SerialName("gradient") val gradient: String? = null,
    )

    /**
     * Round 72 — sets one conversation's chat background, in
     * either direction (SYNC_PROTOCOL.md, "Chat background
     * sync"). [conversationId] is the hub conversation id as a
     * decimal string (the protocol rule). [kind] is `"image"` |
     * `"color"` | `"clear"` ([ChatBackgroundKind]): an image
     * carries [imageB64] — the downscaled JPEG as STANDARD
     * base64 — plus the optional [brightness] (0–100, the local
     * 0.0–1.0 dimming; absent = the per-theme default); a solid
     * colour carries [color] as `"#RRGGBB"` and no image; a
     * clear carries neither and removes the background (and the
     * stored image file). Backgrounds only — a gradient never
     * rides this frame. The hub answers with `action_result`
     * (`action: "set_chat_background"`, the conversation id
     * echoed) and forwards the applied frame to every
     * authenticated session; the hub also sends one frame per
     * conversation with a non-default background after every
     * snapshot. A malformed frame (an unknown kind, a bad
     * colour, bad base64, a non-JPEG or oversized image, a
     * brightness outside 0–100) answers `ok: false` code
     * `invalid_request`; an unknown conversation (or a Vault
     * conversation, for a non-declaring session) answers
     * `unknown_conversation`.
     */
    @Serializable
    data class SetChatBackground(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("kind") val kind: String,
        @SerialName("color") val color: String? = null,
        @SerialName("image_b64") val imageB64: String? = null,
        @SerialName("brightness") val brightness: Int? = null,
    )

    // -- Round 36 phase 2: notes sync (SYNC_PROTOCOL.md, Notes sync) --

    /** Server → client: one batch of the note snapshot (100 per batch). */
    @Serializable
    data class Notes(
        @SerialName("notes") val notes: List<SyncedNote>,
        @SerialName("has_more") val hasMore: Boolean,
    )

    /**
     * Server → client: one page of one note's entries, newest first.
     * [nextBeforeId] is passed back as `before_id` for the next page;
     * absent when [hasMore] is false.
     */
    @Serializable
    data class NoteMessagesBatch(
        @SerialName("note_id") val noteId: String,
        @SerialName("messages") val messages: List<SyncedNoteMessage>,
        @SerialName("has_more") val hasMore: Boolean,
        @SerialName("next_before_id") val nextBeforeId: String? = null,
    )

    /**
     * Server → client: the note a `create_note` just made — the full
     * row, sent to the requesting session only. The other sessions
     * learn about it via `note_new`.
     */
    @Serializable
    data class NoteCreated(
        @SerialName("note") val note: SyncedNote,
    )

    /** Server → client: a note was created (pushed to the OTHER sessions). */
    @Serializable
    data class NoteNew(
        @SerialName("note") val note: SyncedNote,
    )

    /** Server → client: a note row changed — the full row is sent. */
    @Serializable
    data class NoteUpdated(
        @SerialName("note") val note: SyncedNote,
    )

    /** Server → client: a note was deleted. */
    @Serializable
    data class NoteDeleted(
        @SerialName("note_id") val noteId: String,
    )

    /** Server → client: one live note entry (a burst arrives as several frames). */
    @Serializable
    data class NoteMessageNew(
        @SerialName("message") val message: SyncedNoteMessage,
    )

    /** Server → client: a note entry was deleted. */
    @Serializable
    data class NoteMessageDeleted(
        @SerialName("note_id") val noteId: String,
        @SerialName("message_id") val messageId: String,
    )

    /**
     * Server → client: a note entry's text was edited — the full row
     * is sent (the client upserts it, so the "Edited" marker and the
     * new body land together). This is also the success signal for
     * `edit_note_message`: the broadcast goes to ALL sessions,
     * including the requester.
     */
    @Serializable
    data class NoteMessageUpdated(
        @SerialName("message") val message: SyncedNoteMessage,
    )

    /**
     * Client → server: create a note. [clientNoteId] is the client's
     * UUID dedup key: the hub stores it on the row, so a retried
     * create lands on the same note instead of duplicating it.
     * Answered by `note_created`, or `action_result` `ok: false`
     * (`action: "create_note"`) on failure.
     */
    @Serializable
    data class CreateNote(
        @SerialName("client_note_id") val clientNoteId: String,
        @SerialName("title") val title: String,
    )

    /**
     * Client → server: save an entry to a note. [clientMessageId]
     * is the client's UUID dedup key (same rule as `create_note`).
     * [attachments] reuses [SendAttachment]: an upload reference
     * ([uploadIndex] + metadata) per file, uploaded beforehand with
     * `kind: "note"`. Answered by `note_message_saved` or
     * `note_message_failed`.
     *
     * Round 71 item 18 — [replyToMessageId] is the entry this one
     * replies to, as the hub's Room id in a decimal string; null =
     * not a reply. It defaults to null so a frame from an older
     * client (or an older desktop) still parses — the phone
     * accepts it, stores it on the entry, and sends it back in
     * `note_messages_batch` / `note_message_new`.
     */
    @Serializable
    data class SaveNoteMessage(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("note_id") val noteId: String,
        @SerialName("body") val body: String,
        @SerialName("attachments") val attachments: List<SendAttachment>? = null,
        @SerialName("reply_to_message_id") val replyToMessageId: String? = null,
    )

    /** Server → client: the `save_note_message` ack — the entry's hub id. */
    @Serializable
    data class NoteMessageSaved(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("message_id") val messageId: String,
        @SerialName("note_id") val noteId: String,
    )

    /** Server → client: the `save_note_message` refusal. */
    @Serializable
    data class NoteMessageFailed(
        @SerialName("client_message_id") val clientMessageId: String,
        @SerialName("note_id") val noteId: String,
        @SerialName("code") val code: String,
        @SerialName("message") val message: String,
    ) {
        companion object {
            /** No note carries that id. */
            const val UNKNOWN_NOTE = "unknown_note"

            /**
             * No entry carries that id — used by the
             * `edit_note_message` / `delete_note_message`
             * `action_result` refusals, never by `note_message_failed`
             * itself (a save has no entry id yet).
             */
            const val UNKNOWN_MESSAGE = "unknown_message"

            /** The entry is over the [MAX_SEND_BODY_BYTES] wire cap. */
            const val MESSAGE_TOO_LONG = "message_too_long"

            /** An upload the save references expired (24 h TTL) or never landed. */
            const val UPLOAD_EXPIRED = "upload_expired"

            /** Anything else; [NoteMessageFailed.message] stays generic. */
            const val INTERNAL = "internal"
        }
    }

    /**
     * Client → server: edit a note entry's text. No client key —
     * edits are idempotent (re-sending the same edit is a no-op),
     * and the success signal is the `note_message_updated`
     * broadcast, not an ack. A refusal answers `action_result`
     * `ok: false` (`action: "edit_note_message"`, `code` one of
     * `unknown_note` / `unknown_message` / `message_too_long` /
     * `internal`) and the client reverts its optimistic edit.
     */
    @Serializable
    data class EditNoteMessage(
        @SerialName("note_id") val noteId: String,
        @SerialName("message_id") val messageId: String,
        @SerialName("body") val body: String,
    )

    /** Client → server: rename a note. Answered by `action_result`. */
    @Serializable
    data class RenameNote(
        @SerialName("note_id") val noteId: String,
        @SerialName("title") val title: String,
    )

    /**
     * Client → server: set a note's bubble colour (`#RRGGBB`, null
     * clears to the default blue). Notes carry a solid colour only —
     * no gradient, no background (the mobile picker's rule).
     * Answered by `action_result`; the `note_updated` broadcast
     * carries the new colour to every device.
     */
    @Serializable
    data class SetNoteColor(
        @SerialName("note_id") val noteId: String,
        @SerialName("color") val color: String? = null,
    )

    /** Client → server: delete a note. Answered by `action_result`. */
    @Serializable
    data class DeleteNote(
        @SerialName("note_id") val noteId: String,
    )

    /** Client → server: delete one entry. Answered by `action_result`. */
    @Serializable
    data class DeleteNoteMessage(
        @SerialName("note_id") val noteId: String,
        @SerialName("message_id") val messageId: String,
    )

    /** Client → server: pin / unpin a note. Answered by `action_result`. */
    @Serializable
    data class SetNotePin(
        @SerialName("note_id") val noteId: String,
        @SerialName("value") val value: Boolean,
    )

    /**
     * Round 63 — client → server: pin one entry of a note, or unpin
     * (`message_id` null / absent). Answered by `action_result`.
     * Mirrors [SetPinnedMessage] for conversations.
     */
    @Serializable
    data class SetNotePinnedMessage(
        @SerialName("note_id") val noteId: String,
        @SerialName("message_id") val messageId: String? = null,
    )

    /** Client → server: archive / unarchive a note. Answered by `action_result`. */
    @Serializable
    data class SetNoteArchived(
        @SerialName("note_id") val noteId: String,
        @SerialName("value") val value: Boolean,
    )

    /** Client → server: move a note into / out of the Vault. Answered by `action_result`. */
    @Serializable
    data class SetNoteVault(
        @SerialName("note_id") val noteId: String,
        @SerialName("value") val value: Boolean,
    )

    /**
     * Client → server: move a note to a category. [category] is the
     * built-in wire key (`"personal"` … `"other"`) and
     * [customCategoryId] the custom category id as a decimal string;
     * at most one is non-null, both null/absent clears back to the
     * Personal default. An unknown category key or an unparseable
     * custom id answers `ok: false` (`invalid_request`). Answered by
     * `action_result`; the applied row rides back on `note_updated`.
     */
    @Serializable
    data class SetNoteCategory(
        @SerialName("note_id") val noteId: String,
        @SerialName("category") val category: String? = null,
        @SerialName("custom_category_id") val customCategoryId: String? = null,
    )

    /**
     * Server → client: one chunk of one note's FULL entry-id set,
     * streamed on every (re)connect right after the `notes`
     * snapshot batches (before the entry pages). The client
     * accumulates the chunks until [hasMore] is false, then deletes
     * every mirrored entry of the note whose hub id is absent from
     * the set — the reconcile for entries deleted while the device
     * was away (the live `note_message_deleted` only covers a
     * connected session, and the delta only carries entries above
     * the cursor). Optimistic entries with no hub id yet are never
     * pruned. Ids are decimal strings, chunked at 500.
     */
    @Serializable
    data class NoteMessageIds(
        @SerialName("note_id") val noteId: String,
        @SerialName("message_ids") val messageIds: List<String>,
        @SerialName("has_more") val hasMore: Boolean,
    )

    /**
     * Client → server: targeted fetch of one note's entries.
     * [beforeId] fetches entries with id strictly below it, newest
     * first (`"0"` / omitted = newest); [limit] is capped at 200 by
     * the server. Answered by `note_messages_batch`.
     */
    @Serializable
    data class NoteMessagesRequest(
        @SerialName("note_id") val noteId: String,
        @SerialName("before_id") val beforeId: String? = null,
        @SerialName("limit") val limit: Int? = null,
    )

    // -- Round 42: E2E safety numbers + notices (SYNC_PROTOCOL.md, E2E safety numbers + notices) --

    /**
     * Server → client: the FULL set of E2E peers — every address
     * with a peer row — as [SyncedE2ePeer] entries. Sent after
     * every snapshot (right after `sync_complete`, next to
     * `category_mutes`) and whenever any peer row changes on the
     * phone — the phone is the source of truth, so the desktop
     * replaces its own set with this one wholesale (an empty list
     * means no peer has ever exchanged keys). The safety number
     * rides as the FORMATTED string (12 groups of 5 digits), or
     * null when the peer has no keys yet — the desktop stores and
     * displays it verbatim, never re-deriving, so the number it
     * shows is byte-identical to the phone's. Address order, so
     * the frame is stable.
     */
    @Serializable
    data class E2eSafetyNumbers(
        @SerialName("peers") val peers: List<SyncedE2ePeer>,
    )

    /**
     * Server → client: the FULL set of in-thread E2E notices, as
     * [SyncedE2eNotice] entries. Sent after every snapshot (right
     * after `sync_complete`, next to `category_mutes`) and
     * whenever any notice row changes on the phone — the phone is
     * the source of truth, so the desktop replaces its own set
     * with this one wholesale. The desktop renders each notice as
     * a centered system row in its thread, at [SyncedE2eNotice.date].
     */
    @Serializable
    data class E2eNotices(
        @SerialName("notices") val notices: List<SyncedE2eNotice>,
    )

    /**
     * Round 73 — server → client: the phone's Encryption
     * settings ([com.relay.sms.domain.settings
     * .EncryptionSettings]), as the four toggles of the mobile
     * Encryption settings screen. Sent after every snapshot
     * (right after `presence_snapshot`) and whenever any toggle
     * changes on the phone — the phone is the source of truth,
     * so a linked device replaces its copy wholesale. All four
     * fields are REQUIRED (a missing flag is malformed, never a
     * silent default — the defaults live in the KDoc so a
     * receiver that must fill a gap knows them): [autoDiscover]
     * is automatic Relay discovery (outbound probing only),
     * default OFF; [typingIndicators], [presenceIndicators] and
     * [readReceipts] are the send-only toggles, default ON each.
     * Send-only means what it says: turning one OFF stops the
     * phone (and, through the hub, the linked device) SENDING
     * that signal — incoming signals still show, like read
     * receipts: turning [readReceipts] off does not stop the
     * phone seeing the peer's receipts (Kristin's open question,
     * inherited, not resolved here). A linked device writes one
     * toggle back with [SetEncryptionSetting]; the collector's
     * re-send of this frame is the confirmation. Later
     * additive fields ([carrierSafeMode], [avatarSmsFallback],
     * [hdPhotosVideos], [directExtras], [smsFallbackExtras])
     * are defaulted, so a hub predating any of them still
     * parses with that toggle's default.
     */
    @Serializable
    data class EncryptionSettings(
        @SerialName("auto_discover_relay_contacts") val autoDiscover: Boolean,
        @SerialName("typing_indicators") val typingIndicators: Boolean,
        @SerialName("presence_indicators") val presenceIndicators: Boolean,
        @SerialName("read_receipts") val readReceipts: Boolean,
        @SerialName("carrier_safe_mode") val carrierSafeMode: Boolean = false,
        @SerialName("avatar_sms_fallback") val avatarSmsFallback: Boolean = false,
        /**
         * HD photos & videos (chunked HD sending), default
         * ON — the Sending → Relay only toggle. Defaulted so
         * a hub predating the field still parses: absent =
         * HD on (the historical behaviour). Carrier-safe
         * never changes this value.
         */
        @SerialName("hd_photos_videos") val hdPhotosVideos: Boolean = true,
        /**
         * Direct extras (2026-12-26): typing/presence/read
         * over a direct phone-to-phone connection, default
         * ON. Defaulted so a hub predating the field still
         * parses: absent = direct extras on.
         */
        @SerialName("direct_extras") val directExtras: Boolean = true,
        /**
         * SMS fallback for extras (2026-12-26), default OFF:
         * extras that cannot go direct are skipped instead
         * of spending SMS segments. Defaulted like
         * [directExtras]: absent = fallback off.
         */
        @SerialName("sms_fallback_extras")
        val smsFallbackExtras: Boolean = false,
        /**
         * Plaintext system storage (2026-12-29), default ON:
         * encrypted texts leave a readable copy in Android
         * SMS storage. Defaulted: absent = on.
         */
        @SerialName("plaintext_system_storage")
        val plaintextSystemStorage: Boolean = true,
    )

    /**
     * Messaging diagnostics — server → client: the hub
     * phone's plain + encrypted-communication counts for the current
     * carrier cycle (Settings → Sending → Diagnostics on the
     * phone), so a linked desktop shows the same numbers the
     * phone shows. The hub is authoritative: counts, cycle
     * start, next reset and reset day all come from the
     * phone's local counter; nothing is uploaded anywhere —
     * the frame rides only the authenticated device link.
     * Sent after every snapshot and in answer to
     * [RequestMessagingDiagnostics] / a reset write-back.
     * Dates are ISO `yyyy-MM-dd` (the hub's local dates).
     */
    @Serializable
    data class MessagingDiagnostics(
        @SerialName("month") val month: String,
        // Default keeps frames from a hub predating plain-SMS
        // counting parseable (plain reads as 0 until it updates).
        @SerialName("plain_segments") val plainSegments: Long = 0L,
        @SerialName("user_message_segments") val userMessageSegments: Long,
        @SerialName("internal_segments") val internalSegments: Long,
        // The automatic total broken down by signal kind
        // (2026-12-16), so a linked desktop names the same
        // culprit the phone's screen does. Defaults keep
        // frames from a hub predating the breakdown parseable
        // (every kind reads as 0 until it updates); the kinds
        // sum to [internalSegments] on a current hub, with
        // pre-breakdown counts in [internalOtherSegments].
        @SerialName("internal_presence_segments")
        val internalPresenceSegments: Long = 0L,
        @SerialName("internal_typing_segments")
        val internalTypingSegments: Long = 0L,
        @SerialName("internal_read_receipt_segments")
        val internalReadReceiptSegments: Long = 0L,
        @SerialName("internal_profile_avatar_segments")
        val internalProfileAvatarSegments: Long = 0L,
        @SerialName("internal_handshake_key_segments")
        val internalHandshakeKeySegments: Long = 0L,
        // Handshake & keys sub-breakdown (2026-12-17): which
        // handshake traffic is spending. Defaults keep older
        // hubs parseable; their aggregate above still shows.
        @SerialName("internal_probe_segments")
        val internalProbeSegments: Long = 0L,
        @SerialName("internal_bundle_segments")
        val internalBundleSegments: Long = 0L,
        @SerialName("internal_capability_segments")
        val internalCapabilitySegments: Long = 0L,
        @SerialName("internal_group_key_segments")
        val internalGroupKeySegments: Long = 0L,
        @SerialName("internal_key_request_segments")
        val internalKeyRequestSegments: Long = 0L,
        @SerialName("internal_status_request_segments")
        val internalStatusRequestSegments: Long = 0L,
        @SerialName("internal_handshake_legacy_segments")
        val internalHandshakeLegacySegments: Long = 0L,
        @SerialName("internal_mutation_segments")
        val internalMutationSegments: Long = 0L,
        @SerialName("internal_other_segments")
        val internalOtherSegments: Long = 0L,
        @SerialName("media_key_segments") val mediaKeySegments: Long,
        @SerialName("mms_dispatched") val mmsDispatched: Long,
        // Of mmsDispatched, invisible avatar MMS (attribution).
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("avatar_mms_dispatched") val avatarMmsDispatched: Long = 0L,
        @SerialName("encrypted_messages_sent") val encryptedMessagesSent: Long,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("encrypted_media_images") val encryptedMediaImages: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("encrypted_media_videos") val encryptedMediaVideos: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("encrypted_media_gifs") val encryptedMediaGifs: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("encrypted_media_stickers") val encryptedMediaStickers: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("encrypted_media_other") val encryptedMediaOther: Long = 0L,
        @SerialName("cycle_start") val cycleStart: String,
        @SerialName("next_reset") val nextReset: String,
        @SerialName("reset_day") val resetDay: Int,
        // Missed-encrypted repair stats (2026-12-17), hub
        // cycle counts like the rest. Defaults keep frames
        // from a hub predating them parseable (all zero until
        // it updates). repairSmsSegments must stay 0: repair
        // is local decrypt only. EncodeDefault ALWAYS so the
        // zeroes are explicit in the frame, not omitted.
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("repair_runs") val repairRuns: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("repair_attempted") val repairAttempted: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("repair_recovered") val repairRecovered: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("repair_failed") val repairFailed: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("repair_sms_segments") val repairSmsSegments: Long = 0L,
        /**
         * Per-address SMS segment counts this cycle, keyed by
         * canonical address (plain + encrypted + automatic +
         * media-key; MMS itself never added) — a linked
         * device's thread header sums its conversation's
         * addresses for the live per-thread pill. Null from a
         * hub predating the field: receivers hide the pill
         * (never show a made-up 0) until the phone updates.
         * A current hub always sends the map, empty when
         * nothing was sent this cycle.
         */
        // Direct-extras measurement (2026-12-26), hub cycle
        // counts like the rest. Defaults keep frames from a
        // hub predating them parseable (all zero until it
        // updates). Setup and fallback segments are subsets
        // of internalSegments, never additions. EncodeDefault
        // ALWAYS so the zeroes are explicit in the frame.
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("direct_setup_sms_segments")
        val directSetupSmsSegments: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("direct_extras_carried")
        val directExtrasCarried: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("direct_texts_carried")
        val directTextsCarried: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("direct_media_carried")
        val directMediaCarried: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("direct_media_bytes_carried")
        val directMediaBytesCarried: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("direct_media_fallbacks")
        val directMediaFallbacks: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("direct_connected_minutes")
        val directConnectedMinutes: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("fallback_extras_sms_segments")
        val fallbackExtrasSmsSegments: Long = 0L,
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        @SerialName("fallback_extras_suppressed")
        val fallbackExtrasSuppressed: Long = 0L,
        @SerialName("per_address")
        val perAddressSegments: Map<String, Long>? = null,
    ) {
        /** Well-formed: non-negative counts, reset day 1..31. */
        fun isValid(): Boolean {
            val counts = listOf(
                plainSegments, userMessageSegments, internalSegments,
                internalPresenceSegments, internalTypingSegments, internalReadReceiptSegments,
                internalProfileAvatarSegments, internalHandshakeKeySegments, internalProbeSegments,
                internalBundleSegments, internalCapabilitySegments, internalGroupKeySegments,
                internalKeyRequestSegments, internalStatusRequestSegments, internalHandshakeLegacySegments,
                internalMutationSegments, internalOtherSegments, mediaKeySegments,
                mmsDispatched, avatarMmsDispatched, encryptedMessagesSent,
                encryptedMediaImages, encryptedMediaVideos, encryptedMediaGifs,
                encryptedMediaStickers, encryptedMediaOther, repairRuns,
                repairAttempted, repairRecovered, repairFailed,
                repairSmsSegments, directSetupSmsSegments, directExtrasCarried,
                directTextsCarried, directMediaCarried,
                directMediaBytesCarried, directMediaFallbacks,
                directConnectedMinutes,
                fallbackExtrasSmsSegments, fallbackExtrasSuppressed,
            )
            return counts.all { it >= 0 } &&
                avatarMmsDispatched <= mmsDispatched &&
                resetDay in 1..31 &&
                (
                    perAddressSegments?.all { (address, count) ->
                        address.isNotBlank() && count >= 0
                    } ?: true
                    )
        }
    }

    /**
     * Messaging diagnostics — client → server: a linked
     * device asks for a fresh [MessagingDiagnostics] frame
     * (its diagnostics screen opened). Answered with the
     * frame itself; no `action_result`.
     */
    @Serializable
    class RequestMessagingDiagnostics

    /**
     * Messaging diagnostics — client → server: set the
     * carrier-cycle reset day (1..31) on the hub, the same
     * choice the phone's Diagnostics screen offers. Counts
     * are not zeroed. Answered with `action_result` plus a
     * fresh [MessagingDiagnostics] frame on success.
     */
    @Serializable
    data class SetDiagnosticsResetDay(
        @SerialName("reset_day") val resetDay: Int,
    ) {
        fun isValid(): Boolean = resetDay in 1..31
    }

    /**
     * Messaging diagnostics — client → server: reset the
     * hub's counts now and re-anchor the cycle to today,
     * the phone's "Reset now". Answered with
     * `action_result` plus a fresh [MessagingDiagnostics]
     * frame on success.
     */
    @Serializable
    class ResetMessagingDiagnostics

    /**
     * Display-settings sync — server → client: the phone's
     * conversation-list display choices ([com.relay.sms.domain
     * .settings.ConversationSettings]), as the values of the
     * mobile Appearance screen. Sent after every snapshot
     * (right after `encryption_settings`) and whenever any of
     * them changes on the phone — the phone is the source
     * of truth, so a linked device replaces its copy wholesale.
     * The first three fields are REQUIRED (a missing flag is
     * malformed, never a silent default — the defaults live in
     * the KDoc so a receiver that must fill a gap knows them):
     * [showAvatars] is the list-row avatar, default ON;
     * [showCategories] is the category tab row, default ON;
     * [previewLines] is the list-row preview line count, 1 or
     * 2, default 2 — the conversation-list preview, NOT the
     * notification preview and NOT the link preview.
     * [showVaultScheduledWhenEmpty] is the one Vault/Scheduled
     * tab toggle (show both even while empty; non-empty
     * auto-shows). Null from an older hub — receivers fall
     * back to the legacy per-tab fields below, either on = on.
     * The legacy fields are still sent (both = the toggle) so
     * an older linked device keeps showing the tabs.
     * A linked
     * device writes one value back with [SetDisplaySetting];
     * the collector's re-send of this frame is the confirmation.
     */
    @Serializable
    data class DisplaySettings(
        @SerialName("show_avatars") val showAvatars: Boolean,
        @SerialName("show_categories") val showCategories: Boolean,
        @SerialName("preview_lines") val previewLines: Int,
        // Defaulted so a hub predating the toggle still parses:
        // absent = address book wins (the historical rule).
        @SerialName("use_address_book_photos")
        val useAddressBookPhotos: Boolean = true,
        // Defaulted so a hub predating the toggle still parses:
        // absent = previews on (the historical behaviour).
        @SerialName("link_previews_enabled")
        val linkPreviewsEnabled: Boolean = true,
        @SerialName("show_vault_scheduled_when_empty")
        val showVaultScheduledWhenEmpty: Boolean? = null,
        // Legacy per-tab fields, kept for older receivers.
        @SerialName("show_vault_tab")
        val showVaultTab: Boolean = false,
        @SerialName("show_scheduled_tab")
        val showScheduledTab: Boolean = false,
    )

    /**
     * Vault-PIN sync — server → client: the phone's Vault PIN
     * gate state (`vault_pin` frame, sent after every snapshot,
     * right after `display_settings`, and whenever the PIN is
     * set, changed, or disabled on the phone). The phone is the
     * source of truth and there is NO write-back: a linked
     * device never sets or changes the PIN, it only checks the
     * PIN its user types against [verifier] so the same PIN
     * unlocks the Vault everywhere.
     *
     * The raw PIN never crosses the link. [verifier] is the
     * phone's existing salted verifier material, exactly as
     * stored: PBKDF2-HMAC-SHA512 over the PIN's characters
     * (UTF-8; PINs are digits, so the encoding is unambiguous),
     * a 16-byte random salt, a 32-byte derived hash, and the
     * iteration count the phone calibrated (210,000 floor,
     * 4,000,000 cap). Salt and hash ride as standard base64
     * (with padding). The receiver derives with the same
     * parameters and compares in constant time, under its own
     * attempt backoff.
     *
     * Both fields are REQUIRED (no default, so a disabled gate
     * still carries an explicit `vault_pin_verifier: null`).
     * When [enabled] is false, [verifier] is
     * null and the receiver clears any verifier it holds (the
     * gate is off everywhere). When it is true, [verifier] is
     * non-null. The frame only ever rides the authenticated,
     * encrypted device link, like every other frame here.
     */
    @Serializable
    data class VaultPin(
        @SerialName("vault_pin_enabled") val enabled: Boolean,
        @SerialName("vault_pin_verifier") val verifier: VaultPinVerifier?,
    ) {
        /**
         * Whether this frame is well-formed: the verifier is
         * present exactly when the gate is on, and a present
         * verifier passes [VaultPinVerifier.isValid]. Anything
         * else is malformed — the hub only ever sends a valid
         * frame, so a mismatch means a corrupt frame, and a
         * corrupt frame must never half-apply (gate on with no
         * verifier, or a verifier the receiver cannot check).
         */
        fun isValid(): Boolean =
            if (enabled) verifier?.isValid() == true else verifier == null
    }

    /**
     * Licensing — server → client: the hub phone's Relay Pro / Cloud
     * grant (`license_entitlement` frame, sent after every snapshot
     * and live whenever the grant changes on the phone: trial
     * started, key activated or removed, expiry). The phone is the
     * source of truth; a linked device replaces its synced grant
     * wholesale, and a free grant ([pro] false) clears a previous
     * one. Only the grant crosses the link — never the license key.
     * [expiresAtMs] is null for a lifetime grant (and when free).
     * Cloud implies Pro; a frame claiming cloud without pro is
     * malformed (see [isValid]).
     */
    @Serializable
    data class LicenseEntitlement(
        val pro: Boolean,
        val cloud: Boolean = false,
        @SerialName("expires_at_ms") val expiresAtMs: Long? = null,
        /**
         * The hub phone's trial identity (Kristin 2026-12-12):
         * desktop/tablet inherit the hub trial and never mint
         * their own. Absent from an older hub = unknown, the
         * receiver keeps its local trial state.
         */
        @SerialName("trial_used") val trialUsed: Boolean? = null,
        @SerialName("trial_ends_at_ms") val trialEndsAtMs: Long? = null,
        /** The hub grant's plan label for the activated card
         *  (`lifetime` / `annual` / `monthly` / …); absent from
         *  an older hub = unknown. Display only. */
        val plan: String? = null,
        /** What the hub grant is (`trial` / `paid`); absent
         *  from an older hub = unknown. */
        @SerialName("grant_source") val grantSource: String? = null,
        /** Monthly/annual renewal cancelled, paid period still
         *  running; absent from an older hub = unknown. */
        @SerialName("cancel_at_period_end")
        val cancelAtPeriodEnd: Boolean? = null,
    ) {
        /** Whether this frame is well-formed (cloud requires pro). */
        fun isValid(): Boolean = (pro || !cloud) &&
            (plan == null || plan in com.relay.sms.domain.licensing.LICENSE_PLANS) &&
            (grantSource == null || grantSource == "trial" || grantSource == "paid")
    }

    /**
     * Vault-PIN sync — the salted verifier material inside
     * [VaultPin]: [algorithm] is always
     * [ALGORITHM_PBKDF2_HMAC_SHA512], [saltBase64] decodes to
     * exactly 16 bytes, [hashBase64] to exactly 32 bytes, and
     * [iterations] is the phone's calibrated PBKDF2 iteration
     * count (210,000..4,000,000).
     */
    @Serializable
    data class VaultPinVerifier(
        @SerialName("algorithm") val algorithm: String,
        @SerialName("salt_base64") val saltBase64: String,
        @SerialName("hash_base64") val hashBase64: String,
        @SerialName("iterations") val iterations: Int,
    ) {
        /** Whether this verifier is well-formed (see the class doc). */
        fun isValid(): Boolean =
            algorithm == ALGORITHM_PBKDF2_HMAC_SHA512 &&
                iterations in MIN_ITERATIONS..MAX_ITERATIONS &&
                decodedSize(saltBase64) == SALT_BYTES &&
                decodedSize(hashBase64) == HASH_BYTES

        private fun decodedSize(base64: String): Int? =
            runCatching { java.util.Base64.getDecoder().decode(base64).size }.getOrNull()

        companion object {
            /** The only verifier algorithm: PBKDF2 with HMAC-SHA512. */
            const val ALGORITHM_PBKDF2_HMAC_SHA512 = "PBKDF2-HMAC-SHA512"

            /** Salt length in bytes (the phone's `PasswordKdf` salt). */
            const val SALT_BYTES = 16

            /** Derived-hash length in bytes (256-bit output). */
            const val HASH_BYTES = 32

            /** Iteration floor (OWASP mobile baseline for PBKDF2-SHA512). */
            const val MIN_ITERATIONS = 210_000

            /** Iteration cap (the phone's calibration ceiling). */
            const val MAX_ITERATIONS = 4_000_000
        }
    }

    /**
     * Client → server: mark (or unmark) one peer verified.
     * [address] is the normalized number; [verified] is REQUIRED
     * (like `set_muted`'s `value` — a missing flag is malformed,
     * never a silent unverify). The phone updates its own store —
     * creating the peer row when none exists yet, like its own
     * verification sheet does — and answers `action_result` (the
     * address echoed); the collector's re-send of the full set is
     * the confirmation. Verification is optional (TOFU): the flag
     * is just a marker, and messaging works encrypted whether or
     * not a peer is verified.
     */
    @Serializable
    data class SetE2eVerified(
        @SerialName("address") val address: String,
        @SerialName("verified") val verified: Boolean,
    )

    /**
     * Client → server: retry the key exchange with one peer — the
     * same manual probe as the phone's Details panel "Retry
     * encryption" (one probe now, budget + discovery-toggle gates
     * lifted, address / blocked / ENCRYPTED gates still apply).
     * [method] picks the transport (desktop encryption-box
     * update): `"standard"` sends the probe as a data SMS (the
     * phone's "Retry encryption"), `"alternate"` as one `RLYH:`
     * text (the phone's "Retry another way") — absent means
     * `"standard"` (old desktops send no method), and an unknown
     * value is treated as `"standard"` too. The phone answers
     * `action_result` (the address echoed): `ok: true` when the
     * probe went out, `ok: false` with a code per refusal —
     * `unknown_conversation` (no 1:1 conversation for the
     * address), `not_one_to_one`, `invalid_address`, `blocked`,
     * `already_encrypted`, `rate_limited` / `discovery_off`
     * (unreachable from a manual retry — the budget and the
     * toggle are lifted there — the codes exist so the mapping is
     * total), `send_failed` when the probe could not go out. A
     * successful answer carries `budget_exhausted: true` when
     * the probe consumed the last probe-budget slot: automatic
     * checks for that contact are then paused until the window
     * elapses (the reset lives in Settings → Advanced → "Reset
     * encryption timing"). The `message` is user-facing — the
     * desktop shows it verbatim in its dialog.
     */
    @Serializable
    data class RetryE2eProbe(
        @SerialName("address") val address: String,
        @SerialName("method") val method: String? = null,
    ) {
        companion object {
            /** The probe travels as a data SMS (the default). */
            const val METHOD_STANDARD = "standard"

            /** The probe travels as one `RLYH:` text SMS. */
            const val METHOD_ALTERNATE = "alternate"
        }
    }

    /**
     * Round 73 — client → server: a linked device sets ONE
     * Encryption toggle on the phone ([setting] is one of the
     * [SETTING_AUTO_DISCOVER] / [SETTING_TYPING_INDICATORS] /
     * [SETTING_PRESENCE_INDICATORS] / [SETTING_READ_RECEIPTS]
     * keys — the same snake_case names as the
     * [EncryptionSettings] snapshot fields — [value] is the new
     * state). The phone applies it to its own settings (the same
     * DataStore the mobile Encryption screen writes) and answers
     * `action_result`: `ok: true` when applied, `ok: false`
     * with code `unknown_setting` for a key it does not know —
     * the sender reverts its optimistic toggle on refusal. The
     * collector's re-send of the full `encryption_settings`
     * frame is the confirmation the other linked devices apply.
     * Same shape as `set_e2e_verified` / `retry_e2e_probe`:
     * one setting, one in-flight write at most, answered with
     * `action_result`.
     */
    @Serializable
    data class SetEncryptionSetting(
        @SerialName("setting") val setting: String,
        @SerialName("value") val value: Boolean,
    ) {
        companion object {
            /** Automatic Relay discovery (outbound probing only). */
            const val SETTING_AUTO_DISCOVER = "auto_discover_relay_contacts"

            /** Typing-indicators send toggle. */
            const val SETTING_TYPING_INDICATORS = "typing_indicators"

            /** Presence-indicators send toggle. */
            const val SETTING_PRESENCE_INDICATORS = "presence_indicators"

            /** Read-receipts send toggle. */
            const val SETTING_READ_RECEIPTS = "read_receipts"

            /** Carrier-safe mode (HD off + reduced automatic signals). */
            const val SETTING_CARRIER_SAFE_MODE = "carrier_safe_mode"

            /** Avatar SMS fallback toggle (off by default). */
            const val SETTING_AVATAR_SMS_FALLBACK = "avatar_sms_fallback"

            /** HD photos & videos toggle (on by default). */
            const val SETTING_HD_PHOTOS_VIDEOS = "hd_photos_videos"

            /** Direct-extras toggle (on by default). */
            const val SETTING_DIRECT_EXTRAS = "direct_extras"

            /** SMS-fallback-for-extras toggle (off by default). */
            const val SETTING_SMS_FALLBACK_EXTRAS = "sms_fallback_extras"
            const val SETTING_PLAINTEXT_SYSTEM_STORAGE =
                "plaintext_system_storage"
        }
    }

    /**
     * Display-settings sync — client → server: a linked device
     * sets ONE display value on the phone ([setting] is one of
     * the [SETTING_SHOW_AVATARS] / [SETTING_SHOW_CATEGORIES] /
     * [SETTING_PREVIEW_LINES] keys — the same snake_case names
     * as the [DisplaySettings] snapshot fields — [value] is the
     * new state: a boolean for the two toggles, 1 or 2 for
     * `preview_lines`). [value] is a [JsonElement] because the
     * one field carries two JSON shapes; [isValid] is the
     * shape check (a known key with the wrong shape is
     * malformed, like a missing flag — see [parse]). The phone
     * applies it to its own settings (the same DataStore the
     * mobile Appearance screen writes) and answers
     * `action_result`: `ok: true` when applied, `ok: false`
     * with code `unknown_setting` for a key it does not know —
     * the sender reverts its optimistic change on refusal. The
     * collector's re-send of the full `display_settings` frame
     * is the confirmation the other linked devices apply. Same
     * shape as `set_encryption_setting`: one setting, one
     * in-flight write at most, answered with `action_result`.
     */
    @Serializable
    data class SetDisplaySetting(
        @SerialName("setting") val setting: String,
        @SerialName("value") val value: JsonElement,
    ) {
        companion object {
            /** The list-row avatar toggle. */
            const val SETTING_SHOW_AVATARS = "show_avatars"

            /** The category tab-row toggle. */
            const val SETTING_SHOW_CATEGORIES = "show_categories"

            /** The list-row preview line count, 1 or 2. */
            const val SETTING_PREVIEW_LINES = "preview_lines"

            /** The address-book-photos toggle. */
            const val SETTING_USE_ADDRESS_BOOK_PHOTOS = "use_address_book_photos"

            /** The link-previews privacy toggle. */
            const val SETTING_LINK_PREVIEWS_ENABLED = "link_previews_enabled"

            /** The one Vault/Scheduled show-when-empty toggle. */
            const val SETTING_SHOW_VAULT_SCHEDULED_WHEN_EMPTY =
                "show_vault_scheduled_when_empty"

            /** Legacy per-tab names; either maps to the one toggle. */
            const val SETTING_SHOW_VAULT_TAB = "show_vault_tab"
            const val SETTING_SHOW_SCHEDULED_TAB = "show_scheduled_tab"

            /** One toggle write: [value] is the new state. */
            fun forToggle(setting: String, value: Boolean): SetDisplaySetting =
                SetDisplaySetting(setting, JsonPrimitive(value))

            /** The preview-lines write: [lines] is 1 or 2. */
            fun forPreviewLines(lines: Int): SetDisplaySetting =
                SetDisplaySetting(SETTING_PREVIEW_LINES, JsonPrimitive(lines))
        }

        /** The toggle value, or null when [value] is not a boolean primitive. */
        fun booleanValue(): Boolean? = (value as? JsonPrimitive)?.booleanOrNull

        /** The preview-lines value, or null when [value] is not an int primitive. */
        fun intValue(): Int? = (value as? JsonPrimitive)?.intOrNull

        /**
         * Whether this frame is well-formed: a known toggle key
         * needs a boolean value, `preview_lines` needs an int in
         * 1..2 — anything else is malformed, like a missing
         * flag. An UNKNOWN key passes: the handler answers it
         * with `unknown_setting` instead of closing the socket
         * on a key it simply does not know yet.
         */
        fun isValid(): Boolean = when (setting) {
            SETTING_SHOW_AVATARS,
            SETTING_SHOW_CATEGORIES,
            SETTING_USE_ADDRESS_BOOK_PHOTOS,
            SETTING_LINK_PREVIEWS_ENABLED,
            SETTING_SHOW_VAULT_TAB,
            SETTING_SHOW_SCHEDULED_TAB,
            -> booleanValue() != null
            SETTING_PREVIEW_LINES -> intValue() in 1..2
            else -> true
        }
    }

    /**
     * Round 74 — the avatar-hash shape shared by the profile
     * frames: exactly 16 lowercase hex chars (the first 8
     * bytes of the thumbnail's SHA-256). Extracted so the
     * `isValid()` guards stay under Detekt's ComplexCondition
     * threshold (the inline `||` inside the `all` lambda
     * counted toward the enclosing condition).
     */
    private fun isValidAvatarHash(hash: String): Boolean =
        hash.length == 16 && hash.all { it in '0'..'9' || it in 'a'..'f' }

    /** Sticker Round B — a full SHA-256 as 64 lowercase hex chars. */
    private fun isSha256Hex(hash: String): Boolean =
        hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }

    /**
     * Round 74 — profile sync (hub → client): the phone's OWN
     * profile (`own_profile` frame, sent after every snapshot
     * and whenever it changes on the phone — the mirror of the
     * `display_settings` frame). The phone is the source of
     * truth: the snapshot replaces the linked device's profile
     * wholesale. [avatarBase64] is the 96 px thumbnail JPEG as
     * standard base64 (at most ~11 KB — an 8 KB thumbnail), or
     * null when no avatar is set; [avatarHashHex] is the first
     * 8 bytes of its SHA-256 as 16 lowercase hex chars (the
     * same hash the 0x0F profile packet carries). [phoneNumber]
     * is the hub's own number (the saved "My number" — the SIM
     * fallback needs a Context the sync source does not have,
     * so a phone with no saved number sends null here), or null
     * when unknown. [updatedAtMs] is the write time — the LWW
     * key the receiver uses to ignore a stale frame.
     */
    @Serializable
    data class OwnProfile(
        @SerialName("display_name") val displayName: String?,
        @SerialName("phone_number") val phoneNumber: String?,
        @SerialName("avatar_base64") val avatarBase64: String?,
        @SerialName("avatar_hash") val avatarHashHex: String?,
        @SerialName("updated_at") val updatedAtMs: Long,
    ) {
        /**
         * Whether this frame is well-formed: a name of at most
         * 50 chars, an avatar of at most 8 KB decoded (~12 KB
         * base64), and a hash of exactly 16 lowercase hex
         * chars when present. Anything else is malformed — the
         * hub only ever sends a valid profile, so a longer
         * value means a corrupt frame.
         */
        fun isValid(): Boolean {
            if (displayName != null && displayName.length > 50) return false
            if (avatarBase64 != null && avatarBase64.length > 12_000) return false
            if (avatarHashHex != null && !isValidAvatarHash(avatarHashHex)) return false
            return true
        }
    }

    /**
     * Round 74 — profile sync (hub → client): one peer's
     * pushed profile, as the hub holds it ([PeerProfileStore]).
     * [address] is the peer's canonical address; the rest is
     * the peer's own profile in the [OwnProfile] shape (the
     * thumbnail rides as base64 so a linked device that never
     * receives the 0x10 chunks still shows the face).
     */
    @Serializable
    data class PeerProfile(
        @SerialName("address") val address: String,
        @SerialName("display_name") val displayName: String? = null,
        @SerialName("avatar_base64") val avatarBase64: String? = null,
        @SerialName("avatar_hash") val avatarHashHex: String?,
        @SerialName("updated_at") val updatedAtMs: Long,
    )

    /**
     * Round 74 — profile sync (hub → client): the full peer
     * profile set (`peer_profiles` frame, sent after every
     * snapshot and whenever any peer profile changes on the
     * phone). The snapshot replaces the linked device's peer
     * profiles wholesale. An empty list is a real state (no
     * peer has pushed a profile yet) — the receiver clears its
     * map. Avatar thumbnails ride inline (base64), so the set
     * stays small: at most 200 peers, each thumbnail at most
     * ~11 KB base64.
     */
    @Serializable
    data class PeerProfiles(
        @SerialName("profiles") val profiles: List<PeerProfile> = emptyList(),
    ) {
        /**
         * Whether this frame is well-formed: every entry has a
         * non-blank address and passes [OwnProfile.isValid]'s
         * shape (name ≤ 50 chars, avatar ≤ 12 KB base64, hash
         * 16 lowercase hex when present). A bad entry makes the
         * whole frame malformed — the hub only ever sends valid
         * entries, so one bad entry means a corrupt frame, not a
         * peer to drop silently. (The desktop's own parser
         * drops bad entries instead — a desktop-only leniency,
         * documented there.)
         */
        fun isValid(): Boolean = profiles.all { peer ->
            peer.address.isNotBlank() &&
                (peer.displayName == null || peer.displayName.length <= 50) &&
                (peer.avatarBase64 == null || peer.avatarBase64.length <= 12_000) &&
                (peer.avatarHashHex == null || isValidAvatarHash(peer.avatarHashHex))
        }
    }

    /**
     * Round 74 — profile sync (client → server): a linked
     * device writes the phone's OWN profile back
     * (`set_profile`, answered with `action_result`). The
     * phone applies it through the same repository the mobile
     * Settings screen writes ([OwnProfileRepository
     * .applyFromLinkedDevice]) and answers `ok: true` when
     * applied, `ok: false` with code `invalid_profile` when
     * the shape fails [isValid] — the sender reverts its
     * optimistic change on refusal. The collector's re-send of
     * the full `own_profile` frame is the confirmation the
     * other linked devices apply. Same shape as
     * `set_display_setting`: one write, one in-flight write at
     * most, answered with `action_result`. The avatar is
     * tri-state: [avatarBase64] is the new thumbnail (a 512 px
     * JPEG from the desktop / tablet picker, at most ~11 KB
     * base64); [clearAvatar] `true` removes the avatar (the
     * linked device's Remove); neither present leaves the
     * avatar unchanged. [clearAvatar] defaults to `false`, so
     * an older client's frame (no `clear_avatar` key) parses
     * as "unchanged", and `encodeDefaults = false` keeps the
     * key off the wire unless it is `true` — an older hub
     * ignores the unknown key and its re-sent `own_profile`
     * restores the avatar on the sender, the pre-flag
     * behavior. Carrying both a thumbnail and the clear flag
     * is contradictory and malformed.
     */
    @Serializable
    data class SetProfile(
        @SerialName("display_name") val displayName: String? = null,
        @SerialName("avatar_base64") val avatarBase64: String? = null,
        @SerialName("clear_avatar") val clearAvatar: Boolean = false,
    ) {
        /**
         * Whether this frame is well-formed: a name of at most
         * 50 chars, an avatar of at most 8 KB decoded
         * (~11 KB base64), and never a thumbnail together with
         * the clear flag. Anything else is malformed, like a
         * missing flag.
         */
        fun isValid(): Boolean {
            if (displayName != null && displayName.length > 50) return false
            if (avatarBase64 != null && avatarBase64.length > 12_000) return false
            if (clearAvatar && avatarBase64 != null) return false
            return true
        }
    }

    /**
     * Round 69 — client → server: a linked device asks the hub
     * to send a 1:1 read receipt for [conversationId] (the hub
     * conversation id as a decimal string, the protocol rule)
     * covering everything dated at or before [readUpToMs]
     * (epoch millis) — the same "read up to" watermark the
     * phone's own receipts carry. The phone gates it (its own
     * read-receipts toggle, 1:1 only, live E2E session) and
     * sends the 0x07 data SMS through its own [com.relay.sms.e2e
     * .ReadReceiptSender] path; a gated frame is dropped silently — NO reply frame
     * either way, so a linked device sends this fire-and-forget and
     * never waits for an answer. Round 71 item 3 — the tablet
     * sends it too, from the thread ViewModel's mark-read path.
     * Round 73 — a group id on this frame is still dropped: group
     * reads ride [SendGroupReadReceipt] instead.
     */
    @Serializable
    data class SendReadReceipt(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("read_up_to") val readUpToMs: Long,
    )

    /**
     * Round 73 — client → server: a linked device asks the hub
     * to send a GROUP read receipt for [conversationId] (the hub
     * conversation id as a decimal string, the protocol rule)
     * covering everything dated at or before [readUpToMs]
     * (epoch millis) — the same "read up to" watermark the
     * phone's own receipts carry. The phone gates it (its own
     * read-receipts toggle, group only, live E2E session — the
     * group [com.relay.sms.e2e.GroupEncryptionState.Encrypted])
     * and sends the 0x08 group frame through its own [com.relay
     * .sms.e2e.ReadReceiptSender] path; a gated frame is dropped
     * silently — NO reply frame either way, so a linked device
     * sends this fire-and-forget and never waits for an answer.
     * The mirror of [SendReadReceipt], which stays 1:1-only (a
     * group id on that frame is dropped, as before).
     */
    @Serializable
    data class SendGroupReadReceipt(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("read_up_to") val readUpToMs: Long,
    )

    /**
     * Round 70 — client → server: a linked device asks the hub
     * to forward its user's typing state for [conversationId]
     * (the hub conversation id as a decimal string, the protocol
     * rule) — [typing] `true` is START, `false` is STOP. The
     * phone gates it (its own typing-indicators toggle, live E2E
     * session — 1:1 peer ENCRYPTED, group [com.relay.sms.e2e
     * .GroupEncryptionState.Encrypted]) and sends the 0x04 data
     * SMS (1:1) or the 0x05 group frame through its own [com
     * .relay.sms.e2e.TypingIndicatorSender] path; a gated frame
     * is dropped silently — NO reply frame either way, so the
     * desktop sends this fire-and-forget and never waits for an
     * answer. No phone-side debouncing: the desktop debounces
     * (START once, STOP on stop / send / leave / clear) and the
     * phone forwards every frame it receives.
     */
    @Serializable
    data class SendTyping(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("typing") val typing: Boolean,
    )

    /**
     * Round 72 — client → server: a linked device asks the hub
     * to forward its user's viewing state for [conversationId]
     * (the hub conversation id as a decimal string, the protocol
     * rule) — [viewing] `true` is VIEWING, `false` is STOP. The
     * phone gates it (its own presence-indicators toggle, 1:1
     * only, live E2E session — see [E2eSyncSource.sendPresence])
     * and sends the 0x06 data SMS through its own [com.relay.sms
     * .e2e.PresenceSender] path; a gated frame is dropped
     * silently — NO reply frame either way, so a linked device
     * sends this fire-and-forget and never waits for an answer.
     * [t] is the sender's time in epoch millis — INFORMATIONAL
     * ONLY (it defaults to 0, so a sender that carries no clock
     * still parses): the phone forwards immediately, and the
     * receiver expires on its OWN clock from receipt (45 s, same
     * as the phone) and never uses `t` for expiry (clock skew).
     * No phone-side debouncing: the tablet debounces (VIEWING
     * once, heartbeat every 20 s, STOP on leave) and the phone
     * forwards every frame it receives. Round 73 — groups ride
     * this frame too (the 0x0C group frame, [com.relay.sms.e2e
     * .PresenceSender.sendGroupPresence]); the "1:1 only" gate
     * is gone.
     */
    @Serializable
    data class SendPresence(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("viewing") val viewing: Boolean,
        @SerialName("t") val t: Long = 0L,
        // State + read claim, mirroring [Presence]: a linked
        // device at the bottom/scrolled/away with its honest
        // watermark. Absent = legacy [viewing] only.
        @SerialName("state") val state: String? = null,
        @SerialName("read_up_to") val readUpTo: Long? = null,
        @SerialName("e2e_message_id") val e2eMessageId: String? = null,
    )

    /**
     * Round 71 — client → server: a linked device asks the hub
     * to rename a group ([conversationId] is the hub
     * conversation id as a decimal string, the protocol rule) —
     * [customName] is the new name, or null / absent to clear
     * it. The phone normalizes the name ([com.relay.sms.domain
     * .model.GroupName], 40 chars, invisible characters
     * stripped), applies it to the conversation, and broadcasts
     * it to the group's Relay members as the 0x0B group-name
     * data SMS — the same path as the phone's own rename — so
     * every member sees the new name. A gated frame is dropped
     * silently — NO reply frame either way, so a linked device
     * sends this fire-and-forget and never waits for an answer.
     * The phone answers with the usual `conversation_updated`
     * push (the renamed conversation, with the new
     * `custom_name`), so the renaming device learns the
     * normalized name back through the normal sync. Group-only:
     * a 1:1 conversation id is dropped silently (the rename UI
     * is group-only, and a 1:1 name has no group id to address).
     */
    @Serializable
    data class RenameConversation(
        @SerialName("conversation_id") val conversationId: String,
        @SerialName("custom_name") val customName: String? = null,
    )

    /**
     * What the server makes of one incoming text frame. [Unknown] keeps
     * the connection (a newer client may send types this build does not
     * know yet); [Malformed] is a protocol violation.
     */
    sealed interface Parsed {
        data class Hello(val value: SyncProtocol.Hello) : Parsed
        data class Auth(val value: SyncProtocol.Auth) : Parsed
        data class Ping(val value: SyncProtocol.Ping) : Parsed
        data class Pong(val value: SyncProtocol.Ping) : Parsed
        data class SyncRequest(val value: SyncProtocol.SyncRequest) : Parsed
        data class MessagesRequest(val value: SyncProtocol.MessagesRequest) : Parsed
        data class SendMessage(val value: SyncProtocol.SendMessage) : Parsed
        data class MarkRead(val value: SyncProtocol.MarkRead) : Parsed
        data class MarkUnread(val value: SyncProtocol.MarkUnread) : Parsed
        data class MarkAllRead(val value: SyncProtocol.MarkAllRead) : Parsed
        data class SetPin(val value: SyncProtocol.SetPin) : Parsed
        data class SetArchived(val value: SyncProtocol.SetArchived) : Parsed
        data class SetMuted(val value: SyncProtocol.SetMuted) : Parsed

        /**
         * Settings commands (round 57): grouped under one sealed
         * sub-interface so the session handler dispatches them
         * through a single arm (the main dispatch sits at the
         * Detekt complexity cap (40)) — the same shape as the
         * live-calls commands and the E2E commands. The
         * `set_category_muted` frame predates the grouping.
         */
        sealed interface SettingsCommand : Parsed
        data class SetCategoryMuted(val value: SyncProtocol.SetCategoryMuted) : SettingsCommand
        data class SetConversationCategories(
            val value: SyncProtocol.SetConversationCategories,
        ) : SettingsCommand
        data class SetCustomFilterRules(
            val value: SyncProtocol.SetCustomFilterRules,
        ) : SettingsCommand
        data class SetCustomFilters(
            val value: SyncProtocol.SetCustomFilters,
        ) : SettingsCommand
        data class SetCustomCategories(
            val value: SyncProtocol.SetCustomCategories,
        ) : SettingsCommand
        data class SetMapsProvider(val value: SyncProtocol.SetMapsProvider) : SettingsCommand
        data class SetChatColor(val value: SyncProtocol.SetChatColor) : SettingsCommand
        data class SetChatBackground(val value: SyncProtocol.SetChatBackground) : SettingsCommand
        data class LeaveGroup(val value: SyncProtocol.LeaveGroup) : SettingsCommand
        data class LeavePlainGroup(val value: SyncProtocol.LeavePlainGroup) : SettingsCommand
        data class SetVault(val value: SyncProtocol.SetVault) : SettingsCommand
        data class SetBlocked(val value: SyncProtocol.SetBlocked) : Parsed
        data class SetReaction(val value: SyncProtocol.SetReaction) : Parsed
        data class SetPinnedMessage(val value: SyncProtocol.SetPinnedMessage) : Parsed
        data class AttachmentRequest(val value: SyncProtocol.AttachmentRequest) : Parsed
        data class AttachmentUploadStart(val value: SyncProtocol.AttachmentUploadStart) : Parsed
        data class AttachmentUploadChunk(val value: SyncProtocol.AttachmentUploadChunk) : Parsed
        data class ScheduleMessage(val value: SyncProtocol.ScheduleMessage) : Parsed
        data class CancelScheduled(val value: SyncProtocol.CancelScheduled) : Parsed
        data class CancelScheduledById(val value: SyncProtocol.CancelScheduledById) : Parsed
        data class ContactsRequest(val value: SyncProtocol.ContactsRequest) : Parsed
        data class AvatarRequest(val value: SyncProtocol.AvatarRequest) : Parsed
        data class StickerPackFileRequest(val value: SyncProtocol.StickerPackFileRequest) : Parsed
        data class CreateConversation(val value: SyncProtocol.CreateConversation) : Parsed
        data class SetContactPhoto(val value: SyncProtocol.SetContactPhoto) : Parsed

        /**
         * Live-calls commands (round 51): grouped under one sealed
         * sub-interface so the session handler dispatches them
         * through a single arm (the main dispatch sits at the
         * Detekt complexity cap).
         */
        sealed interface CallCommand : Parsed
        data class DialRequest(val value: SyncProtocol.DialRequest) : CallCommand
        data class EndCallRequest(val value: SyncProtocol.EndCallRequest) : CallCommand

        /**
         * Notes commands (round 63): grouped under one sealed
         * sub-interface so the session handler dispatches them
         * through a single arm (the main dispatch sits at the
         * Detekt complexity cap) — the same shape as the
         * live-calls commands and the E2E commands.
         */
        sealed interface NotesCommand : Parsed
        data class CreateNote(val value: SyncProtocol.CreateNote) : NotesCommand
        data class SaveNoteMessage(val value: SyncProtocol.SaveNoteMessage) : NotesCommand
        data class EditNoteMessage(val value: SyncProtocol.EditNoteMessage) : NotesCommand
        data class RenameNote(val value: SyncProtocol.RenameNote) : NotesCommand
        data class DeleteNote(val value: SyncProtocol.DeleteNote) : NotesCommand
        data class DeleteNoteMessage(val value: SyncProtocol.DeleteNoteMessage) : NotesCommand
        data class SetNotePin(val value: SyncProtocol.SetNotePin) : NotesCommand
        data class SetNotePinnedMessage(val value: SyncProtocol.SetNotePinnedMessage) : NotesCommand
        data class SetNoteArchived(val value: SyncProtocol.SetNoteArchived) : NotesCommand
        data class SetNoteVault(val value: SyncProtocol.SetNoteVault) : NotesCommand
        data class SetNoteCategory(val value: SyncProtocol.SetNoteCategory) : NotesCommand
        data class SetNoteColor(val value: SyncProtocol.SetNoteColor) : NotesCommand
        data class NoteMessagesRequest(val value: SyncProtocol.NoteMessagesRequest) : NotesCommand

        /**
         * E2E commands (round 42): grouped under one sealed
         * sub-interface so the session handler dispatches them
         * through a single arm (the main dispatch sits at the
         * Detekt complexity cap).
         */
        sealed interface E2eCommand : Parsed
        data class SetE2eVerified(val value: SyncProtocol.SetE2eVerified) : E2eCommand
        data class RetryE2eProbe(val value: SyncProtocol.RetryE2eProbe) : E2eCommand
        data class DirectRetry(val value: SyncProtocol.DirectRetry) : E2eCommand
        data class SendReadReceipt(val value: SyncProtocol.SendReadReceipt) : E2eCommand
        data class SendGroupReadReceipt(val value: SyncProtocol.SendGroupReadReceipt) : E2eCommand
        data class SendTyping(val value: SyncProtocol.SendTyping) : E2eCommand
        data class SendPresence(val value: SyncProtocol.SendPresence) : E2eCommand
        data class RenameConversation(val value: SyncProtocol.RenameConversation) : E2eCommand
        data class SetDisappearingTimer(
            val value: SyncProtocol.SetDisappearingTimer,
        ) : E2eCommand
        data class SetEncryptionSetting(val value: SyncProtocol.SetEncryptionSetting) : E2eCommand
        data class SetDisplaySetting(val value: SyncProtocol.SetDisplaySetting) : E2eCommand
        data class SetProfile(val value: SyncProtocol.SetProfile) : E2eCommand
        data class RequestMessagingDiagnostics(
            val value: SyncProtocol.RequestMessagingDiagnostics,
        ) : E2eCommand
        data class SetDiagnosticsResetDay(
            val value: SyncProtocol.SetDiagnosticsResetDay,
        ) : E2eCommand
        data class ResetMessagingDiagnostics(
            val value: SyncProtocol.ResetMessagingDiagnostics,
        ) : E2eCommand

        /**
         * Message-mutation commands (E2E edit/delete slice):
         * grouped under one sealed sub-interface so the session
         * handler dispatches them through a single arm, like the
         * settings/call/notes/E2E groups above.
         */
        sealed interface MessageCommand : Parsed
        data class EditMessage(val value: SyncProtocol.EditMessage) : MessageCommand
        data class DeleteMessage(val value: SyncProtocol.DeleteMessage) : MessageCommand
        data class DeleteMessages(val value: SyncProtocol.DeleteMessages) : MessageCommand
        data class ChunkRecoveryRequest(val value: SyncProtocol.ChunkRecoveryRequest) :
            MessageCommand
        data class ChunkedTransferCancel(
            val value: SyncProtocol.ChunkedTransferCancel,
        ) : MessageCommand

        /** Tablet pack-upload commands share one arm — the sub-interface
         * keeps this dispatch under the Detekt complexity cap (40). The
         * chunk / error frames are the Round B download answers reversed:
         * a linked device serving the hub's upload pull. */
        sealed interface StickerPackCommand : Parsed
        data class StickerPackUpload(val value: SyncProtocol.StickerPackUpload) :
            StickerPackCommand
        data class StickerPackFileChunk(val value: SyncProtocol.StickerPackFileChunk) :
            StickerPackCommand
        data class StickerPackFileError(val value: SyncProtocol.StickerPackFileError) :
            StickerPackCommand
        data class RenameStickerPack(val value: SyncProtocol.RenameStickerPack) :
            StickerPackCommand
        data class RemoveStickerPack(val value: SyncProtocol.RemoveStickerPack) :
            StickerPackCommand
        data class ReorderStickerPacks(val value: SyncProtocol.ReorderStickerPacks) :
            StickerPackCommand
        data class SetActiveStickerPacks(
            val value: SyncProtocol.SetActiveStickerPacks,
        ) : StickerPackCommand
        data class SetStickerRecents(
            val value: SyncProtocol.SetStickerRecents,
        ) : StickerPackCommand
        data class Unknown(val type: String?) : Parsed
        data object Malformed : Parsed
    }

    /**
     * Parses one incoming text frame. Never throws: bad JSON, a missing
     * `type`, or a wrongly-shaped known message all come back as
     * [Parsed.Malformed]; a well-formed message of an unknown type comes
     * back as [Parsed.Unknown].
     */
    fun parse(text: String): Parsed {
        val element = runCatching { json.parseToJsonElement(text) }.getOrNull()
            ?: return Parsed.Malformed
        val obj: JsonObject = runCatching { element.jsonObject }.getOrNull()
            ?: return Parsed.Malformed
        val type = obj["type"]?.jsonPrimitive?.content
        return when (type) {
            "hello" -> decode<Hello>(obj)?.let(Parsed::Hello) ?: Parsed.Malformed
            "auth" -> decode<Auth>(obj)?.let(Parsed::Auth) ?: Parsed.Malformed
            "ping" -> decode<Ping>(obj)?.let(Parsed::Ping) ?: Parsed.Malformed
            "pong" -> decode<Ping>(obj)?.let(Parsed::Pong) ?: Parsed.Malformed
            "sync_request" -> decode<SyncRequest>(obj)?.let(Parsed::SyncRequest) ?: Parsed.Malformed
            "messages_request" -> decode<MessagesRequest>(obj)?.let(Parsed::MessagesRequest) ?: Parsed.Malformed
            "send_message" -> decode<SendMessage>(obj)?.let(Parsed::SendMessage) ?: Parsed.Malformed
            "mark_read" -> decode<MarkRead>(obj)?.let(Parsed::MarkRead) ?: Parsed.Malformed
            "mark_unread" -> decode<MarkUnread>(obj)?.let(Parsed::MarkUnread) ?: Parsed.Malformed
            "mark_all_read" -> decode<MarkAllRead>(obj)?.let(Parsed::MarkAllRead) ?: Parsed.Malformed
            null -> Parsed.Malformed
            // The remaining post-auth frames live in [parseRemaining]:
            // one `when` for all of them pushed `parse` over the
            // Detekt complexity cap (40).
            else -> parseRemaining(type, obj)
        }
    }

    /**
     * The second half of [parse]: the Slice 3 write-back actions, the
     * Slice 4 attachment frames, the Phase 2 schedule frames, the
     * Slice 5 contact frames, the create-conversation frame, the
     * round-3 contact-photo frame. The live-calls frames live in
     * [parseCallFrames], the settings frames in [parseSettingsFrames] and
     * the note frames in [parseNoteFrames] — one more `when` arm here
     * would push this function over the Detekt complexity cap (40).
     * A well-formed message of an unknown type comes back as
     * [Parsed.Unknown], like in [parse].
     */
    private fun parseRemaining(type: String, obj: JsonObject): Parsed = when (type) {
        "set_pin" -> decode<SetPin>(obj)?.let(Parsed::SetPin) ?: Parsed.Malformed
        "set_archived" -> decode<SetArchived>(obj)?.let(Parsed::SetArchived) ?: Parsed.Malformed
        "set_muted" -> decode<SetMuted>(obj)?.let(Parsed::SetMuted) ?: Parsed.Malformed
        "set_blocked" -> decode<SetBlocked>(obj)?.let(Parsed::SetBlocked) ?: Parsed.Malformed
        "set_reaction" -> decode<SetReaction>(obj)?.let(Parsed::SetReaction) ?: Parsed.Malformed
        "set_pinned_message" -> decode<SetPinnedMessage>(obj)?.let(Parsed::SetPinnedMessage) ?: Parsed.Malformed
        "attachment_request" -> decode<AttachmentRequest>(obj)?.let(Parsed::AttachmentRequest) ?: Parsed.Malformed
        "attachment_upload_start" -> decode<AttachmentUploadStart>(obj)
            ?.let(Parsed::AttachmentUploadStart) ?: Parsed.Malformed
        "attachment_upload_chunk" -> decode<AttachmentUploadChunk>(obj)
            ?.let(Parsed::AttachmentUploadChunk) ?: Parsed.Malformed
        "schedule_message" -> decode<ScheduleMessage>(obj)?.let(Parsed::ScheduleMessage) ?: Parsed.Malformed
        "cancel_scheduled" -> decode<CancelScheduled>(obj)?.let(Parsed::CancelScheduled) ?: Parsed.Malformed
        "cancel_scheduled_by_id" -> decode<CancelScheduledById>(obj)
            ?.let(Parsed::CancelScheduledById) ?: Parsed.Malformed
        "contacts_request" -> decode<ContactsRequest>(obj)?.let(Parsed::ContactsRequest) ?: Parsed.Malformed
        "avatar_request" -> decode<AvatarRequest>(obj)?.let(Parsed::AvatarRequest) ?: Parsed.Malformed
        // No isValid gate here: an unsafe pack/file name is
        // answered with `sticker_pack_file_error`
        // `unknown_sticker_file`, not a protocol violation — the
        // requester may simply hold a stale snapshot.
        "sticker_pack_file_request" -> decode<StickerPackFileRequest>(obj)
            ?.let(Parsed::StickerPackFileRequest) ?: Parsed.Malformed
        "create_conversation" -> decode<CreateConversation>(obj)?.let(Parsed::CreateConversation) ?: Parsed.Malformed
        "set_contact_photo" -> decode<SetContactPhoto>(obj)?.let(Parsed::SetContactPhoto) ?: Parsed.Malformed
        else -> parseCallFrames(type, obj)
    }

    /** The live-calls frames, split out of [parseRemaining] like the settings frames. */
    private fun parseCallFrames(type: String, obj: JsonObject): Parsed = when (type) {
        "dial_request" -> decode<DialRequest>(obj)?.let(Parsed::DialRequest) ?: Parsed.Malformed
        "end_call_request" -> decode<EndCallRequest>(obj)?.let(Parsed::EndCallRequest) ?: Parsed.Malformed
        else -> parseSettingsFrames(type, obj)
    }

    /**
     * The settings frames: the category-mute frame, the
     * conversation-categories write-back, and the round-57
     * maps-provider frame. Split out of [parseRemaining] the same
     * way as the note frames — one more `when` arm there would push
     * it over the Detekt complexity cap (40).
     */
    private fun parseSettingsFrames(type: String, obj: JsonObject): Parsed = when (type) {
        "set_category_muted" -> decode<SetCategoryMuted>(obj)?.let(Parsed::SetCategoryMuted) ?: Parsed.Malformed
        "set_conversation_categories" -> decode<SetConversationCategories>(obj)
            ?.let(Parsed::SetConversationCategories) ?: Parsed.Malformed
        "set_custom_filter_rules" -> decode<SetCustomFilterRules>(obj)
            ?.let(Parsed::SetCustomFilterRules) ?: Parsed.Malformed
        "set_custom_filters" -> decode<SetCustomFilters>(obj)
            ?.let(Parsed::SetCustomFilters) ?: Parsed.Malformed
        "set_custom_categories" -> decode<SetCustomCategories>(obj)
            ?.let(Parsed::SetCustomCategories) ?: Parsed.Malformed
        "set_maps_provider" -> decode<SetMapsProvider>(obj)?.let(Parsed::SetMapsProvider) ?: Parsed.Malformed
        "set_chat_color" -> decode<SetChatColor>(obj)?.let(Parsed::SetChatColor) ?: Parsed.Malformed
        "set_chat_background" -> decode<SetChatBackground>(obj)?.let(Parsed::SetChatBackground)
            ?: Parsed.Malformed
        "leave_group" -> decode<LeaveGroup>(obj)?.let(Parsed::LeaveGroup) ?: Parsed.Malformed
        "leave_plain_group" -> decode<LeavePlainGroup>(obj)?.let(Parsed::LeavePlainGroup)
            ?: Parsed.Malformed
        "set_vault" -> decode<SetVault>(obj)?.let(Parsed::SetVault) ?: Parsed.Malformed
        else -> parseNoteFrames(type, obj)
    }

    /** The third part of [parse]: the round-36 phase-2 note frames. */
    private fun parseNoteFrames(type: String, obj: JsonObject): Parsed = when (type) {
        "create_note" -> decode<CreateNote>(obj)?.let(Parsed::CreateNote) ?: Parsed.Malformed
        "save_note_message" -> decode<SaveNoteMessage>(obj)?.let(Parsed::SaveNoteMessage) ?: Parsed.Malformed
        "edit_note_message" -> decode<EditNoteMessage>(obj)?.let(Parsed::EditNoteMessage) ?: Parsed.Malformed
        "rename_note" -> decode<RenameNote>(obj)?.let(Parsed::RenameNote) ?: Parsed.Malformed
        "delete_note" -> decode<DeleteNote>(obj)?.let(Parsed::DeleteNote) ?: Parsed.Malformed
        "delete_note_message" -> decode<DeleteNoteMessage>(obj)?.let(Parsed::DeleteNoteMessage) ?: Parsed.Malformed
        "set_note_pin" -> decode<SetNotePin>(obj)?.let(Parsed::SetNotePin) ?: Parsed.Malformed
        "set_note_pinned_message" -> decode<SetNotePinnedMessage>(obj)?.let(Parsed::SetNotePinnedMessage)
            ?: Parsed.Malformed
        "set_note_archived" -> decode<SetNoteArchived>(obj)?.let(Parsed::SetNoteArchived) ?: Parsed.Malformed
        "set_note_vault" -> decode<SetNoteVault>(obj)?.let(Parsed::SetNoteVault) ?: Parsed.Malformed
        "set_note_category" -> decode<SetNoteCategory>(obj)?.let(Parsed::SetNoteCategory) ?: Parsed.Malformed
        "set_note_color" -> decode<SetNoteColor>(obj)?.let(Parsed::SetNoteColor) ?: Parsed.Malformed
        "note_messages_request" -> decode<NoteMessagesRequest>(obj)
            ?.let(Parsed::NoteMessagesRequest) ?: Parsed.Malformed
        else -> parseE2eFrames(type, obj)
    }

    /** The fourth part of [parse]: the E2E frames (round 42), plus the round-69 receipt,
     * round-70 typing, round-72 presence, round-73 group-receipt + encryption-settings frames,
     * and the display-settings frame. */
    private fun parseE2eFrames(type: String, obj: JsonObject): Parsed = when (type) {
        "set_e2e_verified" -> decode<SetE2eVerified>(obj)?.let(Parsed::SetE2eVerified) ?: Parsed.Malformed
        "retry_e2e_probe" -> decode<RetryE2eProbe>(obj)?.let(Parsed::RetryE2eProbe) ?: Parsed.Malformed
        "direct_retry" -> decode<DirectRetry>(obj)?.let(Parsed::DirectRetry) ?: Parsed.Malformed
        "send_read_receipt" -> decode<SendReadReceipt>(obj)?.let(Parsed::SendReadReceipt) ?: Parsed.Malformed
        "send_group_read_receipt" -> decode<SendGroupReadReceipt>(obj)?.let(Parsed::SendGroupReadReceipt)
            ?: Parsed.Malformed
        "send_typing" -> decode<SendTyping>(obj)?.let(Parsed::SendTyping) ?: Parsed.Malformed
        "send_presence" -> decode<SendPresence>(obj)?.let(Parsed::SendPresence)
            ?: Parsed.Malformed
        "rename_conversation" -> decode<RenameConversation>(obj)?.let(Parsed::RenameConversation)
            ?: Parsed.Malformed
        "set_encryption_setting" -> decode<SetEncryptionSetting>(obj)?.let(Parsed::SetEncryptionSetting)
            ?: Parsed.Malformed
        "set_disappearing_timer" -> decode<SetDisappearingTimer>(obj)
            ?.let(Parsed::SetDisappearingTimer) ?: Parsed.Malformed
        "set_display_setting" -> decode<SetDisplaySetting>(obj)?.takeIf { it.isValid() }
            ?.let(Parsed::SetDisplaySetting) ?: Parsed.Malformed
        "set_profile" -> decode<SetProfile>(obj)?.takeIf { it.isValid() }
            ?.let(Parsed::SetProfile) ?: Parsed.Malformed
        "request_messaging_diagnostics" ->
            decode<RequestMessagingDiagnostics>(obj)
                ?.let(Parsed::RequestMessagingDiagnostics) ?: Parsed.Malformed
        "set_diagnostics_reset_day" -> decode<SetDiagnosticsResetDay>(obj)
            ?.takeIf { it.isValid() }
            ?.let(Parsed::SetDiagnosticsResetDay) ?: Parsed.Malformed
        "reset_messaging_diagnostics" ->
            decode<ResetMessagingDiagnostics>(obj)
                ?.let(Parsed::ResetMessagingDiagnostics) ?: Parsed.Malformed
        else -> parseMessageFrames(type, obj)
    }

    /** The fifth part of [parse]: the message-mutation frames (E2E edit/delete). */
    private fun parseMessageFrames(type: String, obj: JsonObject): Parsed = when (type) {
        "edit_message" -> decode<EditMessage>(obj)?.let(Parsed::EditMessage) ?: Parsed.Malformed
        "delete_message" -> decode<DeleteMessage>(obj)?.let(Parsed::DeleteMessage) ?: Parsed.Malformed
        "delete_messages" -> decode<DeleteMessages>(obj)?.let(Parsed::DeleteMessages) ?: Parsed.Malformed
        "chunk_recovery_request" -> decode<ChunkRecoveryRequest>(obj)
            ?.takeIf { it.isValid() }?.let(Parsed::ChunkRecoveryRequest)
            ?: Parsed.Malformed
        "chunked_transfer_cancel" -> decode<ChunkedTransferCancel>(obj)
            ?.takeIf { it.isValid() }?.let(Parsed::ChunkedTransferCancel)
            ?: Parsed.Malformed
        else -> parseStickerPackFrames(type, obj)
    }

    /**
     * The sixth part of [parse]: the tablet pack-upload frames.
     * Each is gated on its DTO's `isValid()` — a malformed
     * announcement / rename / removal / reorder / chunk is a
     * protocol violation, never a pack change to half-apply.
     * The file-error frame carries no validity gate (it only
     * aborts an upload the hub started).
     */
    private fun parseStickerPackFrames(type: String, obj: JsonObject): Parsed = when (type) {
        "sticker_pack_upload" -> decode<StickerPackUpload>(obj)?.takeIf { it.isValid() }
            ?.let(Parsed::StickerPackUpload) ?: Parsed.Malformed
        "sticker_pack_file_chunk" -> decode<StickerPackFileChunk>(obj)?.takeIf { it.isValid() }
            ?.let(Parsed::StickerPackFileChunk) ?: Parsed.Malformed
        "sticker_pack_file_error" -> decode<StickerPackFileError>(obj)
            ?.let(Parsed::StickerPackFileError) ?: Parsed.Malformed
        "rename_sticker_pack" -> decode<RenameStickerPack>(obj)?.takeIf { it.isValid() }
            ?.let(Parsed::RenameStickerPack) ?: Parsed.Malformed
        "remove_sticker_pack" -> decode<RemoveStickerPack>(obj)?.takeIf { it.isValid() }
            ?.let(Parsed::RemoveStickerPack) ?: Parsed.Malformed
        "reorder_sticker_packs" -> decode<ReorderStickerPacks>(obj)?.takeIf { it.isValid() }
            ?.let(Parsed::ReorderStickerPacks) ?: Parsed.Malformed
        "set_active_sticker_packs" -> decode<SetActiveStickerPacks>(obj)
            ?.takeIf { it.isValid() }
            ?.let(Parsed::SetActiveStickerPacks) ?: Parsed.Malformed
        "set_sticker_recents" -> decode<SetStickerRecents>(obj)
            ?.takeIf { it.isValid() }
            ?.let(Parsed::SetStickerRecents) ?: Parsed.Malformed
        else -> Parsed.Unknown(type)
    }

    private inline fun <reified T> decode(obj: JsonObject): T? =
        runCatching { json.decodeFromJsonElement<T>(obj) }.getOrNull()

    /** Encodes a message with its `type` field, ready to send. */
    fun encodeHello(value: Hello): String = withType(value, "hello").toString()

    fun encodeChallenge(value: Challenge): String = withType(value, "challenge").toString()

    fun encodeAuthOk(value: AuthOk): String = withType(value, "auth_ok").toString()

    fun encodeAuthFailed(value: AuthFailed): String = withType(value, "auth_failed").toString()

    fun encodePing(value: Ping): String = withType(value, "ping").toString()

    fun encodePong(value: Ping): String = withType(value, "pong").toString()

    /** The `revoked` message carries no payload, so it is a constant, not an encoder. */
    const val REVOKED_JSON = """{"type":"revoked"}"""

    fun encodeError(message: String): String = withType(Error(message), "error").toString()

    fun encodeSyncStarted(value: SyncStarted): String = withType(value, "sync_started").toString()

    fun encodeConversations(value: Conversations): String = withType(value, "conversations").toString()

    fun encodeMessagesBatch(value: MessagesBatch): String = withType(value, "messages_batch").toString()

    fun encodeSyncComplete(value: SyncComplete): String = withType(value, "sync_complete").toString()

    fun encodeMessageNew(value: MessageNew): String = withType(value, "message_new").toString()

    fun encodeMessageUpdated(value: MessageUpdated): String = withType(value, "message_updated").toString()

    /** E2E edit/delete slice — encodes a `message_deleted` frame (hub → client). */
    fun encodeMessageDeleted(value: MessageDeleted): String = withType(value, "message_deleted").toString()

    /** Encodes a `messages_deleted` batch frame (hub → client). */
    fun encodeMessagesDeleted(value: MessagesDeleted): String =
        withType(value, "messages_deleted").toString()

    /** E2E edit/delete slice — encodes an `edit_message` frame (client → hub). */
    fun encodeEditMessage(value: EditMessage): String = withType(value, "edit_message").toString()

    /** E2E edit/delete slice — encodes a `delete_message` frame (client → hub). */
    fun encodeDeleteMessage(value: DeleteMessage): String = withType(value, "delete_message").toString()

    /** Encodes a `delete_messages` batch frame (client → hub). */
    fun encodeDeleteMessages(value: DeleteMessages): String =
        withType(value, "delete_messages").toString()

    /** HD-send recovery — encodes a `chunk_recovery_request` frame (client → hub). */
    fun encodeChunkRecoveryRequest(value: ChunkRecoveryRequest): String =
        withType(value, "chunk_recovery_request").toString()

    /** Encodes a `chunked_transfer_cancel` frame (client → hub). */
    fun encodeChunkedTransferCancel(value: ChunkedTransferCancel): String =
        withType(value, "chunked_transfer_cancel").toString()

    fun encodeConversationUpdated(value: ConversationUpdated): String =
        withType(value, "conversation_updated").toString()

    fun encodeConversationDeleted(value: ConversationDeleted): String =
        withType(value, "conversation_deleted").toString()

    fun encodeSyncError(value: SyncError): String = withType(value, "sync_error").toString()

    fun encodeHubStatus(value: HubStatus): String = withType(value, "hub_status").toString()

    /** Round 66 — encodes a `typing` frame (hub → client). */
    fun encodeTyping(value: Typing): String = withType(value, "typing").toString()

    /** Round 69 — encodes a `presence` frame (hub → client). */
    fun encodePresence(value: Presence): String = withType(value, "presence").toString()

    /** Round 71 — encodes a `presence_snapshot` frame (hub → client). */
    fun encodePresenceSnapshot(value: PresenceSnapshot): String =
        withType(value, "presence_snapshot").toString()

    /** Direct-state sync — encodes a `direct_state` frame (hub → client). */
    fun encodeDirectState(value: DirectState): String =
        withType(value, "direct_state").toString()

    fun encodeCategoryMutes(value: CategoryMutes): String =
        withType(value, "category_mutes").toString()

    /** Round 67 item 14 — encodes a `custom_categories` frame (hub → client). */
    fun encodeCustomCategories(value: CustomCategories): String =
        withType(value, "custom_categories").toString()

    /** Relay Pro — encodes a `custom_filters` snapshot (hub → client). */
    fun encodeCustomFilters(value: CustomFilters): String =
        withType(value, "custom_filters").toString()

    /** Relay Pro — encodes a `set_custom_filters` write-back (client → hub). */
    fun encodeSetCustomFilters(value: SetCustomFilters): String =
        withType(value, "set_custom_filters").toString()

    /** Categories overhaul — encodes a `set_custom_categories` write-back. */
    fun encodeSetCustomCategories(value: SetCustomCategories): String =
        withType(value, "set_custom_categories").toString()

    fun encodeMapsProvider(value: MapsProvider): String =
        withType(value, "maps_provider").toString()

    /** Round 72 — encodes a `set_chat_background` frame (either direction). */
    fun encodeSetChatBackground(value: SetChatBackground): String =
        withType(value, "set_chat_background").toString()

    fun encodeMessageSent(value: MessageSent): String = withType(value, "message_sent").toString()

    fun encodeMessageFailed(value: MessageFailed): String = withType(value, "message_failed").toString()

    fun encodeActionResult(value: ActionResult): String = withType(value, "action_result").toString()

    fun encodeAttachmentChunk(value: AttachmentChunk): String =
        withType(value, "attachment_chunk").toString()

    fun encodeAttachmentError(value: AttachmentError): String =
        withType(value, "attachment_error").toString()

    fun encodeAttachmentUploadReady(value: AttachmentUploadReady): String =
        withType(value, "attachment_upload_ready").toString()

    fun encodeAttachmentUploadDone(value: AttachmentUploadDone): String =
        withType(value, "attachment_upload_done").toString()

    fun encodeAttachmentUploadError(value: AttachmentUploadError): String =
        withType(value, "attachment_upload_error").toString()

    fun encodeMessageScheduled(value: MessageScheduled): String =
        withType(value, "message_scheduled").toString()

    fun encodeScheduleCancelled(value: ScheduleCancelled): String =
        withType(value, "schedule_cancelled").toString()

    /** Round 71 — encodes a `scheduled_messages` frame (hub → client). */
    fun encodeScheduledMessages(value: ScheduledMessages): String =
        withType(value, "scheduled_messages").toString()

    /** Round 72 — encodes a `scheduled_message_new` frame (hub → client). */
    fun encodeScheduledMessageNew(value: ScheduledMessageNew): String =
        withType(value, "scheduled_message_new").toString()

    /** Round 72 — encodes a `scheduled_message_cancelled` frame (hub → client). */
    fun encodeScheduledMessageCancelled(value: ScheduledMessageCancelled): String =
        withType(value, "scheduled_message_cancelled").toString()

    fun encodeContacts(value: Contacts): String = withType(value, "contacts").toString()

    fun encodeContactUpdated(value: ContactUpdated): String =
        withType(value, "contact_updated").toString()

    fun encodeContactDeleted(value: ContactDeleted): String =
        withType(value, "contact_deleted").toString()

    fun encodeContactsError(value: ContactsError): String =
        withType(value, "contacts_error").toString()

    fun encodeConversationCreated(value: ConversationCreated): String =
        withType(value, "conversation_created").toString()

    fun encodeIncomingCall(value: IncomingCall): String = withType(value, "incoming_call").toString()

    fun encodeCallState(value: CallState): String = withType(value, "call_state").toString()

    fun encodeDialResult(value: DialResult): String = withType(value, "dial_result").toString()

    fun encodeEndCallResult(value: EndCallResult): String =
        withType(value, "end_call_result").toString()

    // -- Round 36 phase 2: notes sync encoders -------------------------

    fun encodeNotes(value: Notes): String = withType(value, "notes").toString()

    fun encodeNoteMessagesBatch(value: NoteMessagesBatch): String =
        withType(value, "note_messages_batch").toString()

    fun encodeNoteCreated(value: NoteCreated): String = withType(value, "note_created").toString()

    fun encodeNoteNew(value: NoteNew): String = withType(value, "note_new").toString()

    fun encodeNoteUpdated(value: NoteUpdated): String = withType(value, "note_updated").toString()

    fun encodeNoteDeleted(value: NoteDeleted): String = withType(value, "note_deleted").toString()

    fun encodeNoteMessageNew(value: NoteMessageNew): String =
        withType(value, "note_message_new").toString()

    fun encodeNoteMessageDeleted(value: NoteMessageDeleted): String =
        withType(value, "note_message_deleted").toString()

    fun encodeNoteMessageUpdated(value: NoteMessageUpdated): String =
        withType(value, "note_message_updated").toString()

    fun encodeNoteMessageSaved(value: NoteMessageSaved): String =
        withType(value, "note_message_saved").toString()

    fun encodeNoteMessageFailed(value: NoteMessageFailed): String =
        withType(value, "note_message_failed").toString()

    fun encodeNoteMessageIds(value: NoteMessageIds): String =
        withType(value, "note_message_ids").toString()

    // -- Round 42: E2E safety numbers + notices encoders -------------

    fun encodeE2eSafetyNumbers(value: E2eSafetyNumbers): String =
        withType(value, "e2e_safety_numbers").toString()

    fun encodeE2eNotices(value: E2eNotices): String =
        withType(value, "e2e_notices").toString()

    /** Round 73 — encodes an `encryption_settings` frame (hub → client). */
    fun encodeEncryptionSettings(value: EncryptionSettings): String =
        withType(value, "encryption_settings").toString()

    /** Messaging diagnostics — encodes a `messaging_diagnostics` frame (hub → client). */
    fun encodeMessagingDiagnostics(value: MessagingDiagnostics): String =
        withType(value, "messaging_diagnostics").toString()

    /** Display-settings sync — encodes a `display_settings` frame (hub → client). */
    fun encodeDisplaySettings(value: DisplaySettings): String =
        withType(value, "display_settings").toString()

    /** Licensing — encodes a `license_entitlement` frame (hub → client). */
    fun encodeLicenseEntitlement(value: LicenseEntitlement): String =
        withType(value, "license_entitlement").toString()

    /** Vault-PIN sync — encodes a `vault_pin` frame (hub → client). */
    fun encodeVaultPin(value: VaultPin): String =
        withType(value, "vault_pin").toString()

    /** Round 74 — encodes an `own_profile` frame (hub → client). */
    fun encodeOwnProfile(value: OwnProfile): String =
        withType(value, "own_profile").toString()

    /** Round 74 — encodes a `peer_profiles` frame (hub → client). */
    fun encodePeerProfiles(value: PeerProfiles): String =
        withType(value, "peer_profiles").toString()

    /** Sticker Round B — encodes a `sticker_packs` frame (hub → client). */
    fun encodeStickerPacks(value: StickerPacks): String =
        withType(value, "sticker_packs").toString()

    /** Sticker recents sync — encodes a `sticker_recents` frame (hub → client). */
    fun encodeStickerRecents(value: StickerRecents): String =
        withType(value, "sticker_recents").toString()

    /** Sticker Round B — encodes a `sticker_pack_file_chunk` frame (hub → client). */
    fun encodeStickerPackFileChunk(value: StickerPackFileChunk): String =
        withType(value, "sticker_pack_file_chunk").toString()

    /** Sticker Round B — encodes a `sticker_pack_file_error` frame (hub → client). */
    fun encodeStickerPackFileError(value: StickerPackFileError): String =
        withType(value, "sticker_pack_file_error").toString()

    /**
     * Tablet pack upload — encodes a `sticker_pack_file_request`
     * frame (hub → client: the hub pulling an announced pack's
     * file; the Round B request frame, reversed).
     */
    fun encodeStickerPackFileRequest(value: StickerPackFileRequest): String =
        withType(value, "sticker_pack_file_request").toString()

    /** Tablet pack upload — encodes a `sticker_pack_upload_result` frame (hub → client). */
    fun encodeStickerPackUploadResult(value: StickerPackUploadResult): String =
        withType(value, "sticker_pack_upload_result").toString()

    /**
     * The `type` field is not part of the data classes (it is routing,
     * not payload), so it is merged in at encode time: the class is
     * encoded to a JSON object and `type` is added. A tiny extra step
     * that keeps the models honest.
     */
    private inline fun <reified T> withType(value: T, type: String): JsonObject {
        val obj = json.encodeToJsonElement(serializer(), value).jsonObject
        return JsonObject(obj + ("type" to JsonPrimitive(type)))
    }
}
