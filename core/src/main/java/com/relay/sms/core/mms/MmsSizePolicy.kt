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
 * Dynamic plain-MMS sizing policy (Kristin 2026-12-15).
 *
 * Android can report the SENDING subscription's carrier-configured
 * MMS maximum (`maxMessageSize`), but it cannot report the
 * recipient's carrier limit: numbers port between carriers, group
 * MMS mixes carriers, and intercarrier MMS commonly transcodes or
 * rejects above roughly 300-600 KB even when the sender's carrier
 * allows 1 MB or more. Relay therefore uses the sender limit only
 * up to a conservative intercarrier ceiling, with overhead reserved
 * for the MMS PDU headers, SMIL and a short caption.
 *
 * Unknown, missing or implausible carrier config keeps the historic
 * conservative budget ([MmsConstants.CARRIER_PAYLOAD_CAP_BYTES],
 * 280 KiB), so permission denial or a SIM-less tablet never makes
 * sends larger than they are today. Android's built-in 300 KiB
 * default is also treated as unknown: it can appear when no carrier
 * value was supplied, and Relay only sizes above the fallback from
 * a factual carrier-config number, never a guessed or default one.
 * A valid carrier limit below the fallback is respected, never
 * raised to the fallback.
 */
object MmsSizePolicy {

    /** Historic conservative budget when carrier config is unknown. */
    const val FALLBACK_PAYLOAD_BUDGET_BYTES: Long =
        MmsConstants.CARRIER_PAYLOAD_CAP_BYTES

    /**
     * Intercarrier ceiling for the total MMS payload (text +
     * attachments + PDU overhead), however large the sender
     * carrier's own limit is. 600 KiB is the widely published
     * safe maximum across carriers; using a sender's full 1-3 MB
     * would gamble on the recipient's unknown carrier.
     */
    const val MAX_PAYLOAD_BUDGET_BYTES: Long = 600L * 1024L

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
