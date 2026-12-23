/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.scheduled

import com.relay.sms.domain.model.ScheduledMessage

/** Which scheduled messages the Scheduled screen lists. */
internal enum class ScheduledFilter {
    ALL,
    ONE_TIME,
    RECURRING,
}

/** Pure filter predicate, unit-testable without a Compose host. */
internal fun scheduledFilterMatches(
    message: ScheduledMessage,
    filter: ScheduledFilter,
): Boolean = when (filter) {
    ScheduledFilter.ALL -> true
    ScheduledFilter.ONE_TIME -> message.recurrence == null
    ScheduledFilter.RECURRING -> message.recurrence != null
}
