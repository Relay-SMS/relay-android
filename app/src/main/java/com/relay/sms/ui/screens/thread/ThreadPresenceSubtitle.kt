/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.e2e.PresencePolicy
import com.relay.sms.ui.theme.BrandSuccessDark
import com.relay.sms.ui.theme.BrandSuccessLight
import com.relay.sms.ui.theme.RelayText
import kotlinx.coroutines.delay

/**
 * Resolves the header status for [presence], ticking once a
 * minute while a last-seen status is shown so the bucket ages.
 */
@Composable
fun rememberPresenceStatus(presence: ThreadViewModel.PeerPresence): PresenceStatus? {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val isLastSeen = presence is ThreadViewModel.PeerPresence.LastSeen
    LaunchedEffect(isLastSeen) {
        if (!isLastSeen) return@LaunchedEffect
        while (true) {
            delay(PRESENCE_TICK_MS)
            nowMs = System.currentTimeMillis()
        }
    }
    return when (presence) {
        ThreadViewModel.PeerPresence.None -> null
        ThreadViewModel.PeerPresence.Active -> PresenceStatus(
            text = stringResource(R.string.presence_active_now),
            active = true,
        )
        is ThreadViewModel.PeerPresence.LastSeen -> PresenceStatus(
            text = lastSeenText(presence.lastSeenMs, nowMs),
            active = false,
        )
    }
}

/** The "Last seen …" wording for one activity timestamp, Telegram-style. */
@Composable
private fun lastSeenText(lastSeenMs: Long, nowMs: Long): String =
    when (val bucket = PresencePolicy.lastSeenBucket(lastSeenMs, nowMs)) {
        PresencePolicy.LastSeenBucket.JustNow ->
            stringResource(R.string.presence_last_seen_just_now)
        is PresencePolicy.LastSeenBucket.Minutes ->
            stringResource(R.string.presence_last_seen_minutes, bucket.minutes)
        PresencePolicy.LastSeenBucket.AnHour ->
            stringResource(R.string.presence_last_seen_hour)
        is PresencePolicy.LastSeenBucket.Hours ->
            stringResource(R.string.presence_last_seen_hours, bucket.hours)
        PresencePolicy.LastSeenBucket.Yesterday ->
            stringResource(R.string.presence_last_seen_yesterday)
        is PresencePolicy.LastSeenBucket.Days ->
            stringResource(R.string.presence_last_seen_days, bucket.days)
        PresencePolicy.LastSeenBucket.LongAgo ->
            stringResource(R.string.presence_last_seen_long_ago)
    }

/**
 * Round 72 — resolves the header status for a group's
 * per-member presence ([ThreadViewModel.GroupMemberPresence],
 * active members first, most recently seen first): the active
 * members' names — "Alice is active" / "Alice, Bob are
 * active" — or, when nobody is viewing, the most recently
 * seen member with their bucket ("Alice · Last seen 5 mins
 * ago"). `null` when the list is empty, and the header keeps
 * the members line. The 60 s ticker runs while a last-seen
 * status is shown, like [rememberPresenceStatus], so the
 * bucket ages without a new packet.
 */
@Composable
fun rememberGroupPresenceStatus(
    groupPresence: List<ThreadViewModel.GroupMemberPresence>,
): PresenceStatus? {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val isLastSeen = groupPresence.isNotEmpty() && groupPresence.none { it.active }
    LaunchedEffect(isLastSeen) {
        if (!isLastSeen) return@LaunchedEffect
        while (true) {
            delay(PRESENCE_TICK_MS)
            nowMs = System.currentTimeMillis()
        }
    }
    if (groupPresence.isEmpty()) return null
    val active = groupPresence.filter { it.active }
    if (active.isNotEmpty()) {
        val names = active.joinToString(", ") { it.name }
        return PresenceStatus(
            text = if (active.size == 1) {
                stringResource(R.string.group_presence_active_single, names)
            } else {
                stringResource(R.string.group_presence_active_multiple, names)
            },
            active = true,
        )
    }
    // Nobody viewing: the most recently seen member (the list
    // is ordered most-recent-first).
    val member = groupPresence.first()
    return PresenceStatus(
        text = stringResource(
            R.string.group_presence_last_seen,
            member.name,
            lastSeenText(member.lastSeenMs, nowMs),
        ),
        active = false,
    )
}

/**
 * The subtitle line: the solid dot + the status text, at the
 * header subtitle size (12sp). The green follows the ACTIVE
 * theme (surface luminance, not the system theme — a forced
 * ThemeMode can differ from the system one; see the Safety Call
 * screen's `activeColor`).
 */
@Composable
fun PresenceSubtitle(status: PresenceStatus, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val activeColor = if (cs.surface.luminance() < 0.5f) BrandSuccessDark else BrandSuccessLight
    val dotColor = if (status.active) activeColor else cs.onSurfaceVariant
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(dotColor, CircleShape),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = status.text,
            style = RelayText.Timestamp.copy(fontSize = 12.sp),
            color = dotColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** How often the last-seen bucket re-resolves while shown. */
private const val PRESENCE_TICK_MS: Long = 60_000L
