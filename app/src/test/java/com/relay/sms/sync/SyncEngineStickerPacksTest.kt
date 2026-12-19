/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import org.junit.jupiter.api.Test

/**
 * Sticker Round B — the hub engine's half: the full pack set
 * rides after every snapshot (last, after the chat
 * backgrounds), and an engine built without a pack source
 * sends no pack frame at all (the hand-constructed tests and
 * any build without the seam stay byte-identical).
 */
class SyncEngineStickerPacksTest {

    private class FakeStickerPackSyncSource(
        private val packs: SyncProtocol.StickerPacks,
    ) : StickerPackSyncSource {
        override suspend fun stickerPacks(): SyncProtocol.StickerPacks = packs

        override fun observeStickerPacks(): Flow<SyncProtocol.StickerPacks> =
            MutableStateFlow(packs)

        override suspend fun openStickerPackFile(
            packId: String,
            file: String,
        ): AttachmentOpenResult = AttachmentOpenResult.Unknown
    }

    @Test fun `a sync sends the full pack set last`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        val packs = SyncProtocol.StickerPacks(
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
        runEngineWithPacks(source, FakeStickerPackSyncSource(packs)) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sticker_packs")
            assertThat(types.takeLast(2))
                .containsExactly("sticker_packs", "sticker_recents")
            val frame = sent[sent.lastIndex - 1].asObject()
            assertThat(frame["packs"]!!.jsonArray).hasSize(1)
        }
    }

    @Test fun `a sync without a pack source sends no pack frame`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        runEngineWithPacks(source, null) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("sticker_packs")
            assertThat(sent.map { it.frameType() })
                .doesNotContain("sticker_recents")
        }
    }

    private suspend fun TestScope.runEngineWithPacks(
        source: FakeSyncMessageSource,
        stickerPackSource: StickerPackSyncSource?,
        block: suspend TestScope.(SyncEngine, MutableList<String>) -> Unit,
    ) {
        val sent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { sent += it },
            wakelock = NoOpSyncWakelock,
            stickerPackSource = stickerPackSource,
        )
        try {
            block(engine, sent)
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }
}
