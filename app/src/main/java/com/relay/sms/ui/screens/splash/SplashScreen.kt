/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.splash

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.rememberLottieAnimatable
import com.airbnb.lottie.compose.rememberLottieComposition
import com.relay.sms.R
import com.relay.sms.ui.components.RelayPrimaryButton
import com.relay.sms.ui.screens.onboarding.OnboardingGap
import com.relay.sms.ui.screens.onboarding.OnboardingLayout
import com.relay.sms.ui.screens.onboarding.OnboardingScaffold
import com.relay.sms.ui.screens.onboarding.onboardingColors
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * First-open onboarding intro (Kristin's 2026-12-23 mockups).
 *
 * The logo animation plays once at exact screen centre, then the logo
 * glides up into its final position in the vertically centered
 * icon/title/description/button/subtext group while that copy and the
 * Get started button fade in and rise into place. Tapping anywhere (or
 * Back) skips only the animation, never onboarding itself.
 *
 * Get started marks the intro shown and reveals the setup gate.
 * "Have Relay Pro? Set up as client" skips hub onboarding, switches
 * this device to client mode, and lands on Linked devices; a client
 * inherits the hub phone's license on connect, so there is no local
 * Pro gate on that path.
 *
 * Light/dark follows Kristin's mockup palette (onboardingColors):
 * #F5F5F6 / #2A2A2A background, blue Lottie on light, white Lottie on
 * dark, "Relay" title #1E4FD8 light / white dark, client link
 * #1E4FD8 light / white dark (client link), fixed brand-blue primary button.
 */
@Composable
fun SplashScreen(
    onFinished: () -> Unit,
    onSetUpAsClient: () -> Unit = {},
    viewModel: SplashViewModel = hiltViewModel(),
) {
    val shouldShow by viewModel.shouldShow.collectAsStateWithLifecycle()
    val firedGuard = remember(viewModel, onFinished) { AtomicBoolean(false) }
    val dismissOnce: () -> Unit = remember(viewModel, onFinished) {
        {
            if (firedGuard.compareAndSet(false, true)) {
                viewModel.markShown()
                onFinished()
            }
        }
    }
    LaunchedEffect(shouldShow) {
        if (shouldShow) firedGuard.set(false)
    }
    if (!shouldShow) {
        LaunchedEffect(Unit) {
            if (firedGuard.compareAndSet(false, true)) onFinished()
        }
        return
    }

    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    // 0 = logo alone at exact screen centre; 1 = logo in its final
    // group position with the copy/button faded and risen into place.
    val entrance = remember { Animatable(0f) }
    var groupHeightPx by remember { mutableIntStateOf(0) }
    var settled by remember { mutableStateOf(false) }
    // Kristin 2026-12-25 (video): by the time the Lottie became
    // visible it was almost over. The animation clock used to start
    // the moment the composition finished loading, while the first
    // heavy frame (the whole graph composes under this overlay) was
    // still being drawn, so elapsed time ate the beginning. Gate the
    // start on the logo actually being placed on screen, then wait
    // for presented frames below before starting the clock.
    var logoPlaced by remember { mutableStateOf(false) }
    val surface = MaterialTheme.colorScheme.surfaceVariant
    val logoRes = splashLogoRes(
        surfaceLuminance(surface.red, surface.green, surface.blue) < 0.5f,
    )
    val composition = rememberLottieComposition(
        LottieCompositionSpec.RawRes(logoRes),
    ).value
    val lottieAnimatable = rememberLottieAnimatable()

    fun settle(skipAnimation: Boolean) {
        if (settled) return
        settled = true
        scope.launch {
            if (skipAnimation) {
                composition?.let { lottieAnimatable.snapTo(it, 1f) }
            }
            entrance.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = INTRO_ENTRANCE_MS, easing = EaseOutCubic),
            )
        }
    }

    LaunchedEffect(composition, logoPlaced) {
        val comp = composition ?: return@LaunchedEffect
        if (!logoPlaced || settled) return@LaunchedEffect
        // Hold frame zero, then let two frames actually present
        // before starting the clock: the first frame after placement
        // can still be the heavy first composition, and Lottie
        // progress is elapsed-time based, so starting earlier skips
        // the draw-on the user never saw. Slowed a bit at Kristin's
        // request (1.6s asset at 0.8x speed = 2.0s on screen).
        lottieAnimatable.snapTo(comp, 0f)
        withFrameNanos { }
        withFrameNanos { }
        if (settled) return@LaunchedEffect
        lottieAnimatable.animate(comp, iterations = 1, speed = INTRO_LOTTIE_SPEED)
        settle(skipAnimation = false)
    }

    BackHandler(enabled = true) { settle(skipAnimation = true) }

    val logoPx = with(density) { OnboardingLayout.iconSize.toPx() }
    val logoOffsetY = if (groupHeightPx > 0) {
        (1f - entrance.value) * (groupHeightPx - logoPx) / 2f
    } else {
        0f
    }
    val contentEntrance = Modifier.graphicsLayer(
        translationY = (1f - entrance.value) * with(density) { INTRO_CONTENT_RISE_DP.dp.toPx() },
        alpha = entrance.value,
    )
    val interaction = remember { MutableInteractionSource() }

    OnboardingScaffold(
        modifier = Modifier
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = stringResource(R.string.splash_skip_label),
                onClick = { settle(skipAnimation = true) },
            )
            .clearAndSetSemantics { testTag = SPLASH_TEST_TAG },
        // Intro tap-to-skip above already consumes background taps.
        blockBackgroundTaps = false,
        bottomContent = {
            Row(
                modifier = Modifier
                    .alpha(entrance.value)
                    .clickable(enabled = settled) {
                        if (firedGuard.compareAndSet(false, true)) {
                            viewModel.setupAsClient(onSetUpAsClient)
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = stringResource(R.string.onboarding_set_up_as_client),
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                    ),
                    color = onboardingColors().clientLink,
                )
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    tint = onboardingColors().clientLink,
                    modifier = Modifier.size(18.dp),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier.onSizeChanged { groupHeightPx = it.height },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(OnboardingLayout.iconSize)
                    .graphicsLayer(translationY = logoOffsetY),
                contentAlignment = Alignment.Center,
            ) {
                // requiredSize: the 104dp slot would otherwise coerce the
                // 240dp Lottie box down to 104dp, rendering the mark at
                // roughly 45dp instead of the intended 104dp.
                LottieAnimation(
                    composition = composition,
                    progress = { lottieAnimatable.progress },
                    modifier = Modifier
                        .onGloballyPositioned { logoPlaced = true }
                        .requiredSize(LOTTIE_BOX_DP.dp)
                        .graphicsLayer(
                            scaleX = INTRO_LOGO_SCALE,
                            scaleY = INTRO_LOGO_SCALE,
                        )
                        .clearAndSetSemantics {
                            testTag = SPLASH_LOGO_TAG
                            contentDescription = "Relay"
                        },
                )
            }
            OnboardingGap(OnboardingLayout.iconToTitleGap)
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.displaySmall.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 40.sp,
                    lineHeight = 44.sp,
                ),
                color = onboardingColors().introTitle,
                modifier = contentEntrance.semantics { testTag = SPLASH_APP_NAME_TAG },
            )
            OnboardingGap(OnboardingLayout.titleToDescriptionGap)
            Text(
                text = stringResource(R.string.onboarding_intro_description),
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontSize = 17.sp,
                    lineHeight = 25.sp,
                ),
                color = onboardingColors().description,
                textAlign = TextAlign.Center,
                modifier = contentEntrance
                    .padding(horizontal = 12.dp)
                    .semantics { testTag = SPLASH_TAGLINE_TAG },
            )
            OnboardingGap(OnboardingLayout.descriptionToButtonGap)
            RelayPrimaryButton(
                text = stringResource(R.string.onboarding_get_started),
                onClick = dismissOnce,
                enabled = settled,
                modifier = contentEntrance.height(OnboardingLayout.buttonHeight),
            )
            OnboardingGap(OnboardingLayout.buttonToSubtextGap)
            Text(
                text = stringResource(R.string.onboarding_intro_subtext),
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                ),
                color = onboardingColors().subtext,
                textAlign = TextAlign.Center,
                modifier = contentEntrance.padding(horizontal = 24.dp),
            )
        }
    }
}

internal const val SPLASH_TEST_TAG = "splash_overlay"
internal const val SPLASH_LOGO_TAG = "splash_logo"
internal const val SPLASH_APP_NAME_TAG = "splash_app_name"
internal const val SPLASH_TAGLINE_TAG = "splash_tagline"
private const val INTRO_ENTRANCE_MS = 700
private const val INTRO_CONTENT_RISE_DP = 24f

// Kristin 2026-12-25: slow the intro draw-on a bit. The asset is
// 96 frames at 60fps = 1.6s; at 0.8x it plays over 2.0s. Internal
// so the duration is pinned by SplashScreenMathTest.
internal const val INTRO_LOTTIE_SPEED = 0.8f
internal const val INTRO_LOTTIE_ASSET_MS = 1600

// Round 57 — taille du logo Lottie. La marque visible occupe 107/500 du
// canvas 500×500 (mesuré dans animation.json, image finale) ; l'ancienne
// marque statique avait ~120 dp de présence. La boîte fait 240 dp et le
// contenu rendu est agrandi par `lottieMarkScale` pour retrouver ces 120 dp.
// Round 58 — `internal`, pas `private` : `LoadingLogo` partage la même
// boîte et la même échelle (une seule source de vérité pour la taille).
internal const val LOTTIE_BOX_DP = 240f
internal const val LOTTIE_MARK_FRACTION = 107f / 500f
internal const val LOTTIE_TARGET_MARK_DP = 120f
internal val LOTTIE_MARK_SCALE =
    lottieMarkScale(LOTTIE_BOX_DP, LOTTIE_MARK_FRACTION, LOTTIE_TARGET_MARK_DP)

/** Intro logo mark measured from Kristin's mockup: 104dp. */
private val INTRO_LOGO_SCALE =
    lottieMarkScale(LOTTIE_BOX_DP, LOTTIE_MARK_FRACTION, 104f)

/**
 * Facteur d'agrandissement (`graphicsLayer`) à appliquer au contenu d'une
 * boîte Lottie pour que la marque visible atteigne [targetMarkDp] dp.
 * Pur et testé sur JVM ([SplashScreenMathTest]) : `120 / (240 × 107/500) ≈ 2,34`.
 */
internal fun lottieMarkScale(boxDp: Float, markFraction: Float, targetMarkDp: Float): Float =
    targetMarkDp / (boxDp * markFraction)

/**
 * Luminance Rec. 709 d'une couleur (même formule que `bubbleIncomingColor`,
 * `bubbleStatusColor` et `settingsBlockColor`) : la surface du thème clair
 * est proche de 1, celle du sombre proche de 0 — le seuil 0,5 les sépare.
 * Pure et testée sur JVM ([SplashScreenMathTest]).
 */
internal fun surfaceLuminance(red: Float, green: Float, blue: Float): Float =
    0.2126f * red + 0.7152f * green + 0.0722f * blue

/**
 * Ressource Lottie du logo selon le thème effectif du splash : la variante
 * bleue (`relay_splash_logo_light`) sur une surface claire, la variante
 * blanche (`relay_splash_logo`) sur une surface sombre. Pure et testée sur
 * JVM ([SplashScreenMathTest]).
 */
internal fun splashLogoRes(isDarkSurface: Boolean): Int =
    if (isDarkSurface) R.raw.relay_splash_logo else R.raw.relay_splash_logo_light
