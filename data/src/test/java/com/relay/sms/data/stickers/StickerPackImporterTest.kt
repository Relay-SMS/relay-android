/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.repository.StickerPackRepository.InstallRejection
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Round A — the three import paths funnelled through
 * [StickerPackImporter]: a Relay zip (manifest), a bare-image zip,
 * loose images, and a downloaded Signal pack. The Room install
 * (gate + dedup + rows + files) is the repository's job and needs a
 * device database; this file locks the assembly + validation that
 * runs before any file is written.
 */
class StickerPackImporterTest {

    private val importer = StickerPackImporter()

    @Test
    fun `loose images assemble into a pack with default emoji slots`() {
        val result = importer.assembleFromImages(
            images = mapOf("cat.webp" to webp512(), "dog.png" to png512()),
            title = "Pets",
            author = null,
        )
        assertThat(result).isInstanceOf(StickerPackImporter.AssembleResult.Ready::class.java)
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.title).isEqualTo("Pets")
        assertThat(ready.pack.pack.items.map { it.file })
            .containsExactly("0.webp", "1.png").inOrder()
        assertThat(ready.pack.pack.items.map { it.emoji })
            .containsExactly("😀", "😀")
        assertThat(ready.pack.pack.coverFile).isEqualTo("0.webp")
    }

    @Test
    fun `loose images keep a caller-supplied emoji per image`() {
        val result = importer.assembleFromImages(
            images = mapOf("cat.webp" to webp512()),
            title = "Pets",
            author = "Kristin",
            emojis = mapOf("cat.webp" to "😹"),
        )
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.items.single().emoji).isEqualTo("😹")
        assertThat(ready.pack.pack.author).isEqualTo("Kristin")
    }

    @Test
    fun `a zip of only non-images is rejected with no valid sticker`() {
        val result = importer.assembleFromImages(
            images = mapOf("readme.txt" to "hello".toByteArray()),
            title = "Pets",
            author = null,
        )
        assertThat(result).isEqualTo(
            StickerPackImporter.AssembleResult.Rejected(InstallRejection.NO_VALID_STICKER),
        )
    }

    @Test
    fun `200 images assemble — the pack limit`() {
        val images = (0 until 200).associate { "img$it.webp" to webp512() }
        val result = importer.assembleFromImages(images, "Big", null)
        assertThat(result).isInstanceOf(StickerPackImporter.AssembleResult.Ready::class.java)
    }

    @Test
    fun `201 images are rejected as too many`() {
        val images = (0 until 201).associate { "img$it.webp" to webp512() }
        val result = importer.assembleFromImages(images, "Big", null)
        assertThat(result).isEqualTo(
            StickerPackImporter.AssembleResult.Rejected(InstallRejection.TOO_MANY_STICKERS),
        )
    }

    @Test
    fun `an opaque image is rejected as not transparent`() {
        val result = importer.assembleFromImages(
            images = mapOf("flat.png" to png512(colourType = 2)),
            title = "Flat",
            author = null,
        )
        assertThat(result).isEqualTo(
            StickerPackImporter.AssembleResult.Rejected(InstallRejection.NOT_TRANSPARENT),
        )
    }

    @Test
    fun `an image over 300 KB imports anyway`() {
        // On plain JVM Bitmap is stubbed, so normalization cannot
        // run and the original bytes are kept; on a device a real
        // static image this size is re-encoded under the cap.
        val oversized = png512() + ByteArray(300 * 1024 + 1)
        val result = importer.assembleFromImages(
            images = mapOf("big.png" to oversized),
            title = "Big",
            author = null,
        )
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.stickerBytes.getValue("0.png")).isEqualTo(oversized)
    }

    @Test
    fun `a 1024 px image imports anyway`() {
        // Same JVM caveat as above: a real static image this size
        // is scaled down to 512px on a device; either way the pack
        // imports, never refused for dimensions.
        val huge = png512(width = 1024, height = 1024)
        val result = importer.assembleFromImages(
            images = mapOf("huge.png" to huge),
            title = "Huge",
            author = null,
        )
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.stickerBytes.getValue("0.png")).isEqualTo(huge)
    }

    @Test
    fun `a Relay zip installs from its manifest`() {
        val manifest = """{"format":"relay-sticker-pack","version":1,""" +
            """"id":"123e4567-e89b-12d3-a456-426614174000","title":"Cats","author":"Kristin",""" +
            """"cover":"1.webp","stickers":[{"file":"0.webp","emoji":"😂"},{"file":"1.webp","emoji":"😍"}]}"""
        val zip = zipBytes(
            "manifest.json" to manifest.toByteArray(Charsets.UTF_8),
            "0.webp" to webp512(),
            "1.webp" to webp512(),
        )
        val result = importer.importZip(zip, "cats.zip")
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.id).isEqualTo("123e4567-e89b-12d3-a456-426614174000")
        assertThat(ready.pack.pack.title).isEqualTo("Cats")
        assertThat(ready.pack.titleIsDerived).isFalse()
        assertThat(ready.pack.pack.coverFile).isEqualTo("1.webp")
        assertThat(ready.pack.pack.items.map { it.emoji }).containsExactly("😂", "😍").inOrder()
    }

    @Test
    fun `a bare-image zip assembles with the zip name as title`() {
        val zip = zipBytes("cat.webp" to webp512(), "dog.png" to png512())
        val result = importer.importZip(zip, "pets.zip")
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.title).isEqualTo("pets")
        assertThat(ready.pack.pack.items).hasSize(2)
        // Nameless pack: the derived title is flagged so the import
        // UI offers it in an editable name field before installing.
        assertThat(ready.pack.titleIsDerived).isTrue()
        val renamed = ready.pack.withTitle("  My Pets  ")
        assertThat(renamed.pack.title).isEqualTo("My Pets")
        assertThat(renamed.manifest.title).isEqualTo("My Pets")
        assertThat(renamed.titleIsDerived).isFalse()
    }

    @Test
    fun `a Relay zip with a blank manifest title is a nameless pack`() {
        val manifest = """{"format":"relay-sticker-pack","version":1,""" +
            """"title":"  ","stickers":[{"file":"0.webp","emoji":"😂"}]}"""
        val zip = zipBytes(
            "manifest.json" to manifest.toByteArray(Charsets.UTF_8),
            "0.webp" to webp512(),
        )
        val result = importer.importZip(zip, "stickers-png-1.zip")
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.title).isEqualTo("stickers-png-1")
        assertThat(ready.pack.titleIsDerived).isTrue()
    }

    @Test
    fun `a zip whose only file is a foreign manifest has no valid sticker`() {
        // A non-Relay manifest.json is a non-image auxiliary file:
        // ignored like a readme, so a zip with nothing else in it
        // has no stickers — never an empty pack.
        val zip = zipBytes("manifest.json" to "not json".toByteArray())
        val result = importer.importZip(zip, "bad.zip")
        assertThat(result).isEqualTo(
            StickerPackImporter.AssembleResult.Rejected(InstallRejection.NO_VALID_STICKER),
        )
    }

    @Test
    fun `a bare-image zip ignores non-image files silently`() {
        val zip = zipBytes(
            "readme.txt" to "thanks for downloading".toByteArray(),
            "cat.webp" to webp512(),
            "LICENSE" to "MIT".toByteArray(),
            ".DS_Store" to byteArrayOf(0, 1, 2),
            "__MACOSX/._cat.webp" to byteArrayOf(0, 5, 22, 7),
            "dog.png" to png512(),
            "notes.md" to "# hi".toByteArray(),
        )
        val result = importer.importZip(zip, "pets.zip")
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.title).isEqualTo("pets")
        assertThat(ready.pack.pack.items.map { it.file })
            .containsExactly("0.webp", "1.png").inOrder()
    }

    @Test
    fun `a Relay zip ignores a readme beside its manifest`() {
        val manifest = """{"format":"relay-sticker-pack","version":1,""" +
            """"title":"Cats","stickers":[{"file":"0.webp","emoji":"😂"}]}"""
        val zip = zipBytes(
            "manifest.json" to manifest.toByteArray(Charsets.UTF_8),
            "readme.txt" to "hello".toByteArray(),
            "0.webp" to webp512(),
        )
        val result = importer.importZip(zip, "cats.zip")
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.title).isEqualTo("Cats")
        assertThat(ready.pack.pack.items).hasSize(1)
    }

    @Test
    fun `a foreign manifest beside images is ignored and the images import`() {
        val zip = zipBytes(
            "manifest.json" to """{"name":"someone elses pack format"}""".toByteArray(),
            "readme.txt" to "hello".toByteArray(),
            "cat.webp" to webp512(),
        )
        val result = importer.importZip(zip, "cats.zip")
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.title).isEqualTo("cats")
        assertThat(ready.pack.pack.items.map { it.file }).containsExactly("0.webp")
    }

    @Test
    fun `a zip of only non-images has no valid sticker`() {
        val zip = zipBytes(
            "readme.txt" to "hello".toByteArray(),
            "LICENSE" to "MIT".toByteArray(),
        )
        assertThat(importer.importZip(zip, "empty.zip")).isEqualTo(
            StickerPackImporter.AssembleResult.Rejected(InstallRejection.NO_VALID_STICKER),
        )
    }

    @Test
    fun `extensionless sticker images in a zip import by content`() {
        // A Signal pack zip names stickers by id, with no extension.
        val zip = zipBytes("0" to webp512(), "1" to png512(), "readme.txt" to "hi".toByteArray())
        val result = importer.importZip(zip, "signal.zip")
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.items.map { it.file })
            .containsExactly("0.webp", "1.png").inOrder()
    }

    @Test
    fun `a downloaded Signal pack assembles under its pack id`() {
        val manifest = SignalStickerCrypto.SignalManifest(
            title = "Signal Cats",
            author = "Someone",
            stickerIds = listOf(0, 1),
            emojiById = mapOf(0 to "😂", 1 to "😍"),
            coverId = 1,
        )
        val result = importer.assembleFromSignal(
            packId = "b676ec334ee2f771cadff5d095971e8c",
            manifest = manifest,
            stickerBytesById = mapOf(0 to webp512(), 1 to webp512()),
        )
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.id).isEqualTo("b676ec334ee2f771cadff5d095971e8c")
        assertThat(ready.pack.pack.title).isEqualTo("Signal Cats")
        assertThat(ready.pack.pack.coverFile).isEqualTo("1.webp")
    }

    @Test
    fun `a Signal pack may contain opaque stickers and stores its pack key`() {
        val manifest = SignalStickerCrypto.SignalManifest(
            title = "Opaque",
            author = null,
            stickerIds = listOf(0),
            emojiById = mapOf(0 to "😂"),
            coverId = 0,
        )
        val result = importer.assembleFromSignal(
            packId = "b676ec334ee2f771cadff5d095971e8c",
            manifest = manifest,
            stickerBytesById = mapOf(0 to png512(colourType = 2)),
            packKeyHex = "c957a57000626a2dc3cb69bf0e79c91c6b196b74d4d6ca1cbb830d3ad0ad4e36",
        )
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.signalPackKey)
            .isEqualTo("c957a57000626a2dc3cb69bf0e79c91c6b196b74d4d6ca1cbb830d3ad0ad4e36")
        assertThat(ready.pack.manifest.signalPackKey).isEqualTo(ready.pack.pack.signalPackKey)
    }

    @Test
    fun `a Signal manifest over 200 stickers is rejected from the count alone`() {
        val manifest = SignalStickerCrypto.SignalManifest(
            title = "Huge",
            author = null,
            stickerIds = (0 until 201).toList(),
            emojiById = emptyMap(),
            coverId = null,
        )
        val result = importer.assembleFromSignal("b676ec334ee2f771cadff5d095971e8c", manifest, emptyMap())
        assertThat(result).isEqualTo(
            StickerPackImporter.AssembleResult.Rejected(InstallRejection.TOO_MANY_STICKERS),
        )
    }

    @Test
    fun `a zip of Telegram tgs stickers assembles`() {
        val zip = zipBytes("cat.tgs" to tgs512(), "dog.tgs" to tgs512())
        val result = importer.importZip(zip, "telegram.zip")
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.items.map { it.file }).containsExactly("0.tgs", "1.tgs").inOrder()
    }

    @Test
    fun `a zip containing webm video stickers is refused clearly`() {
        val zip = zipBytes("cat.webp" to webp512(), "dog.webm" to byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()))
        assertThat(importer.importZip(zip, "video.zip")).isEqualTo(
            StickerPackImporter.AssembleResult.Rejected(InstallRejection.UNSUPPORTED_WEBM),
        )
    }

    @Test
    fun `an in-spec animated WebP is preserved untouched`() {
        val animated = animatedWebp512()
        val result = importer.assembleFromImages(mapOf("wave.webp" to animated), "Wave", null)
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.stickerBytes.getValue("0.webp")).isEqualTo(animated)
    }

    @Test
    fun `an animated WebP imports as-is at any size, never flattened`() {
        val small = animatedWebp512(width = 325, height = 325)
        val smallResult = importer.assembleFromImages(
            mapOf("wave.webp" to small),
            "Wave",
            null,
        )
        val smallReady = smallResult as StickerPackImporter.AssembleResult.Ready
        assertThat(smallReady.pack.stickerBytes.getValue("0.webp")).isEqualTo(small)

        val oversize = animatedWebp512(width = 1024, height = 1024) + ByteArray(600 * 1024)
        val oversizeResult = importer.assembleFromImages(
            mapOf("wave.webp" to oversize),
            "Wave",
            null,
        )
        val oversizeReady = oversizeResult as StickerPackImporter.AssembleResult.Ready
        assertThat(oversizeReady.pack.stickerBytes.getValue("0.webp")).isEqualTo(oversize)
    }

    @Test
    fun `a Signal APNG imports as-is at any size, never flattened`() {
        // Off-spec canvas (325px) so the static normalizer would
        // re-encode it if the animated guard missed APNG.
        val apng = apngBytes(width = 325, height = 325)
        assertThat(isApng(apng)).isTrue()
        val manifest = SignalStickerCrypto.SignalManifest(
            title = "Wave",
            author = null,
            stickerIds = listOf(0),
            emojiById = emptyMap(),
            coverId = 0,
        )
        val result = importer.assembleFromSignal(
            "b676ec334ee2f771cadff5d095971e8c",
            manifest,
            mapOf(0 to apng),
        )
        val ready = result as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.stickerBytes.getValue("0.png")).isEqualTo(apng)
    }

    @Test
    fun `an exported zip re-imports with the same title and stickers`() {
        val assembled = importer.assembleFromImages(
            images = mapOf("cat.webp" to webp512(), "dog.png" to png512()),
            title = "Pets",
            author = null,
        ) as StickerPackImporter.AssembleResult.Ready
        val exported = StickerPackImporter.buildExportZip(assembled.pack.pack, assembled.pack.stickerBytes)
        val reimported = importer.importZip(exported, "pets.zip")
        val ready = reimported as StickerPackImporter.AssembleResult.Ready
        assertThat(ready.pack.pack.title).isEqualTo("Pets")
        assertThat(ready.pack.pack.items.map { it.file })
            .containsExactly("0.webp", "1.png").inOrder()
    }

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** Minimal RGBA PNG header (no pixel data — header-only validation). */
    private fun png512(colourType: Int = 6, width: Int = 512, height: Int = 512): ByteArray {
        val out = mutableListOf<Byte>()
        out += byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).toList()
        out += int32Be(13).toList()
        out += "IHDR".toByteArray(Charsets.US_ASCII).toList()
        out += int32Be(width).toList()
        out += int32Be(height).toList()
        out += listOf(8.toByte(), colourType.toByte(), 0, 0, 0)
        out += int32Be(0).toList()
        return out.toByteArray()
    }

    /** Minimal 512x512 VP8X WebP header with the alpha flag set. */
    private fun webp512(): ByteArray {
        val out = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "VP8X".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        out[20] = 0x10
        out[24] = 0xFF.toByte()
        out[25] = 0x01
        out[27] = 0xFF.toByte()
        out[28] = 0x01
        return out
    }

    /** A gzipped Lottie JSON canvas of 512x512. */
    private fun tgs512(): ByteArray {
        val json = """{"v":"5.5.2","fr":60,"ip":0,"op":60,"w":512,"h":512,"layers":[{"ty":4}]}"""
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        return out.toByteArray()
    }

    /** Minimal VP8X WebP header with alpha + animation flags. */
    private fun animatedWebp512(width: Int = 512, height: Int = 512): ByteArray {
        val out = ByteArray(30)
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "VP8X".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        out[20] = 0x12
        out[24] = ((width - 1) and 0xFF).toByte()
        out[25] = (((width - 1) ushr 8) and 0xFF).toByte()
        out[27] = ((height - 1) and 0xFF).toByte()
        out[28] = (((height - 1) ushr 8) and 0xFF).toByte()
        return out
    }

    /** Minimal APNG: IHDR + acTL (2 frames, loop forever) + IDAT. */
    private fun apngBytes(width: Int, height: Int): ByteArray {
        val out = mutableListOf<Byte>()
        out += png512(width = width, height = height).toList()
        out += int32Be(8).toList()
        out += "acTL".toByteArray(Charsets.US_ASCII).toList()
        out += int32Be(2).toList()
        out += int32Be(0).toList()
        out += int32Be(0).toList()
        out += int32Be(0).toList()
        out += "IDAT".toByteArray(Charsets.US_ASCII).toList()
        out += int32Be(0).toList()
        return out.toByteArray()
    }

    private fun int32Be(value: Int): ByteArray =
        byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )
}
