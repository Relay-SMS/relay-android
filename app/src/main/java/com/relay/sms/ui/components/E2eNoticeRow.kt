/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.e2e.E2eNoticeUi
import com.relay.sms.e2e.memberDisplayName
import com.relay.sms.sync.calls.callNoticeDurationSec
import com.relay.sms.sync.calls.formatCallDuration
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.RelayText

/**
 * One in-thread E2E notice (design §6.4): a centered system row in
 * the day separator's pill styling — a quiet pill on the surface
 * fill, 13sp secondary text — so notices read as thread furniture,
 * not as messages. Only [E2eNoticeKind.KEY_CHANGED_VERIFIED] is
 * tappable: it opens the safety-number sheet so the user can
 * re-compare the number. The group kinds (round 49, design §13)
 * are never tappable — there is no group safety sheet in v1 — and
 * resolve their member name from the notice [E2eNoticeUi.subject]
 * through [memberDisplayName] (the contact name, the number as
 * fallback); a group notice with no subject falls back to the
 * thread's [contactName] (the recorders always set a subject for
 * the member kinds, so this is a belt-and-braces path).
 */
@Suppress("CyclomaticComplexMethod")
@Composable
fun E2eNoticeRow(
    notice: E2eNoticeUi,
    contactName: String,
    onVerify: () -> Unit,
    modifier: Modifier = Modifier,
    memberNames: Map<String, String> = emptyMap(),
) {
    val memberName = notice.subject?.let { memberDisplayName(it, memberNames) } ?: contactName
    val text = when (notice.kind) {
        E2eNoticeKind.ACTIVATED -> stringResource(R.string.e2e_notice_activated)
        E2eNoticeKind.KEY_CHANGED -> stringResource(R.string.e2e_notice_key_changed, contactName)
        E2eNoticeKind.KEY_CHANGED_VERIFIED ->
            stringResource(R.string.e2e_notice_key_changed_verified, contactName)
        E2eNoticeKind.DEACTIVATED -> stringResource(R.string.e2e_notice_deactivated, contactName)
        E2eNoticeKind.GROUP_ACTIVATED -> stringResource(R.string.e2e_notice_group_activated)
        E2eNoticeKind.GROUP_DEACTIVATED ->
            stringResource(R.string.e2e_notice_group_deactivated, memberName)
        E2eNoticeKind.GROUP_KEY_CHANGED ->
            stringResource(R.string.e2e_notice_group_key_changed, memberName)
        E2eNoticeKind.GROUP_KEY_CHANGED_VERIFIED ->
            stringResource(R.string.e2e_notice_group_key_changed_verified, memberName)
        E2eNoticeKind.GROUP_MEMBER_LEFT ->
            stringResource(R.string.e2e_notice_group_member_left, memberName)
        E2eNoticeKind.GROUP_LEFT_SELF -> stringResource(R.string.e2e_notice_group_left_self)
        E2eNoticeKind.GROUP_MEMBER_REJOINED ->
            stringResource(R.string.e2e_notice_group_member_rejoined, memberName)
        // Carrier blocking (Kristin 2026-12-29): the carrier's
        // own notice verbatim, small and system-style, with
        // Relay's explanation under it. Legacy pills carry no
        // body and show the explanation alone.
        E2eNoticeKind.CARRIER_BLOCKED -> {
            val explanation =
                stringResource(R.string.e2e_notice_carrier_blocked)
            val verbatim = com.relay.sms.e2e.E2eNoticeStore
                .carrierNoticeBody(notice.subject)
            if (verbatim == null) explanation else "$verbatim\n\n$explanation"
        }
        // Call history: contactName follows the current
        // address-book/Relay name rule; the subject carries the
        // dedupe key + talk duration, never a name.
        E2eNoticeKind.CALL_MISSED ->
            stringResource(R.string.call_notice_missed, contactName)
        E2eNoticeKind.CALL_INCOMING -> {
            val duration = callNoticeDurationSec(notice.subject)
            if (duration != null) {
                stringResource(
                    R.string.call_notice_incoming_duration,
                    contactName,
                    formatCallDuration(duration),
                )
            } else {
                stringResource(R.string.call_notice_incoming, contactName)
            }
        }
        E2eNoticeKind.CALL_OUTGOING ->
            stringResource(R.string.call_notice_outgoing, contactName)
        // Disappearing timer: the subject is
        // "timerSeconds|self" or "timerSeconds|peer" (0 =
        // off), never an address — memberName above does not
        // apply. The duration label reuses the Details
        // picker's strings so the pill and the picker can
        // never name the same timer differently.
        E2eNoticeKind.DIRECT_CONNECT_FAILED ->
            stringResource(R.string.e2e_notice_direct_connect_failed)
        E2eNoticeKind.DIRECT_NO_INTERNET ->
            stringResource(R.string.e2e_notice_direct_no_internet)
        E2eNoticeKind.DIRECT_PEER_OFFLINE ->
            stringResource(R.string.e2e_notice_direct_peer_offline)
        E2eNoticeKind.DIRECT_MEDIA_NO_INTERNET ->
            stringResource(R.string.e2e_notice_direct_media_no_internet)
        E2eNoticeKind.DISAPPEARING_CHANGED -> {
            val timerSeconds = notice.subject
                ?.substringBefore('|')?.toLongOrNull() ?: 0L
            val self = notice.subject?.substringAfter('|', "") == "self"
            val duration = when (timerSeconds) {
                30L -> stringResource(R.string.details_disappearing_30_seconds)
                60L -> stringResource(R.string.details_disappearing_1_minute)
                300L -> stringResource(R.string.details_disappearing_5_minutes)
                1_800L -> stringResource(R.string.details_disappearing_30_minutes)
                3_600L -> stringResource(R.string.details_disappearing_1_hour)
                21_600L -> stringResource(R.string.details_disappearing_6_hours)
                43_200L -> stringResource(R.string.details_disappearing_12_hours)
                86_400L -> stringResource(R.string.details_disappearing_1_day)
                604_800L -> stringResource(R.string.details_disappearing_1_week)
                2_419_200L -> stringResource(R.string.details_disappearing_4_weeks)
                else -> null
            }
            when {
                duration == null && self ->
                    stringResource(R.string.disappearing_notice_you_turned_off)
                duration == null ->
                    stringResource(R.string.disappearing_notice_turned_off)
                self -> stringResource(R.string.disappearing_notice_you_set, duration)
                else -> stringResource(R.string.disappearing_notice_set, duration)
            }
        }
    }
    var showCarrierCooldown by remember { mutableStateOf(false) }
    E2eSystemRow(
        text = text,
        onClick = when (notice.kind) {
            E2eNoticeKind.KEY_CHANGED_VERIFIED -> onVerify
            E2eNoticeKind.CARRIER_BLOCKED -> ({ showCarrierCooldown = true })
            else -> null
        },
        modifier = modifier,
    )
    if (showCarrierCooldown) {
        CarrierCooldownDialog(
            contactName = contactName,
            onDismiss = { showCarrierCooldown = false },
        )
    }
}

/**
 * Carrier-cooldown explanation (tap the pill or the composer
 * banner): what is paused, that plain text remains available,
 * and that the peer is deliberately not notified — the carrier
 * notice may only reach the sender, and telling them would add
 * traffic during the cooldown.
 */
@Composable
fun CarrierCooldownDialog(contactName: String, onDismiss: () -> Unit) {
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.carrier_cooldown_title),
        content = {
            Text(stringResource(R.string.carrier_cooldown_body, contactName))
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(android.R.string.ok),
                onClick = onDismiss,
                confirm = true,
            )
        },
    )
}

/**
 * The undecryptable-message placeholder (design §6.5): the same
 * centered system row, no lock, and tapping it does nothing in v1.
 */
@Composable
fun E2eDecryptFailedRow(modifier: Modifier = Modifier) {
    E2eSystemRow(
        text = stringResource(R.string.e2e_decrypt_failed),
        onClick = null,
        modifier = modifier,
    )
}

/**
 * Round 48 — the decrypt-pending placeholder: an encrypted-media
 * message whose key message has not arrived yet. The same
 * centered system row as the failed row, no lock, tapping does
 * nothing. The row flips to the decrypted bubble the moment the
 * key lands (the thread collects the key Flow) — or to the
 * failed row if the key never arrives within 24 hours.
 */
@Composable
fun E2eMediaDecryptPendingRow(modifier: Modifier = Modifier) {
    E2eSystemRow(
        text = stringResource(R.string.e2e_media_decrypt_pending),
        onClick = null,
        modifier = modifier,
    )
}

/**
 * The shared system-row shell: a centered pill in the day
 * separator's styling (same surface, same text style, so the two
 * can never drift apart visually), tappable only when [onClick]
 * is given.
 */
@Composable
private fun E2eSystemRow(
    text: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(cs.surfaceVariant)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            FixedTypeSize {
                Text(
                    text = text,
                    style = RelayText.SystemNote,
                    color = cs.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
