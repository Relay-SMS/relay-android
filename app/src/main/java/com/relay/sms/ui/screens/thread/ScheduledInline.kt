/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.relay.sms.R
import com.relay.sms.domain.model.ScheduledMessage
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Round 71 item 21 — scheduled messages inline in the thread: the
 * pure rules behind [ThreadViewModel.pendingScheduled] and the
 * thread's inline bubble, kept free of Android/Compose APIs so
 * plain-JVM tests can pin them (see `ThreadScheduledInlineTest`).
 *
 * What counts as "scheduled" for inline display is exactly what the
 * Scheduled list screen shows in its pending section: rows the
 * repository's `observePending` yields (PENDING, plus the SENDING
 * claim projected to PENDING by the mapper — a send claimed seconds
 * ago is still, to the user, a send waiting to go out). SENT,
 * FAILED, CANCELLED and INTERRUPTED rows never render inline: a
 * failed scheduled message is a separate state with its own retry
 * affordance on the Scheduled screen, not the FAILED-message retry
 * pill. The vault rule rides the repository flow itself
 * (`masquerLeCoffre`): a locked vault's rows never reach the
 * thread, the same as the list screen.
 */
object ScheduledInline {

    /**
     * The pending schedules for [conversationId], in fire order
     * (`scheduledAt` ASC — the DAO already orders that way; the
     * sort here keeps the rule true even if the source changes).
     *
     * - rows with no conversation (`conversationId == null`) belong
     *   to no thread and never render;
     * - [isClientMode] keeps only this device's own schedules (a
     *   non-null `clientMessageId`): hub-created schedules are not
     *   mirrored to a linked device — the same scope as the
     *   Scheduled list screen's client filter, so the tablet shows
     *   exactly the schedules it created, and the phone shows all
     *   of them (phone-created and desktop-created rows land in the
     *   same store via the `schedule_message` frame);
     * - the [delayedSendId] row is excluded: the delayed-send
     *   banner already shows it, and an inline bubble for the same
     *   row would be a duplicate with a second Cancel.
     */
    fun pendingScheduledForConversation(
        rows: List<ScheduledMessage>,
        conversationId: Long,
        isClientMode: Boolean,
        delayedSendId: Long? = null,
    ): List<ScheduledMessage> = rows
        .filter { it.conversationId == conversationId }
        .filter { it.state == ScheduledMessage.State.PENDING }
        .filter { !isClientMode || it.clientMessageId != null }
        .filter { it.id != delayedSendId }
        .sortedBy { it.scheduledAt }

    /**
     * The feed order for the thread's reversed LazyColumn: the
     * leading scheduled items sit below the newest message with
     * the LATEST fire time at the very bottom (index 0 in the
     * reversed feed is the bottom of the screen, like the newest
     * message), so the earliest schedule sits closest to the
     * newest message and the list still reads chronologically
     * bottom-to-top.
     */
    fun scheduledFeedOrder(rows: List<ScheduledMessage>): List<ScheduledMessage> =
        rows.sortedByDescending { it.scheduledAt }

    /**
     * The "Scheduled for …" date, formatted exactly like the
     * Scheduled list screen's rows (`ScheduledRow`: `DateFormat`
     * MEDIUM date + SHORT time, default locale), so the thread
     * line and the list line read identically. The `scheduled_when`
     * string ("Scheduled for: %1$s") wraps it at the call site.
     */
    fun formatScheduledWhen(
        scheduledAt: Long,
        locale: Locale = Locale.getDefault(),
    ): String =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
            .format(Date(scheduledAt))

    /**
     * The text line for a scheduled MMS with an empty body: the
     * kind of the first attachment, reusing the labels the thread
     * already uses for media (`attachment_image_label` /
     * `attachment_video_label` / `attachment_file_label`). The
     * actual media is not rendered inline — the bubble shows the
     * text body when there is one, else this label — so an
     * image-only schedule never renders as an empty bubble.
     */
    fun scheduledAttachmentLabelRes(mimeType: String): Int = when {
        mimeType.startsWith("image/") -> R.string.attachment_image_label
        mimeType.startsWith("video/") -> R.string.attachment_video_label
        else -> R.string.attachment_file_label
    }
}
