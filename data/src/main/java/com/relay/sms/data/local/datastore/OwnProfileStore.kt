/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import kotlinx.coroutines.flow.Flow

/**
 * Round 74 — the user's OWN profile (Settings → Profile / My
 * Avatar): the display name they chose, and when it was last
 * written. The avatar IMAGE itself is not in DataStore — it is
 * a file in filesDir (`profile_avatar.jpg`, see
 * [com.relay.sms.profile.OwnProfileRepository]); only its
 * SHA-256 prefix ([OwnProfile.avatarHashHex]) lives here, so a
 * peer can tell whether the avatar it holds is still current
 * without the image bytes ever entering preferences.
 *
 * The implementation is a small Preferences DataStore
 * ([DataStoreOwnProfileStore]); this seam exists so the
 * Settings ViewModel's tests can substitute an in-memory fake.
 * The phone is the source of truth: linked devices never write
 * here directly — a desktop/tablet edit arrives as a
 * `set_profile` write-back and the hub applies it through this
 * same store (see
 * [com.relay.sms.sync.E2eSyncSource.setProfile]).
 */
interface OwnProfileStore {

    /** The own profile as last written (never null — defaults apply). */
    data class OwnProfile(
        /** The display name the user chose, or null when never set. */
        val displayName: String?,
        /** Wall-clock time of the last profile write (epoch ms) — the LWW key. */
        val updatedAtMs: Long,
        /**
         * First 8 bytes of the SHA-256 of the stored avatar file,
         * as 16 lowercase hex chars — or null when no avatar is
         * set. A peer compares this against the hash in the
         * profile packet to decide whether its cached avatar
         * thumbnail is stale.
         */
        val avatarHashHex: String?,
    ) {
        companion object {
            /** The profile before the user ever sets anything. */
            val EMPTY = OwnProfile(displayName = null, updatedAtMs = 0L, avatarHashHex = null)
        }
    }

    /** The persisted own profile. Survives restarts and install-overs. */
    val flow: Flow<OwnProfile>

    /**
     * Records a new display name ([name] may be null to clear
     * it) with [updatedAtMs] as its write time. The avatar hash
     * is untouched — a name edit is not an avatar edit. Returns
     * the stored profile. Fail-soft by contract: an
     * implementation must never throw.
     */
    suspend fun setDisplayName(name: String?, updatedAtMs: Long): OwnProfile

    /**
     * Records a new avatar hash ([avatarHashHex] may be null to
     * clear the avatar) with [updatedAtMs] as its write time.
     * The display name is untouched. The caller writes (or
     * deletes) the avatar file itself, before or after this
     * call — the store only records the hash. Returns the
     * stored profile. Fail-soft by contract: never throws.
     */
    suspend fun setAvatarHash(avatarHashHex: String?, updatedAtMs: Long): OwnProfile
}
