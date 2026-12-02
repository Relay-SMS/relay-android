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
 */
enum class E2ePayloadType {
    TEXT,
    REACTION,
    MEDIA_KEY,
    SENDER_KEY,
    GROUP_KEY_REQUEST,
    MEDIA_KEY_REQUEST,
    TEXT_REPLY,
}
