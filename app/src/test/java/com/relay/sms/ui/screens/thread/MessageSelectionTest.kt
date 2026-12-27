/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.ui.components.selectionCopyText
import com.relay.sms.ui.components.toggledSelection
import org.junit.jupiter.api.Test

/**
 * Multi-select (Kristin 2026-12-26): Select in the long-press
 * popup, circles beside every bubble, bottom Copy / Forward /
 * Delete. The pure rules: toggle, copy text, and expanding a
 * collapsed photo stack to its members for the actions.
 */
class MessageSelectionTest {

    private fun msg(
        id: Long,
        body: String = "",
        attachments: List<Attachment> = emptyList(),
    ) = Message(
        id = id,
        conversationId = 1L,
        address = "+33612345678",
        body = body,
        type = if (attachments.isEmpty()) Message.Type.SMS else Message.Type.MMS,
        direction = Message.Direction.INCOMING,
        date = id * 1_000L,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.RECEIVED,
        errorCode = null,
        attachmentsCount = attachments.size,
        subId = null,
        scheduledAt = null,
        attachments = attachments,
    )

    private fun photo(id: Long) = Attachment(
        id = id * 10,
        messageId = id,
        mimeType = "image/jpeg",
        fileName = "photo$id.jpg",
        sizeBytes = 1_000L,
        localUri = "/data/photo$id.jpg",
        width = null,
        height = null,
        durationMs = null,
    )

    @Test
    fun `toggle adds then removes`() {
        assertThat(toggledSelection(emptySet(), 3L)).containsExactly(3L)
        assertThat(toggledSelection(setOf(3L, 4L), 3L)).containsExactly(4L)
    }

    @Test
    fun `copy joins bodies and skips media-only bubbles`() {
        val messages = listOf(
            msg(1, body = " hello "),
            msg(2, attachments = listOf(photo(2))),
            msg(3, body = "world"),
        )
        assertThat(selectionCopyText(messages)).isEqualTo("hello\n\nworld")
        assertThat(selectionCopyText(listOf(messages[1]))).isNull()
        assertThat(selectionCopyText(emptyList())).isNull()
    }

    @Test
    fun `collapsed stack expands to its members`() {
        val messages = listOf(
            msg(1, body = "before"),
            msg(2, attachments = listOf(photo(2))),
            msg(3, attachments = listOf(photo(3))),
            msg(4, body = "after"),
        )
        val groups = computeImageGroups(messages)
        val resolved = resolveSelectedMessages(
            selectedIds = setOf(1L, 2L),
            messages = messages,
            imageGroups = groups,
            expandedImageGroups = emptySet(),
            stickerPackTransfers = emptyMap(),
        )
        assertThat(resolved.map { it.id }).containsExactly(1L, 2L, 3L).inOrder()
    }

    @Test
    fun `expanded stack members select individually`() {
        val messages = listOf(
            msg(2, attachments = listOf(photo(2))),
            msg(3, attachments = listOf(photo(3))),
        )
        val groups = computeImageGroups(messages)
        val resolved = resolveSelectedMessages(
            selectedIds = setOf(3L),
            messages = messages,
            imageGroups = groups,
            expandedImageGroups = setOf(2L),
            stickerPackTransfers = emptyMap(),
        )
        assertThat(resolved.map { it.id }).containsExactly(3L)
    }

    @Test
    fun `delete pairs carry ordinary ids with no transfer`() {
        val messages = listOf(msg(1, body = "a"), msg(2, body = "b"))
        val pairs = resolveSelectedDeletePairs(
            selectedIds = setOf(2L),
            messages = messages,
            imageGroups = emptyMap(),
            expandedImageGroups = emptySet(),
            stickerPackTransfers = emptyMap(),
        )
        assertThat(pairs).containsExactly(2L to emptySet<String>())
    }
}
