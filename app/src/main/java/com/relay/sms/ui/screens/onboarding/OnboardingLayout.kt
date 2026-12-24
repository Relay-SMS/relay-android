/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.onboarding

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.relay.sms.ui.theme.RelayText

/**
 * Shared onboarding geometry, measured from Kristin's 389x865 intro
 * mockups (2026-12-23) and normalized so every onboarding screen uses
 * the same rhythm:
 *
 * - 104dp icon/logo, 24dp below it;
 * - title, then 16dp;
 * - description, then 24dp;
 * - 52dp primary button, then 20dp;
 * - subtext.
 *
 * The whole icon/title/description/button/subtext group is vertically
 * centered as one unit. The mockup background is #F5F5F6, the light
 * `surfaceVariant`; dark mode swaps to the dark `surfaceVariant`
 * (#2A2A2A) through the scheme, never a hardcoded light color.
 */
internal object OnboardingLayout {
    val horizontalPadding = 16.dp
    val maxContentWidth = 560.dp
    val iconSize = 104.dp
    val iconToTitleGap = 24.dp
    val titleToDescriptionGap = 16.dp
    val descriptionToButtonGap = 24.dp
    val buttonHeight = 52.dp
    val buttonToSubtextGap = 20.dp
    val bottomLinkBottomPadding = 32.dp
}

/**
 * Full-screen onboarding surface with [content] as one vertically
 * centered group. Screens supply their icon/title/description/button/
 * subtext in order and use [OnboardingGap] between them so the gaps
 * cannot drift screen to screen.
 */
@Composable
internal fun OnboardingScaffold(
    modifier: Modifier = Modifier,
    progressStep: Int? = null,
    bottomContent: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = OnboardingLayout.horizontalPadding),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = OnboardingLayout.maxContentWidth),
                horizontalAlignment = Alignment.CenterHorizontally,
                content = content,
            )
        }
        if (progressStep != null) {
            OnboardingProgress(
                activeStep = progressStep,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 19.dp, start = 26.dp, end = 26.dp),
            )
        }
        if (bottomContent != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = OnboardingLayout.horizontalPadding,
                        end = OnboardingLayout.horizontalPadding,
                        bottom = OnboardingLayout.bottomLinkBottomPadding,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                bottomContent()
            }
        }
    }
}

@Composable
internal fun OnboardingGap(height: androidx.compose.ui.unit.Dp) {
    Spacer(modifier = Modifier.height(height))
}

/**
 * Three-segment progress from Kristin's step mockups: 5dp rounded
 * segments, 14dp gaps, active segment scheme primary, inactive a
 * neutral grey that swaps with the theme. Color animates between
 * steps so progress never snaps.
 */
@Composable
private fun OnboardingProgress(activeStep: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().widthIn(max = OnboardingLayout.maxContentWidth),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        repeat(3) { index ->
            val color by animateColorAsState(
                targetValue = if (index == activeStep) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                },
                animationSpec = tween(durationMillis = 350),
                label = "onboardingProgress$index",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .size(height = 5.dp, width = 0.dp)
                    .clip(RoundedCornerShape(50))
                    .background(color),
            )
        }
    }
}

/** Secondary onboarding action: pale grey pill, primary label (step 4 mockup). */
@Composable
internal fun OnboardingSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(OnboardingLayout.buttonHeight),
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
            contentColor = MaterialTheme.colorScheme.primary,
        ),
    ) {
        Text(text = text, style = RelayText.PrimaryButtonText)
    }
}
