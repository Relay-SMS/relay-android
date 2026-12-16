/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.mms

import com.relay.sms.core.mms.MmsSizePolicy

/**
 * Port: the plain-MMS total payload budget (text + attachments)
 * for sends on a subscription, resolved from the sending carrier's
 * Android carrier config by the data layer. Domain stays free of
 * Android telephony APIs; the sizing policy itself lives in
 * [MmsSizePolicy].
 *
 * The default keeps every existing test and unbound caller on the
 * historic conservative budget. Hilt binds the real carrier-backed
 * implementation on the hub phone; a linked client never resolves
 * its own SIM here because the hub is the sending device.
 */
interface MmsPayloadBudgetProvider {

    /** Payload budget in bytes for [subId] (null = default SMS SIM). */
    fun payloadBudgetBytes(subId: Int? = null): Long

    object Conservative : MmsPayloadBudgetProvider {
        override fun payloadBudgetBytes(subId: Int?): Long =
            MmsSizePolicy.FALLBACK_PAYLOAD_BUDGET_BYTES
    }
}
