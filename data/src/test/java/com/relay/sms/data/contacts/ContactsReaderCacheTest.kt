/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.contacts

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Avatar-propagation self-heal — the contact cache TTL rule:
 * every positive entry expires and revalidates (a photo
 * added or replaced without a provider-change notification
 * must not leave initials, or the old face, for the process
 * lifetime).
 */
class ContactsReaderCacheTest {

    @Test fun `a photo-less entry is fresh inside the TTL and stale at it`() {
        val cachedAt = 1_000_000L
        val ttl = ContactsReader.STALE_CACHE_TTL_MS
        assertThat(ContactsReader.isStale(cachedAt, cachedAt)).isFalse()
        assertThat(
            ContactsReader.isStale(cachedAt, cachedAt + ttl - 1),
        ).isFalse()
        assertThat(
            ContactsReader.isStale(cachedAt, cachedAt + ttl),
        ).isTrue()
    }

    @Test fun `a photo-bearing entry revalidates at the TTL`() {
        // A replaced address-book photo must re-read its new
        // photo id; caching photo-bearing entries for the
        // process lifetime kept the old face (2026-12-09).
        val cachedAt = 1_000_000L
        val ttl = ContactsReader.STALE_CACHE_TTL_MS
        assertThat(
            ContactsReader.isStale(cachedAt, cachedAt + ttl - 1),
        ).isFalse()
        assertThat(
            ContactsReader.isStale(cachedAt, cachedAt + ttl),
        ).isTrue()
        assertThat(
            ContactsReader.isStale(
                cachedAt,
                cachedAt + ttl,
            ),
        ).isTrue()
    }
}
