/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.sync.E2eSyncSource
import com.relay.sms.sync.client.ClientActionSender
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Quick-reply read receipt — the notification half of the
 * read-receipt send side. A reply typed into the notification
 * shade, or a mark-read tapped there, reads the thread just as
 * surely as opening it, but until now only the thread screen
 * sent the receipt ([ReadReceiptSender] via the thread
 * ViewModel): the peer's bubble stayed "Delivered" even though
 * the reply itself proved the read. [sendForConversation] is
 * what the notification receiver calls after its local
 * mark-read, for both actions.
 *
 * The gates are the thread path's, unchanged: the
 * read-receipts toggle must be on, a 1:1 peer must hold a live
 * ENCRYPTED session, and a group must be
 * [GroupEncryptionState.Encrypted] for the 0x08 group frame.
 * In hub mode those session gates live in [E2eSyncSource]'s
 * receipt methods — the same gated send a linked device's
 * `send_read_receipt` frame takes — so this class only adds
 * the toggle read and the 1:1/group routing, and the two
 * paths cannot drift apart. In client mode there is no radio:
 * the receipt rides the `send_read_receipt` /
 * `send_group_read_receipt` frame to the hub
 * ([ClientActionSender]), which re-gates it with its own
 * toggle + live session, exactly as the thread screen's
 * client-mode receipt does.
 *
 * No presence packet goes out from here: presence means "this
 * thread is open on screen", and a shade reply is not viewing
 * — claiming it would show a false "Active now" (and live
 * Read) on the peer's phone. The durable receipt is the
 * truthful signal for a notification read.
 *
 * No dedup watermark is kept: one receipt per notification
 * action, and the notification is gone once acted on. Opening
 * the thread afterwards may send a second receipt with a
 * newer watermark — idempotent on the peer, which stamps the
 * first read only.
 */
@Singleton
class NotificationReadReceiptSender @Inject constructor(
    private val conversationRepository: ConversationRepository,
    private val settings: AppSettingsSource,
    private val e2eSource: E2eSyncSource,
    private val clientSender: ClientActionSender,
) {

    /**
     * Sends the read receipt for [conversationId], which the
     * user just read from a notification. The watermark is the
     * thread path's ([ReadReceiptPolicy.readUpToMs]): [nowMs],
     * raised to the newest message date known for the thread so
     * a peer clock running fast is still covered.
     * [knownNewestMessageAtMs] is the conversation's
     * last-message date captured BEFORE a quick reply was sent
     * (the reply itself then becomes the last message and would
     * hide a future-dated incoming one); pass 0 when there is
     * no such capture (mark-read) and the conversation's current
     * last-message date is used as-is.
     *
     * Returns `true` when the receipt went out (hub: the radio
     * accepted it; client: the frame left for the hub), `false`
     * when any gate refused it. Unreadable settings fail closed
     * — no receipt — rather than falling back to the defaults,
     * whose toggle is ON: a cold-process receiver must not send
     * a receipt the user may have switched off.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun sendForConversation(
        conversationId: Long,
        knownNewestMessageAtMs: Long,
        nowMs: Long,
    ): Boolean {
        val conversation = conversationRepository.findById(conversationId)
        val current = settings.hydratedOrNull()
        if (conversation == null || current == null || !current.encryption.readReceipts) {
            return false
        }
        // Honest watermark: newest READABLE incoming only.
        // `now`/last-message claimed a decrypt-failed message
        // as read (Kristin 2026-12-15).
        val messages = runCatching {
            conversationRepository.observeMessages(conversationId).first()
        }.getOrDefault(emptyList())
        val readUpToMs = ReadReceiptPolicy.readableWatermarkMs(messages)
        if (readUpToMs <= 0L) return false
        return if (current.mode == DeviceMode.CLIENT) {
            if (conversation.isGroup) {
                clientSender.sendGroupReadReceipt(conversationId, readUpToMs)
            } else {
                clientSender.sendReadReceipt(conversationId, readUpToMs)
            }
        } else if (conversation.isGroup) {
            e2eSource.sendGroupReadReceipt(conversationId, readUpToMs)
        } else {
            e2eSource.sendReadReceipt(conversationId, readUpToMs)
        }
    }
}
