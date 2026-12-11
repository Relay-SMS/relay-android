/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * E2E media encryption (schema v23) — one row per received media key
 * (design §3, round 48). A key message can arrive BEFORE its MMS part
 * (the key travels as regular SMS, the ciphertext as MMS — the two
 * channels have independent delivery timing), so the receiver stores
 * the key here and decrypts the part when it lands. The file id is
 * the only link between the key and the part, so it is the primary
 * key — and it is random per file (16 hex chars), so a collision
 * across peers is negligible even without a sender column.
 *
 * The key is stored base64'd in SQLCipher: the whole database is
 * encrypted at rest, so no extra pickle wrap is needed (unlike the
 * Olm Account/session pickles, which are Keystore-wrapped because
 * they are the long-lived identity — a per-file key is single-use
 * and worthless once its file is decrypted).
 *
 * Written by the media-key receive path, read when an encrypted MMS
 * part arrives (Worker 1b). Rows are KEPT for decrypt-on-view — the
 * key is needed every time the user opens the media. Only orphan
 * rows (a key whose MMS never arrives) are pruned by age (the prune
 * checks each old key for a matching attachment first).
 */
@Entity(tableName = "e2e_media_keys")
data class E2eMediaKeyEntity(
    /** Random per file (16 hex chars) — also the part filename stem. */
    @PrimaryKey
    @ColumnInfo(name = "file_id")
    val fileId: String,
    /** The 32-byte AES-256-GCM key, base64 (as received on the wire). */
    @ColumnInfo(name = "key_b64") val keyB64: String,
    /** The file's original MIME type (e.g. `image/jpeg`). */
    @ColumnInfo(name = "mime") val mime: String,
    /** The plaintext size in bytes (before the 29-byte envelope). */
    @ColumnInfo(name = "size") val size: Long,
    /** Lowercase hex SHA-256 of the plaintext. */
    @ColumnInfo(name = "sha256") val sha256: String,
    /** The original filename, or null when the sender sent none. */
    @ColumnInfo(name = "name") val name: String?,
    /**
     * Round 69 — the caption, encrypted with this file's key
     * ([E2eMediaKeyMessage.captionB64]): base64 of the AEAD
     * envelope over the caption's UTF-8 bytes. Stored encrypted —
     * the receiver decrypts it with the key row's own key when
     * the message renders. Null when the sender sent no caption
     * or predates caption encryption: the thread falls back to
     * the plain MMS text part. Strictly additive: existing rows
     * project NULL = no encrypted caption.
     */
    @ColumnInfo(name = "caption_b64") val captionB64: String? = null,
    /**
     * Media delete-for-everyone — the stable message UUID the
     * sender carried in this key message (`mid`), shared by
     * every file/chunk of one visible media message. Null for
     * senders predating bit 5. Stamped onto the MMS row when
     * part and key meet, so a later delete can name it.
     */
    @ColumnInfo(name = "e2e_message_id") val e2eMessageId: String? = null,
    /** Tiny preview envelope (leader chunk only), base64. */
    @ColumnInfo(name = "thumb_b64") val thumbB64: String? = null,
    /** Chunked-transfer key (kind:transferId), null for single files. */
    @ColumnInfo(name = "transfer_id") val transferId: String? = null,
    @ColumnInfo(name = "chunk_index") val chunkIndex: Int? = null,
    @ColumnInfo(name = "chunk_total") val chunkTotal: Int? = null,
    /** Master secret, leader row only; derives every chunk key. */
    @ColumnInfo(name = "transfer_master_b64") val transferMasterB64: String? = null,
    /** Epoch ms the key message arrived (pruning + ordering). */
    @ColumnInfo(name = "received_at") val receivedAt: Long,
)
