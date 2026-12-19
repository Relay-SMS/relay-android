/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import com.relay.sms.domain.stickers.validTelegramSetName

/**
 * Round A — classifying a pasted link in the install flow.
 *
 * - Signal: `https://signal.art/addstickers/#pack_id=…&pack_key=…` and the
 *   `sgnl://addstickers/?pack_id=…&pack_key=…` deep-link form. Relay
 *   downloads the pack from Signal's CDN and installs it.
 * - Telegram: a `t.me/addstickers/<name>` link. Relay first tries
 *   its own sticker proxy (`getrelaysms.com/api/stickers/telegram/`),
 *   which fetches the set from Telegram server-side; when that is
 *   unavailable the UI guides the user to convert the link first
 *   (z.tools Telegram Sticker Downloader, or ConvertStickers.com)
 *   and import the resulting ZIP, keeping the set name either way
 *   so the pack can be sent on as its link.
 * - Anything else is not a pack link.
 */
sealed interface PackLink {
    /** A Signal pack link: both parts are hex, key is 32 bytes. */
    data class Signal(val packId: String, val packKeyHex: String) : PackLink

    /** A Relay-hosted catalog pack, by its catalog slug. */
    data class RelayCatalog(val slug: String) : PackLink

    /**
     * A Telegram pack link: the case-sensitive sticker-set
     * name, plus its canonical `https://t.me/addstickers/`
     * URL (derived, so it can never disagree with the name).
     */
    data class Telegram(val setName: String) : PackLink {
        val url: String get() = telegramPackLink(setName)
    }

    /** Not a recognised pack link. */
    data object Unknown : PackLink
}

/** Suggested pack sources listed in the install flow. */
val SUGGESTED_STICKER_SOURCES: List<String> = listOf(
    "https://signalstickers.org/",
    "https://www.sigstick.com/",
    "https://stickers.cloud/en/category/telegram-stickers",
    "https://tlgrm.eu/stickers",
    "https://fstik.app/",
)

/**
 * Classifies pasted text. The Signal fragment (`#pack_id=…`) is a
 * URL fragment, so it never reaches a server — it is parsed locally
 * from the raw text. Accepts surrounding whitespace / line breaks
 * (pastes from a chat often carry them) and the `sgnl://` form.
 */
fun classifyPackLink(rawText: String): PackLink {
    val text = rawText.trim()
    return if (text.isEmpty()) {
        PackLink.Unknown
    } else {
        parseSignalLink(text) ?: parseRelayCatalogLink(text)
            ?: parseTelegramLink(text) ?: PackLink.Unknown
    }
}

/**
 * Parses a Signal pack link into its id + key. `pack_id` is 32 hex
 * chars; `pack_key` is 64 hex chars (32 bytes). `null` when either
 * part is missing or malformed — the caller shows "not a Signal
 * pack link" instead of guessing.
 */
fun parseSignalLink(text: String): PackLink.Signal? {
    val trimmed = text.trim()
    val lower = trimmed.lowercase()
    val isSignal = listOf(
        "https://signal.art/addstickers",
        "http://signal.art/addstickers",
        "signal.art/addstickers",
        "sgnl://addstickers",
    ).any { prefix ->
        // The path must end there: `/`, `?`, `#` or end-of-text — so a
        // lookalike path (`/addstickersXYZ`) never parses as a pack link.
        lower.startsWith(prefix) &&
            lower.getOrNull(prefix.length) in listOf(null, '/', '?', '#')
    }
    if (!isSignal) return null
    // The params live after `#` (web form) or `?` (deep-link form).
    val paramsPart = trimmed.substringAfter('#', "").ifEmpty { trimmed.substringAfter('?', "") }
    val params = if (paramsPart.isEmpty()) {
        emptyMap()
    } else {
        paramsPart.split('&').mapNotNull { part ->
            val key = part.substringBefore('=', "")
            val value = part.substringAfter('=', "")
            if (key.isEmpty() || value.isEmpty()) null else key to value
        }.toMap()
    }
    val packId = params["pack_id"]
    val packKey = params["pack_key"]
    if (packId == null || packKey == null) return null
    val validId = packId.matches(Regex("[0-9a-fA-F]{32}"))
    val validKey = packKey.matches(Regex("[0-9a-fA-F]{64}"))
    if (!validId || !validKey) return null
    return PackLink.Signal(packId = packId.lowercase(), packKeyHex = packKey.lowercase())
}

/** The shareable Signal link for a pack installed from one. */
fun signalPackLink(packId: String, packKeyHex: String): String =
    "https://signal.art/addstickers/#pack_id=$packId&pack_key=$packKeyHex"

/**
 * A Relay-sent Signal-origin pack message: the pack's own name on
 * the first line and its install link on the second. The link is
 * the internal install payload only — thread, preview and
 * notification renderers recognise this exact shape and show the
 * pack card/label instead of ever rendering or linkifying the URL.
 * [title] is null for a legacy message that contains only the link;
 * its real name is not fetched until the user taps Add Stickers.
 */
data class SignalPackMessage(
    val title: String?,
    val link: PackLink.Signal,
)

/** Builds the Relay-to-Relay body for a Signal-origin pack. */
fun signalPackMessage(title: String, packId: String, packKeyHex: String): String {
    val cleanTitle = title
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(MAX_PACK_TITLE_CHARS)
        .trim()
    val link = signalPackLink(packId, packKeyHex)
    return if (cleanTitle.isEmpty()) link else "$cleanTitle\n$link"
}

/**
 * Parses a whole message body as a Signal pack offer, or null.
 * Only the exact Relay-sent shape (one title line + the link) and
 * the legacy link-only shape qualify: a link embedded in ordinary
 * prose stays ordinary text, so manual messages and other links
 * are not swallowed by the pack card.
 */
fun parseSignalPackMessage(body: String): SignalPackMessage? {
    val lines = body.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
    return when (lines.size) {
        1 -> parseSignalLink(lines[0])?.let { SignalPackMessage(null, it) }
        2 -> {
            val title = lines[0]
            val link = parseSignalLink(lines[1])
            val titleInvalid = title.length > MAX_PACK_TITLE_CHARS ||
                findSignalPackLink(title) != null ||
                findTelegramPackLink(title) != null
            if (link == null || titleInvalid) {
                null
            } else {
                SignalPackMessage(title, link)
            }
        }
        else -> null
    }
}

/**
 * The conversation-preview / notification label for a Signal pack
 * message, or null when [body] is not one. The pack name rides in
 * the label when Relay sent it; a legacy link-only message gets
 * the generic label without any network fetch to learn its name.
 */
fun signalPackPreviewLabel(body: String): String? {
    val pack = parseSignalPackMessage(body) ?: return null
    return if (pack.title.isNullOrBlank()) {
        "🏷️ Sticker pack"
    } else {
        "🏷️ Sticker pack: ${pack.title}"
    }
}

/**
 * [text] with a Signal or Telegram pack message replaced by
 * its safe label. (The name predates Telegram parity; every
 * preview / notification surface already routes through
 * here, so this one place keeps both pack links out of
 * previews.)
 */
fun hideSignalPackLink(text: String): String =
    signalPackPreviewLabel(text) ?: telegramPackPreviewLabel(text) ?: text

/** [text] with a Telegram pack message replaced by its safe label. */
fun hideTelegramPackLink(text: String): String =
    telegramPackPreviewLabel(text) ?: text

/**
 * [text] with every Signal or Telegram pack link inside it
 * replaced by the generic pack label, surrounding words kept.
 * For excerpt/preview surfaces (message search) where the
 * exact whole-body shape no longer holds because the excerpt
 * is truncated or highlighted: the URL itself still never
 * renders. Ordinary prose elsewhere is untouched — only a
 * valid pack link is replaced.
 */
fun hideSignalPackLinksInText(text: String): String {
    var result = text
    var searching = true
    while (searching) {
        val lower = result.lowercase()
        val starts = (SIGNAL_LINK_MARKERS + TELEGRAM_LINK_MARKERS)
            .mapNotNull { marker -> lower.indexOf(marker).takeIf { it >= 0 } }
            .sorted()
        // The earliest marker whose candidate actually parses:
        // a lookalike earlier in the excerpt never hides a
        // real pack link later in it.
        val hit = starts.firstNotNullOfOrNull { start ->
            val candidate = result.substring(start)
                .takeWhile { char -> !char.isWhitespace() }
                .trimEnd('…', '.', ',', ')', ']', '}', '"', '\'')
            val parses = parseSignalLink(candidate) != null ||
                parseTelegramLink(candidate) != null
            if (parses) start to candidate else null
        }
        if (hit == null) {
            searching = false
        } else {
            result = result.replaceRange(
                hit.first,
                hit.first + hit.second.length,
                "🏷️ Sticker pack",
            )
        }
    }
    return result
}

private val SIGNAL_LINK_MARKERS = listOf(
    "https://signal.art/addstickers/",
    "http://signal.art/addstickers/",
    "signal.art/addstickers/",
    "sgnl://addstickers/",
)

private const val MAX_PACK_TITLE_CHARS = 160

/**
 * Finds a Signal pack link anywhere inside [text] (a received
 * message body may carry words around the link), or null. The
 * candidate runs from the link start to the next whitespace.
 */
fun findSignalPackLink(text: String): PackLink.Signal? {
    val lower = text.lowercase()
    val starts = SIGNAL_LINK_MARKERS
        .mapNotNull { marker -> lower.indexOf(marker).takeIf { it >= 0 } }
    val start = starts.minOrNull() ?: return null
    val candidate = text.substring(start).takeWhile { !it.isWhitespace() }
    return parseSignalLink(candidate)
}

/**
 * A Telegram pack link, exact shapes only:
 * `https://t.me/addstickers/<name>` (also `http://`, the bare
 * host, and `telegram.me`), and the `tg://addstickers?set=<name>`
 * deep-link form. Scheme, host and path match
 * case-insensitively; the set name itself is case-sensitive
 * and kept exactly. Anything else — extra path, a query on
 * the web form, a name outside `[A-Za-z0-9_]{1,64}` — is not
 * a pack link, never a guess.
 */
private val TELEGRAM_WEB_LINK = Regex(
    """(?i:(?:https?://)?(?:(?:t\.me|telegram\.me)/addstickers/|""" +
        """(?:www\.)?tlgrm\.eu/stickers/|(?:www\.)?fstik\.app/stickerSet/))""" +
        """([A-Za-z0-9_]{1,64})/?""",
)

private val TELEGRAM_DEEP_LINK = Regex(
    """(?i:tg://addstickers/?\?set=)([A-Za-z0-9_]{1,64})""",
)

/** Parses a whole-text Telegram pack link, or null. */
fun parseTelegramLink(text: String): PackLink.Telegram? {
    val trimmed = text.trim()
    val match = TELEGRAM_WEB_LINK.matchEntire(trimmed)
        ?: TELEGRAM_DEEP_LINK.matchEntire(trimmed)
        ?: return null
    val setName = validTelegramSetName(match.groupValues[1]) ?: return null
    return PackLink.Telegram(setName)
}

/** The canonical shareable Telegram link for a set name. */
fun telegramPackLink(setName: String): String =
    "https://t.me/addstickers/$setName"

/**
 * A Relay-sent Telegram-origin pack message: the pack's own
 * name on the first line and its install link on the second
 * — the Signal pack message's exact shape. The link is the
 * internal install payload only: thread, preview and
 * notification renderers recognise this shape and show the
 * pack card/label instead of ever rendering or linkifying
 * the URL. [title] is null for a link-only message; its real
 * name is not fetched until the user taps Add Stickers.
 */
data class TelegramPackMessage(
    val title: String?,
    val link: PackLink.Telegram,
)

/** Builds the Relay-to-Relay body for a Telegram-origin pack. */
fun telegramPackMessage(title: String, setName: String): String {
    val cleanTitle = title
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(MAX_PACK_TITLE_CHARS)
        .trim()
    val link = telegramPackLink(setName)
    return if (cleanTitle.isEmpty()) link else "$cleanTitle\n$link"
}

/**
 * Parses a whole message body as a Telegram pack offer, or
 * null. Only the exact Relay-sent shape (one title line +
 * the link) and the link-only shape qualify: a link embedded
 * in ordinary prose stays ordinary text, so manual messages
 * are not swallowed by the pack card.
 */
fun parseTelegramPackMessage(body: String): TelegramPackMessage? {
    val lines = body.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
    return when (lines.size) {
        1 -> parseTelegramLink(lines[0])?.let { TelegramPackMessage(null, it) }
        2 -> {
            val title = lines[0]
            val link = parseTelegramLink(lines[1])
            val titleInvalid = title.length > MAX_PACK_TITLE_CHARS ||
                findTelegramPackLink(title) != null ||
                findSignalPackLink(title) != null
            if (link == null || titleInvalid) {
                null
            } else {
                TelegramPackMessage(title, link)
            }
        }
        else -> null
    }
}

/**
 * The conversation-preview / notification label for a
 * Telegram pack message, or null when [body] is not one.
 * The pack name rides in the label when Relay sent it; a
 * link-only message gets the generic label with no network
 * fetch to learn its name.
 */
fun telegramPackPreviewLabel(body: String): String? {
    val pack = parseTelegramPackMessage(body) ?: return null
    return if (pack.title.isNullOrBlank()) {
        "🏷️ Sticker pack"
    } else {
        "🏷️ Sticker pack: ${pack.title}"
    }
}

private val TELEGRAM_LINK_MARKERS = listOf(
    "https://t.me/addstickers/",
    "http://t.me/addstickers/",
    "https://telegram.me/addstickers/",
    "http://telegram.me/addstickers/",
    "t.me/addstickers/",
    "telegram.me/addstickers/",
    "tg://addstickers?set=",
    "tg://addstickers/?set=",
    "https://tlgrm.eu/stickers/",
    "http://tlgrm.eu/stickers/",
    "tlgrm.eu/stickers/",
    "https://fstik.app/stickerSet/",
    "http://fstik.app/stickerSet/",
    "fstik.app/stickerSet/",
)

/**
 * Finds a Telegram pack link anywhere inside [text] (a
 * received message body may carry words around the link),
 * or null. The candidate runs from the link start to the
 * next whitespace, trailing sentence punctuation trimmed;
 * the set name's case is preserved.
 */
fun findTelegramPackLink(text: String): PackLink.Telegram? {
    val lower = text.lowercase()
    val starts = TELEGRAM_LINK_MARKERS
        .mapNotNull { marker -> lower.indexOf(marker).takeIf { it >= 0 } }
        .sorted()
    return starts.firstNotNullOfOrNull { start ->
        val candidate = text.substring(start)
            .takeWhile { !it.isWhitespace() }
            .trimEnd('…', '.', ',', ')', ']', '}', '"', '\'')
        parseTelegramLink(candidate)
    }
}

/**
 * A Relay-hosted catalog pack link:
 * `https://getrelaysms.com/stickers/<slug>`. Sending a hosted
 * pack as this ONE message replaces the multi-MMS file burst
 * (Kristin 2026-12-15: an 8-message pack send re-tripped her
 * carrier block). The recipient's Relay offers the install
 * and downloads the pack from the catalog; the slug is the
 * only payload, validated to the catalog's own slug shape.
 */
fun relayCatalogPackLink(slug: String): String =
    "https://getrelaysms.com/stickers/$slug"

private val RELAY_CATALOG_LINK = Regex(
    """(?:https?://)?(?:www\.)?getrelaysms\.com/stickers/([a-z0-9][a-z0-9-]{0,63})/?""",
)

/** Parses a whole-text Relay catalog pack link, or null. */
fun parseRelayCatalogLink(text: String): PackLink.RelayCatalog? {
    val match = RELAY_CATALOG_LINK.matchEntire(text.trim()) ?: return null
    return PackLink.RelayCatalog(match.groupValues[1])
}

/** Finds a Relay catalog pack link inside [text], or null. */
fun findRelayCatalogLink(text: String): PackLink.RelayCatalog? {
    val match = RELAY_CATALOG_LINK.find(text.lowercase()) ?: return null
    return PackLink.RelayCatalog(match.groupValues[1])
}

/** The Relay-to-Relay body for a hosted catalog pack. */
fun relayCatalogPackMessage(title: String, slug: String): String {
    val cleanTitle = title.replace(Regex("\\s+"), " ").trim()
        .take(MAX_PACK_TITLE_CHARS).trim()
    val link = relayCatalogPackLink(slug)
    return if (cleanTitle.isEmpty()) link else "$cleanTitle\n$link"
}
