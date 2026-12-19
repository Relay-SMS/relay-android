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
        var uploadPlan: StickerPackSyncSource.UploadPlan =
            StickerPackSyncSource.UploadPlan.PullFiles
        var installResult = true
        var planAfterInstall: StickerPackSyncSource.UploadPlan? = null
        val installed = mutableListOf<Pair<String, Map<String, ByteArray>>>()
        val replaceFlags = mutableListOf<Boolean>()
        val renames = mutableListOf<Pair<String, String>>()
        val removals = mutableListOf<String>()
        val reorders = mutableListOf<List<String>>()
        val builtinAfters = mutableListOf<String?>()
        var renameResult = true
        val recentsFlow = MutableStateFlow(SyncProtocol.StickerRecents())
        var recentsApplyResult = true
        val appliedRecents = mutableListOf<SyncProtocol.SetStickerRecents>()

        override suspend fun stickerPacks(): SyncProtocol.StickerPacks {
            packsFailure?.let { throw it }
            return packsFlow.value
        }

        override fun observeStickerPacks(): Flow<SyncProtocol.StickerPacks> = packsFlow

        override suspend fun stickerRecents(): SyncProtocol.StickerRecents =
            recentsFlow.value

        override fun observeStickerRecents(): Flow<SyncProtocol.StickerRecents> =
            recentsFlow

        override suspend fun applyStickerRecents(
            value: SyncProtocol.SetStickerRecents,
        ): Boolean {
            appliedRecents += value
            if (recentsApplyResult) {
                recentsFlow.value =
                    SyncProtocol.StickerRecents(value.recents, value.updatedAt)
            }
            return recentsApplyResult
        }

        override suspend fun openStickerPackFile(
            packId: String,
            file: String,
        ): AttachmentOpenResult {
            requests += packId to file
            return openResult
        }

        override suspend fun planStickerPackUpload(
            pack: SyncProtocol.SyncedStickerPack,
        ): StickerPackSyncSource.UploadPlan = uploadPlan

        override suspend fun planStickerPackUpload(
            pack: SyncProtocol.SyncedStickerPack,
            replaceExisting: Boolean,
        ): StickerPackSyncSource.UploadPlan {
            replaceFlags += replaceExisting
            // A conflict the user chose to replace pulls.
            return if (replaceExisting &&
                uploadPlan == StickerPackSyncSource.UploadPlan.Conflict
            ) {
                StickerPackSyncSource.UploadPlan.PullFiles
            } else {
                uploadPlan
            }
        }

        override suspend fun installUploadedStickerPack(
            pack: SyncProtocol.SyncedStickerPack,
            stickerBytes: Map<String, ByteArray>,
        ): Boolean {
            installed += pack.id to stickerBytes
            planAfterInstall?.let { uploadPlan = it }
            return installResult
        }

        override suspend fun installUploadedStickerPack(
            pack: SyncProtocol.SyncedStickerPack,
            stickerBytes: Map<String, ByteArray>,
            replaceExisting: Boolean,
        ): Boolean {
            replaceFlags += replaceExisting
            return installUploadedStickerPack(pack, stickerBytes)
        }

        override suspend fun renameStickerPack(packId: String, title: String): Boolean {
            renames += packId to title
            return renameResult
        }

        override suspend fun removeStickerPack(packId: String): Boolean {
            removals += packId
            return true
        }

        override suspend fun reorderStickerPacks(
            order: List<String>,
            builtinAfterPackId: String?,
        ): Boolean {
            reorders += order
            builtinAfters += builtinAfterPackId
            return true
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
            assertThat(sent.map { it.frameType() })
                .containsExactly("sticker_packs", "sticker_recents")
            val packs = sent.first().asObject()["packs"]!!.jsonArray
            assertThat(packs).hasSize(1)
            assertThat(packs[0].jsonObject["id"]?.jsonPrimitive?.content)
                .isEqualTo("pack-1")
        }
    }

    @Test fun `snapshot sends an empty set so the receiver clears its phone packs`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            runBlocking { engine.sendSnapshot() }
            assertThat(sent.map { it.frameType() })
                .containsExactly("sticker_packs", "sticker_recents")
            assertThat(sent.first().asObject()["packs"]!!.jsonArray).isEmpty()
        }
    }

    @Test fun `a failed snapshot read skips the frame instead of clearing the receiver`() {
        val source = FakeStickerPackSyncSource()
        source.packsFailure = IllegalStateException("pack store unreadable")
        runEngineReal(source) { engine, sent ->
            runBlocking { engine.sendSnapshot() }
            // The pack frame is skipped; the recents row still sends.
            assertThat(sent.map { it.frameType() })
                .containsExactly("sticker_recents")
        }
    }

    @Test fun `recents change pushes the row and a write-back answers`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            engine.start()
            Thread.sleep(200)
            assertThat(sent).isEmpty()
            source.recentsFlow.value = SyncProtocol.StickerRecents(
                recents = listOf(
                    SyncProtocol.SyncedStickerRecent(emoji = "🔥"),
                ),
                updatedAt = 5L,
            )
            sent.awaitFrames(1)
            assertThat(sent.map { it.frameType() })
                .containsExactly("sticker_recents")
            sent.clear()
            engine.onSetStickerRecents(
                SyncProtocol.SetStickerRecents(
                    recents = listOf(
                        SyncProtocol.SyncedStickerRecent(emoji = "❤️"),
                    ),
                    updatedAt = 9L,
                ),
            )
            sent.awaitFrames(2)
            // The applied row re-broadcasts and the ack lands
            // (either order: the collector is its own job).
            assertThat(sent.map { it.frameType() })
                .containsExactlyElementsIn(
                    listOf("sticker_recents", "action_result"),
                )
            assertThat(source.appliedRecents).hasSize(1)
            val ack = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(ack["action"]?.jsonPrimitive?.content)
                .isEqualTo("set_sticker_recents")
            assertThat(ack["ok"]?.jsonPrimitive?.content).isEqualTo("true")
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

    // -- Tablet pack upload -------------------------------------------

    private fun uploadPack(
        files: List<Pair<String, ByteArray>> = listOf(
            "0.webp" to ByteArray(100) { 1 },
            "1.webp" to ByteArray(50) { 2 },
        ),
    ) = SyncProtocol.SyncedStickerPack(
        id = "pack-1",
        title = "Cats",
        author = null,
        coverFile = files.first().first,
        createdAt = 5L,
        stickers = files.map { (file, bytes) ->
            SyncProtocol.SyncedStickerPackItem(
                file = file,
                emoji = "😀",
                sizeBytes = bytes.size.toLong(),
                sha256 = sha256Hex(bytes),
            )
        },
    )

    private fun uploadChunk(
        file: String,
        bytes: ByteArray,
        offset: Long = 0L,
        isFinal: Boolean = true,
    ) = SyncProtocol.StickerPackFileChunk(
        packId = "pack-1",
        file = file,
        offset = offset,
        dataBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
        isFinal = isFinal,
        sha256 = if (isFinal) sha256Hex(bytes) else null,
        sizeBytes = if (isFinal) bytes.size.toLong() else null,
    )

    @Test fun `an announced pack is pulled file by file then installed`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackUpload(SyncProtocol.StickerPackUpload(uploadPack()))
            sent.awaitFrames(2)
            val pulls = sent.map { it.asObject() }
            assertThat(pulls.map { it["type"]?.jsonPrimitive?.content })
                .containsExactly(
                    "sticker_pack_file_request",
                    "sticker_pack_file_request",
                )
            assertThat(pulls.map { it["file"]?.jsonPrimitive?.content })
                .containsExactly("0.webp", "1.webp")

            engine.onStickerPackUploadChunk(uploadChunk("0.webp", ByteArray(100) { 1 }))
            engine.onStickerPackUploadChunk(uploadChunk("1.webp", ByteArray(50) { 2 }))
            sent.awaitFrames(3)
            val result = sent[2].asObject()
            assertThat(result["type"]?.jsonPrimitive?.content)
                .isEqualTo("sticker_pack_upload_result")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("installed")
            assertThat(source.installed).hasSize(1)
            assertThat(source.installed[0].second.keys)
                .containsExactly("0.webp", "1.webp")
        }
    }

    @Test fun `already present and conflict answer at once without a pull`() {
        val source = FakeStickerPackSyncSource()
        source.uploadPlan = StickerPackSyncSource.UploadPlan.AlreadyPresent
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackUpload(SyncProtocol.StickerPackUpload(uploadPack()))
            sent.awaitFrames(1)
            val result = sent.single().asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(result["code"]?.jsonPrimitive?.content)
                .isEqualTo("already_present")
        }
        val conflicted = FakeStickerPackSyncSource()
        conflicted.uploadPlan = StickerPackSyncSource.UploadPlan.Conflict
        runEngineReal(conflicted) { engine, sent ->
            engine.onStickerPackUpload(SyncProtocol.StickerPackUpload(uploadPack()))
            sent.awaitFrames(1)
            val result = sent.single().asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("conflict")
            assertThat(conflicted.installed).isEmpty()
        }
    }

    @Test fun `a replace announcement pulls and installs over a conflict`() {
        val source = FakeStickerPackSyncSource()
        source.uploadPlan = StickerPackSyncSource.UploadPlan.Conflict
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackUpload(
                SyncProtocol.StickerPackUpload(
                    pack = uploadPack(),
                    replaceExisting = true,
                ),
            )
            sent.awaitFrames(2)
            engine.onStickerPackUploadChunk(uploadChunk("0.webp", ByteArray(100) { 1 }))
            engine.onStickerPackUploadChunk(uploadChunk("1.webp", ByteArray(50) { 2 }))
            sent.awaitFrames(3)
            val result = sent[2].asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("installed")
            assertThat(source.installed).hasSize(1)
            assertThat(source.replaceFlags).containsExactly(true, true)
        }
    }

    @Test fun `a refused install is re-planned before answering`() {
        // Still absent after the refusal (a transient store
        // failure): internal, so the device retries instead of
        // recording a durable conflict.
        val transient = FakeStickerPackSyncSource()
        transient.installResult = false
        runEngineReal(transient) { engine, sent ->
            engine.onStickerPackUpload(SyncProtocol.StickerPackUpload(uploadPack()))
            sent.awaitFrames(2)
            engine.onStickerPackUploadChunk(uploadChunk("0.webp", ByteArray(100) { 1 }))
            engine.onStickerPackUploadChunk(uploadChunk("1.webp", ByteArray(50) { 2 }))
            sent.awaitFrames(3)
            val result = sent[2].asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("internal")
        }
        // A different same-id pack landed meanwhile: conflict.
        val raced = FakeStickerPackSyncSource()
        raced.installResult = false
        raced.planAfterInstall = StickerPackSyncSource.UploadPlan.Conflict
        runEngineReal(raced) { engine, sent ->
            engine.onStickerPackUpload(SyncProtocol.StickerPackUpload(uploadPack()))
            sent.awaitFrames(2)
            engine.onStickerPackUploadChunk(uploadChunk("0.webp", ByteArray(100) { 1 }))
            engine.onStickerPackUploadChunk(uploadChunk("1.webp", ByteArray(50) { 2 }))
            sent.awaitFrames(3)
            val result = sent[2].asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("conflict")
        }
    }

    @Test fun `a digest mismatch aborts the upload unreadable`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackUpload(SyncProtocol.StickerPackUpload(uploadPack()))
            sent.awaitFrames(2)
            // Same size, wrong bytes: the claimed digest gives it away.
            engine.onStickerPackUploadChunk(uploadChunk("0.webp", ByteArray(100) { 9 }))
            sent.awaitFrames(3)
            val result = sent[2].asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("unreadable")
            assertThat(source.installed).isEmpty()
        }
    }

    @Test fun `chunks for a pack never announced are ignored`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackUploadChunk(uploadChunk("0.webp", ByteArray(100) { 1 }))
            Thread.sleep(200)
            assertThat(sent).isEmpty()
            assertThat(source.installed).isEmpty()
        }
    }

    @Test fun `a file error from the device aborts the upload`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            engine.onStickerPackUpload(SyncProtocol.StickerPackUpload(uploadPack()))
            sent.awaitFrames(2)
            engine.onStickerPackUploadError(
                SyncProtocol.StickerPackFileError(
                    packId = "pack-1",
                    file = "0.webp",
                    code = SyncProtocol.StickerPackFileError.UNKNOWN_STICKER_FILE,
                    message = "gone",
                ),
            )
            sent.awaitFrames(3)
            assertThat(sent[2].asObject()["code"]?.jsonPrimitive?.content)
                .isEqualTo("unreadable")
        }
    }

    @Test fun `rename remove and reorder answer action_result with the pack id`() {
        val source = FakeStickerPackSyncSource()
        runEngineReal(source) { engine, sent ->
            // Each action runs in its own launched job, so await
            // each result before sending the next — otherwise the
            // three action_results can arrive in any order.
            engine.onRenameStickerPack(
                SyncProtocol.RenameStickerPack("pack-1", "Dogs"),
            )
            sent.awaitFrames(1)
            engine.onRemoveStickerPack(SyncProtocol.RemoveStickerPack("pack-2"))
            sent.awaitFrames(2)
            engine.onReorderStickerPacks(
                SyncProtocol.ReorderStickerPacks(
                    listOf("pack-2", "pack-1"),
                    builtinAfterPackId = "pack-2",
                ),
            )
            sent.awaitFrames(3)
            val results = sent.map { it.asObject() }
            assertThat(results.map { it["action"]?.jsonPrimitive?.content })
                .containsExactly(
                    "rename_sticker_pack",
                    "remove_sticker_pack",
                    "reorder_sticker_packs",
                )
            assertThat(results.all { it["ok"]?.jsonPrimitive?.content == "true" })
                .isTrue()
            assertThat(results[0]["pack_id"]?.jsonPrimitive?.content)
                .isEqualTo("pack-1")
            assertThat(source.renames).containsExactly("pack-1" to "Dogs")
            assertThat(source.removals).containsExactly("pack-2")
            assertThat(source.reorders)
                .containsExactly(listOf("pack-2", "pack-1"))
            assertThat(source.builtinAfters).containsExactly("pack-2")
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
