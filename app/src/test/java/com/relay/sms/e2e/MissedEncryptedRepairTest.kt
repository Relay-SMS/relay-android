/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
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

    private fun repair() = MissedEncryptedRepair(
        telephonyReader = reader,
        messageDao = messageDao,
        receiveManager = receiveManager,
        io = Dispatchers.Unconfined,
    )

    private fun row(
        telephonyId: Long,
        body: String,
        direction: MessageDirection = MessageDirection.INCOMING,
    ) = MessageEntity(
        conversationId = 1L,
        telephonyUri = "content://sms/$telephonyId",
        address = "+15551234567",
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
        coEvery {
            receiveManager.handleFragment(any(), any(), any(), any(), any(), any())
        } just Runs
        every { receiveManager.isSetProcessed(any(), any()) } returns true

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 1, complete = true))
        coVerify(exactly = 2) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any()) }
        // The walk delivered fragment 2 first; the repair feeds 1 then 2.
        coVerify(exactly = 1) {
            receiveManager.handleFragment(
                "+15551234567",
                E2eWireFormat.Fragment("abcdef", 1, 2, "QUJD"),
                "content://sms/11",
                1_700_000_000_000L,
                null,
                any(),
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
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any()) }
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
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a failed provider walk is incomplete and feeds nothing`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } returns emptyList()
        stubReader(emptyList(), fail = true)

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = false))
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a failed mirrored-uri read is incomplete`() = runTest {
        coEvery { messageDao.listMirroredTelephonyUrisIncludingVault() } throws
            RuntimeException("db locked")

        val result = repair().repair()

        assertThat(result).isEqualTo(MissedEncryptedRepair.Result(repaired = 0, complete = false))
        coVerify(exactly = 0) { reader.readSmsBatched(any(), any()) }
        coVerify(exactly = 0) { receiveManager.handleFragment(any(), any(), any(), any(), any(), any()) }
    }
}
