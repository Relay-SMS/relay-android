/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.appearance

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Round 71 (item 15) — the on-disk background store: file naming,
 * path validation (only a path this store could have written ever
 * resolves), deletion, and the decode guard. Bitmap decoding runs
 * on the real Android runtime, so these tests cover the
 * store's own logic around it — an undecodable pick fails as
 * `null` instead of throwing, even on plain JVM where
 * `BitmapFactory` itself throws Stub!.
 */
class ChatBackgroundStoreTest {

    @TempDir
    lateinit var tempDir: File

    private fun store(): ChatBackgroundStore = ChatBackgroundStore(tempDir)

    @Test
    fun `file name and relative path are one file per conversation`() {
        assertThat(ChatBackgroundStore.fileName(7L)).isEqualTo("bg_7.jpg")
        assertThat(ChatBackgroundStore.relativePath(7L)).isEqualTo("chat-backgrounds/bg_7.jpg")
    }

    @Test
    fun `a stored path resolves to the file under the backgrounds directory`() {
        val file = store().resolveFile("chat-backgrounds/bg_7.jpg")
        assertThat(file).isNotNull()
        assertThat(file!!.parentFile).isEqualTo(File(tempDir, "chat-backgrounds"))
        assertThat(file.name).isEqualTo("bg_7.jpg")
    }

    @Test
    fun `resolve refuses anything the store could not have written`() {
        val store = store()
        assertThat(store.resolveFile(null)).isNull()
        assertThat(store.resolveFile("/etc/passwd")).isNull()
        assertThat(store.resolveFile("chat-backgrounds/../../etc/passwd")).isNull()
        assertThat(store.resolveFile("chat-backgrounds/../bg_7.jpg")).isNull()
        assertThat(store.resolveFile("content://media/external/images/1")).isNull()
        assertThat(store.resolveFile("mms_attachments/bg_7.jpg")).isNull()
        assertThat(store.resolveFile("chat-backgrounds/bg_evil.jpg")).isNull()
        assertThat(store.resolveFile("chat-backgrounds/bg_7.png")).isNull()
        assertThat(store.resolveFile("chat-backgrounds/bg_7.jpg/extra")).isNull()
    }

    @Test
    fun `delete removes the stored file and reports it`() {
        val store = store()
        val dir = File(tempDir, "chat-backgrounds").apply { mkdirs() }
        File(dir, "bg_7.jpg").writeText("fake image")
        assertThat(store.delete(7L)).isTrue()
        assertThat(File(dir, "bg_7.jpg").exists()).isFalse()
        assertThat(store.delete(7L)).isFalse()
    }

    @Test
    fun `saveImage refuses garbage bytes instead of throwing`() {
        val store = store()
        val saved = store.saveImage(7L, ByteArrayInputStream("not an image".toByteArray()))
        assertThat(saved).isNull()
        assertThat(File(tempDir, "chat-backgrounds/bg_7.jpg").exists()).isFalse()
    }

    @Test
    fun `saveImage refuses an empty stream`() {
        assertThat(store().saveImage(7L, ByteArrayInputStream(ByteArray(0)))).isNull()
    }

    @Test
    fun `sample size brings the long edge under the cap at full size when already small`() {
        val store = store()
        assertThat(store.sampleSizeFor(100, 80, 1080)).isEqualTo(1)
        assertThat(store.sampleSizeFor(1080, 1080, 1080)).isEqualTo(1)
        assertThat(store.sampleSizeFor(2160, 1080, 1080)).isEqualTo(2)
        assertThat(store.sampleSizeFor(4320, 2000, 1080)).isEqualTo(4)
        assertThat(store.sampleSizeFor(800, 4000, 1080)).isEqualTo(4)
    }

    @Test
    fun `saveBytes stores JPEG bytes and readBytes returns them unchanged`() {
        val store = store()
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00.toByte(), 0x42)

        val path = store.saveBytes(7L, bytes)

        assertThat(path).isEqualTo("chat-backgrounds/bg_7.jpg")
        assertThat(store.readBytes(path)).isEqualTo(bytes)
    }

    @Test
    fun `saveBytes refuses empty, non-JPEG, and oversized bytes`() {
        val store = store()
        assertThat(store.saveBytes(7L, ByteArray(0))).isNull()
        assertThat(store.saveBytes(7L, "not an image".toByteArray())).isNull()
        assertThat(store.saveBytes(7L, ByteArray(ChatBackgroundStore.MAX_INPUT_BYTES + 1))).isNull()
        assertThat(File(tempDir, "chat-backgrounds/bg_7.jpg").exists()).isFalse()
    }

    @Test
    fun `readBytes refuses paths the store could not have written`() {
        val store = store()
        assertThat(store.readBytes(null)).isNull()
        assertThat(store.readBytes("/etc/passwd")).isNull()
        assertThat(store.readBytes("chat-backgrounds/bg_7.jpg")).isNull() // no file yet
    }
}
