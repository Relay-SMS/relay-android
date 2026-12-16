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
import com.relay.sms.domain.stickers.StickerPackConflictResolution
import com.relay.sms.domain.stickers.StickerPackFileRef
import com.relay.sms.domain.stickers.StickerPackGate
import com.relay.sms.domain.stickers.StickerPackSource
import com.relay.sms.domain.stickers.StickerPackUploadStatus
import com.relay.sms.domain.stickers.SyncedStickerPack
import com.relay.sms.domain.stickers.SyncedStickerPackItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
            override fun isPro(): Boolean = true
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

        override suspend fun updatePackSource(id: String, source: String) {
            packs[id]?.let { packs[id] = it.copy(source = source) }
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

    @Test fun `a snapshot Signal key lands in the manifest and survives an older snapshot`() =
        runTest {
            val packId = "0123456789abcdef0123456789abcdef"
            val packKey = "cd".repeat(32)
            repository.applyPhoneSyncedPacks(
                listOf(syncedPack(id = packId).copy(signalPackKey = packKey)),
            )
            val manifest = File(packDir(packId), "manifest.json").readText()
            assertThat(manifest).contains(packKey)
            // An older hub omits the key: the stored source
            // is never erased by its absence.
            repository.applyPhoneSyncedPacks(listOf(syncedPack(id = packId)))
            assertThat(File(packDir(packId), "manifest.json").readText())
                .contains(packKey)
        }

    @Test fun `a snapshot Telegram set name lands in the manifest and survives an older snapshot`() =
        runTest {
            repository.applyPhoneSyncedPacks(
                listOf(syncedPack().copy(telegramSetName = "Cats_By_Example")),
            )
            val manifest = File(packDir("pack-1"), "manifest.json").readText()
            assertThat(manifest).contains("Cats_By_Example")
            assertThat(repository.findById("pack-1")?.telegramSetName)
                .isEqualTo("Cats_By_Example")
            // An older hub omits the name: the stored source
            // is never erased by its absence.
            repository.applyPhoneSyncedPacks(listOf(syncedPack()))
            assertThat(File(packDir("pack-1"), "manifest.json").readText())
                .contains("Cats_By_Example")
            assertThat(repository.findById("pack-1")?.telegramSetName)
                .isEqualTo("Cats_By_Example")
        }

    @Test fun `a malformed snapshot Telegram set name is dropped, pack still syncs`() =
        runTest {
            repository.applyPhoneSyncedPacks(
                listOf(syncedPack().copy(telegramSetName = "not a set name!")),
            )
            assertThat(dao.packs).containsKey("pack-1")
            assertThat(File(packDir("pack-1"), "manifest.json").readText())
                .doesNotContain("not a set name")
            assertThat(repository.findById("pack-1")?.telegramSetName).isNull()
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

    // -- Tablet pack upload -------------------------------------------

    private fun installLocalPack(
        id: String = "pack-1",
        title: String = "Cats",
        source: StickerPackSource = StickerPackSource.IMPORTED,
        files: List<Pair<String, ByteArray>> = listOf(
            "0.webp" to ByteArray(100) { 1 },
            "1.webp" to ByteArray(200) { 2 },
        ),
    ) {
        dao.packs[id] = StickerPackEntity(
            id = id,
            title = title,
            author = null,
            coverFile = files.first().first,
            source = source.name,
            createdAt = 1L,
            stickerCount = files.size,
        )
        files.forEachIndexed { index, (file, bytes) ->
            dao.items += StickerPackItemEntity(id, file, "😀", index)
            val dir = packDir(id).apply { mkdirs() }
            File(dir, file).writeBytes(bytes)
        }
    }

    @Test fun `identical local pack is adopted as PHONE, local title queues a rename`() = runTest {
        installLocalPack(title = "My Cats")

        val needs = repository.applyPhoneSyncedPacks(listOf(syncedPack()))

        assertThat(needs).isEmpty()
        val row = dao.packs.getValue("pack-1")
        assertThat(row.source).isEqualTo(StickerPackSource.PHONE.name)
        assertThat(row.title).isEqualTo("My Cats")
        assertThat(repository.pendingStickerPackChanges().renamedPacks)
            .containsExactly("pack-1", "My Cats")
        // The hub confirming the rename in a snapshot clears it.
        repository.applyPhoneSyncedPacks(listOf(syncedPack().copy(title = "My Cats")))
        assertThat(repository.pendingStickerPackChanges().renamedPacks).isEmpty()
    }

    @Test fun `different content on the same id records a conflict and stays local`() = runTest {
        installLocalPack(
            files = listOf("0.webp" to ByteArray(100) { 9 }, "1.webp" to ByteArray(200) { 2 }),
        )

        repository.applyPhoneSyncedPacks(listOf(syncedPack()))

        assertThat(dao.packs.getValue("pack-1").source)
            .isEqualTo(StickerPackSource.IMPORTED.name)
        assertThat(repository.pendingStickerPackChanges().conflictedPackIds)
            .containsExactly("pack-1")
        // The hub dropping its copy frees the pack to upload again.
        repository.applyPhoneSyncedPacks(emptyList())
        assertThat(repository.pendingStickerPackChanges().conflictedPackIds).isEmpty()
        assertThat(dao.packs).containsKey("pack-1")
    }

    @Test fun `rename and remove of a PHONE pack queue pending changes`() = runTest {
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        repository.renamePack("pack-1", "Dogs")
        assertThat(repository.pendingStickerPackChanges().renamedPacks)
            .containsExactly("pack-1", "Dogs")
        // A snapshot with the old title keeps the local rename.
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        assertThat(dao.packs.getValue("pack-1").title).isEqualTo("Dogs")
        assertThat(repository.pendingStickerPackChanges().renamedPacks)
            .containsExactly("pack-1", "Dogs")

        repository.removePack("pack-1")
        val pending = repository.pendingStickerPackChanges()
        assertThat(pending.removedPackIds).containsExactly("pack-1")
        assertThat(pending.renamedPacks).isEmpty()
        // Snapshot still listing it: no resurrection, tombstone stands.
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        assertThat(dao.packs).isEmpty()
        assertThat(repository.pendingStickerPackChanges().removedPackIds)
            .containsExactly("pack-1")
        // Snapshot without it: the hub confirmed, tombstone clears.
        repository.applyPhoneSyncedPacks(emptyList())
        assertThat(repository.pendingStickerPackChanges().removedPackIds).isEmpty()
    }

    @Test fun `snapshot order applies, pending reorder wins until confirmed`() = runTest {
        val packA = syncedPack(id = "pack-a")
        val packB = syncedPack(id = "pack-b")
        repository.applyPhoneSyncedPacks(listOf(packA, packB), listOf("pack-b", "pack-a"))
        assertThat(repository.observeAll().first().map { it.id })
            .containsExactly("pack-b", "pack-a").inOrder()

        repository.reorderPacks(listOf("pack-a", "pack-b"))
        assertThat(repository.pendingStickerPackChanges().packOrder)
            .containsExactly("pack-a", "pack-b").inOrder()
        // An unconfirmed snapshot order does not override the pending one.
        repository.applyPhoneSyncedPacks(listOf(packA, packB), listOf("pack-b", "pack-a"))
        assertThat(repository.pendingStickerPackChanges().packOrder)
            .containsExactly("pack-a", "pack-b").inOrder()
        // The hub echoing the pending order confirms and clears it.
        repository.applyPhoneSyncedPacks(listOf(packA, packB), listOf("pack-a", "pack-b"))
        assertThat(repository.pendingStickerPackChanges().packOrder).isNull()
    }

    @Test fun `mergeSnapshotOrder keeps local-only packs in place`() {
        assertThat(
            mergeSnapshotOrder(
                previousOrder = listOf("mine", "pack-a", "pack-b"),
                snapshotOrder = listOf("pack-b", "pack-a"),
                localOnlyIds = setOf("mine"),
            ),
        ).containsExactly("mine", "pack-b", "pack-a").inOrder()
    }

    @Test fun `upload check distinguishes absent identical conflict invalid`() = runTest {
        assertThat(repository.checkUploadedPack(syncedPack()))
            .isEqualTo(StickerPackUploadStatus.ABSENT)
        installLocalPack()
        assertThat(repository.checkUploadedPack(syncedPack()))
            .isEqualTo(StickerPackUploadStatus.IDENTICAL)
        val different = syncedPack(
            files = listOf("0.webp" to ByteArray(100) { 7 }, "1.webp" to ByteArray(200) { 2 }),
        )
        assertThat(repository.checkUploadedPack(different))
            .isEqualTo(StickerPackUploadStatus.CONFLICT)
        val noDigest = syncedPack().copy(
            items = syncedPack().items.map { it.copy(sha256 = null) },
        )
        assertThat(repository.checkUploadedPack(noDigest))
            .isEqualTo(StickerPackUploadStatus.INVALID)
        val unsafe = syncedPack(id = "../escape")
        assertThat(repository.checkUploadedPack(unsafe))
            .isEqualTo(StickerPackUploadStatus.INVALID)
    }

    @Test fun `installUploadedPack installs, is idempotent, and refuses conflicts`() = runTest {
        val bytes = mapOf(
            "0.webp" to ByteArray(100) { 1 },
            "1.webp" to ByteArray(200) { 2 },
        )
        assertThat(repository.installUploadedPack(syncedPack(), bytes)).isTrue()
        val row = dao.packs.getValue("pack-1")
        assertThat(row.source).isEqualTo(StickerPackSource.RECEIVED.name)
        assertThat(File(packDir("pack-1"), "0.webp").readBytes())
            .isEqualTo(ByteArray(100) { 1 })

        // Re-install of the identical pack refreshes metadata only.
        assertThat(
            repository.installUploadedPack(syncedPack().copy(title = "Dogs"), emptyMap()),
        ).isTrue()
        assertThat(dao.packs.getValue("pack-1").title).isEqualTo("Dogs")
        assertThat(dao.packs.getValue("pack-1").source)
            .isEqualTo(StickerPackSource.RECEIVED.name)

        // Different content under the same id never overwrites.
        val different = syncedPack(
            files = listOf("0.webp" to ByteArray(100) { 7 }, "1.webp" to ByteArray(200) { 2 }),
        )
        assertThat(
            repository.installUploadedPack(
                different,
                mapOf("0.webp" to ByteArray(100) { 7 }, "1.webp" to ByteArray(200) { 2 }),
            ),
        ).isFalse()
        assertThat(File(packDir("pack-1"), "0.webp").readBytes())
            .isEqualTo(ByteArray(100) { 1 })
    }

    @Test fun `installUploadedPack refuses bytes that do not match the announcement`() = runTest {
        val wrong = mapOf(
            "0.webp" to ByteArray(100) { 9 },
            "1.webp" to ByteArray(200) { 2 },
        )
        assertThat(repository.installUploadedPack(syncedPack(), wrong)).isFalse()
        assertThat(dao.packs).isEmpty()
        assertThat(packDir("pack-1").exists()).isFalse()
    }

    @Test fun `hub-side write-backs apply without pending records`() = runTest {
        installLocalPack(id = "pack-a", title = "A")
        installLocalPack(id = "pack-b", title = "B")
        assertThat(repository.renamePackFromSync("pack-a", "A2")).isTrue()
        assertThat(repository.renamePackFromSync("nope", "X")).isFalse()
        repository.reorderPacksFromSync(listOf("pack-b", "unknown"))
        assertThat(repository.pendingStickerPackChanges().renamedPacks).isEmpty()
        assertThat(repository.pendingStickerPackChanges().packOrder).isNull()
        assertThat(repository.removePackFromSync("pack-a")).isTrue()
        // Idempotent: already gone still answers true.
        assertThat(repository.removePackFromSync("pack-a")).isTrue()
        assertThat(repository.pendingStickerPackChanges().removedPackIds).isEmpty()
    }

    @Test fun `markPackSyncedFromHub sources the pack as PHONE and readPackFile serves it`() =
        runTest {
            installLocalPack()
            assertThat(repository.readPackFile("pack-1", "0.webp"))
                .isEqualTo(ByteArray(100) { 1 })
            assertThat(repository.readPackFile("pack-1", "evil.webp")).isNull()
            assertThat(repository.readPackFile("../escape", "0.webp")).isNull()
            repository.markPackSyncConflict("pack-1")
            repository.markPackSyncedFromHub("pack-1")
            assertThat(dao.packs.getValue("pack-1").source)
                .isEqualTo(StickerPackSource.PHONE.name)
            assertThat(repository.pendingStickerPackChanges().conflictedPackIds).isEmpty()
        }

    // -- Conflict resolution ------------------------------------------

    private suspend fun installConflictedPack() {
        installLocalPack(
            files = listOf(
                "0.webp" to ByteArray(100) { 9 },
                "1.webp" to ByteArray(200) { 2 },
            ),
        )
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        assertThat(repository.pendingStickerPackChanges().conflictedPackIds)
            .containsExactly("pack-1")
    }

    @Test fun `keep phone discards the local copy without a tombstone`() = runTest {
        installConflictedPack()

        assertThat(
            repository.resolveStickerPackConflict(
                "pack-1",
                StickerPackConflictResolution.KEEP_PHONE,
            ),
        ).isTrue()

        assertThat(dao.packs).isEmpty()
        assertThat(packDir("pack-1").exists()).isFalse()
        val pending = repository.pendingStickerPackChanges()
        assertThat(pending.conflictedPackIds).isEmpty()
        // No tombstone: the phone's pack must mirror down,
        // never be removed from the hub.
        assertThat(pending.removedPackIds).isEmpty()
        val needs = repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        assertThat(needs).isNotEmpty()
        assertThat(dao.packs.getValue("pack-1").source)
            .isEqualTo(StickerPackSource.PHONE.name)
    }

    @Test fun `keep both re-ids the local copy and frees the phone pack`() = runTest {
        installConflictedPack()

        assertThat(
            repository.resolveStickerPackConflict(
                "pack-1",
                StickerPackConflictResolution.KEEP_BOTH,
            ),
        ).isTrue()

        assertThat(dao.packs).doesNotContainKey("pack-1")
        val copy = dao.packs.values.single()
        assertThat(copy.title).isEqualTo("Cats (2)")
        assertThat(copy.source).isEqualTo(StickerPackSource.IMPORTED.name)
        assertThat(File(packDir(copy.id), "0.webp").readBytes())
            .isEqualTo(ByteArray(100) { 9 })
        assertThat(repository.pendingStickerPackChanges().conflictedPackIds)
            .isEmpty()
        // The phone's pack now mirrors down beside the copy.
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        assertThat(dao.packs.keys).containsExactly("pack-1", copy.id)
        assertThat(dao.packs.getValue("pack-1").source)
            .isEqualTo(StickerPackSource.PHONE.name)
    }

    @Test fun `replace queues durably and prompted survives until resolved`() = runTest {
        installConflictedPack()
        repository.markStickerPackConflictPrompted("pack-1")
        assertThat(
            repository.resolveStickerPackConflict(
                "pack-1",
                StickerPackConflictResolution.REPLACE_PHONE,
            ),
        ).isTrue()

        val pending = repository.pendingStickerPackChanges()
        assertThat(pending.conflictedPackIds).containsExactly("pack-1")
        assertThat(pending.promptedConflictPackIds).containsExactly("pack-1")
        assertThat(pending.conflictResolutions).containsExactly(
            "pack-1",
            StickerPackConflictResolution.REPLACE_PHONE,
        )
        // A snapshot still listing the hub's different pack
        // keeps the queued choice (offline queue replay).
        repository.applyPhoneSyncedPacks(listOf(syncedPack()))
        assertThat(repository.pendingStickerPackChanges().conflictResolutions)
            .containsKey("pack-1")
        // The hub confirming the replace clears everything.
        repository.markPackSyncedFromHub("pack-1")
        val cleared = repository.pendingStickerPackChanges()
        assertThat(cleared.conflictedPackIds).isEmpty()
        assertThat(cleared.conflictResolutions).isEmpty()
        assertThat(cleared.promptedConflictPackIds).isEmpty()
    }

    @Test fun `resolving a pack that is not conflicted is a no-op`() = runTest {
        installLocalPack()
        assertThat(
            repository.resolveStickerPackConflict(
                "pack-1",
                StickerPackConflictResolution.KEEP_PHONE,
            ),
        ).isFalse()
        assertThat(dao.packs).containsKey("pack-1")
    }

    @Test fun `explicit replace overwrites the hub pack, plain upload never does`() =
        runTest {
            installLocalPack()
            val different = syncedPack(
                files = listOf(
                    "0.webp" to ByteArray(100) { 7 },
                    "1.webp" to ByteArray(200) { 2 },
                ),
            ).copy(title = "Dogs")
            val bytes = mapOf(
                "0.webp" to ByteArray(100) { 7 },
                "1.webp" to ByteArray(200) { 2 },
            )
            assertThat(repository.checkUploadedPack(different, replaceExisting = true))
                .isEqualTo(StickerPackUploadStatus.ABSENT)
            assertThat(
                repository.installUploadedPack(different, bytes, replaceExisting = true),
            ).isTrue()
            assertThat(dao.packs.getValue("pack-1").title).isEqualTo("Dogs")
            assertThat(File(packDir("pack-1"), "0.webp").readBytes())
                .isEqualTo(ByteArray(100) { 7 })
            // Stale files from the replaced pack do not linger
            // and no staging dirs remain.
            val packsRoot = File(tempDir, "sticker_packs")
            assertThat(packsRoot.list()?.toList()).containsExactly("pack-1")
        }

    @Test fun `replace with mismatched bytes leaves the hub pack untouched`() = runTest {
        installLocalPack()
        val different = syncedPack(
            files = listOf(
                "0.webp" to ByteArray(100) { 7 },
                "1.webp" to ByteArray(200) { 2 },
            ),
        )
        assertThat(
            repository.installUploadedPack(
                different,
                mapOf(
                    "0.webp" to ByteArray(100) { 3 },
                    "1.webp" to ByteArray(200) { 2 },
                ),
                replaceExisting = true,
            ),
        ).isFalse()
        assertThat(File(packDir("pack-1"), "0.webp").readBytes())
            .isEqualTo(ByteArray(100) { 1 })
    }
}
