/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The transfer-cancel wire shape: v2 of the chunk-request
 * payload, so an older build's strict v1 decoder drops it
 * silently instead of placeholdering it.
 */
class E2eChunkCancelMessageTest {

    private val cancel = E2eChunkCancelMessage.Cancel(
        tid = "0123456789abcdef0123456789abcdef",
        kind = E2eChunkRequestMessage.KIND_MEDIA,
        ext = "mp4",
        total = 20,
    )

    @Test fun `round trips`() {
        assertThat(
            E2eChunkCancelMessage.decode(
                E2eChunkCancelMessage.encode(cancel),
            ),
        ).isEqualTo(cancel)
    }

    @Test fun `a chunk request decoder drops it as malformed`() {
        // The backward-compatibility contract: pre-cancel builds
        // decode CHUNK_REQUEST strictly by version and get null.
        assertThat(
            E2eChunkRequestMessage.decode(
                E2eChunkCancelMessage.encode(cancel),
            ),
        ).isNull()
    }

    @Test fun `malformed cancels decode to null`() {
        assertThat(E2eChunkCancelMessage.decode("not json")).isNull()
        assertThat(
            E2eChunkCancelMessage.decode(
                """{"v":2,"tid":"xyz","kind":"m","ext":"mp4","total":20,"cancel":true}""",
            ),
        ).isNull()
        assertThat(
            E2eChunkCancelMessage.decode(
                """{"v":2,"tid":"0123456789abcdef","kind":"m","ext":"exe","total":20,"cancel":true}""",
            ),
        ).isNull()
        assertThat(
            E2eChunkCancelMessage.decode(
                """{"v":2,"tid":"0123456789abcdef","kind":"m","ext":"mp4","total":65,"cancel":true}""",
            ),
        ).isNull()
        assertThat(
            E2eChunkCancelMessage.decode(
                """{"v":2,"tid":"0123456789abcdef","kind":"m","ext":"mp4","total":20,"cancel":false}""",
            ),
        ).isNull()
    }

    @Test fun `sticker pack cancel uses the zip extension`() {
        val pack = cancel.copy(
            kind = E2eChunkRequestMessage.KIND_STICKER,
            ext = "zip",
        )
        assertThat(
            E2eChunkCancelMessage.decode(
                E2eChunkCancelMessage.encode(pack),
            ),
        ).isEqualTo(pack)
    }
}
