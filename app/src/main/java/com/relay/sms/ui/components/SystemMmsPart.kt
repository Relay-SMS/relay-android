/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import android.content.Context
import android.net.Uri
import com.relay.sms.domain.model.Attachment
import timber.log.Timber
import java.io.File

/**
 * One part row from the system MMS store (`content://mms/part`),
 * the fallback source for an attachment whose local file is gone.
 *
 * Older outgoing rows can point at a pruned cache file (sent
 * before outgoing attachments were promoted to durable storage);
 * the bytes still exist in the system store because the message
 * was written there on send. The gallery already probed that
 * store for dimensions — the thread tile never did, so a pruned
 * photo rendered as the solid bubble-colour error tile
 * (Kristin 2026-12-15, Nov 11 photos in Michelle's thread).
 */
internal data class SystemMmsPart(
    val partId: Long,
    val mimeType: String?,
    val name: String?,
    val sizeBytes: Long? = null,
)

/**
 * Picks the system part that is [attachment], or null when it
 * cannot be told apart from its siblings. Pure, unit-tested.
 *
 * Matching, strongest first: same MIME type is required; a
 * unique name match wins; else a unique size match; else a
 * sole MIME match. Anything ambiguous returns null — showing
 * the wrong photo is worse than an honest placeholder.
 */
internal fun matchSystemMmsPart(
    parts: List<SystemMmsPart>,
    attachment: Attachment,
): SystemMmsPart? {
    val wantedMime = attachment.mimeType.substringBefore(';').trim()
    val sameMime = parts.filter {
        it.mimeType?.substringBefore(';')?.trim()
            .equals(wantedMime, ignoreCase = true)
    }
    val wantedName = attachment.fileName?.substringAfterLast('/')?.trim()
    val byName = if (wantedName.isNullOrEmpty()) {
        emptyList()
    } else {
        sameMime.filter {
            it.name?.substringAfterLast('/')?.trim()
                .equals(wantedName, ignoreCase = true)
        }
    }
    val bySize = if (attachment.sizeBytes > 0) {
        sameMime.filter { it.sizeBytes == attachment.sizeBytes }
    } else {
        emptyList()
    }
    return when {
        sameMime.isEmpty() -> null
        byName.size == 1 -> byName.single()
        byName.size > 1 ->
            byName.singleOrNull { it.sizeBytes == attachment.sizeBytes }
        bySize.size == 1 -> bySize.single()
        else -> sameMime.singleOrNull()
    }
}

/** Whether the attachment's local bytes are plainly absent. */
internal fun attachmentLocalBytesMissing(attachment: Attachment): Boolean {
    val uri = attachment.localUri
    if (uri.isBlank()) return true
    if (uri.startsWith("content://")) return false
    val file = File(uri)
    return !file.exists() || file.length() <= 0L
}

/**
 * Resolves [attachment] to its system-store part URI, or null.
 * Blocking provider query — call off the main thread (the tap
 * opener is the one synchronous caller; a single indexed query
 * on tap is the same cost the viewer picker already pays).
 * Never throws: a purged provider or a missing permission is
 * just "no fallback".
 */
internal fun resolveSystemMmsPartUri(
    context: Context,
    attachment: Attachment,
): Uri? {
    val systemId = attachment.mmsSystemId ?: return null
    if (systemId <= 0L) return null
    return runCatching {
        val parts = ArrayList<SystemMmsPart>()
        context.contentResolver.query(
            Uri.parse("content://mms/part"),
            arrayOf("_id", "ct", "name"),
            "mid = ?",
            arrayOf(systemId.toString()),
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                parts += SystemMmsPart(
                    partId = cursor.getLong(0),
                    mimeType = cursor.getString(1),
                    name = cursor.getString(2),
                )
            }
        }
        // Sizes only when name/sole matching cannot decide: a
        // stat per same-MIME part, still one small query's worth.
        val sized = if (matchSystemMmsPart(parts, attachment) == null) {
            parts.map { part ->
                part.copy(sizeBytes = systemPartSize(context, part.partId))
            }
        } else {
            parts
        }
        matchSystemMmsPart(sized, attachment)
            ?.let { Uri.parse("content://mms/part/${it.partId}") }
    }.onFailure {
        Timber.w(it, "System MMS part resolve failed for attachment %d", attachment.id)
    }.getOrNull()
}

private fun systemPartSize(context: Context, partId: Long): Long? =
    runCatching {
        context.contentResolver
            .openFileDescriptor(Uri.parse("content://mms/part/$partId"), "r")
            ?.use { it.statSize.takeIf { size -> size > 0L } }
    }.getOrNull()
