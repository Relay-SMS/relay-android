/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

/**
 * Round A — classifying a pasted link in the install flow.
 *
 * - Signal: `https://signal.art/addstickers/#pack_id=…&pack_key=…` and the
 *   `sgnl://addstickers/?pack_id=…&pack_key=…` deep-link form. Relay
 *   downloads the pack from Signal's CDN and installs it.
 * - Telegram: a `t.me/addstickers` link does NOT work directly — Relay
 *   cannot fetch the pack from Telegram's servers (no public download).
 *   The UI accepts the link and guides the user to convert it first
 *   (z.tools Telegram Sticker Downloader, or ConvertStickers.com),
 *   then import the resulting ZIP.
 * - Anything else is not a pack link.
 */
sealed interface PackLink {
    /** A Signal pack link: both parts are hex, key is 32 bytes. */
    data class Signal(val packId: String, val packKeyHex: String) : PackLink

    /** A Telegram pack link: convertible elsewhere, not importable here. */
    data class Telegram(val url: String) : PackLink

    /** Not a recognised pack link. */
    data object Unknown : PackLink
}

/** Suggested pack sources listed in the install flow. */
val SUGGESTED_STICKER_SOURCES: List<String> = listOf(
    "https://signalstickers.org/",
    "https://mssgs-stickers.com/",
    "https://stickers.cloud/en",
    "https://z.tools/t/telegram-stickers-downloader",
    "https://emojipedia.org/stickers",
)

/**
 * Classifies pasted text. The Signal fragment (`#pack_id=…`) is a
 * URL fragment, so it never reaches a server — it is parsed locally
 * from the raw text. Accepts surrounding whitespace / line breaks
 * (pastes from a chat often carry them) and the `sgnl://` form.
 */
fun classifyPackLink(rawText: String): PackLink {
    val text = rawText.trim()
    if (text.isEmpty()) return PackLink.Unknown
    parseSignalLink(text)?.let { return it }
    val lower = text.lowercase()
    if (lower.contains("t.me/addstickers") || lower.contains("telegram.me/addstickers")) {
        return PackLink.Telegram(text)
    }
    return PackLink.Unknown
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
 * Finds a Signal pack link anywhere inside [text] (a received
 * message body may carry words around the link), or null. The
 * candidate runs from the link start to the next whitespace.
 */
fun findSignalPackLink(text: String): PackLink.Signal? {
    val lower = text.lowercase()
    val starts = listOf(
        "https://signal.art/addstickers/",
        "http://signal.art/addstickers/",
        "signal.art/addstickers/",
        "sgnl://addstickers/",
    ).mapNotNull { marker -> lower.indexOf(marker).takeIf { it >= 0 } }
    val start = starts.minOrNull() ?: return null
    val candidate = text.substring(start).takeWhile { !it.isWhitespace() }
    return parseSignalLink(candidate)
}
