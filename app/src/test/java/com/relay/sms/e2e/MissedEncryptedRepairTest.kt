/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.carrier.EncryptedSmsCounter
import com.relay.sms.data.carrier.EncryptedSmsSnapshot
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.sms.TelephonyReader
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageType
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Round 62 — [MissedEncryptedRepair]: ciphertext fragments that
 * arrived while another app was the default SMS app are fed
 * through the live fragment path, once, and only once.
 */
class MissedEncryptedRepairTest {

    private val reader = mockk<TelephonyReader>()
    private val messageDao = mockk<MessageDao>()
    private val receiveManager = mockk<E2eReceiveManager>()
    private val sessions = mockk<E2eSessionStore>()

    // Shared across repair() instances in one test, like the
    // persisted singleton on device: a failed set's attempt
    // stamp must survive into the next pass.
    private val clock = AutomaticSignalClock(null as java.io.File?)

    private val smsCounter = mockk<EncryptedSmsCounter>(relaxed = true)

    private fun repair() = MissedEncryptedRepair(
        telephonyReader = reader,
        messageDao = messageDao,
        receiveManager = receiveManager,
        sessions = sessions,
        io = Dispatchers.Unconfined,
        signalClock = clock,
        smsCounter = smsCounter,
    )

    private fun stubCounterSegments(total: Long) {
        every { smsCounter.snapshot() } returns EncryptedSmsSnapshot(
            month = "2026-12",
            userMessageSegments = total,
            internalSegments = 0,
            mediaKeySegments = 0,
            mmsDispatched = 0,
        )
    }

    private fun row(
        telephonyId: Long,
        body: String,
        direction: MessageDirection = MessageDirection.INCOMING,
        address: String = "+15551234567",
    ) = MessageEntity(
        conversationId = 1L,
        telephonyUri = "content://sms/$telephonyId",
        address = address,
        body = body,
        type = MessageType.SMS,
        direction = direction,
        date = 1_700_000_000_000L,
        dateSent = null,
    )

    /** A well-formed fragment body: `RLY1:<6 hex id>:<ii>/<nn>:<base64 chunk>`. */
    private fun fragmentBody(id: String, index: Int, total: Int, chunk: String = "QUJD") =
        "RLY1:$id:${"%02d".format(index)}/${"%02d".format(total)}:$chunk"

    private fun stubReader(rows: List<MessageEntity>, fail: Boolean = false) {
        coEvery { reader.readSmsBatched(any(), any()) } coAnswers {
            if (fail) error("provider read failed")
            val onPage = secondArg<suspend (List<MessageEntity>) -> Unit>()
            if (rows.isNotEmpty()) onPage(rows)
        }
    }

    @Test fun `repairs a complete missed set in index order`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(
            listOf(
                row(12L, fragmentBody("abcdef", 2, 2)),
                row(11L, fragmentBody("abcdef", 1, 2)),
                row(13L, "plain sms, not a fragment"),
            ),
        )
        coEvery { sessions.sessionsCount(any()) } returns 1
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns true

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 1, complete = true))
        // Round 70 — the repair feeds with fromRepair = true, so a
        // decrypt failure inside the manager mints no placeholder.
        coVerify(exactly = 2) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), true) }
        // The walk delivered fragment 2 first; the repair feeds 1 then 2.
        coVerify(exactly = 1) {
            receiveManager.handleFragment(
                "+15551234567",
                E2eWireFormat.Fragment("abcdef", 1, 2, "QUJD"),
                "content://sms/11",
                1_700_000_000_000L,
                null,
                any(),
                true,
            )
        }
        coVerify(exactly = 1) {
            receiveManager.handleFragment(
                "+15551234567",
                E2eWireFormat.Fragment("abcdef", 2, 2, "QUJD"),
                "content://sms/12",
                1_700_000_000_000L,
                null,
                any(),
                true,
            )
        }
    }

    @Test fun `skips a set Room already handled`() = runTest {
        // The completing fragment's URI is mirrored (plaintext or
        // placeholder row): the whole set is already handled.
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns
            listOf("content://sms/12")
        stubReader(
            listOf(
                row(11L, fragmentBody("abcdef", 1, 2)),
                row(12L, fragmentBody("abcdef", 2, 2)),
            ),
        )

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = true))
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `skips outgoing, plain and unparseable rows`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(
            listOf(
                row(11L, fragmentBody("abcdef", 1, 1), direction = MessageDirection.OUTGOING),
                row(12L, "RLY1:not-a-fragment"),
                row(13L, "RLY1:xyz:99/99:!!!"),
            ),
        )

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = true))
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a failed provider walk is incomplete and feeds nothing`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(emptyList(), fail = true)

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = false))
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a failed mirrored-uri read is incomplete`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } throws
            RuntimeException("db locked")

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = false))
        coVerify(exactly = 0) { reader.readSmsBatched(any(), any()) }
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any()) }
    }

    // Round 63 — session gate: a NORMAL ciphertext with no stored
    // session cannot decrypt, so the set is skipped entirely — no
    // feed, no placeholder, no notification.

    @Test fun `skips a set when the peer has no session`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        coEvery { sessions.sessionsCount(any()) } returns 0

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = true))
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `feeds a pre-key set without a session`() = runTest {
        // A first message creates its inbound session on decrypt,
        // so it needs no stored session to recover.
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        val bodies = E2eWireFormat.encode(
            "abcdef",
            EncryptedMessage(OlmMessageType.PRE_KEY, ByteArray(16) { it.toByte() }),
            E2eWireFormat.PayloadType.TEXT,
        )
        stubReader(bodies.mapIndexed { index, body -> row(11L + index, body) })
        coEvery { sessions.sessionsCount(any()) } returns 0
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns true

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 1, complete = true))
        coVerify(exactly = 1) {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `feeds a group set without a session`() = runTest {
        // A group message decrypts with the sender key, not an Olm
        // session, so it needs no stored session to recover.
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        val bodies = E2eWireFormat.encode(
            "abcdef",
            EncryptedMessage(OlmMessageType.GROUP, ByteArray(16) { it.toByte() }),
            E2eWireFormat.PayloadType.GROUP_TEXT,
        )
        stubReader(bodies.mapIndexed { index, body -> row(11L + index, body) })
        coEvery { sessions.sessionsCount(any()) } returns 0
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns true

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 1, complete = true))
        coVerify(exactly = 1) {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `a placeholder-only set does not count as recovered`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        coEvery { sessions.sessionsCount(any()) } returns 1
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns false

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = true))
        coVerify(exactly = 1) {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test fun `a failed set is not re-fed on the next pass within a day`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        coEvery { sessions.sessionsCount(any()) } returns 1
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns false

        // First pass feeds the set and it fails (no placeholder,
        // never mirrored). The second pass — the next resume
        // while a keyless pending row exists — must not re-feed
        // it (2026-12-17 automatic-SMS flood).
        repair().repair()
        val second = repair().repair()

        assertThat(second).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = true))
        coVerify(exactly = 1) {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        }
    }

    // Round 70 — a per-sender session-lookup failure skips only
    // that sender's sets instead of aborting the whole pass, so
    // one bad sender no longer blocks the once-flag for everyone.

    @Test fun `a failed session lookup skips that sender and the pass still completes`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        coEvery { sessions.sessionsCount(any()) } throws RuntimeException("db locked")

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = true))
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a failed session lookup for one sender does not block another sender`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(
            listOf(
                row(11L, fragmentBody("abcdef", 1, 1), address = "+15551111111"),
                row(12L, fragmentBody("123456", 1, 1), address = "+15552222222"),
            ),
        )
        coEvery { sessions.sessionsCount("+15551111111") } throws RuntimeException("db locked")
        coEvery { sessions.sessionsCount("+15552222222") } returns 1
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns true

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 1, complete = true))
        // Only the healthy sender's set was fed, with fromRepair = true.
        coVerify(exactly = 1) {
            receiveManager.handleFragment(
                "+15552222222",
                E2eWireFormat.Fragment("123456", 1, 1, "QUJD"),
                "content://sms/12",
                1_700_000_000_000L,
                null,
                any(),
                true,
            )
        }
    }

    // Diagnostics repair stats (2026-12-17): every pass
    // records runs/attempted/recovered/failed and the SMS
    // segments sent while feeding — zero when repair sends
    // nothing, which is the only acceptable value.

    @Test fun `a recovered set records one attempted one recovered zero sms`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        coEvery { sessions.sessionsCount(any()) } returns 1
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns true
        stubCounterSegments(625)

        repair().repair()

        verify(exactly = 1) {
            smsCounter.recordRepairRun(
                attempted = 1L,
                recovered = 1L,
                failed = 0L,
                smsSegments = 0L,
            )
        }
    }

    @Test fun `a failed set records attempted and failed with zero sms`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        coEvery { sessions.sessionsCount(any()) } returns 1
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns false
        stubCounterSegments(625)

        repair().repair()

        verify(exactly = 1) {
            smsCounter.recordRepairRun(
                attempted = 1L,
                recovered = 0L,
                failed = 1L,
                smsSegments = 0L,
            )
        }
    }

    @Test fun `no new relay message records no repair run`() = runTest {
        // Switchback with nothing new: the set Room already
        // handled is not attempted, nothing is fed, no SMS,
        // and Diagnostics does not count a repair run.
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns
            listOf("content://sms/11")
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        stubCounterSegments(625)

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = true))
        coVerify(exactly = 0) {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) { smsCounter.recordRepairRun(any(), any(), any(), any()) }
    }

    @Test fun `only sets after the away watermark are attempted`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(
            listOf(
                row(11L, fragmentBody("abcdef", 1, 1)),
                row(12L, fragmentBody("123456", 1, 1)),
            ),
        )
        coEvery { sessions.sessionsCount(any()) } returns 1
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns true

        val result = repair().repair(afterTelephonyId = 11L)

        assertThat(result.repaired).isEqualTo(1)
        coVerify(exactly = 1) {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), true)
        }
    }

    @Test fun `a no-session set is stamped once and never recounted`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        coEvery { sessions.sessionsCount(any()) } returns 0

        repair().repair()
        repair().repair()

        coVerify(exactly = 0) {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        }
        verify(exactly = 0) { smsCounter.recordRepairRun(any(), any(), any(), any()) }
    }

    @Test fun `feed is wrapped in the repair sms canary`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(listOf(row(11L, fragmentBody("abcdef", 1, 1))))
        coEvery { sessions.sessionsCount(any()) } returns 1
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns true

        repair().repair()

        verify(exactly = 1) { smsCounter.beginRepairFeed() }
        verify(exactly = 1) { smsCounter.endRepairFeed() }
    }
}
