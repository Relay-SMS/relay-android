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
 * The sticker gate, answering from the live entitlement:
 * Free keeps 3 packs usable (more installed covers the
 * drawer with the overlay), Pro is unlimited, and creating
 * a custom pack is Pro only while Signal / Telegram /
 * received installs stay Free (Kristin 2026-12-14). GIFs
 * are never gated; the built-in Relay Mix pack counts
 * toward the Free limit while installed and can be removed
 * to free a slot. Trial end / Pro lapse never deletes a pack.
 */
@Singleton
class StickerPackGateImpl @Inject constructor() : StickerPackGate {
    override fun isPro(): Boolean = ProEntitlement.current.pro
}
