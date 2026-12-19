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
 * Round A — pack-link classification in the install flow: the Signal
 * web + deep-link forms parse to id + key, a Telegram link parses
 * to its case-sensitive set name (proxy download, convert-first
 * guidance only when that is unavailable), and anything else is
 * Unknown.
 */
class StickerPackLinkTest {

    private val packId = "b676ec334ee2f771cadff5d095971e8c"
    private val packKey = "c957a57000626a2dc3cb69bf0e79c91c6b196b74d4d6ca1cbb830d3ad0ad4e36"

    @Test
    fun `a signal art link parses to id and key`() {
        val link = classifyPackLink(
            "https://signal.art/addstickers/#pack_id=$packId&pack_key=$packKey",
        )
        assertThat(link).isEqualTo(PackLink.Signal(packId, packKey))
    }

    @Test
    fun `the sgnl deep-link form parses too`() {
        val link = classifyPackLink("sgnl://addstickers/?pack_id=$packId&pack_key=$packKey")
        assertThat(link).isEqualTo(PackLink.Signal(packId, packKey))
    }

    @Test
    fun `surrounding whitespace from a chat paste is tolerated`() {
        val link = classifyPackLink(
            "\n https://signal.art/addstickers/#pack_id=$packId&pack_key=$packKey \n",
        )
        assertThat(link).isEqualTo(PackLink.Signal(packId, packKey))
    }

    @Test
    fun `a Signal link with a short key is not a Signal link`() {
        assertThat(
            classifyPackLink("https://signal.art/addstickers/#pack_id=$packId&pack_key=abc"),
        ).isEqualTo(PackLink.Unknown)
    }

    @Test
    fun `a Signal link without a key is not a Signal link`() {
        assertThat(
            classifyPackLink("https://signal.art/addstickers/#pack_id=$packId"),
        ).isEqualTo(PackLink.Unknown)
    }

    @Test
    fun `the no-slash query form parses too`() {
        val link = parseSignalLink(
            "https://signal.art/addstickers?pack_id=$packId&pack_key=$packKey",
        )
        assertThat(link).isEqualTo(PackLink.Signal(packId, packKey))
    }

    @Test
    fun `a catalog page is not a pack link`() {
        // signalstickers.org pack pages carry no key; only the
        // signal.art link behind their install button does.
        assertThat(
            classifyPackLink(
                "https://signalstickers.org/pack/9cadca05754e5bf3291abcf17f42e2e0",
            ),
        ).isEqualTo(PackLink.Unknown)
    }

    @Test
    fun `a lookalike path is not a pack link`() {
        assertThat(
            parseSignalLink(
                "https://signal.art/addstickersXYZ/#pack_id=$packId&pack_key=$packKey",
            ),
        ).isNull()
    }

    @Test
    fun `a Telegram addstickers link parses to its set name`() {
        val link = classifyPackLink("https://t.me/addstickers/cats_by_example")
        assertThat(link).isEqualTo(PackLink.Telegram("cats_by_example"))
        assertThat((link as PackLink.Telegram).url)
            .isEqualTo("https://t.me/addstickers/cats_by_example")
    }

    @Test
    fun `Telegram link forms parse and keep the set name case`() {
        val expected = PackLink.Telegram("Cats_By_Example2")
        assertThat(classifyPackLink("http://t.me/addstickers/Cats_By_Example2"))
            .isEqualTo(expected)
        assertThat(classifyPackLink("https://telegram.me/addstickers/Cats_By_Example2/"))
            .isEqualTo(expected)
        assertThat(classifyPackLink("t.me/addstickers/Cats_By_Example2"))
            .isEqualTo(expected)
        assertThat(classifyPackLink("tg://addstickers?set=Cats_By_Example2"))
            .isEqualTo(expected)
        assertThat(classifyPackLink("HTTPS://T.ME/addstickers/Cats_By_Example2"))
            .isEqualTo(expected)
        // The canonical URL always carries the exact case.
        assertThat(expected.url)
            .isEqualTo("https://t.me/addstickers/Cats_By_Example2")
        // Catalog pack pages carrying the set name in the path
        // (Kristin 2026-12-18) classify as that Telegram set.
        assertThat(classifyPackLink("https://tlgrm.eu/stickers/Cats_By_Example2"))
            .isEqualTo(expected)
        assertThat(classifyPackLink("https://fstik.app/stickerSet/Cats_By_Example2"))
            .isEqualTo(expected)
        assertThat(classifyPackLink("https://tlgrm.eu/stickers")).isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("https://fstik.app/")).isEqualTo(PackLink.Unknown)
        assertThat(parseTelegramLink(telegramPackLink("Cats_By_Example2")))
            .isEqualTo(expected)
    }

    @Test
    fun `malformed Telegram links are unknown, never guessed`() {
        assertThat(classifyPackLink("https://t.me/addstickers/")).isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("https://t.me/addstickers/cats/extra"))
            .isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("https://t.me/addstickers/cats-by-example"))
            .isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("https://t.me/addstickers/cats?x=1"))
            .isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("https://t.me/addstickersXYZ/cats"))
            .isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("https://example.com/addstickers/cats"))
            .isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("tg://addstickers?set=")).isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("tg://addstickers?set=cats&x=1"))
            .isEqualTo(PackLink.Unknown)
        assertThat(classifyPackLink("https://t.me/addstickers/${"a".repeat(65)}"))
            .isEqualTo(PackLink.Unknown)
        // A link inside prose is not a pasted pack link.
        assertThat(classifyPackLink("see https://t.me/addstickers/cats please"))
            .isEqualTo(PackLink.Unknown)
    }

    @Test
    fun `a Relay sent Telegram pack carries its name over the internal link`() {
        val body = telegramPackMessage("  Cats\nand   Dogs  ", "Cats_By_Example")
        assertThat(body).isEqualTo(
            "Cats and Dogs\nhttps://t.me/addstickers/Cats_By_Example",
        )
        assertThat(parseTelegramPackMessage(body)).isEqualTo(
            TelegramPackMessage("Cats and Dogs", PackLink.Telegram("Cats_By_Example")),
        )
        assertThat(telegramPackPreviewLabel(body))
            .isEqualTo("🏷️ Sticker pack: Cats and Dogs")
        assertThat(hideSignalPackLink(body))
            .isEqualTo("🏷️ Sticker pack: Cats and Dogs")
    }

    @Test
    fun `a link only Telegram pack message has a generic label`() {
        val body = telegramPackLink("cats_by_example")
        assertThat(parseTelegramPackMessage(body)).isEqualTo(
            TelegramPackMessage(null, PackLink.Telegram("cats_by_example")),
        )
        assertThat(hideTelegramPackLink(body)).isEqualTo("🏷️ Sticker pack")
        assertThat(hideSignalPackLink(body)).isEqualTo("🏷️ Sticker pack")
    }

    @Test
    fun `a Telegram link embedded in prose is not a pack card message`() {
        val body = "here is that pack ${telegramPackLink("cats")} enjoy"
        assertThat(parseTelegramPackMessage(body)).isNull()
        assertThat(hideSignalPackLink(body)).isEqualTo(body)
        // …but the offer detection still finds it, like Signal.
        assertThat(findTelegramPackLink(body)).isEqualTo(PackLink.Telegram("cats"))
        assertThat(findTelegramPackLink("try tg://addstickers?set=Cats2."))
            .isEqualTo(PackLink.Telegram("Cats2"))
    }

    @Test
    fun `a search excerpt replaces the Telegram pack link and keeps its words`() {
        val excerpt = "Cats and Dogs ${telegramPackLink("Cats_By_Example")}…"
        assertThat(hideSignalPackLinksInText(excerpt))
            .isEqualTo("Cats and Dogs 🏷️ Sticker pack…")
        assertThat(hideSignalPackLinksInText("ordinary https://t.me/somechannel text"))
            .isEqualTo("ordinary https://t.me/somechannel text")
    }

    @Test
    fun `a random URL is unknown`() {
        assertThat(classifyPackLink("https://example.com/pack.zip")).isEqualTo(PackLink.Unknown)
    }

    @Test
    fun `blank text is unknown`() {
        assertThat(classifyPackLink("   ")).isEqualTo(PackLink.Unknown)
    }

    @Test
    fun `a Signal link inside a message body is found`() {
        val body = "here is that pack https://signal.art/addstickers/#pack_id=$packId&pack_key=$packKey enjoy"
        assertThat(findSignalPackLink(body)).isEqualTo(PackLink.Signal(packId, packKey))
    }

    @Test
    fun `the built Signal link round-trips`() {
        assertThat(parseSignalLink(signalPackLink(packId, packKey)))
            .isEqualTo(PackLink.Signal(packId, packKey))
    }

    @Test
    fun `uppercase hex in a Signal link normalises to lowercase`() {
        val link = parseSignalLink(
            "https://signal.art/addstickers/#pack_id=${packId.uppercase()}&pack_key=${packKey.uppercase()}",
        )
        assertThat(link).isEqualTo(PackLink.Signal(packId, packKey))
    }

    @Test
    fun `a Relay sent Signal pack carries its name over the internal link`() {
        val body = signalPackMessage("  Cats\nand   Dogs  ", packId, packKey)
        assertThat(body).isEqualTo(
            "Cats and Dogs\nhttps://signal.art/addstickers/#pack_id=$packId&pack_key=$packKey",
        )
        assertThat(parseSignalPackMessage(body)).isEqualTo(
            SignalPackMessage("Cats and Dogs", PackLink.Signal(packId, packKey)),
        )
        assertThat(signalPackPreviewLabel(body))
            .isEqualTo("🏷️ Sticker pack: Cats and Dogs")
    }

    @Test
    fun `a legacy link only pack message has a generic label`() {
        val body = signalPackLink(packId, packKey)
        assertThat(parseSignalPackMessage(body)).isEqualTo(
            SignalPackMessage(null, PackLink.Signal(packId, packKey)),
        )
        assertThat(hideSignalPackLink(body)).isEqualTo("🏷️ Sticker pack")
    }

    @Test
    fun `a Signal link embedded in prose is not a pack card message`() {
        val body = "here is that pack ${signalPackLink(packId, packKey)} enjoy"
        assertThat(parseSignalPackMessage(body)).isNull()
        assertThat(hideSignalPackLink(body)).isEqualTo(body)
    }

    @Test
    fun `a search excerpt replaces the pack link and keeps its words`() {
        val excerpt = "Cats and Dogs ${signalPackLink(packId, packKey)}…"
        assertThat(hideSignalPackLinksInText(excerpt))
            .isEqualTo("Cats and Dogs 🏷️ Sticker pack…")
        assertThat(hideSignalPackLinksInText("ordinary https://example.com text"))
            .isEqualTo("ordinary https://example.com text")
    }

    @Test
    fun `a Relay catalog pack travels as one URL message`() {
        val body = relayCatalogPackMessage("Kitty", "kitty")
        assertThat(body).isEqualTo("Kitty\nhttps://getrelaysms.com/stickers/kitty")
        assertThat(findRelayCatalogLink(body)).isEqualTo(PackLink.RelayCatalog("kitty"))
        assertThat(classifyPackLink("https://getrelaysms.com/stickers/benji-2"))
            .isEqualTo(PackLink.RelayCatalog("benji-2"))
        assertThat(parseRelayCatalogLink("https://getrelaysms.com/stickers/Bad_Slug"))
            .isNull()
        assertThat(findRelayCatalogLink("see https://example.com/stickers/kitty"))
            .isNull()
    }
}
