/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.core.mms

import kotlin.math.max
import kotlin.math.min

/**
 * Plain-MMS sizing policy.
 *
 * Android can report the SENDING subscription's carrier-configured
 * MMS maximum (`maxMessageSize`), but it cannot report the
 * recipient's carrier limit: numbers port between carriers, group
 * MMS mixes carriers, and intercarrier MMS commonly transcodes or
 * rejects above roughly 300 KB even when the sender's carrier
 * allows 1 MB or more.
 *
 * 2026-12-23 simplification (Kristin): sizing UP from the historic
 * 280 KiB budget toward a 600 KiB ceiling (2026-12-16) coincided
 * with MMS sends stalling with no completion callback on two
 * different people's phones — plain GIF and encrypted image/sticker
 * alike. The sender-carrier number is not evidence the recipient's
 * carrier or the intercarrier gateway accepts that size, and a
 * stalled dispatch blocks Android's serial MMS queue behind it.
 * The budget therefore never exceeds the historic known-good
 * 280 KiB ([MmsConstants.CARRIER_PAYLOAD_CAP_BYTES]); carrier
 * detection now only ever sizes DOWN, respecting a valid carrier
 * limit below the fallback. Larger encrypted media chunks at
 * 220 KiB as it did before single-MMS-first; plain media shrinks
 * to the same budget it always sent at.
 */
object MmsSizePolicy {

    /** Historic conservative budget when carrier config is unknown. */
    const val FALLBACK_PAYLOAD_BUDGET_BYTES: Long =
        MmsConstants.CARRIER_PAYLOAD_CAP_BYTES

    /**
     * Ceiling for the total MMS payload (text + attachments),
     * however large the sender carrier's own limit is: the
     * historic 280 KiB budget every send used before carrier
     * upsizing. See the class doc for why this is not raised.
     */
    const val MAX_PAYLOAD_BUDGET_BYTES: Long =
        MmsConstants.CARRIER_PAYLOAD_CAP_BYTES

    /** Smallest carrier maximum treated as a real config value. */
    const val MIN_PLAUSIBLE_CARRIER_MAX_BYTES: Long = 64L * 1024L

    /**
     * Android's built-in MMS maximum default. Indistinguishable
     * from a carrier that genuinely reports the same value, so it
     * is not evidence for sizing above the fallback.
     */
    const val ANDROID_DEFAULT_CARRIER_MAX_BYTES: Long = 300L * 1024L

    /** Never size a payload below this, even for a tiny carrier max. */
    const val MIN_PAYLOAD_BUDGET_BYTES: Long = 32L * 1024L

    /** Reserved inside a sticker's share for headers/SMIL/caption. */
    const val STICKER_RESERVE_BYTES: Long = 24L * 1024L

    /**
     * Total plain-MMS payload budget for a carrier maximum of
     * [carrierMaxBytes] (null when Android could not report one).
     * The budget is the carrier max minus the larger of 16 KiB or
     * 5% overhead, capped at [MAX_PAYLOAD_BUDGET_BYTES].
     */
    fun payloadBudgetBytes(carrierMaxBytes: Long?): Long {
        val carrierMax = carrierMaxBytes
            ?.takeIf { it >= MIN_PLAUSIBLE_CARRIER_MAX_BYTES }
            ?.takeIf { it != ANDROID_DEFAULT_CARRIER_MAX_BYTES }
            ?: return FALLBACK_PAYLOAD_BUDGET_BYTES
        val overhead = max(16L * 1024L, carrierMax / 20L)
        return min(MAX_PAYLOAD_BUDGET_BYTES, carrierMax - overhead)
            .coerceAtLeast(MIN_PAYLOAD_BUDGET_BYTES)
    }

    /**
     * File-size target for one plain-MMS sticker inside a payload
     * budget of [payloadBudgetBytes]: the budget minus the
     * header/SMIL/caption reserve. At the fallback budget this is
     * the historic 256 KiB target.
     */
    fun stickerTargetBytes(payloadBudgetBytes: Long): Long =
        (payloadBudgetBytes - STICKER_RESERVE_BYTES)
            .coerceAtLeast(MIN_PAYLOAD_BUDGET_BYTES)
}
