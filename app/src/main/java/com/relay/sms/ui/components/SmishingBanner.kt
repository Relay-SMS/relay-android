/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.smishing.SmishingReason

/**
 * v1.11.0 — Sujet 3 anti-smishing : bandeau rouge "⚠️ Possiblement frauduleux"
 * affiché sous une bulle de message entrant détecté comme suspect par
 * [com.relay.sms.domain.smishing.SmishingDetector].
 *
 * Cliquable → ouvre un [SmishingExplainDialog] qui liste les raisons en
 * français/anglais. L'user décide librement d'ignorer le bandeau (il
 * n'empêche pas la lecture du SMS ni l'ouverture des liens), mais
 * l'information est posée AVANT que la personne tappe sur un lien dans
 * la précipitation.
 *
 * **Design** : shared [RelayWarningCard] (Kristin 2026-12-22) — soft
 * error tint, small title + body, tap opens the explanation.
 */
@Composable
fun SmishingBanner(
    reasons: List<SmishingReason>,
    modifier: Modifier = Modifier,
) {
    if (reasons.isEmpty()) return
    var explainOpen by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current

    RelayWarningCard(
        icon = Icons.Outlined.WarningAmber,
        title = stringResource(R.string.smishing_warning_title),
        body = stringResource(R.string.smishing_banner_subtitle),
        modifier = modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            explainOpen = true
        },
    )

    if (explainOpen) {
        SmishingExplainDialog(reasons = reasons, onDismiss = { explainOpen = false })
    }
}

/**
 * Dialog "Pourquoi cet avertissement ?" affiché au tap sur [SmishingBanner].
 * Liste les raisons détectées avec une explication courte chacune. Aucun
 * texte ne fait référence au contenu du SMS — l'user apprend les patterns,
 * pas le verdict spécifique.
 */
@Composable
private fun SmishingExplainDialog(
    reasons: List<SmishingReason>,
    onDismiss: () -> Unit,
) {
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.smishing_dialog_title),
        content = {
            // 2026-10-29 — défilable : ouvert depuis une bulle, ce dialogue suit la taille du texte
            // des messages ([com.relay.sms.ui.theme.MessageTextSize]). Au cran le plus haut,
            // sur une grande police Android, l'introduction et quatre raisons dépassent l'écran.
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.smishing_dialog_intro))
                reasons.forEach { reason ->
                    Text(
                        text = "• " + stringResource(reasonStringRes(reason)),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.smishing_dialog_dismiss),
                onClick = onDismiss,
            )
        },
    )
}

private fun reasonStringRes(reason: SmishingReason): Int = when (reason) {
    SmishingReason.UrlShortener -> R.string.smishing_reason_url_shortener
    SmishingReason.UrgencyKeyword -> R.string.smishing_reason_urgency
    SmishingReason.PremiumNumber -> R.string.smishing_reason_premium
    SmishingReason.TyposquattedDomain -> R.string.smishing_reason_typosquatting
    SmishingReason.SuspiciousLink -> R.string.smishing_reason_suspicious_link
}
