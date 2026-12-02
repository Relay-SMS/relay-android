/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections

/**
 * Sticker Round B — the hub pack engine, driven without a
 * socket: a fake [StickerPackSyncSource] holds the pack set and
 * the file bytes, and the harness records every outbound frame.
 * Pinned here: the post-snapshot full set (empty included, a
 * failed read skipped), the live push on a pack change (the
 * baseline stays silent), and the file-request answers (64 KiB
 * chunks with the final digest, the empty final chunk on an
 * exact multiple, and the error codes).
 */
class StickerPackSyncEngineTest {

    private class FakeStickerPackSyncSource : StickerPackSyncSource {
        val packsFlow = MutableStateFlow(SyncProtocol.StickerPacks(packs = emptyList()))
        var packsFailure: Throwable? = null
        var openResult: AttachmentOpenResult = AttachmentOpenResult.Unknown
        val requests = mutableListOf<Pair<String, String>>()

        override suspend fun stickerPacks(): SyncProtocol.StickerPacks {
            packsFailure?.let { throw it }
            return packsFlow.value
        }

        override fun observeStickerPacks(): Flow<SyncProtocol.StickerPacks> = packsFlow

        override suspend fun openStickerPackFile(
            packId: String,
            file: String,
        ): AttachmentOpenResult {
            requests += packId to file
            return openResult
        }
    }

    private fun samplePacks() = SyncProtocol.StickerPacks(
        packs = listOf(
            SyncProtocol.SyncedStickerPack(
                id = "pack-1",
                title = "Cats",
                author = null,
                coverFile = "0.webp",
                createdAt = 1_732_800_000_000L,
                stickers = listOf(
                    SyncProtocol.SyncedStickerPackItem(
                        file = "0.webp",
                        emoji = "😀",
                        sizeBytes = 41_234L,
                        sha256 = "a".repeat(64),
                    ),
                ),
            ),
        ),
    )

    @Test fun `snapshot sends the full pack set`() {
        val source = FakeStickerPackSyncSource()
        source.packsFlow.value = samplePacks()
        runEngineReal(source) { engine, sent ->
            runBlocking { engine.sendSnapshot() }
            assertThat(sent.map { it.frameType() }).containsExactly("sticker_packs")
            val packs = sent.single().asObject()["packs"]!!.jsonArray
            assertThat(packs).hasSize(1)
            assertThat(packs[0].jsonObject["id"]?.jsonPrimitive?.content)
                .isEqualTo("pack-1")
        }
    }

    @Test fun `snapshot sends an empty set so the receiver clears its phone packs`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            runBlocking { engine.sendSnapshot() }
            assertThat(sent.map { it.frameType() }).containsExactly("sticker_packs")
            assertThat(sent.single().asObject()["packs"]!!.jsonArray).isEmpty()
        }
    }

    @Test fun `a failed snapshot read skips the frame instead of clearing the receiver`() {
        val source = FakeStickerPackSyncSource()
        source.packsFailure = IllegalStateException("pack store unreadable")
        runEngineReal(source) { engine, sent ->
            runBlocking { engine.sendSnapshot() }
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `a pack change after the baseline pushes the full set, the baseline is silent`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            engine.start()
            // Give the collector its baseline emission.
            Thread.sleep(200)
            assertThat(sent).isEmpty()
            source.packsFlow.value = samplePacks()
            sent.awaitFrames(1)
            assertThat(sent.map { it.frameType() }).containsExactly("sticker_packs")
            // An unchanged re-emission is swallowed.
            source.packsFlow.value = samplePacks()
            Thread.sleep(200)
            assertThat(sent).hasSize(1)
            // A removal pushes the (now empty) full set.
            source.packsFlow.value = SyncProtocol.StickerPacks(packs = emptyList())
            sent.awaitFrames(2)
            assertThat(sent[1].asObject()["packs"]!!.jsonArray).isEmpty()
        }
    }

    @Test fun `file request streams 64 KiB chunks and the final chunk carries the digest`() {
        val bytes = ByteArray(150 * 1024) { (it % 251).toByte() }
        val source = FakeStickerPackSyncSource()
        source.openResult = AttachmentOpenResult.Opened(
            AttachmentData(sizeBytes = bytes.size.toLong(), stream = ByteArrayInputStream(bytes)),
        )
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackFileRequest(
                SyncProtocol.StickerPackFileRequest(packId = "pack-1", file = "0.webp"),
            )
            sent.awaitFrames(3)
            assertThat(sent.map { it.frameType() }).containsExactly(
                "sticker_pack_file_chunk",
                "sticker_pack_file_chunk",
                "sticker_pack_file_chunk",
            ).inOrder()
            val chunks = sent.map { it.asObject() }
            assertThat(chunks[0]["pack_id"]?.jsonPrimitive?.content).isEqualTo("pack-1")
            assertThat(chunks[0]["file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
            assertThat(chunks[0]["offset"]?.jsonPrimitive?.content).isEqualTo("0")
            assertThat(chunks[0]["final"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(chunks[0].containsKey("sha256")).isFalse()
            assertThat(chunks[1]["offset"]?.jsonPrimitive?.content).isEqualTo("65536")
            assertThat(chunks[2]["offset"]?.jsonPrimitive?.content).isEqualTo("131072")
            assertThat(chunks[2]["final"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(chunks[2]["sha256"]?.jsonPrimitive?.content)
                .isEqualTo(sha256Hex(bytes))
            assertThat(chunks[2]["size_bytes"]?.jsonPrimitive?.content).isEqualTo("153600")
            val reassembled = chunks.flatMap { chunk ->
                Base64.getUrlDecoder()
                    .decode(QrPairing.padBase64(chunk["data_base64url"]!!.jsonPrimitive.content))
                    .toList()
            }.toByteArray()
            assertThat(reassembled).isEqualTo(bytes)
            assertThat(source.requests).containsExactly("pack-1" to "0.webp")
        }
    }

    @Test fun `a file whose size is an exact multiple ends with one empty final chunk`() {
        val bytes = ByteArray(64 * 1024) { (it % 251).toByte() }
        val source = FakeStickerPackSyncSource()
        source.openResult = AttachmentOpenResult.Opened(
            AttachmentData(sizeBytes = bytes.size.toLong(), stream = ByteArrayInputStream(bytes)),
        )
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackFileRequest(
                SyncProtocol.StickerPackFileRequest(packId = "pack-1", file = "0.webp"),
            )
            sent.awaitFrames(2)
            val chunks = sent.map { it.asObject() }
            assertThat(chunks[0]["final"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(chunks[1]["offset"]?.jsonPrimitive?.content).isEqualTo("65536")
            assertThat(chunks[1]["final"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(chunks[1]["data_base64url"]?.jsonPrimitive?.content).isEmpty()
            assertThat(chunks[1]["sha256"]?.jsonPrimitive?.content)
                .isEqualTo(sha256Hex(bytes))
            assertThat(chunks[1]["size_bytes"]?.jsonPrimitive?.content).isEqualTo("65536")
        }
    }

    @Test fun `an unknown pack file answers unknown_sticker_file`() {
        val source = FakeStickerPackSyncSource()
        source.openResult = AttachmentOpenResult.Unknown
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackFileRequest(
                SyncProtocol.StickerPackFileRequest(packId = "nope", file = "0.webp"),
            )
            sent.awaitFrames(1)
            val error = sent.single().asObject()
            assertThat(error["type"]?.jsonPrimitive?.content)
                .isEqualTo("sticker_pack_file_error")
            assertThat(error["pack_id"]?.jsonPrimitive?.content).isEqualTo("nope")
            assertThat(error["file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
            assertThat(error["code"]?.jsonPrimitive?.content)
                .isEqualTo("unknown_sticker_file")
        }
    }

    @Test fun `an unreadable pack file answers sticker_file_unreadable`() {
        val source = FakeStickerPackSyncSource()
        source.openResult = AttachmentOpenResult.Unreadable
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackFileRequest(
                SyncProtocol.StickerPackFileRequest(packId = "pack-1", file = "0.webp"),
            )
            sent.awaitFrames(1)
            assertThat(sent.single().asObject()["code"]?.jsonPrimitive?.content)
                .isEqualTo("sticker_file_unreadable")
        }
    }

    @Test fun `an oversized pack file answers sticker_file_too_large without streaming`() {
        val source = FakeStickerPackSyncSource()
        source.openResult = AttachmentOpenResult.Opened(
            AttachmentData(
                sizeBytes = SyncProtocol.MAX_STICKER_PACK_FILE_BYTES + 1,
                stream = ByteArrayInputStream(ByteArray(0)),
            ),
        )
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackFileRequest(
                SyncProtocol.StickerPackFileRequest(packId = "pack-1", file = "0.webp"),
            )
            sent.awaitFrames(1)
            val error = sent.single().asObject()
            assertThat(error["type"]?.jsonPrimitive?.content)
                .isEqualTo("sticker_pack_file_error")
            assertThat(error["code"]?.jsonPrimitive?.content)
                .isEqualTo("sticker_file_too_large")
        }
    }

    /**
     * Runs the engine on a real scope (not the test scheduler):
     * the file stream reads on `Dispatchers.IO`, which virtual
     * time can't wait for. Frames are awaited in real time (see
     * [MutableList.awaitFrames]). The sent list is synchronized —
     * the engine job appends from an IO thread.
     */
    private fun runEngineReal(
        source: FakeStickerPackSyncSource,
        block: (StickerPackSyncEngine, MutableList<String>) -> Unit,
    ) {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val engine = StickerPackSyncEngine(source, scope, send = { sent += it })
        try {
            block(engine, sent)
        } finally {
            engine.stop()
            scope.cancel()
        }
    }

    /** Polls (real time) until [count] frames arrived, or fails after 10 s. */
    private fun MutableList<String>.awaitFrames(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (size < count) {
            check(System.currentTimeMillis() < deadline) {
                "timed out waiting for $count frames, got $size"
            }
            Thread.sleep(10)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
