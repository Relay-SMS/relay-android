/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round A — the Relay pack manifest: parse, defaults, structural
 * validation. The per-file checks (size, dimensions, transparency)
 * live in [StickerImageValidationTest]; this file locks the
 * manifest shape the zip importer and the exporter share.
 */
class StickerPackManifestTest {

    @Test
    fun `a full manifest parses with its id title author cover and stickers`() {
        val manifest = parseRelayManifest(manifestJson().toByteArray())
        assertThat(manifest).isNotNull()
        manifest!!
        assertThat(manifest.format).isEqualTo("relay-sticker-pack")
        assertThat(manifest.version).isEqualTo(1)
        assertThat(manifest.id).isEqualTo("123e4567-e89b-12d3-a456-426614174000")
        assertThat(manifest.title).isEqualTo("Cats")
        assertThat(manifest.author).isEqualTo("Kristin")
        assertThat(manifest.cover).isEqualTo("1.webp")
        assertThat(manifest.stickers).hasSize(2)
        assertThat(manifest.stickers[0]).isEqualTo(RelayPackSticker("0.webp", "😂"))
    }

    @Test
    fun `a manifest without a cover defaults to the first sticker`() {
        val manifest = parseRelayManifest(
            manifestJson().replace(",\"cover\":\"1.webp\"", "").toByteArray(),
        )
        assertThat(manifest!!.effectiveCoverFile()).isEqualTo("0.webp")
    }

    @Test
    fun `a manifest without an id parses — the importer generates the UUID`() {
        val manifest = parseRelayManifest(
            manifestJson().replace("\"id\":\"123e4567-e89b-12d3-a456-426614174000\",", "").toByteArray(),
        )
        assertThat(manifest!!.id).isNull()
    }

    @Test
    fun `not JSON is not a manifest`() {
        assertThat(parseRelayManifest("nope".toByteArray())).isNull()
    }

    @Test
    fun `a manifest with the wrong format fails validation`() {
        val manifest = parseRelayManifest(manifestJson().replace("relay-sticker-pack", "other-pack").toByteArray())
        assertThat(validateParsedPack(manifest!!, setOf("0.webp", "1.webp")))
            .isEqualTo(PackValidationError.InvalidFormat)
    }

    @Test
    fun `a manifest with a blank title fails validation`() {
        val manifest = parseRelayManifest(
            manifestJson()
                .replace("\"title\":\"Cats\"", "\"title\":\"  \"")
                .toByteArray(),
        )
        assertThat(validateParsedPack(manifest!!, setOf("0.webp", "1.webp")))
            .isEqualTo(PackValidationError.MissingTitle)
    }

    @Test
    fun `an empty sticker list fails validation`() {
        val manifest = parseRelayManifest(
            """{"format":"relay-sticker-pack","version":1,"title":"Cats","stickers":[]}""".toByteArray(),
        )
        assertThat(validateParsedPack(manifest!!, emptySet()))
            .isEqualTo(PackValidationError.EmptyPack)
    }

    @Test
    fun `a sticker file missing from the zip fails validation`() {
        val manifest = parseRelayManifest(manifestJson().toByteArray())
        assertThat(validateParsedPack(manifest!!, setOf("0.webp")))
            .isEqualTo(PackValidationError.UnknownStickerFile("1.webp"))
    }

    @Test
    fun `a duplicated file fails validation`() {
        val manifest = parseRelayManifest(
            manifestJson().replace("\"file\":\"1.webp\"", "\"file\":\"0.webp\"").toByteArray(),
        )
        assertThat(validateParsedPack(manifest!!, setOf("0.webp")))
            .isEqualTo(PackValidationError.DuplicateFile("0.webp"))
    }

    @Test
    fun `a manifest round-trips through serialisation`() {
        val manifest = parseRelayManifest(manifestJson().toByteArray())!!
        val reparsed = parseRelayManifest(manifest.toJsonBytes())
        assertThat(reparsed).isEqualTo(manifest)
    }

    @Test
    fun `a Telegram set name round-trips through the manifest`() {
        val manifest = parseRelayManifest(
            manifestJson()
                .replace(
                    "\"cover\":\"1.webp\"",
                    "\"cover\":\"1.webp\",\"telegramSetName\":\"Cats_By_Example\"",
                )
                .toByteArray(),
        )!!
        assertThat(manifest.telegramSetName).isEqualTo("Cats_By_Example")
        assertThat(parseRelayManifest(manifest.toJsonBytes()))
            .isEqualTo(manifest)
        // Absent in older manifests: null, never a guess.
        assertThat(parseRelayManifest(manifestJson().toByteArray())!!.telegramSetName)
            .isNull()
    }

    private fun manifestJson(): String =
        """{"format":"relay-sticker-pack","version":1,""" +
            """"id":"123e4567-e89b-12d3-a456-426614174000","title":"Cats","author":"Kristin",""" +
            """"cover":"1.webp","stickers":[{"file":"0.webp","emoji":"😂"},{"file":"1.webp","emoji":"😍"}]}"""
}
