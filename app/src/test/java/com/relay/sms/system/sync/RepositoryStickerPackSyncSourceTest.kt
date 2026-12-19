/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.domain.stickers.StickerPackSource
import com.relay.sms.domain.stickers.StickerPackUploadStatus
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.SyncedStickerPackItem
import com.relay.sms.stickers.BuiltinStickerPackStore
import com.relay.sms.sync.AttachmentOpenResult
import com.relay.sms.sync.StickerPackSyncSource
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.ui.components.PickerRecentsStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest

/**
 * Sticker Round B — the hub glue: installed packs map to the
 * wire snapshot (size + SHA-256 per sticker, cover fallback,
 * unreadable stickers and packs left out), and the file-open
 * membership guard (only a listed sticker of a known pack
 * opens; unsafe names answer Unknown like any other miss).
 * Real temp `filesDir` — file IO is plain JVM.
 */
class RepositoryStickerPackSyncSourceTest {

    @TempDir
    lateinit var tempDir: File

    private val context = mockk<Context>()
    private val repository = mockk<StickerPackRepository>()
    private val builtinStore = mockk<BuiltinStickerPackStore>()
    private val recentsStore = mockk<PickerRecentsStore>()
    private val source = RepositoryStickerPackSyncSource(
        context,
        repository,
        builtinStore,
        recentsStore,
    )

    @BeforeEach
    fun stubFilesDir() {
        every { context.filesDir } returns tempDir
        every { builtinStore.position } returns
            kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    }

    private fun pack(
        id: String = "pack-1",
        coverFile: String = "0.webp",
        files: List<String> = listOf("0.webp", "1.webp"),
    ) = StickerPack(
        id = id,
        title = "Cats",
        author = "Kristin",
        coverFile = coverFile,
        source = StickerPackSource.IMPORTED,
        createdAt = 1_732_800_000_000L,
        stickerCount = files.size,
        items = files.mapIndexed { index, file ->
            StickerPackItem(file = file, emoji = "😀", sortOrder = index)
        },
    )

    private fun writeSticker(packId: String, file: String, bytes: ByteArray): File {
        val dir = File(tempDir, "sticker_packs/$packId").apply { mkdirs() }
        return File(dir, file).apply { writeBytes(bytes) }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test fun `snapshot maps packs with size and digest per sticker`() = runTest {
        val first = ByteArray(100) { 1 }
        val second = ByteArray(200) { 2 }
        writeSticker("pack-1", "0.webp", first)
        writeSticker("pack-1", "1.webp", second)
        coEvery { repository.observeAll() } returns flowOf(listOf(pack()))

        val snapshot = source.stickerPacks()

        assertThat(snapshot.packs).hasSize(1)
        assertThat(snapshot.order).containsExactly("pack-1")
        val wire = snapshot.packs.single()
        assertThat(wire.id).isEqualTo("pack-1")
        assertThat(wire.title).isEqualTo("Cats")
        assertThat(wire.author).isEqualTo("Kristin")
        assertThat(wire.coverFile).isEqualTo("0.webp")
        assertThat(wire.createdAt).isEqualTo(1_732_800_000_000L)
        assertThat(wire.stickers.map { it.file }).containsExactly("0.webp", "1.webp").inOrder()
        assertThat(wire.stickers[0].sizeBytes).isEqualTo(100L)
        assertThat(wire.stickers[0].sha256).isEqualTo(sha256Hex(first))
        assertThat(wire.stickers[1].sizeBytes).isEqualTo(200L)
        assertThat(wire.stickers[1].sha256).isEqualTo(sha256Hex(second))
    }

    @Test fun `snapshot omits unreadable stickers, falls the cover back, drops empty packs`() = runTest {
        writeSticker("pack-1", "1.webp", ByteArray(50) { 3 })
        // pack-1's cover (0.webp) is missing; pack-2 has no files at all.
        coEvery { repository.observeAll() } returns flowOf(
            listOf(pack(), pack(id = "pack-2")),
        )

        val snapshot = source.stickerPacks()

        assertThat(snapshot.packs.map { it.id }).containsExactly("pack-1")
        val wire = snapshot.packs.single()
        assertThat(wire.stickers.map { it.file }).containsExactly("1.webp")
        assertThat(wire.coverFile).isEqualTo("1.webp")
    }

    @Test fun `snapshot of no packs is the empty set`() = runTest {
        coEvery { repository.observeAll() } returns flowOf(emptyList())
        assertThat(source.stickerPacks().packs).isEmpty()
    }

    @Test fun `openStickerPackFile opens a listed sticker`() = runTest {
        val bytes = ByteArray(64) { 7 }
        writeSticker("pack-1", "0.webp", bytes)
        coEvery { repository.findById("pack-1") } returns pack()

        val opened = source.openStickerPackFile("pack-1", "0.webp")

        assertThat(opened).isInstanceOf(AttachmentOpenResult.Opened::class.java)
        val data = (opened as AttachmentOpenResult.Opened).data
        assertThat(data.sizeBytes).isEqualTo(64L)
        assertThat(data.stream.use { it.readBytes() }).isEqualTo(bytes)
    }

    @Test fun `openStickerPackFile answers Unknown outside the snapshot`() = runTest {
        coEvery { repository.findById("pack-1") } returns pack()
        coEvery { repository.findById("nope") } returns null

        // Unknown pack, unlisted file, unsafe names — one answer.
        assertThat(source.openStickerPackFile("nope", "0.webp"))
            .isEqualTo(AttachmentOpenResult.Unknown)
        assertThat(source.openStickerPackFile("pack-1", "manifest.json"))
            .isEqualTo(AttachmentOpenResult.Unknown)
        assertThat(source.openStickerPackFile("../escape", "0.webp"))
            .isEqualTo(AttachmentOpenResult.Unknown)
        assertThat(source.openStickerPackFile("pack-1", "../0.webp"))
            .isEqualTo(AttachmentOpenResult.Unknown)
    }

    @Test fun `openStickerPackFile answers Unreadable for a listed file that is gone`() = runTest {
        coEvery { repository.findById("pack-1") } returns pack()
        assertThat(source.openStickerPackFile("pack-1", "0.webp"))
            .isEqualTo(AttachmentOpenResult.Unreadable)
    }

    private fun wirePack() = SyncProtocol.SyncedStickerPack(
        id = "pack-1",
        title = "Cats",
        author = "Kristin",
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
    )

    private fun domainPack() = SyncedStickerPack(
        id = "pack-1",
        title = "Cats",
        author = "Kristin",
        coverFile = "0.webp",
        createdAt = 1_732_800_000_000L,
        items = listOf(
            SyncedStickerPackItem(
                file = "0.webp",
                emoji = "😀",
                sizeBytes = 100L,
                sha256 = "a".repeat(64),
            ),
        ),
    )

    @Test fun `upload plans map repository statuses and identical applies metadata`() = runTest {
        coEvery { repository.checkUploadedPack(domainPack(), false) } returnsMany listOf(
            StickerPackUploadStatus.ABSENT,
            StickerPackUploadStatus.IDENTICAL,
            StickerPackUploadStatus.CONFLICT,
            StickerPackUploadStatus.INVALID,
        )
        coEvery {
            repository.installUploadedPack(domainPack(), emptyMap(), false)
        } returns true

        assertThat(source.planStickerPackUpload(wirePack()))
            .isEqualTo(StickerPackSyncSource.UploadPlan.PullFiles)
        assertThat(source.planStickerPackUpload(wirePack()))
            .isEqualTo(StickerPackSyncSource.UploadPlan.AlreadyPresent)
        assertThat(source.planStickerPackUpload(wirePack()))
            .isEqualTo(StickerPackSyncSource.UploadPlan.Conflict)
        assertThat(source.planStickerPackUpload(wirePack()))
            .isEqualTo(StickerPackSyncSource.UploadPlan.Invalid)
        coVerify(exactly = 1) {
            repository.installUploadedPack(domainPack(), emptyMap(), false)
        }
    }

    @Test fun `upload install and write-backs delegate to the repository`() = runTest {
        val bytes = mapOf("0.webp" to ByteArray(100) { 1 })
        coEvery { repository.installUploadedPack(domainPack(), bytes, false) } returns true
        coEvery { repository.renamePackFromSync("pack-1", "Dogs") } returns true
        coEvery { repository.removePackFromSync("pack-1") } returns true
        coEvery {
            repository.reorderPacksFromSync(listOf("pack-2", "pack-1"))
        } returns Unit

        assertThat(source.installUploadedStickerPack(wirePack(), bytes)).isTrue()
        assertThat(source.renameStickerPack("pack-1", "Dogs")).isTrue()
        assertThat(source.removeStickerPack("pack-1")).isTrue()
        every { builtinStore.setPosition("pack-2") } returns Unit
        assertThat(
            source.reorderStickerPacks(listOf("pack-2", "pack-1"), "pack-2"),
        ).isTrue()
        io.mockk.verify(exactly = 1) { builtinStore.setPosition("pack-2") }
        coVerify(exactly = 1) { repository.installUploadedPack(domainPack(), bytes, false) }
        coVerify(exactly = 1) { repository.renamePackFromSync("pack-1", "Dogs") }
        coVerify(exactly = 1) { repository.removePackFromSync("pack-1") }
        coVerify(exactly = 1) {
            repository.reorderPacksFromSync(listOf("pack-2", "pack-1"))
        }
    }
}
