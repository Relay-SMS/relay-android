/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.contacts

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Contact
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * Avatar-propagation self-heal — the contact cache TTL rule:
 * a photo-less positive entry expires and revalidates (a
 * photo added without a provider-change notification must
 * not leave initials for the process lifetime), while a
 * photo-bearing entry never expires on the TTL (it stays
 * until the provider-change invalidation).
 */
class ContactsReaderCacheTest {

    private fun contact(photoUri: String?, photoFullUri: String? = null) = Contact(
        id = 1L,
        displayName = "Alice",
        phones = listOf(PhoneAddress.of("+33612345678")),
        photoUri = photoUri,
        photoFullUri = photoFullUri,
    )

    @Test fun `a photo-less entry is fresh inside the TTL and stale at it`() {
        val cachedAt = 1_000_000L
        val ttl = ContactsReader.STALE_CACHE_TTL_MS
        assertThat(ContactsReader.isStale(contact(null), cachedAt, cachedAt)).isFalse()
        assertThat(
            ContactsReader.isStale(contact(null), cachedAt, cachedAt + ttl - 1),
        ).isFalse()
        assertThat(
            ContactsReader.isStale(contact(null), cachedAt, cachedAt + ttl),
        ).isTrue()
    }

    @Test fun `a photo-bearing entry never goes stale on the TTL`() {
        val cachedAt = 1_000_000L
        val muchLater = cachedAt + ContactsReader.STALE_CACHE_TTL_MS * 100
        assertThat(
            ContactsReader.isStale(contact("content://photo"), cachedAt, muchLater),
        ).isFalse()
        assertThat(
            ContactsReader.isStale(
                contact(null, photoFullUri = "content://full"),
                cachedAt,
                muchLater,
            ),
        ).isFalse()
    }
}
