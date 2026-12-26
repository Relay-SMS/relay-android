/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.relay.sms.ui.theme.RelayMotion
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.brandBluePressed
import com.relay.sms.ui.theme.onBrandBlue

/**
 * Primary action button of the Relay design system: full-width, brand blue with white
 * 17sp medium text, fully rounded (pill), 53dp tall (Kristin
 * 2026-12-24: measured exact from her onboarding mockup,
 * app-wide for full-width blue Continue/Save buttons). Pressed state darkens
 * to [brandBluePressed] and scales to 0.99.
 *
 * Round 20 — the blue is dynamic-aware ([brandBlue] / [onBrandBlue]): the fixed
 * brand blue when dynamic colours are off, the wallpaper `primary` / `onPrimary`
 * when they are on.
 *
 * Feedback round 7 — large full-width buttons are pill-shaped with a non-bold
 * font, app-wide: the shape went from 10dp corners to a pill and the label
 * from [RelayText.Button] (SemiBold) to [RelayText.ButtonText] (regular).
 */
@Composable
fun RelayPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.99f else 1f,
        animationSpec = RelayMotion.fastSpatial(),
        label = "relayPrimaryPressScale",
    )
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 53.dp)
            .scale(pressScale),
        enabled = enabled,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (pressed) brandBluePressed() else brandBlue(),
            contentColor = onBrandBlue(),
            disabledContainerColor = brandBlue().copy(alpha = 0.38f),
            disabledContentColor = onBrandBlue().copy(alpha = 0.6f),
        ),
        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 14.dp),
    ) {
        Text(text = text, style = RelayText.PrimaryButtonText)
    }
}

/**
 * Compact pill button for popup actions (Kristin 2026-12-09): the Save button
 * of every dialog/sheet wears this instead of plain blue text. Same fill,
 * pressed darkening, scale, and label style as [RelayPrimaryButton], but
 * sized to its label so it sits beside a Cancel text button in a dialog's
 * button row. Popup/banner buttons are uniformly 40dp pills; primary
 * full-width buttons are 53dp and inputs are 48dp. Cancel stays [RelayTextButton].
 */
@Composable
fun RelayPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.99f else 1f,
        animationSpec = RelayMotion.fastSpatial(),
        label = "relayPillPressScale",
    )
    Button(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = 40.dp)
            .scale(pressScale),
        enabled = enabled,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (pressed) brandBluePressed() else brandBlue(),
            contentColor = onBrandBlue(),
            disabledContainerColor = brandBlue().copy(alpha = 0.38f),
            disabledContentColor = onBrandBlue().copy(alpha = 0.6f),
        ),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp),
    ) {
        Text(text = text, style = RelayText.ButtonText)
    }
}

/**
 * Destructive pill button: full-width, error-red fill with
 * on-error text, fully rounded — the delete-scope choices in
 * the E2E delete dialog (Kristin 2026-12-06) and full-length
 * delete actions such as Delete category. Same geometry and
 * label style as [RelayPrimaryButton] (53dp, 17sp Medium;
 * Kristin 2026-12-25: full-length delete buttons match Save),
 * and the same press treatment; Cancel stays the standard
 * [RelayTextButton] every other mobile dialog uses. Compact
 * popup destructive actions stay [RelayDestructiveButton] at
 * 40dp.
 */
@Composable
fun RelayDestructivePillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.99f else 1f,
        animationSpec = RelayMotion.fastSpatial(),
        label = "relayDestructivePillPressScale",
    )
    val cs = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 53.dp)
            .scale(pressScale),
        enabled = enabled,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = cs.error,
            contentColor = cs.onError,
            disabledContainerColor = cs.error.copy(alpha = 0.38f),
            disabledContentColor = cs.onError.copy(alpha = 0.6f),
        ),
        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 14.dp),
    ) {
        Text(text = text, style = RelayText.PrimaryButtonText)
    }
}

/**
 * Popup action colour (Kristin 2026-12-10): white on dark
 * surfaces, the standard Relay blue on light — never the dark
 * scheme's lightened primary, which reads as a new blue in
 * popups.
 */
@Composable
fun relayPopupActionColor(): Color {
    val surface = MaterialTheme.colorScheme.surface
    val luma = 0.2126f * surface.red + 0.7152f * surface.green + 0.0722f * surface.blue
    return if (luma < 0.5f) Color.White else brandBlue()
}

/**
 * Text action button: 16sp text with no background and a 40dp minimum hit area.
 * Pass [confirm] = true for the confirming action of a dialog, which renders 600 weight
 * instead of 400. Colour: [relayPopupActionColor].
 */
@Composable
fun RelayTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    confirm: Boolean = false,
) {
    RelayTextButtonContent(
        text = text,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        color = relayPopupActionColor(),
        textStyle = if (confirm) RelayText.Button else RelayText.ButtonText,
    )
}

/**
 * Destructive action button: the compact pill geometry of [RelayPillButton]
 * (40dp, sized to its label) in the error red — the main action of a delete /
 * block / leave popup wears a pill like Save does, never plain red text
 * (Kristin 2026-12-14). Cancel stays [RelayTextButton].
 *
 * Phase 8 — the red comes from the colour scheme: the fixed `#D7263D` was 3.47:1 on
 * the dark canvas. The light scheme keeps `#D7263D`.
 */
@Composable
fun RelayDestructiveButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.99f else 1f,
        animationSpec = RelayMotion.fastSpatial(),
        label = "relayDestructivePressScale",
    )
    val cs = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = 40.dp)
            .scale(pressScale),
        enabled = enabled,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = cs.error,
            contentColor = cs.onError,
            disabledContainerColor = cs.error.copy(alpha = 0.38f),
            disabledContentColor = cs.onError.copy(alpha = 0.6f),
        ),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp),
    ) {
        Text(text = text, style = RelayText.ButtonText)
    }
}

@Composable
private fun RelayTextButtonContent(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    color: Color,
    textStyle: TextStyle,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 40.dp),
        enabled = enabled,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.textButtonColors(
            containerColor = Color.Transparent,
            contentColor = color,
            disabledContentColor = color.copy(alpha = 0.38f),
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
    ) {
        Text(text = text, style = textStyle)
    }
}
