/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import com.relay.sms.domain.model.Message

/**
 * The non-leader captions of an expanding photo stack, kept
 * under the first photo while the spill runs and shrunk away
 * with [fraction] (1 → 0 across the spill). Collapsed, these
 * captions render below the stack inside the leader item;
 * expanded, each rejoins its own photo further down. Dropping
 * them from the leader item in the first expanded frame shrank
 * that item by their full height at once, and the preceding
 * bubble dropped down beside the first photo before the
 * per-frame anchor could re-pin (Kristin 2026-12-05). Keeping
 * them here, clipped to a shrinking slot and fading, makes the
 * leader item's height continuous across the swap — the same
 * continuity the first photo's slot interpolation gives the
 * photo itself. No timestamp: the expanded member's own caption
 * carries its time when it lands.
 */
@Suppress("LongParameterList")
@Composable
internal fun DepartingGroupCaptions(
    members: List<Message>,
    isOutgoing: Boolean,
    isIncomingGroup: Boolean,
    customBubbleColorArgb: Int?,
    fraction: Float,
    onPhoneClick: (String) -> Unit,
    toggles: BubbleMenuToggles?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
            ),
        horizontalArrangement = if (isOutgoing) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start,
            modifier = Modifier
                .alpha(fraction.coerceIn(0f, 1f))
                .imageGroupLeaderExpand(fraction),
        ) {
            members.forEachIndexed { index, captioned ->
                // The leader bubble's own bottom padding (3dp)
                // plus this spacer matches the collapsed stack's
                // 4dp caption gap; later captions keep the full
                // 4dp between themselves, as collapsed.
                Spacer(Modifier.size(if (index == 0) 1.dp else 4.dp))
                StackCaptionBubble(
                    message = captioned,
                    isOutgoing = isOutgoing,
                    customBubbleColorArgb = customBubbleColorArgb,
                    onExpand = {},
                    onLongClick = {},
                    onPhoneClick = onPhoneClick,
                    toggles = toggles,
                )
            }
        }
    }
}

/**
 * Departing captions (see
 * [com.relay.sms.ui.screens.thread.imageGroupDepartingCaptions]):
 * while this leader's stack spills open, the other members'
 * captions stay under the first photo and shrink away, instead
 * of leaving the leader item in the first expanded frame and
 * dropping the preceding bubble down beside the first photo.
 */
@Suppress("LongParameterList")
@Composable
internal fun DepartingCaptionsSlot(
    msg: Message,
    imageGroup: com.relay.sms.ui.screens.thread.ImageGroup?,
    imageGroupExpanded: Boolean,
    imageGroupExpandProgress: androidx.compose.runtime.State<Float>?,
    isIncomingGroup: Boolean,
    bubbleColorArgb: Int?,
    onPhoneClick: (String) -> Unit,
    toggles: BubbleMenuToggles?,
) {
    val departingCaptions = if (imageGroupExpanded) {
        imageGroup?.let {
            com.relay.sms.ui.screens.thread.imageGroupDepartingCaptions(it, msg)
        }
    } else {
        null
    }
    if (!departingCaptions.isNullOrEmpty() && imageGroupExpandProgress != null) {
        DepartingGroupCaptions(
            members = departingCaptions,
            isOutgoing = msg.isOutgoing,
            isIncomingGroup = isIncomingGroup,
            customBubbleColorArgb = bubbleColorArgb,
            fraction = com.relay.sms.ui.screens.thread
                .imageGroupDepartingCaptionFraction(imageGroupExpandProgress.value),
            onPhoneClick = onPhoneClick,
            toggles = toggles,
        )
    }
}
