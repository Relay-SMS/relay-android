/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.SpannableString
import android.text.Spanned
import android.text.style.IconMarginSpan
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import com.relay.sms.R
import kotlin.math.roundToInt

/**
 * Kristin 2026-12-26: a sticker notification shows Relay's own
 * sticker icon, never the tag emoji.
 *
 * Stored previews keep the "🏷️ " prefix as an internal marker —
 * the conversation row already swaps it for `ic_sticker` — but a
 * notification body is plain text handed to SystemUI, so the icon
 * has to ride inside the text itself. [IconMarginSpan] carries a
 * bitmap, which parcels across to SystemUI; an `ImageSpan` drawable
 * does not. The bitmap is Relay's sticker glyph rendered at text
 * size and tinted for the shade's light/dark mode. If rendering
 * fails for any reason the label still posts as plain "Sticker" —
 * the tag emoji is never shown either way.
 */

/** Internal marker prefix on stored sticker preview labels. */
internal const val STICKER_LABEL_PREFIX = "🏷️ "

/**
 * The display label for a stored sticker preview ("Sticker",
 * "Sticker pack: …"), or null when [preview] is not a sticker
 * label. Pure, so the marker rule is pinned on plain JVM.
 */
internal fun stickerNotificationLabel(preview: String): String? =
    if (preview.startsWith(STICKER_LABEL_PREFIX)) {
        preview.removePrefix(STICKER_LABEL_PREFIX)
            .takeIf { it.isNotBlank() }
    } else {
        null
    }

/**
 * [preview] ready for a notification body: a sticker label becomes
 * Relay's sticker icon followed by its words; anything else passes
 * through untouched.
 */
internal fun stickerNotificationText(
    context: Context,
    preview: String,
): CharSequence {
    val label = stickerNotificationLabel(preview) ?: return preview
    val bitmap = renderStickerNotificationIcon(context) ?: return label
    val padPx = (STICKER_ICON_PAD_DP * context.resources.displayMetrics.density)
        .roundToInt()
    return SpannableString(label).apply {
        setSpan(
            IconMarginSpan(bitmap, padPx),
            0,
            length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
}

/** Icon size beside notification text, matching the row glyph. */
private const val STICKER_ICON_DP = 18f
private const val STICKER_ICON_PAD_DP = 4f

/** Shade secondary-text greys, light and dark. */
private const val STICKER_ICON_LIGHT = 0xFF5F6368.toInt()
private const val STICKER_ICON_DARK = 0xFFB8BDC7.toInt()

private fun renderStickerNotificationIcon(context: Context): Bitmap? =
    runCatching {
        val drawable = ContextCompat.getDrawable(context, R.drawable.ic_sticker)
            ?.mutate() ?: return@runCatching null
        val night = context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        DrawableCompat.setTint(
            drawable,
            if (night) STICKER_ICON_DARK else STICKER_ICON_LIGHT,
        )
        val sizePx = (STICKER_ICON_DP * context.resources.displayMetrics.density)
            .roundToInt()
            .coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(Canvas(bitmap))
        bitmap
    }.getOrNull()
