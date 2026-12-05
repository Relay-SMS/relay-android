/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.scheduled

import com.relay.sms.domain.model.Contact
import com.relay.sms.e2e.PeerProfileResolver

/**
 * One resolved recipient of a scheduled message: the label the row shows
 * (the winning name under the address-book toggle, or the raw number when
 * neither side names them), whether the number is unknown (no resolved
 * name — the row renders the grey person glyph, like a 1-to-1
 * conversation row), and the resolved photo URI when either side has one.
 *
 * Relay-added (scheduled avatars): the scheduled screen used to render
 * digit initials from the raw addresses — it never resolved its recipients
 * to contacts. [ScheduledMessagesViewModel.recipients] resolves them
 * through the cached [com.relay.sms.domain.repository.ContactRepository]
 * lookup, the same mechanism as the conversation list's contact photos.
 * Avatar fallback (2026-12-05): a contact with no photo falls back to
 * the recipient's pushed Relay avatar, whatever the toggle; the name
 * half resolves the same way, independently.
 */
data class ScheduledRecipient(
    val label: String,
    val isUnknownContact: Boolean,
    val photoUri: String?,
)

/**
 * Resolves one scheduled recipient from a contacts lookup result and
 * the recipient's pushed Relay profile ([peerName] / [peerPhotoUri],
 * null when they never pushed one) under the address-book toggle
 * ([PeerProfileResolver]): toggle ON, the contact name/photo win and
 * the Relay name/avatar are the fallback; toggle OFF, the Relay side
 * wins. No resolved name reads as the raw number with the unknown
 * flag (the row renders the grey person glyph, like the conversation
 * list does for a 1-to-1 with no display name). A throwing lookup
 * never reaches here: the caller maps failures to null.
 */
fun scheduledRecipient(
    raw: String,
    contact: Contact?,
    peerName: String? = null,
    peerPhotoUri: String? = null,
    useAddressBookPhotos: Boolean = true,
): ScheduledRecipient {
    val name = PeerProfileResolver.resolveName(
        useAddressBookPhotos,
        contact?.displayName,
        peerName,
    )
    return ScheduledRecipient(
        label = name ?: raw,
        isUnknownContact = name == null,
        photoUri = PeerProfileResolver.resolvePhoto(
            useAddressBookPhotos,
            contact?.photoUri,
            peerPhotoUri,
        ),
    )
}
