/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

import com.relay.sms.domain.mms.MediaAttachmentSpec
import com.relay.sms.domain.mms.MmsAttachment

/**
 * Domain port for carrying one already-encrypted 1:1 media
 * dispatch (one MMS unit: a photo/video/sticker/GIF/voice
 * message, or one HD chunk of a chunked transfer) over the
 * Relay direct channel instead of MMS (Kristin, 2026-12-30).
 *
 * The split with [E2eMediaGate] is deliberate:
 * [E2eMediaGate.prepareMediaSend] encrypts and, when this
 * gate reports the peer eligible, DEFERS the media-key SMS —
 * the key payloads ride inside the direct media header, so a
 * direct-delivered media spends no key segment at all. The
 * use case then mirrors its row first (the bubble / HD
 * sending card with its progress and cancel exists before
 * any byte moves) and calls [attempt] with the ciphertext
 * parts. Exactly one of these outcomes follows:
 *
 * - [Outcome.Delivered]: the peer acked its durable insert.
 *   The caller marks the row DELIVERED and dispatches no MMS.
 * - [Outcome.FallbackToMms]: direct was not available, the
 *   bounded connection attempt failed, or the transfer
 *   dropped before the ack. This gate has already sent the
 *   deferred media-key SMS (keys first, exactly as the
 *   pre-direct path), so the caller dispatches the SAME
 *   ciphertext parts by MMS exactly once. A part the peer
 *   did insert before its ack was lost dedupes receiver-side
 *   on the relay-media part name, and HD chunks acked
 *   earlier in the transfer are never re-sent — only the
 *   un-acked chunk falls back.
 * - [Outcome.Cancelled]: the user cancelled the transfer (or
 *   deleted the row) while direct was connecting/sending.
 *   No MMS fallback, no key SMS: the dispatch loop's own
 *   cancel check stops the remaining chunks.
 * - [Outcome.Failed]: direct failed AND the deferred key SMS
 *   could not be sent, so an MMS dispatch would carry
 *   ciphertext the peer can never decrypt. The caller fails
 *   the row visibly; a retry re-prepares from the plaintext
 *   mirror copy. Never a plain dispatch.
 *
 * Groups never reach this port: a group send has no 1:1
 * direct channel and keeps the group MMS path unchanged.
 */
interface DirectMediaGate {

    /** One encrypted media dispatch offered to the direct channel. */
    data class Request(
        val address: String,
        /** The mirrored outgoing row (progress/cancel/status live there). */
        val localMessageId: Long,
        /** Ciphertext parts (`relay-media-<id>.bin`, octet-stream). */
        val attachments: List<MmsAttachment>,
        /**
         * The deferred media-key payloads, parallel to
         * [attachments]; an empty payload is a suppressed
         * transfer-envelope chunk whose envelope another
         * chunk carried.
         */
        val keyPayloads: List<ByteArray>,
        /**
         * The plaintext sender copies, parallel to
         * [attachments] — only for the readable system-provider
         * row when the plaintext-storage toggle allows it.
         */
        val plaintext: List<MediaAttachmentSpec>,
        /** Plaintext caption for the provider row; never sent in the clear. */
        val caption: String?,
        val dateMs: Long,
        val subId: Int?,
    )

    sealed interface Outcome {
        /** Peer acked the durable insert; no MMS, no key SMS. */
        data object Delivered : Outcome

        /** Keys sent by SMS by this gate; caller dispatches MMS once. */
        data object FallbackToMms : Outcome

        /** User cancelled mid-attempt; dispatch nothing. */
        data object Cancelled : Outcome

        /** Direct and the key SMS both failed; fail the row visibly. */
        data class Failed(val message: String) : Outcome
    }

    /**
     * Whether a media send to [address] may defer its key SMS
     * and attempt direct: peer declared direct-media
     * capability (flags3 bit 2), direct on, hub mode, peer
     * not blocked, and either a channel is already warm or
     * starting one is allowed (not carrier-safe mode, not in
     * a carrier-block cooldown). False keeps today's path
     * byte-identical: key SMS first, then MMS.
     */
    suspend fun isEligible(address: String): Boolean

    /** Attempts [request] over direct; see the interface KDoc. */
    suspend fun attempt(request: Request): Outcome

    /**
     * Whole-file streaming (Kristin, 2026-12-31): one op is
     * the whole ciphertext file — no MMS-sized chunks on
     * direct. The chunking decision happens upstream of
     * [attempt], so eligibility is queried before the HD
     * pipeline splits the file: peer declared flags3 bits
     * 2 AND 3, plus every [isEligible] condition.
     */
    suspend fun isStreamingEligible(address: String): Boolean = false

    /** One whole-file stream offered to the direct channel. */
    data class WholeFileRequest(
        val address: String,
        val localMessageId: Long,
        /** Chunked-transfer id this stream replaces (cancel/dedupe). */
        val transferId: String,
        /** Ciphertext part (`relay-media-<id>.bin`). */
        val attachment: MmsAttachment,
        /** The one deferred media-key payload (caption inside it). */
        val keyPayload: ByteArray,
        /** Plaintext sender copy for the provider row. */
        val plaintext: MediaAttachmentSpec,
        val caption: String?,
        val dateMs: Long,
        val subId: Int?,
        /** Smooth progress: bytes that left the channel buffer. */
        val onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    )

    /**
     * Attempts [request] as one whole-file stream. Unlike
     * [attempt], [Outcome.FallbackToMms] here sends NO key
     * SMS: the caller restarts as the chunked transfer,
     * whose own slim key envelope rides its first chunk.
     * Direct dying past half progress retries the whole
     * stream once (its BEGIN dedupes a lost-final-ack
     * insert) before falling back.
     */
    suspend fun attemptWholeFile(request: WholeFileRequest): Outcome =
        Outcome.FallbackToMms

    companion object {
        /** Never eligible; every media send keeps the MMS path. */
        val NoOp: DirectMediaGate = object : DirectMediaGate {
            override suspend fun isEligible(address: String): Boolean = false

            override suspend fun attempt(request: Request): Outcome =
                Outcome.FallbackToMms
        }
    }
}
