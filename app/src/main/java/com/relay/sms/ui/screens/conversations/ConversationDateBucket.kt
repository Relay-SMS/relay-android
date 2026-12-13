/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.annotation.StringRes
import com.relay.sms.R
import java.util.Calendar

/**
 * The date bucket a conversation falls in, from its last message:
 * Today / Yesterday / This week / This month / Older, in that order.
 *
 * The windows roll from the start of today — This week is the last
 * 7 days, This month the last 30 — matching the desktop list and
 * the details panel. Calendar weeks were wrong here: on a Sunday
 * (a new calendar week in en-US) a Friday text landed in This
 * month, so This week vanished every weekend boundary.
 */
internal enum class ConversationDateBucket(@StringRes val labelRes: Int) {
    TODAY(R.string.date_today),
    YESTERDAY(R.string.date_yesterday),
    THIS_WEEK(R.string.date_this_week),
    THIS_MONTH(R.string.date_this_month),
    OLDER(R.string.date_older),
}

/** Buckets one timestamp. Pure — [nowMillis] exists so tests can pin "today". */
internal fun dateBucketFor(
    timestampMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
): ConversationDateBucket {
    // Boundaries via Calendar.add(DATE, …), not fixed 24h arithmetic,
    // so a DST transition inside the window cannot shift a boundary
    // by an hour.
    fun startOfDayMinus(days: Int): Long = Calendar.getInstance().apply {
        timeInMillis = nowMillis
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.DATE, -days)
    }.timeInMillis
    // One `when`, one return (Detekt ReturnCount): the buckets are
    // checked in order, so an earlier match wins.
    return when {
        timestampMillis >= startOfDayMinus(0) -> ConversationDateBucket.TODAY
        timestampMillis >= startOfDayMinus(1) -> ConversationDateBucket.YESTERDAY
        timestampMillis >= startOfDayMinus(7) -> ConversationDateBucket.THIS_WEEK
        timestampMillis >= startOfDayMinus(30) -> ConversationDateBucket.THIS_MONTH
        else -> ConversationDateBucket.OLDER
    }
}
