/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import androidx.core.app.Person
import androidx.core.content.LocusIdCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.relay.sms.core.ext.avatarInitials
import timber.log.Timber

/**
 * Conversation-notification avatar + shortcut support.
 *
 * A [androidx.core.app.NotificationCompat.MessagingStyle] alone is not
 * enough on Android 11+: the system only gives a notification the
 * conversation treatment — the person's avatar large on the left with
 * the app's small icon badged at its bottom-right — when the
 * notification is associated with a valid long-lived shortcut. Relay
 * previously set the sender's photo on the [Person] but published no
 * shortcut and associated none, so the shade fell back to the app
 * logo / silhouette treatment Kristin reported.
 *
 * This helper owns the three pieces that close that gap:
 *  - rendering the avatar bitmap (photo centre-cropped, otherwise the
 *    Relay initials disc, otherwise the unknown-person disc);
 *  - publishing the long-lived dynamic shortcut the notification
 *    points at, with the same avatar and [Person];
 *  - removing that shortcut again (a conversation that enters the
 *    vault must not keep a system-visible label/avatar).
 *
 * Everything here is fail-soft: a bitmap or shortcut failure must
 * never cost the message notification itself, which posts exactly as
 * before in that case.
 */

/** Long side of the rendered notification avatar, in pixels. */
internal const val NOTIFICATION_AVATAR_PX = 192

/** Relay avatar tint / foreground, matching the in-app initials disc. */
private const val AVATAR_TINT = 0xFFE4EBFD.toInt()
private const val AVATAR_FOREGROUND = 0xFF001A40.toInt()
private const val UNKNOWN_GREY = 0xFFE6E6E6.toInt()
private const val UNKNOWN_FOREGROUND = 0xFF5F6368.toInt()

/** Stable shortcut id for a conversation. Never carries an address. */
internal fun conversationShortcutId(conversationId: Long): String =
    "conversation-$conversationId"

/**
 * Whether [label] can supply initials: a real name (contains a
 * letter), not a bare number / short code. A number-only sender gets
 * the unknown-person disc, matching the in-app avatar rule.
 */
internal fun notificationAvatarHasInitials(label: String): Boolean =
    label.any { it.isLetter() }

/** The initials shown for [label], or null for the unknown disc. */
internal fun notificationAvatarInitials(label: String): String? =
    if (notificationAvatarHasInitials(label)) label.avatarInitials() else null

/**
 * Sampled decode of avatar [bytes] to at most [maxPx] on the long
 * side. Guarded end to end: `BitmapFactory.Options()` itself throws
 * `Stub!` on plain JVM, so a test classpath must never reach an
 * unguarded decode here.
 */
internal fun decodeNotificationAvatarBytes(bytes: ByteArray, maxPx: Int): Bitmap? =
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxSide <= 0) return@runCatching null
        var sampleSize = 1
        while (maxSide / sampleSize > maxPx) sampleSize *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull()

/** Loads a custom conversation avatar [uri] (content/file), sampled. */
internal fun loadCustomNotificationAvatar(context: Context, uri: String): Bitmap? {
    val bytes = runCatching {
        context.contentResolver.openInputStream(Uri.parse(uri))?.use { it.readBytes() }
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
    return decodeNotificationAvatarBytes(bytes, NOTIFICATION_AVATAR_PX)
}

/**
 * Rendered initials / unknown discs, cached by label: the same sender
 * messages repeatedly, and re-rendering text per notification is waste
 * the shade does not need. Bounded; bitmaps are small (192px).
 */
private val initialsAvatarCache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>): Boolean =
        size > 32
}

/**
 * The square avatar bitmap for a notification / shortcut: [photo]
 * centre-cropped to fill when present, else the initials disc for
 * [label], else the unknown-person disc. Always returns a bitmap on
 * a real device; null only when bitmap creation itself fails (plain
 * JVM stubs included), in which case the caller posts without an
 * icon exactly as before.
 */
internal fun renderNotificationAvatar(photo: Bitmap?, label: String): Bitmap? {
    if (photo != null) return centreCropSquare(photo)
    val initials = notificationAvatarInitials(label)
    val cacheKey = initials ?: UNKNOWN_CACHE_KEY
    synchronized(initialsAvatarCache) {
        initialsAvatarCache[cacheKey]?.let { return it }
    }
    val rendered = runCatching { drawInitialsAvatar(initials) }.getOrNull() ?: return null
    synchronized(initialsAvatarCache) {
        initialsAvatarCache[cacheKey] = rendered
    }
    return rendered
}

private const val UNKNOWN_CACHE_KEY = "\u0000unknown"

/**
 * The group conversation avatar when no custom group photo is set:
 * the first two members' avatars overlapping, like the in-app group
 * avatar. [members] is (photo, label) per member; one member renders
 * as a plain avatar. Null only when bitmap creation fails.
 */
internal fun renderGroupNotificationAvatar(
    members: List<Pair<Bitmap?, String>>,
): Bitmap? {
    val first = members.getOrNull(0) ?: return renderNotificationAvatar(null, "")
    val second = members.getOrNull(1)
        ?: return renderNotificationAvatar(first.first, first.second)
    return runCatching {
        val size = NOTIFICATION_AVATAR_PX
        val mini = size * 2 / 3
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val firstBitmap = renderNotificationAvatar(first.first, first.second)
        val secondBitmap = renderNotificationAvatar(second.first, second.second)
        if (firstBitmap != null) {
            canvas.drawBitmap(firstBitmap, null, Rect(0, 0, mini, mini), null)
        }
        if (secondBitmap != null) {
            val offset = size - mini
            canvas.drawBitmap(
                secondBitmap,
                null,
                Rect(offset, offset, size, size),
                null,
            )
        }
        out
    }.getOrNull()
}

private fun centreCropSquare(photo: Bitmap): Bitmap? = runCatching {
    val size = NOTIFICATION_AVATAR_PX
    if (photo.width == size && photo.height == size) return@runCatching photo
    val side = minOf(photo.width, photo.height)
    val left = (photo.width - side) / 2
    val top = (photo.height - side) / 2
    val cropped = Bitmap.createBitmap(photo, left, top, side, side)
    if (side == size) {
        cropped
    } else {
        Bitmap.createScaledBitmap(cropped, size, size, true)
    }
}.getOrNull()

private fun drawInitialsAvatar(initials: String?): Bitmap {
    val size = NOTIFICATION_AVATAR_PX
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    paint.color = if (initials != null) AVATAR_TINT else UNKNOWN_GREY
    canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
    if (initials != null) {
        paint.color = AVATAR_FOREGROUND
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        // Sized for the adaptive-icon viewport: the system masks the
        // outer band, so the letters sit inside the safe zone.
        paint.textSize = size * 0.34f
        paint.textAlign = Paint.Align.CENTER
        val metrics = paint.fontMetrics
        val baseline = size / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(initials, size / 2f, baseline, paint)
    } else {
        paint.color = UNKNOWN_FOREGROUND
        val centre = size / 2f
        canvas.drawCircle(centre, size * 0.40f, size * 0.16f, paint)
        canvas.drawArc(
            RectF(
                centre - size * 0.30f,
                size * 0.58f,
                centre + size * 0.30f,
                size * 1.08f,
            ),
            180f,
            180f,
            true,
            paint,
        )
    }
    return bitmap
}

/** A [Person] carrying [avatar] as its icon, when one rendered. */
internal fun notificationPerson(
    name: String,
    key: String,
    avatar: Bitmap?,
): Person = Person.Builder()
    .setName(name)
    .setKey(key)
    .also { builder ->
        avatar?.let { builder.setIcon(IconCompat.createWithBitmap(it)) }
    }
    .build()

/**
 * Publishes (or refreshes) the long-lived conversation shortcut and
 * returns its id, or null when publishing failed — the notification
 * then posts without the association, exactly as before. The
 * shortcut's intent is the same authenticated open-conversation
 * intent the notification tap uses, so a launcher/sharesheet tap
 * lands in the same thread through the same token check.
 */
internal fun publishConversationShortcut(
    context: Context,
    conversationId: Long,
    label: String,
    avatar: Bitmap?,
    person: Person,
    openIntent: Intent,
): String? {
    val shortcutId = conversationShortcutId(conversationId)
    val shortcut = runCatching {
        ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIntent(openIntent)
            .setLongLived(true)
            .setPerson(person)
            .setLocusId(LocusIdCompat(shortcutId))
            .also { builder ->
                avatar?.let {
                    builder.setIcon(IconCompat.createWithAdaptiveBitmap(it))
                }
            }
            .build()
    }.getOrNull() ?: return null
    return runCatching {
        ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
        shortcutId
    }.onFailure {
        Timber.w(it, "conversation shortcut publish failed")
    }.getOrNull()
}

/**
 * Removes a conversation's shortcut, dynamic and long-lived copies:
 * a vaulted (or deleted) conversation must not keep a
 * system-visible label/avatar in the launcher or sharesheet.
 */
internal fun removeConversationShortcut(context: Context, conversationId: Long) {
    val ids = listOf(conversationShortcutId(conversationId))
    runCatching { ShortcutManagerCompat.removeDynamicShortcuts(context, ids) }
        .onFailure { Timber.w(it, "conversation shortcut removal failed") }
    runCatching { ShortcutManagerCompat.removeLongLivedShortcuts(context, ids) }
        .onFailure { Timber.w(it, "conversation shortcut removal failed") }
}

/** Removes every conversation shortcut (panic wipe). */
internal fun removeAllConversationShortcuts(context: Context) {
    runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(context) }
        .onFailure { Timber.w(it, "conversation shortcut removal failed") }
}
