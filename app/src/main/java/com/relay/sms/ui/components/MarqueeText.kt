/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.basicMarquee
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * One line of text that scrolls sideways on its own when it
 * does not fit, so a long sticker-pack title or subtitle
 * ("Capybara Patience Animated", "108 stickers ·
 * mssgs-stickers.com") can be read in full instead of
 * ending in an ellipsis (Kristin, 2026-12-16). Text that
 * fits never moves and the row height never changes, so
 * there is no layout shift either way.
 *
 * The scroll pauses at the start of every pass (initial
 * delay, then the repeat delay) and runs at a reading
 * pace. It stays still — plain ellipsis — when the user
 * has animations turned off (animator duration scale 0,
 * the system reduce-motion switch) or is exploring by
 * touch with TalkBack, where moving text fights the
 * focus rectangle. The full text is always the semantics
 * content description, so a screen reader reads the
 * whole title whether it is scrolling or truncated.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MarqueeText(
    text: String,
    style: TextStyle = TextStyle.Default,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
) {
    val context = LocalContext.current
    val still = animationsOff(context) || touchExplorationOn(context)
    Text(
        text = text,
        style = style,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .semantics { contentDescription = text }
            .then(
                if (still) {
                    Modifier
                } else {
                    Modifier.basicMarquee(
                        iterations = Int.MAX_VALUE,
                        animationMode = MarqueeAnimationMode.Immediately,
                        repeatDelayMillis = MARQUEE_PAUSE_MS,
                        initialDelayMillis = MARQUEE_PAUSE_MS,
                        spacing = MarqueeSpacing(MARQUEE_GAP_DP.dp),
                        velocity = MARQUEE_VELOCITY_DP.dp,
                    )
                },
            ),
    )
}

/** The system reduce-motion switch: animator scale 0. */
private fun animationsOff(context: Context): Boolean =
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    ) == 0f

private fun touchExplorationOn(context: Context): Boolean {
    val manager =
        context.getSystemService(Context.ACCESSIBILITY_SERVICE)
            as? AccessibilityManager
    return manager?.isTouchExplorationEnabled == true
}

private const val MARQUEE_PAUSE_MS = 1_600
private const val MARQUEE_GAP_DP = 32
private const val MARQUEE_VELOCITY_DP = 40
