/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import com.relay.sms.domain.model.NoteMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Round 71 item 18 — the note reply arming: the active
 * contextual-reply target, set when the user picks "Reply" in an
 * entry's bubble menu and cleared by a successful save, by a
 * cancel, or when the user switches notes (a new ViewModel owns
 * a new controller then). The composer shows the reply chip above
 * it while armed, and the next save quotes this entry. Every entry
 * is the user's own, so the quote always names its sender "You"
 * (see `noteReplyPreviewFor`). Mirrors `ThreadViewModel`'s reply
 * arming.
 *
 * Lives here — not in [NoteThreadViewModel] — so the ViewModel
 * stays under Detekt's TooManyFunctions (35) and LargeClass
 * (600 LOC) thresholds: the reply arming was the 35th function
 * and the class was already at the line ceiling.
 */
class NoteReplyController {
    private val _replyingTo = MutableStateFlow<NoteMessage?>(null)

    /** The armed reply target, null when no reply is armed. */
    val replyingTo: StateFlow<NoteMessage?> = _replyingTo.asStateFlow()

    /** The armed reply target's entry, null when no reply is armed. */
    val target: NoteMessage? get() = _replyingTo.value

    /** Arms a reply to [message]: the composer shows the reply chip above it. */
    fun startReply(message: NoteMessage) {
        _replyingTo.value = message
    }

    /** Drops the armed reply without sending. */
    fun cancelReply() {
        _replyingTo.value = null
    }
}
