/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.datastore.PeerProfileStore

/**
 * Round 74 — the peer display rule (pure Kotlin, no Android
 * APIs): what name and avatar a peer is shown with, in the
 * conversation list, the thread header, and the Details pane.
 *
 * The priority, for BOTH the name and the avatar, is the one
 * Kristin confirmed:
 * - the user's own contact entry wins when present — the
 *   contact photo overrides the pushed avatar, and the
 *   contact name overrides the pushed display name;
 * - with no contact entry, the pushed avatar / display name
 *   is used;
 * - with neither, the number (for the name) and the
 *   initial / default disc (for the avatar — `null` here,
 *   the caller renders the default).
 *
 * The name and the avatar resolve INDEPENDENTLY: a peer with
 * a contact name but no contact photo shows the contact name
 * with the pushed avatar, and vice versa. A contact entry
 * with an empty name or a missing photo counts as absent for
 * that half (a blank contact name never blanks the pushed
 * name).
 */
object PeerProfileResolver {

    /** What a peer is shown with: the resolved name and avatar. */
    data class ResolvedProfile(
        /** The name to display: contact name, pushed name, or the number. */
        val displayName: String,
        /**
         * The avatar image to display: a `content://` / `file://`
         * URI or a file path — the contact photo, the pushed
         * thumbnail file, or null for the initial / default disc.
         */
        val avatarUri: String?,
    )

    /**
     * Resolves one peer's display. [number] is the peer's
     * number as displayed (the final name fallback).
     * [contactName] / [contactPhotoUri] come from the local
     * contacts lookup (null when the peer is not a contact).
     * [peer] is the pushed profile record (null when the peer
     * never pushed one). [peerAvatarUri] is the stored pushed
     * thumbnail's URI (null when no thumbnail is stored — the
     * caller reads it from the peer profile store; a record
     * whose hash is null has no thumbnail, and a record whose
     * thumbnail file was deleted reads as no thumbnail).
     */
    fun resolve(
        number: String,
        contactName: String?,
        contactPhotoUri: String?,
        peer: PeerProfileStore.Record?,
        peerAvatarUri: String?,
        useAddressBookPhotos: Boolean = true,
    ): ResolvedProfile {
        val contact = contactName?.trim()?.takeIf { it.isNotEmpty() }
        val pushedName = peer?.displayName?.trim()?.takeIf { it.isNotEmpty() }
        val name = if (useAddressBookPhotos) {
            contact ?: pushedName ?: number
        } else {
            pushedName ?: contact ?: number
        }
        val contactPhoto = contactPhotoUri?.takeIf { it.isNotBlank() }
        val pushedPhoto = peerAvatarUri?.takeIf {
            peer?.avatarHashHex != null && it.isNotEmpty()
        }
        val avatar = if (useAddressBookPhotos) {
            contactPhoto ?: pushedPhoto
        } else {
            pushedPhoto ?: contactPhoto
        }
        return ResolvedProfile(displayName = name, avatarUri = avatar)
    }

    /**
     * Whether the pushed profile may be shown at all: a peer
     * shows their pushed name / avatar only when they are a
     * Relay peer (the profile only ever arrives from an
     * ENCRYPTED peer — see [ProfileSender] — so a record in
     * the store already implies it; this is the caller's
     * guard for records built from a sync frame, where the
     * hub already applied the same gate).
     */
    fun hasPushedProfile(peer: PeerProfileStore.Record?): Boolean =
        peer?.displayName != null || peer?.avatarHashHex != null
}
