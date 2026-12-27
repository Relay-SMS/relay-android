/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

/**
 * The kind of content inside an encrypted payload (design §3.2), at the
 * domain level. Mirrors the wire payload type without letting `:domain`
 * depend on `:app`: the send gate carries it from the use cases to the
 * send manager, which maps it onto the wire byte.
 *
 * - [TEXT] — an ordinary message.
 * - [REACTION] — the formatted reaction body (the tapback string a plain
 *   reaction SMS would have contained), encrypted so a reaction does not
 *   leak as plain SMS. The receiver decrypts and folds it onto its
 *   target exactly like a plain tapback — no new message row.
 * - [MEDIA_KEY] — round 48: a media key message (the per-file AES key +
 *   metadata for one encrypted MMS attachment, as JSON). Only ever
 *   sent to a media-capable peer — an old build would turn the
 *   unknown wire type into an undecryptable placeholder.
 * - [SENDER_KEY] — round 49: a sender-key distribution (one member's
 *   per-group AES key + the member list, as JSON), sent 1:1 over the
 *   pairwise session to a group-capable peer. Never a message row.
 * - [GROUP_KEY_REQUEST] — round 49: a key request (the group id, as
 *   JSON), sent 1:1 over the pairwise session when a group message
 *   arrives under an unknown key. Never a message row.
 * - [MEDIA_KEY_REQUEST] — round 67: a 1:1 media-key request (one
 *   file id, as JSON), sent 1:1 over the pairwise session when a
 *   relay-media part has no key. Never a message row.
 * - [TEXT_REPLY] — item 7 (incoming replies as quotes): an
 *   ordinary 1:1 text that replies to another message. The
 *   plaintext is the [com.relay.sms.domain.reply.E2eReplyEnvelope]
 *   JSON (snapshot + reply body), never the raw body: the receiver
 *   renders the quote from the snapshot and resolves it to a local
 *   row when the target is found. A group reply maps to the
 *   `GROUP_TEXT_REPLY` wire type instead (see the group send
 *   gate) — there is no `GROUP_TEXT_REPLY` value here because the
 *   domain type names the CONTENT, and the group/1:1 split is a
 *   wire concern.
 * - [CHUNK_REQUEST] — chunk recovery: a 1:1 missing-chunk
 *   request (the transfer id + missing indices, as JSON), sent
 *   1:1 over the pairwise session when a chunked transfer
 *   stalls, and only to a peer that declared chunk-recovery
 *   capability. Never a message row.
 * - [IDENTIFIED_TEXT] / [GROUP_IDENTIFIED_TEXT] — edit/delete
 *   (capability flags bit 4): an ordinary text carrying a stable
 *   UUID envelope ([E2eMessageMutationCodec]) so a later edit or
 *   delete can name it. Only ever sent when the peer (1:1) or
 *   EVERY member (group) declared edit/delete capability — an
 *   old build gets the legacy [TEXT] payload and never an
 *   unknown type. A reply to a capable peer stays [TEXT_REPLY]
 *   and carries the UUID in the reply envelope instead.
 * - [DISAPPEARING_SETTING] / [GROUP_DISAPPEARING_SETTING] —
 *   a disappearing-messages timer change
 *   ([DisappearingSettingCodec]), capability flags2 bit 7:
 *   1:1 over the pairwise session, group under the sender
 *   key fanned out per member. Only ever sent when the peer
 *   (1:1) or EVERY member (group) declared bit 7 — an old
 *   build's timer never syncs and it never receives the
 *   unknown type. Never a message row of its own.
 * - [WEBRTC_SIGNAL] — direct-extras signaling (capability
 *   flags3 bit 0): one compact offer/answer for the 1:1
 *   typing/presence/read data channel, encrypted so candidate
 *   IP addresses never travel in clear SMS. Only ever sent to
 *   a peer that declared flags3 bit 0. Never a message row.
 * - [MESSAGE_EDIT] / [MESSAGE_DELETE] /
 *   [GROUP_MESSAGE_EDIT] / [GROUP_MESSAGE_DELETE] — one
 *   edit/delete mutation naming an identified message by UUID
 *   and revision. Same capability gate as the identified text:
 *   never sent to a peer that did not declare bit 4. Never a
 *   message row of their own.
 */
enum class E2ePayloadType {
    TEXT,
    REACTION,
    MEDIA_KEY,
    SENDER_KEY,
    GROUP_KEY_REQUEST,
    MEDIA_KEY_REQUEST,
    TEXT_REPLY,
    CHUNK_REQUEST,
    IDENTIFIED_TEXT,
    GROUP_IDENTIFIED_TEXT,
    MESSAGE_EDIT,
    MESSAGE_DELETE,
    GROUP_MESSAGE_EDIT,
    GROUP_MESSAGE_DELETE,
    GROUP_LEAVE,
    DISAPPEARING_SETTING,
    GROUP_DISAPPEARING_SETTING,
    WEBRTC_SIGNAL,
}
