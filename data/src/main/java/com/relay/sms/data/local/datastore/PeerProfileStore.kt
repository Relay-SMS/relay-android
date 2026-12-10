/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Round 74 — the PEER profiles pushed by other Relay users
 * (Settings → Profile / My Avatar, peer side): per peer, the
 * display name they chose, when they wrote it, and the hash of
 * their avatar thumbnail. The avatar IMAGE bytes are not in
 * DataStore — they live in filesDir under
 * `peer_avatars/<canonical>.jpg` (see
 * [DataStorePeerProfileStore]); only the hash lives here, so
 * the receiver can tell a stale thumbnail from a current one.
 *
 * Keys are the peer's canonical address
 * ([com.relay.sms.core.ext.canonicalPhone]) — the wire
 * identity, not the conversation id: the packet carries the
 * sender's address, and the conversation lookup can fail (no
 * thread yet) while the profile is still worth keeping for
 * the next thread that appears.
 *
 * The implementation is a small Preferences DataStore
 * ([DataStorePeerProfileStore]); this seam exists so the
 * handler's and the resolver's tests can substitute an
 * in-memory fake. No Room change: the Room schema stays v38.
 */
interface PeerProfileStore {

    /** One peer's winning pushed profile. */
    data class Record(
        /** The display name the peer chose, or null when they cleared it. */
        val displayName: String?,
        /** The sender's wall-clock time for this profile (epoch ms) — the LWW key. */
        val updatedAtMs: Long,
        /**
         * First 8 bytes of the SHA-256 of the peer's avatar
         * thumbnail, as 16 lowercase hex chars — or null when
         * the peer has no avatar. The thumbnail file is named
         * after the hash, so a stale file is never mistaken for
         * the current avatar.
         */
        val avatarHashHex: String?,
    )

    /** The persisted map: canonical peer address → winning record. */
    val flow: Flow<Map<String, Record>>

    /**
     * Bumps whenever a thumbnail file is saved or deleted.
     * [flow] alone cannot signal that: the record map is
     * unchanged when only the file lands, and StateFlow
     * collectors conflate the equal map — the avatar stayed
     * invisible until an unrelated emission or a restart.
     * Display/sync collectors combine this with [flow].
     */
    val avatarVersion: Flow<Long> get() = flowOf(0L)

    /**
     * Records ([displayName], [updatedAtMs], [avatarHashHex])
     * as this peer's profile when it wins last-writer-wins
     * against the stored record — later timestamp wins, and
     * on an equal timestamp the lexicographically greater
     * avatar hash wins (so every device converges on the same
     * profile whatever order the packets arrived in; the
     * sender is the same peer on both sides, so the address
     * cannot break the tie). Returns `true` when the update
     * won, `false` when an already-stored profile is newer.
     * Fail-soft by contract: an implementation must never
     * throw (a failed write only loses the ordering copy —
     * the next profile push retries it).
     */
    suspend fun applyIfNewer(
        peerAddress: String,
        displayName: String?,
        updatedAtMs: Long,
        avatarHashHex: String?,
    ): Boolean

    /**
     * Stores the peer's avatar thumbnail bytes (a validated
     * JPEG, already resized — see
     * [com.relay.sms.e2e.ProfileAvatarCodec]) under
     * `peer_avatars/<canonical>.jpg`, replacing any previous
     * thumbnail for this peer. Returns the stored file, or
     * null when the bytes fail validation or the write fails.
     * Fail-soft by contract: never throws.
     */
    suspend fun saveAvatar(peerAddress: String, bytes: ByteArray): java.io.File?

    /**
     * The stored thumbnail file for [peerAddress], or null
     * when the peer has no stored avatar. The caller checks
     * the file exists — a thumbnail is deleted when its
     * profile is superseded by a no-avatar profile.
     */
    fun avatarFile(peerAddress: String): java.io.File?

    /**
     * The thumbnail file for [peerAddress] matching
     * [avatarHashHex] (hash-named on disk), or null when that
     * exact thumbnail is not stored. A null hash reads the
     * legacy unhashed file. Callers that hold a record pass
     * its hash so a stale file is never shown as current.
     */
    fun avatarFile(peerAddress: String, avatarHashHex: String?): java.io.File? =
        avatarFile(peerAddress)

    /**
     * The thumbnail to DISPLAY while the record's current
     * avatar is still arriving: the exact current file when
     * complete, otherwise the newest previous thumbnail, so a
     * profile update does not blank a known face to initials
     * while chunks/repair are in flight. A null current hash
     * means the peer removed their avatar and displays none.
     * Display only — completeness, ack, repair, and sync must
     * use [avatarFile] with the exact hash, never this
     * fallback, or an old file would masquerade as the new
     * avatar and stop its repair.
     */
    fun displayAvatarFile(
        peerAddress: String,
        avatarHashHex: String?,
    ): java.io.File? =
        if (avatarHashHex == null) null else avatarFile(peerAddress, avatarHashHex)

    /** Deletes the stored thumbnail for [peerAddress], if any. Fail-soft: never throws. */
    suspend fun deleteAvatar(peerAddress: String)

    /**
     * Deletes this peer's whole record AND thumbnail. The
     * tablet wholesale apply: a peer absent from the hub's
     * `peer_profiles` frame must not keep showing a stale
     * pushed name/avatar the hub no longer holds. Fail-soft:
     * never throws. The default only drops the thumbnail —
     * the real store overrides it to drop the record too.
     */
    suspend fun deleteProfile(peerAddress: String) {
        deleteAvatar(peerAddress)
    }
}
