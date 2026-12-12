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
 * The install gate, answering from the live entitlement: free up to
 * three packs, unlimited with Relay Pro. ONLY the plus-icon install
 * flow consults [canAddStickerPack], and only for
 * [com.relay.sms.domain.stickers.StickerPackInstallSource.SELF_IMPORT]
 * (custom uploads included). Sharing, sending from an installed pack,
 * installing a received pack and the built-in pack are never gated,
 * and trial end / Pro lapse never revokes installed packs.
 */
@Singleton
class StickerPackGateImpl @Inject constructor() : StickerPackGate {
    override fun canAddStickerPack(currentPackCount: Int): Boolean =
        ProEntitlement.current.canAddStickerPack(currentPackCount)
}
