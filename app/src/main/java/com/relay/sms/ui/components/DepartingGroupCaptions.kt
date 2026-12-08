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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import com.relay.sms.domain.model.Message
import kotlin.math.roundToInt

/**
 * The collapsed stack's captions while the stack spills
 * open: they shrink and fade under the leader photo as the
 * members grow below it and the leader caption grows into
 * its final place by the complementary share, so the
 * caption height transfers during the spill and nothing
 * pops back at full height when the progress clears (that
 * pop shoved the whole group up for one frame — Kristin
 * 2026-12-07, captioned group SMS flash at the end).
 * [fraction] is the departing share: 1 at tap, 0 when
 * settled.
 */
@Composable
internal fun DepartingGroupCaptions(
    captionedMembers: List<Message>,
    fraction: Float,
    isOutgoing: Boolean,
    isIncomingGroup: Boolean,
    customBubbleColorArgb: Int?,
    onPhoneClick: (String) -> Unit,
) {
    if (captionedMembers.isEmpty() || fraction <= 0f) return
    val f = fraction.coerceIn(0f, 1f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
            )
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val slotHeight = (placeable.height * f).roundToInt()
                layout(placeable.width, slotHeight) {
                    placeable.place(0, 0)
                }
            }
            .graphicsLayer {
                alpha = f
                clip = true
            },
        horizontalArrangement = if (isOutgoing) {
            Arrangement.End
        } else {
            Arrangement.Start
        },
    ) {
        Column(
            horizontalAlignment = if (isOutgoing) {
                Alignment.End
            } else {
                Alignment.Start
            },
        ) {
            captionedMembers.forEach { captioned ->
                Spacer(Modifier.size(4.dp))
                StackCaptionBubble(
                    message = captioned,
                    isOutgoing = isOutgoing,
                    customBubbleColorArgb = customBubbleColorArgb,
                    onExpand = {},
                    onLongClick = {},
                    onPhoneClick = onPhoneClick,
                    toggles = null,
                    timestampMessage = null,
                    showTimestamp = false,
                    showStatus = false,
                )
            }
        }
    }
}
