/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.licensing

/**
 * Vault expiry policy (Kristin, 2026-12-12): when Pro lapses, existing
 * Vault conversations stay visible and can always be moved back out —
 * existing data is never held hostage. Adding a conversation to the
 * Vault and messaging inside a Vault conversation need Pro; the
 * Move-to-Vault actions render disabled/grayed with the PRO pill for
 * free users.
 */
object VaultAccessPolicy {

    // Viewing the Vault and moving conversations OUT of it are
    // always allowed, free or Pro — no gate function exists for
    // them, so no caller can gate them by accident.

    /** Moving a conversation INTO the Vault needs Pro. */
    fun canMoveIntoVault(entitlement: Entitlement): Boolean = entitlement.pro

    /** Messaging inside a Vault conversation needs Pro; outside, always. */
    fun canMessage(inVault: Boolean, entitlement: Entitlement): Boolean =
        !inVault || entitlement.pro
}
