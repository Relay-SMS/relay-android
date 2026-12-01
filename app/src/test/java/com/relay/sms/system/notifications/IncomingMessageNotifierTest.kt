/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.repository.ContactRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Round 73 — the notification contact photo ([loadNotificationAvatarBitmap]),
 * plain-JVM guard tests only.
 *
 * The fail-soft contract is what's pinned here: any photo failure (no
 * stream, empty bytes, undecodable bytes, a stream that throws while
 * reading) loads no avatar, so the notification posts with the grey
 * silhouette exactly as before. The positive path — valid photo bytes
 * decoding to a bitmap — cannot run on plain JVM (`BitmapFactory`
 * throws `Stub!` there, which is itself one of the guarded failures);
 * it is covered by the same decode already shipping in the round-62
 * E2E activation notifier, and by the device check.
 */
class IncomingMessageNotifierTest {

    private val contacts = mockk<ContactRepository>()

    @Test fun `no photo stream loads no avatar`() = runTest {
        coEvery { contacts.openPhotoStream(any()) } returns null

        assertThat(loadNotificationAvatarBitmap(contacts, "+15551234567")).isNull()
    }

    @Test fun `empty photo bytes load no avatar`() = runTest {
        coEvery { contacts.openPhotoStream(any()) } returns ByteArrayInputStream(ByteArray(0))

        assertThat(loadNotificationAvatarBitmap(contacts, "+15551234567")).isNull()
    }

    @Test fun `undecodable photo bytes load no avatar`() = runTest {
        coEvery { contacts.openPhotoStream(any()) } returns
            ByteArrayInputStream("not a photo".toByteArray())

        assertThat(loadNotificationAvatarBitmap(contacts, "+15551234567")).isNull()
    }

    @Test fun `a photo stream that throws while reading loads no avatar`() = runTest {
        coEvery { contacts.openPhotoStream(any()) } returns FailingInputStream()

        assertThat(loadNotificationAvatarBitmap(contacts, "+15551234567")).isNull()
    }

    private class FailingInputStream : InputStream() {
        override fun read(): Int = throw IOException("boom")
    }
}
