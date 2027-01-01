/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Schema v61 — one incoming MMS whose body still has to be fetched from the
 * carrier MMSC, persisted BEFORE the first download attempt so a failed
 * download can be retried (automatically, then by hand) instead of being
 * lost with the WAP-push notification that announced it.
 *
 * [contentLocation] is the carrier URL from the `m-notification.ind`; it can
 * carry a session token, so it lives only in this SQLCipher-backed table,
 * is never logged, and the row is deleted on success or expiry. The
 * [dedupeKey] is a hash (transaction id + SIM, or the content location when
 * the carrier sent no transaction id) so a repeated WAP push for the same
 * MMS finds this row instead of starting a second download.
 *
 * Deliberately no foreign key to `conversations`: until the body is
 * downloaded the group members are unknown, so the thread this MMS belongs
 * to cannot be named yet. The row is hub-only state — it never syncs to a
 * linked device; a tablet/client sees the message itself after a
 * successful download, through the ordinary sync.
 */
@Entity(
    tableName = "pending_mms_downloads",
    indices = [
        Index(value = ["dedupe_key"], unique = true),
        Index(value = ["expiry_at"]),
    ],
)
data class PendingMmsDownloadEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Hash identifying this MMS for WAP-push dedupe; never the raw values. */
    @ColumnInfo(name = "dedupe_key") val dedupeKey: String,
    /** Carrier MMSC URL to download from. Never log this value. */
    @ColumnInfo(name = "content_location") val contentLocation: String,
    /** The notification's transaction id, when the carrier sent one. */
    @ColumnInfo(name = "transaction_id") val transactionId: String? = null,
    /** The announced sender, suffix-stripped; null when unknown. */
    @ColumnInfo(name = "sender") val sender: String? = null,
    /** SIM the WAP push arrived on; null when unknown / mono-SIM. */
    @ColumnInfo(name = "sub_id") val subId: Int? = null,
    /** Epoch ms after which the carrier no longer holds the MMS. */
    @ColumnInfo(name = "expiry_at") val expiryAt: Long,
    /** Download attempts started so far (the first attempt counts as 1). */
    @ColumnInfo(name = "attempts", defaultValue = "0") val attempts: Int = 0,
    /** Where this download stands; see [PendingMmsDownloadState]. */
    @ColumnInfo(name = "state") val state: PendingMmsDownloadState,
    /** Epoch ms the WAP push was first registered. */
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** Epoch ms of the last state change. */
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
