/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.ui.components.GroupMessageAvatar
import com.relay.sms.ui.components.GroupSenderAvatarCircle
import com.relay.sms.ui.components.TypingIndicatorBubble

/**
 * Round 67 — the typing-indicator row, as a LazyColumn item.
 * The row itself is unchanged from the bottom-bar version it
 * replaces (round 62 1:1 bubble, round 65 group sender names —
 * "Alice is typing" / "Alice, Bob are typing" — with the dots):
 * only its place moved. It renders as the FIRST item of the
 * reversed list (index 0, below the newest message), so it
 * scrolls away with the thread instead of staying pinned above
 * the composer — and it is the leading item the list indexing
 * accounts for (see [ThreadListIndexing]).
 *
 * The paddings: 8dp above separates the row from the newest
 * message; 8dp below separates it from the list's own bottom
 * padding (24dp, room for a reaction badge), where the composer
 * starts. Nothing renders when nobody is typing — the item is
 * only emitted then, so it never shifts the message indices.
 *
 * Round 71 — in a GROUP the row shows the typers' avatars to the
 * LEFT of the dots bubble (photo, else initials — one avatar per
 * typer, overlapping when several type) and no name text: the
 * avatars carry the identity, as on Kristin's screenshot. The 1:1
 * row is unchanged — the bare bubble, no avatar. TalkBack still
 * announces who is typing (the same "Alice is typing" string,
 * built from the avatar labels).
 *
 * Round 72 — branch order matters: [isPeerTyping] is true for a
 * group too (the manager derives the typing conversation set
 * from the same (conversation, sender) store as the sender map,
 * so a group START sets both), so the avatar branch must win
 * whenever avatars resolved — checking [isPeerTyping] first
 * rendered the bare bubble in every group and the avatars never
 * showed. A 1:1 thread has no typing avatars, so it still takes
 * the bare-bubble branch. The choice lives in [typingRowStyle]
 * so the precedence is unit-testable without Compose.
 */
@Composable
fun ThreadTypingRow(
    isPeerTyping: Boolean,
    typingAvatars: List<GroupMessageAvatar>,
    modifier: Modifier = Modifier,
) {
    when (typingRowStyle(isPeerTyping, typingAvatars.size)) {
        TypingRowStyle.AVATARS -> {
            val names = typingAvatars.map { it.label }
            val description = if (names.size == 1) {
                stringResource(R.string.typing_sender_single, names.first())
            } else {
                stringResource(R.string.typing_senders_multiple, names.joinToString(", "))
            }
            Row(
                modifier = modifier
                    .padding(start = 12.dp, top = 8.dp, bottom = 8.dp)
                    .semantics { contentDescription = description },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TypingAvatarStack(avatars = typingAvatars)
                Spacer(modifier = Modifier.width(12.dp))
                TypingIndicatorBubble()
            }
        }
        TypingRowStyle.BARE_BUBBLE -> {
            TypingIndicatorBubble(
                modifier = modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
            )
        }
        TypingRowStyle.NONE -> Unit
    }
}

/**
 * Round 72 — which typing row renders, as a pure function of the
 * two inputs (no Compose, so plain-JVM testable): avatars win
 * over the bare bubble — a group typer sets [isPeerTyping] AND
 * resolves avatars, and the avatars are the row there. The bare
 * bubble is the 1:1 row (no avatars ever resolve there). Nothing
 * renders when nobody is typing.
 */
enum class TypingRowStyle {
    AVATARS,
    BARE_BUBBLE,
    NONE,
}

fun typingRowStyle(isPeerTyping: Boolean, avatarCount: Int): TypingRowStyle {
    return when {
        avatarCount > 0 -> TypingRowStyle.AVATARS
        isPeerTyping -> TypingRowStyle.BARE_BUBBLE
        else -> TypingRowStyle.NONE
    }
}

/**
 * Round 71 — the overlapping avatar stack for the group typing
 * row: 28dp circles, each offset 22dp after the previous one (6dp
 * of overlap, measured on Kristin's screenshot), the later avatars
 * drawing on top of the earlier ones. Each circle carries the 2dp
 * background ring ([GroupSenderAvatarCircle]), so the front avatar
 * reads as cut out from the one behind it. Round 72 — the ring is
 * a solid backing circle BEHIND each avatar (2dp wider on every
 * side), not a border stroke; the 22dp step and the 28dp circles
 * are unchanged.
 */
@Composable
private fun TypingAvatarStack(avatars: List<GroupMessageAvatar>) {
    Box(
        modifier = Modifier
            .width(((avatars.size - 1) * 22 + 28).dp)
            .height(28.dp),
    ) {
        avatars.forEachIndexed { index, avatar ->
            GroupSenderAvatarCircle(
                avatar = avatar,
                size = 28.dp,
                modifier = Modifier.offset(x = (index * 22).dp),
            )
        }
    }
}
