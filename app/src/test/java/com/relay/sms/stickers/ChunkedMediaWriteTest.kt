/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The reassembled HD file an external viewer reads must never be
 * replaced or truncated underneath it — that churn flashed the
 * image in Google Photos on first open (Kristin 2026-12-05).
 */
class ChunkedMediaWriteTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun `first write lands the bytes and leaves no temp file`() {
        val out = File(dir, "transfer.jpg")

        writeChunkedMediaAtomically(out, byteArrayOf(1, 2, 3))

        assertThat(out.readBytes().toList()).containsExactly(1.toByte(), 2.toByte(), 3.toByte())
        assertThat(dir.listFiles()?.map { it.name }).containsExactly("transfer.jpg")
    }

    @Test
    fun `existing file is never replaced`() {
        val out = File(dir, "transfer.jpg")
        writeChunkedMediaAtomically(out, byteArrayOf(1, 2, 3))
        val modified = out.lastModified()

        writeChunkedMediaAtomically(out, byteArrayOf(9, 9, 9, 9))

        assertThat(out.readBytes().toList()).containsExactly(1.toByte(), 2.toByte(), 3.toByte())
        assertThat(out.lastModified()).isEqualTo(modified)
        assertThat(dir.listFiles()?.map { it.name }).containsExactly("transfer.jpg")
    }

    @Test
    fun `empty placeholder file is filled`() {
        val out = File(dir, "transfer.jpg")
        out.createNewFile()

        writeChunkedMediaAtomically(out, byteArrayOf(4, 5))

        assertThat(out.readBytes().toList()).containsExactly(4.toByte(), 5.toByte())
    }
}
