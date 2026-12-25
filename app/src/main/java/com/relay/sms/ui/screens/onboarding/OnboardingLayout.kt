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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.theme.RelayText

/**
 * Shared onboarding geometry, measured from Kristin's 389x865 intro
 * mockups (2026-12-23) and normalized so every onboarding screen uses
 * the same rhythm:
 *
 * - 104dp icon/logo, 24dp below it;
 * - title, then 16dp;
 * - description, then 24dp;
 * - 53dp primary button, then 20dp;
 * - subtext.
 *
 * The whole icon/title/description/button/subtext group is vertically
 * centered as one unit. Colors are Kristin's exact mockup palette
 * ([onboardingColors], measured 2026-12-24 from her light and dark
 * screens), not scheme approximations: the scheme dark primary
 * (#7AA0F5) is paler than her dark icon/progress blue (#2A62FF), her
 * dark secondary label is white (not blue), her dark description is
 * #9A9A9A, and her intro title is white in dark mode.
 */
internal object OnboardingLayout {
    val horizontalPadding = 16.dp
    val maxContentWidth = 560.dp
    val iconSize = 104.dp
    val iconToTitleGap = 24.dp
    val titleToDescriptionGap = 16.dp
    val descriptionToButtonGap = 24.dp
    val buttonHeight = 53.dp
    val buttonToSubtextGap = 20.dp
    val bottomLinkBottomPadding = 32.dp
}

/** Exact onboarding colors measured from Kristin's mockups. */
internal data class OnboardingColors(
    val background: Color,
    val progressActive: Color,
    val progressInactive: Color,
    val secondaryContainer: Color,
    val secondaryContent: Color,
    val iconStroke: Color,
    val title: Color,
    val description: Color,
    val subtext: Color,
    val introTitle: Color,
    val link: Color,
    val clientLink: Color,
    val dark: Boolean,
)

private val OnboardingLightColors = OnboardingColors(
    background = Color(0xFFF5F5F6),
    progressActive = Color(0xFF1E4FD8),
    progressInactive = Color(0xFFD9D9D9),
    secondaryContainer = Color(0xFFE4E4E4),
    secondaryContent = Color(0xFF1E4FD8),
    iconStroke = Color(0xFF1E4FD8),
    title = Color(0xFF1F2328),
    description = Color(0xFF484848),
    subtext = Color(0xFF5E5E5E),
    introTitle = Color(0xFF1E4FD8),
    link = Color(0xFF1E4FD8),
    clientLink = Color(0xFF1E4FD8),
    dark = false,
)

private val OnboardingDarkColors = OnboardingColors(
    background = Color(0xFF2A2A2A),
    progressActive = Color(0xFF2A62FF),
    progressInactive = Color(0xFF3F3C42),
    secondaryContainer = Color(0xFF3B3B3B),
    secondaryContent = Color.White,
    // Dark illustration outline from Kristin's dark SVGs (2026-12-24):
    // grey #666666, not the progress blue.
    iconStroke = Color(0xFF666666),
    title = Color.White,
    description = Color(0xFF9A9A9A),
    subtext = Color(0xFF8C8C8C),
    introTitle = Color.White,
    link = Color(0xFF7C9DFA),
    // Kristin 2026-12-24: client link + arrow white in dark mode,
    // safer than introducing another blue.
    clientLink = Color.White,
    dark = true,
)

/**
 * Palette for the effective theme. Dark is read from the scheme
 * surface luminance (not the system setting) so a forced light/dark
 * theme and AMOLED all land on the matching mockup palette.
 */
@Composable
internal fun onboardingColors(): OnboardingColors {
    val surface = MaterialTheme.colorScheme.surfaceVariant
    val luma = 0.2126f * surface.red + 0.7152f * surface.green + 0.0722f * surface.blue
    return if (luma < 0.5f) OnboardingDarkColors else OnboardingLightColors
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
    onBack: (() -> Unit)? = null,
    blockBackgroundTaps: Boolean = true,
    bottomContent: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(onboardingColors().background)
            // Onboarding is an overlay over the conversation list. Consume
            // taps on non-control areas so they cannot fall through to a
            // thread underneath (notably while importing); child buttons
            // still receive their own clicks first.
            .then(
                if (blockBackgroundTaps) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = {},
                    )
                } else {
                    Modifier
                },
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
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
                    .statusBarsPadding()
                    .padding(top = 19.dp, start = 26.dp, end = 26.dp),
            )
        }
        if (onBack != null) {
            // Kristin 2026-12-25: small back arrow on the setup
            // steps (never the intro, which passes no onBack),
            // below the progress segments so it cannot overlap
            // them. 48dp touch target, title-colored glyph.
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(start = 8.dp, top = 32.dp)
                    .size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    tint = onboardingColors().title,
                )
            }
        }
        if (bottomContent != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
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
 * segments, 14dp gaps, active segment her progress blue (#1E4FD8
 * light, #2A62FF dark), inactive her grey (#D9D9D9 light, #3F3C42
 * dark). Color animates between steps so progress never snaps.
 */
@Composable
private fun OnboardingProgress(activeStep: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().widthIn(max = OnboardingLayout.maxContentWidth),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        repeat(3) { index ->
            val colors = onboardingColors()
            val color by animateColorAsState(
                targetValue = if (index == activeStep) {
                    colors.progressActive
                } else {
                    colors.progressInactive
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

/** Secondary onboarding action: grey pill (#E4E4E4 light, #3B3B3B
 * dark) with a blue label in light mode and a white label in dark
 * mode, same 17sp Medium as the primary button (Kristin's mockups). */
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
            containerColor = onboardingColors().secondaryContainer,
            contentColor = onboardingColors().secondaryContent,
        ),
    ) {
        Text(text = text, style = RelayText.PrimaryButtonText)
    }
}
