/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.domain.model.GroupTitle
import java.io.File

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
 *
 * Avatar fallback (2026-12-05): the rule holds on EVERY
 * surface, whatever the "Use address book photos" toggle —
 * toggle ON with a contact photo shows the contact photo,
 * toggle ON with NO contact photo shows the pushed Relay
 * avatar, toggle OFF shows the Relay avatar ONLY: the
 * contact photo is never a fallback (Kristin 2026-12-05 —
 * one person still showed their Android contact image with
 * the toggle off because their Relay thumbnail was absent
 * locally and the fallback supplied the contact photo; no
 * Relay avatar means initials, or the custom conversation
 * avatar where one is set). A surface
 * that only ever loads the contact photo (forward picker,
 * Vault, Scheduled, compose picker, call popup) breaks the
 * middle case; those surfaces resolve through [resolvePhoto]
 * / [peerAvatarFile] below instead of the contact lookup
 * alone. The name half follows the same shape ([resolveName]).
 *
 * A stored per-conversation custom avatar is only a fallback
 * for a 1:1 peer: once a current address-book or pushed Relay
 * photo resolves, that photo wins. Otherwise an old custom
 * image traps the peer forever — new Relay avatars and new
 * contact photos arrive but never show until the user finds
 * Details → Use default avatar (Kristin, 2026-12-09). Groups
 * keep their custom photo first; it is the group's own image,
 * not one member's stale override.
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
            pushedPhoto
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

    /**
     * The photo half of [resolve] on its own, for surfaces
     * that already hold both candidate URIs: toggle ON puts
     * the contact photo first and the pushed Relay avatar is
     * the fallback when the contact has none; toggle OFF
     * offers the Relay avatar only — never the contact photo.
     * Blank counts as absent.
     */
    fun resolvePhoto(
        useAddressBookPhotos: Boolean,
        contactPhotoUri: String?,
        peerPhotoUri: String?,
    ): String? {
        val contactPhoto = contactPhotoUri?.takeIf { it.isNotBlank() }
        val pushedPhoto = peerPhotoUri?.takeIf { it.isNotBlank() }
        return if (useAddressBookPhotos) {
            contactPhoto ?: pushedPhoto
        } else {
            pushedPhoto
        }
    }

    /**
     * Applies the stored custom conversation avatar around an
     * already-resolved current photo ([resolvedPhotoUri], the
     * address-book / pushed-Relay winner from [resolvePhoto]).
     * For a 1:1 conversation the current photo wins and the
     * custom image is only the fallback when neither source has
     * one; for a group the custom image remains the group's
     * photo and wins. Blank counts as absent.
     */
    fun resolveConversationPhoto(
        isGroup: Boolean,
        customPhotoUri: String?,
        resolvedPhotoUri: String?,
    ): String? {
        val customPhoto = customPhotoUri?.takeIf { it.isNotBlank() }
        val resolvedPhoto = resolvedPhotoUri?.takeIf { it.isNotBlank() }
        return if (isGroup) {
            customPhoto ?: resolvedPhoto
        } else {
            resolvedPhoto ?: customPhoto
        }
    }

    /**
     * The name half of [resolve] on its own (no number
     * fallback — null when neither side names the peer, so
     * the caller keeps its own unknown treatment): toggle ON
     * puts the contact name first, the pushed Relay name is
     * the fallback; toggle OFF reverses the order. Blank
     * counts as absent.
     */
    fun resolveName(
        useAddressBookPhotos: Boolean,
        contactName: String?,
        pushedName: String?,
    ): String? {
        val contact = contactName?.trim()?.takeIf { it.isNotEmpty() }
        val pushed = pushedName?.trim()?.takeIf { it.isNotEmpty() }
        return if (useAddressBookPhotos) contact ?: pushed else pushed ?: contact
    }

    /**
     * The caller-name rule (Kristin 2026-12-11, old name on an
     * incoming call): address-book contact name only when the
     * toggle is on and present, otherwise the peer's current
     * Relay name, otherwise null (the popup shows the number).
     * Unlike [resolveName], the contact name is NOT a fallback
     * with the toggle off — that fallback kept showing the old
     * address-book name after a Relay rename.
     */
    fun resolveCallName(
        useAddressBookPhotos: Boolean,
        contactName: String?,
        pushedName: String?,
    ): String? {
        val contact = contactName?.trim()?.takeIf { it.isNotEmpty() }
        val pushed = pushedName?.trim()?.takeIf { it.isNotEmpty() }
        if (useAddressBookPhotos && contact != null) return contact
        return pushed
    }

    /** One group member's two candidate names. */
    data class GroupMemberNames(
        val rawAddress: String,
        val contactName: String?,
        val pushedName: String?,
    )

    /**
     * A group's title under the same toggle: each member's
     * name resolves through [resolveName] (toggle OFF puts a
     * Relay member's pushed name in the title; a member with
     * no pushed profile keeps their contact name), joined by
     * [GroupTitle] exactly like the stored title. The stored
     * `displayName` is composed from contact names only, so
     * without this a group row kept the contact name in its
     * title while its member photos already switched to the
     * Relay avatars (Kristin, 2026-12-10). Null when no
     * member resolves to a name — the caller keeps the
     * numbers, as [GroupTitle] does.
     */
    fun resolveGroupTitle(
        useAddressBookPhotos: Boolean,
        members: List<GroupMemberNames>,
    ): String? = GroupTitle.of(
        members.map { member ->
            member.rawAddress to resolveName(
                useAddressBookPhotos,
                member.contactName,
                member.pushedName,
            )
        },
    )

    /** One group row awaiting a recomposed title. */
    data class GroupTitleInput<T>(
        val key: T,
        val addresses: List<String>,
        val storedTitle: String?,
    )

    /**
     * The recomposed titles for a list of group rows (key →
     * title), for the surfaces that list conversations (main
     * list, Vault, forward picker): only groups where a member
     * pushed a Relay name are recomposed — with none, the
     * stored contact-joined title stands and no contact
     * lookups run — and only a title that differs from the
     * stored one is emitted. Callers exclude custom-named
     * groups (their name is the title either way).
     */
    suspend fun <T> resolveGroupTitles(
        useAddressBookPhotos: Boolean,
        groups: List<GroupTitleInput<T>>,
        pushedName: (String) -> String?,
        contactName: suspend (String) -> String?,
    ): Map<T, String> = groups.mapNotNull { group ->
        val pushedNames = group.addresses.map { raw ->
            pushedName(raw)?.takeIf { it.isNotBlank() }
        }
        if (pushedNames.all { it == null }) return@mapNotNull null
        val members = group.addresses.mapIndexed { index, raw ->
            GroupMemberNames(
                rawAddress = raw,
                contactName = contactName(raw),
                pushedName = pushedNames[index],
            )
        }
        resolveGroupTitle(useAddressBookPhotos, members)
            ?.takeIf { it != group.storedTitle }
            ?.let { group.key to it }
    }.toMap()

    /**
     * The pushed thumbnail file to display for [rawAddress]:
     * the current file once complete, or the previous face
     * while a newer avatar is still arriving. Null when the
     * peer pushed no avatar / removed it, or no thumbnail is
     * stored. [profiles] is
     * the store's current map (canonical-address keyed); the
     * caller turns the file into a URI. A null [store]
     * (tests) reads as no thumbnail.
     */
    fun peerAvatarFile(
        store: PeerProfileStore?,
        profiles: Map<String, PeerProfileStore.Record>,
        rawAddress: String,
    ): File? {
        val canonical = rawAddress.canonicalPhone()
        val hash = profiles[canonical]?.avatarHashHex ?: return null
        return store?.displayAvatarFile(canonical, hash)
    }
}
