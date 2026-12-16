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
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.stickers.StickerPack
import com.relay.sms.domain.stickers.StickerPackGate
import com.relay.sms.domain.stickers.StickerPackInstallSource
import com.relay.sms.domain.stickers.StickerPackItem
import com.relay.sms.domain.stickers.StickerPackSource
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.Executor

/**
 * The creation gate at the store (Kristin 2026-12-14):
 * custom-pack creation (own ZIP / images) is Pro only,
 * refused with nothing written; Signal, Telegram and
 * received packs install on Free at any count; existing
 * packs stay manageable after a lapse. In-memory fake DAO
 * + real temp `filesDir` — plain JVM.
 */
class StickerPackInstallGateTest {

    @TempDir
    lateinit var tempDir: File

    private var pro = false
    private val context = mockk<Context>()
    private val dao = FakeStickerPackDao()
    private val repository = StickerPackRepositoryImpl(
        context = context,
        database = database(),
        dao = dao,
        gate = object : StickerPackGate {
            override fun isPro(): Boolean = pro
        },
        io = Dispatchers.Unconfined,
    )

    @BeforeEach
    fun stubFilesDir() {
        every { context.filesDir } returns tempDir
    }

    /** Room 2.8 `withTransaction` on a mock needs all five stubs. */
    private fun database(): AppDatabase {
        val db = mockk<AppDatabase>()
        every { db.transactionExecutor } returns Executor { it.run() }
        every { db.suspendingTransactionContext } returns ThreadLocal()
        every { db.beginTransaction() } just Runs
        every { db.setTransactionSuccessful() } just Runs
        every { db.endTransaction() } just Runs
        return db
    }

    private class FakeStickerPackDao : StickerPackDao {
        val packs = mutableMapOf<String, StickerPackEntity>()
        val items = mutableListOf<StickerPackItemEntity>()

        override fun observeAllPacks(): Flow<List<StickerPackEntity>> =
            MutableStateFlow(packs.values.toList())

        override fun observeAllItems(): Flow<List<StickerPackItemEntity>> =
            MutableStateFlow(items.toList())

        override suspend fun allPackIds(): List<String> = packs.keys.toList()

        override suspend fun allPacks(): List<StickerPackEntity> =
            packs.values.toList()

        override suspend fun allItems(): List<StickerPackItemEntity> =
            items.toList()

        override suspend fun findPackById(id: String): StickerPackEntity? =
            packs[id]

        override suspend fun itemsForPack(
            packId: String,
        ): List<StickerPackItemEntity> =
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

    private fun pack(id: String) = StickerPack(
        id = id,
        title = "Pack $id",
        author = null,
        coverFile = "0.webp",
        source = StickerPackSource.IMPORTED,
        createdAt = 1L,
        stickerCount = 1,
        items = listOf(StickerPackItem("0.webp", "😀", 0)),
    )

    private suspend fun install(
        id: String,
        source: StickerPackInstallSource,
    ): StickerPackRepository.InstallResult = repository.installAssembledPack(
        pack = pack(id),
        stickerBytes = mapOf("0.webp" to ByteArray(16) { 1 }),
        source = source,
    )

    @Test
    fun `custom creation on free is refused and writes nothing`() = runTest {
        val result = install("mine", StickerPackInstallSource.CUSTOM_CREATION)
        assertThat(result)
            .isEqualTo(StickerPackRepository.InstallResult.GateRefused)
        assertThat(dao.packs).isEmpty()
        assertThat(File(tempDir, "sticker_packs/mine").exists()).isFalse()
    }

    @Test
    fun `custom creation on pro installs`() = runTest {
        pro = true
        val result = install("mine", StickerPackInstallSource.CUSTOM_CREATION)
        assertThat(result)
            .isInstanceOf(StickerPackRepository.InstallResult.Installed::class.java)
        assertThat(dao.packs.keys).containsExactly("mine")
    }

    @Test
    fun `signal telegram and received packs install on free at any count`() =
        runTest {
            val sources = listOf(
                StickerPackInstallSource.SIGNAL_LINK,
                StickerPackInstallSource.TELEGRAM_LINK,
                StickerPackInstallSource.RECEIVED_PACK,
                // A fourth, over the Free limit: still installs
                // (the drawer overlay covers it), never refused.
                StickerPackInstallSource.RECEIVED_PACK,
            )
            sources.forEachIndexed { index, source ->
                val result = install("pack-$index", source)
                assertThat(result).isInstanceOf(
                    StickerPackRepository.InstallResult.Installed::class.java,
                )
            }
            assertThat(dao.packs).hasSize(4)
        }

    @Test
    fun `reinstalling a Telegram pack backfills its set name, never erases it`() =
        runTest {
            // Installed before set names were stored.
            install("cats", StickerPackInstallSource.TELEGRAM_LINK)
            assertThat(repository.findById("cats")?.telegramSetName).isNull()
            val again = repository.installAssembledPack(
                pack = pack("cats").copy(telegramSetName = "Cats_By_Example"),
                stickerBytes = mapOf("0.webp" to ByteArray(16) { 1 }),
                source = StickerPackInstallSource.TELEGRAM_LINK,
            )
            val already = again as StickerPackRepository.InstallResult.AlreadyInstalled
            assertThat(already.pack.telegramSetName).isEqualTo("Cats_By_Example")
            assertThat(repository.findById("cats")?.telegramSetName)
                .isEqualTo("Cats_By_Example")
            // A later reinstall carrying no name keeps the stored one.
            val third = repository.installAssembledPack(
                pack = pack("cats"),
                stickerBytes = mapOf("0.webp" to ByteArray(16) { 1 }),
                source = StickerPackInstallSource.RECEIVED_PACK,
            )
            val still = third as StickerPackRepository.InstallResult.AlreadyInstalled
            assertThat(still.pack.telegramSetName).isEqualTo("Cats_By_Example")
        }

    @Test
    fun `existing custom pack stays manageable after a lapse`() = runTest {
        pro = true
        install("mine", StickerPackInstallSource.CUSTOM_CREATION)
        pro = false
        repository.renamePack("mine", "Renamed")
        assertThat(dao.packs.getValue("mine").title).isEqualTo("Renamed")
        repository.removePack("mine")
        assertThat(dao.packs).isEmpty()
    }
}
