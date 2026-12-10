/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.invite

import android.content.Context
import android.content.Intent

/**
 * Round 36 — "Invite friends": the share text and the share
 * sheet, reached from the conversation-list 3-dot menu ("Invite
 * friends") and the bottom of the Settings landing ("Invite
 * your friends").
 *
 * The message is Kristin's wording, kept in English in every
 * locale: it is a personal message in her words, not UI copy,
 * so it lives here as a constant instead of a string resource.
 * The row labels ARE translated (see `invite_friends` /
 * `invite_friends_settings` in strings.xml).
 */
object InviteFriends {

    /** The invite message, exactly as worded — see above. */
    const val MESSAGE: String =
        "Join me on Relay for private SMS messaging across your devices. https://getrelaysms.com/download/"

    /** Group invite staged in the composer from a non-encrypted group's Details row. */
    const val GROUP_MESSAGE: String =
        "Would anyone be interested in trying Relay for our group chat? " +
            "It adds end-to-end encryption, HD media sharing, typing indicators, " +
            "read receipts, and more.\n\nhttps://getrelaysms.com/download/"

    /**
     * Adds the group invite below any existing draft, without
     * losing the user's text or duplicating the invite on a
     * second tap. The result is only staged for editing; the
     * user decides whether to send it.
     */
    fun appendGroupInviteToDraft(draft: String): String = when {
        draft.isBlank() -> GROUP_MESSAGE
        draft.contains(GROUP_MESSAGE) -> draft
        else -> "${draft.trimEnd()}\n\n$GROUP_MESSAGE"
    }

    /** The chooser intent for the invite message. */
    fun shareIntent(chooserTitle: String): Intent =
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, MESSAGE)
            },
            chooserTitle,
        )

    /** Opens the Android share sheet with the invite message. Never throws. */
    fun share(context: Context, chooserTitle: String) {
        runCatching { context.startActivity(shareIntent(chooserTitle)) }
    }
}
