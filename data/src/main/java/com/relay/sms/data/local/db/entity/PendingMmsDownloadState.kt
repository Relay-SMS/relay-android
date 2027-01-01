/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

/**
 * Schema v61 — where a persisted MMS download stands. Stored BY NAME in
 * `pending_mms_downloads.state`: add entries, never rename them. An unknown
 * name — a row from a future build — reads as [FAILED] instead of crashing
 * the read (the row then offers a manual retry until its expiry, which is
 * the safest reading of a state we do not understand).
 */
enum class PendingMmsDownloadState {
    /** Registered, or a failed attempt is waiting for its retry. */
    PENDING,

    /** A download attempt is in flight right now. */
    DOWNLOADING,

    /** The last attempt failed and no automatic retry is left. */
    FAILED,

    /** Past the carrier expiry; the row is deleted as it is marked. */
    EXPIRED,

    /** Downloaded; the row is deleted as it is marked. */
    DONE,
}
