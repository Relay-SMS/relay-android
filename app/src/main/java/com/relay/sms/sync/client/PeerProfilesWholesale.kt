/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.e2e.ProfileAvatarCodec
import com.relay.sms.sync.SyncProtocol
import kotlinx.coroutines.flow.first

/**
 * Round 74 — profile sync (tablet side): applies the hub's
 * `peer_profiles` frame WHOLESALE, matching the desktop and
 * the frame's own contract ("the snapshot replaces the
 * linked device's peer profiles wholesale; an empty list
 * clears its map"). Each present record goes through the
 * store's LWW merge with its inline thumbnail saved beside
 * it, so a tablet that never receives the 0x10 data-SMS
 * chunks still shows the face — and every local record
 * ABSENT from the frame is deleted (record + thumbnail):
 * the hub is the source of truth, and a peer the hub no
 * longer holds must not keep showing a stale pushed
 * name/avatar on the tablet forever.
 *
 * A record whose thumbnail fails validation is skipped for
 * the avatar only (the name still applies — the store's own
 * rule). Throws only when the store does; the engine
 * swallows that (the next snapshot re-sends the full set).
 */
internal suspend fun applyPeerProfilesWholesale(
    store: PeerProfileStore,
    value: SyncProtocol.PeerProfiles,
) {
    for (peer in value.profiles) {
        applyPeerProfile(store, peer)
    }
    val present = value.profiles.map { it.address.canonicalPhone() }.toSet()
    val local = runCatching { store.flow.first() }.getOrDefault(emptyMap())
    for (address in local.keys) {
        if (address.canonicalPhone() !in present) {
            store.deleteProfile(address)
        }
    }
}

/** One present record: the LWW merge plus its inline thumbnail, when it verifies. */
private suspend fun applyPeerProfile(
    store: PeerProfileStore,
    peer: SyncProtocol.PeerProfile,
) {
    val applied = store.applyIfNewer(
        peerAddress = peer.address,
        displayName = peer.displayName,
        updatedAtMs = peer.updatedAtMs,
        avatarHashHex = peer.avatarHashHex,
    )
    val avatarBytes = peer.avatarBase64?.let { b64 ->
        runCatching { java.util.Base64.getDecoder().decode(b64) }.getOrNull()
    }
    // Bytes arriving after the record (the normal sequence)
    // must still save: applyIfNewer returns false for the
    // identical record, and skipping here discarded the
    // avatar forever.
    if (!applied && avatarBytes == null) return
    if (avatarBytes != null) {
        // Never store bytes that do not hash to the frame's
        // avatar hash, and never store a frame older than
        // the stored record — a stale frame must not
        // overwrite (or, via saveAvatar's superseded
        // cleanup, delete) the current thumbnail. The
        // identical record still saves: its bytes may be
        // arriving after the record landed.
        val current = runCatching {
            store.flow.first()[peer.address.canonicalPhone()]
        }.getOrNull()
        val isCurrent = current != null &&
            current.updatedAtMs == peer.updatedAtMs &&
            current.avatarHashHex == peer.avatarHashHex
        val hashMatches = peer.avatarHashHex != null &&
            ProfileAvatarCodec.avatarHashHex(avatarBytes) == peer.avatarHashHex
        if (isCurrent && hashMatches) {
            store.saveAvatar(peer.address, avatarBytes)
        }
    } else if (peer.avatarHashHex == null && applied) {
        store.deleteAvatar(peer.address)
    }
    // Hash present but no bytes: the name won, the old
    // thumbnail stays — same rule as the hub's own snapshot
    // apply.
}
