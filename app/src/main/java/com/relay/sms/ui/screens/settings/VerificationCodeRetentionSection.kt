/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.settings.VerificationCodeRetention

/**
 * Round 67 — the verification-code retention picker: how long a
 * verification-code message is kept before it is deleted (Relay DB +
 * system store). Seca Messages' LAYOUT pattern only — a heading plus
 * four side-by-side options, single-select, the selected one
 * highlighted; Relay's own implementation, never their code.
 *
 * Moved here from Settings → Sending (round 64 put it there): it
 * lives in the OTP category's box on the Categories screen now
 * (verification codes ARE the OTP category). All of its text is
 * CENTERED — the round-64 row left the "24" of "24 hours" hanging
 * off to the left, and the heading and hint were left-aligned too:
 * the title and the hint are centered, and every segment label wraps
 * its content so the selected check icon and the word center together
 * as one unit (round 69: a full-width label stranded the check at
 * the segment's left edge).
 *
 * The choice goes through the dedicated setter: Keep also cancels
 * the pending one-shot purges.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VerificationCodeRetentionSection(
    retention: VerificationCodeRetention,
    onSetRetention: (VerificationCodeRetention) -> Unit,
    modifier: Modifier = Modifier,
) {
    Text(
        text = stringResource(R.string.settings_verification_codes_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 12.dp),
    )
    val retentions = VerificationCodeRetention.entries
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        for ((index, option) in retentions.withIndex()) {
            SegmentedButton(
                selected = retention == option,
                onClick = { onSetRetention(option) },
                shape = SegmentedButtonDefaults.itemShape(
                    index = index,
                    count = retentions.size,
                ),
                label = {
                    // Round 69 — the label wraps its content: the
                    // button centers its icon + label row as one
                    // unit, so the selected check sits next to the
                    // word instead of at the left edge while the
                    // word centers in the space after it. (A
                    // fillMaxWidth label forced the row full-width,
                    // which is what stranded the check at the edge.)
                    Text(
                        text = stringResource(verificationCodeRetentionLabel(option)),
                        maxLines = 1,
                    )
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
    Text(
        text = stringResource(R.string.settings_verification_codes_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 8.dp),
    )
}
