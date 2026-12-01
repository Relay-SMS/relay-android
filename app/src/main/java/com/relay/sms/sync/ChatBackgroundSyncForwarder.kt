/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import android.content.Context
import com.relay.sms.domain.clientmode.ClientAction
import com.relay.sms.domain.clientmode.ClientActionGateway
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.sync.ChatBackgroundSyncSink
import com.relay.sms.domain.sync.PreviousChatBackground
import com.relay.sms.ui.appearance.ChatBackgroundStore
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 72 — the [ChatBackgroundSyncSink] backed by the LAN
 * server and the client write-back gateway: a background pick
 * becomes one `set_chat_background` frame. The mirror of
 * [ScheduledSyncForwarder] (round 72), with one extra branch:
 * the sink fires on BOTH sides of the link, and the forwarder
 * is the place that decides which direction the frame goes.
 *
 * Hub mode — the phone's own pick: the frame is built from the
 * row the use case just wrote (the stored image bytes read back
 * through the store, the solid colour, the brightness) and handed
 * to [SyncServer.broadcastChatBackground], which is itself a
 * no-op when the server is not running.
 *
 * Client mode — a linked device's pick: the same frame goes to
 * the hub as a [ClientAction.SetChatBackground] write-back, with
 * a revert to the previous background (the use case captured it
 * before the write) — the same optimistic + revert pattern as
 * `set_chat_color`, so a refused frame restores the background
 * the hub still has instead of leaving the tablet showing one
 * the hub never got.
 *
 * The whole forward is wrapped in [runCatching]: the pick's
 * local write already landed, so a failed forward must never
 * throw back into the use case — a linked device that misses a
 * frame learns the truth from the next snapshot's
 * `set_chat_background` frames, so a failed forward is
 * invisible, not fatal. A conversation whose image row names a
 * file that can no longer be read forwards nothing (the local
 * background is broken anyway, and advertising a clear would
 * wipe the other devices' good copy).
 *
 * Lives in the sync package (the server's side) and imports the
 * domain sink interface — the same direction as
 * [ScheduledSyncForwarder]'s domain import, so no new package
 * direction is introduced.
 */
@Singleton
class ChatBackgroundSyncForwarder @Inject constructor(
    /**
     * Round 72 CI fix — the server as a [dagger.Lazy]: the
     * background use case reaches this forwarder through
     * [ChatBackgroundSyncSink], and the server reaches that use
     * case back through its E2E source, so an eager server here
     * is a Dagger dependency cycle. The server is only ever
     * touched at runtime — a background pick, long after the
     * graph is built — so deferring its resolution breaks the
     * cycle without changing behaviour. Do NOT "simplify" this
     * back to an eager [SyncServer].
     */
    private val server: dagger.Lazy<SyncServer>,
    private val repository: ConversationRepository,
    private val clientActions: ClientActionGateway,
    @ApplicationContext private val context: Context,
) : ChatBackgroundSyncSink {

    private val store = ChatBackgroundStore(context.filesDir)

    override suspend fun onBackgroundChanged(
        conversationId: Long,
        previous: PreviousChatBackground?,
    ) {
        runCatching {
            val conversation = repository.findById(conversationId) ?: return
            val frame = buildFrame(conversation) ?: return
            if (runCatching { clientActions.isClientMode() }.getOrDefault(false)) {
                sendToHub(conversationId, frame, previous)
            } else {
                server.get().broadcastChatBackground(frame)
            }
        }.onFailure {
            Timber.w(it, "ChatBackgroundSyncForwarder: background forward failed")
        }
    }

    /**
     * The client-mode half: the frame goes to the hub as a
     * write-back. The revert restores the previous background
     * when the hub refuses it (or the frame cannot go out at
     * all — the sender runs the revert before returning then);
     * no previous means the conversation did not exist before
     * the write, so there is nothing to revert to.
     */
    private suspend fun sendToHub(
        conversationId: Long,
        frame: SyncProtocol.SetChatBackground,
        previous: PreviousChatBackground?,
    ) {
        val revert: (suspend () -> Unit)? = previous?.let { prev ->
            {
                repository.setBackground(
                    conversationId,
                    prev.imagePath,
                    prev.colorArgb,
                    prev.brightness,
                )
            }
        }
        clientActions.sendAction(
            ClientAction.SetChatBackground(
                localConversationId = conversationId,
                kind = frame.kind,
                color = frame.color,
                imageBase64 = frame.imageB64,
                brightness = frame.brightness,
            ),
            revert,
        )
    }

    /**
     * Builds the frame for the row the use case just wrote: the
     * stored image bytes when the row names one, the solid colour
     * when it names one, a clear otherwise. `null` when the row
     * names an image whose file cannot be read — the forward is
     * skipped, never sent as a clear.
     */
    private fun buildFrame(conversation: Conversation): SyncProtocol.SetChatBackground? {
        val imageBytes = conversation.backgroundImagePath?.let { store.readBytes(it) }
        if (conversation.backgroundImagePath != null && imageBytes == null) return null
        return buildSetChatBackground(
            conversation.id,
            imageBytes,
            conversation.backgroundColorArgb,
            conversation.backgroundBrightness,
        )
    }
}
