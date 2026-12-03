/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.AppDatabase
import com.relay.sms.data.local.db.dao.StickerPackDao
import com.relay.sms.data.local.db.entity.StickerPackEntity
import com.relay.sms.data.local.db.entity.StickerPackItemEntity
import com.relay.sms.domain.stickers.StickerPackFileRef
import com.relay.sms.domain.stickers.StickerPackGate
import com.relay.sms.domain.stickers.StickerPackSource
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.SyncedStickerPackItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest

/**
 * Sticker Round B — the linked device's pack mirror in the
 * store: a hub snapshot upserts PHONE packs and reports the
 * files still needed, a PHONE pack absent from the snapshot
 * leaves, a local removal tombstones (no resurrection), a
 * locally imported pack is never touched, and synced bytes
 * only land in a listed PHONE pack file. In-memory fake DAO +
 * real temp `filesDir` — plain JVM.
 */
class SyncedStickerPackMirrorTest {

    @TempDir
    lateinit var tempDir: File

    private val context = mockk<Context>()
    private val dao = FakeStickerPackDao()
    private val repository = StickerPackRepositoryImpl(
        context = context,
        database = mockk<AppDatabase>(),
        dao = dao,
        gate = object : StickerPackGate {
            override fun canAddStickerPack(): Boolean = true
        },
        io = Dispatchers.Unconfined,
    )

    @BeforeEach
    fun stubFilesDir() {
        every { context.filesDir } returns tempDir
    }

    private class FakeStickerPackDao : StickerPackDao {
        val packs = mutableMapOf<String, StickerPackEntity>()
        val items = mutableListOf<StickerPackItemEntity>()

        override fun observeAllPacks(): Flow<List<StickerPackEntity>> =
            MutableStateFlow(packs.values.toList())

        override fun observeAllItems(): Flow<List<StickerPackItemEntity>> =
            MutableStateFlow(items.toList())

        override suspend fun allPackIds(): List<String> = packs.keys.toList()

        override suspend fun allPacks(): List<StickerPackEntity> = packs.values.toList()

        override suspend fun allItems(): List<StickerPackItemEntity> = items.toList()

        override suspend fun findPackById(id: String): StickerPackEntity? = packs[id]

        override suspend fun itemsForPack(packId: String): List<StickerPackItemEntity> =
            items.filter { it.packId == packId }.sortedBy { it.sortOrder }

        override suspend fun insertPack(pack: StickerPackEntity) {
            packs[pack.id] = pack
        }

        override suspend fun insertItems(items: List<StickerPackItemEntity>) {
            this.items += items
        }

        override suspend fun updatePackTitle(id: String, title: String) {
            packs[id]?.let { packs[id] = it.copy(title = title) }
        }

        override suspend fun deletePackById(id: String) {
            packs.remove(id)
            items.removeAll { it.packId == id }
        }
    }

    private fun syncedPack(
        id: String = "pack-1",
        files: List<Pair<String, ByteArray>> = listOf(
            "0.webp" to ByteArray(100) { 1 },
            "1.webp" to ByteArray(200) { 2 },
        ),
    ) = SyncedStickerPack(
        id = id,
        title = "Cats",
        author = "Kristin",
        coverFile = files.first().first,
        createdAt = 1_732_800_000_000L,
        items = files.map { (file, bytes) ->
            SyncedStickerPackItem(
                file = file,
                emoji = "😀",
                sizeBytes = bytes.size.toLong(),
                sha256 = sha256Hex(bytes),
            )
        },
    )

    private fun packDir(id: String) = File(tempDir, "sticker_packs/$id")

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test fun `snapshot upserts a PHONE pack and reports every file missing`() = runTest {
        val needs = repository.applyPhoneSyncedPacks(listOf(syncedPack()))

        assertThat(needs).containsExactly(
            StickerPackFileRef("pack-1", "0.webp"),
            StickerPackFileRef("pack-1", "1.webp"),
        ).inOrder()
        val row = dao.packs.getValue("pack-1")
        assertThat(row.source).isEqualTo(StickerPackSource.PHONE.name)
        assertThat(row.title).isEqualTo("Cats")
        assertThat(row.coverFile).isEqualTo("0.webp")
        assertThat(dao.items.map { it.file }).containsExactly("0.webp", "1.webp").inOrder()
        assertThat(File(packDir("pack-1"), "manifest.json").exists()).isTrue()
    }

    @Test fun `a file already present with the claimed digest is not re-requested`() = runTest {
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        assertThat(
            repository.storeSyncedStickerFile("pack-1", "0.webp", ByteArray(100) { 1 }),
        ).isTrue()

        val needs = repository.applyPhoneSyncedPacks(listOf(syncedPack()))

        assertThat(needs).containsExactly(StickerPackFileRef("pack-1", "1.webp"))
    }

    @Test fun `a stale local file is re-requested`() = runTest {
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        // Same size, different bytes: the digest gives it away.
        repository.storeSyncedStickerFile("pack-1", "0.webp", ByteArray(100) { 9 })

        val needs = repository.applyPhoneSyncedPacks(listOf(syncedPack()))

        assertThat(needs).contains(StickerPackFileRef("pack-1", "0.webp"))
    }

    @Test fun `a PHONE pack absent from the snapshot leaves with its files`() = runTest {
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        repository.storeSyncedStickerFile("pack-1", "0.webp", ByteArray(100) { 1 })
        assertThat(packDir("pack-1").exists()).isTrue()

        val needs = repository.applyPhoneSyncedPacks(emptyList())

        assertThat(needs).isEmpty()
        assertThat(dao.packs).isEmpty()
        assertThat(packDir("pack-1").exists()).isFalse()
    }

    @Test fun `removing a PHONE pack tombstones it against the next snapshot`() = runTest {
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        repository.removePack("pack-1")
        assertThat(dao.packs).isEmpty()

        val needs = repository.applyPhoneSyncedPacks(listOf(syncedPack()))

        assertThat(needs).isEmpty()
        assertThat(dao.packs).isEmpty()
    }

    @Test fun `a locally imported pack is never touched, even on an id collision`() = runTest {
        dao.packs["pack-1"] = StickerPackEntity(
            id = "pack-1",
            title = "My Cats",
            author = null,
            coverFile = "0.webp",
            source = StickerPackSource.IMPORTED.name,
            createdAt = 1L,
            stickerCount = 1,
        )
        dao.items += StickerPackItemEntity("pack-1", "0.webp", "🐱", 0)

        val needs = repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        // And an empty snapshot does not delete it either.
        val needsAfterEmpty = repository.applyPhoneSyncedPacks(emptyList())

        assertThat(needs).isEmpty()
        assertThat(needsAfterEmpty).isEmpty()
        assertThat(dao.packs.getValue("pack-1").title).isEqualTo("My Cats")
        assertThat(dao.packs.getValue("pack-1").source)
            .isEqualTo(StickerPackSource.IMPORTED.name)
    }

    @Test fun `an invalid synced pack is skipped`() = runTest {
        val bad = syncedPack(id = "../escape")
        val needs = repository.applyPhoneSyncedPacks(listOf(bad))
        assertThat(needs).isEmpty()
        assertThat(dao.packs).isEmpty()
    }

    @Test fun `storeSyncedStickerFile only lands in a listed PHONE pack file`() = runTest {
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))

        assertThat(
            repository.storeSyncedStickerFile("pack-1", "0.webp", ByteArray(100) { 1 }),
        ).isTrue()
        assertThat(File(packDir("pack-1"), "0.webp").readBytes())
            .isEqualTo(ByteArray(100) { 1 })
        // Unlisted file, unknown pack, unsafe name, empty bytes.
        assertThat(
            repository.storeSyncedStickerFile("pack-1", "evil.webp", ByteArray(10)),
        ).isFalse()
        assertThat(
            repository.storeSyncedStickerFile("nope", "0.webp", ByteArray(10)),
        ).isFalse()
        assertThat(
            repository.storeSyncedStickerFile("../escape", "0.webp", ByteArray(10)),
        ).isFalse()
        assertThat(
            repository.storeSyncedStickerFile("pack-1", "1.webp", ByteArray(0)),
        ).isFalse()
    }

    @Test fun `storeSyncedStickerFile refuses a locally imported pack`() = runTest {
        dao.packs["pack-1"] = StickerPackEntity(
            id = "pack-1",
            title = "My Cats",
            author = null,
            coverFile = "0.webp",
            source = StickerPackSource.IMPORTED.name,
            createdAt = 1L,
            stickerCount = 1,
        )
        dao.items += StickerPackItemEntity("pack-1", "0.webp", "🐱", 0)

        assertThat(
            repository.storeSyncedStickerFile("pack-1", "0.webp", ByteArray(100) { 1 }),
        ).isFalse()
    }
}
