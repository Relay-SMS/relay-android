/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.mms

/**
 * Chunked Relay-to-Relay transfers (HD photo/video, oversize
 * sticker, sticker-pack zip) travel as numbered chunk attachments
 * whose wire names are minted by the data layer
 * (`relay-media-<id>-<i>-of-<n>.<ext>.part`,
 * `relay-sticker-<id>-<i>-of-<n>.<ext>.part`,
 * `relay-sticker-pack-<id>-<i>-of-<n>.zippart`).
 *
 * A chunk is only ever offered in an encrypted thread, so a chunk
 * must NEVER dispatch plain: if encryption cannot happen (peer not
 * media-capable, encryption failure, a path with no gate), the send
 * refuses visibly instead of leaking the plaintext chunk. Normal
 * media keeps its plain/fallback behavior — this recognition is
 * scoped to the chunk names only. The encrypted-media part name
 * (`relay-media-<id>.bin`) is deliberately NOT a chunk name.
 */
private val CHUNKED_TRANSFER_NAME = Regex(
    """relay-(?:media|sticker)-[0-9a-fA-F]{16,64}-\d{1,3}-of-\d{1,3}\.[a-z0-9]{3,4}\.part""" +
        """|relay-sticker-pack-[0-9a-fA-F]{16,64}-\d{1,3}-of-\d{1,3}\.zippart""",
)

/**
 * Refusal message for a chunk that cannot go out encrypted. The UI
 * maps this exact message to a localized "couldn't encrypt, try
 * again" snackbar; other callers surface it as a send failure.
 */
const val CHUNK_ENCRYPTION_REFUSED: String =
    "chunked transfer refused: could not send encrypted"

/** True when [name] is a chunked-transfer chunk wire name. */
fun isChunkedTransferName(name: String?): Boolean =
    name != null && CHUNKED_TRANSFER_NAME.matches(name.trim())
