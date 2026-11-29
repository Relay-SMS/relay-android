/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The 1:1 media-key request message (round 67) — the FIXED
 * contract between the requester (a receiver whose relay-media
 * part has no key) and the responder (the sender, which retained
 * the key at send time). Do not change the JSON shape without
 * changing both halves.
 *
 * A keyless part cannot decrypt, and a re-probe does not re-send
 * the media key — so the receiver asks for the key itself, over
 * the pairwise vodozemac session, as ONE ordinary encrypted text
 * message (payload type `0x09` MEDIA_KEY_REQUEST — see
 * [E2eWireFormat.PayloadType]), exactly like the round-49 group
 * key request:
 *
 *     {"v":1,"id":"<16 hex file id>"}
 *
 * - [FILE_ID] is the relay-media part's file id (the `id` in
 *   [E2eMediaKeyMessage.MediaKey], the stem of
 *   `relay-media-<id>.bin`): the responder looks its retained
 *   key up by it and re-sends the SAME key (same id) via
 *   [E2eSendManager.sendMediaKey] — re-encrypting would mint a
 *   new id that does not match the part already on the receiver.
 * - The request carries no key material and no message content:
 *   it arrives decrypted under the pairwise session, so only
 *   the peer holding the session could have sent it, and the
 *   responder answers only when it holds a retained key for
 *   that id (an unknown id is ignored).
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 * [decode] never throws: anything malformed returns null, and
 * the responder drops it silently (a malformed request is not
 * a message).
 */
object E2eMediaKeyRequestMessage {

    /** JSON format version — the only version that exists. */
    const val FORMAT_VERSION: Int = 1

    private val json = Json { ignoreUnknownKeys = true }

    /** Encode a key request for one file id as its JSON wire form. */
    fun encode(fileId: String): String {
        return json.encodeToString(
            MediaKeyRequestJson.serializer(),
            MediaKeyRequestJson(v = FORMAT_VERSION, id = fileId),
        )
    }

    /**
     * Decode a key request's JSON plaintext: the file id, or null
     * for anything malformed (bad JSON, an unknown version, a
     * non-hex file id). Never throws on input.
     */
    fun decode(text: String): String? {
        val parsed = runCatching {
            json.decodeFromString(MediaKeyRequestJson.serializer(), text)
        }.getOrNull() ?: return null
        if (parsed.v != FORMAT_VERSION) return null
        return parsed.id.takeIf(E2eMediaKeyMessage::isValidFileId)
    }

    /** The key-request JSON wire shape: `v`, `id`. */
    @Serializable
    private data class MediaKeyRequestJson(
        val v: Int,
        val id: String,
    )
}
