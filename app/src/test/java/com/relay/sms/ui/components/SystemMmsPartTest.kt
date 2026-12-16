/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Attachment
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The system-store fallback for a pruned local attachment file:
 * match the right part or none — never a sibling photo.
 */
class SystemMmsPartTest {

    private fun attachment(
        fileName: String? = "photo.jpg",
        sizeBytes: Long = 123_456L,
        mimeType: String = "image/jpeg",
        localUri: String = "/data/cache/media_outgoing/gone.jpg",
    ) = Attachment(
        id = 7L,
        messageId = 9L,
        mimeType = mimeType,
        fileName = fileName,
        sizeBytes = sizeBytes,
        localUri = localUri,
        width = null,
        height = null,
        durationMs = null,
        mmsSystemId = 42L,
    )

    @Test fun `sole same-mime part matches`() {
        val parts = listOf(
            SystemMmsPart(1L, "text/plain", "smil.xml"),
            SystemMmsPart(2L, "image/jpeg", "whatever.jpg"),
        )
        assertThat(matchSystemMmsPart(parts, attachment())?.partId).isEqualTo(2L)
    }

    @Test fun `name match wins among same-mime siblings`() {
        val parts = listOf(
            SystemMmsPart(1L, "image/jpeg", "other.jpg", 999L),
            SystemMmsPart(2L, "image/jpeg", "photo.jpg", 111L),
        )
        assertThat(matchSystemMmsPart(parts, attachment())?.partId).isEqualTo(2L)
    }

    @Test fun `size match decides when names do not`() {
        val parts = listOf(
            SystemMmsPart(1L, "image/jpeg", null, 999L),
            SystemMmsPart(2L, "image/jpeg", null, 123_456L),
        )
        assertThat(
            matchSystemMmsPart(parts, attachment(fileName = null))?.partId,
        ).isEqualTo(2L)
    }

    @Test fun `ambiguous siblings match nothing`() {
        val parts = listOf(
            SystemMmsPart(1L, "image/jpeg", null, 999L),
            SystemMmsPart(2L, "image/jpeg", null, 888L),
        )
        assertThat(
            matchSystemMmsPart(parts, attachment(fileName = null)),
        ).isNull()
    }

    @Test fun `mime mismatch and empty parts match nothing`() {
        assertThat(matchSystemMmsPart(emptyList(), attachment())).isNull()
        assertThat(
            matchSystemMmsPart(
                listOf(SystemMmsPart(1L, "image/png", "photo.jpg", 123_456L)),
                attachment(),
            ),
        ).isNull()
    }

    @Test fun `local bytes missing only for absent files`() {
        assertThat(attachmentLocalBytesMissing(attachment())).isTrue()
        assertThat(
            attachmentLocalBytesMissing(attachment(localUri = "content://mms/part/5")),
        ).isFalse()
        assertThat(
            attachmentLocalBytesMissing(attachment(localUri = "")),
        ).isTrue()
        val present = File.createTempFile("relay-present", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        assertThat(
            attachmentLocalBytesMissing(attachment(localUri = present.absolutePath)),
        ).isFalse()
    }
}
