/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.stickers.StickerPackGate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The active-pack gate, answering from the live entitlement
 * (Kristin 2026-12-12): Free keeps 3 packs active (custom
 * uploads count), the rest stay installed dimmed and
 * inaccessible until swapped in; Pro activates all. Installing
 * is never refused, GIFs and the built-in pack are never
 * gated, and trial end / Pro lapse never deletes a pack.
 */
@Singleton
class StickerPackGateImpl @Inject constructor() : StickerPackGate {
    override fun isPro(): Boolean = ProEntitlement.current.pro
}
