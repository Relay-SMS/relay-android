/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.domain.e2e.DirectMediaGate
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.e2e.MediaFileInput
import com.relay.sms.domain.mms.MediaAttachmentSpec
import com.relay.sms.domain.mms.OutgoingAttachmentStore
import com.relay.sms.domain.mms.chunkedTransferMessageId
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.repository.OutgoingMessageMirror
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whole-file direct send orchestration (Kristin,
 * 2026-12-31): encrypt the HD file ONCE as a single media
 * file, stream it over the direct channel with no MMS
 * chunks, and only mirror the outgoing row after the
 * peer's final ack — during the stream the sending tile
 * (progress + cancel) is the only surface, exactly like
 * compression, so no duplicate bubble rides beside it.
 *
 * [Result.Fallback] means the caller restarts the existing
 * chunked transfer (MMS chunking only on the fallback
 * path): no row was mirrored, no key SMS was spent (the
 * key payload rode the BEGIN header; the chunked restart
 * sends its own slim envelope), and the receiver inserted
 * no partial. [Result.Cancelled] dispatches nothing.
 *
 * Tablet/client sends never reach here: client mode is
 * ineligible at the gate, and a linked tablet's chunked
 * send still rides the hub chunk path — named parity gap,
 * the hub phone is where direct lives.
 */
@Singleton
class WholeFileDirectSender @Inject constructor(
    private val mediaGate: E2eMediaGate,
    private val directGate: DirectMediaGate,
    private val mirror: OutgoingMessageMirror,
    private val attachmentStore: OutgoingAttachmentStore,
    private val messageDao: MessageDao,
    private val providerWriter: DirectMediaProviderWriter,
) {

    enum class Result { DELIVERED, CANCELLED, FALLBACK }

    @Suppress("LongParameterList", "ReturnCount")
    suspend fun trySend(
        address: String,
        transferId: String,
        file: File,
        mimeType: String,
        displayName: String,
        caption: String,
        subId: Int?,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): Result {
        if (!directGate.isStreamingEligible(address)) return Result.FALLBACK
        val now = System.currentTimeMillis()
        // Same delete-for-everyone UUID the chunked form of
        // this transfer would carry.
        val messageId = chunkedTransferMessageId(
            "relay-media-$transferId-1-of-2.mp4.part",
        )
        val prepared = mediaGate.prepareMediaSend(
            address = address,
            files = listOf(MediaFileInput(file, mimeType)),
            maxTotalBytes = DirectMediaCodec.MAX_STREAM_BYTES.toLong(),
            date = now,
            subId = subId,
            caption = caption.takeIf { it.isNotBlank() },
            messageId = messageId,
        )
        if (prepared !is E2eMediaGate.PrepareResult.Encrypted) {
            return Result.FALLBACK
        }
        val keyPayload = prepared.directKeyPayloads?.singleOrNull()
        val attachment = prepared.attachments.singleOrNull()
        if (keyPayload == null || attachment == null) {
            // Eligibility raced away between the check and
            // prepare: the key SMS may already have gone out
            // (one orphan segment, retained for key-request
            // recovery); the chunked restart is still correct.
            prepared.attachments.forEach { runCatching { it.file.delete() } }
            return Result.FALLBACK
        }
        try {
            val durable = attachmentStore.promoteToDurable(file, displayName)
            val plaintext = MediaAttachmentSpec(
                file = durable,
                mimeType = mimeType,
                displayName = displayName,
            )
            val outcome = directGate.attemptWholeFile(
                DirectMediaGate.WholeFileRequest(
                    address = address,
                    // No mirror row yet (see class KDoc); the
                    // gate's row-exists cancel check and bolt /
                    // provider writes no-op on id 0, and this
                    // class does them after the ack.
                    localMessageId = 0L,
                    transferId = transferId,
                    attachment = attachment,
                    keyPayload = keyPayload,
                    plaintext = plaintext,
                    caption = caption.takeIf { it.isNotBlank() },
                    dateMs = now,
                    subId = subId,
                    onProgress = onProgress,
                ),
            )
            return when (outcome) {
                DirectMediaGate.Outcome.Delivered -> {
                    val localId = mirror.upsertOutgoingMediaMms(
                        address = address,
                        attachments = listOf(plaintext),
                        textBody = caption,
                        date = now,
                        subId = subId,
                        encrypted = true,
                        e2eMessageId = prepared.messageId,
                    )
                    mirror.updateOutgoingStatus(
                        localId,
                        MessageStatus.DELIVERED,
                    )
                    // Direct bolt: stamped only on the acked
                    // whole-file delivery, never on fallback.
                    runCatching { messageDao.markViaDirect(localId) }
                    providerWriter.writeOutgoing(
                        localMessageId = localId,
                        recipient = address,
                        plaintext = listOf(plaintext),
                        ciphertext = listOf(attachment),
                        caption = caption.takeIf { it.isNotBlank() },
                    )
                    Result.DELIVERED
                }
                DirectMediaGate.Outcome.Cancelled -> Result.CANCELLED
                DirectMediaGate.Outcome.FallbackToMms,
                is DirectMediaGate.Outcome.Failed,
                -> Result.FALLBACK
            }
        } finally {
            runCatching { attachment.file.delete() }
        }
    }
}
