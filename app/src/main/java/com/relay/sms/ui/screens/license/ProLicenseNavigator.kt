/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.license

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.domain.licensing.Entitlement
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue

/**
 * Opens the Relay Pro license screen. AppRoot installs the navigation
 * action here so a gate deep in any screen can route there without
 * threading a callback through every layer (and without wrapping the
 * whole NavHost in a composition local). No-op until installed
 * (previews / tests).
 */
object ProLicenseNavigator {
    var open: () -> Unit = {}
}

/** The live entitlement, recomposing gates when it changes. */
@Composable
fun rememberEntitlement(): Entitlement {
    val entitlement by ProEntitlement.state.collectAsStateWithLifecycle()
    return entitlement
}

/** Whether Pro is active right now. */
@Composable
fun rememberIsPro(): Boolean = rememberEntitlement().pro

/** The localized name of a Pro feature, for the explain dialog. */
@Composable
fun proFeatureName(feature: ProFeature): String = stringResource(
    when (feature) {
        ProFeature.LINKED_DEVICES -> R.string.pro_feature_linked_devices
        ProFeature.VAULT -> R.string.pro_feature_vault
        ProFeature.CUSTOM_CATEGORIES -> R.string.pro_feature_custom_categories
        ProFeature.PDF_EXPORT -> R.string.pro_feature_pdf_export
        ProFeature.SAFETY_EMERGENCY -> R.string.pro_feature_safety_emergency
        ProFeature.NOTES_BACKUP -> R.string.pro_feature_notes_backup
        ProFeature.STICKER_COLLECTIONS -> R.string.pro_feature_sticker_collections
        ProFeature.RECURRING_SCHEDULED -> R.string.pro_feature_recurring_scheduled
        ProFeature.AUTO_DELETE_24H -> R.string.pro_feature_auto_delete_24h
        ProFeature.LOST_PHONE -> R.string.pro_feature_lost_phone
    },
)

/**
 * The PRO pill shown on gated rows for free users. Compact
 * (Kristin 2026-12-13: roughly half the old pill, which covered
 * the manage-categories "+" icon) and always the Relay brand
 * blue — never the scheme `primary`, which lightens to a pale
 * blue in dark mode and read as the wrong colour on every
 * mobile pill.
 */
@Composable
fun ProPill(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(brandBlue())
            .padding(horizontal = 5.dp, vertical = 1.dp),
    ) {
        Text(
            text = stringResource(R.string.pro_pill),
            color = onBrandBlue(),
            fontSize = 8.sp,
            lineHeight = 10.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * Dims gated content to 50% opacity for free users (Kristin's Pro UI
 * rule); Pro users see it at full strength. Pair with [ProPill] and a
 * tap that opens [ProExplainDialog] instead of the feature.
 */
fun Modifier.proDim(isPro: Boolean): Modifier = if (isPro) this else alpha(0.5f)

/**
 * The tap target for a gated row: explains the feature is Pro, that the
 * free features stay free, and that existing data is never removed, and
 * offers the license screen. Never a dead end and never a purchase wall
 * with no way to learn more.
 */
@Composable
fun ProExplainDialog(
    feature: ProFeature,
    onDismiss: () -> Unit,
) {
    val openLicense = ProLicenseNavigator.open
    // Centered upsell (Kristin 2026-12-12): every gated tap,
    // Move to Vault included, lands here. The CTA is
    // "Try Pro free" only when the trial was never used;
    // otherwise "Upgrade now".
    val entitlement = rememberEntitlement()
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.pro_explain_title, proFeatureName(feature)),
        content = { Text(stringResource(R.string.pro_explain_body)) },
        confirmButton = {
            RelayPillButton(
                text = stringResource(
                    if (!entitlement.trialUsed) {
                        R.string.pro_try_free
                    } else {
                        R.string.pro_upgrade_now
                    },
                ),
                onClick = {
                    onDismiss()
                    openLicense()
                },
            )
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.pro_explain_close),
                onClick = onDismiss,
            )
        },
    )
}

/**
 * Wraps a gated row's content: at full strength with its own tap for Pro
 * users; dimmed to 50%, badged with the PRO pill, and tapping explains
 * instead for free users. [gated] lets a caller keep an existing-data
 * path open (e.g. viewing an already-populated Vault) by passing false.
 */
@Composable
fun ProGateRow(
    feature: ProFeature,
    gated: Boolean = true,
    onClick: () -> Unit,
    content: @Composable (isPro: Boolean) -> Unit,
) {
    val isPro = rememberIsPro() || !gated
    var explainOpen by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .clickable { if (isPro) onClick() else explainOpen = true }
            .proDim(isPro),
    ) {
        content(isPro)
        if (!isPro) {
            ProPill(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 16.dp),
            )
        }
    }
    if (explainOpen) {
        ProExplainDialog(feature = feature, onDismiss = { explainOpen = false })
    }
}
