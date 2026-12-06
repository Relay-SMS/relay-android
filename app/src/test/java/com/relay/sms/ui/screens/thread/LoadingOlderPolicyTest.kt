/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The "Loading messages" pill belongs to user-started pagination
 * only: live arrivals (HD image/video chunks, sticker/pack parts,
 * group messages) must never raise it, and near-top layout alone
 * must never start a page load without a user scroll.
 */
class LoadingOlderPolicyTest {

    @Test fun `live chunk arrival with no pending load never shows the pill`() {
        // Window smaller than the tail limit with older history
        // beyond it — the exact shape that used to flash the pill
        // on every incoming chunk.
        assertThat(
            loadingOlderAfterWindow(pendingLimit = null, windowSize = 37, hasMore = true),
        ).isFalse()
        assertThat(
            loadingOlderAfterWindow(pendingLimit = null, windowSize = 50, hasMore = true),
        ).isFalse()
        assertThat(
            loadingOlderAfterWindow(pendingLimit = null, windowSize = 0, hasMore = false),
        ).isFalse()
    }

    @Test fun `user-started load stays up until the widened window lands`() {
        // Live message lands first, widened window not yet here.
        assertThat(
            loadingOlderAfterWindow(pendingLimit = 250, windowSize = 51, hasMore = true),
        ).isTrue()
        // Widened window lands.
        assertThat(
            loadingOlderAfterWindow(pendingLimit = 250, windowSize = 250, hasMore = true),
        ).isFalse()
        // History runs out before the window fills.
        assertThat(
            loadingOlderAfterWindow(pendingLimit = 250, windowSize = 80, hasMore = false),
        ).isFalse()
    }

    @Test fun `near top without a user scroll does not paginate`() {
        assertThat(
            shouldAutoLoadOlder(
                nearTop = true,
                hasMore = true,
                isLoadingOlder = false,
                isScrollInProgress = false,
            ),
        ).isFalse()
    }

    @Test fun `genuine scroll-up near the top paginates once`() {
        assertThat(
            shouldAutoLoadOlder(
                nearTop = true,
                hasMore = true,
                isLoadingOlder = false,
                isScrollInProgress = true,
            ),
        ).isTrue()
        // Already loading, fully loaded, or not near the top: no.
        assertThat(
            shouldAutoLoadOlder(
                nearTop = true,
                hasMore = true,
                isLoadingOlder = true,
                isScrollInProgress = true,
            ),
        ).isFalse()
        assertThat(
            shouldAutoLoadOlder(
                nearTop = true,
                hasMore = false,
                isLoadingOlder = false,
                isScrollInProgress = true,
            ),
        ).isFalse()
        assertThat(
            shouldAutoLoadOlder(
                nearTop = false,
                hasMore = true,
                isLoadingOlder = false,
                isScrollInProgress = true,
            ),
        ).isFalse()
    }
}
