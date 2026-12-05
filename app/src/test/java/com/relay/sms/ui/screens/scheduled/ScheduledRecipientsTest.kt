/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.scheduled

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Contact
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * The scheduled row's recipient resolution: a named contact shows the
 * name (and its photo when it has one), an unknown number shows the raw
 * number with the unknown flag (the grey person glyph in the row, like
 * a 1-to-1 conversation row).
 */
class ScheduledRecipientsTest {

    @Test
    fun `a named contact with a photo resolves to the name and photo`() {
        val contact = Contact(1L, "Alice", listOf(PhoneAddress.of(PHONE)), PHOTO_URI)

        val recipient = scheduledRecipient(PHONE, contact)

        assertThat(recipient.label).isEqualTo("Alice")
        assertThat(recipient.isUnknownContact).isFalse()
        assertThat(recipient.photoUri).isEqualTo(PHOTO_URI)
    }

    @Test
    fun `a named contact without a photo resolves to the name`() {
        val contact = Contact(1L, "Alice", listOf(PhoneAddress.of(PHONE)), null)

        val recipient = scheduledRecipient(PHONE, contact)

        assertThat(recipient.label).isEqualTo("Alice")
        assertThat(recipient.isUnknownContact).isFalse()
        assertThat(recipient.photoUri).isNull()
    }

    @Test
    fun `no contact resolves to the raw number with the unknown flag`() {
        val recipient = scheduledRecipient(PHONE, null)

        assertThat(recipient.label).isEqualTo(PHONE)
        assertThat(recipient.isUnknownContact).isTrue()
        assertThat(recipient.photoUri).isNull()
    }

    @Test
    fun `a contact with no usable name counts as unknown but keeps its photo`() {
        val contact = Contact(1L, "  ", listOf(PhoneAddress.of(PHONE)), PHOTO_URI)

        val recipient = scheduledRecipient(PHONE, contact)

        assertThat(recipient.label).isEqualTo(PHONE)
        assertThat(recipient.isUnknownContact).isTrue()
        assertThat(recipient.photoUri).isEqualTo(PHOTO_URI)
    }

    // Avatar fallback (2026-12-05): a contact with no photo
    // shows the pushed Relay avatar, whatever the toggle; the
    // name half resolves independently.
    @Test
    fun `a contact without a photo falls back to the Relay avatar`() {
        val contact = Contact(1L, "Alice", listOf(PhoneAddress.of(PHONE)), null)

        val recipient = scheduledRecipient(
            PHONE,
            contact,
            peerName = "Alicia",
            peerPhotoUri = PEER_PHOTO_URI,
        )

        assertThat(recipient.label).isEqualTo("Alice")
        assertThat(recipient.photoUri).isEqualTo(PEER_PHOTO_URI)
    }

    @Test
    fun `toggle off lets the Relay name and avatar win`() {
        val contact = Contact(1L, "Alice", listOf(PhoneAddress.of(PHONE)), PHOTO_URI)

        val recipient = scheduledRecipient(
            PHONE,
            contact,
            peerName = "Alicia",
            peerPhotoUri = PEER_PHOTO_URI,
            useAddressBookPhotos = false,
        )

        assertThat(recipient.label).isEqualTo("Alicia")
        assertThat(recipient.photoUri).isEqualTo(PEER_PHOTO_URI)
    }

    @Test
    fun `no contact name falls back to the Relay name and avatar`() {
        val recipient = scheduledRecipient(
            PHONE,
            null,
            peerName = "Alicia",
            peerPhotoUri = PEER_PHOTO_URI,
        )

        assertThat(recipient.label).isEqualTo("Alicia")
        assertThat(recipient.isUnknownContact).isFalse()
        assertThat(recipient.photoUri).isEqualTo(PEER_PHOTO_URI)
    }

    companion object {
        private const val PHONE = "+33612345678"
        private const val PHOTO_URI = "content://com.android.contacts/contacts/1/photo"
        private const val PEER_PHOTO_URI = "file://peer_avatars/33612345678.jpg"
    }
}
