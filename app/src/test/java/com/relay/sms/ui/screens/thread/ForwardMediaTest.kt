/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Forwarding an HD video must stage the reassembled video, never
 * one octet-stream chunk part (Kristin 2026-12-10: the forwarded
 * MP4 arrived as a blue `relay-medi…octetst` 225 kB file card).
 */
class ForwardMediaTest {

    @Test
    fun `HD video chunk name resolves to mp4 video identity`() {
        val name = "relay-media-0123456789abcdef-1-of-15.mp4.part"
        assertThat(forwardChunkExtension(name)).isEqualTo("mp4")
        assertThat(forwardMimeTypeForExtension("mp4")).isEqualTo("video/mp4")
    }

    @Test
    fun `photo sticker and pack chunk extensions keep their identity`() {
        assertThat(
            forwardChunkExtension("relay-media-0123456789abcdef-1-of-4.jpg.part"),
        ).isEqualTo("jpg")
        assertThat(forwardMimeTypeForExtension("jpg")).isEqualTo("image/jpeg")
        assertThat(
            forwardChunkExtension("relay-sticker-0123456789abcdef-1-of-4.webp.part"),
        ).isEqualTo("webp")
        assertThat(
            forwardChunkExtension("relay-sticker-pack-0123456789abcdef-1-of-4.zippart"),
        ).isEqualTo("zip")
        assertThat(forwardMimeTypeForExtension("zip")).isEqualTo("application/zip")
    }

    @Test
    fun `ordinary names are not chunk forwards`() {
        assertThat(forwardChunkExtension("clip.mp4")).isNull()
        assertThat(forwardChunkExtension(null)).isNull()
        assertThat(forwardMimeTypeForExtension("mov")).isEqualTo("video/quicktime")
    }
}
