/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

// The file is named for the save-to-gallery feature, not for its
// single data class — the file-name rule is suppressed file-wide.
@file:Suppress("MatchingDeclarationName")

package com.relay.sms.ui.components

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.relay.sms.R
import com.relay.sms.domain.model.Attachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * One photo the save button can write to the gallery.
 *
 * [overrideBytes] is the decrypted plaintext for an encrypted /
 * note attachment (the [MediaPreviewOverrides] model, when it is
 * a [ByteArray]): the stored file is ciphertext and must never be
 * copied to the gallery as-is. Null = read the attachment's own
 * URI / file, the plain path.
 */
internal data class SaveableImage(
    val attachment: Attachment,
    val overrideBytes: ByteArray? = null,
    /** Decrypted bytes fetched on the save tap (encrypted video). */
    val bytesProvider: (suspend () -> ByteArray?)? = null,
) {
    // ByteArray has no content equals; identity is the attachment.
    override fun equals(other: Any?): Boolean =
        other is SaveableImage && other.attachment.id == attachment.id

    override fun hashCode(): Int = attachment.id.hashCode()
}

/**
 * The save button's size: a 40dp disc beside the photo.
 * (The mockups measure 34dp, but Kristin corrected that the
 * disc itself should not shrink — only its rightward position
 * follows the mockups; see the gap constants below.)
 */
internal val SAVE_IMAGE_BUTTON_SIZE = 40.dp

/**
 * The gap between a single photo and its save button, measured
 * on the single-image mockup: the photo's right edge is x226
 * and the disc starts at x250, a 23dp gap.
 */
internal val SAVE_IMAGE_BUTTON_GAP = 23.dp

/**
 * The gap between a collapsed stack's layout edge and its save
 * button. Measured on the grouped mockup: the front photo's
 * right edge is x226, the tilted peeks reach x255 at their
 * widest (x246 at the disc's centre height), and the disc
 * starts at x268 — 42dp past the front photo, 22dp clear of
 * the peek edge at the disc's height. The stack's layout
 * reserves 13dp per peek card (26dp for two), so a 21dp gap
 * lands the disc 47dp past the front photo (Kristin
 * 2026-12-03: ~5px farther right when fanned).
 */
internal val SAVE_IMAGE_STACK_BUTTON_GAP = 21.dp

/**
 * Save discs already downloaded this session, by attachment-id
 * set: after a save lands the disc disables at 75% circle
 * opacity with Kristin's checkmark on top (2026-12-04).
 * Process-wide so scrolling away and back keeps the state.
 */
private val savedSaveButtonKeys = mutableStateOf<Set<String>>(emptySet())

/**
 * The download disc that sits to the right of every RECEIVED
 * photo (the mockup's grey circle). One photo saves itself
 * ("Image saved"); a collapsed stack's button saves the whole
 * stack ("All N images saved"). The caller only composes this
 * for incoming photos — an outgoing photo is already the user's.
 *
 * Saving writes through MediaStore into `Pictures/Relay`. On
 * API 29+ scoped storage needs no permission; on API 26–28 the
 * write needs `WRITE_EXTERNAL_STORAGE` (declared maxSdk 28), so
 * the tap requests it first and the save runs on grant — older
 * Android versions keep working instead of the button silently
 * failing.
 */
@Composable
internal fun SaveImageButton(
    images: List<SaveableImage>,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    // Toast wording resolved in composition (the lint rule
    // against context.getString in lambdas), like the thread's
    // other hoisted labels.
    val isSingleVideo = images.size == 1 && images.first().attachment.isVideo
    val savedOneLabel = stringResource(
        if (isSingleVideo) R.string.video_saved else R.string.image_saved,
    )
    val savedAllLabel = pluralStringResource(
        R.plurals.image_group_saved_all,
        images.size,
        images.size,
    )
    // The partial-save template, formatted with the landed
    // count when the save finishes (the thread's partial-send
    // pattern). Only counts of 2+ reach it — a single landed
    // photo says "Image saved" — so one wording serves.
    val savedCountTemplate = stringResource(R.string.image_group_saved_count)
    val failedLabel = stringResource(
        if (isSingleVideo) R.string.video_save_failed else R.string.image_save_failed,
    )
    val contentDescription = if (images.size == 1) {
        stringResource(
            if (isSingleVideo) R.string.video_save_button else R.string.image_save_button,
        )
    } else {
        stringResource(R.string.image_group_save_button, images.size)
    }

    var saving by remember { mutableStateOf(false) }
    val saveKey = images.joinToString(",") { it.attachment.id.toString() }
    val downloaded = saveKey in savedSaveButtonKeys.value
    fun save() {
        if (saving || downloaded) return
        saving = true
        scope.launch {
            val saved = saveImagesToGallery(context, images)
            saving = false
            if (saved == images.size && saved > 0) {
                savedSaveButtonKeys.value = savedSaveButtonKeys.value + saveKey
            }
            val label = when {
                saved == 0 -> failedLabel
                images.size == 1 -> savedOneLabel
                saved == images.size -> savedAllLabel
                else -> savedCountTemplate.format(saved)
            }
            Toast.makeText(context, label, Toast.LENGTH_SHORT).show()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            save()
        } else {
            Toast.makeText(context, failedLabel, Toast.LENGTH_SHORT).show()
        }
    }

    Box(
        modifier = modifier
            .size(SAVE_IMAGE_BUTTON_SIZE)
            .clip(CircleShape)
            // Downloaded: the circle at 75% opacity, disabled,
            // checkmark on top (Kristin 2026-12-04).
            .background(cs.surfaceVariant.copy(alpha = if (downloaded) 0.75f else 1f))
            .clickable(enabled = !downloaded, role = Role.Button) {
                val needsPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    ) != PackageManager.PERMISSION_GRANTED
                if (needsPermission) {
                    permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                } else {
                    save()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // Kristin's own download icon — the same
        // `ic_download_outline` the file rows and media tiles
        // use for their download affordance, not the Material
        // download glyph. 20dp: its ink measures ~13×17dp in
        // the mockup disc, which is what a 20dp box renders.
        if (downloaded) {
            Icon(
                painter = painterResource(R.drawable.ic_checkmark_saved),
                contentDescription = contentDescription,
                tint = Color(0xFFCECECE),
                modifier = Modifier.size(17.dp),
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_download_outline),
                contentDescription = contentDescription,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * Writes [images] to the gallery (`Pictures/Relay`) and returns
 * how many landed. Each image is independent: one unreadable
 * file never blocks the rest of a stack.
 */
internal suspend fun saveImagesToGallery(
    context: Context,
    images: List<SaveableImage>,
): Int = withContext(Dispatchers.IO) {
    var saved = 0
    for (image in images) {
        if (saveImageToGallery(context, image)) saved++
    }
    saved
}

private suspend fun saveImageToGallery(context: Context, image: SaveableImage): Boolean {
    val attachment = image.attachment
    val bytes = image.overrideBytes ?: image.bytesProvider?.invoke()
        ?: readAttachmentBytes(context, attachment)
    if (bytes == null || bytes.isEmpty()) {
        Timber.w("Save image: no bytes for attachment %d", attachment.id)
        return false
    }
    val isVideo = attachment.isVideo
    val mimeType = attachment.mimeType.takeIf {
        it.startsWith(if (isVideo) "video/" else "image/", ignoreCase = true)
    } ?: if (isVideo) "video/mp4" else "image/jpeg"
    val displayName = galleryDisplayName(attachment, mimeType)
    val resolver = context.contentResolver
    val collection = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isVideo ->
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }
    val directory = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                directory + File.separator + GALLERY_FOLDER,
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(directory),
                GALLERY_FOLDER,
            )
            dir.mkdirs()
            put(MediaStore.MediaColumns.DATA, File(dir, displayName).absolutePath)
        }
    }
    val uri = runCatching { resolver.insert(collection, values) }.getOrNull()
    if (uri == null) {
        Timber.w("Save image: MediaStore insert failed for attachment %d", attachment.id)
        return false
    }
    val written = runCatching {
        resolver.openOutputStream(uri)?.use { it.write(bytes) } != null
    }.getOrDefault(false)
    if (!written) {
        runCatching { resolver.delete(uri, null, null) }
        Timber.w("Save image: write failed for attachment %d", attachment.id)
        return false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        runCatching { resolver.update(uri, done, null, null) }
    }
    return true
}

/**
 * The plain-path bytes: a `content://` part (imported MMS) reads
 * through the resolver; a local file must sit inside the app
 * sandbox (filesDir / cacheDir) — the same whitelist the viewer
 * opener applies ([Attachment.toShareableUri]), so a corrupted
 * row can never turn the save button into a copy-any-file tool.
 */
private fun readAttachmentBytes(context: Context, attachment: Attachment): ByteArray? {
    val uri = attachment.localUri
    return when {
        uri.isBlank() -> null
        uri.startsWith("content://") -> runCatching {
            context.contentResolver.openInputStream(Uri.parse(uri))?.use { it.readBytes() }
        }.getOrNull()

        // Pruned local file: fall back to the system MMS
        // store part, same as the thread tile.
        else -> readSandboxFileBytes(context, uri)
            ?: resolveSystemMmsPartUri(context, attachment)?.let { partUri ->
                runCatching {
                    context.contentResolver.openInputStream(partUri)
                        ?.use { it.readBytes() }
                }.getOrNull()
            }
    }
}

private fun readSandboxFileBytes(context: Context, uri: String): ByteArray? {
    val file = runCatching { File(uri).canonicalFile }.getOrNull() ?: return null
    if (!file.exists()) return null
    val allowedPrefixes = listOf(
        runCatching { context.filesDir.canonicalPath }.getOrNull(),
        runCatching { context.cacheDir.canonicalPath }.getOrNull(),
    ).filterNotNull()
    if (allowedPrefixes.none { file.absolutePath.startsWith(it + File.separator) }) {
        Timber.w("Save image: path outside app sandbox, refusing")
        return null
    }
    return runCatching { file.readBytes() }.getOrNull()
}

/**
 * The gallery file name: the attachment's own name, stripped of
 * any path, with an extension matching the MIME type appended
 * when the name carries none. A nameless attachment gets a
 * stable `relay-<id>` name.
 */
internal fun galleryDisplayName(attachment: Attachment, mimeType: String): String {
    val raw = attachment.fileName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.trim()
        .orEmpty()
    val base = raw.ifBlank { "relay-${attachment.id}" }
    return if (base.contains('.')) base else base + extensionFor(mimeType)
}

private fun extensionFor(mimeType: String): String = when (mimeType.lowercase()) {
    "image/png" -> ".png"
    "image/gif" -> ".gif"
    "image/webp" -> ".webp"
    "image/heic" -> ".heic"
    "image/heif" -> ".heif"
    "image/avif" -> ".avif"
    "image/bmp" -> ".bmp"
    "video/quicktime" -> ".mov"
    "video/webm" -> ".webm"
    "video/3gpp" -> ".3gp"
    "video/x-matroska" -> ".mkv"
    else -> if (mimeType.startsWith("video/")) ".mp4" else ".jpg"
}

/** The gallery album Relay saves into: `Pictures/Relay` (video: `Movies/Relay`). */
private const val GALLERY_FOLDER = "Relay"
