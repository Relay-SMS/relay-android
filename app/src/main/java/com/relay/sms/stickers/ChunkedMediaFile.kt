/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import java.io.File

/**
 * Writes [bytes] to [out] atomically (unique temp file + rename),
 * never replacing a file that is already there. A transfer's
 * reassembled/preview file is immutable once written, and an
 * external viewer (Google Photos) may be reading it: replacing
 * or truncating it underneath the viewer makes the displayed
 * image flash/reload (Kristin 2026-12-05 — first open flashed,
 * repeat open did not). Concurrent writers (bubble, stack,
 * gallery) also raced on one shared `.tmp` name and the loser
 * fell back to an in-place overwrite; a unique temp name plus
 * keep-existing removes both churn paths.
 */
internal fun writeChunkedMediaAtomically(out: File, bytes: ByteArray) {
    if (out.exists() && out.length() > 0L) return
    val tmp = File(
        out.parentFile,
        "${out.name}.${java.util.UUID.randomUUID()}.tmp",
    )
    try {
        tmp.outputStream().use { it.write(bytes) }
        if (out.exists() && out.length() > 0L) return
        if (!tmp.renameTo(out) && !out.exists()) {
            tmp.copyTo(out, overwrite = false)
        }
    } finally {
        runCatching { tmp.delete() }
    }
}
