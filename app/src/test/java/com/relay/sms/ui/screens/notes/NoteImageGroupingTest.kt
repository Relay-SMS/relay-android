/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.NoteMessage
import com.relay.sms.domain.model.toDisplayMessage
import com.relay.sms.ui.screens.thread.computeImageGroups
import org.junit.jupiter.api.Test
import java.util.Calendar

/**
 * Notes grouped photos (Kristin 2026-12-08): mobile notes stack
 * consecutive photos like desktop notes and threads, through the
 * thread's grouping rule over the entries' display messages.
 */
class NoteImageGroupingTest {

    private fun at(hour: Int): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun entry(
        id: Long,
        date: Long,
        body: String = "",
        photoCount: Int = 1,
    ) = NoteMessage(
        id = id,
        uuid = "uuid-$id",
        noteId = 1L,
        body = body,
        date = date,
        attachments = (1..photoCount).map { n ->
            Attachment(
                id = id * 10 + n,
                messageId = id,
                mimeType = "image/jpeg",
                fileName = "photo$id-$n.jpg",
                sizeBytes = 1_000L,
                localUri = "/data/note-photo$id-$n.enc",
                width = null,
                height = null,
                durationMs = null,
            )
        },
    )

    @Test fun `consecutive note photos stack`() {
        val groups = computeImageGroups(
            listOf(entry(1, at(9)), entry(2, at(10)), entry(3, at(11)))
                .map { it.toDisplayMessage() },
        )
        assertThat(groups.keys).containsExactly(1L, 2L, 3L)
        assertThat(groups.getValue(1L).key).isEqualTo(1L)
        assertThat(groups.getValue(1L).imageCount).isEqualTo(3)
    }

    @Test fun `a captioned note photo does not stack with the next photo`() {
        val groups = computeImageGroups(
            listOf(entry(1, at(9), body = "look"), entry(2, at(10)))
                .map { it.toDisplayMessage() },
        )
        assertThat(groups).isEmpty()
    }

    @Test fun `one note entry with two photos stacks on its own`() {
        val groups = computeImageGroups(
            listOf(entry(1, at(9), photoCount = 2)).map { it.toDisplayMessage() },
        )
        assertThat(groups.getValue(1L).imageCount).isEqualTo(2)
    }
}
