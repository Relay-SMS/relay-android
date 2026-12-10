/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.mms

/**
 * The avatar-MMS part shape: one `application/octet-stream` part
 * named `relay-avatar-<hash>-<updatedAtMs>.bin`, carrying the
 * whole profile thumbnail in a single MMS. The hash is the
 * profile packet's avatar hash (16 lowercase hex); the stamp is
 * that profile's write time, so the receiver can match the part
 * to its profile record — or buffer it briefly when the profile
 * packet has not landed yet — and a superseded avatar can never
 * overwrite a newer one. Octet-stream, not image/jpeg, so a
 * carrier gateway does not transcode/resize the thumbnail and
 * break its hash. Lives in `:data` beside [RelayMediaFilename]:
 * the MMS receive and import paths need the shape test and
 * `:data` cannot see `:app`'s profile code.
 */
object RelayAvatarFilename {

    /** Parsed avatar part identity: profile stamp + avatar hash. */
    data class Parsed(val avatarHashHex: String, val updatedAtMs: Long)

    private val PATTERN = Regex("^relay-avatar-([0-9a-f]{16})-(\\d{1,19})\\.bin$")

    /** The part filename for one profile avatar (the sender's naming). */
    fun fileNameFor(avatarHashHex: String, updatedAtMs: Long): String =
        "relay-avatar-$avatarHashHex-$updatedAtMs.bin"

    /** Strict parse; null when [fileName] is not an avatar part name. */
    fun parse(fileName: String?): Parsed? {
        if (fileName == null) return null
        val match = PATTERN.matchEntire(fileName) ?: return null
        val stamp = match.groupValues[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
        return Parsed(match.groupValues[1], stamp)
    }

    /**
     * Whether a part is an avatar-MMS part: opaque MIME *and*
     * the relay-avatar filename, both (MIME case-insensitive,
     * filename strict), like [RelayMediaFilename.isEncryptedPart].
     */
    fun isAvatarPart(mime: String?, fileName: String?): Boolean =
        mime.equals("application/octet-stream", ignoreCase = true) &&
            parse(fileName) != null
}
