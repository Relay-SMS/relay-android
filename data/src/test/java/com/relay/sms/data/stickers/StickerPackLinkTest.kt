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
 * web + deep-link forms parse to id + key, a Telegram link is
 * recognised (convert-first guidance, never a download attempt),
 * and anything else is Unknown.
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
    fun `a Telegram addstickers link is recognised as Telegram`() {
        val url = "https://t.me/addstickers/cats_by_example"
        assertThat(classifyPackLink(url)).isEqualTo(PackLink.Telegram(url))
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
