/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.PendingStickerPackChanges
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.domain.stickers.StickerPackFileRef
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.domain.stickers.StickerPackSource
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.stickers.BuiltinStickerPackStore
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.ui.components.PickerRecentsStore
import com.relay.sms.ui.components.StickerRecentsState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.Base64

/**
 * Sticker Round B — the tablet's pack mirror: a snapshot maps
 * to the domain set, merges through the repository, and
 * requests each missing file in order; chunk frames assemble
 * in offset order and only a size + digest-verified final
 * chunk reaches the store; a gap, a mismatch, or an error
 * discards the assembly (the next snapshot re-requests).
 */
class ClientStickerPackMirrorTest {

    private val repository = mockk<StickerPackRepository>()
    private val builtinStore = mockk<BuiltinStickerPackStore>()
    private val recentsStore = mockk<PickerRecentsStore>()
    private val mirror =
        ClientStickerPackMirror(repository, builtinStore, recentsStore)

    init {
        every { builtinStore.position } returns
            kotlinx.coroutines.flow.MutableStateFlow<String?>("pack-1")
        every { builtinStore.setPosition(any()) } returns Unit
        every { recentsStore.stickerRecentsState } returns
            flowOf(StickerRecentsState())
    }

    /** Stubs the reconcile reads: nothing pending, no local packs. */
    private fun stubReconcile(
        pending: PendingStickerPackChanges = PendingStickerPackChanges(),
        packs: List<StickerPack> = emptyList(),
    ) {
        coEvery { repository.pendingStickerPackChanges() } returns pending
        every { repository.observeAll() } returns flowOf(packs)
    }

    private fun snapshot() = SyncProtocol.StickerPacks(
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
                        sizeBytes = 100L,
                        sha256 = "a".repeat(64),
                    ),
                ),
            ),
        ),
    )

    private fun chunk(
        offset: Long,
        bytes: ByteArray,
        isFinal: Boolean,
        sha256: String? = null,
        sizeBytes: Long? = null,
    ) = SyncProtocol.StickerPackFileChunk(
        packId = "pack-1",
        file = "0.webp",
        offset = offset,
        dataBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
        isFinal = isFinal,
        sha256 = sha256,
        sizeBytes = sizeBytes,
    )

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test fun `snapshot merges and requests each missing file in order`() = runTest {
        stubReconcile()
        val captured = mutableListOf<List<SyncedStickerPack>>()
        coEvery { repository.applyPhoneSyncedPacks(capture(captured), any()) } returns listOf(
            StickerPackFileRef("pack-1", "0.webp"),
            StickerPackFileRef("pack-1", "1.webp"),
        )
        val sent = mutableListOf<String>()

        mirror.onStickerPacks(snapshot()) { text ->
            sent += text
            true
        }

        val domain = captured.single().single()
        assertThat(domain.id).isEqualTo("pack-1")
        assertThat(domain.title).isEqualTo("Cats")
        assertThat(domain.items.single().file).isEqualTo("0.webp")
        assertThat(domain.items.single().sha256).isEqualTo("a".repeat(64))
        assertThat(sent).hasSize(2)
        val first = SyncProtocol.json.parseToJsonElement(sent[0]).jsonObject
        assertThat(first["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_pack_file_request")
        assertThat(first["pack_id"]?.jsonPrimitive?.content).isEqualTo("pack-1")
        assertThat(first["file"]?.jsonPrimitive?.content).isEqualTo("0.webp")
        val second = SyncProtocol.json.parseToJsonElement(sent[1]).jsonObject
        assertThat(second["file"]?.jsonPrimitive?.content).isEqualTo("1.webp")
    }

    @Test fun `a failed send stops requesting, the next snapshot re-requests`() = runTest {
        stubReconcile()
        coEvery { repository.applyPhoneSyncedPacks(any(), any()) } returns listOf(
            StickerPackFileRef("pack-1", "0.webp"),
            StickerPackFileRef("pack-1", "1.webp"),
        )
        var sends = 0
        mirror.onStickerPacks(snapshot()) {
            sends++
            false
        }
        assertThat(sends).isEqualTo(1)
    }

    @Test fun `chunks assemble in order and the verified final chunk stores`() = runTest {
        val bytes = ByteArray(100) { (it % 251).toByte() }
        coEvery {
            repository.storeSyncedStickerFile("pack-1", "0.webp", any())
        } returns true

        mirror.onStickerPackFileChunk(chunk(0L, bytes.copyOfRange(0, 60), isFinal = false))
        mirror.onStickerPackFileChunk(
            chunk(
                offset = 60L,
                bytes = bytes.copyOfRange(60, 100),
                isFinal = true,
                sha256 = sha256Hex(bytes),
                sizeBytes = 100L,
            ),
        )

        coVerify(exactly = 1) {
            repository.storeSyncedStickerFile(
                "pack-1",
                "0.webp",
                match { it.contentEquals(bytes) },
            )
        }
    }

    @Test fun `an offset gap discards the assembly`() = runTest {
        val bytes = ByteArray(100) { 1 }
        mirror.onStickerPackFileChunk(chunk(0L, bytes.copyOfRange(0, 60), isFinal = false))
        // Offset 80 while 60 bytes are held: a gap.
        mirror.onStickerPackFileChunk(
            chunk(
                offset = 80L,
                bytes = bytes.copyOfRange(80, 100),
                isFinal = true,
                sha256 = sha256Hex(bytes),
                sizeBytes = 100L,
            ),
        )
        coVerify(exactly = 0) {
            repository.storeSyncedStickerFile(any(), any(), any())
        }
    }

    @Test fun `a digest mismatch on the final chunk does not store`() = runTest {
        val bytes = ByteArray(100) { 1 }
        mirror.onStickerPackFileChunk(
            chunk(
                offset = 0L,
                bytes = bytes,
                isFinal = true,
                sha256 = "b".repeat(64),
                sizeBytes = 100L,
            ),
        )
        coVerify(exactly = 0) {
            repository.storeSyncedStickerFile(any(), any(), any())
        }
    }

    @Test fun `a size mismatch on the final chunk does not store`() = runTest {
        val bytes = ByteArray(100) { 1 }
        mirror.onStickerPackFileChunk(
            chunk(
                offset = 0L,
                bytes = bytes,
                isFinal = true,
                sha256 = sha256Hex(bytes),
                sizeBytes = 101L,
            ),
        )
        coVerify(exactly = 0) {
            repository.storeSyncedStickerFile(any(), any(), any())
        }
    }

    @Test fun `an error drops the partial assembly`() = runTest {
        val bytes = ByteArray(100) { 1 }
        mirror.onStickerPackFileChunk(chunk(0L, bytes.copyOfRange(0, 60), isFinal = false))
        mirror.onStickerPackFileError(
            SyncProtocol.StickerPackFileError(
                packId = "pack-1",
                file = "0.webp",
                code = SyncProtocol.StickerPackFileError.STICKER_FILE_UNREADABLE,
                message = "gone",
            ),
        )
        // The tail alone, at its old offset, no longer completes
        // anything: with no buffer held it starts a fresh
        // assembly whose offset cannot match.
        mirror.onStickerPackFileChunk(
            chunk(
                offset = 60L,
                bytes = bytes.copyOfRange(60, 100),
                isFinal = true,
                sha256 = sha256Hex(bytes),
                sizeBytes = 100L,
            ),
        )
        coVerify(exactly = 0) {
            repository.storeSyncedStickerFile(any(), any(), any())
        }
    }

    // -- Tablet pack upload -------------------------------------------

    private fun localPack(
        source: StickerPackSource = StickerPackSource.IMPORTED,
    ) = StickerPack(
        id = "pack-1",
        title = "Cats",
        author = null,
        coverFile = "0.webp",
        source = source,
        createdAt = 5L,
        stickerCount = 1,
        items = listOf(StickerPackItem("0.webp", "😀", 0)),
    )

    @Test fun `connect announces a locally installed pack and serves its file`() = runTest {
        stubReconcile(packs = listOf(localPack()))
        val bytes = ByteArray(100) { 1 }
        coEvery { repository.readPackFile("pack-1", "0.webp") } returns bytes
        val sent = mutableListOf<String>()
        val send: suspend (String) -> Boolean = { text ->
            sent += text
            true
        }

        mirror.onConnected(send)

        assertThat(sent).hasSize(1)
        val announce = SyncProtocol.json.parseToJsonElement(sent[0]).jsonObject
        assertThat(announce["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_pack_upload")
        // The hub pulls the file; the mirror serves claimed bytes.
        mirror.onStickerPackFileRequest(
            SyncProtocol.StickerPackFileRequest("pack-1", "0.webp"),
            send,
        )
        assertThat(sent).hasSize(2)
        val chunk = SyncProtocol.json.parseToJsonElement(sent[1]).jsonObject
        assertThat(chunk["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_pack_file_chunk")
        assertThat(chunk["sha256"]?.jsonPrimitive?.content)
            .isEqualTo(sha256Hex(bytes))
        assertThat(chunk["size_bytes"]?.jsonPrimitive?.content).isEqualTo("100")

        // The hub confirms: the pack is marked PHONE.
        coEvery { repository.markPackSyncedFromHub("pack-1") } returns Unit
        mirror.onStickerPackUploadResult(
            SyncProtocol.StickerPackUploadResult(
                packId = "pack-1",
                ok = true,
                code = SyncProtocol.StickerPackUploadResult.INSTALLED,
            ),
        )
        coVerify(exactly = 1) { repository.markPackSyncedFromHub("pack-1") }
    }

    @Test fun `a file pull for an unannounced pack is refused`() = runTest {
        val sent = mutableListOf<String>()
        mirror.onStickerPackFileRequest(
            SyncProtocol.StickerPackFileRequest("pack-1", "0.webp"),
        ) { text ->
            sent += text
            true
        }
        assertThat(sent).hasSize(1)
        val error = SyncProtocol.json.parseToJsonElement(sent[0]).jsonObject
        assertThat(error["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_pack_file_error")
    }

    @Test fun `pending rename remove and reorder replay on connect`() = runTest {
        stubReconcile(
            pending = PendingStickerPackChanges(
                removedPackIds = listOf("pack-9"),
                renamedPacks = mapOf("pack-1" to "Dogs"),
                packOrder = listOf("pack-1", "pack-2"),
            ),
        )
        val sent = mutableListOf<String>()
        mirror.onConnected { text ->
            sent += text
            true
        }
        val types = sent.map {
            SyncProtocol.json.parseToJsonElement(it).jsonObject["type"]
                ?.jsonPrimitive?.content
        }
        assertThat(types).containsExactly(
            "remove_sticker_pack",
            "rename_sticker_pack",
            "reorder_sticker_packs",
        ).inOrder()

        // The hub's answers clear the pending records.
        coEvery {
            repository.clearPendingStickerPackRename("pack-1", "Dogs")
        } returns Unit
        coEvery { repository.clearPendingStickerPackRemoval("pack-9") } returns Unit
        coEvery {
            repository.clearPendingStickerPackOrder(listOf("pack-1", "pack-2"))
        } returns Unit
        mirror.onActionResult(
            SyncProtocol.ActionResult(
                action = "rename_sticker_pack",
                ok = true,
                packId = "pack-1",
            ),
        )
        mirror.onActionResult(
            SyncProtocol.ActionResult(
                action = "remove_sticker_pack",
                ok = true,
                packId = "pack-9",
            ),
        )
        mirror.onActionResult(
            SyncProtocol.ActionResult(action = "reorder_sticker_packs", ok = true),
        )
        coVerify(exactly = 1) {
            repository.clearPendingStickerPackRename("pack-1", "Dogs")
        }
        coVerify(exactly = 1) { repository.clearPendingStickerPackRemoval("pack-9") }
        coVerify(exactly = 1) {
            repository.clearPendingStickerPackOrder(listOf("pack-1", "pack-2"))
        }
    }

    @Test fun `pending reorder replays before uploads and carries Relay Mix spot`() =
        runTest {
            // A locally installed pack will announce (upload in
            // flight, hub may never answer) — the reorder must
            // still go out first, with Relay Mix's spot.
            stubReconcile(
                pending = PendingStickerPackChanges(
                    packOrder = listOf("pack-2", "pack-1"),
                ),
                packs = listOf(localPack()),
            )
            coEvery { repository.readPackFile("pack-1", "0.webp") } returns
                ByteArray(100) { 1 }
            val sent = mutableListOf<String>()
            mirror.onConnected { text ->
                sent += text
                true
            }
            val frames = sent.map {
                SyncProtocol.json.parseToJsonElement(it).jsonObject
            }
            assertThat(
                frames.map { it["type"]?.jsonPrimitive?.content },
            ).containsExactly(
                "reorder_sticker_packs",
                "sticker_pack_upload",
            ).inOrder()
            assertThat(
                frames[0]["builtin_after_pack_id"]?.jsonPrimitive?.content,
            ).isEqualTo("pack-1")
        }

    @Test fun `a conflicted pack is never announced and a refusal records the conflict`() =
        runTest {
            stubReconcile(
                pending = PendingStickerPackChanges(
                    conflictedPackIds = listOf("pack-1"),
                ),
                packs = listOf(localPack()),
            )
            val sent = mutableListOf<String>()
            mirror.onConnected { text ->
                sent += text
                true
            }
            assertThat(sent).isEmpty()

            coEvery { repository.markPackSyncConflict("pack-1") } returns Unit
            mirror.onStickerPackUploadResult(
                SyncProtocol.StickerPackUploadResult(
                    packId = "pack-1",
                    ok = false,
                    code = SyncProtocol.StickerPackUploadResult.CONFLICT,
                ),
            )
            coVerify(exactly = 1) { repository.markPackSyncConflict("pack-1") }
        }

    @Test fun `a queued replace re-announces with the replace flag`() = runTest {
        stubReconcile(
            pending = PendingStickerPackChanges(
                conflictedPackIds = listOf("pack-1"),
                conflictResolutions = mapOf(
                    "pack-1" to StickerPackConflictResolution.REPLACE_PHONE,
                ),
                promptedConflictPackIds = listOf("pack-1"),
            ),
            packs = listOf(localPack()),
        )
        coEvery { repository.readPackFile("pack-1", "0.webp") } returns
            ByteArray(100) { 1 }
        val sent = mutableListOf<String>()
        mirror.onConnected { text ->
            sent += text
            true
        }
        assertThat(sent).hasSize(1)
        val announce = SyncProtocol.json.parseToJsonElement(sent[0]).jsonObject
        assertThat(announce["type"]?.jsonPrimitive?.content)
            .isEqualTo("sticker_pack_upload")
        assertThat(announce["replace_existing"]?.jsonPrimitive?.content)
            .isEqualTo("true")
    }

    @Test fun `a PHONE pack is not announced`() = runTest {
        stubReconcile(packs = listOf(localPack(StickerPackSource.PHONE)))
        val sent = mutableListOf<String>()
        mirror.onConnected { text ->
            sent += text
            true
        }
        assertThat(sent).isEmpty()
    }

    @Test fun `hub sticker recents apply with the hub winning ties`() = runTest {
        coEvery {
            recentsStore.replaceStickersFromSync(any(), any(), any())
        } returns true
        mirror.onStickerRecents(
            SyncProtocol.StickerRecents(
                recents = listOf(
                    SyncProtocol.SyncedStickerRecent("pack-1", "0.webp", "😀"),
                ),
                updatedAt = 0L,
            ),
        )
        coVerify(exactly = 1) {
            recentsStore.replaceStickersFromSync(
                match { it.size == 1 && it[0].packId == "pack-1" },
                0L,
                true,
            )
        }
    }

    @Test fun `a newer local recents row pushes back to the hub`() = runTest {
        stubReconcile()
        coEvery {
            recentsStore.replaceStickersFromSync(any(), any(), any())
        } returns false
        every { recentsStore.stickerRecentsState } returns flowOf(
            StickerRecentsState(
                recents = listOf(
                    com.relay.sms.ui.components.StickerRecent(null, "12.webp", "😀"),
                ),
                updatedAt = 99L,
            ),
        )
        val sent = mutableListOf<String>()
        mirror.onConnected { text ->
            sent += text
            true
        }
        sent.clear()
        mirror.onStickerRecents(
            SyncProtocol.StickerRecents(recents = emptyList(), updatedAt = 10L),
        )
        assertThat(sent).hasSize(1)
        val frame = SyncProtocol.json.parseToJsonElement(sent[0]).jsonObject
        assertThat(frame["type"]?.jsonPrimitive?.content)
            .isEqualTo("set_sticker_recents")
        assertThat(frame["updated_at"]?.jsonPrimitive?.content).isEqualTo("99")
    }
}
