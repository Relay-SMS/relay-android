/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

/**
 * Round A — the pack-format limits, one source for the importer, the
 * validators and the tests. Animated WebP / APNG / Telegram .tgs
 * stickers are supported; animated video stickers (.webm) are not.
 */
object StickerPackLimits {

    /**
     * The normalization target for static stickers (longest side).
     * Not an import rule: stickers of any size import as-is.
     */
    const val STICKER_SIDE_PX = 512

    /**
     * The normalization byte target for static stickers. Not an
     * import rule: oversize stickers import as-is (the send path
     * has its own MMS cap).
     */
    const val MAX_STICKER_BYTES = 300L * 1024L

    /** Max stickers per pack. */
    const val MAX_STICKERS_PER_PACK = 200

    /** Accepted sticker file extensions (lowercase, without the dot). */
    val SUPPORTED_EXTENSIONS: Set<String> = setOf("webp", "png", "tgs", "jpg", "jpeg", "gif")

    /**
     * Cap on one synced sticker file (hub snapshot download and
     * linked-device upload alike). A pack sticker is capped at
     * 300 KB at import, so this is headroom against a corrupt
     * pack dir, not a limit anyone should hit. Mirrors the sync
     * protocol's cap (the data module cannot see it).
     */
    const val MAX_SYNCED_STICKER_BYTES = 4L * 1024L * 1024L

    /**
     * Cap on a whole uploaded pack (200 stickers x 300 KB, with
     * headroom — the desktop's whole-pack download cap). The hub
     * refuses an announcement claiming more, so a linked device
     * cannot make it buffer unbounded bytes.
     */
    const val MAX_SYNCED_PACK_BYTES = 64L * 1024L * 1024L

    /** ZIP safety caps: generous for high-MB APNG packs, finite against zip bombs. */
    const val MAX_ZIP_ENTRIES = 1024
    const val MAX_ZIP_ENTRY_BYTES = 16L * 1024L * 1024L
    const val MAX_ZIP_TOTAL_BYTES = 128L * 1024L * 1024L

    /** Cap on a .tgs sticker's decompressed Lottie JSON (zip-bomb guard). */
    const val MAX_TGS_JSON_BYTES = 2L * 1024L * 1024L

    /** The pack zip's manifest file name. */
    const val MANIFEST_FILE_NAME = "manifest.json"

    /** The directory under `filesDir` holding every pack dir. */
    const val PACKS_DIR_NAME = "sticker_packs"

    /** The Relay manifest format marker (Signal-inspired, our own). */
    const val MANIFEST_FORMAT = "relay-sticker-pack"

    /** The only manifest version v1 understands. */
    const val MANIFEST_VERSION = 1
}
