/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import android.content.Context
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.sync.ChatBackgroundUpdate
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.toBackgroundUpdate
import com.relay.sms.ui.appearance.ChatBackgroundStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Round 72 — the linked tablet's receive-and-apply for
 * `set_chat_background`: one hub frame becomes the tablet's
 * stored image file plus the Room row its thread screen already
 * renders from, so the chat shows the new background the moment
 * the frame lands. The mirror of the hub's
 * [com.relay.sms.system.sync.RepositorySyncMessageSource
 * .setChatBackground], minus the session gate (the hub only
 * sends a Vault conversation's background to a session that
 * declared Vault support, and this tablet mirrors the row
 * into its Vault behind the synced PIN).
 *
 * The file write runs on IO; the row write goes through the DAO
 * like every other mirror write. An invalid frame (a bad kind,
 * a bad colour, bad base64, a non-JPEG or oversized image, a
 * brightness outside 0–100) applies nothing — the tablet keeps
 * its current background, and the next snapshot re-sends the
 * hub's state. An image whose bytes will not store applies
 * nothing either, for the same reason: a half-applied
 * background (a row naming a missing file) is worse than the
 * old one.
 *
 * Concrete and `@Inject`-constructed, like the other
 * `sync.client` types: Hilt builds it for the engine, and a
 * hand-constructed engine in a test passes null for the seam
 * and drops the frames — a display-only miss, the same
 * precedent as the display seams.
 */
class ChatBackgroundApplier @Inject constructor(
    private val conversationDao: ConversationDao,
    @ApplicationContext private val context: Context,
) {
    private val store = ChatBackgroundStore(context.filesDir)

    /** Applies one `set_chat_background` frame to the LOCAL conversation row [localId]. */
    suspend fun apply(localId: Long, frame: SyncProtocol.SetChatBackground) {
        val update = frame.toBackgroundUpdate() ?: return
        when (update) {
            is ChatBackgroundUpdate.Image -> {
                val path = withContext(Dispatchers.IO) { store.saveBytes(localId, update.bytes) }
                    ?: return
                conversationDao.setBackground(localId, path, null, update.brightness)
            }
            is ChatBackgroundUpdate.Color -> {
                withContext(Dispatchers.IO) { store.delete(localId) }
                conversationDao.setBackground(localId, null, update.argb, null)
            }
            is ChatBackgroundUpdate.Clear -> {
                withContext(Dispatchers.IO) { store.delete(localId) }
                conversationDao.setBackground(localId, null, null, null)
            }
        }
    }
}
