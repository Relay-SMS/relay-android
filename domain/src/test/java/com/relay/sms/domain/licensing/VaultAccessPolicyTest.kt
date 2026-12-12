/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.licensing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Pins Kristin's Vault expiry policy (2026-12-12). */
class VaultAccessPolicyTest {

    private val pro = Entitlement(pro = true)

    @Test fun `free cannot add to the vault or message inside it`() {
        assertThat(VaultAccessPolicy.canMoveIntoVault(Entitlement.FREE)).isFalse()
        assertThat(VaultAccessPolicy.canMessage(inVault = true, Entitlement.FREE)).isFalse()
    }

    @Test fun `free messaging outside the vault is untouched`() {
        assertThat(VaultAccessPolicy.canMessage(inVault = false, Entitlement.FREE)).isTrue()
    }

    @Test fun `pro can add to the vault and message inside it`() {
        assertThat(VaultAccessPolicy.canMoveIntoVault(pro)).isTrue()
        assertThat(VaultAccessPolicy.canMessage(inVault = true, pro)).isTrue()
    }
}
