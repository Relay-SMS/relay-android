/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The normalizer's null-on-undecodable contract: on plain JVM the
 * android.graphics stubs throw, so normalization always fails soft
 * (null, never a crash) and the importer keeps the original
 * rejection. The actual resize can only be proven on a device.
 */
class StickerImageNormalizerTest {

    @Test
    fun `header-only bytes normalize to null`() {
        assertThat(StickerImageNormalizer.normalize(ByteArray(30))).isNull()
    }

    @Test
    fun `empty bytes normalize to null`() {
        assertThat(StickerImageNormalizer.normalize(ByteArray(0))).isNull()
    }
}
