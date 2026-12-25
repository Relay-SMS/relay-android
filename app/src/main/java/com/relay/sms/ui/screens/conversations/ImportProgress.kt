/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.data.sync.TelephonySyncManager
import com.relay.sms.stickers.ChunkTransferProgress
import com.relay.sms.stickers.IndeterminateTransferProgress
import com.relay.sms.ui.screens.onboarding.onboardingColors
import com.relay.sms.ui.theme.RelayText

/**
 * The first-run import progress: the phase desc, the count line plus
 * the bar. The bar is Kristin's HD transfer loader
 * ([ChunkTransferProgress] — 10 dp black rounded track, white
 * fill), the same one HD image/video sends and receives show.
 * The onboarding variant instead matches her step 2b mockup
 * (2026-12-24): measured on the 389dp-wide screen, the bar is
 * ~293dp wide with ~48dp side insets, a white track and blue
 * fill in light mode; dark mode keeps the existing black/white
 * colors at the same width. Its phase/count text uses the
 * onboarding description size (17/25), not [RelayText.Preview].
 *
 * Lives in its own file because `ConversationsScreen` sits at the
 * Detekt complexity ceiling: the count-line and determinate /
 * spinner branches live here, and [ImportingPlaceholder] stays
 * a dumb render that just passes the numbers through.
 *
 * - Round 55 — the layout follows Kristin's spec: the title above
 *   already says "Importing:", so this starts with the per-phase
 *   desc ("Photos, videos and voice messages" / "Text messages"),
 *   then the progress. Total known (`total > 0`): "N of M" (it
 *   reuses `client_sync_count`) + a determinate bar, in BOTH
 *   phases — the MMS phase counts its rows up front just like SMS.
 * - Total unknown: a spinner instead of a bar stuck at 0, so the
 *   screen never looks dead while the phase is still working. When
 *   some rows already landed, the "N messages imported…" line
 *   still shows above the spinner.
 *
 * Round 56 — the vertical gaps are Kristin's Figma numbers (px = dp
 * 1:1), measured glyph edge to glyph edge, so each spacer is the
 * visual gap MINUS the font-padding insets of the two texts it
 * separates. Inset model (Compose's default centred line-height
 * style: the font's natural line box, ascent+descent, sits centred
 * in the explicit lineHeight box): top inset = (L-N)/2 + (A-C)*F,
 * bottom inset = (L-N)/2 when the line has descenders, (L-N)/2 +
 * D*F when it does not (lowest glyph then sits on the baseline).
 * Inter (bundled, both weights identical): A=0.969em, D=0.241em,
 * C=0.729em, N=1.210em.
 * - Title ConvoName 17/22: N=20.57, top inset 4.82, bottom 0.72.
 * - Desc/count Preview 15/20: N=18.15, top inset 4.54, bottom 0.93
 *   (descenders); the "N of M" count has no descenders, bottom 4.54.
 * - Paragraph 13/20: N=15.73, top inset 5.27.
 * Gaps: title->desc 12 = 0.72 + 6.75 + 4.54; desc->count 16 = 0.93 +
 * 10.5 + 4.54; count->bar 23 = 4.54 + 18.5; bar->paragraph 23 = 0 +
 * 17.75 + 5.27 (that spacer lives in [ImportingPlaceholder]).
 * Spacers are rounded to the nearest 0.25dp (<=0.07px off target).
 * The spinner branch's count ("N messages imported…") HAS
 * descenders, so its count->spinner spacer is 22dp, not 18.5dp.
 * Pixel-exactness is confirmed on device; this math is the local
 * proxy.
 */
@Composable
fun ImportProgressContent(
    imported: Int,
    total: Int?,
    phase: TelephonySyncManager.ImportPhase = TelephonySyncManager.ImportPhase.SMS,
    onboarding: Boolean = false,
) {
    val textStyle = if (onboarding) {
        MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp, lineHeight = 25.sp)
    } else {
        RelayText.Preview
    }
    val textColor = if (onboarding) {
        onboardingColors().description
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(
                when (phase) {
                    TelephonySyncManager.ImportPhase.MMS ->
                        R.string.conversations_importing_phase_mms
                    TelephonySyncManager.ImportPhase.SMS ->
                        R.string.conversations_importing_phase_sms
                },
            ),
            style = textStyle,
            color = textColor,
            textAlign = TextAlign.Center,
            // Round 56 — 12px visual title->desc = 0.72 title bottom
            // inset + 6.75dp padding + 4.54 desc top inset (see KDoc).
            // Onboarding already applies the shared 16dp
            // title-to-description gap above this content.
            modifier = Modifier.fillMaxWidth()
                .padding(top = if (onboarding) 0.dp else 6.75.dp),
        )
        // Round 56 — 16px visual desc->count = 0.93 desc bottom inset
        // + 10.5dp + 4.54 count top inset (see KDoc).
        Spacer(modifier = Modifier.height(10.5.dp))
        if (total != null && total > 0) {
            Text(
                text = stringResource(R.string.client_sync_count, imported, total),
                style = textStyle,
                color = textColor,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            // Round 56 — 23px visual count->bar = 4.54 count bottom
            // inset ("N of M" has no descenders) + 18.5dp; the bar's
            // top edge is its layout edge (see KDoc). Onboarding gets
            // 8dp more breathing room above the bar (Kristin
            // 2026-12-25: the count text sat a bit too close).
            Spacer(modifier = Modifier.height(if (onboarding) 32.dp else 18.5.dp))
            if (onboarding) {
                OnboardingImportProgressBar(
                    fraction = (imported.toFloat() / total).coerceIn(0f, 1f),
                    contentDescription = stringResource(
                        R.string.conversations_importing_title,
                    ),
                )
            } else {
                ChunkTransferProgress(
                    parts = imported,
                    total = total,
                    contentDescription = stringResource(
                        R.string.conversations_importing_title,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            if (imported > 0) {
                Text(
                    text = stringResource(R.string.conversations_importing_count, imported),
                    style = textStyle,
                    color = textColor,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                // Round 56 — 23px visual count->spinner = 0.93 count
                // bottom inset ("N messages imported…" HAS descenders,
                // unlike "N of M") + 22dp; the spinner's top edge is
                // its layout edge (see KDoc). Onboarding matches the
                // determinate branch's extra 8dp above the bar.
                Spacer(modifier = Modifier.height(if (onboarding) 30.dp else 22.dp))
            } else if (onboarding) {
                // No count line yet: the phase text is the text above
                // the bar, so it gets the same extra 8dp.
                Spacer(modifier = Modifier.height(8.dp))
            }
            if (onboarding) {
                OnboardingImportProgressBar(
                    fraction = null,
                    contentDescription = stringResource(
                        R.string.conversations_importing_title,
                    ),
                )
            } else {
                IndeterminateTransferProgress(
                    contentDescription = stringResource(
                        R.string.conversations_importing_title,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * Kristin's onboarding step 2b bar (2026-12-24), measured from the
 * 389x865 mockup: ~293dp wide (~48dp insets; the onboarding scaffold
 * already pads 16dp, so this adds 32dp each side), white track with
 * a blue fill in light mode. The mockup track is 15dp tall with the
 * 11dp blue fill inset 2dp (measured 2026-12-24 from the antialiased
 * edges: track y~516.8-531.8, fill y~518.8-529.8). Dark mode keeps
 * the existing transfer bar colors (black 55% track, white fill)
 * at the same width, the same 15dp height, and the same 2dp fill
 * inset, so the track gap matches light mode (Kristin 2026-12-25).
 * A null [fraction] slides a segment, like the indeterminate
 * transfer bar, so an unknown total never looks stuck at zero.
 */
@Composable
private fun OnboardingImportProgressBar(
    fraction: Float?,
    contentDescription: String,
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val trackColor = if (isDark) Color.Black.copy(alpha = 0.55f) else Color.White
    val fillColor = if (isDark) Color.White else MaterialTheme.colorScheme.primary
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp)
            .height(15.dp)
            .clip(RoundedCornerShape(50))
            .background(trackColor)
            .semantics {
                this.contentDescription = contentDescription
                progressBarRangeInfo = if (fraction == null) {
                    ProgressBarRangeInfo.Indeterminate
                } else {
                    ProgressBarRangeInfo(
                        current = fraction.coerceIn(0f, 1f),
                        range = 0f..1f,
                    )
                }
            },
    ) {
        val inset = 2.dp
        if (fraction != null) {
            Box(
                modifier = Modifier
                    .padding(inset)
                    .fillMaxHeight()
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .clip(RoundedCornerShape(50))
                    .background(fillColor),
            )
        } else {
            val transition = rememberInfiniteTransition(label = "onboardingImportProgress")
            val slide by transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1200, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "onboardingImportProgressSlide",
            )
            Box(
                modifier = Modifier
                    .padding(vertical = inset)
                    .offset(x = maxWidth * (-0.35f + slide * 1.35f))
                    .width(maxWidth * 0.35f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(fillColor),
            )
        }
    }
}

/**
 * The small loader bar over the conversation list while a return
 * import runs (Relay just became the default SMS app again and is
 * reconciling the system store). Same HD transfer bar as the
 * first-run import, compact: one count line, then the bar. The
 * list stays visible and usable underneath — this never replaces
 * it the way the first-run placeholder does. Phone and tablet
 * share this screen, so both get it.
 */
@Composable
fun ReturnImportBarIfNeeded(
    isReturnImporting: Boolean,
    imported: Int,
    total: Int?,
) {
    if (!isReturnImporting) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        // Kristin 2026-12-10: "Importing" on the left, the
        // numbers on the right.
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.conversations_return_importing_label),
                style = RelayText.Preview,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (total != null && total > 0) {
                Text(
                    text = stringResource(R.string.client_sync_count, imported, total),
                    style = RelayText.Preview,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        if (total != null && total > 0) {
            ChunkTransferProgress(
                parts = imported,
                total = total,
                contentDescription = stringResource(
                    R.string.conversations_importing_title,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            IndeterminateTransferProgress(
                contentDescription = stringResource(
                    R.string.conversations_importing_title,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // Kristin 2026-12-10: breathing room under the bar,
        // matching the space above the label line.
        Spacer(modifier = Modifier.height(8.dp))
    }
}
