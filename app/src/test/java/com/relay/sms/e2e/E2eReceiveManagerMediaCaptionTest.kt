/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 71 — the key-arrival caption restore on the 1:1
 * MEDIA_KEY branch: when the key lands on an MMS that arrived
 * first, the caption is restored and the notification is
 * re-posted with it (same message id, so it updates the
 * media-label notification in place).
 *
 * The restorer is a mock — the restore itself is covered by
 * [E2eMediaCaptionRestorerTest]; what is held here is the
 * wiring: when the hook runs, and when it stays silent.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class E2eReceiveManagerMediaCaptionTest {

    private companion object {
        const val CAPTION = "beach day"
        const val MSG_ID = 42L
    }

    private fun restored(wasUnread: Boolean) = E2eMediaCaptionRestorer.RestoredCaption(
        messageId = MSG_ID,
        conversationId = RECV_CONV_ID,
        address = RECV_BOB,
        caption = CAPTION,
        wasUnread = wasUnread,
    )

    /**
     * A strict restorer mock with the incidental key-arrival
     * calls stubbed: storing the chunk thumbnail (a no-op here)
     * and the notice fallback (nothing to notify unless a test
     * stubs otherwise). Each test stubs only the restore outcome
     * it is about.
     */
    private fun restorerMock(): E2eMediaCaptionRestorer = mockk {
        every { storeChunkThumbnail(any()) } just Runs
        coEvery { noticeForFileId(any()) } returns null
    }

    private suspend fun feedKey(harness: E2eReceiveManagerHarness) {
        harness.feed(harness.bobFragments(RECV_MEDIA_KEY_JSON, payloadType = RECV_MEDIA_KEY))
    }

    @Test
    fun `a media key arrival restores the caption and re-notifies when unread`() = runTest {
        val restorer = restorerMock()
        coEvery { restorer.restoreForFileId(RECV_MEDIA_FILE_ID) } returns restored(wasUnread = true)
        val harness = E2eReceiveManagerHarness(captionRestorer = restorer)

        feedKey(harness)

        assertThat(harness.mediaKeyDao.keys[RECV_MEDIA_FILE_ID]).isNotNull()
        coVerify(exactly = 1) { restorer.restoreForFileId(RECV_MEDIA_FILE_ID) }
        coVerify(exactly = 1) {
            harness.notifier.notifyIncoming(RECV_BOB, CAPTION, MSG_ID, RECV_CONV_ID)
        }
    }

    @Test
    fun `no re-notification when the restore finds nothing`() = runTest {
        val restorer = restorerMock()
        coEvery { restorer.restoreForFileId(RECV_MEDIA_FILE_ID) } returns null
        val harness = E2eReceiveManagerHarness(captionRestorer = restorer)

        feedKey(harness)

        coVerify(exactly = 1) { restorer.restoreForFileId(RECV_MEDIA_FILE_ID) }
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
    }

    @Test
    fun `no re-notification when the message is already read`() = runTest {
        val restorer = restorerMock()
        coEvery { restorer.restoreForFileId(RECV_MEDIA_FILE_ID) } returns restored(wasUnread = false)
        val harness = E2eReceiveManagerHarness(captionRestorer = restorer)

        feedKey(harness)

        coVerify(exactly = 1) { restorer.restoreForFileId(RECV_MEDIA_FILE_ID) }
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
    }

    @Test
    fun `a malformed media key never reaches the restorer`() = runTest {
        val restorer = restorerMock()
        val harness = E2eReceiveManagerHarness(captionRestorer = restorer)

        harness.feed(harness.bobFragments("not json at all", payloadType = RECV_MEDIA_KEY))

        assertThat(harness.mediaKeyDao.keys).isEmpty()
        coVerify(exactly = 0) { restorer.restoreForFileId(any()) }
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
    }

    @Test
    fun `no restorer means no restore attempt and the key still stores`() = runTest {
        val harness = E2eReceiveManagerHarness()

        feedKey(harness)

        assertThat(harness.mediaKeyDao.keys[RECV_MEDIA_FILE_ID]).isNotNull()
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
    }
}
