/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.contacts

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.decodeSyncedContactEmails
import com.relay.sms.data.local.db.entity.encodeSyncedContactEmails
import org.junit.jupiter.api.Test

/** Details Email/Share — address-book email normalization + cache codec. */
class ContactEmailsTest {

    @Test fun `primary first, trimmed, malformed dropped, deduped`() {
        assertThat(
            normalizeContactEmails(
                listOf(
                    false to " marie@work.example ",
                    true to "marie@example.com",
                    false to "MARIE@example.com",
                    false to "not-an-email",
                    false to "a b@example.com",
                    false to null,
                    false to "",
                ),
            ),
        ).containsExactly("marie@example.com", "marie@work.example").inOrder()
    }

    @Test fun `synced email codec round-trips and reads blank as none`() {
        val emails = listOf("marie@example.com", "marie@work.example")
        assertThat(decodeSyncedContactEmails(encodeSyncedContactEmails(emails)))
            .containsExactlyElementsIn(emails).inOrder()
        assertThat(encodeSyncedContactEmails(emptyList())).isNull()
        assertThat(decodeSyncedContactEmails(null)).isEmpty()
        assertThat(decodeSyncedContactEmails(" \n ")).isEmpty()
    }
}
