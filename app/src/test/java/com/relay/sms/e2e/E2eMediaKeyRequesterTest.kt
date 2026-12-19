/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.sender.DefaultSmsAppChecker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The 1:1 media-key request / recovery pair (round 67): the
 * request carries the file id, the responder re-sends the SAME
 * retained key, and both sides rate-limit to one per (peer,
 * file) per hour. The store is real over the fake DAO; the send
 * manager is mocked (what goes out on the wire is asserted on
 * the mock).
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class E2eMediaKeyRequesterTest {

    private companion object {
        const val BOB = "+33612345678"
        const val NOW = 1_800_000_000_000L
        const val SUB_ID = 2
        const val FILE_ID = "0123456789abcdef"
        const val OTHER_FILE_ID = "fedcba9876543210"
    }

    private class Harness {
        val sendManager = mockk<E2eSendManager>()
        val mediaKeyDao = FakeE2eMediaKeyDao()
        val mediaKeys = E2eMediaKeyStore(mediaKeyDao)
        val requester = E2eMediaKeyRequester(sendManager, mediaKeys)

        init {
            coEvery {
                sendManager.sendMediaKeyRequest(any(), any(), any(), any())
            } returns Outcome.Success(Unit)
            coEvery {
                sendManager.sendMediaKey(any(), any<ByteArray>(), any(), any())
            } returns Outcome.Success(Unit)
        }

        fun retainedKey(fileId: String = FILE_ID) = E2eMediaKeyMessage.MediaKey(
            id = fileId,
            key = ByteArray(32) { it.toByte() },
            mime = "image/jpeg",
            sizeBytes = 12_345L,
            sha256Hex = "ab".repeat(32),
            fileName = "photo.jpg",
        )
    }

    @Test
    fun `requestMediaKey sends a MEDIA_KEY_REQUEST carrying the file id`() = runTest {
        val harness = Harness()
        val jsonSlot = slot<String>()

        harness.requester.requestMediaKey(BOB, FILE_ID, SUB_ID, NOW)

        coVerify(exactly = 1) {
            harness.sendManager.sendMediaKeyRequest(BOB, capture(jsonSlot), NOW, SUB_ID)
        }
        assertThat(E2eMediaKeyRequestMessage.decode(jsonSlot.captured)).isEqualTo(FILE_ID)
    }

    @Test
    fun `requestMediaKey is rate-limited to one per hour per file`() = runTest {
        val harness = Harness()

        harness.requester.requestMediaKey(BOB, FILE_ID, SUB_ID, NOW)
        harness.requester.requestMediaKey(BOB, FILE_ID, SUB_ID, NOW + 30 * 60 * 1000L)

        coVerify(exactly = 1) {
            harness.sendManager.sendMediaKeyRequest(any(), any(), any(), any())
        }

        harness.requester.requestMediaKey(BOB, FILE_ID, SUB_ID, NOW + 61 * 60 * 1000L)

        coVerify(exactly = 2) {
            harness.sendManager.sendMediaKeyRequest(any(), any(), any(), any())
        }
    }

    // 2026-12-15 — while another app is default, the request is
    // futile automatic traffic (the answer lands in the other
    // app) and must not burn the hourly clock: the first render
    // after regaining the role asks immediately.
    @Test
    fun `requestMediaKey while non-default sends nothing and keeps the clock`() = runTest {
        val harness = Harness()
        val checker = mockk<DefaultSmsAppChecker>()
        every { checker.isDefault() } returns false
        val requester = E2eMediaKeyRequester(
            harness.sendManager,
            harness.mediaKeys,
            defaultSmsAppChecker = checker,
        )

        requester.requestMediaKey(BOB, FILE_ID, SUB_ID, NOW)

        coVerify(exactly = 0) {
            harness.sendManager.sendMediaKeyRequest(any(), any(), any(), any())
        }

        every { checker.isDefault() } returns true
        requester.requestMediaKey(BOB, FILE_ID, SUB_ID, NOW + 60_000L)

        coVerify(exactly = 1) {
            harness.sendManager.sendMediaKeyRequest(any(), any(), any(), any())
        }
        assertThat(true).isTrue()
    }

    @Test
    fun `requestMediaKey for a different file is not rate-limited by the first`() = runTest {
        val harness = Harness()

        harness.requester.requestMediaKey(BOB, FILE_ID, SUB_ID, NOW)
        harness.requester.requestMediaKey(BOB, OTHER_FILE_ID, SUB_ID, NOW)

        coVerify(exactly = 2) {
            harness.sendManager.sendMediaKeyRequest(any(), any(), any(), any())
        }
    }

    @Test
    fun `requestMediaKey skips when the key is already stored`() = runTest {
        val harness = Harness()
        harness.mediaKeys.store(harness.retainedKey(), NOW)

        harness.requester.requestMediaKey(BOB, FILE_ID, SUB_ID, NOW)

        coVerify(exactly = 0) {
            harness.sendManager.sendMediaKeyRequest(any(), any(), any(), any())
        }
    }

    @Test
    fun `onMediaKeyRequestReceived re-sends the retained key with the same id`() = runTest {
        val harness = Harness()
        val key = harness.retainedKey()
        harness.mediaKeys.storeSent(key, NOW)
        val jsonSlot = slot<ByteArray>()

        harness.requester.onMediaKeyRequestReceived(
            BOB,
            E2eMediaKeyRequestMessage.encode(FILE_ID),
            SUB_ID,
            NOW,
        )

        coVerify(exactly = 1) {
            harness.sendManager.sendMediaKey(BOB, capture(jsonSlot), NOW, SUB_ID)
        }
        val resent = E2eMediaKeyMessage.decode(
            String(jsonSlot.captured, Charsets.UTF_8),
        )
        assertThat(resent).isEqualTo(key)
    }

    @Test
    fun `onMediaKeyRequestReceived ignores an unknown file id`() = runTest {
        val harness = Harness()
        // No retained key for this file id: we never sent it.

        harness.requester.onMediaKeyRequestReceived(
            BOB,
            E2eMediaKeyRequestMessage.encode(FILE_ID),
            SUB_ID,
            NOW,
        )

        coVerify(exactly = 0) {
            harness.sendManager.sendMediaKey(any(), any<ByteArray>(), any(), any())
        }
    }

    @Test
    fun `onMediaKeyRequestReceived ignores a malformed request`() = runTest {
        val harness = Harness()
        harness.mediaKeys.storeSent(harness.retainedKey(), NOW)

        harness.requester.onMediaKeyRequestReceived(BOB, "not json", SUB_ID, NOW)

        coVerify(exactly = 0) {
            harness.sendManager.sendMediaKey(any(), any<ByteArray>(), any(), any())
        }
    }

    @Test
    fun `onMediaKeyRequestReceived is rate-limited to one re-send per hour`() = runTest {
        val harness = Harness()
        harness.mediaKeys.storeSent(harness.retainedKey(), NOW)
        val request = E2eMediaKeyRequestMessage.encode(FILE_ID)

        harness.requester.onMediaKeyRequestReceived(BOB, request, SUB_ID, NOW)
        harness.requester.onMediaKeyRequestReceived(BOB, request, SUB_ID, NOW + 30 * 60 * 1000L)

        coVerify(exactly = 1) {
            harness.sendManager.sendMediaKey(any(), any<ByteArray>(), any(), any())
        }

        harness.requester.onMediaKeyRequestReceived(BOB, request, SUB_ID, NOW + 61 * 60 * 1000L)

        coVerify(exactly = 2) {
            harness.sendManager.sendMediaKey(any(), any<ByteArray>(), any(), any())
        }
    }
}
