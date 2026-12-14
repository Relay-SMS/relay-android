/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.stickers

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-12/14: 3 packs usable on Free, overlay
 * beyond that, no deletion; only custom-pack creation is
 * Pro — Signal, Telegram and received installs stay Free.
 */
class StickerPackAccessPolicyTest {

    private val ids = listOf("a", "b", "c", "d", "e")

    @Test fun `pro activates every pack`() {
        assertThat(StickerPackAccessPolicy.activeIds(ids, listOf("a"), true))
            .containsExactlyElementsIn(ids).inOrder()
    }

    @Test fun `free with no choice keeps the first three active`() {
        assertThat(StickerPackAccessPolicy.activeIds(ids, null, false))
            .containsExactly("a", "b", "c").inOrder()
    }

    @Test fun `free stored choice is honored and capped at three`() {
        assertThat(
            StickerPackAccessPolicy.activeIds(ids, listOf("e", "d", "c", "b"), false),
        ).containsExactly("e", "d", "c").inOrder()
        assertThat(
            StickerPackAccessPolicy.activeIds(ids, listOf("gone", "e"), false),
        ).containsExactly("e")
        assertThat(StickerPackAccessPolicy.activeIds(ids, emptyList(), false))
            .isEmpty()
    }

    @Test fun `overlay only for free over three installed packs`() {
        assertThat(StickerPackAccessPolicy.exceedsFreePackLimit(3, false)).isFalse()
        assertThat(StickerPackAccessPolicy.exceedsFreePackLimit(4, false)).isTrue()
        assertThat(StickerPackAccessPolicy.exceedsFreePackLimit(30, true)).isFalse()
    }

    @Test fun `only custom creation needs pro to install`() {
        val policy = StickerPackAccessPolicy
        assertThat(
            policy.canInstall(StickerPackInstallSource.CUSTOM_CREATION, false),
        ).isFalse()
        assertThat(
            policy.canInstall(StickerPackInstallSource.CUSTOM_CREATION, true),
        ).isTrue()
        for (source in listOf(
            StickerPackInstallSource.SIGNAL_LINK,
            StickerPackInstallSource.TELEGRAM_LINK,
            StickerPackInstallSource.RECEIVED_PACK,
        )) {
            assertThat(policy.canInstall(source, false)).isTrue()
            assertThat(policy.canInstall(source, true)).isTrue()
        }
    }

    @Test fun `activating a fourth on free is refused until a swap`() {
        assertThat(StickerPackAccessPolicy.canActivate(2, false)).isTrue()
        assertThat(StickerPackAccessPolicy.canActivate(3, false)).isFalse()
        assertThat(StickerPackAccessPolicy.canActivate(30, true)).isTrue()
    }
}
