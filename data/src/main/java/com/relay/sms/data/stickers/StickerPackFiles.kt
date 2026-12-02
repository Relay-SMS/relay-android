/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.stickers

import android.content.Context
import java.io.File

/**
 * Round A — the on-disk layout for custom packs. Pack files live in
 * `filesDir/sticker_packs/<packId>/` (sticker files + `manifest.json`).
 *
 * This is `filesDir`, not cache: the Storage Manager may purge cache
 * while Room rows still point at the files (the same reason incoming
 * MMS attachments moved to `filesDir/mms_attachments`). The dir is
 * served to the share sheet / send path through the FileProvider
 * `sticker_packs` files-path entry in `file_provider_paths.xml` —
 * the audit-F14 rule (only declared subdirs are shared) is honoured
 * by declaring exactly this one dir.
 */
object StickerPackFiles {

    /** `filesDir/sticker_packs/` — the root of all pack dirs. */
    fun packsDir(context: Context): File = File(context.filesDir, StickerPackLimits.PACKS_DIR_NAME)

    /** `filesDir/sticker_packs/<packId>/`. */
    fun packDir(context: Context, packId: String): File = File(packsDir(context), packId)

    /** The pack dir's `manifest.json`. */
    fun manifestFile(context: Context, packId: String): File =
        File(packDir(context, packId), StickerPackLimits.MANIFEST_FILE_NAME)

    /** One sticker file inside a pack dir. [fileName] is never a path (validated at import). */
    fun stickerFile(context: Context, packId: String, fileName: String): File =
        File(packDir(context, packId), fileName.substringAfterLast('/').substringAfterLast('\\'))
}
