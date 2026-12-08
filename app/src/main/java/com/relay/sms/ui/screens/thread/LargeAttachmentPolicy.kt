/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

/**
 * Kristin 2026-12-08 — a picked file over [WARN_BYTES] is no
 * longer refused at the picker: the thread warns that it may
 * take a while or fail (Cancel / Proceed), then the existing
 * pipeline compresses photos and transcodes videos down to the
 * HD/carrier caps as before. The copy into the outgoing cache
 * is streamed and bounded, never loaded whole, and photo decode
 * is bounds-sampled, so a large source is disk + time, not heap.
 *
 * One absolute ceiling stays: [CEILING_BYTES]. Past it the copy
 * itself (and a transcode of that size) can fill the device
 * cache for a file that still has to shrink to ~14 MB, so the
 * picker refuses with its own message instead of warning.
 */
internal object LargeAttachmentPolicy {

    /** Over this, warn before staging (64 MiB). */
    const val WARN_BYTES: Long = 64L * 1024 * 1024

    /** Over this, refuse outright (512 MiB safety ceiling). */
    const val CEILING_BYTES: Long = 512L * 1024 * 1024

    enum class Decision { Proceed, Warn, RefuseTooLarge }

    /**
     * The verdict for a declared (or already-copied) size.
     * A null/unknown size proceeds: the streaming copy is
     * bounded by [CEILING_BYTES], and the caller re-checks the
     * copied length against [WARN_BYTES] before staging, so an
     * undeclared large file still warns before it can send.
     */
    fun decision(sizeBytes: Long?): Decision = when {
        sizeBytes == null -> Decision.Proceed
        sizeBytes > CEILING_BYTES -> Decision.RefuseTooLarge
        sizeBytes > WARN_BYTES -> Decision.Warn
        else -> Decision.Proceed
    }
}
