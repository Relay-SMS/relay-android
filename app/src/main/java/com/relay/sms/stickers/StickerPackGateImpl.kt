/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.relay.sms.domain.stickers.StickerPackGate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round A — the install gate hook, v1 implementation: always open.
 *
 * ONLY the plus-icon install flow consults [canAddStickerPack], and
 * only for [com.relay.sms.domain.stickers.StickerPackInstallSource.SELF_IMPORT].
 * Sharing, sending from an installed pack, installing a received pack
 * and the built-in pack are never gated. No licence infrastructure
 * is built now: when the Pro tier ships, this is the ONE place that
 * changes — it answers from the entitlement store instead of `true` —
 * and trial end / Pro lapse still never revokes installed packs,
 * only the ability to install NEW packs via the plus icon.
 */
@Singleton
class StickerPackGateImpl @Inject constructor() : StickerPackGate {
    override fun canAddStickerPack(): Boolean = true
}
