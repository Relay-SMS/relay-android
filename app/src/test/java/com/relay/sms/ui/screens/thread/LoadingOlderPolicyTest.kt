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

    @Test fun `landing on a search match does not page newer without a scroll down`() {
        // The anchored window loads context below the match; merely
        // landing there (bottom edge near the newest loaded row)
        // must not start paging — only scrolling down does.
        assertThat(
            shouldAutoLoadNewer(
                nearBottom = true,
                hasMoreNewer = true,
                isLoadingNewer = false,
                isScrollInProgress = false,
            ),
        ).isFalse()
        assertThat(
            shouldAutoLoadNewer(
                nearBottom = true,
                hasMoreNewer = true,
                isLoadingNewer = false,
                isScrollInProgress = true,
            ),
        ).isTrue()
        // Already loading, thread end reached, or not near the
        // bottom: no.
        assertThat(
            shouldAutoLoadNewer(
                nearBottom = true,
                hasMoreNewer = true,
                isLoadingNewer = true,
                isScrollInProgress = true,
            ),
        ).isFalse()
        assertThat(
            shouldAutoLoadNewer(
                nearBottom = true,
                hasMoreNewer = false,
                isLoadingNewer = false,
                isScrollInProgress = true,
            ),
        ).isFalse()
        assertThat(
            shouldAutoLoadNewer(
                nearBottom = false,
                hasMoreNewer = true,
                isLoadingNewer = false,
                isScrollInProgress = true,
            ),
        ).isFalse()
    }

    @Test fun `load newer stays in flight until the widened side lands or exhausts`() {
        assertThat(
            loadingNewerAfterWindow(pendingCount = null, loadedNewerCount = 50, hasMoreNewer = true),
        ).isFalse()
        // Live arrival below the anchor first: still loading.
        assertThat(
            loadingNewerAfterWindow(pendingCount = 250, loadedNewerCount = 51, hasMoreNewer = true),
        ).isTrue()
        // Widened side lands.
        assertThat(
            loadingNewerAfterWindow(pendingCount = 250, loadedNewerCount = 250, hasMoreNewer = true),
        ).isFalse()
        // Thread end reached before the page fills.
        assertThat(
            loadingNewerAfterWindow(pendingCount = 250, loadedNewerCount = 80, hasMoreNewer = false),
        ).isFalse()
    }
}
