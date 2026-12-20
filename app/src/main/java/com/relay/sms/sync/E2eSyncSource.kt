/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.e2e.PresenceSignal
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Round 42 — the seam between the sync engine and the phone's E2E
 * state (SYNC_PROTOCOL.md, E2E safety numbers + notices). The sync
 * package defines this contract and never sees Room, the DAOs, the
 * key material, or the probe manager: the implementation lives
 * outside the sync package and maps peer rows + notices to the
 * wire DTOs.
 *
 * A separate interface from [SyncMessageSource] on purpose: the E2E
 * store is a different subsystem (its own Room tables, its own
 * identity), and the engine's E2E surface — two full-set frames
 * plus two commands — deserves its own seam, like notes
 * ([NoteSyncSource]). The phone is the source of truth: the
 * desktop replaces its safety-number + notice sets wholesale on
 * every frame, and writes through the phone for verified flags
 * and probe retries.
 *
 * Verification is OPTIONAL (TOFU): messaging works encrypted
 * whether or not a peer is verified — the verified flag is just a
 * marker the user sets after comparing safety numbers out of
 * band. Nothing here gates sending on verification.
 *
 * All ids on the wire are decimal strings of the phone's Room ids.
 * The safety number crosses the link as the FORMATTED string (12
 * groups of 5 digits) — the desktop stores and displays it
 * verbatim, never re-deriving. The derivation itself lives in
 * exactly one place ([com.relay.sms.e2e.E2eSafetyNumber]), so
 * the desktop number is byte-identical to the phone's.
 */
/**
 * Display-settings sync — the display-settings half of the
 * [E2eSyncSource] contract: the snapshot source, the live flow,
 * and the write-back for `display_settings` /
 * `set_display_setting`. A separate interface so [E2eSyncSource]
 * stays under the Detekt TooManyFunctions ceiling for interfaces
 * (20): the E2E surface alone already holds 17 functions, and
 * these three would push it to exactly 20.
 */
interface DisplaySettingsSyncSource {

    /**
     * Display-settings sync — the phone's current display
     * settings — the snapshot source for `display_settings`.
     * Null when the settings are unreadable: the caller skips
     * the frame instead of sending the defaults, which would
     * wrongly overwrite a linked device's newer state.
     */
    suspend fun displaySettings(): SyncProtocol.DisplaySettings?

    /**
     * Display-settings sync — the live version of
     * [displaySettings]: re-emits whenever any display value
     * changes, so a phone-side toggle flip or preview-lines
     * pick re-sends the full set.
     */
    fun observeDisplaySettings(): Flow<SyncProtocol.DisplaySettings>

    /**
     * Display-settings sync — applies `set_display_setting`:
     * sets ONE display value on the phone ([setting] is one of
     * the [SyncProtocol.SetDisplaySetting] keys,
     * `show_avatars` / `show_categories` / `preview_lines`),
     * through the same DataStore write the mobile Appearance
     * screen uses. [value] is a boolean for the two toggles, 1
     * or 2 for `preview_lines` — the parse already checked the
     * shape, so a value that does not parse here answers the
     * same `unknown_setting` as a key it does not know.
     * Answers `ok: true` when applied, `ok: false` with code
     * `unknown_setting` for a key it does not know. The
     * collector's re-send of the full set is the confirmation —
     * the linked device applies the broadcast, not just the ack.
     */
    suspend fun setDisplaySetting(setting: String, value: JsonElement): ActionResult
}

/**
 * Profile sync — the profile half of the [E2eSyncSource]
 * contract: the snapshot sources, the live flows, and the
 * write-back for `own_profile` / `peer_profiles` /
 * `set_profile`. A separate interface so [E2eSyncSource]
 * stays under the Detekt TooManyFunctions ceiling for
 * interfaces (20): the E2E surface alone already holds 17
 * functions, and these five would push it to 22.
 */
interface ProfileSyncSource {

    /**
     * Round 74 — profile sync: the phone's OWN profile as a
     * wire DTO ([SyncProtocol.OwnProfile]), or null when it
     * cannot be read (the engine skips the frame then — the
     * defaults would wrongly overwrite a linked device's newer
     * state). The avatar rides as base64 (the 96 px thumbnail).
     */
    suspend fun ownProfile(): SyncProtocol.OwnProfile?

    /**
     * Round 74 — profile sync: the live version of
     * [ownProfile] — re-emits whenever the name, the avatar
     * hash, or the write time changes, so a phone-side profile
     * edit re-sends the full frame.
     */
    fun observeOwnProfile(): Flow<SyncProtocol.OwnProfile>

    /**
     * Round 74 — profile sync: every peer profile the phone
     * holds, as wire DTOs ([SyncProtocol.PeerProfiles]) — the
     * snapshot source for `peer_profiles`. A genuinely empty
     * set sends an empty list (the receiver clears its map);
     * a failed read throws, so the caller skips the frame.
     * Avatar thumbnails ride as base64.
     */
    suspend fun peerProfiles(): SyncProtocol.PeerProfiles

    /**
     * Round 74 — profile sync: the live version of
     * [peerProfiles] — re-emits whenever any peer profile
     * changes, so a pushed profile re-sends the full set.
     */
    fun observePeerProfiles(): Flow<SyncProtocol.PeerProfiles>

    /**
     * Round 74 — profile sync: applies `set_profile` — a
     * linked device's edit of the phone's OWN profile,
     * including `clear_avatar` (its Remove) — through the
     * same repository the mobile Settings screen writes
     * ([com.relay.sms.profile.OwnProfileRepository
     * .applyFromLinkedDevice]). Answers `ok: true` when the
     * name applied — a bad avatar never vetoes a good name, so
     * invalid avatar bytes are skipped (the old avatar stays)
     * and the answer is still `ok: true`; the next
     * `own_profile` frame carries the authoritative avatar
     * back. A write failure throws and the engine answers
     * `internal`. The collector's re-send of the full
     * `own_profile` frame is the confirmation — the linked
     * device applies the broadcast, not just the ack. After
     * applying, the hub pushes the new profile to every
     * ENCRYPTED peer (the same push a phone-side edit makes).
     */
    suspend fun setProfile(value: SyncProtocol.SetProfile): ActionResult
}

/**
 * Vault-PIN sync — the vault-PIN half of the [E2eSyncSource]
 * contract: the snapshot source and the live flow for
 * `vault_pin`. Hub → client only, no write-back: the phone is
 * the only place the PIN is set, changed, or disabled, and a
 * linked device only checks a typed PIN against the synced
 * verifier. A separate interface so [E2eSyncSource] stays under
 * the Detekt TooManyFunctions ceiling for interfaces (20), like
 * [DisplaySettingsSyncSource] and [ProfileSyncSource].
 */
interface VaultPinSyncSource {

    /**
     * Vault-PIN sync — the phone's current Vault PIN gate state
     * as a wire DTO ([SyncProtocol.VaultPin]): enabled with the
     * salted verifier material, or disabled with a null
     * verifier. Null when the state cannot be read: the caller
     * skips the frame instead of sending "disabled", which
     * would wrongly clear a linked device's gate.
     */
    suspend fun vaultPin(): SyncProtocol.VaultPin?

    /**
     * Vault-PIN sync — the live version of [vaultPin]: re-emits
     * whenever the PIN is set, changed, or disabled on the
     * phone, so the change reaches linked devices without a
     * reconnect.
     */
    fun observeVaultPin(): Flow<SyncProtocol.VaultPin>
}

/**
 * Messaging diagnostics — the diagnostics half of the
 * [E2eSyncSource] contract: the hub counts snapshot and its
 * reset write-backs. A separate interface so [E2eSyncSource]
 * stays under the Detekt TooManyFunctions ceiling, like
 * [DisplaySettingsSyncSource].
 */
interface MessagingDiagnosticsSyncSource {

    /**
     * Messaging diagnostics — the hub's current counts, the
     * snapshot source for `messaging_diagnostics`. Null when
     * no counter is wired (tests): the caller skips the
     * frame instead of sending zeroes that would overwrite
     * a linked device's real numbers.
     */
    suspend fun messagingDiagnostics(): SyncProtocol.MessagingDiagnostics?

    /**
     * Messaging diagnostics — applies
     * `set_diagnostics_reset_day` on the hub counter (the
     * same choice the phone's Diagnostics screen offers).
     * Answers the fresh snapshot on success, null when no
     * counter is wired.
     */
    suspend fun setDiagnosticsResetDay(
        resetDay: Int,
    ): SyncProtocol.MessagingDiagnostics?

    /**
     * Messaging diagnostics — applies
     * `reset_messaging_diagnostics` on the hub counter
     * (zero the counts, re-anchor the cycle to today).
     * Answers the fresh snapshot on success, null when no
     * counter is wired.
     */
    suspend fun resetMessagingDiagnostics(): SyncProtocol.MessagingDiagnostics?
}

interface E2eSyncSource :
    DisplaySettingsSyncSource,
    ProfileSyncSource,
    VaultPinSyncSource,
    MessagingDiagnosticsSyncSource {

    /**
     * Every peer with a row, address order — the snapshot source
     * for `e2e_safety_numbers`. Peers without keys yet carry a
     * null [SyncedE2ePeer.safetyNumber]. Never creates an
     * identity: our keys are only loaded when at least one peer
     * holds keys AND an account already exists.
     */
    suspend fun safetyNumbers(): List<SyncedE2ePeer>

    /**
     * The live version of [safetyNumbers]: re-emits whenever any
     * peer row changes, so a state flip, a key arrival, or a
     * verified toggle re-sends the full set.
     */
    fun observeSafetyNumbers(): Flow<List<SyncedE2ePeer>>

    /**
     * Every in-thread E2E notice, oldest first — the snapshot
     * source for `e2e_notices`.
     */
    suspend fun notices(): List<SyncedE2eNotice>

    /**
     * The live version of [notices]: re-emits whenever any notice
     * row changes, so a notice recorded while a desktop is linked
     * re-sends the full set.
     */
    fun observeNotices(): Flow<List<SyncedE2eNotice>>

    /**
     * Round 71 — the phone's current per-conversation last-seen
     * values, most-recently-seen first — the snapshot source for
     * `presence_snapshot`. The 1:1 half is read from the persisted
     * store ([com.relay.sms.data.local.datastore.PresenceLastSeenStore]),
     * which the phone already keeps capped at 200 conversations,
     * so the list is bounded without a second cap here. Round 72 —
     * group entries ride along too, merged in from the presence
     * manager's per-member map and its persisted group store
     * ([com.relay.sms.e2e.PresenceManager.groupLastSeenSnapshot],
     * capped at 200 entries in the store): one entry per
     * (group, member), each carrying its member as `sender`,
     * so a receiver can backfill per-member group
     * last-seen the same way. The receiver replaces its presence
     * maps with this list wholesale on every sync, which backfills
     * the heartbeats a linked device missed while it was away
     * (presence frames are fire-and-forget — there is no retry and
     * no live collector for this: the snapshot on connect is the
     * backfill, and live `presence` frames keep it fresh
     * afterwards).
     */
    suspend fun presenceSnapshot(): List<SyncedPresenceEntry>

    /**
     * Round 48 — the file ids of newly stored media keys, in
     * arrival order. The engine re-pushes the owning conversation
     * on each arrival: a pending message becomes decryptable, and
     * the message table itself never changes on a key arrival
     * (except the round-71 caption restore, which writes a
     * decrypted caption into the body when one exists), so the
     * conversation watch would not fire on its own.
     */
    fun observeMediaKeyArrivals(): Flow<String>

    /**
     * Round 48 — the conversation owning the pending message for
     * one media file id (via the part filename
     * `relay-media-<id>.bin`), or null when no message carries
     * that part yet (the key arrived before its MMS part — the
     * part's own arrival then pushes the message through the
     * normal new-message path).
     */
    suspend fun conversationForMediaKey(fileId: String): Long?

    /**
     * Applies `set_e2e_verified`: marks (or unmarks) the peer
     * verified in the phone's store. Creates the peer row when
     * none exists yet, like the phone's own sheet does. The
     * collector's re-send of the full set is the confirmation —
     * the desktop applies the broadcast, not just the ack.
     */
    suspend fun setVerified(address: String, verified: Boolean): ActionResult

    /**
     * Applies `retry_e2e_probe`: runs the manual probe for the
     * peer — the same one-probe-now path as the phone's Details
     * panel encryption-row tap (budget + discovery-toggle gates
     * lifted, address / blocked / ENCRYPTED gates still apply).
     * [method] picks the transport (desktop encryption-box
     * update): `"standard"` (or null — old desktops send no
     * method — or any unknown value) sends the probe as a data
     * SMS, `"alternate"` as one `RLYH:` text. Answers `ok: true`
     * when the probe went out — with `budgetExhausted` set when
     * the send consumed the last probe-budget slot — and `ok:
     * false` with a code per refusal: `unknown_conversation`
     * (no 1:1 conversation for the address), `not_one_to_one`,
     * `invalid_address`, `blocked`, `already_encrypted`,
     * `rate_limited` / `discovery_off` (unreachable from a
     * manual retry — the mapping is total anyway), `send_failed`
     * when the probe could not go out. The `message` is
     * user-facing: the desktop shows it verbatim in its dialog.
     */
    suspend fun retryProbe(address: String, method: String?): ActionResult

    /**
     * Round 69 — applies `send_read_receipt`: sends the 1:1 read
     * receipt (the 0x07 data SMS) for [conversationId], covering
     * everything dated at or before [readUpToMs] — the same
     * receipt the phone sends for its own reads, through the same
     * sender ([com.relay.sms.e2e.ReadReceiptSender]).
     *
     * Gated, in this order (the settings read last, like the
     * probe gates — a settings read must not precede a cheap
     * refusal): the conversation must exist, be 1:1 (a group
     * receipt rides the group frame, never this one), and its
     * peer must hold a live ENCRYPTED session; the phone's own
     * read-receipts toggle must be on. Returns `true` when the
     * receipt went out, `false` when it was gated off (or the
     * radio refused) — the caller answers NOTHING either way: a
     * gated frame is dropped silently, and a sent receipt needs
     * no ack (the desktop sends `send_read_receipt`
     * fire-and-forget).
     */
    suspend fun sendReadReceipt(conversationId: Long, readUpToMs: Long): Boolean

    /**
     * Round 73 — applies `send_group_read_receipt`: sends the
     * group read receipt (the 0x08 group frame) for
     * [conversationId], covering everything dated at or before
     * [readUpToMs] — the same receipt the phone sends for its
     * own group reads, through the same sender ([com.relay.sms
     * .e2e.ReadReceiptSender]).
     *
     * Gated, in this order (the settings read last, like the
     * probe gates — a settings read must not precede a cheap
     * refusal): the conversation must exist, be a group (a 1:1
     * receipt rides [sendReadReceipt], never this one), and the
     * group must be [com.relay.sms.e2e.GroupEncryptionState
     * .Encrypted]; the phone's own read-receipts toggle must be
     * on. Returns `true` when the receipt went out to at least
     * one member, `false` when it was gated off (or the radio
     * refused) — the caller answers NOTHING either way: a gated
     * frame is dropped silently, and a sent receipt needs no ack
     * (the desktop sends `send_group_read_receipt`
     * fire-and-forget).
     */
    suspend fun sendGroupReadReceipt(conversationId: Long, readUpToMs: Long): Boolean

    /**
     * Round 70 — applies `send_typing`: forwards the linked
     * device's typing state to the peer as the typing packet
     * (the 0x04 data SMS for 1:1, the 0x05 group frame for a
     * group), through the same sender ([com.relay.sms.e2e
     * .TypingIndicatorSender]) the phone uses for its own typing.
     * No debouncing here: the desktop debounces (START once,
     * STOP on stop / send / leave / clear) and the phone just
     * forwards what it receives — the same packet, same expiry
     * semantics as the phone's own typing.
     *
     * Gated, in this order (the settings read last, like the
     * probe gates and [sendReadReceipt] — a settings read must
     * not precede a cheap refusal): the conversation must exist;
     * a 1:1 peer must hold a live ENCRYPTED session, a group
     * must be [com.relay.sms.e2e.GroupEncryptionState.Encrypted]
     * (every member ENCRYPTED + group-capable — the same bar the
     * thread ViewModel's `canSendTyping` applies); the phone's
     * own typing-indicators toggle must be on. Returns `true`
     * when the packet went out, `false` when it was gated off
     * (or the radio refused) — the caller answers NOTHING either
     * way: a gated frame is dropped silently, and a sent typing
     * packet needs no ack (the desktop sends `send_typing`
     * fire-and-forget).
     */
    suspend fun sendTyping(conversationId: Long, typing: Boolean): Boolean

    /**
     * Round 72 — applies `send_presence`: forwards the linked
     * device's viewing state to the peer as the presence packet
     * (the 0x06 data SMS), through the same sender ([com.relay.sms
     * .e2e.PresenceSender]) the phone uses for its own viewing.
     * No debouncing here: the tablet debounces (VIEWING once,
     * heartbeat every 20 s, STOP on leave) and the phone just
     * forwards what it receives — the same packet, same expiry
     * semantics as the phone's own presence.
     *
     * Gated, in this order (the settings read last, like the
     * probe gates and [sendTyping] — a settings read must not
     * precede a cheap refusal): the conversation must exist; a
     * 1:1 peer must hold a live ENCRYPTED session, a group must
     * be [com.relay.sms.e2e.GroupEncryptionState.Encrypted]
     * (every member ENCRYPTED + group-capable — the same bar the
     * thread ViewModel's `canSendPresence` applies) — round 73:
     * groups ride the 0x0C group frame ([com.relay.sms.e2e
     * .PresenceSender.sendGroupPresence]), the round-72 "no group
     * presence packet exists yet" claim is stale. The phone's own
     * presence-indicators toggle must be on. Returns `true`
     * when the packet went out, `false` when it was gated off
     * (or the radio refused) — the caller answers NOTHING either
     * way: a gated frame is dropped silently, and a sent presence
     * packet needs no ack (the tablet sends `send_presence`
     * fire-and-forget).
     */
    suspend fun sendPresence(conversationId: Long, viewing: Boolean): Boolean =
        sendPresence(conversationId, PresenceSignal.of(viewing))

    /**
     * State + read-claim form of [sendPresence]: a linked
     * device's bottom/scrolled/away signal with its honest
     * read watermark, forwarded as the v2 presence packet.
     * Defaults to the viewing-only form.
     */
    suspend fun sendPresence(conversationId: Long, signal: PresenceSignal): Boolean =
        sendPresence(conversationId, signal.viewing)

    /**
     * Round 73 — the phone's current Encryption settings — the
     * snapshot source for `encryption_settings`. Null when the
     * settings are unreadable: the caller skips the frame
     * instead of sending the defaults, which would wrongly
     * overwrite a linked device's newer state.
     */
    suspend fun encryptionSettings(): SyncProtocol.EncryptionSettings?

    /**
     * Round 73 — the live version of [encryptionSettings]:
     * re-emits whenever any Encryption toggle changes, so a
     * phone-side toggle flip re-sends the full set.
     */
    fun observeEncryptionSettings(): Flow<SyncProtocol.EncryptionSettings>

    /**
     * Round 73 — applies `set_encryption_setting`: sets ONE
     * Encryption toggle on the phone ([setting] is one of the
     * [SyncProtocol.SetEncryptionSetting] keys,
     * `auto_discover_relay_contacts` / `typing_indicators` /
     * `presence_indicators` / `read_receipts`), through the
     * same DataStore write the mobile Encryption screen uses.
     * Answers `ok: true` when applied, `ok: false` with code
     * `unknown_setting` for a key it does not know. The
     * collector's re-send of the full set is the confirmation —
     * the desktop applies the broadcast, not just the ack.
     */
    suspend fun setEncryptionSetting(setting: String, value: Boolean): ActionResult

    /**
     * Round 71 — applies `rename_conversation`: renames the
     * group [conversationId] to [name] (null = clear it),
     * through the same rename the phone uses for its own
     * renames ([com.relay.sms.domain.usecase
     * .ToggleConversationStateUseCase.rename] — normalized,
     * stored, and broadcast to the group's Relay members as
     * the 0x0B group-name packet). Group-only: a 1:1
     * conversation id is refused (the rename UI is group-only).
     * Returns `true` when the rename was applied, `false` when
     * the conversation does not exist, is not a group, or the
     * write failed — the caller answers NOTHING either way: a
     * gated frame is dropped silently, and an applied rename
     * needs no ack (the renaming device learns the normalized
     * name back through the usual `conversation_updated` push).
     */
    suspend fun renameGroup(conversationId: Long, name: String?): Boolean
}

/**
 * Round 71 — one entry of the `presence_snapshot` frame.
 * [conversationId] is the hub conversation id as a decimal
 * string (the protocol rule: ids as decimal strings);
 * [lastSeen] is the peer's last activity time in epoch millis,
 * used verbatim by the receiver — never re-stamped with the
 * receipt time (clock skew).
 *
 * Round 72 — [sender] is the per-member half: the canonical
 * address of the group member this entry is about, present
 * only on group entries. Absent (null) means a 1:1 entry —
 * the peer is the conversation's single other member. The
 * field is optional with a null default, so an old receiver
 * (whose decoder ignores unknown keys) reads a group entry
 * as a 1:1 one and drops it at the group check, and an old
 * sender simply never sends group entries.
 */
@Serializable
data class SyncedPresenceEntry(
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("last_seen") val lastSeen: Long,
    @SerialName("sender") val sender: String? = null,
    // Live state while active: "bottom" | "scrolled" (absent
    // when not active, or from an old hub — never bottom).
    @SerialName("state") val state: String? = null,
)

/**
 * Round 42 — one peer of the `e2e_safety_numbers` frame. [state]
 * is the lowercase wire string of the peer state (`"encrypted"`,
 * `"probing"`, `"unknown"`, `"not_relay"`); [safetyNumber] is the
 * formatted 60-digit number (12 groups of 5 digits), or null when
 * the peer has no keys yet. The desktop displays the string
 * verbatim — it never derives a number itself.
 */
@Serializable
data class SyncedE2ePeer(
    @SerialName("address") val address: String,
    @SerialName("state") val state: String,
    @SerialName("safety_number") val safetyNumber: String? = null,
    @SerialName("verified") val verified: Boolean,
)

/**
 * Round 42 — one notice of the `e2e_notices` frame. [kind] is the
 * lowercase wire string of the notice kind (`"activated"`,
 * `"key_changed"`, `"key_changed_verified"`, `"deactivated"`, and
 * the round-49 group kinds `"group_activated"`,
 * `"group_deactivated"`, `"group_key_changed"`,
 * `"group_key_changed_verified"`); [date] is epoch millis — the
 * notice's position in the thread. Ids are decimal strings of the
 * phone's Room ids, per the protocol v1 convention. Round 49 —
 * [subject] is the canonical address of the member the notice is
 * about (the group key-change / deactivation notices name their
 * member); null for notices about the thread itself, and absent
 * on frames from an older phone build.
 */
@Serializable
data class SyncedE2eNotice(
    @SerialName("id") val id: String,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("kind") val kind: String,
    @SerialName("date") val date: Long,
    @SerialName("subject") val subject: String? = null,
)
