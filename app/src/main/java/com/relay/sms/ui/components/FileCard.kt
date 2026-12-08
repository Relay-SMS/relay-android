/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.model.Attachment
import com.relay.sms.ui.screens.details.saveAttachmentCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A file name trimmed for the file card: long names keep their
 * head and extension with an ellipsis between, so a generated
 * name reads "out-1796144215...txt" instead of wrapping the
 * card (Kristin 2026-12-08, same rule on desktop). Names that
 * already fit pass through untouched; a name with no usable
 * extension trims to head + ellipsis.
 */
internal fun trimFileNameForDisplay(name: String): String {
    if (name.length <= MAX_DISPLAY_NAME) return name
    val dot = name.lastIndexOf('.')
    val extension = if (dot > 0) name.substring(dot + 1) else ""
    return if (extension.length in 1..MAX_EXTENSION) {
        val head = MAX_DISPLAY_NAME - ELLIPSIS.length - extension.length
        name.take(head) + ELLIPSIS + extension
    } else {
        name.take(MAX_DISPLAY_NAME - ELLIPSIS.length) + ELLIPSIS
    }
}

/** Display ceiling: "out-1796144215...txt" is exactly this long. */
private const val MAX_DISPLAY_NAME = 20

/** Longer than this, the tail is not an extension worth keeping. */
private const val MAX_EXTENSION = 10
private const val ELLIPSIS = "..."

/**
 * Whether the file card shows its download icon: the bytes are
 * already here to save a copy of. With preview overrides
 * (encrypted media / notes) the stored file is ciphertext, so
 * the icon shows only when decrypted bytes are reachable —
 * the image model's [ByteArray] or the save-bytes provider.
 * Pure, so the gate is unit-tested.
 */
internal fun fileCardShowsDownload(
    attachment: Attachment,
    previewOverrides: MediaPreviewOverrides?,
): Boolean = if (previewOverrides == null) {
    attachment.localUri.isNotBlank()
} else {
    previewOverrides.imageModel(attachment) is ByteArray ||
        previewOverrides.saveBytes != null
}

/**
 * The file card's download icon (Kristin 2026-12-08 — mobile
 * was missing the desktop's): saves a copy through the same
 * Storage Access Framework "Save as" flow as the Details
 * panel's download icons, so no permission is needed and the
 * user picks where it lands. Decrypted override bytes win
 * over the stored file, which is ciphertext for encrypted /
 * note attachments. A toast confirms, like the panel.
 */
@Composable
internal fun FileCardDownloadButton(
    attachment: Attachment,
    previewOverrides: MediaPreviewOverrides?,
    tint: Color,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val savedText = stringResource(R.string.details_file_saved)
    val failedText = stringResource(R.string.details_file_save_failed)
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val saved = saveFileCardCopy(context, attachment, previewOverrides, uri)
                Toast.makeText(
                    context,
                    if (saved) savedText else failedText,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button) {
                launcher.launch(
                    attachment.fileName?.takeIf { it.isNotBlank() } ?: FALLBACK_SAVE_NAME,
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_download_outline),
            contentDescription = stringResource(R.string.details_save_copy),
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** Writes the copy: decrypted override bytes, else the stored file. */
private suspend fun saveFileCardCopy(
    context: android.content.Context,
    attachment: Attachment,
    previewOverrides: MediaPreviewOverrides?,
    target: Uri,
): Boolean {
    val overrideBytes = (previewOverrides?.imageModel?.invoke(attachment) as? ByteArray)
        ?: previewOverrides?.saveBytes?.invoke(attachment)
    return if (overrideBytes != null) {
        withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openOutputStream(target)?.use { out ->
                    out.write(overrideBytes)
                } != null
            }.getOrDefault(false)
        }
    } else if (previewOverrides == null) {
        saveAttachmentCopy(context, attachment, target)
    } else {
        false
    }
}

private const val FALLBACK_SAVE_NAME = "attachment"
