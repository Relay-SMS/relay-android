/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.stickers.StickerPackSource
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The built-in Relay Mix pack (Kristin 2026-12-14): visible
 * while installed, replaced (not duplicated) by a real file
 * pack of the same title, and counting toward the Free
 * 3-pack limit only while visible — removing it frees a slot.
 * Since 2026-12-21 it is the flat 96-sticker WebP pack: the
 * synthetic pack, its search rule and the verified atomic
 * extraction of the bundled ZIP are locked here too.
 */
class BuiltinStickerPackTest {

    @Test
    fun `installed by default state shows the built-in section`() {
        assertThat(builtinRelayMixVisible(true, emptyList())).isTrue()
        assertThat(builtinRelayMixVisible(true, listOf("Cats"))).isTrue()
    }

    @Test
    fun `removed built-in pack is hidden`() {
        assertThat(builtinRelayMixVisible(false, emptyList())).isFalse()
        assertThat(builtinRelayMixVisible(false, listOf("Cats"))).isFalse()
    }

    @Test
    fun `a file pack titled Relay Mix replaces the built-in section`() {
        assertThat(builtinRelayMixVisible(true, listOf("Relay Mix"))).isFalse()
        assertThat(builtinRelayMixVisible(true, listOf("relay mix"))).isFalse()
        assertThat(builtinRelayMixVisible(true, listOf("Relay Mix 2"))).isTrue()
    }

    @Test
    fun `visible built-in pack counts toward the free limit`() {
        assertThat(stickerPackCountForLimit(0, builtinVisible = true)).isEqualTo(1)
        assertThat(stickerPackCountForLimit(2, builtinVisible = true)).isEqualTo(3)
        assertThat(stickerPackCountForLimit(3, builtinVisible = true)).isEqualTo(4)
    }

    @Test
    fun `removing the built-in pack frees a free slot`() {
        assertThat(stickerPackCountForLimit(3, builtinVisible = false)).isEqualTo(3)
        assertThat(stickerPackCountForLimit(0, builtinVisible = false)).isEqualTo(0)
    }

    @Test
    fun `synthetic row slots in alphabetically`() {
        assertThat(relayMixInsertIndex(emptyList())).isEqualTo(0)
        assertThat(relayMixInsertIndex(listOf("Cats", "Zebra"))).isEqualTo(1)
        assertThat(relayMixInsertIndex(listOf("apple", "banana"))).isEqualTo(2)
        assertThat(relayMixInsertIndex(listOf("Zebra"))).isEqualTo(0)
    }

    @Test
    fun `dragged Relay Mix keeps its spot`() {
        val ids = listOf("c", "a", "b")
        val titles = listOf("Cats", "Alpha", "Beta")
        // Never reordered: alphabetical slot.
        assertThat(relayMixInsertIndex(ids, titles, null)).isEqualTo(3)
        // Dragged to the top.
        assertThat(relayMixInsertIndex(ids, titles, "")).isEqualTo(0)
        // Dragged below Alpha.
        assertThat(relayMixInsertIndex(ids, titles, "a")).isEqualTo(2)
        // Anchor pack removed: alphabetical fallback.
        assertThat(relayMixInsertIndex(ids, titles, "gone")).isEqualTo(3)
    }

    @Test
    fun `synthetic pack carries the slug and all 96 items`() {
        val pack = builtinRelayMixPack()
        assertThat(pack.id).isEqualTo(BUILTIN_RELAY_MIX_PACK_ID)
        assertThat(pack.title).isEqualTo(RELAY_MIX_TITLE)
        assertThat(pack.author).isEqualTo("Relay")
        assertThat(pack.coverFile).isEqualTo("1.webp")
        assertThat(pack.source).isEqualTo(StickerPackSource.BUILTIN)
        assertThat(pack.relayCatalogSlug).isEqualTo(RELAY_MIX_SLUG)
        assertThat(pack.stickerCount).isEqualTo(96)
        assertThat(pack.items).hasSize(96)
        assertThat(pack.items.first().file).isEqualTo("1.webp")
        assertThat(pack.items.last().file).isEqualTo("96.webp")
        assertThat(pack.items.map { it.sortOrder })
            .containsExactlyElementsIn(0..95).inOrder()
        assertThat(pack.items.all { it.emoji == "😀" }).isTrue()
    }

    @Test
    fun `search matches the pack as a whole or not at all`() {
        assertThat(builtinRelayMixMatchesQuery("")).isTrue()
        assertThat(builtinRelayMixMatchesQuery("relay")).isTrue()
        assertThat(builtinRelayMixMatchesQuery("Relay Mix")).isTrue()
        assertThat(builtinRelayMixMatchesQuery("smile")).isTrue()
        assertThat(builtinRelayMixMatchesQuery("😀")).isTrue()
        assertThat(builtinRelayMixMatchesQuery("cat")).isFalse()
        assertThat(builtinRelayMixMatchesQuery("relay cat")).isFalse()
    }

    @Test
    fun `extraction installs the verified pack atomically`() {
        val packsDir = Files.createTempDirectory("relay-mix").toFile()
        try {
            val zip = craftedPackZip()
            val artwork = BuiltinRelayMixArtworkLoader.extract(
                zip,
                packsDir,
                sha256Hex(zip),
            )
            assertThat(artwork).isNotNull()
            assertThat(artwork!!.items).hasSize(96)
            assertThat(artwork.coverFile.name).isEqualTo("1.webp")
            assertThat(artwork.items.all { it.artworkFile.length() > 0L })
                .isTrue()
            assertThat(
                BuiltinRelayMixArtworkLoader.isComplete(
                    artwork.dir,
                    sha256Hex(zip),
                ),
            ).isTrue()
            // No staging/trash siblings are left behind.
            assertThat(packsDir.list()?.toList())
                .containsExactly(BUILTIN_RELAY_MIX_PACK_ID)
        } finally {
            packsDir.deleteRecursively()
        }
    }

    @Test
    fun `extraction refuses a digest mismatch and installs nothing`() {
        val packsDir = Files.createTempDirectory("relay-mix").toFile()
        try {
            val zip = craftedPackZip()
            assertThat(
                BuiltinRelayMixArtworkLoader.extract(zip, packsDir, "0".repeat(64)),
            ).isNull()
            assertThat(packsDir.list()?.toList() ?: emptyList<String>()).isEmpty()
        } finally {
            packsDir.deleteRecursively()
        }
    }

    @Test
    fun `extraction refuses extra entries and a wrong manifest`() {
        val packsDir = Files.createTempDirectory("relay-mix").toFile()
        try {
            val extra = craftedPackZip(extraEntry = "../evil.webp")
            assertThat(
                BuiltinRelayMixArtworkLoader.extract(
                    extra,
                    packsDir,
                    sha256Hex(extra),
                ),
            ).isNull()
            val wrongTitle = craftedPackZip(title = "Not Relay Mix")
            assertThat(
                BuiltinRelayMixArtworkLoader.extract(
                    wrongTitle,
                    packsDir,
                    sha256Hex(wrongTitle),
                ),
            ).isNull()
            assertThat(packsDir.list()?.toList() ?: emptyList<String>()).isEmpty()
        } finally {
            packsDir.deleteRecursively()
        }
    }

    /** A pack ZIP in the bundled shape, with tiny sticker bytes. */
    private fun craftedPackZip(
        title: String = RELAY_MIX_TITLE,
        extraEntry: String? = null,
    ): ByteArray {
        val stickers = (1..96).joinToString(",") { index ->
            """{"file":"$index.webp","emoji":"😀"}"""
        }
        val manifest = """{"format":"relay-sticker-pack","version":1,""" +
            """"title":"$title","author":"Relay","cover":"1.webp",""" +
            """"stickers":[$stickers]}"""
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray())
            zip.closeEntry()
            for (index in 1..96) {
                zip.putNextEntry(ZipEntry("$index.webp"))
                zip.write(byteArrayOf(1, 2, 3, index.toByte()))
                zip.closeEntry()
            }
            if (extraEntry != null) {
                zip.putNextEntry(ZipEntry(extraEntry))
                zip.write(byteArrayOf(9))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
