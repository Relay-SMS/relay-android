/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.sync

/**
 * Round 72 — the background a conversation had BEFORE the
 * write the sink is being told about: the image path, the solid
 * colour, and the brightness, exactly as the row held them. The
 * forwarder needs them for the linked-device revert (a refused
 * `set_chat_background` restores the previous background), and
 * the hub branch ignores them. `null` from the use case means
 * the conversation did not exist before the write — there is
 * nothing to revert to.
 */
data class PreviousChatBackground(
    val imagePath: String?,
    val colorArgb: Int?,
    val brightness: Float?,
)

/**
 * Round 72 — the [com.relay.sms.domain.usecase
 * .ToggleConversationStateUseCase] seam for chat-background
 * sync: the use case writes the background to the local row
 * first, then tells the sink, which carries the new background
 * to the other devices (the hub broadcasts it to every linked
 * device; a linked device sends it to the hub as
 * `set_chat_background`). The domain layer never sees the wire
 * layer. [NoOpChatBackgroundSyncSink] is the default
 * constructor value.
 *
 * Best-effort throughout: the local write already landed, so a
 * failed send or broadcast never fails the pick — the next pick
 * retries, and the next (re)connect re-sends the current
 * backgrounds as the snapshot.
 */
interface ChatBackgroundSyncSink {

    /**
     * One conversation's background changed. [previous] is the
     * row's background before the write (null when the
     * conversation did not exist before it).
     */
    suspend fun onBackgroundChanged(conversationId: Long, previous: PreviousChatBackground?)
}

/** The no-op [ChatBackgroundSyncSink] used as a default constructor value. */
object NoOpChatBackgroundSyncSink : ChatBackgroundSyncSink {
    override suspend fun onBackgroundChanged(
        conversationId: Long,
        previous: PreviousChatBackground?,
    ) = Unit
}
