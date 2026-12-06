/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

/**
 * Whether the "Loading messages" pill may show after a window
 * emission. Only a pagination load the user actually started
 * ([pendingLimit] non-null, set by `loadOlder`) can keep it up,
 * and only until the widened window lands or history runs out.
 * A live update — an incoming HD image/video chunk, a sticker or
 * pack part, a group message — carries no pending limit, so it
 * can never raise the pill on its own, whatever the window size
 * and `hasMore` happen to be on that emission.
 */
internal fun loadingOlderAfterWindow(
    pendingLimit: Int?,
    windowSize: Int,
    hasMore: Boolean,
): Boolean = pendingLimit != null && hasMore && windowSize < pendingLimit

/**
 * Whether the thread may auto-load the next older page. Being
 * near the top is not enough: a live chunk arrival or a layout
 * change can put the last visible item near the top with no
 * user gesture at all (a short or heavily grouped feed), and
 * that must not paginate — only a genuine user scroll does.
 */
internal fun shouldAutoLoadOlder(
    nearTop: Boolean,
    hasMore: Boolean,
    isLoadingOlder: Boolean,
    isScrollInProgress: Boolean,
): Boolean = nearTop && hasMore && !isLoadingOlder && isScrollInProgress
