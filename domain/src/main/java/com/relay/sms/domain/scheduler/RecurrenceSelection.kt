/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.scheduler

import java.time.ZoneId

/**
 * Relay Pro — what the schedule flow's repeat picker currently
 * holds, before the first send time is known (the preset step
 * picks repeat and time in one dialog, and "Pick a date and time"
 * carries the selection through the date/time pickers).
 *
 * [cadence] null is "Does not repeat". [custom] distinguishes the
 * Custom row (every [interval] days / weeks / months, weekly on
 * [weekdays] with 0 = Sunday, ending at [untilMs] inclusive or
 * after [count] occurrences total including the first) from the
 * plain Daily / Weekly / Monthly rows, whose interval is 1 and
 * which never end. The custom fields keep their values while a
 * plain row is selected, so flipping back to Custom restores
 * them; [toRule] reads them only for a custom selection.
 */
data class RecurrenceSelection(
    val cadence: RecurrenceCadence? = null,
    val custom: Boolean = false,
    val interval: Int = 1,
    val weekdays: Set<Int>? = null,
    val untilMs: Long? = null,
    val count: Int? = null,
) {
    /**
     * Whether the picker may confirm: a plain row (or none) always
     * may; a custom row needs an in-range interval, at least one
     * weekday when weekly, and an in-range count when it ends by
     * count — the same ranges [RecurrenceRule.isValid] enforces
     * at the sync boundary.
     */
    val isValid: Boolean
        get() = !custom || cadence == null || (
            interval in 1..RecurrenceRule.MAX_INTERVAL &&
                (cadence != RecurrenceCadence.WEEKLY || !weekdays.isNullOrEmpty()) &&
                (count == null || count in 1..RecurrenceRule.MAX_COUNT)
            )

    /** The rule this selection means for a first send at [firstSendAtMs]. */
    fun toRule(firstSendAtMs: Long, zone: ZoneId): RecurrenceRule? =
        if (custom) {
            RecurrenceRule.forCustom(
                cadence = cadence,
                interval = interval,
                weekdays = weekdays,
                untilMs = untilMs,
                count = count,
                firstSendAtMs = firstSendAtMs,
                zone = zone,
            )
        } else {
            RecurrenceRule.forCadence(cadence, firstSendAtMs, zone)
        }
}
