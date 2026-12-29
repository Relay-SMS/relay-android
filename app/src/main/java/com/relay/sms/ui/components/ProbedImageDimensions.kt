/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import android.net.Uri

/**
 * Dimensions recovered from the image header, plus the system
 * part they came from and the transparency verdict: `true` =
 * transparent/animated (a sticker), `false` = fully opaque (a
 * small photo — Maria's bunny cards, Kristin 2026-12-28),
 * `null` = the header could not verdict it.
 */
internal data class ProbedImageDimensions(
    val width: Int,
    val height: Int,
    /** Set when the bytes came from the system MMS store, so painting reuses it. */
    val systemPartUri: Uri? = null,
    val hasTransparency: Boolean? = null,
)
