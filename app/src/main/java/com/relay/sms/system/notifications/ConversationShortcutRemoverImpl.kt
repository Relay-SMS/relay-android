/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import android.content.Context
import com.relay.sms.domain.notification.ConversationShortcutRemover
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** App-side [ConversationShortcutRemover]: see the domain interface. */
@Singleton
class ConversationShortcutRemoverImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : ConversationShortcutRemover {

    override fun removeConversationShortcut(conversationId: Long) {
        removeConversationShortcut(context, conversationId)
    }
}
