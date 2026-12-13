/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.util.Calendar

/**
 * The conversation list's date buckets roll from the start of today
 * (last 7 / 30 days), matching desktop. Regression: calendar weeks
 * put a Friday text in This month once Sunday started a new week,
 * so This week disappeared at every weekend boundary.
 */
class ConversationDateBucketTest {

    // Sunday 2026-12-13 00:29 local — the reported case. Friday
    // 2026-12-11 is two days back but in the previous calendar week.
    private val now: Long = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 13, 0, 29, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun daysAgo(days: Int, hour: Int = 12): Long = Calendar.getInstance().apply {
        timeInMillis = now
        add(Calendar.DATE, -days)
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    @Test
    fun `today and yesterday on a Sunday`() {
        assertThat(dateBucketFor(daysAgo(0, hour = 0), now))
            .isEqualTo(ConversationDateBucket.TODAY)
        assertThat(dateBucketFor(daysAgo(1), now))
            .isEqualTo(ConversationDateBucket.YESTERDAY)
    }

    @Test
    fun `two days ago is this week even across the calendar-week boundary`() {
        assertThat(dateBucketFor(daysAgo(2), now))
            .isEqualTo(ConversationDateBucket.THIS_WEEK)
        assertThat(dateBucketFor(daysAgo(7), now))
            .isEqualTo(ConversationDateBucket.THIS_WEEK)
    }

    @Test
    fun `this month rolls 30 days then older`() {
        assertThat(dateBucketFor(daysAgo(8), now))
            .isEqualTo(ConversationDateBucket.THIS_MONTH)
        assertThat(dateBucketFor(daysAgo(30), now))
            .isEqualTo(ConversationDateBucket.THIS_MONTH)
        assertThat(dateBucketFor(daysAgo(31), now))
            .isEqualTo(ConversationDateBucket.OLDER)
    }
}
