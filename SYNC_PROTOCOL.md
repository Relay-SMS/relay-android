# Relay sync protocol — Slice 1 (protocol version 1)

The phone is the hub and the LAN server; linked devices (desktop, another
phone, a tablet) are clients. Slice 1 covers discovery, pairing, and the
authenticated encrypted channel — no message content, contacts, or
notifications cross the channel yet. The desktop repo carries a matching
copy of this spec in `ARCHITECTURE.md` — keep the two in sync.

## Discovery (mDNS)

- Service type `_relay._tcp.`, instance name the phone's device model
  (e.g. `Pixel 8`), fixed port **47831**. The model (not a constant)
  so two hubs on one network are distinguishable; on an instance-name
  clash Android renames the second one (`Pixel 8 (2)`, …) — clients
  match on the service type and the `hub` TXT record, never the name.
- TXT records: `v=1`, `hub=<hub-id>` (the phone's stable hub id, a UUID
  generated on first run and stored on the phone), and — while a VPN
  tunnel is the phone's active network — `tip=<tunnel-ipv4>` (the
  phone's tunnel address; see "VPN / tunnel" below). Absent means no
  tunnel path right now.
- The phone advertises with `android.net.nsd` (NsdManager). The QR flow
  does not carry an address — discovery finds it.

## Pairing (QR)

- A linking device generates a stable Ed25519 keypair and a stable device
  id (UUID). Its QR encodes:
  `relay://pair?v=1&id=<device-id>&kind=<desktop|phone|tablet>&name=<url-encoded display name>&key=<base64url 32-byte Ed25519 public key>`
- The phone scans it in the Linked devices screen (CameraX preview +
  ZXing core decoding — no Play Services dependency), the user confirms,
  and the phone stores the device: id, kind, display name, public key,
  linked time. Pairing is one-way registration — the linking device needs
  no key from the phone.

## Transport + TLS

- WebSocket over TLS: `wss://<host>:47831/sync`. Server: Ktor (Netty
  engine, WebSockets plugin), running in a foreground service. Netty,
  not CIO: Ktor 3.x's CIO server engine has no HTTPS support — it throws
  on any `sslConnector`, which crashed the app on first server start
  (2026-11-13); `SyncEngineTlsTest` pins the engine+TLS combination.
- The phone generates a self-signed X.509 certificate on first run
  (CN = hub id, 10-year validity). The client pins its SHA-256 fingerprint
  on first connect (TOFU) — one pin per hub, keyed by hub id
  (`hub_fingerprint_<hub-id>.bin`; the legacy single
  `hub_fingerprint.bin` is only the fallback when the hub id is
  unknown). A fingerprint mismatch after pinning is a hard refusal.
  There is no unencrypted fallback. TLS 1.2 minimum.
- The TLS certificate is transport-only. Device authentication is the
  Ed25519 challenge/response below — two separate key systems by design.

## Wire protocol (JSON over WebSocket, protocol version 1)

Every message is a JSON object with a `type` field. The client speaks
first:

| Direction | Message | Shape |
|---|---|---|
| Client → server | `hello` | `{"type":"hello","protocol":1,"device_id":"...","kind":"desktop","name":"..."}` |
| Server → client | `challenge` | `{"type":"challenge","challenge":"<base64url 32 random bytes>"}` |
| Client → server | `auth` | `{"type":"auth","device_id":"...","signature":"<base64url 64-byte Ed25519 signature over the raw challenge bytes>"}` |
| Server → client | `auth_ok` | `{"type":"auth_ok","hub_id":"...","hub_name":"Pixel 8"}` |
| Server → client | `auth_failed` | `{"type":"auth_failed","reason":"unknown_device"\|"bad_signature"\|"revoked"\|"protocol"}` |
| Either way | `ping` / `pong` | `{"type":"ping","t":<unix ms>}` / `{"type":"pong","t":<same t>}` |
| Server → client | `revoked` | `{"type":"revoked"}` |
| Either way | `error` | `{"type":"error","message":"..."}` |

Auth flow: connect → `hello` → `challenge` → `auth` → `auth_ok` (or
`auth_failed`). A socket that has not completed auth within 10 seconds is
closed by the server. The challenge is issued to any client; the device
check happens at `auth` verification against the stored public key.

Heartbeat: the client sends `ping` every 30 seconds; the server answers
`pong`. The client treats a missed `pong` (10s) as a dead channel and
reconnects with backoff (1s, 2s, 5s, 10s, 30s cap). The server drops
clients silent for more than 90 seconds.

Revocation: removing a device on the phone closes its live socket
(sending `revoked` first) and deletes its stored key. Later auth attempts
from it get `unknown_device`.

## Slice 2 — message sync (protocol version 1)

Slice 2 syncs real conversations + messages from the phone to the
desktop over the Slice 1 channel. All ids on the wire are decimal
strings of the phone's Room ids. Attachments are metadata only in
Slice 2 — no bytes cross the channel yet.

| Direction | Message | Shape |
|---|---|---|
| Client → server | `sync_request` | `{"type":"sync_request","mode":"full"\|"new_only","since_message_id":"12345","supports_vault_conversations":true}` |
| Client → server | `messages_request` | `{"type":"messages_request","conversation_id":"123","before_id":"789","limit":200}` |
| Server → client | `sync_started` | `{"type":"sync_started","mode":"full","total_conversations":87,"total_messages":12340,"cursor_message_id":"98765","hub_is_default_sms":true}` |
| Server → client | `conversations` | `{"type":"conversations","conversations":[CONVERSATION, "…"],"has_more":false}` |
| Server → client | `messages_batch` | `{"type":"messages_batch","conversation_id":"123","messages":[MESSAGE, "…"],"has_more":true,"next_before_id":"456"}` |
| Server → client | `sync_complete` | `{"type":"sync_complete","cursor_message_id":"98765"}` |
| Server → client | `category_mutes` | `{"type":"category_mutes","muted_categories":["otp","promotional"]}` |
| Server → client | `custom_categories` | `{"type":"custom_categories","categories":[{"id":"12","name":"Family","color":"#1E4FD8","sort_order":0}],"assignments":[{"conversation_id":"123","categories":["builtin:otp","custom:12"]}]}` |
| Server → client | `e2e_safety_numbers` | `{"type":"e2e_safety_numbers","peers":[{"address":"+33612345678","state":"encrypted","safety_number":"12345 67890 …","verified":false}]}` |
| Server → client | `e2e_notices` | `{"type":"e2e_notices","notices":[{"id":"12","conversation_id":"123","kind":"activated","date":1793000000000},{"id":"13","conversation_id":"124","kind":"group_key_changed","subject":"+33612345678","date":1793000001000}]}` |
| Client → server | `set_e2e_verified` | `{"type":"set_e2e_verified","address":"+33612345678","verified":true}` |
| Client → server | `retry_e2e_probe` | `{"type":"retry_e2e_probe","address":"+33612345678","method":"standard"}` |
| Server → client | `message_new` | `{"type":"message_new","message":MESSAGE}` |
| Server → client | `message_updated` | `{"type":"message_updated","message_id":"789","conversation_id":"123","status":"delivered","reaction":"❤️"}` |
| Server → client | `message_deleted` | `{"type":"message_deleted","message_id":"789","conversation_id":"123"}` |
| Server → client | `conversation_updated` | `{"type":"conversation_updated","conversation":CONVERSATION}` |
| Server → client | `conversation_deleted` | `{"type":"conversation_deleted","conversation_id":"123"}` |
| Server → client | `sync_error` | `{"type":"sync_error","code":"hub_no_sms_access","message":"…"}` |
| Server → client | `hub_status` | `{"type":"hub_status","is_default_sms":false}` |
| Server → client | `typing` | `{"type":"typing","conversation_id":"123","sender":"+14845551234","typing":true,"t":1732800000000}` |
| Server → client | `presence` | `{"type":"presence","conversation_id":"123","sender":"+33612345678","viewing":true,"t":1732800000000,"state":"bottom","read_up_to":1732799999000,"e2e_message_id":"…"}` |
| Server → client | `presence_snapshot` | `{"type":"presence_snapshot","entries":[{"conversation_id":"123","last_seen":1732800000000},{"conversation_id":"124","sender":"+33612345678","last_seen":1732800000000}]}` |
| Server → client | `direct_state` | `{"type":"direct_state","conversation_id":"123","address":"+33612345678","state":"reconnecting","retry_after_seconds":240,"direct_enabled":true}` |
| Client → server | `direct_retry` | `{"type":"direct_retry","conversation_id":"123","address":"+33612345678"}` |
| Client → server | `send_read_receipt` | `{"type":"send_read_receipt","conversation_id":"123","read_up_to":1732800000000}` |
| Client → server | `send_group_read_receipt` | `{"type":"send_group_read_receipt","conversation_id":"123","read_up_to":1732800000000}` |
| Client → server | `send_typing` | `{"type":"send_typing","conversation_id":"123","typing":true}` |
| Client → server | `send_presence` | `{"type":"send_presence","conversation_id":"123","viewing":true,"t":1732800000000,"state":"scrolled","read_up_to":1732799999000,"e2e_message_id":"…"}` |
| Client → server | `rename_conversation` | `{"type":"rename_conversation","conversation_id":"123","custom_name":"Family"}` |
| Server → client | `encryption_settings` | `{"type":"encryption_settings","auto_discover_relay_contacts":false,"typing_indicators":true,"presence_indicators":true,"read_receipts":true}` |
| Client → server | `set_encryption_setting` | `{"type":"set_encryption_setting","setting":"read_receipts","value":false}` |
| Server → client | `messaging_diagnostics` | `{"type":"messaging_diagnostics","month":"2026-12","user_message_segments":120,"internal_segments":45,"media_key_segments":6,"mms_dispatched":9,"encrypted_messages_sent":80,"cycle_start":"2026-12-01","next_reset":"2027-01-01","reset_day":1}` |
| Client → server | `request_messaging_diagnostics` | `{"type":"request_messaging_diagnostics"}` |
| Client → server | `set_diagnostics_reset_day` | `{"type":"set_diagnostics_reset_day","reset_day":15}` |
| Client → server | `reset_messaging_diagnostics` | `{"type":"reset_messaging_diagnostics"}` |
| Server → client | `display_settings` | `{"type":"display_settings","show_avatars":true,"show_categories":true,"preview_lines":2}` |
| Client → server | `set_display_setting` | `{"type":"set_display_setting","setting":"preview_lines","value":1}` |
| Server → client | `vault_pin` | `{"type":"vault_pin","vault_pin_enabled":true,"vault_pin_verifier":{"algorithm":"PBKDF2-HMAC-SHA512","salt_base64":"AAECAwQFBgcICQoLDA0ODw==","hash_base64":"ICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj8=","iterations":210000}}` |
| Client → server | `set_chat_background` | `{"type":"set_chat_background","conversation_id":"123","kind":"image","image_b64":"<base64 JPEG>","brightness":75}` |
| Server → client | `set_chat_background` | `{"type":"set_chat_background","conversation_id":"123","kind":"image","image_b64":"<base64 JPEG>","brightness":75}` |
| Server → client | `sticker_packs` | `{"type":"sticker_packs","packs":[{"id":"3f2a…","title":"Cats","author":"…","cover_file":"0.webp","created_at":1732800000000,"stickers":[{"file":"0.webp","emoji":"😀","size_bytes":41234,"sha256":"ab12…"}]}]}` |
| Client → server | `sticker_pack_file_request` | `{"type":"sticker_pack_file_request","pack_id":"3f2a…","file":"0.webp"}` |
| Server → client | `sticker_pack_file_chunk` | `{"type":"sticker_pack_file_chunk","pack_id":"3f2a…","file":"0.webp","offset":0,"data_base64url":"…","final":false}` |
| Server → client | `sticker_pack_file_error` | `{"type":"sticker_pack_file_error","pack_id":"3f2a…","file":"0.webp","code":"unknown_sticker_file","message":"…"}` |

Flow: the desktop sends `sync_request` after auth. The optional
`supports_vault_conversations` boolean declares that this client
can hold Vault conversations behind its own Vault PIN gate (see
"Vault conversation sync" below); absent or `false` keeps the
pre-Vault-sync behavior exactly. The phone answers
`sync_started` (totals + the current max message id as the cursor),
streams the conversation snapshot in batches of 100 (most recent
first), then — in `full` mode — every conversation's messages in
batches of 200, newest first, most-recent conversation first, then
`sync_complete`. In `new_only` mode the message stream is skipped:
the list syncs, threads start empty, and the `sync_started` cursor
is the "now" cursor. A `sync_request` with `since_message_id > 0`
(reconnect) sends the full conversation snapshot plus a delta — the
messages above the cursor, per conversation — instead of the full
history; those delta batches carry `has_more: false` (no `before_id`
continuation for a delta range).

`messages_request` is the targeted fetch: gap-fill, repair of one
conversation, or on-demand fetch. The phone answers with one
`messages_batch`; an unknown conversation id gets a plain `error`
(the socket stays up). `limit` is capped at 200 by the server.

Live push runs from auth onwards, concurrently with the initial
stream — upserts by id make duplicates harmless. `message_new` is
one live message; `conversation_updated` carries the full row (and
is also the read-state indicator: `unread: 0` means the phone marked
the conversation read); `conversation_deleted` fires when a
conversation disappears from the phone. A new conversation arrives
as `conversation_updated` followed by a `message_new` for each of
its messages, oldest first — so a first text from a new number
notifies on the desktop like any other (the desktop notifies only
from `message_new`). `message_updated` is
partial — only changed fields are present (`status`, `reaction`,
`read`, `starred`, `read_at`); a removed reaction rides as
`"reaction_removed": true`, since a null `reaction` would be
omitted on encode and read as "unchanged". A `read_at` on the
update is the peer's first-read time for an outgoing message —
an absent `read_at` never clears a stored read time.

`sync_error` codes: `hub_no_sms_access` (READ_SMS missing on the
phone — the debug build needs the manual grant, since only one app
can hold the default-SMS role), `hub_mirror_empty` (permission
granted but the phone's message import hasn't run yet), `internal`
(anything else; the message stays generic, never a stack trace).

`hub_status` is the default-SMS warning. Every `sync_started`
carries `hub_is_default_sms`, and the phone pushes `hub_status`
to all connected devices the moment the role changes: the service
listens for the system's `ACTION_DEFAULT_SMS_PACKAGE_CHANGED`
broadcast (sent to both the old and the new default package) and
answers it with an immediate re-check + broadcast. A 30 s re-check
on the silence-watchdog tick stays as a safety net in case the
broadcast is ever missed on some device. (`RoleManager`'s own
role-change listener is a system API, absent from the public SDK,
so the broadcast is the instant mechanism.) When the hub app is
not the default SMS app, new messages only reach its mirror on app
open or the periodic import — so the desktop shows a persistent
banner above the conversation search until the phone reports it is
the default again.

`hub_status` also carries the tunnel address: when the phone's VPN
tunnel comes up or goes down mid-session, the phone pushes
`hub_status` with `tunnel_ip` (see "VPN / tunnel" below), so the
desktop learns the tunnel address without a re-scan.

`typing` (round 66) is the typing-indicator frame, hub → client
only: when the hub receives a peer typing packet (round 62/65 data
SMS — 1:1 type 0x04, group type 0x05), it forwards the PEER's
typing state to every authenticated session, so a linked device
(a tablet in client mode, or the desktop) can display it — the
animated bubble in the thread ("Name is typing" / "Name, Name are
typing" in groups) and the 3 dots on the conversation list, the
same rendering as the phone. The hub's OWN user typing is local to
the hub phone and is never forwarded. `conversation_id` is the hub
conversation id as a decimal string (the protocol rule: ids as
decimal strings); `sender` is the canonical sender address (the
1:1 peer, or the typing member in a group); `typing` `true` is
START / heartbeat, `false` is STOP. `t` is the hub receipt time in
epoch millis — INFORMATIONAL ONLY: receivers expire on their OWN
clock from receipt (10 s, same as the phone) and must never use
`t` for expiry (clock skew). The frame is best-effort on both
sides: the hub forwards only for conversations it can resolve (a
peer typing packet with no conversation is dropped before any
forward), and a receiver that does not know the conversation drops
the frame silently. A linked device never SENDS typing — display
only, by design.

`presence` (round 69) is the presence frame, hub → client only:
the mirror of `typing` for presence. When the hub receives a peer
presence packet (round 67 data SMS, type 0x06 — VIEWING on
thread-open plus a 20 s heartbeat, STOP on leave), it forwards the
PEER's presence state to every authenticated session, so a linked
device can show "Active now" / "Last seen …" in the thread header,
the same rendering as the phone. The hub's OWN user viewing is
local to the hub phone and is never forwarded. `conversation_id`
is the hub conversation id as a decimal string; `sender` is the
CANONICAL peer address; `viewing` `true` is VIEWING / heartbeat,
`false` is STOP. Optional `state` (`"away"` | `"bottom"` |
`"scrolled"`) refines `viewing` (bottom/scrolled are both
`viewing:true`): only **bottom** auto-reads new arrivals.
Optional `read_up_to` (epoch millis) + `e2e_message_id` carry
the peer's honest read claim on the state change — receivers
mark outgoing read up to it like a read receipt, so no
per-text receipt is sent while presence is on. Absent fields
mean a legacy sender (`viewing` = bottom/away, no claim).
`t` is the hub receipt time in epoch millis —
INFORMATIONAL ONLY: receivers expire on their OWN clock from
receipt (45 s, same as the phone) and must never use `t` for
expiry (clock skew). Best-effort on both sides, like typing: the
hub forwards only for conversations it can resolve, and a
receiver that does not know the conversation drops the frame
silently. A linked device sends its own viewing state via
`send_presence` (round 72) — see below; the `presence` frame
itself is hub → client only.

`presence_snapshot` (round 71) is the presence backfill, hub →
client only: the CANONICAL shape is the entries array —
`{"type":"presence_snapshot","entries":[{"conversation_id":"123","last_seen":1732800000000}]}` —
and the phone sends ONLY this shape. (The desktop also accepts an
object-map fallback, `{"type":"presence_snapshot","last_seen":{"123":1732800000000}}`,
for robustness — receivers should accept it, but nothing the phone
sends ever uses it.) The phone sends the snapshot after every
`sync_request` — both `full` and `new_only` — right after the
snapshot, after `e2e_notices` and before `custom_categories`, so a
linked device learns the phone's current last-seen values on every
(re)connect. The entries are the phone's per-conversation
last-seen timestamps, most-recently-seen first; `conversation_id` is
the hub conversation id as a decimal string, `last_seen` is the
peer's last activity time in epoch millis. 1:1 entries come from the
persisted store (round 69 `PresenceLastSeenStore`, capped at 200
conversations). Group entries (round 72) carry an optional `sender`
— the CANONICAL member address — one entry per group member, merged
most-recent-first with the 1:1 entries; an absent or null `sender`
means a 1:1 entry. An entry for a peer/member currently active
also carries optional `state` (`"bottom"` | `"scrolled"`); absent
state is never bottom (old hub). Group last-seen is persisted per member on the
hub (capped at 200 entries), so after a hub restart the snapshot
still carries the restored group entries. The phone is the source
of truth: the receiver replaces its presence map with the snapshot
WHOLESALE — an empty `entries` is a real state (no conversation
has a last-seen yet) and clears the receiver's map — and uses the
snapshot's timestamps DIRECTLY as the last-seen values, never
re-stamping them with the receipt time (clock skew: the phone's
clock wrote them, the receiver's clock ages them). A failed read on the phone skips the frame (an empty
set would wrongly clear the receiver's state) and the next sync
re-sends it. The snapshot is the backfill — it does not replace
the live `presence` frames, which keep the map fresh afterwards
(VIEWING heartbeats, STOP on leave), and it is never sent outside
a sync: there is no live collector for it.

**Group presence (`0x0C` data SMS, round 72).** When a member
views a group thread, their phone sends one data SMS on the
handshake port (47832) to EVERY other member — the same invisible
transport as group typing (`0x05`), presence (`0x06`), and the
group read receipt (`0x08`). The v2 packet is 47 bytes:
`[RLYH:4][version:1=0x02][type:1=0x0C][group id:16][state:1]
[read up to:8, big-endian epoch ms][newest readable UUID:16]`
(zero UUID = none). The 1:1 presence packet (`0x06`) is the same
shape minus the group id: 31 bytes. Legacy v1 frames (23 / 7
bytes, version `0x01`, state `0x01` = bottom / `0x00` = away, no
read claim) still decode. The group id is the same id as group
typing / group boot status request (`0x0A`) / group read receipt,
derived from the full member list. The state byte is `0x00` =
away, `0x01` = viewing at the bottom (within two screen lengths;
auto-reads), `0x02` = viewing scrolled up (active, no auto-read);
unknown values decode as away. Bottom<->scrolled transitions
debounce ~2 s and the read claim freezes while scrolled.
Receivers record per-member presence, mark outgoing read up to
the claim (per-member store for groups), and forward state +
claim to linked devices through the `presence` sync frame.
Old builds drop the v2 frame silently (presence degrades to no
status; standalone receipts still work with presence off).

**Last viewed (`0x0D` data SMS, round 73) — the boot-ping fix.**
The 1:1 presence packet (`0x06`) carries no timestamp, so a peer
answering a boot request could not report its real last-active
time — and the hub stamped the answer's ARRIVAL time as last-seen,
overwriting the peer's real last-seen with the time of the answer.
The boot answer now carries the persisted last time the sender
viewed the 1:1 thread in a NEW frame, sent right after the STOP:
15 bytes,
`[RLYH:4][version:1=0x01][type:1=0x0D][viewed at:8, big-endian epoch ms]`.
The receiver records the REPORTED time as last-seen (forward-only:
an older report never regresses a newer live signal), never the
arrival time. A thread the sender never viewed sends no frame —
there is nothing to report. The frame is NOT forwarded to linked
devices: the live `presence` sync frame carries a receipt-time
`t` that receivers stamp with their own clock, so forwarding
would re-stamp the arrival time on the tablet and the desktop.
Linked devices learn the corrected value from the next
`presence_snapshot` backfill, which reads the hub's map verbatim.
Old builds drop an unknown `0x0D` silently — the boot answer
still works as "reachable" for them (the STOP still goes out),
and the hub then falls back to the "don't stamp" protection: a
STOP arriving within 10 minutes of OUR boot request to that peer
clears "Active now" but stamps NOTHING, keeping the existing
last-seen.

**Group last viewed (`0x0E` data SMS, round 73).** The group
variant of `0x0D`: 31 bytes,
`[RLYH:4][version:1=0x01][type:1=0x0E][group id:16][viewed at:8, big-endian epoch ms]`.
The group id is the same id as group presence (`0x0C`) / group
boot status request (`0x0A`) / group read receipt, derived from
the full member list. Sent by the boot responder right after the
group STOP, to every member, carrying the persisted last time the
sender viewed that group thread. The receiver records the
REPORTED time as that member's group last-seen (forward-only,
persisted per member like all group last-seen), never the arrival
time.
Same old-build degradation as `0x0D`, and the same "don't stamp"
protection for the group STOP (10-minute window per member).

Group boot status check (round 71) needs NO new sync frame: on
boot the hub sends a group status request (a `0x0A` data SMS,
phone-to-phone — not a sync frame) to each member of each
encrypted group, asking for the group's current presence and
read state. The answers arrive through the existing paths: the
member's STOP clears "Active now" on the hub and is NOT forwarded
to linked devices (round 73 — a boot-answer STOP stamps nothing,
and forwarding it would stamp the arrival time there; the
corrected value rides the next `presence_snapshot`), the
last-viewed frame (`0x0E`) records the member's reported
last-viewed time as group last-seen, and the group read receipt
(`0x08`) lands through the existing group-receipt handling and
the normal conversation/message sync — so a linked device sees
the refreshed state with no new frame to parse.

`send_read_receipt` (round 69) is the read-receipt request frame,
client → server only: a linked device that just marked a 1:1
encrypted thread read asks the hub to send the 1:1 read receipt
(the 0x07 data SMS) for it. `conversation_id` is the hub
conversation id as a decimal string; `read_up_to` is the "read up
to" watermark in epoch millis — everything dated at or before it
has been read. The phone gates it (its own read-receipts toggle,
1:1 only, live E2E session) and sends the receipt through the same
sender as its own receipts; a gated frame is dropped silently, and
the phone answers NOTHING either way — the desktop sends this
fire-and-forget and never waits for a reply. Group reads never
ride this frame (the group receipt has its own frame,
`send_group_read_receipt`, round 73 — see below).

`send_group_read_receipt` (round 73) is the group read-receipt
request frame, client → server only — the exact mirror of
`send_read_receipt` for groups: a linked device that just marked
a group encrypted thread read asks the hub to send the group read
receipt (the 0x08 group frame, one data SMS per member) for it.
Same fields (`conversation_id` as a decimal string, `read_up_to`
watermark in epoch millis), same gates (the phone's own
read-receipts toggle, group only, group fully encrypted), same
fire-and-forget shape: a gated frame is dropped silently and the
phone answers NOTHING either way. A 1:1 id on this frame is
dropped, like a group id on `send_read_receipt`.

`encryption_settings` (round 73) is the Encryption-settings
snapshot, hub → client only: the phone's Encryption and
Sending → Relay only toggles after every `sync_request` (right
after `presence_snapshot`) and whenever any toggle changes on
the phone. The phone is the source of truth: the receiver
replaces its copy wholesale. Fields, all booleans: the four
original toggles are required — `auto_discover_relay_contacts`
(automatic Relay discovery, outbound probing only — default
`false`), `typing_indicators` (default `true`),
`presence_indicators` (default `true`), `read_receipts`
(default `true`) — and three later fields are optional for
older peers (absent = the phone default): `carrier_safe_mode`
(default `false`), `avatar_sms_fallback` (send profile photos
by SMS if MMS is unavailable — default `false`), and
`hd_photos_videos` (HD photos & videos / chunked HD sending —
default `true`; Carrier-safe never changes it), plus two
direct-extras fields (2026-12-26): `direct_extras` (typing/
presence/read over a direct phone-to-phone connection —
default `true`) and `sms_fallback_extras` (extras fall back
to SMS when no direct connection is available — default
`false`, so they are skipped instead of spending segments), plus
`plaintext_system_storage` (2026-12-29: encrypted texts leave a
readable copy in Android SMS storage — default `true`; off keeps
only encoded fragments there).
The four
original toggles are
SEND-ONLY toggles: turning one OFF stops the phone (and, through
the hub, the linked device) SENDING that signal — incoming
signals still show. In particular turning `read_receipts` off
does not stop the phone seeing the peer's receipts (Kristin's
open question, inherited, not resolved here). A linked device
writes one toggle back with `set_encryption_setting` (below); the
re-send of this frame is the confirmation the other linked
devices apply. A null read on the phone skips the frame (the
defaults would wrongly overwrite a linked device's newer state).

`set_encryption_setting` (round 73) is the Encryption-settings
write-back, client → server only: `setting` is one of the
snapshot field names (`auto_discover_relay_contacts`,
`typing_indicators`, `presence_indicators`, `read_receipts`,
`carrier_safe_mode`, `avatar_sms_fallback`, `hd_photos_videos`,
`direct_extras`, `sms_fallback_extras`,
`plaintext_system_storage`),
`value` is the new state (REQUIRED — a missing flag is
malformed). The phone applies it to its own settings (the same
DataStore the mobile Encryption screen writes) and answers
`action_result`: `ok: true` when applied, `ok: false` with code
`unknown_setting` for a key it does not know — the sender reverts
its optimistic toggle on refusal. One setting, one in-flight
write at most.

`messaging_diagnostics` is the hub phone's
encrypted-communication counts for the current carrier cycle
(Settings → Sending → Diagnostics on the phone), hub → client
only, after every `sync_request` (right after
`encryption_settings`) and in answer to the write-backs below.
The hub is authoritative: `month` (`yyyy-MM`),
`user_message_segments`, `internal_segments` (automatic
signals, broken down by kind in `internal_presence_segments`,
`internal_typing_segments`, `internal_read_receipt_segments`,
`internal_profile_avatar_segments`,
`internal_handshake_key_segments`, `internal_mutation_segments`
and `internal_other_segments` — absent from a hub predating
the breakdown, read as 0), `media_key_segments`,
`mms_dispatched` (shown
separately, never in the SMS total), `encrypted_messages_sent`,
`cycle_start` / `next_reset` (the hub's local ISO dates), and
`reset_day` (1–31), and `per_address` (SMS segments per
canonical address this cycle — plain + encrypted + automatic +
media-key, MMS itself never added — so a linked device's thread
header can show the open conversation's live count; absent from
a hub predating it, receivers hide that pill). Direct-extras
measurement fields (2026-12-26, absent = 0 from an older hub):
`direct_setup_sms_segments` and `fallback_extras_sms_segments`
(attribution subsets of `internal_segments`, never additions),
`direct_extras_carried`, `direct_connected_minutes`, and
`fallback_extras_suppressed`. The counts never
leave the authenticated
device link — nothing is uploaded. A hub with no counter wired
skips the frame (zeroes would overwrite a receiver's real
numbers). `request_messaging_diagnostics` (client → server)
asks for a fresh frame, answered with the frame itself.
`set_diagnostics_reset_day` (`reset_day` 1–31; counts are not
zeroed) and `reset_messaging_diagnostics` (zero the counts,
re-anchor the cycle to today) write to the hub counter and are
answered with `action_result` (`action` echoes the frame type)
plus a fresh `messaging_diagnostics` frame on success.

`display_settings` (display-settings sync) is the
Display-settings snapshot, hub → client only — the mirror of
`encryption_settings`: the phone's conversation-list
display choices after every `sync_request` (right after
`encryption_settings`, before `custom_categories`) and whenever
any of them changes on the phone. The phone is the source
of truth: the receiver replaces its copy wholesale. Fields, all
required: `show_avatars` (the list-row avatar, default `true`),
`show_categories` (the category tab row, default `true`),
`preview_lines` (the list-row preview line count, `1` or `2`,
default `2` — the conversation-list preview, NOT the
notification preview and NOT the link preview), and
`use_address_book_photos` (address-book contact photo/name
override the Relay profile, default `true`; optional on the
wire so older hubs still parse — absent means `true`), and
`link_previews_enabled` (whether link preview cards may fetch
page metadata/images, default `true`; optional on the wire —
absent means `true`), `show_vault_tab` and `show_scheduled_tab`
(the opt-in Vault / Scheduled bottom tabs, default `false`
each; optional on the wire — absent means hidden). A linked device
writes one value back with `set_display_setting` (below); the
re-send of this frame is the confirmation the other linked
devices apply. A null read on the phone skips the frame (the
defaults would wrongly overwrite a linked device's newer state).

`set_display_setting` (display-settings sync) is the
Display-settings write-back, client → server only — the mirror
of `set_encryption_setting`: `setting` is one of the
snapshot field names (`show_avatars`, `show_categories`,
`preview_lines`, `use_address_book_photos`,
`link_previews_enabled`, `show_vault_tab`, `show_scheduled_tab`), `value` is the new
state — a boolean for the toggles, `1` or `2` for `preview_lines` (REQUIRED — a
missing flag is malformed, and a known key with a value of the
wrong shape is malformed too). The phone applies it to its own
settings (the same DataStore the mobile Appearance screen
writes) and answers `action_result`: `ok: true` when applied,
`ok: false` with code `unknown_setting` for a key it does not
know — the sender reverts its optimistic change on refusal. One
setting, one in-flight write at most.

`vault_pin` (vault-PIN sync) is the Vault PIN gate-state
snapshot, hub → client only, with NO write-back: whether the
phone's Vault PIN gate is on, after every `sync_request`
(right after `display_settings`) and whenever the PIN is set,
changed, or disabled on the phone. The phone is the source of
truth: the receiver replaces its verifier wholesale, so the
same PIN unlocks the Vault on every linked device. The raw PIN
never crosses the link. Fields, both required:
`vault_pin_enabled` (boolean) and `vault_pin_verifier` (object
or explicit `null`). When the gate is off the verifier is
`null` and the receiver clears any verifier it holds. When the
gate is on the verifier is the phone's existing salted verifier
material, exactly as stored: `algorithm` is always
`"PBKDF2-HMAC-SHA512"`, `salt_base64` is standard base64 (with
padding) of the 16-byte random salt, `hash_base64` is standard
base64 of the 32-byte derived hash, and `iterations` is the
phone's calibrated PBKDF2 iteration count (210000 floor,
4000000 cap). To check a typed PIN the receiver runs
PBKDF2-HMAC-SHA512 over the PIN's characters encoded as UTF-8
(PINs are digits, so the encoding is unambiguous) with that
salt and iteration count, derives 32 bytes, and compares
against the hash in constant time, under its own attempt
backoff. A frame whose verifier is present exactly when the
gate is off (or absent when on), whose algorithm differs, whose
salt/hash do not decode to 16/32 bytes, or whose iterations fall
outside 210000..4000000 is malformed and must not half-apply. A
null read on the phone skips the frame (sending "disabled"
would wrongly clear a linked device's gate). The frame only
ever rides the authenticated, encrypted device link.

`send_typing` (round 70) is the typing request frame, client →
server only: a linked device whose user is typing in a thread
asks the hub to forward that typing state to the peer — the
mirror of the round-66 `typing` forward, which only ever carried
the hub phone's own typing to linked devices. `conversation_id`
is the hub conversation id as a decimal string; `typing` `true`
is START, `false` is STOP. The phone gates it (its own
typing-indicators toggle, live E2E session — 1:1 peer ENCRYPTED,
group fully encrypted) and sends the 0x04 data SMS (1:1) or the
0x05 group frame through the same sender as its own typing; a
gated frame is dropped silently, and the phone answers NOTHING
either way — the linked device sends this fire-and-forget and never
waits for a reply. The client debounces (START once, 4 s heartbeat,
STOP on idle / stop / send / leave / clear) — the desktop since
round 70, the tablet since round 71; the phone forwards every frame
it receives and adds no debouncing of its own.

`send_presence` (round 72) is the presence request frame, client →
server only: a linked device (tablet) whose user is viewing a thread
asks the hub to forward that viewing state to the peer — the mirror
of `send_typing`, for presence. `conversation_id` is the hub
conversation id as a decimal string; `viewing` `true` is VIEWING,
`false` is STOP. Optional `state` / `read_up_to` /
`e2e_message_id` mirror the `presence` frame: the linked
device's bottom/scrolled/away state with its honest read claim,
forwarded as the v2 presence packet (the hub zeroes the claim
when its read-receipts toggle is off, and drops the frame when
its presence toggle is off — a linked device then falls back to
`send_read_receipt` on open/leave). `t` is the sender's time in epoch millis —
INFORMATIONAL ONLY: receivers expire on their OWN 45 s clock and
must never use `t` for expiry (clock skew); it defaults to 0 on
decode, so a sender that carries no clock still parses. The phone
gates it (conversation exists, peer ENCRYPTED for 1:1, group fully
encrypted for a group, phone's own presence toggle on) and sends
the 0x06 data SMS (1:1) or the 0x0C group frame (round 73 — groups
ride this frame too now); a gated frame is dropped silently, and
the phone answers NOTHING either way — the linked device sends this
fire-and-forget and never waits for a reply. Triggers mirror the
phone's own presence send (thread-visible, 20 s heartbeat, stop on
leave).

Group name sync (round 71) needs NO new server → client frame,
and ONE new phone-to-phone packet plus ONE new client → server
frame:

**The phone-to-phone packet — group name (`0x0B` data SMS).**
When a member renames a group, their phone sends one data SMS
on the handshake port (47832) to EVERY other member — the same
invisible transport as typing (`0x05`), presence (`0x06`), and
the group read receipt (`0x08`). The packet is variable-length
(31..140 bytes, one data-SMS segment):

`[RLYH:4][version:1=0x01][type:1=0x0B][group id:16][updated at:8, big-endian epoch ms][name len:1][name UTF-8, 0..109 bytes]`

- `group id` is the 16-byte group id — the first 16 bytes of
  SHA-256 over the sorted canonical member list (including
  ourselves), hex-encoded — the same id every group packet
  carries; do NOT invent a second group identity.
- `updated at` is the renamer's wall-clock time for this rename
  — the last-writer-wins ordering key (see below).
- `name` is the new name as UTF-8, at most 109 bytes (a 40-char
  name caps at 109 UTF-8 bytes on the phone before sending);
  length 0 means the group was UN-NAMED — clearing a name is a
  real update with its own timestamp, not the absence of one.
- The packet is data-SMS-only, never `RLYH:` text (a
  variable-length text would fall through an old build's
  handshake gate and surface as visible gibberish), and carries
  NO encryption, NO toggle, and NO group-encryption gate: it
  syncs for plain SMS/MMS groups too, and ANY member can rename.
  Trust is the carrier-verified data-SMS origin address (the
  same model as typing / presence / read receipts) plus the
  unguessable group id; a rename from a blocked sender is
  dropped. An old build drops the unknown `0x0B` type silently
  (its handshake decoder returns null — the error log records
  one `e2e-decode-failed` event per packet, the same as any
  unknown type) and keeps its local name until that member
  updates. A member without Relay never sees the packet (the OS
  drops the data SMS) and keeps seeing member numbers.

**Conflict rule — last-writer-wins.** Each phone keeps, per
group id, the winning rename: `(name, updated_at, sender)`.
An incoming rename wins when its `updated_at` is LATER than
the stored one; on an EQUAL timestamp the lexicographically
GREATER canonical sender address wins — so every member
converges on the same name whatever order the packets arrived
in. A delayed or re-delivered older packet never rewinds a
newer name. The record survives restarts (a small DataStore
file on the phone, capped at 200 groups); the conversation
row's `custom_name` stays the display source and is only
rewritten when a rename wins. Known limits: the rule trusts
the sender's wall clock (a member whose clock runs far ahead
wins until someone renames with a later timestamp — no
clock-skew correction, same as the read-receipt watermarks);
and a rename for a group the receiver has NO thread for yet
(a rename before any message in that group) is dropped — the
name is lost on that member until someone renames again.

**The hub → linked-device path — NO new frame.** The hub
applies a winning rename to the conversation row, and the
sync engine's conversation observer pushes the updated
conversation to every linked device as the usual
`conversation_updated` frame, with the new `custom_name` —
the desktop and the tablet display it like any other
conversation update. A linked device NEVER sends or receives
the `0x0B` packet (it has no data-SMS path to the members);
it only ever sees the name through `custom_name`.

**The client → server frame — `rename_conversation`.** A
linked device whose user renames a group sends
`{"type":"rename_conversation","conversation_id":"123","custom_name":"Family"}`
(`custom_name` null or absent clears the name). The hub
normalizes the name (40 chars, invisible characters
stripped — the phone is the normalizer, so a client may send
an unnormalized name), applies it through its own rename
path, and broadcasts the `0x0B` packet to the group's Relay
members. Group-only: a 1:1 conversation id is dropped
silently. Fire-and-forget — the hub answers NOTHING either
way (a gated frame is dropped silently); the renaming device
learns the normalized name back through the usual
`conversation_updated` push. Desktop implementation: display
`custom_name` from the conversation frames (nothing new to
parse there); to rename, send `rename_conversation` — do NOT
set the name locally first (the next sync would overwrite a
local rename, exactly as the tablet's hidden rename row
documents). The desktop never builds a `0x0B` packet.

CONVERSATION: `id`, `thread_id` (may be null), `addresses`,
`display_name`, `custom_name`, `title` (the phone's computed title —
authoritative for display), `last_message_at`,
`last_message_preview`, `unread`, `pinned`, `archived`, `muted`,
`blocked`, `message_count`, `pinned_message_id`,
`pinned_message_at`, and the optional `in_vault` (bool, omitted
while `false`). Not synced: `draft`, avatar. A Vault
conversation (`in_vault: true`) is sent only to a session that
declared `supports_vault_conversations` — see "Vault
conversation sync" below.

Round 62 adds the optional `chat_color` (CONVERSATION) — the
per-chat accent as `"#RRGGBB"`, or absent when the conversation
uses the default accent — see "Chat color sync" below. Like
`encrypted` it defaults away and is omitted on the wire while
absent, so a frame from an older hub still parses on a new client
and a new frame still parses on an older client (unknown keys are
ignored).

Round 71 item 14 adds the optional `chat_gradient`
(CONVERSATION) — the gradient preset id (`olive`, `blue`,
`violet`, `teal`), or absent when the conversation uses no
gradient — same defaults-away rule as `chat_color`. Colour and
gradient are mutually exclusive on a row: when one is set the
other is absent on the wire too.

Disappearing messages add the optional
`disappearing_timer_ms` (CONVERSATION) — the conversation's
timer in milliseconds, or `0` / absent when off — same
defaults-away rule; see "Disappearing messages sync" below.

Round 62 — the read/dismiss signal IS `conversation_updated`:
there is no separate read frame. When a conversation is marked
read on the phone — opening the thread, mark-all-read, archiving
(item 14), or a linked device's `mark_read` frame applied on the
hub — the hub's conversation feed re-emits the row with
`unread: 0`, and the engine pushes a `conversation_updated`
carrying it to every session. On receipt the desktop clears the
row's unread badge and its share of the app-icon badge, and
dismisses that conversation's OS notification popups (Tauri:
`close_notification`; the plugin path has no close API, so only
its click route is dropped). A linked Android client applies the
same row to its mirror, which clears its own badge the same way.

E2E adds the optional `encrypted` (CONVERSATION + MESSAGE) and
`decrypt_failed` (MESSAGE) — fields, not frame types, so no new
frame is needed and the channel allowlist is untouched. All three
default to `false` and are omitted on the wire while false (the
encoder drops defaults), so a frame from an older hub still parses
on a new client and a new frame still parses on an older client
(unknown keys are ignored). `encrypted` on a conversation is true
when the 1:1 peer's state is ENCRYPTED on the hub; **round 49 — a
group conversation's flag is true when the group's state is
Encrypted (every member ENCRYPTED + group-capable — the hub
computes it from the member peer rows, like the 1:1 flag from the
peer row; a blocked member keeps the flag false)**. When a peer's state flips to ENCRYPTED the hub
pushes a `conversation_updated` carrying the new flag, so the
desktop re-renders the row badge + composer placeholder without a
re-sync; a member's flip that changes a group's state pushes the
same update for the group conversation. `encrypted` on a message is true when it was encrypted on
the wire; `decrypt_failed` marks the placeholder row for a message
whose ciphertext arrived but could not be decrypted (the client
renders "This message couldn't be decrypted." instead of a bubble).
The raw ciphertext is NEVER synced — the `ciphertext` column stays
on the hub; linked devices get the flags, not the bytes.

Round 69 adds the optional `read_at` (MESSAGE + `message_updated`):
the peer's first-read time for an outgoing message, epoch millis —
the receipt's "read up to" timestamp from the round-68 1:1 read
receipts. Omitted while the message was never read (a frame from
an older hub has no `read_at` at all, and still parses). First-read
only: the hub stamps it once (`read_at IS NULL` in the stamp query)
and never rewrites it, so a later receipt for the same conversation
leaves it alone; the states watch pushes it on `message_updated`
the moment the receipt lands, so linked devices update without a
full re-sync. A client that stores it must never clear it on a
frame that omits it.

MESSAGE: `id`, `conversation_id`, `address` (the sender, not the
group), `body`, `type` (`sms` | `mms`), `direction` (`incoming` |
`outgoing`), `date`, `date_sent`, `read`, `starred`, `status`
(`pending` | `sent` | `delivered` | `failed` | `received` |
`scheduled`), `error_code`, `reply_to_message_id` (a phone Room id),
`reaction`, `read_at`, `attachments` (ATTACHMENT metadata: `id`,
`mime_type`, `file_name`, `size_bytes`, `width`, `height`,
`duration_ms`, optional `thumb_base64` — a ≤2 KB JPEG tiny preview
on HD chunk leaders and ordinary videos only, omitted otherwise;
older clients ignore it). Item 7 adds the optional reply snapshot
`reply_quote_sender` (the quoted sender's address, or null) and
`reply_quote_text` (the quoted excerpt, ≤140 chars) — the render
falls back to them when `reply_to_message_id` is absent or the
target row is gone; a frame from an older hub omits both and the
client renders from the id alone.
Slice 3 adds the optional `client_message_id` (see below) — present
only on messages the desktop itself sent, omitted otherwise.

Message deletions sync via `message_deleted` (see the E2E
edit/delete section below). Reactions on old messages (outside the
~200 most recent pushed ids) are not live-pushed either — the
repair path is wipe + re-walk via `messages_request`.

## Slice 3 — send from the desktop + write-back (protocol version 1)

Slice 3 makes the desktop a real messaging client: it sends text
messages through the phone and applies mark-read / pin / archive /
mute / reactions / pinned-message back onto the phone. All ids are
still decimal strings of the phone's Room ids. The one new id kind
is the **client message id**: a UUID v4 generated by the desktop per
send attempt, used for idempotency (below) and for matching the
optimistic row to the real message.

| Direction | Message | Shape |
|---|---|---|
| Client → server | `send_message` | `{"type":"send_message","client_message_id":"3f2a…c41d","conversation_id":"123","body":"See you at 6","reply_to_message_id":"555"}` |
| Client → server | `mark_read` | `{"type":"mark_read","conversation_id":"123"}` |
| Client → server | `mark_unread` | `{"type":"mark_unread","conversation_id":"123"}` |
| Client → server | `mark_all_read` | `{"type":"mark_all_read"}` |
| Client → server | `set_pin` / `set_archived` / `set_muted` / `set_blocked` | `{"type":"set_pin","conversation_id":"123","value":true}` |
| Client → server | `set_category_muted` | `{"type":"set_category_muted","category":"otp","muted":true}` |
| Client → server | `set_conversation_categories` | `{"type":"set_conversation_categories","conversation_id":"123","categories":["builtin:otp","custom:12"]}` |
| Client → server | `set_reaction` | `{"type":"set_reaction","conversation_id":"123","message_id":"789","emoji":"❤️"}` |
| Client → server | `set_pinned_message` | `{"type":"set_pinned_message","conversation_id":"123","message_id":"789"}` |
| Server → client | `message_sent` | `{"type":"message_sent","client_message_id":"3f2a…c41d","message_id":"789","conversation_id":"123","status":"pending"}` |
| Server → client | `message_failed` | `{"type":"message_failed","client_message_id":"3f2a…c41d","conversation_id":"123","code":"hub_not_default_sms","message":"…"}` |
| Server → client | `action_result` | `{"type":"action_result","action":"set_pin","conversation_id":"123","ok":true}` |

`send_message` sends a text message in an existing conversation —
the phone resolves the recipients from the conversation (the desktop
never sends addresses; a stale address list must not send to the
wrong people). The phone appends the user's signature, exactly as
its own composer does — the desktop sends the body as typed. Group
text works with no extra work: the phone's send router decides group
MMS vs individual SMS from its own setting. `reply_to_message_id`
is optional; a dangling id is tolerated, same as the phone's own
send path. `message_sent` is the ack, matched by
`client_message_id`: `message_id` is the phone's Room id of the row
the desktop shows (the sent row for a 1:1 send, the group-thread row
for a group send), and `status` is the phone-side status at ack time
— normally `"pending"`, never a delivery guarantee. The sent /
delivered receipts arrive later via `message_updated`, and the real
row arrives via `message_new` — whichever arrives first, the desktop
reconciles by `client_message_id`. A `message_sent` may also carry
`"blocked_count": 1` when some recipients were blocked but others
were sent (group broadcast only).

`message_failed` codes: `hub_not_default_sms` (the linked app
doesn't hold the default SMS role — sending is impossible until it
does; the same condition the default-app banner warns about),
`unknown_conversation` (the conversation is gone, or is a Vault
conversation this session did not declare support for),
`blocked_recipient` (every recipient is blocked),
`message_too_long` (body over the 64 KB wire cap), `send_failed`
(the radio refused synchronously), `internal` (anything else; the
message stays generic, never a stack trace). A refused send is never
a protocol violation — the socket stays up.

`action_result` is the one ack type for every action: `action`
echoes the request type, `message_id` is present for `set_reaction`
/ `set_pinned_message`, `category` is present for
`set_category_muted` (the reply echoes the category it changed),
and `conversation_id` is absent for
`mark_all_read`. `ok: false` means the phone did not apply it — the
desktop reverts its optimistic change (the live
`conversation_updated` corrects it either way). Codes reuse the
`message_failed` set where they apply (`unknown_conversation`,
`internal`) plus `send_failed` for a reaction whose SMS didn't go
out — the local reaction state stays set on the phone in that case,
matching the phone's own behavior. `set_reaction` with `emoji: null`
(or absent) removes the reaction; `set_pinned_message` with
`message_id: null` (or absent) unpins. A reaction from the desktop
sends a real SMS from the phone, exactly as reacting on the phone
does — it is not free.

**Idempotency.** A send is a charged, real-world action: if the
desktop sends, the phone dispatches, and the ack is lost (socket
drop, phone restart), the desktop's retry — which REUSES the same
`client_message_id` — must NOT send the text a second time. The key
lives on the message row (`messages.client_message_id`, unique
index, schema v16), stamped at insert time, before the radio
dispatch, so the dedup survives a phone restart; one mutex in the
glue serializes all send handling, and the dispatch runs
non-cancellable so a dropped session mid-send cannot strand the
message. A retry that finds its key returns the stored result
(pending / sent / delivered) or re-dispatches the existing row
(failed) — never a new send. The MESSAGE shape gains the optional
`client_message_id` field (present only on messages the desktop
itself sent) so the desktop can match a live `message_new` to its
optimistic row when the push arrives before the ack.

**Validation (server-side, all cheap).** A `send_message` with a
missing/blank body, a body over 64 KB, an unknown conversation
id (a Vault conversation counts as unknown to a session that did
not declare Vault support), or a missing `client_message_id` is
refused with `message_failed`. Action frames for such a conversation
get `action_result` with `ok: false`, code `unknown_conversation`.
An unauthenticated send or action frame is a protocol violation
(the socket closes), like an unauthenticated sync frame.

**Out of Slice 3:** MMS / media sending from the desktop (needs the
attachment-upload path — done in Slice 4, below), deleting
conversations or messages, block / unblock, mark-unread, starred
messages, scheduling (done in Phase 2, below), and sending to a new
conversation (no thread yet). Offline sends are refused, not queued — while disconnected the
desktop composer is disabled.

## E2E message edit/delete (protocol version 1)

Edit for the user's own sent/delivered encrypted text, and
delete-for-everyone for own identified encrypted text or media,
plus delete-for-me syncing to the user's linked devices. MESSAGE
gains three optional fields: `e2e_message_id` (the stable E2E
identity of an encrypted message, absent for plain/legacy rows),
`edited_at` (epoch millis of the latest edit, absent while never
edited) and `edit_revision` (0 = never edited, +1 per edit). A
frame from an older hub omits all three and still parses; a client
offers Edit only for identified text, and Delete for everyone for
identified text or media, on an outgoing, encrypted,
sent/delivered/read message. Media carries an id only when it was
sent after sender and receiver (every group member) declared the
media-delete capability, so legacy media is delete-for-me only.
The hub re-validates eligibility on every mutation — the client's
offer is never trusted.

| Direction | Message | Shape |
|---|---|---|
| Client → server | `edit_message` | `{"type":"edit_message","message_id":"789","body":"See you at 7"}` |
| Client → server | `delete_message` | `{"type":"delete_message","message_id":"789","scope":"me"\|"everyone"}` |
| Client → server | `chunk_recovery_request` | `{"type":"chunk_recovery_request","conversation_id":"123","transfer_id":"0123456789abcdef"}` |
| Server → client | `message_deleted` | `{"type":"message_deleted","message_id":"789","conversation_id":"123"}` |

`edit_message` / `delete_message` carry only the hub message id;
the hub resolves the conversation itself. Both are answered with
`action_result` (`action` echoes the frame type, `message_id`
echoes the id, `conversation_id` is present when the hub resolved
it). `scope: "me"` deletes the hub copy; `scope: "everyone"` is
the E2E delete-for-everyone, refused (`ok: false`,
`invalid_request`) when the message is not eligible. An unknown
or vault message id answers `unknown_conversation`; a blank edit
body answers `invalid_request`, an over-cap body
`message_too_long`. A refusal is never a protocol violation.

On success the hub broadcasts to **every** session, the
originator included: an edit as `message_updated` carrying
`body`, `edited_at`, `edit_revision` and `e2e_message_id` (the
partial-update shape gains those four optional fields; receivers
ignore a revision older than the one they hold), a deletion as
`message_deleted`. The same broadcasts carry a mutation applied
on the phone itself or arriving from a peer. Receivers drop the
deleted row and remember a tombstone so a stale batch cannot
resurrect it.

Offline reconciliation: the hub records a tombstone for every
deletion applied through the sync surface or the phone UI and
replays them as `message_deleted` frames after a FULL-mode sync
stream; after a reconnect delta it also pushes the edited state
of recent messages at or below the client's cursor as
`message_updated` frames. A fresh sync needs no edit backfill —
every message streams with its current body and edited markers,
and deleted messages are simply absent. Receivers also drop any
Relay-owned cached/reassembled copy of deleted media.

**Chunk recovery write-back.** A linked receiver that sees an
incoming chunked transfer (HD media, oversize sticker, sticker
pack) stalled incomplete sends `chunk_recovery_request` with only
the conversation and transfer id. The hub recomputes the sender,
present indices, total and last-arrival from its own rows, then
applies the usual stall/backoff/capability gates before asking
the sender for the missing pieces; it answers `action_result`.
Chunk parts sent from a linked device are retained on the hub as
they pass through (assembled once complete), so the hub can also
answer a peer's missing-piece request for a tablet/desktop-
initiated send. Chunk-named sends are refused unless the
conversation is encrypted; HD media/sticker chunks also obey the
phone's HD-sending setting.

## Slice 4 — attachment bytes (protocol version 1)

Slice 4 moves the bytes behind the metadata Slice 2 synced: the
desktop downloads photos, videos, voice clips, and files on demand
(lazy only — opening a thread fetches its attachments, nothing is
prefetched), and sends photos, GIFs, stickers, and files through the
phone's MMS sender. Same JSON envelope, same `type` field, same
rules: the server parses with `ignoreUnknownKeys`, unknown types are
answered with `error` by the server (after auth) and ignored by the
client. All ids are decimal strings of the phone's Room ids, except
`client_message_id` (UUID v4) and upload indices (small integers).
No protocol bump: every addition is additive, and a Slice 3 desktop
talking to a Slice 4 phone simply never sends the new types. A
Slice 4 desktop talking to a Slice 3 phone gets `error` for
`attachment_request` — the engine treats that as "attachments
unavailable" and keeps the placeholders.

| Direction | Message | Shape |
|---|---|---|
| Client → server | `attachment_request` | `{"type":"attachment_request","attachment_id":"12","message_id":"789"}` |
| Server → client | `attachment_chunk` | `{"type":"attachment_chunk","attachment_id":"12","offset":0,"data_base64url":"…","final":false}` |
| Server → client | `attachment_error` | `{"type":"attachment_error","attachment_id":"12","code":"attachment_unreadable","message":"…"}` |
| Client → server | `attachment_upload_start` | `{"type":"attachment_upload_start","client_message_id":"3f2a…c41d","index":0,"mime_type":"image/jpeg","file_name":"photo.jpg","size_bytes":198402,"sha256":"ab12…"}` |
| Client → server | `attachment_upload_chunk` | `{"type":"attachment_upload_chunk","client_message_id":"3f2a…c41d","index":0,"offset":0,"data_base64url":"…","final":false}` |
| Server → client | `attachment_upload_ready` | `{"type":"attachment_upload_ready","client_message_id":"3f2a…c41d","index":0}` |
| Server → client | `attachment_upload_done` | `{"type":"attachment_upload_done","client_message_id":"3f2a…c41d","index":0}` |
| Server → client | `attachment_upload_error` | `{"type":"attachment_upload_error","client_message_id":"3f2a…c41d","index":0,"code":"upload_too_large","message":"…"}` |
| Client → server | `send_message` (extended) | `{"type":"send_message","client_message_id":"3f2a…c41d","conversation_id":"123","body":"Look at this","attachments":[{"upload_index":0,"mime_type":"image/jpeg","file_name":"photo.jpg","width":1600,"height":1200},{"sticker_emoji":"😂"}]}` |

**Download.** `attachment_request` names the attachment and its
message: `message_id` is the membership guard — the phone verifies
the attachment belongs to that message and the message to an
existing conversation; a Vault message's bytes cross only to a
session that declared Vault support, so a stale or malicious
client cannot pull Vault bytes by id. The phone answers with `attachment_chunk` frames
(one per 64 KiB of raw bytes, base64url in JSON — no binary frames,
no new transport) or one `attachment_error`. `offset` is the raw
byte offset; chunks are sequential per attachment, so the desktop
appends in arrival order and checks `offset` against the bytes
accumulated so far (a gap is a protocol error — fail the download).
The final chunk carries `sha256` (hex) and `size_bytes` (actual
bytes read) — the phone hashes while streaming, one read pass — and
the desktop verifies both before the file enters its cache; a
mismatch discards the bytes. There is no separate "start" frame:
the first chunk is the start signal (a stalled download is caught
by the desktop's 30 s timeout). A file whose size is an exact
multiple of 64 KiB ends with one empty final chunk. The phone
refuses a download over 25 MB — a guard against a corrupt row
claiming gigabytes, not a limit anyone should hit. The desktop runs
at most 3 downloads at once and queues the rest FIFO; the phone
serves requests concurrently (one job each), chunks interleaving on
the wire, each tagged with its `attachment_id`. If the socket drops
mid-download, the desktop restarts from scratch on reconnect — no
resume in Slice 4.

`attachment_error` codes: `unknown_attachment` (no such row, it
belongs to a different message, or it belongs to a Vault
conversation this session did not declare support for — same
answer for all three, so ids can't be probed), `attachment_unreadable`
(the row exists, but the bytes don't — file gone, part URI won't
open), `attachment_too_large` (over the 25 MB cap), `internal`
(anything else; the message stays generic, never a stack trace).

**Upload + media send.** One upload per attachment, sequential:
`attachment_upload_start` (validated by the phone — a single file
over 280 KB is refused, since it could never be sent — then
`attachment_upload_ready`), `attachment_upload_chunk` ×N (streamed,
same 64 KiB chunking and `offset` rule, no per-chunk ack — TCP is
the flow control), then `attachment_upload_done` once all chunks
arrived and size + SHA-256 verified. The phone stages uploads at
`cacheDir/sync_uploads/<client_message_id>/` and sweeps staging
dirs older than 24 h on each new upload; staged file names are
sanitized (basename only, path separators stripped — a malicious
client must never pick the path), falling back to
`attachment-<index>` plus the MIME extension.

`attachment_upload_error` codes: `upload_too_large` (single file
over 280 KB), `upload_bad_checksum` (SHA-256 mismatch at `final` —
the partial is deleted), `internal` (anything else; the message
stays generic, never a stack trace).

`send_message` gains one optional field; a text send is
byte-identical to Slice 3. Each entry of `attachments` is exactly
one of an upload reference (`upload_index` + `mime_type` + optional
`file_name`, `width`, `height`, `duration_ms`), a built-in sticker
(`sticker_emoji` alone — the phone renders it from the emoji, no
bytes cross at all), or — Sticker Round B — a custom pack sticker:
an upload reference that also carries `sticker_emoji` (the
sticker's mapped emoji) plus `sticker_pack_id` / `sticker_file`
naming the pack file the uploaded bytes came from, so the phone
applies its sticker send plan instead of treating the upload as a
generic file (see "Sticker pack sync" below). An entry matching
none of the three shapes is a client bug and the send fails with
`message_failed` `internal`. The phone maps
the entries to MMS payloads and calls the same send router as a
text send, with the same `client_message_id` — the router decides
group MMS vs per-recipient MMS, and the 300 KB payload cap, the
group paths, and the key-on-one-row rule are all inherited,
unchanged. `message_failed` gains one code: `upload_expired` (the
staged upload is gone — the desktop re-uploads, then re-sends with
the same key). Photos are recompressed to fit the phone's budget
and GIFs walk their renditions on the desktop before upload; video
is never transcoded — a video that doesn't fit the remaining budget
is refused with the phone's own "MMS limit reached" words. The
desktop mirrors the phone's behavior and limits exactly; there are
no desktop-only send policies.

**Reply + media.** The router carries `reply_to_message_id` for SMS
only — the phone's own media sends drop the quote too. The desktop
sends the reply id if one is staged (harmless — the router ignores
it for MMS), shows the quote on the optimistic row, and accepts
that it drops on reconcile. A documented quirk that matches the
phone's data model, not a bug to fix.

**Idempotency for media sends.** The key is still the whole dedup:
`client_message_id` is stamped on the message row at insert, before
the radio dispatch — unchanged — and the upload is keyed by the
same id, so a retry finds its own bytes. The dedup check runs
BEFORE any upload validation: row exists → stored result (no
upload needed, no upload consulted); row missing → the staged
files are consulted (present → the send proceeds; absent →
`upload_expired` and the desktop re-uploads, then re-sends, same
key). The send consumes its staging (the use case *moves* the
staged files into durable storage during the send), so a completed
send leaves no staging behind to confuse a later retry — and a
retry after a completed send hits the row dedup first anyway.
Crash windows: mid-upload → partial `.part` files, nothing sent,
the retry re-uploads from scratch; after upload, before
`send_message` → staged files intact, the retry sends; after the
row insert, before dispatch → the PENDING row carries the key, the
retry returns it as `message_sent` (pending); after dispatch,
before the ack → the retry returns the stored result. Uploads are
not shared between sends — each send uploads its own bytes, even
for the same photo twice.

**Out of Slice 4:** prefetch / background attachment sync (lazy
only), server-side thumbnails, an in-app lightbox (click opens the
system viewer), in-app voice playback for AMR clips (download +
system player), video transcoding on either side, voice recording
from the desktop, cache eviction / storage management UI (wipe
paths only), upload/download resume, and sending to a new
conversation / deleting / blocking from the desktop
(scheduling from the desktop is Phase 2, below; the rest is
unchanged from Slice 3's out-list). Offline media sends follow
the Slice 3 rule: refused, not queued.

## Phase 2 — scheduled messages from the desktop (protocol version 1)

Phase 2 lets the desktop schedule a text message through the phone:
the phone stores it in its own scheduled-message store and sends it
at the requested time through its own scheduler — the desktop asks
the phone to schedule, it does not run a second scheduler. Same JSON
envelope, same `type` field, same rules. No protocol bump: the
additions are additive, and a Phase 2 desktop talking to a Slice 4
phone gets `error` for `schedule_message` — the desktop treats that
as "scheduling unavailable".

| Direction | Message | Shape |
|---|---|---|
| Client → server | `schedule_message` | `{"type":"schedule_message","client_message_id":"3f2a…c41d","conversation_id":"123","body":"Happy birthday!","send_at":1800000000000}` |
| Server → client | `message_scheduled` | `{"type":"message_scheduled","client_message_id":"3f2a…c41d","message_id":"4242","conversation_id":"123","send_at":1800000000000}` |
| Client → server | `cancel_scheduled` | `{"type":"cancel_scheduled","client_message_id":"3f2a…c41d"}` |
| Server → client | `schedule_cancelled` | `{"type":"schedule_cancelled","client_message_id":"3f2a…c41d"}` |
| Server → client | `message_failed` | `{"type":"message_failed","client_message_id":"3f2a…c41d","conversation_id":"123","code":"internal","message":"…"}` |
| Server → client | `scheduled_messages` | `{"type":"scheduled_messages","entries":[{"message_id":"4242","conversation_id":"123","body":"Happy birthday!","send_at":1800000000000,"state":"pending"}]}` |
| Client → server | `cancel_scheduled_by_id` | `{"type":"cancel_scheduled_by_id","message_id":"4242"}` |
| Server → client | `schedule_cancelled` (by-id ack) | `{"type":"schedule_cancelled","message_id":"4242"}` |
| Server → client | `scheduled_message_new` | `{"type":"scheduled_message_new","message_id":"4242","conversation_id":"123","body":"Happy birthday!","send_at":1800000000000,"state":"pending"}` |
| Server → client | `scheduled_message_cancelled` | `{"type":"scheduled_message_cancelled","message_id":"4242"}` |

`schedule_message` schedules a text message in an existing
conversation for `send_at` (epoch millis) — the phone resolves the
recipients from the conversation (the desktop never sends
addresses), and the phone's own scheduler fires it: same store,
same WorkManager job, same send router as a schedule made on the
phone, including the retry/backoff cycle on a transient failure.
`message_scheduled` is the ack, matched by `client_message_id`:
`message_id` is the phone's scheduled-row id for a fresh or pending
schedule, or the sent message row's id when the key already fired
(see Idempotency), and `send_at` echoes the scheduled time. The
message itself arrives later via `message_new`, carrying
`client_message_id` so the desktop reconciles it with the scheduled
row — the key is stored on the scheduled row
(`scheduled_messages.client_message_id`, unique index, schema v17)
and stamped on the message row at fire time, exactly as for an
immediate send from the desktop. A scheduled message also appears
in the phone's own Scheduled Messages screen, like any schedule
made on the phone.

Failures reuse `message_failed` with the Slice 3 codes:
`unknown_conversation` (the conversation is gone, or is a Vault
conversation this session did not declare support for), `message_too_long`
(body over the 64 KB wire cap), `internal` (anything else —
including a past `send_at` or a blank body; the message stays
generic, never a stack trace). There is deliberately no
`hub_not_default_sms` refusal at schedule time: the phone's own
scheduler accepts a schedule while another app holds the default
role and only fails at fire time, so the desktop schedule mirrors
it — the failure surfaces later, on the phone, in its Scheduled
Messages screen. A refused schedule is never a protocol violation
— the socket stays up.

**Validation (server-side, all cheap).** A `schedule_message` with
a missing/blank body, a body over 64 KB, a `send_at` in the past,
an unknown conversation id (Vault counts as unknown without the
declaration), or a missing `client_message_id` is refused with
`message_failed`. An
unauthenticated schedule frame is a protocol violation (the socket
closes), like an unauthenticated send.

**Idempotency.** Scheduling is a charged, real-world action in
waiting: if the desktop schedules, the phone stores it, and the ack
is lost (socket drop, phone restart), the desktop's retry — which
REUSES the same `client_message_id` — must NOT schedule the text a
second time. The dedup check runs BEFORE anything is created, under
the same mutex that serializes sends: a scheduled row already
carrying the key answers with its id (and its stored time — a retry
asking a different time does not move the schedule), and a key
whose message already fired is covered by the Slice 3 row dedup
(same key on the sent row), answering with the sent row's id. The
key lives on the scheduled row, so the dedup survives a phone
restart; the phone's own scheduler is what fires it, so a restart
between scheduling and fire changes nothing.

**Cancel.** `cancel_scheduled` cancels the scheduled message keyed
by `client_message_id` — without it, cancelling on the desktop
would only delete the local record while the phone still sent at
the chosen time. The phone cancels through its own delete path
(cancel the scheduled work + delete the row, the same path its own
Scheduled Messages screen deletes with) and answers
`schedule_cancelled`. The cancel is IDEMPOTENT: an unknown key
(already cancelled, deleted, or never scheduled) and a key whose
message already fired both ack as cancelled — the schedule is gone
either way, and a fired message is already reconciled on the
desktop via `message_new`. Only a genuine internal failure answers
`message_failed`, with an empty `conversation_id` (a cancel carries
no conversation — the desktop matches a cancel failure by
`client_message_id`). After a cancel the key is free: the row is
gone, so a later `schedule_message` with the same key creates a
fresh schedule — no tombstone blocks it. (The desktop generates a
fresh UUID per new schedule anyway, so reusing a cancelled key is
an edge case, but the phone does not forbid it.) An unauthenticated
cancel frame is a protocol violation (the socket closes), like an
unauthenticated schedule.

**Listing (round 71).** After every snapshot — right after the
presence snapshot, before `custom_categories` — the phone sends
`scheduled_messages`: its pending schedules, earliest-send first,
so a linked device learns them without waiting for a change. The
phone is the source of truth: the desktop replaces its view of
phone-originated schedules with the snapshot wholesale — an empty
`entries` list means nothing is pending, and clears the desktop's
phone-originated entries. Only phone-created rows are listed: a
row carrying a `client_message_id` is a schedule the desktop itself
created, which it already tracks by that key (reconciled via
`message_scheduled` / `message_new`), so it is excluded — the
snapshot is exactly the set the desktop cannot otherwise learn.
Sent, failed, cancelled and interrupted rows never appear, and
neither do rows with no conversation (nothing to display them
under). Each entry carries `message_id` (the phone's scheduled-row
id, the key the desktop cancels by and tracks the entry under),
`conversation_id`, `body`, `send_at` (epoch millis) and `state`
(always `"pending"`). A schedule with attachments (an MMS) IS
listed, with `"has_attachments": true` — the desktop shows it as an
MMS schedule, never as a text-only one; its `body` is the caption
and may be empty for an image-only MMS. A Vault conversation's
schedule is listed only to a session that declared Vault
support, and the receiver masks it behind its own Vault gate
(the tablet's Scheduled screen keys the mask off the mirrored
row's `in_vault` flag); a non-declaring session gets the
snapshot masked exactly as before. No
conversation title crosses in the entry — the desktop resolves it
from its own synced conversations, falling back to the
conversation id. A failed read skips the frame (an empty snapshot
from a failed read would wrongly clear the desktop's list); the
next sync re-sends it.

**Live scheduled updates (round 72).** The phone broadcasts
`scheduled_message_new` to every authenticated session that may
see the conversation (a Vault schedule's body reaches declaring
sessions only) the moment
it creates a schedule, and `scheduled_message_cancelled` the
moment one is cancelled on the phone, deleted from its Scheduled
Messages screen, or cancelled by a linked device by row id — so a
linked device learns the change without waiting for the next
(re)connect. Both frames carry only phone-created schedules, the
same set the snapshot lists: a row carrying a `client_message_id`
is a linked device's own schedule, which it already tracks by that
key, so it never crosses live either. `scheduled_message_new` is
one snapshot entry on its own — `message_id` (the phone's
scheduled-row id, the key the receiver tracks the entry under),
`conversation_id`, `body`, `send_at` (epoch millis), `state`
(always `"pending"`) — minus `has_attachments`: the live frame
carries no attachment flag, so a linked device shows an MMS
schedule as a text row until the next snapshot corrects it (the
snapshot is the reconciler, and it re-sends the full state on
every (re)connect). `scheduled_message_cancelled` carries only
`message_id`. The receiver upserts the NEW entry by `message_id`
(a re-delivered frame refreshes the entry instead of duplicating
it) and removes the CANCELLED entry by `message_id`, ignoring an
unknown id. A session may receive both the `schedule_cancelled`
ack and the broadcast for its own cancel — the broadcast rides
alongside the ack — and both mean "gone": the receiver removes the
entry either way. A cancel by client key broadcasts too (the phone
deletes through its own delete path, which broadcasts): a receiver
that never tracked that row id ignores it. Neither frame is ever
acked; a missed frame is repaired by the next snapshot. No
protocol bump: the additions are additive, and a client that does
not know the types ignores them.

**Tablet mirroring (round 72).** The tablet mirrors the phone's
schedules into its own scheduled table, so its Scheduled Messages
screen shows them through the flow it already reads: each
mirrored row carries `client_message_id = "hub:<phone row id>"`
(the unique index dedups re-deliveries), its conversation is the
local row resolved by hub id, and its body + time come from the
frame. A mirrored row can never fire on the tablet — the send
attempt defers in client mode, and the hub phone owns the
scheduler. Cancelling a mirrored row from the tablet sends
`cancel_scheduled_by_id` (it has no client key to cancel by); a
failed cancel restores the local row, like a failed cancel by key.
Retrying a mirrored row is refused: the schedule lives on the hub,
and re-scheduling it would create a second, client-owned schedule
for the same text.

**Cancel by row id (round 71).** `cancel_scheduled_by_id` cancels
a phone-created schedule by its `message_id` — the phone-created
schedule has no client key to cancel by. The phone cancels through
the same delete path as `cancel_scheduled` and answers
`schedule_cancelled` carrying `message_id` and NO
`client_message_id` (the desktop matches by `message_id` when the
field is present, else by `client_message_id`, as before). The
cancel is IDEMPOTENT, like the key cancel: an unknown id (already
cancelled, deleted, or never scheduled), an id whose message already
fired, and — for a session that did not declare Vault support —
an id in a Vault conversation (ignored, like an unknown id, so
the ack reveals nothing about the row) all ack as cancelled. A
declaring session cancels a Vault schedule for real. An id that is
not a number names no row and acks as cancelled too — the frame
itself is well-formed, so this is not a protocol violation. Only a
genuine internal failure answers `message_failed`, with an empty
`client_message_id` (a cancel by row id carries no client key — the
desktop matches the failure by its outstanding request, via the
`message_id` the failure carries) and an empty `conversation_id`.
An unauthenticated cancel frame is a protocol violation (the socket
closes), like an unauthenticated schedule.

**Out of Phase 2:** scheduling a message with attachments (text
only — the phone's own scheduler supports MMS, but the desktop
schedule frame carries no attachments yet), editing a scheduled
message from the desktop, and sending to a new conversation.
Offline schedules follow the Slice 3 rule: refused, not queued.

## Slice 5 — contact sync (protocol version 1)

Slice 5 gives the desktop the phone's contacts — display names +
phone numbers, synced over the existing encrypted LAN channel —
so group sender names, the detail pane's member list, and the
thread header's group subtitle show names instead of raw numbers,
and contact photos (avatars) show in the conversation list (1:1
rows), the thread header, and the detail pane. It also makes
`isContact` real: the desktop derives it from the synced
directory, so the stranger-only classification rules finally work
(the Slice 3 cold-pitch fix had to assume every sender is a
stranger because the desktop never knew contact state). Same JSON
envelope, same `type` field, same rules. No protocol bump: every
addition is additive. A Slice 4 desktop talking to a Slice 5
phone receives `contacts` frames it does not know and ignores
them; a Slice 5 desktop talking to a Slice 4 phone sends
`contacts_request` and gets `error` — the engine treats that as
"contacts unavailable" and keeps raw addresses + placeholders
(mixed-version behavior, documented, not an error state).

| Direction | Message | Shape |
|---|---|---|
| Client → server | `contacts_request` | `{"type":"contacts_request"}` |
| Client → server | `avatar_request` | `{"type":"avatar_request","address":"+15551234567"}` |
| Server → client | `contacts` | `{"type":"contacts","contacts":[CONTACT, "…"],"has_more":false}` |
| Server → client | `contact_updated` | `{"type":"contact_updated","contact":CONTACT,"removed_phones":["+15550001111"]}` |
| Server → client | `contact_deleted` | `{"type":"contact_deleted","phones":["+15551234567"]}` |
| Server → client | `contacts_error` | `{"type":"contacts_error","code":"hub_no_contacts_access","message":"…"}` |
| Server → client | `sync_started` (extended) | `{"type":"sync_started","mode":"full","total_conversations":12,"total_messages":3401,"cursor_message_id":"9876","hub_is_default_sms":true,"total_contacts":214}` |

**CONTACT.** `{"display_name":"Marie","phones":["+15551234567"],
"emails":["marie@example.com"],"has_photo":true,
"photo_updated_at":1794670000000}` — the name as
the phone shows it; the numbers, normalized with the phone's own
`normalizePhone` (the normalized form is the join key on both
sides — raw forms never cross); the contact's email addresses,
primary first (Details Email/Share on linked devices; absent
from older hubs, which read as none); whether a photo exists; and the
photo-staleness version (`CONTACT_LAST_UPDATED_TIMESTAMP`),
present only when `has_photo` is true, else null. What does NOT
sync: notes, groups/labels, birthdays, postal addresses,
custom ringtones, websites — and raw contact ids (they are
reassigned when contacts merge, split, or are restored from a
backup, so they are not stable identity; the phone uses them
internally only, to diff its own snapshots). The wire identity of
a contact is its set of normalized phone numbers. Contacts with
no phone number are excluded (they cannot send or receive texts),
as is the phone's own profile. A multi-number contact is one
CONTACT frame carrying all its numbers; the desktop stores one
row per number. Two contacts sharing one number resolve
last-write-wins in snapshot order (display-name order, the order
the phone's provider returns).

**Snapshot.** The phone streams the full contact list in batches
of 100, right after `sync_started` and before the conversation
snapshot — in BOTH sync modes (the mode choice is about message
history; a few hundred contacts cost nothing either way). The
desktop upserts each batch and, on `has_more: false`, prunes
local numbers absent from the snapshot — deletions included, no
tombstone feed needed. `sync_started` gains one optional field,
`total_contacts` (the snapshot size, for progress honesty); the
phone reads the snapshot once, before `sync_started`, so the
count and the stream never disagree. The snapshot is also the
safety net for the delta path: any missed change self-heals at
the next connect, the same way the message gap-fill heals a
missed `message_new`.

**Live delta.** The phone watches the contacts provider (a
ContentObserver, registered at startup) and pushes
`contact_updated` / `contact_deleted` to every authenticated
session the moment a contact changes — a rename on the phone
shows on the desktop within seconds, without reconnecting.
Provider changes fire in bursts during an account sync/import, so
the phone debounces 2 s before re-reading and diffing (by
CONTACT_ID, internal only). A `contact_updated` carries
`removed_phones` only when the contact lost numbers, so the
desktop deletes those rows instead of letting them linger until
the next full snapshot; a `contact_deleted` carries the contact's
last-known numbers. The server's 30 s watchdog tick also
re-checks contacts — a missed observer notification converges
within 30 s. A session that has not synced contacts yet harmlessly
upserts the delta rows; its `sync_request` snapshot + prune
reconciles everything anyway, so no per-session tracking is
needed.

**Avatars.** A separate `avatar_request` type (not
`attachment_request` with a namespaced id — avatars have no
message, so there is no `message_id` for the membership guard,
and sending a fake one would be a lie). The response reuses the
Slice 4 frames: `attachment_chunk` ×N under the
`avatar:<normalized-number>` id, or `attachment_error`. The phone
serves the THUMBNAIL (what it displays itself — plenty sharp at
48–80 px, one 64 KiB chunk in the common case), resolved with the
same `PhoneLookup` the UI uses, so the desktop's avatar for a
number is the contact the phone would show for it. No contact, no
photo, or an unreadable stream all answer `unknown_attachment` —
one code for all three, and the paired desktop already knows
`has_photo` from the CONTACT payload, so the error reveals
nothing new. The Slice 4 25 MB download cap applies to the shared
chunk sender — an over-cap avatar fails with
`attachment_too_large` and degrades to initials. Avatars download
lazily, on render — the same rule as attachments: a 500-contact
address book never prefetches 500 photos. A `contact_updated`
with a newer `photo_updated_at` (any contact edit bumps the
timestamp, so this is coarse — a name edit also re-downloads the
photo) deletes the cached file and the next render re-requests;
a `contact_updated` with `has_photo` flipped false, a
`contact_deleted`, or a snapshot prune deletes the cached file.
No orphaned photos for deleted contacts.

**Failure isolation.** Contacts failing must NEVER fail message
sync. The contact readiness check is separate from the SMS one
(which stays SMS-only), and a contacts failure surfaces as
`contacts_error`, not `sync_error`: message sync proceeds
regardless, and the desktop shows the reason in Settings →
Linked devices with a Retry (which sends `contacts_request`) —
it does not touch the SyncDialog state. `contacts_error` codes:
`hub_no_contacts_access` (READ_CONTACTS missing on the phone),
`internal` (anything else; the message stays generic, never a
stack trace). Without the permission, the desktop keeps raw
addresses and placeholder avatars — which looks like a sync bug
if you do not know, so the manual grant (Settings → Apps → Relay
→ Permissions → Contacts → Allow) is called out wherever the
debug app is set up.

**Matching.** The desktop ports the phone's `normalizePhone`
exactly and uses it for every lookup. Same number, different
formats (`+15551234567` vs `5551234567`): after an exact
normalized match misses, the desktop retries with the 10-digit
suffix — but only for NANP-shaped numbers (exactly 10 digits, or
11 digits starting with `1`). Within NANP the 10 digits ARE the
whole number, so the fallback cannot confuse two different
people; international numbers never take this path (exact match
only). Short codes and alphanumeric senders never match a contact
row and show raw, as today. The phone's conversation title stays
authoritative for the list and the thread header — the desktop
does NOT recompute 1:1 titles from its contact list (the phone's
`PhoneLookup` matching is more lenient than the desktop's join,
so recomputing could show a raw number where the phone shows a
name). The desktop uses contact names exactly where the phone
sends only raw addresses: group sender names, the detail pane
members, the thread header group subtitle.

**Privacy.** Contacts cross only the existing encrypted LAN
channel (TLS 1.2+ with the TOFU-pinned certificate, plus the
Ed25519 device authentication) — the same channel as messages, no
new endpoint, no new network dependency, no cloud, no Google
service. A device that is not paired cannot ask; an unpaired
socket gets nothing (the `withEngine` auth gate applies to
`contacts_request` / `avatar_request` exactly as to
`sync_request`). At rest on the desktop, `relay.db` and the avatar
files are plain files — no encryption at rest, exactly like the
message cache Slice 2 already stores (the protection is the OS
user account, same as the messages). Revoking the desktop stops
all future sync immediately but does not wipe the desktop's cache
— same as messages. Debug logging must never print contact names
or numbers: the engine and the server log counts only. Nothing in
this slice phones home, logs contact data, or adds an analytics
dependency.

**Out of Slice 5:** editing or creating contacts from the
desktop; group creation; calling; contact groups/labels;
notes, birthdays, postal addresses; the phone's own profile;
per-conversation custom avatars (the phone's `avatarUri` stays
phone-only, like bubble color — appearance, not contact data); a
contacts-list UI (the directory exists to resolve names and
photos in the messaging UI, not as a destination of its own).

## Create conversation from the desktop (protocol version 1)

The desktop creates a conversation — 1:1 or group — through the
phone, the same way the phone's own composer does: the thread is
created immediately, with no message needed, and a group name
typed on the desktop is applied to it. Same JSON envelope, same
`type` field, same rules. No protocol bump: every addition is
additive.

| Direction | Message | Shape |
|---|---|---|
| Client → server | `create_conversation` | `{"type":"create_conversation","addresses":["+15551234567","+15550001111"],"custom_name":"Family"}` |
| Server → client | `conversation_created` | `{"type":"conversation_created","conversation":CONVERSATION}` |
| Server → client | `action_result` (failure) | `{"type":"action_result","action":"create_conversation","ok":false,"code":"invalid_request","message":"…"}` |

`create_conversation` carries `addresses` (a non-empty array of
normalized number strings — one number is a 1:1 conversation,
several is a group) and an optional `custom_name` (absent or
blank means an unnamed group, which shows member names, as on
the phone). There is NO `client_message_id`: the phone's
`findOrCreate` is idempotent for the same member set — sending
the same request twice returns the existing conversation, never
a duplicate thread — so a retry after a lost ack needs no dedup
key.

`conversation_created` is the ack: `conversation` is the full
CONVERSATION row, the exact same shape as one entry in the
`conversations` batches, with the real message count — so the
desktop opens an already-existing group with its history, not
an empty thread. If a conversation with the same members
already exists, it is returned in the same frame. The live
conversation push (`conversation_updated`) also fires for the
new row, as for any list change; the desktop upserts by id, so
the duplicate is harmless.

A failure answers `action_result` with `action:
"create_conversation"` and `ok: false` — with NO
`conversation_id` (none exists yet). Codes reuse the
`message_failed` set: `invalid_request` (the address list was
empty, or every entry blank — the desktop shows the message and
lets the user pick again) and `internal` (anything else; the
message stays generic, never a stack trace). A refused create
is never a protocol violation — the socket stays up.

## Contact photo from the desktop (round 3, protocol version 1)

The desktop sets a contact's photo — the camera badge on the
detail pane's avatar — through the phone: the user picks an
image, the desktop auto-crops it to a centered 512 px square
JPEG, applies it locally at once, and sends it to the phone,
which writes it to the contact's PHOTO row. Same JSON envelope,
same `type` field, same rules. No protocol bump: every addition
is additive.

| Direction | Message | Shape |
|---|---|---|
| Client → server | `set_contact_photo` | `{"type":"set_contact_photo","address":"+15551234567","photo_base64url":"/9j/4AAQ…"}` |
| Server → client | `action_result` | `{"type":"action_result","action":"set_contact_photo","address":"+15551234567","ok":true}` |

`set_contact_photo` carries `address` (the normalized number,
exactly as it appears in the CONTACT payload — the phone resolves
it with the same `PhoneLookup` the UI uses) and
`photo_base64url` (the prepared 512 px JPEG as base64url, the
protocol's byte alphabet, like the chunk frames), in ONE frame —
a 512 px JPEG is small (tens of KB), so the Slice 4 chunking is
not needed. The phone caps the decoded photo at 512 KB
(`MAX_CONTACT_PHOTO_BYTES`).

The answer reuses `action_result`, with `action:
"set_contact_photo"` and the `address` echoed, so the desktop
attributes the reply to exactly one in-flight pick — and unlike
a write-back, a refusal does NOT revert the desktop's local
choice: the picked photo stays applied and the detail pane only
shows the reason. Codes reuse the `message_failed` set:
`unknown_contact` (no contact exists for the number — the phone
never creates a contact for a photo set),
`hub_no_contacts_write` (the phone lacks WRITE_CONTACTS — the
user grants it from the Linked devices screen, or the phone's
app settings, and picks again), `photo_too_large` (over the cap),
`invalid_request` (undecodable or empty bytes), and `internal`
(anything else; the message stays generic, never a stack trace).
A refused photo set is never a protocol violation — the socket
stays up.

The write bumps the contact's `CONTACT_LAST_UPDATED_TIMESTAMP`,
so the next contact snapshot carries the new photo version and
the desktop's local choice converges to the synced photo (the
same image, no visible change). Until then the desktop keeps its
local photo across re-syncs: the directory only replaces it when
the phone's version moves. There is no remove/reset option in
this round, and no other contact editing from the desktop — the
Slice 5 scope note still stands.

## Live calls (protocol version 1)

The phone forwards its cellular call state to every linked
device, and a linked device can place a cellular call on the
phone and end the current call. Signaling + dial + hangup
only: the audio itself travels over Bluetooth HFP on the
desktop side, outside this protocol. Same JSON envelope, same
`type` field, same rules. No protocol bump: every addition is
additive.

| Direction | Message | Shape |
|---|---|---|
| Server → client | `incoming_call` | `{"type":"incoming_call","number":"+15551234567","timestamp":1794000000000}` |
| Server → client | `call_state` | `{"type":"call_state","state":"ringing","number":"+15551234567"}` |
| Client → server | `dial_request` | `{"type":"dial_request","number":"+15551234567"}` |
| Server → client | `dial_result` | `{"type":"dial_result","ok":true}` |
| Client → server | `end_call_request` | `{"type":"end_call_request"}` |
| Server → client | `end_call_result` | `{"type":"end_call_result","ok":true}` |

`incoming_call` is sent when the phone starts ringing, together
with a `call_state` `ringing` for the same transition — the
announcement carries the `timestamp` (epoch millis, when the
ring was observed), the state frame carries the state.
`call_state` is sent on EVERY transition (`ringing`, `dialing`,
`active`, `ended`), broadcast to every authenticated session.
`dialing` is an outgoing call going off-hook — the other person
has not answered yet, and Android reports no answer moment for a
dialed call (off-hook covers dialing and talking alike), so a
desktop with Bluetooth learns the answer from HFP, and one
without treats the dial as connected. `active` is an incoming
call answered. The number
is `""` when unknown: a withheld number, an outgoing call dialed
on the phone (the platform only reports a number while ringing),
or a phone without READ_CALL_LOG — since Android 9 the platform
passes an empty number to call-state listeners that lack it, so
a linked device still sees that the phone is ringing, just not
who is calling. The phone never reads the call log itself; the
permission only unlocks the number in the live call-state
callback.

`dial_request` places a cellular call on the phone (ACTION_CALL
+ CALL_PHONE) and is answered with `dial_result` — `ok: true`
when the call was placed, `ok: false` with a short snake_case
`error` otherwise: `permission_denied` (CALL_PHONE is not
granted on the phone — the user grants it from the Linked
devices screen), `no_number` (the request carried no usable
number), `failed` (anything else: no dialer installed, or the
OS refused). A refused dial is never a protocol violation — the
socket stays up. The resulting off-hook transition also arrives
as `call_state` `dialing`, so the desktop sees its own dial
land. A `dial_request` before auth is a protocol violation,
like any other post-auth frame.

`end_call_request` ends the current call on the phone (no
payload — the phone ends whatever call is in progress) and is
answered with `end_call_result` — `ok: true` when a call was
ended, `ok: false` with a short snake_case `error` otherwise:
`permission_denied` (ANSWER_PHONE_CALLS is not granted on the
phone — the user grants it from the Linked devices screen,
together with READ_CALL_LOG + CALL_PHONE), `no_call` (no call
is in progress), `failed` (anything else: no telephony on the
device, or the OS refused — emergency and self-managed calls
cannot be ended this way). A refused end is never a protocol
violation — the socket stays up. The resulting hangup also
arrives as `call_state` `ended`, so the desktop sees its own
end land. An `end_call_request` before auth is a protocol
violation, like any other post-auth frame. Ending needs only
ANSWER_PHONE_CALLS — no default-dialer role, no Bluetooth —
so a desktop without Bluetooth can hang up a call it dialed
(or one the phone is on) from the sync link alone.

Listening needs READ_PHONE_STATE (requested at cold start, as
a critical SMS permission — the observer reuses that granted
state); without it the observer stays off and no call frames
are sent. The observer runs while the server runs — one
listener for the whole server, not one per session — and stops
with it.

Android clients consume the same six frames: a linked tablet
shows a small incoming-call dropdown on `incoming_call` /
`call_state` `ringing` (avatar + name from its synced contacts,
one chat button that opens the conversation with that number),
dismisses it on `call_state` `ended` (or `active`, answered
elsewhere), and dials from a 1:1 thread with `dial_request`.
The tablet gets no hangup UI this round — it drops the
`end_call_result` frame harmlessly — but the phone answers an
`end_call_request` from any authenticated client. No answer
frame exists: a linked Android device cannot answer a call,
and call audio stays on the phone.

## Category mutes (protocol version 1)

The phone syncs its muted categories — the tabs whose messages
do not notify — to every linked device, and a linked device can
mute or unmute a category on the phone. The phone is the source
of truth: the desktop replaces its own muted list with the
phone's set wholesale, and a toggle on the desktop writes
through to the phone. Same JSON envelope, same `type` field,
same rules. No protocol bump: every addition is additive.

| Direction | Message | Shape |
|---|---|---|
| Server → client | `category_mutes` | `{"type":"category_mutes","muted_categories":["otp","promotional"]}` |
| Client → server | `set_category_muted` | `{"type":"set_category_muted","category":"otp","muted":true}` |

`category_mutes` carries the FULL set of muted categories as
lowercase wire strings — `"personal"`, `"otp"`, `"promotional"`,
`"transactions"`, `"other"` (there is no "all": All is the
unfiltered view, not a category). The phone sends it after every
snapshot — immediately after `sync_complete` — and whenever the
set changes on the phone (a toggle in the tab row or in
Settings → Notifications, or a `set_category_muted` from any
linked device). The list is sorted, so the frame is stable; an
empty list means nothing is muted. A linked device applies the
frame whenever it arrives: it replaces its local muted list,
never merges. (If the phone cannot read its settings for one
sync, the frame is skipped for that sync — an empty list would
wrongly unmute everything — and the next change sends the set.)

`set_category_muted` mutes or unmutes one category. `muted` is
REQUIRED, like `set_muted`'s `value`: a missing flag is
malformed, never a silent unmute. An unknown category string is
refused with `action_result` `ok: false`, code
`invalid_request` — the phone applies nothing, and the desktop
reverts its optimistic change. A successful apply is answered
with `action_result` (`action: "set_category_muted"`, the
`category` echoed so the desktop attributes the reply to the
category it changed), and the updated set then broadcasts back
to every session via `category_mutes` — the desktop's
confirmation is the broadcast, not the ack. A
`set_category_muted` before auth is a protocol violation, like
any other post-auth frame.

Android clients ignore `category_mutes` for now (an unknown
server frame is dropped, never an error) — applying the hub's
set on a linked tablet is a later round.

## Custom category sync (round 67 item 14, protocol version 1)

The phone syncs its user-created categories — the tabs added on
mobile — plus which conversations belong in them, to every linked
device, so the desktop and a linked tablet show the same tabs in
the same order, with the same conversations under them. The phone
is the source of truth: the client replaces its own state with
the phone's state wholesale. A linked device can also write one
conversation's category assignment back to the phone with
`set_conversation_categories` — the same whole explicit set
(built-ins plus customs) the phone's own assignment picker saves.
Same JSON envelope, same `type` field, same rules. No protocol
bump: every addition is additive.

| Direction | Message | Shape |
|---|---|---|
| Server → client | `custom_categories` | `{"type":"custom_categories","categories":[{"id":"12","name":"Family","color":"#1E4FD8","sort_order":0}],"assignments":[{"conversation_id":"123","categories":["builtin:otp","custom:12"]}]}` |
| Client → server | `set_conversation_categories` | `{"type":"set_conversation_categories","conversation_id":"123","categories":["builtin:otp","custom:12"]}` |

`custom_categories` carries the FULL state. `categories` is every
custom category in the user's order (`id` is the hub's Room id as
a decimal string; `color` is the wire `"#RRGGBB"` of the
category's ARGB colour, or absent when the category has none;
`sort_order` is the dense position — the list is in this order, so
the tabs render in the same order as the phone's). `assignments`
is the per-conversation EFFECTIVE membership — the categories the
phone's list shows the conversation in, as computed on the hub:
the explicitly assigned built-ins plus the explicitly assigned
customs, as storage keys (`"builtin:personal"` /
`"custom:<id>"`, the same keys as
`conversations.categoryOrder`). Only conversations WITH an
explicit assignment appear here, so the frame stays small; a
conversation with no explicit assignment is absent, and the
client falls back to its own classifier for it. A conversation
assigned only to custom categories carries no `builtin:` key and
shows in no built-in tab. The client renders the membership
verbatim and never re-derives the override.

The phone sends it after every snapshot — immediately after
`sync_complete`, last (after the category mutes, the maps
provider, the E2E sets, and the presence snapshot) — and whenever anything in it changes
on the phone: a create / rename / reorder / delete, or an assign /
unassign (including one applied from a linked device's
`set_conversation_categories`). A reorder on mobile re-sends the
same categories in the new order, and the desktop re-renders its
tabs in that order. An empty state (no custom categories) means
the client clears its tabs. A linked tablet mirrors the frame
wholesale into its own category tables (hub wins, like the
conversation snapshot prune), so its list renders the same tabs +
assignments as the phone's through the tables it already reads;
hub conversation ids resolve to local rows, and rows for
conversations the tablet has not mirrored yet are dropped (the
next frame re-sends the full state).

`set_conversation_categories` replaces one conversation's
EXPLICIT assignment wholesale. `categories` holds the same keys
`custom_categories` assignments carry — `"builtin:<wire>"`
(`personal`, `otp`, `promotional`, `transactions`, `other`) and
`"custom:<id>"` (a `custom_categories` category id) — built-ins
and customs together in one set, so a conversation can sit in
several categories at once exactly as on the phone. The list is
REQUIRED: a missing `categories` is malformed, never a silent
clear. An EMPTY list clears the explicit assignment entirely —
the conversation falls back to its classifier category and drops
out of `assignments`. Duplicate keys collapse (the frame carries
a set). The phone validates the whole set before applying
anything: an unknown `conversation_id` (Vault counts as unknown
without the declaration) is refused with
`action_result` `ok: false`, code `unknown_conversation`, and a
malformed key or an unknown built-in / custom category is
refused with `ok: false`, code `invalid_request` — either way
the phone applies nothing (never a partial set) and the client
reverts its optimistic change. A successful apply goes through
the phone's own category store and is answered with
`action_result` (`action: "set_conversation_categories"`, the
`conversation_id` echoed so the client attributes the reply to
the conversation it changed); the updated full state then
broadcasts back to every session via `custom_categories` — the
broadcast, not the ack, is the confirmation every linked device
converges on. A `set_conversation_categories` before auth is a
protocol violation, like any other post-auth frame. An older hub
does not know the type and answers `error` ("unknown message
type", socket kept, no `action_result`) — the client must not
wait for an ack that never comes.

### Categories management (`set_custom_categories`, categories overhaul)

A linked device (desktop Settings → Filters → Categories, or a
linked tablet's Categories screen) writes the WHOLE managed
category set back with `set_custom_categories` — the twin of
`set_custom_filters`. `categories` holds every category,
built-ins and customs together, in pill order (`sort_order` is
the dense index): `key` (`builtin:<wire>` / `custom:<id>`),
`kind`, `id` (hub custom id, or `null` with a `client_id` for a
category created on the sender), `builtin` (wire key, built-ins
only), `name` (a built-in's display name; the default English
label means unrenamed and clears any override), `color`
(`#RRGGBB` or `null`), `only_unread`, `include_muted`, `muted`,
`included_conversation_ids`, `excluded_conversation_ids`. The
hub validates the whole set before applying anything: a
built-in missing from the set is malformed (built-ins are never
deleted) and refuses the frame with `invalid_request`, keeping
last-known; a known custom the set omits was deleted on the
sender and is deleted on the hub (its conversations are
unassigned, never deleted); a sender-created custom is created
and its `client_id` echoed in the snapshot's category object so
the creator adopts the hub id. Included chats pin a manual
assignment only where the chat is not already filed there (the
included list is effective membership — pinning classifier-filed
chats would freeze the classifier); excluded chats lose any
explicit row and are kept out of the category's view even when
the classifier or a filter rule files them there. Without Pro
on the hub, creating or renaming/recolouring a custom category
answers `pro_required`; reorder, delete, view rules and mutes
apply. Success and refusal alike answer `action_result` plus
the authoritative `custom_categories` snapshot, extended with
a `builtins` array (the same managed shape) and, per custom
category, `only_unread` / `include_muted` /
`excluded_conversation_ids` / `client_id`; `sort_order` is now
the dense position in the ONE unified pill order across both
kinds. A linked tablet mirrors that management half into its
settings (order, built-in names/colours, view rules,
exclusions, mutes), hub wins. Delete-all-messages,
delete-after-24-hours and the OTP retention stay phone-managed
(no desktop wire).

## Relay Pro — entitlement, custom filters, recurring schedules (protocol version 1)

Three additive pieces ride the existing frames. No protocol bump:
every field below is optional, an older peer ignores what it does
not know, and a newer peer treats absence as the old behaviour.

### Entitlement (`license_entitlement`)

| Direction | Message | Shape |
|---|---|---|
| Server → client | `license_entitlement` | `{"type":"license_entitlement","pro":true,"cloud":false,"expires_at_ms":1800000000000}` |

The hub phone's Relay Pro / Cloud grant, sent after every snapshot
and live whenever the grant changes on the phone (trial started,
key activated or removed, expiry). The phone is the source of
truth; a linked device replaces its synced grant wholesale, and a
free grant (`"pro":false`) clears a previous one. Only the grant
crosses the link — never the license key. `expires_at_ms` is absent
for a lifetime grant (and when free). Cloud implies Pro; a frame
claiming cloud without pro is malformed and dropped. An older hub
never sends the frame: the client stays free.

### Custom filter rules (`custom_filters` + `set_custom_filters`)

A filter rule files conversations automatically: when a rule
matches, the conversation shows in the rule's target category
instead of the classifier's. A conversation assigned by hand is
never re-filed by a rule; otherwise the first enabled matching
rule (`sort_order`) wins over the classifier. Keyword rules match
word-boundary-aware and accent-folded against the latest message;
sender rules match the sender name / number (digit fragments
through formatting); a `category` rule matches the classifier's
built-in category. The built-in categories and the classifier
(including basic spam filtering) stay free; authoring rules is
Pro, and existing rules keep filing (and can be viewed, disabled,
or deleted) after a lapse.

The canonical shape is the desktop contract
(`relay-desktop/docs/pro-filters-recurring-sync.md`). The hub
sends the full set as `custom_filters` on (re)connect after
`sync_complete`, on every change, and as the acknowledgement of
`set_custom_filters` — including after a refusal, so the sender
converges on the hub's set. The receiver replaces its set
wholesale; `"rules": []` means no rules; a frame with no `rules`
array is malformed and dropped whole (last-known kept);
malformed entries drop individually; duplicate ids keep the last.

```json
{"type":"custom_filters","rules":[
 {"id":"42","name":"Invoices","enabled":true,"kind":"keyword",
  "pattern":"invoice","target_category_key":"builtin:transactions",
  "sort_order":0},
 {"id":"43","enabled":true,"kind":"sender","pattern":"+15551234567",
  "target_category_key":"custom:7","sort_order":1}]}
```

One rule: `id` is the hub row id as a string (or a desktop-minted
`filter-…` id for a rule the hub has not stored — the hub assigns
a row id and the snapshot acknowledgement carries it back);
`name` is the optional user label; `enabled` defaults true;
`kind` is `sender` / `keyword` / `category` (a category rule's
`pattern` is a built-in wire key: `personal`, `otp`,
`promotional`, `transactions`, `other`); `target_category_key`
is `builtin:<wire>` or `custom:<hub category id>`; `sort_order`
is the dense position, first match wins. A rule targeting a
custom category the hub no longer lists still crosses and is
kept, but is skipped at apply time.

A linked device replaces the hub's set wholesale with
`set_custom_filters` (same `rules` shape, last writer wins). The
hub drops malformed entries individually, persists the rest,
applies it to its own filing, and answers `action_result`
(`action: "set_custom_filters"`) plus the authoritative
`custom_filters` snapshot. Without Pro on the hub, only a set
that authors nothing — deletions and switch-offs of existing
rules — is accepted; creating, editing, or re-enabling answers
`ok: false`, code `pro_required`, with the snapshot still sent.

Older tablets speak the pre-contract shape, still accepted and
still sent alongside: `filter_rules` inside `custom_categories`
(`{id, match_type, match_value, target, enabled, name?}`) and
`set_custom_filter_rules` for the write-back (whole-set
validation: any invalid entry refuses the frame with
`invalid_request` and nothing applies). New peers use the
canonical frames; the legacy set and the canonical set are the
same rules, so every device converges either way.

### Recurring scheduled messages (`recurrence`)

`schedule_message` gains an optional `recurrence` object — the
desktop contract shape. Absent means one-time, byte-identical to
the pre-Pro frame.

```json
{"type":"schedule_message","conversation_id":"123",
 "body":"Rent is due","client_message_id":"3f2a…c41d",
 "send_at":1795123456789,
 "recurrence":{"freq":"monthly","interval":1,
               "until_ms":1826659456789}}
```

`freq` is `daily` / `weekly` / `monthly`; `interval` is 1–52
(default 1); `weekdays` (weekly only) is a non-empty array of
0 = Sunday … 6 = Saturday, absent = the first send's weekday;
`until_ms` is the last allowed occurrence, inclusive; `count` is
the total occurrences including the first (1–1000). The hub is
the scheduler: it stores the rule, fires each occurrence at the
local wall-clock time (a daily 9:00 rule stays 9:00 across DST;
monthly keeps the anchor day-of-month, clamped — Jan 31 → Feb 28
→ Mar 31; weekly weeks are Sunday-based from the anchor's week),
and advances to the next occurrence. One extra field rides in
hub → client objects: `anchor_day` (monthly only), so a linked
tablet's mirror keeps the anchor; desktop parsers ignore it, and
a desktop-authored rule never carries it, so the ack echo
compares equal to what was asked. An older tablet's string form
(`"daily"` / `"monthly:31"`) is still accepted on read.

A present but out-of-contract value is refused with
`message_failed`, code `invalid_request` — never silently
scheduled one-time. A valid value without Pro on the hub is
refused with code `pro_required`. The `message_scheduled` ack
echoes the stored `recurrence` object (absent for one-time): a
sender that asked for a repeat and sees no (or a different) echo
is talking to an older hub that scheduled one-time only, and
must not claim a series exists — a repeat never silently
downgrades.

Snapshot (`scheduled_messages`) and live
(`scheduled_message_new`) entries carry the same optional
`recurrence` object, with `send_at` the next occurrence and
`count` the remaining occurrences. Exactly one occurrence is
pending at a time. A phone-created series' spawned occurrence
crosses live (`scheduled_message_cancelled` for the fired row,
`scheduled_message_new` for the next, under its new row id);
when the series ends (count exhausted, `until_ms` passed, or
Pro lapsed — the pending occurrence still sends once, then no
further occurrence spawns) only the cancellation crosses. A
linked-device series stays with its originator's own record
(it advances that record locally), so its spawned occurrence
does not appear in the phone snapshot — listing it would
duplicate it there. Cancelling (`cancel_scheduled` by client
key, or `cancel_scheduled_by_id` for a phone-created row)
cancels the whole series, including after the first occurrence
fired. Missed occurrences (phone off past several) do not
burst: the next occurrence is the first future one, and skipped
occurrences consume `count`.

## Maps provider sync (round 57, protocol version 1)

The maps-provider choice — which maps app opens for an address —
syncs between the phone and every linked device, in both
directions. It is the first synced setting with a
last-write-wins rule (category mutes are phone-wins-always, so
they carry no marker). Same JSON envelope, same `type` field,
same rules. No protocol bump: every addition is additive, and a
round-56 desktop talking to a round-57 phone receives
`maps_provider` frames it does not know and ignores them; a
round-57 desktop talking to a round-56 phone never receives the
frame and keeps its local choice (mixed-version behavior,
documented, not an error state).

| Direction | Message | Shape |
|---|---|---|
| Server → client | `maps_provider` | `{"type":"maps_provider","provider":"google","updated_at":1795000000000}` |
| Client → server | `set_maps_provider` | `{"type":"set_maps_provider","provider":"google","updated_at":1795000000000}` |

`provider` is one of `"system"` (a plain `geo:` intent),
`"google"`, `"apple"`, `"osm"` — the desktop's values, which the
phone maps to its `MapsProvider` enum (`SYSTEM_DEFAULT`,
`GOOGLE_MAPS`, `APPLE_MAPS`, `OPENSTREETMAP`); an unknown string
is refused with `action_result` `ok: false`
`invalid_request`, never a crash. `updated_at` is the write
marker: epoch millis of the last write of that value (0 = never
written, still the default). The marker is carried on BOTH
frames, and it is the whole conflict rule:

- **First sync: the phone wins.** The desktop has no marker yet
  (0), so any phone marker — including 0, the never-written
  default — wins, and the desktop adopts the phone's value. The
  phone is the hub and the source of truth for the first sync.
- **After that: the newer write wins.** A side applies an
  incoming value only when its marker is newer than its own
  stored one. The phone applies a `set_maps_provider` only when
  the marker is STRICTLY newer — a tie stays with the phone —
  and answers a stale marker with `action_result` `ok: false`
  code `stale` (the desktop reverts silently to the last
  phone-confirmed value; a stale write is a normal race outcome
  of last-write-wins, not an error the user can act on, so it
  never shows a dialog). The desktop applies a `maps_provider`
  when the marker is newer OR equal — equal means the phone's
  value, since the phone wins ties — and ignores an older one.
- **A successful apply stamps the RECEIVED marker, never
  "now".** The phone stores the marker the frame carried, and
  the desktop stores the marker the frame carried; the marker is
  what the two sides compare, so re-stamping it would break the
  comparison (a phone re-stamp behind the desktop's clock would
  make the desktop re-push the same value forever). A local
  pick on either side stamps `now` at write time.
- **No value is ever clobbered by a stale one.** The phone
  never sends a default on an unreadable settings read (the
  `maps_provider` frame is skipped for that sync, like
  `category_mutes` on a null read), and the desktop never
  adopts an older marker — so a snapshot taken before a
  phone-side change, or a write that lost the race, cannot
  overwrite the newer choice.

The phone sends `maps_provider` after every snapshot —
immediately after `sync_complete`, next to `category_mutes` —
and whenever the choice changes on the phone (a pick in
Settings, or through the first-map-tap sheet, or a
`set_maps_provider` from any linked device: the apply goes
through AppSettings, so every session's collector sees the
change and broadcasts the updated value back — the desktop's
confirmation is the broadcast, not the ack). A desktop write
that never reaches the phone (offline at pick time) stays
pending locally: the next `maps_provider` frame — which
arrives after every sync — resolves it by the markers (newer
local marker → the desktop pushes its value; newer phone
marker → the desktop adopts the phone's). There is no queue
and no offline refusal for this setting: the pick stays
applied locally and converges on the next connect.

Clock skew: the markers are wall-clock millis from two
different devices, so a write stamped inside the skew window
can lose to an older write from the faster clock. Devices
sync their clocks (NTP), so the window is seconds in
practice, and the next write on either side converges the
value — acceptable for a maps preference, which has no
charged side effects. Ties are broken deterministically
(phone wins), so the two sides can never diverge
permanently: equal markers with different values resolve to
the phone's value on both sides.

`set_maps_provider` before auth is a protocol violation, like
any other post-auth frame. `updated_at` is REQUIRED on the
write frame (like `set_muted`'s `value`): a missing marker is
malformed, never an undated write.

Android clients ignore `maps_provider` for now (an unknown
server frame is dropped, never an error) — applying the hub's
choice on a linked tablet is a later round.

## Chat color sync (round 62, protocol version 1)

Round 71 item 14 extends this section with the gradient: the
optional `chat_gradient` field on CONVERSATION and the optional
`gradient` field on the `set_chat_color` frame. The gradient is
a named preset — the wire carries only its stable id, and the
two colours live in code on each side (the phone's
`BubbleGradient`, the desktop's `chatColors.ts` gradient table —
both sides MUST use the same hex values per id):

| id | top (darker) | bottom (lighter) |
|----|--------------|------------------|
| `olive` | `#6F6A59` | `#7A7460` |
| `blue` | `#1E4FD8` | `#4668E8` |
| `violet` | `#5F3DF0` | `#6D4AFF` |
| `teal` | `#00695C` | `#0A7D6C` |

Both ends of every gradient pass WCAG AA ≥ 4.5:1 vs white text.
An unknown `chat_gradient` id parses to "no gradient" on the
client (the row still lands); an unknown `gradient` on
`set_chat_color` is `invalid_request` (like a malformed colour).
The gradient shades the visible thread, not a single bubble —
topmost visible outgoing bubble = top colour, bottommost visible
= bottom colour, interpolated in between, re-applied on scroll;
incoming bubbles keep their solid colour.

The per-chat accent — the bubble color a user picks for one
conversation — syncs between the phone, the desktop, and
client-mode tablets, in all directions. It follows the
settings-sync pattern (the maps-provider sync above), except it
carries NO write marker: a color change is a single
conversation-row write, and the row's `conversation_updated` is
the ordering — last write wins, and the phone's row is
authoritative after the first sync. Same JSON envelope, same
`type` field, same rules. No protocol bump: every addition is
additive, and a round-61 client talking to a round-62 phone
receives `conversation_updated` frames carrying a `chat_color` key
it does not know and ignores it; a round-62 client talking to a
round-61 phone never receives the field and keeps its local
choice (mixed-version behavior, documented, not an error state).

Two pieces carry the color (round 71 item 14: the gradient
rides both pieces the same way — `chat_gradient` on
CONVERSATION, `gradient` on the frame — and the two are mutually
exclusive, so a frame or row carrying a gradient carries no
colour, and vice versa):

- Phone → clients: the optional `chat_color` field on CONVERSATION
  (`"#RRGGBB"`, uppercase, no alpha — every color the phone's
  palette and the desktop's picker can produce is fully opaque, so
  the wire form is lossless). Absent means the conversation uses
  the default accent. The hub recomputes it from
  `bubble_color_argb` on every row build, so a color change on the
  phone re-emits the conversation list and the engine pushes a
  `conversation_updated` carrying the new color to every session.
  The desktop applies it to its localStorage override
  (`relay.chatColor.<id>`) and re-renders the thread; a linked
  Android client applies it to its mirror row
  (`bubble_color_argb`), so its thread renders from the row
  exactly like the hub does. (Unlike `maps_provider`, which
  clients ignore, clients DO apply `chat_color`.) The gradient
  follows the same path: the hub recomputes `chat_gradient` from
  `bubble_gradient_id` on every row build, and a linked client
  applies it to its mirror row (`bubble_gradient_id`) the same
  way.
- Clients → phone: the `set_chat_color` frame
  (`{conversation_id, color}` — `color` null / absent clears back
  to the default accent; round 71 item 14 adds the optional
  `gradient` field — `{conversation_id, color, gradient}` — a
  gradient pick sends `color` null with the preset id, and a
  solid pick sends `color` with no gradient; an unknown id is
  `invalid_request`, like a malformed color). The hub answers with `action_result`
  (`ok: false` code `invalid_request` for a malformed color,
  `unknown_conversation` for an unknown conversation, Vault
  included without the declaration)
  and the applied color rides back to every session on the next
  `conversation_updated` — that push, not the ack, is the
  confirmation, and what carries the color to the other linked
  devices. A desktop pick applies optimistically and reverts to
  the last phone-confirmed color on refusal; a tablet pick does
  the same through its `ClientAction.SetChatColor` write-back
  (optimistic local row + revert) — the gradient reverts with the
  colour, as one write-back. `set_chat_color` before auth is
  a protocol violation, like any other post-auth frame.

## Chat background sync (round 72, protocol version 1)

The per-chat background — an image, or a solid colour, plus a
brightness slider for images — syncs between the phone, the
desktop, and client-mode tablets, in all directions. It follows
the settings-sync pattern (the maps-provider sync above), except
it carries NO write marker and NO `conversation_updated`: the
frame itself is the whole state, and the hub's broadcast of it
is the ordering — last write wins, and the phone's row is
authoritative after the first sync. Same JSON envelope, same
`type` field, same rules. No protocol bump: every addition is
additive, and a round-71 client talking to a round-72 phone
receives `set_chat_background` frames carrying a `type` it does
not know and ignores them; a round-72 client talking to a
round-71 phone never receives the frame and keeps its local
backgrounds (mixed-version behavior, documented, not an error
state).

One frame carries a background, in both directions:

- `kind: "image"` — `image_b64` is the JPEG bytes as standard
  base64 (base64url also decodes on the phone), `brightness`
  optional 0–100 (absent = the theme default). The picker
  downscales the image to a max 1080 px edge before it is ever
  sent, so the payload is a few hundred KB at most.
- `kind: "color"` — `color` is `"#RRGGBB"` (uppercase, no alpha,
  same form as `chat_color`). No file, just the hex.
- `kind: "clear"` — removes the background (back to the default
  theme background). Carries neither `color` nor `image_b64`.

Gradients are NOT synced: a background frame never carries a
gradient id, and a gradient pick on one device stays local to
that device (the gradient section above is unchanged).

Two directions carry the frame:

- Clients → phone: a linked device sends `set_chat_background`
  and the hub applies it locally, answers with `action_result`
  (`ok: false` code `invalid_request` for a malformed kind, a
  malformed colour, non-JPEG or oversized image bytes, or a
  brightness outside 0–100; `unknown_conversation` for an
  unknown conversation (Vault included without the
  declaration); `internal` for a store
  failure), and broadcasts the frame to every session —
  including the sender, which re-applies it idempotently — so
  the other linked devices learn it. That broadcast, not the
  ack, is the confirmation and what carries the background to
  the other devices. A desktop pick applies optimistically and
  reverts to the last phone-confirmed background on refusal; a
  tablet pick does the same through its `ClientAction
  .SetChatBackground` write-back (optimistic local row +
  revert). `set_chat_background` before auth is a protocol
  violation, like any other post-auth frame.
- Phone → clients: a background picked on the phone is sent to
  all linked devices as the same frame (no `action_result`
  involved — the phone is authoritative). A linked device
  receiving the frame saves the image bytes to its local
  background file (one file per conversation, `bg_<id>.jpg`,
  exactly the file the local picker writes), stores the
  reference + brightness on the conversation row, and applies
  it, so the chat shows the new background. A colour is a row
  write only; a clear deletes the file and clears the row.

On (re)connect the hub sends the current backgrounds so a
reconnecting device picks them up: after `custom_categories`,
the last post-snapshot frames in the stream, one live
`set_chat_background` frame per conversation with a
non-default background (image or colour) — no new snapshot
frame type, so any implementation of the frame above handles
them. A failed snapshot read skips the frames (never a partial
snapshot).

One frame, no chunking: the picker downscales to 1080 px and
the phone refuses decoded images over 2 MiB (`invalid_request`),
so the payload always fits a single WebSocket text frame —
the same precedent as `set_contact_photo`, which already
carries up to 512 KB in one frame. The attachment/chunked
transfer is not used for backgrounds.

Two limitations, documented, not error states:

- A stale clear: there is no "clear everything" frame, so a
  device that was offline while the hub cleared a background
  keeps the stale one until that conversation's background next
  changes. The live `clear` frame covers the online case; the
  snapshot only sends non-default backgrounds.
- Snapshot size: one frame per backgrounded conversation on
  every reconnect — a user with many image backgrounds pays
  that on each (re)connect, until a delta is added.

A Vault conversation's background syncs only to a session that
declared Vault support: the hub refuses `set_chat_background`
for it from a non-declaring session (`unknown_conversation`),
the snapshot withholds it there, and the live broadcast reaches
declaring sessions only.

## E2E safety numbers + notices (round 42, protocol version 1)

The phone syncs its end-to-end encryption state — the safety
number and verified flag of every peer, plus the in-thread
encryption notices — to every linked device, and a linked device
can mark a peer verified or retry the key exchange on the phone.
The phone is the source of truth: the desktop replaces its own
sets with the phone's wholesale, and a verified toggle or probe
retry on the desktop writes through to the phone. Same JSON
envelope, same `type` field, same rules. No protocol bump: every
addition is additive.

| Direction | Message | Shape |
|---|---|---|
| Server → client | `e2e_safety_numbers` | `{"type":"e2e_safety_numbers","peers":[{"address":"+33612345678","state":"encrypted","safety_number":"12345 67890 …","verified":false}]}` |
| Server → client | `e2e_notices` | `{"type":"e2e_notices","notices":[{"id":"12","conversation_id":"123","kind":"activated","date":1793000000000},{"id":"13","conversation_id":"124","kind":"group_key_changed","subject":"+33612345678","date":1793000001000}]}` |
| Client → server | `set_e2e_verified` | `{"type":"set_e2e_verified","address":"+33612345678","verified":true}` |
| Client → server | `retry_e2e_probe` | `{"type":"retry_e2e_probe","address":"+33612345678","method":"standard"}` |

`e2e_safety_numbers` carries the FULL set of E2E peers — every
address with a peer row — as `peers` entries: `address` (the
normalized number), `state` (the lowercase peer state:
`"encrypted"`, `"probing"`, `"unknown"`, `"not_relay"`),
`safety_number` (the formatted 60-digit number — 12 groups of 5
digits — or null when the peer has no keys yet), and `verified`.
The phone sends it after every snapshot — immediately after
`sync_complete`, next to `category_mutes` — and whenever any
peer row changes on the phone (a state flip, a key arrival, a
verified toggle from any linked device). A linked device applies
the frame whenever it arrives: it replaces its local set, never
merges. The safety number is derived in exactly one place on the
phone (the same derivation the verification sheet uses) and
crosses the link as the formatted string — a linked device stores
and displays it verbatim, never re-deriving, so the number it
shows is byte-identical to the phone's. (If the phone cannot
read its E2E store for one sync, the frame is skipped for that
sync — an empty list would wrongly clear the desktop's state —
and the next change sends the set.) Sync never creates an
identity: our keys are only loaded when at least one peer holds
keys and an account already exists, so a user who never uses E2E
pays nothing.

`e2e_notices` carries the FULL set of in-thread E2E notices as
`notices` entries: `id` and `conversation_id` (decimal strings
of the phone's Room ids, per the protocol v1 convention), `kind`
(the lowercase notice kind: `"activated"`, `"key_changed"`,
`"key_changed_verified"`, `"deactivated"` — **round 49 adds the
group kinds `"group_activated"`, `"group_deactivated"`,
`"group_key_changed"`, `"group_key_changed_verified"`**), and
`date` (epoch millis — the notice's position in the thread).
**Round 49 adds the optional `subject` field**: the canonical
address of the member the notice is about (the deactivation /
key-change notices name their member; the activation notices
carry no subject). A frame from an older phone build omits it,
and the client renders the notice without a name. The phone
sends it after every snapshot and whenever any notice row changes;
a linked device replaces its local set wholesale and renders each
notice as a centered system row in its thread. The notice kinds
carry no wording — the wording lives in each device's own
strings, so a notice renders in the user's current language.

`set_e2e_verified` marks (or unmarks) one peer verified on the
phone. `verified` is REQUIRED, like `set_muted`'s `value`: a
missing flag is malformed, never a silent unverify. The phone
updates its own store — creating the peer row when none exists
yet, like its own verification sheet does — and answers with
`action_result` (`action: "set_e2e_verified"`, the `address`
echoed so the desktop attributes the reply to the peer it acted
on); the updated set then broadcasts back to every session via
`e2e_safety_numbers` — the desktop's confirmation is the
broadcast, not the ack. Verification is optional (TOFU):
messaging works encrypted whether or not a peer is verified —
the flag is just a marker the user sets after comparing safety
numbers out of band. The flag is never sent to the peer; it
syncs only to the user's own linked devices over this encrypted
device link.

`retry_e2e_probe` runs the manual probe for one peer — the same
one-probe-now path as the phone's Details panel "Retry
encryption" (the budget and discovery-toggle gates are lifted;
the address, blocked, and ENCRYPTED gates still apply).
`method` picks the transport (desktop encryption-box update):
`"standard"` sends the probe as a data SMS (the phone's "Retry
encryption"), `"alternate"` as one `RLYH:` text (the phone's
"Retry another way"); absent means `"standard"` (old desktops
send no method), and an unknown value is treated as
`"standard"` too. The phone answers with `action_result`
(`action: "retry_e2e_probe"`, the `address` echoed): `ok: true`
when the probe went out, `ok: false` with a code per refusal —
`unknown_conversation` (no 1:1 conversation for the address),
`not_one_to_one`, `invalid_address`, `blocked`,
`already_encrypted`, `send_failed` (the probe could not go
out). `rate_limited` / `discovery_off` exist in the code set
but are unreachable from a manual retry: the budget and the
discovery toggle are lifted there, so a manual retry can never
be REFUSED for budget reasons — but it still CONSUMES budget,
and a successful answer carries `budget_exhausted: true` when
the probe spent the last slot: automatic checks for that
contact are then paused until the window elapses, and the user
should hear about the reset (Settings → Advanced → "Reset
encryption timing"). The `message` is user-facing — the
desktop shows it verbatim in its dialog. A
`set_e2e_verified` / `retry_e2e_probe` before auth is a protocol
violation, like any other post-auth frame.

Android clients apply `e2e_safety_numbers` and `e2e_notices` too
(gap 3): a linked tablet mirrors both frames wholesale into its
local peer + notice stores — the safety number lands as the hub's
formatted string, verbatim — so its threads show the same system
rows and its Details panel reads the same safety number as the
phone's. The tablet never runs crypto and never holds keys; the
verification sheet and probe retry on top of the mirrored store
are a later wave.

## Notes sync (round 36 phase 2, protocol version 1)

Notes sync to every linked device (desktop + tablets) over the
same device link. The phone is the source of truth: a linked
device mirrors the phone's notes and writes through it. Same
JSON envelope, same `type` field, same rules. No protocol bump:
every addition is additive. A note's bubble color does NOT sync
(each device keeps its own).

Wire shapes (per `notes-feature-design.md` §4.1):

- `SyncedNote`: `id`, `title`, `created_at`, `updated_at`,
  `last_message_at?`, `last_message_preview?`, `pinned`,
  `archived`, `message_count` (the desktop uses the count; the
  mobile mirror drops it — the list shows the preview only),
  `pinned_message_id?`, `pinned_message_at?` (round 63 — the
  note's pinned entry, hub Room id as a decimal string, and the
  pin date; older hubs omit both, which reads as "no pin"), and
  the placement fields `in_vault` (bool, default false),
  `category?` (built-in category wire key: `personal`, `otp`,
  `promotional`, `transactions`, `other`), and
  `custom_category_id?` (hub custom-category id, decimal string).
  At most one of `category` / `custom_category_id` is set; both
  absent/null = the default Personal filing. Older hubs omit all
  three, which reads as not-in-Vault / Personal; older clients
  ignore them. Current hubs always encode all three (defaults
  included), so moving a note out of the Vault or a category is
  explicit on snapshot and `note_updated` alike. NOTE: unlike
  vault conversations (excluded from sync entirely), vault notes
  DO sync, flagged `in_vault` — a
  linked device files them in its Vault view (tablet) or hides
  them from the main list (desktop Vault list).
- `SyncedNoteMessage`: `id`, `note_id`, `body`, `date`,
  `attachments` (a list of `SyncedAttachment`, as in
  `messages_batch`), `client_message_id?`, and `edited`
  (round 36 phase 2 — the "Edited" marker; older clients ignore
  the unknown field, new clients reading old frames get `false`),
  and `reply_to_message_id?` (round 71 item 18 — the entry this
  one replies to, the hub's Room id as a decimal string; older
  hubs omit it, which reads as "not a reply", and older clients
  ignore the unknown field).

| Direction | Message | Shape |
|---|---|---|
| Server → client | `notes` | `{"type":"notes","notes":[…],"has_more":false}` |
| Server → client | `note_messages_batch` | `{"type":"note_messages_batch","note_id":"7","messages":[…],"has_more":false,"next_before_id":"42"}` |
| Server → client | `note_message_ids` | `{"type":"note_message_ids","note_id":"7","message_ids":["42","43"],"has_more":false}` |
| Server → client | `note_created` | `{"type":"note_created","note":{…}}` |
| Server → client | `note_new` | `{"type":"note_new","note":{…}}` |
| Server → client | `note_updated` | `{"type":"note_updated","note":{…}}` |
| Server → client | `note_deleted` | `{"type":"note_deleted","note_id":"7"}` |
| Server → client | `note_message_new` | `{"type":"note_message_new","message":{…}}` |
| Server → client | `note_message_deleted` | `{"type":"note_message_deleted","note_id":"7","message_id":"42"}` |
| Server → client | `note_message_updated` | `{"type":"note_message_updated","message":{…}}` |
| Server → client | `note_message_saved` | `{"type":"note_message_saved","client_message_id":"…","message_id":"42","note_id":"7"}` |
| Server → client | `note_message_failed` | `{"type":"note_message_failed","client_message_id":"…","note_id":"7","code":"unknown_note","message":"…"}` |
| Client → server | `create_note` | `{"type":"create_note","client_note_id":"…","title":"Shopping"}` |
| Client → server | `save_note_message` | `{"type":"save_note_message","client_message_id":"…","note_id":"7","body":"…","attachments":[…],"reply_to_message_id":"42"}` |
| Client → server | `edit_note_message` | `{"type":"edit_note_message","note_id":"7","message_id":"42","body":"…"}` |
| Client → server | `rename_note` | `{"type":"rename_note","note_id":"7","title":"…"}` |
| Client → server | `delete_note` | `{"type":"delete_note","note_id":"7"}` |
| Client → server | `delete_note_message` | `{"type":"delete_note_message","note_id":"7","message_id":"42"}` |
| Client → server | `set_note_pin` | `{"type":"set_note_pin","note_id":"7","value":true}` |
| Client → server | `set_note_pinned_message` | `{"type":"set_note_pinned_message","note_id":"7","message_id":"42"}` |
| Client → server | `set_note_archived` | `{"type":"set_note_archived","note_id":"7","value":true}` |
| Client → server | `set_note_vault` | `{"type":"set_note_vault","note_id":"7","value":true}` |
| Client → server | `set_note_category` | `{"type":"set_note_category","note_id":"7","category":"transactions"}` or `{"type":"set_note_category","note_id":"7","custom_category_id":"3"}` (both absent/null clears to Personal) |
| Client → server | `set_note_color` | `{"type":"set_note_color","note_id":"7","color":"#C2185B"}` (null/absent clears; solid only — notes have no gradient/background) |
| Client → server | `note_messages_request` | `{"type":"note_messages_request","note_id":"7","before_id":"42","limit":200}` |

### Stream order + cursors

The notes phase runs inside `runStream` after conversations and
before `messages_batch`: the note snapshot in 100-note batches
(`notes`), then each note's full entry-id set
(`note_message_ids`, 500 ids per chunk — see below), then — in
FULL mode — the per-note entry pages (`note_messages_batch`,
200 per page, newest first). `sync_request`
gains `since_note_message_id` (the note cursor, same rule as the
message cursor: absent on a first sync); `sync_started` and
`sync_complete` gain `cursor_note_message_id` (+ `total_notes` on
`sync_started`). FULL mode with a cursor above 0 streams only the
entries above it, per note (the delta — same shape as the SMS
delta); FULL mode with cursor 0 streams every entry; NEW_ONLY
streams the list only, no entries (live pushes cover new ones).
The note snapshot always streams in full, delta runs included,
so the client prunes mirrored notes absent from it (there is no
tombstone feed). The cursor is the max note message id the client
durably stored — never the server's cursor. Live pushes dedup by
upsert-by-id.

### Writes

`create_note` carries a client UUID dedup key (`client_note_id`):
the hub stores it on the row, so a retried create lands on the
same note instead of duplicating it. Success answers
`note_created` (full row, requesting session only); the other
sessions learn about it via `note_new`. A refusal answers
`action_result` (`action: "create_note"`, `ok: false`).

`save_note_message` carries a client UUID dedup key
(`client_message_id`) and reuses the `SendAttachment` shape for
its `attachments` array (upload references, as in
`send_message`). It also carries `reply_to_message_id?` (round
71 item 18 — the entry this one replies to, the hub's Room id
as a decimal string; absent = not a reply). The hub ACCEPTS it,
stores it on the entry (only when the target exists in the same
note — a bogus or cross-note id drops the link, never the save),
and SENDS IT BACK in `note_messages_batch` / `note_message_new`
/ `note_message_updated` (the `SyncedNoteMessage` field above),
so a linked device can resolve the quote. A linked device sends
its own reply the same way (its local target id resolved to the
hub id before sending); the hub's echo re-links it from the hub
id. Success answers `note_message_saved`; failure
answers `note_message_failed` with one of `unknown_note`,
`unknown_message`, `message_too_long`, `upload_expired`,
`internal` (the `message_failed` codes, reused). `upload_expired`
means the staged upload is gone — the client re-uploads and
re-sends once, automatically (the desktop rule), re-sending the
`reply_to_message_id` with it.

`edit_note_message` carries `{note_id, message_id, body}` — no
client key (edits are idempotent). The hub answers
`action_result` on success AND on failure (like every other
write-back action), and ALSO broadcasts `note_message_updated`
(the full edited row, `edited: true`) to ALL sessions, including
the requester. Either success signal confirms the edit. Failure
codes: `unknown_note`, `unknown_message`, `message_too_long`,
`internal`. Editing is text-only entries only.

`rename_note`, `delete_note`, `delete_note_message`,
`set_note_pin`, `set_note_pinned_message`, `set_note_archived`,
`set_note_vault`, `set_note_category`, `set_note_color` are answered by
`action_result` (the hub note id echoed in the
`conversation_id` slot, the hub entry id in `message_id`).
`set_note_category` with an unknown built-in key or an
unparseable `custom_category_id` answers `invalid_request`; the
applied row rides back to every session as `note_updated`.
`set_note_pinned_message` pins one entry of the note; a null /
absent `message_id` unpins. Failure codes: `unknown_note`,
`unknown_message`, `internal`. `note_messages_request`
fetches one page of one note's entries (the server caps `limit`
at 200); the answer is a `note_messages_batch`.

Live entry deletions: when an entry is deleted on the phone
(or by a linked device's `delete_note_message`) while a session
is connected, the hub pushes `note_message_deleted` to every
session. Deleting a whole note sends only `note_deleted` — its
entries cascade with it, so no per-entry frames follow.

Entry-delete reconcile on (re)connect: after the `notes`
snapshot batches and before any entry pages/delta, the hub
streams every note's full entry-id set as `note_message_ids`
chunks (500 ids per chunk, `has_more: true` on all but the
last; an empty note sends one empty final chunk). This runs in
every sync mode, NEW_ONLY included. The client accumulates the
chunks per note and, on the final chunk, deletes mirrored
entries whose hub id is absent from the set — so deletions made
while the device was away converge. Optimistic local entries
with no hub id yet are never pruned. Older clients ignore the
unknown frame type; older hubs never send it (no reconcile,
the previous behavior).

### Note attachments

Attachment bytes reuse the chunk protocol (Slice 4), with two
differences:

- **Namespaced ids.** Hub note-attachment ids and MMS attachment
  ids are independent autoincrement sequences, so a bare id is
  ambiguous across the two tables. A note download request
  carries `attachment_id: "note:<hub id>"` and `message_id:
  "note:<hub entry id>"` (the `avatar:<number>` convention);
  chunk frames echo the prefixed id, so the client routes them
  back to the note download. Note frames themselves (`notes`,
  `note_messages_batch`, …) always carry RAW ids — the prefix
  applies only to the download request + its chunks.
- **Upload cap.** The MMS upload cap is the 280 KB carrier
  payload, which would break note photos (notes store originals).
  A note upload marks its `attachment_upload_start` with
  `kind: "note"`, which lifts the cap to 25 MB (the same value as
  the download cap and the note thread's staging cap). An upload
  without `kind` keeps the MMS cap.

Note attachment bytes cross the link as PLAINTEXT — decrypted
from the hub's AES-256-GCM envelope, re-encrypted by the
receiving device into its own envelope. Plaintext exists only in
transit inside the TLS device link; note text stays SQLCipher
and attachments stay envelope-encrypted at rest on both ends.

Desktop note: the `SYNC_MESSAGE_TYPES` allowlist in
`channel.rs` must include every new server→client type above
(`notes`, `note_messages_batch`, `note_created`, `note_new`,
`note_updated`, `note_deleted`, `note_message_new`,
`note_message_deleted`, `note_message_updated`,
`note_message_saved`, `note_message_failed`) — a missing type is
silently dropped.

## Sticker pack sync (Sticker Round B + tablet pack upload, protocol version 1)

Sticker Round B syncs the hub phone's custom sticker packs to
linked devices (desktop + tablet in client mode), so the phone's
packs appear in every picker. Tablet pack upload closes the
loop: a pack installed on a linked device uploads to the hub
and from there to every other linked device, and rename /
remove / reorder on any device syncs both ways through the
hub. Same JSON envelope, same `type` field, same rules. No
protocol bump: every addition is additive — an older client
ignores `sticker_packs` (unknown type) and never sends
`sticker_pack_file_request`; a newer client talking to an
older phone gets `error` for the request and keeps its local
packs (its upload announcements and write-backs answer
`error` unknown-type and stay queued locally). The built-in
sticker set is not a pack and never syncs.

| Direction | Message | Shape |
|---|---|---|
| Server → client | `sticker_packs` | `{"type":"sticker_packs","packs":[{"id":"3f2a…","title":"Cats","author":"…","cover_file":"0.webp","created_at":1732800000000,"stickers":[{"file":"0.webp","emoji":"😀","size_bytes":41234,"sha256":"ab12…"}]}],"order":["3f2a…"]}` |
| Client → server | `sticker_pack_file_request` | `{"type":"sticker_pack_file_request","pack_id":"3f2a…","file":"0.webp"}` |
| Server → client | `sticker_pack_file_chunk` | `{"type":"sticker_pack_file_chunk","pack_id":"3f2a…","file":"0.webp","offset":0,"data_base64url":"…","final":true,"sha256":"ab12…","size_bytes":41234}` |
| Server → client | `sticker_pack_file_error` | `{"type":"sticker_pack_file_error","pack_id":"3f2a…","file":"0.webp","code":"unknown_sticker_file","message":"…"}` |
| Client → server | `sticker_pack_upload` | `{"type":"sticker_pack_upload","pack":{"id":"3f2a…","title":"Cats","cover_file":"0.webp","created_at":1732800000000,"stickers":[{"file":"0.webp","emoji":"😀","size_bytes":41234,"sha256":"ab12…"}]}}` |
| Server → client | `sticker_pack_file_request` | `{"type":"sticker_pack_file_request","pack_id":"3f2a…","file":"0.webp"}` (the hub pulling an announced pack's file) |
| Client → server | `sticker_pack_file_chunk` / `sticker_pack_file_error` | the Round B chunk/error shapes, reversed |
| Server → client | `sticker_pack_upload_result` | `{"type":"sticker_pack_upload_result","pack_id":"3f2a…","ok":true,"code":"installed"}` |
| Client → server | `rename_sticker_pack` | `{"type":"rename_sticker_pack","pack_id":"3f2a…","title":"Dogs"}` |
| Client → server | `remove_sticker_pack` | `{"type":"remove_sticker_pack","pack_id":"3f2a…"}` |
| Client → server | `reorder_sticker_packs` | `{"type":"reorder_sticker_packs","order":["3f2a…","9b1c…"]}` |
| Client → server | `set_active_sticker_packs` | `{"type":"set_active_sticker_packs","active_pack_ids":["3f2a…"]}` |
| Server → client | `sticker_recents` | `{"type":"sticker_recents","recents":[{"pack_id":"3f2a…","file":"0.webp","emoji":"😀"},{"pack_id":null,"file":null,"emoji":"🔥"}],"updated_at":1732800000000}` |
| Client → server | `set_sticker_recents` | `{"type":"set_sticker_recents","recents":[{"pack_id":"3f2a…","file":"0.webp","emoji":"😀"}],"updated_at":1732800000000}` |

**Snapshot.** `sticker_packs` is the hub's FULL custom-pack set,
metadata only, sent after every snapshot (last, after the chat
backgrounds) and live whenever a pack is installed, removed,
renamed, or reordered — on the phone or through a linked
device's write-back. `order` is the hub's pack display order
(pack ids, first first); a receiver adopts it unless its own
reorder is still pending, and an older hub that sends no
`order` leaves the receiver's local order alone.
`active_pack_ids` is the hub's active pack set (Free keeps 3
packs active, custom uploads counting; other packs stay
installed, visible dimmed with a PRO pill and inaccessible on
every device, never deleted — the user swaps which 3 are
active by deactivating one and activating another; Pro
activates all). A receiver adopts it unless its own active-set
change is still pending; an older hub that sends no
`active_pack_ids` leaves the receiver's local choice alone. A
linked device sends `set_active_sticker_packs` to change the
set; the hub drops unknown ids, enforces the Free cap, answers
`action_result` (`action: "set_active_sticker_packs"`), and
re-broadcasts the snapshot. `author` is omitted when the pack has none;
`created_at` is the install time on the phone in epoch millis;
each sticker carries its `size_bytes` and `sha256` (lowercase
hex) so a receiver can tell a missing or stale local copy from a
current one without fetching it. A sticker whose file no longer
reads on the phone is left out of its pack (the cover falls back
to the first readable sticker, and a pack left with none is left
out entirely) — advertising a file the hub cannot serve would
make the receiver re-request it on every snapshot. A pack
installed from a source link also carries that source, so any
linked device can send it on as one link message instead of a
pack file: `signal_pack_key` (the hex pack key; the pack `id`
is the Signal pack id) for a Signal pack, and
`telegram_set_name` (the case-sensitive sticker-set name,
`[A-Za-z0-9_]{1,64}`) for a Telegram pack, and
`relay_catalog_slug` (`[a-z0-9][a-z0-9-]{0,63}`) for a
Relay-hosted catalog pack, which sends on as one
`https://getrelaysms.com/stickers/<slug>` link. All three are
optional and additive — an older peer omits them and ignores
them when present, and an omission never erases a receiver's
stored source. A malformed `telegram_set_name` or
`relay_catalog_slug` is dropped by the receiver, never stored;
the pack still syncs and simply sends as a file from that
device (or by the unique-title catalog match). The same fields ride
`sticker_pack_upload`'s pack in the other direction. An empty
`packs` list is a real state (no custom packs on the phone), so
the frame always goes out; a failed read skips the frame instead
(an empty set would wrongly clear the receiver's packs) and the
next change or reconnect re-sends it.

**Merge rules (receiver).** The phone is the source of truth for
the packs it lists. A snapshot pack upserts as a phone pack,
unless the user removed it on the receiving device — the
removal is queued (tombstoned) so the next snapshot does not
resurrect it before it replays to the hub; once the snapshot
no longer lists it, the hub has confirmed and the tombstone
clears. A local phone pack absent from the snapshot was
removed on the phone (or through another linked device): it
leaves the receiver too, files included. A locally imported
pack whose id the snapshot lists with identical sticker
content (same file set, same SHA-256s) is adopted as a phone
pack — it is the same pack, already on the hub — keeping a
differing local title as a queued rename; the same id with
different content is a conflict: the local pack stays
untouched and local-only and is never announced while the
conflict stands, unless the user resolves it (below). A queued local rename keeps its title over
the snapshot's until the snapshot carries that title. Pack
ids and file names are single path components (non-empty,
≤ 128 chars, no `/` or `\`, never `.` / `..`, never
dot-leading) and sticker files carry a `webp` / `png` / `tgs`
extension — a receiver must refuse anything else before a
name touches its filesystem.

**Upload (linked device → hub).** A pack installed on a linked
device (imported, received, or installed from a link) is
announced with `sticker_pack_upload` — metadata only, a
claimed size + SHA-256 per sticker, each file ≤ 4 MB and the
pack ≤ 64 MB claimed in total. Only an authenticated linked
device may announce or write back; the frames sit behind the
same auth gate as every post-auth frame. The hub dedups on
the pack id: identical content already held answers
`sticker_pack_upload_result` `ok: true`, code
`already_present`, and the announcement's metadata (title,
author, cover, emoji order) still applies, so a rename made
before the first upload is not lost; the same id with
different content answers `ok: false`, code `conflict`, and
is never overwritten without the user's explicit choice
(below); a malformed announcement answers code
`invalid`. A new pack makes the hub pull every sticker file
with `sticker_pack_file_request` (server → client), answered
by `sticker_pack_file_chunk` / `sticker_pack_file_error`
(client → server) in the Round B shapes; the device serves
only packs it announced this session and only the exact
bytes it claimed. The hub assembles in offset order, verifies
size + SHA-256 per file against the announcement, installs
the pack (source RECEIVED; the install gate never applies),
answers `ok: true`, code `installed`, and the snapshot
collector re-broadcasts the pack to every linked device. A
gap, oversize assembly, digest mismatch, or file error aborts
with code `unreadable`. Everything is idempotent: a lost
result heals on reconnect by re-announcing (`already_present`),
and a re-announce mid-pull restarts the pull.

**Conflict resolution.** A conflict prompts the user once
on the device that uploaded (never repeated on reconnect;
the sticker-pack manage screen keeps a persistent entry
point). Keep both installs the local copy under a fresh id
and a disambiguated title (`Cats (2)`), which uploads as a
new pack while the phone's pack mirrors down into the freed
id. Keep the phone's pack discards the local copy without a
removal tombstone, so the phone's pack mirrors down and is
never removed from the hub. Replace the phone's pack queues
durably on the device and re-announces with
`"replace_existing":true` on the upload frame — the one
announcement the hub overwrites for, pulling and verifying
the files as usual and staging the swap so a failed write
leaves the hub's pack untouched; the re-broadcast snapshot
then carries the replacement to every linked device. An
older hub ignores `replace_existing` and answers `conflict`
again; the queued choice stays on the device and retries on
the next connect. Unresolved conflicts block nothing else.

**Rename / remove / reorder write-backs.** A linked device
renames with `rename_sticker_pack`, removes with
`remove_sticker_pack`, and reorders with
`reorder_sticker_packs`; the hub applies each to its store
and answers `action_result` with the action echoed (and
`pack_id` for rename/remove), and the re-broadcast snapshot
confirms it to every device. Removal is idempotent (an
already-gone pack answers `ok: true`); renaming a pack the
hub does not hold answers `ok: false`, code `unknown_pack`;
a reorder drops ids the hub does not hold and keeps unnamed
packs after the named ones in their current relative order.
Local edits land immediately and queue durably on the device
(pending rename / removal tombstone / pending order), then
replay on every (re)connect, snapshot, and local pack change
until the hub confirms them — so an offline edit syncs when
the device next reaches the phone. A reorder replays only
once no upload is in flight, so the hub's order can name the
newly uploaded packs. Removing a locally installed pack that
never uploaded is local-only: the hub never held it.

**File fetch.** After merging, the receiver requests each file
it is missing (or whose local SHA-256 differs from the
snapshot's) with one `sticker_pack_file_request` per file. The
phone verifies the pack exists and `file` is one of its stickers
— a linked device can only pull files the snapshot advertised —
and answers with `sticker_pack_file_chunk` frames (one per
64 KiB of raw bytes, base64url, sequential `offset`, the final
chunk carrying `sha256` + `size_bytes`; a file whose size is an
exact multiple of 64 KiB ends with one empty final chunk — the
`attachment_chunk` shape, keyed by pack + file) or one
`sticker_pack_file_error`. The receiver appends in offset order,
verifies size + digest on the final chunk before the file enters
its store, and discards the assembly on a gap or mismatch. The
phone refuses to stream a file over 4 MB (a pack sticker is
capped at 300 KB at import — a guard against a corrupt pack dir,
not a limit anyone should hit) and serves requests concurrently,
chunks interleaving on the wire. There is no resume: a dropped
request or a discarded assembly heals on the next snapshot,
which re-requests whatever is still missing.

`sticker_pack_file_error` codes: `unknown_sticker_file` (no such
pack, or the file is not one of its stickers — an unsafe name
answers the same way, so pack contents can't be probed beyond
the snapshot), `sticker_file_unreadable` (the pack lists the
file, but its bytes don't read), `sticker_file_too_large` (over
the 4 MB cap), `internal` (anything else; the message stays
generic, never a stack trace). The receiver keeps the sticker's
placeholder and does nothing user-facing.

**Pack-sticker send.** A pack sticker sent from a linked device
is an upload entry carrying the markers next to its
`upload_index`: `{"upload_index":0,"mime_type":"image/png",
"file_name":"sticker-0.png","width":512,"height":512,
"sticker_emoji":"😀","sticker_pack_id":"3f2a…",
"sticker_file":"0.webp"}`. The bytes upload through the Slice 4
staging exactly like a photo (280 KB cap included). The phone
then applies its sticker send plan itself: on a plain MMS thread
the first frame goes as PNG (animated WebP, APNG and Telegram
`.tgs` included — the desktop already renders a plain WebP /
`.tgs` to PNG before upload, but sends a plain APNG as-is, so
the phone's plan is what makes every shape correct); on an
encrypted thread the ORIGINAL file goes untouched — `image/webp`,
`image/png` (APNG animation included) or `application/x-tgsticker`
with its `sticker-*.tgs` name — through the E2E media path. When
the markers resolve to a pack the phone itself holds, the phone
sends from its own pack file (the original, even when the
desktop uploaded a first-frame PNG); a desktop-local pack the
phone never held falls back to the uploaded bytes. A sticker over
the 280 KB MMS cap is refused (`message_failed` `send_failed`),
never JPEG-compressed — transparency is the point. The staged
upload must exist either way: a missing staging file is
`upload_expired`, exactly like a photo.

**Recently used row.** `sticker_recents` is the hub's full
Recently used sticker row (at most 16 entries, most recent
first; a built-in sticker is its emoji alone with
`pack_id`/`file` null, a pack sticker is pack + file + emoji),
sent after every snapshot (right after `sticker_packs`) and
live on any change, with `updated_at`, the row's last-write
marker. Last write wins, like the maps provider: a receiver
applies a frame whose marker is newer than its own, the hub
wins a tie (a list written before recents synced carries
marker 0, so the phone's row lands on tablet/desktop at first
sync), and a receiver holding a newer list — recorded there
while offline — pushes it back with `set_sticker_recents`. A
linked device sends `set_sticker_recents` after a local
send/clear; the hub applies it only when its marker is newer
than the hub's, answers `action_result`
(`action: "set_sticker_recents"`, code `stale` when refused),
and re-broadcasts `sticker_recents` to every linked device.
An empty list is a real state (cleared). Emoji and GIF recents
do not sync. An older hub never sends `sticker_recents` and
answers `set_sticker_recents` as an unknown type; the row
stays local, exactly as before.

Desktop note: the `SYNC_MESSAGE_TYPES` allowlist in
`channel.rs` must include `sticker_packs`,
`sticker_pack_file_chunk`, `sticker_pack_file_error`,
`sticker_pack_file_request` (the hub's upload pull),
`sticker_pack_upload_result` and `sticker_recents` — a
missing type is silently dropped. The client→server pack
frames travel through the desktop's own
`send_sticker_pack_frame` command (type-checked in Rust),
not the allowlist.

## Disappearing messages sync (protocol version 1)

The conversation's disappearing-messages timer syncs like the
chat colour: one optional field on CONVERSATION plus one
write-back frame, in the same envelope; the protocol version
stays 1.

- Phone → clients: the optional `disappearing_timer_ms` field
  on CONVERSATION — the hub conversation's current timer in
  milliseconds (one of 30000, 60000, 300000, 1800000, 3600000,
  21600000, 43200000, 86400000, 604800000, 2419200000), or
  `0` / absent when the timer is off. Like `encrypted` it
  defaults away: the hub omits it while off, so a frame from
  an older hub still parses on a new client (absent reads as
  off) and a new frame still parses on an older client
  (unknown keys are ignored). The hub populates it from the
  conversation row on every snapshot, and a timer change —
  picked on the phone, received from the peer, or applied
  from a linked device's write-back below — re-emits the row,
  so every session gets a `conversation_updated` carrying the
  new value. That push, not the write-back's ack, is what
  converges the other linked devices.
- Clients → phone: the `set_disappearing_timer` frame —
  `{"type":"set_disappearing_timer","conversation_id":"123","timer_ms":3600000}`
  — `timer_ms` is the picked duration in milliseconds, `0`
  for off. The hub runs the phone UI's own path: in an
  encrypted conversation the change dispatches to the peer
  (every member, for a group) as one SMS segment each and
  the hub timer moves only when every dispatch was accepted;
  in a not-encrypted conversation the timer is local-only on
  the hub (the picking device shows the not-encrypted warning
  before turning a timer on, exactly as the phone does —
  turning off never warns). Answered with `action_result`
  (`action: "set_disappearing_timer"`, the conversation id
  echoed), like `set_muted`: `ok: true` when applied,
  `ok: false` with a `code` and a user-facing `message` on
  refusal — `peer_not_capable` when the peer (or a group
  member) has not updated Relay yet and cannot receive the
  change (nothing changed anywhere), `send_failed` when a
  dispatch was refused (nothing changed on the hub),
  `invalid_request` for a `timer_ms` outside the offered
  durations (and `0`), `unknown_conversation` for a gone or
  vault conversation. The sender toasts the `message` and
  keeps showing the last hub-confirmed timer — do not apply
  the pick locally first, the hub's `conversation_updated`
  is the confirmation. `set_disappearing_timer` before auth
  is a protocol violation, like every write-back. An older
  hub answers it as an unknown type; the timer then simply
  does not change from that device.

Expiry itself stays on the hub: a linked device displays the
timer but never expires its mirrored copies from it — the
hub's purge deletions sync back as the usual
`message_deleted` frames.

## Direct-connection state sync (protocol version 1)

The hub phone owns the direct (WebRTC extras) channel to each
encrypted 1:1 peer; linked devices mirror its state so their
composer placeholder ("Relay direct" while connected) and
Details direct-connection row match the phone. Same envelope;
the protocol version stays 1, and every addition is additive.

- Phone → clients: one `direct_state` frame per known
  encrypted 1:1 peer —
  `{"type":"direct_state","conversation_id":"123","address":"+33612345678","state":"reconnecting","retry_after_seconds":240,"direct_enabled":true}`
  — in the snapshot after every sync (right after
  `presence_snapshot`; the snapshot is the full known set, so
  a receiver replaces its map with it) and live whenever a
  peer's state changes. Groups and non-Relay peers never get
  a frame. `state` is `connected`, `connecting`,
  `not_connected`, or `reconnecting` (no channel, automatic
  reconnect spacing still running); a receiver that does not
  know a future state value ignores the frame.
  `retry_after_seconds` is always present, a whole-second
  count (rounded up) until the next automatic attempt is
  due while `reconnecting`, `null` otherwise — counted from
  the receiver's receipt time, never an absolute hub clock.
  `direct_enabled` mirrors the hub's "Send extras directly
  phone-to-phone" toggle: turning it off, or a peer leaving
  the encrypted 1:1 set, is answered with a `not_connected`
  frame carrying `direct_enabled: false`, so the receiver
  hides the row and clears any stale connected state instead
  of keeping the last frame it saw. A Vault conversation's
  frame goes only to sessions that declared
  `supports_vault_conversations`, like `presence`. An older
  client parses the frame as an unknown type and ignores it,
  connection kept.
- Clients → phone: the `direct_retry` frame —
  `{"type":"direct_retry","conversation_id":"123","address":"+33612345678"}`
  — a linked device's manual Retry connection tap. The hub
  runs the same manual retry path as its own Details button:
  one offer at most, the 30-second manual floor and every
  other guard (direct off, carrier-safe mode, blocked peer,
  peer without declared support, already
  connecting/connected) still apply. Answered with
  `action_result` (`action: "direct_retry"`, the conversation
  id and address echoed): `ok: true` when the request was
  handed to that path — the resulting state follows as
  `direct_state` frames, and a guard refusal inside the path
  reads as the state simply not moving, exactly as on the
  phone — `ok: false` with a `code` and a user-facing
  `message` on refusal: `unknown_conversation` (no such
  conversation, a Vault conversation for a non-declaring
  session, or the address is not that conversation's peer),
  `not_one_to_one` (a group), `not_encrypted` (the peer is
  not an encrypted Relay contact yet), `invalid_address`, or
  `invalid_request` (direct turned off on the phone, or
  carrier-safe mode on). `direct_retry` before auth is a
  protocol violation, like every write-back. An older hub
  answers it with `error` (unknown message type) and keeps
  the connection; the retry simply does not happen from that
  device, and no `direct_state` frames ever arrive, so the
  row stays hidden there.

## Vault conversation sync (protocol version 1)

Vault conversations sync to linked devices that can hold them
behind a Vault PIN gate, manageable there (open, read, send,
move in and out) like Vault notes. Same envelope; the protocol
version stays 1, and every addition is additive.

- **The declaration.** `sync_request` gains the optional
  `supports_vault_conversations` boolean. The hub reads it from
  every `sync_request` and treats the session as non-declaring
  until the first one lands (the live collectors start at auth
  and must never push Vault content to an undeclared client).
  The tablet client always sends `true`.
- **A non-declaring session** gets exactly the pre-Vault-sync
  behavior: Vault conversations are excluded from the snapshot,
  the message stream and pages, live updates, message-state
  updates, totals and the cursor; their scheduled bodies, chat
  backgrounds, category assignments, presence entries and
  deletion tombstones are withheld; broadcasts naming a Vault
  conversation (typing, presence, scheduled-new, background,
  message edit/delete) reach declaring sessions only; and any
  frame addressing a Vault conversation or message answers the
  unknown answer (`unknown_conversation` /
  `unknown_attachment`), so the Vault cannot be probed. If
  every conversation is in the Vault, the session gets the
  mirror-empty answer. `set_vault` move-in (below) still works
  from such a session — and the conversation then disappears
  for it through the normal diff (`conversation_deleted`).
- **A declaring session** receives Vault conversations flagged
  `in_vault: true` (the field is omitted while `false`), their
  messages in the stream, delta and pages, live
  `conversation_updated` / `message_new` / `message_updated`
  frames, attachment fetches, and may address them in every
  action (send, schedule, mark read, react, edit/delete, chat
  color/background, disappearing timer, categories, …). Totals
  and the cursor include Vault messages. The receiver MUST
  file them behind its Vault PIN gate: main list and search
  exclude them, notifications stay masked, and scheduled
  entries for them stay masked while its Vault is locked. The
  phone's own Vault-session state plays no part — the linked
  device's PIN gate is the second factor.
- **Presence, typing and read-receipt signals stay closed for
  Vault threads**, exactly as on the phone: a declaring device
  can read and send in a Vault conversation, but no presence /
  typing / read-receipt packet leaves the hub for it.
- **Move in and out.** `set_vault`
  (`{"type":"set_vault","conversation_id":"123","value":true}`)
  works in both directions, answered with `action_result`
  (`action: "set_vault"`, the conversation id echoed).
  Move-in runs the phone UI's guarded path (Pro, app-lock and
  panic-decoy checks; a group's members' 1:1 conversations move
  with the group; the system shortcut is removed) and is
  available to any session. Move-out is declaring-only and
  follows the phone's move-out rules — no Pro check (moving out
  is always allowed; a downgrade keeps the data), app-lock and
  panic-decoy guards still apply, group members move out with
  the group — except the phone's Vault-session unlock, which
  the linked device's own PIN gate replaces. Refusals carry
  `pro_required` (move-in on a Free hub), `locked` (Relay
  locked or in panic-decoy on the phone) or `internal`, with a
  user-facing `message`; nothing changed on the hub. An unknown
  id answers `unknown_conversation`; already being in the
  requested state answers idempotent `ok: true` (like
  `set_pin` / `set_note_vault`) — except that a non-declaring
  session addressing an already-Vault conversation still gets
  `unknown_conversation`, so the idempotence cannot probe the
  Vault. On success, declaring sessions receive
  `conversation_updated` with the new placement; a
  non-declaring session sees a move-in as `conversation_deleted`
  and a move-out as a fresh `conversation_updated` without the
  flag. `set_vault` before auth is a protocol violation, like
  every write-back. An older hub answers it as an unknown type;
  the conversation then simply does not move from that device.

## VPN / tunnel (protocol version 1)

When the user runs a VPN tunnel on the phone (WireGuard to their
home router, for example), a linked device that dials the phone's
LAN address never connects: the phone's replies route via the
tunnel with the tunnel address as their source, so the desktop's
TCP stack drops the SYN-ACK (it expects an answer from the LAN
address it dialed). The fix is to dial the phone's tunnel address
instead — the reply then carries the address the desktop dialed,
and the connection establishes. The phone is the server either
way (it listens on 0.0.0.0:47831, tunnel interface included); only
the address the desktop dials changes. No protocol bump: every
addition is additive, and old clients ignore the new fields.

The phone learns its tunnel address from `ConnectivityManager`
(`VpnAddressProvider`): the IPv4 address of the VPN network that
IS the phone's active (default) network — first non-loopback,
non-link-local IPv4 from its link addresses, with a `tun`/`wg`
interface-name fallback if the `ConnectivityManager` read fails.
IPv4 only. Absent (null) means "no tunnel path right now" —
tunnel down, tunnel not the default route, or IPv6-only tunnel —
and the feature degrades to LAN-only. The tunnel IP is never
shown in the phone's UI: it is learned and used internally only.

| Direction | Message | Shape |
|---|---|---|
| mDNS TXT | (advertisement) | `tip=10.6.0.2` (present only while a tunnel is up) |
| Server → client | `sync_started` (extended) | `{"type":"sync_started","mode":"full","total_conversations":87,"total_messages":12340,"cursor_message_id":"98765","hub_is_default_sms":true,"hub_tunnel_ip":"10.6.0.2"}` |
| Server → client | `hub_status` (extended) | `{"type":"hub_status","is_default_sms":true,"tunnel_ip":"10.6.0.2"}` |

Three channels carry the address, each with a distinct role:

- **mDNS TXT `tip`** (primary, at home): the phone advertises its
  tunnel address in the discovery record, so a scan returns it
  alongside the LAN address. NSD TXT records are fixed at
  registration, so a tunnel change re-registers the service
  (`MdnsAdvertiser.restart`) — a sub-second window in which the
  phone is not advertised.
- **`sync_started.hub_tunnel_ip`**: the desktop learns the current
  tunnel address on every sync start, i.e. on every connect.
  Built in `SyncEngine` from the `SyncMessageSource.tunnelIp()`
  seam.
- **`hub_status.tunnel_ip`**: pushed on change mid-session, exactly
  like the default-SMS flag — so a desktop connected on the LAN
  learns the tunnel address when the tunnel comes up, and can
  reach the phone later when remote.

Change detection mirrors the default-SMS pattern: a
`ConnectivityManager.NetworkCallback` filtered to `TRANSPORT_VPN`,
registered in `SyncService` while the server runs, fires on tunnel
up/down and calls `SyncServer.refreshTunnelAdvertisement()`; the
30 s watchdog tick calls it too, as a safety net. On change only,
the server re-advertises mDNS and pushes `hub_status` with the new
value. Absent on the wire means "no tunnel right now"; the desktop
does NOT delete its stored tunnel address on absent (the tunnel IP
is static per tunnel config — the tunnel may come back with the
same address).

The tunnel address is an RFC1918 address: useless without the
tunnel keys, the router's forwarding, and Relay's own pairing +
Ed25519 auth. It is visible to anyone on the LAN the phone is on
(the TXT record) — it reveals that a VPN exists and its subnet,
nothing more. The address never reaches the log (only whether one
is present). Needs `ACCESS_NETWORK_STATE` (normal-level, granted
at install) — declared explicitly in the manifest, reviewed in
PERMISSIONS.md.

Router requirement (setup, not Relay): the home router must
forward packets between the LAN subnet and the tunnel subnet, in
both directions — otherwise the tunnel dial fails the same way the
LAN dial fails today. The check, from the desktop: `ping
<tunnel-ip>` (the address is in the tunnel app, since Relay never
shows it). If it answers, the path works; if not, the router is
not forwarding.

Dial order is the same on the desktop and on an Android client
(tablet): fresh discovery dials the tunnel first iff the TXT
record carries a `tip`, else LAN only; with no fresh info the
last-known store dials last-working first, then the other known
address. Attempts are sequential, never a race (one device, one
session), 8 s per attempt. A hub refusal (`unknown_device`,
`bad_signature`, `revoked`, `protocol`, a hub error during auth,
or a changed TLS certificate) stops the walk — the phone answered,
so another address would refuse identically; a path failure
(timeout, refused, dropped) tries the next candidate. When every
candidate fails, the error names each attempted address with its
kind and outcome, plus the router hint (ping the tunnel IP) and
the per-app exclusion workaround, failure-only. The reconnect loop
re-scans mDNS after 2 consecutive failed rounds and switches to a
fresh target for the same hub id — a new address, or a tunnel
address that appeared at the same address. No VPN UI on either
client: the status just says Connected, and the winning kind stays
internal (logs + the last-working record).

## Key storage (phone)

Linked-device records in the app's store: device id, kind, display name,
public key (base64url), linked time, last seen. TLS certificate and key in
app-private storage / the AndroidKeyStore.

## Slice 1 scope boundary

Slice 1 carried no message content, contacts, or notifications — Slice
2 (above) adds the sync message types in the same envelope, Slice 3
adds sending from the desktop plus desktop→phone write-back (marking
read on the phone, pin/archive/mute, reactions, pinned message),
Slice 4 adds attachment bytes (download + upload + media sends),
Phase 2 adds scheduled messages from the desktop, and Slice 5 adds
contact sync (names + avatars, snapshot + live delta), and create
conversation adds starting a conversation from the desktop, and round 3
adds setting a contact's photo from the desktop, and live calls add
call signaling (incoming-call + call-state frames) and dialing from
the desktop, and round 57 adds the maps-provider sync (last-write-wins,
first sync phone-wins), all in the same envelope; the protocol version stays 1
until a breaking change needs it. Still out of scope: deleting from
the desktop.

## Glue points (Android)

The sync layer is kept separable from the rest of the Android app, so
it survives if the app's base is ever swapped out. Everything in
`com.relay.sms.sync` — protocol, crypto, QR payload format,
transport, discovery, the linked-device store, the TLS identity —
imports no app code outside that package. The ONLY coupling is this
thin, explicit glue:

1. **The foreground service wrapper** (`sync/SyncService.kt`): an
   Android `Service` that hosts `SyncServer`, owns its notification
   channel and strings, and is started/stopped by `MainApplication`
   (toggle observer) and `BootReceiver` (boot restart).
2. **The Settings navigation entry** (`ui/navigation/Routes.kt`,
   `ui/AppRoot.kt`, `ui/screens/settings/SettingsScreen.kt`): one
   route, one destination, one row.
3. **The Linked devices screen** (`ui/screens/linkeddevices/`): the
   ViewModel talks only to `LinkedDeviceStore` and `SyncServer`; the
   screen reuses the app's theme and shared settings components
   (`RelaySettingsGroup`, `RelaySwitchRow`, …) — the one visual
   dependency. The screen also owns the runtime permission prompts
   the sync layer cannot show itself (WRITE_CONTACTS for contact
   photos; READ_CALL_LOG + CALL_PHONE + ANSWER_PHONE_CALLS for live calls) — the
   background service has no Activity to ask from.
4. **The message-store seam** (`sync/SyncMessageSource.kt`):
   the interface the sync engine calls, plus the wire DTOs
   (`SyncedConversation` / `SyncedMessage` / `SyncedAttachment` /
   `SyncedContact`). The implementation
   (`system/sync/RepositorySyncMessageSource.kt`) lives outside the
   sync package — it is the one file that knows both the wire DTOs
   and the app's repositories — and is bound in Hilt
   (`di/RepositoryModule.kt`) and injected into `SyncServer`, which
   hands it to one `SyncEngine` per session. The sync package
   still imports no app code; a future port re-implements this one
   interface. (Built in Slice 2; listed as "future glue" in
   Slice 1. Slice 5 extends the seam with the contact surface —
   `contacts()` / `openAvatar()` / `contactsReadiness()` — and
   `MainApplication` registers the contacts ContentObserver, which
   lives outside the sync package for exactly this reason.)
5. **The live-calls Hilt bindings** (`di/SyncCallsModule.kt`): the
   observer and dialer implementations live inside the sync package
   (`sync/calls/`, Android-framework imports only, no app code) and
   are bound to their interfaces here, the same shape as the
   wakelock binding — so a future port re-binds two interfaces and
   lifts the package as-is.

6. **The sticker-pack seam** (`sync/StickerPackSyncSource.kt`,
   Sticker Round B): the interface the pack engine calls; the
   implementation (`system/sync/RepositoryStickerPackSyncSource.kt`)
   maps the installed packs + pack files to the wire DTOs and is
   bound and injected the same way as point 4. The pack-sticker
   send plan the glue applies lives with the stickers feature
   (`stickers/CustomStickerSend.kt`), outside the sync package.

A future port re-wires those points and lifts the `sync` package
as-is.
