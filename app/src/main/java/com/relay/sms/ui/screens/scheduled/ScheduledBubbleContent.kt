/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.scheduled

import com.relay.sms.data.stickers.hideSignalPackLink
import com.relay.sms.domain.model.ScheduledMessage
import java.util.Calendar
import java.util.Locale

/**
 * Round 71 item 22 — what a scheduled row's thread-style bubble
 * shows. A scheduled message with text shows the text; a scheduled
 * MMS with no text (image-only) shows the attachment placeholder
 * line instead of an empty bubble — the thread's restored-MMS rule
 * ([com.relay.sms.ui.components.MessageBubble] shows
 * `bubble_mms_parts_missing` for a content-less MMS) adapted here:
 * nothing is missing, the attachment simply has no caption yet, so
 * the bubble names it rather than apologising for it. A row with
 * neither text nor attachments (which the scheduler should never
 * produce) renders its empty body — never a crash, never a
 * placeholder that claims an attachment that is not there.
 */
sealed interface ScheduledBubbleContent {
    data class Text(val body: String) : ScheduledBubbleContent
    data object AttachmentOnly : ScheduledBubbleContent
}

fun scheduledBubbleContent(body: String, hasAttachments: Boolean): ScheduledBubbleContent =
    when {
        // A scheduled Signal pack offer shows its label, never
        // the install URL (the stored body still sends as-is).
        body.isNotBlank() -> ScheduledBubbleContent.Text(hideSignalPackLink(body))
        hasAttachments -> ScheduledBubbleContent.AttachmentOnly
        else -> ScheduledBubbleContent.Text(body)
    }

/** Midnight starting the day that holds [timestampMillis], same locale as the formatters. */
internal fun startOfDayMillis(timestampMillis: Long, locale: Locale): Long {
    return Calendar.getInstance(locale).apply {
        timeInMillis = timestampMillis
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}

/**
 * Round 71 item 22 — the pending list grouped by send day, earliest
 * day first, rows in scheduled order inside each day. The pure half
 * of [pendingDayGroups]: the list is already scheduledAt-sorted, so
 * `groupBy` keeps the groups earliest-first and the order inside
 * each group. Extracted so the grouping is unit-testable without a
 * LazyColumn — the day headers the screen renders come from exactly
 * these groups.
 */
internal fun groupScheduledByDay(
    pending: List<ScheduledMessage>,
    locale: Locale,
): List<Pair<Long, List<ScheduledMessage>>> =
    pending.groupBy { startOfDayMillis(it.scheduledAt, locale) }.toList()
        // The caller passes scheduledAt-sorted rows, but the sort
        // is the function's own contract ("earliest day first"):
        // groupBy alone keeps first-occurrence order, so an
        // unsorted input would emit the days out of order.
        .sortedBy { it.first }
