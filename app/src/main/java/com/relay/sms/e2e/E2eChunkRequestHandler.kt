/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

/**
 * One missing-chunk request from a Relay peer, already decrypted
 * and decoded by the receive path: the peer holds some chunks of
 * an outgoing chunked transfer (HD media / single sticker /
 * sticker pack) and asks the sender to re-send the rest instead
 * of waiting for a whole fresh transfer.
 *
 * [kind] is one of the `KIND_*` constants (the wire spelling);
 * [ext] is the reassembled file's extension (`mp4`, `webp`, …),
 * null for a pack (its wire name carries no extension).
 * [missing] holds the 1-based chunk indices the peer never
 * received. [key] holds the media-key file ids (`relay-media`
 * part ids) of chunks the peer DID receive but cannot decrypt
 * because the key message was lost — empty when no key is
 * requested. A request may carry either half or both.
 */
data class E2eChunkRequest(
    val tid: String,
    val kind: String,
    val ext: String?,
    val total: Int,
    val missing: List<Int>,
    val key: List<String> = emptyList(),
) {
    companion object {
        /** Chunked HD photo/video (`relay-media-....part`). */
        const val KIND_MEDIA: String = "media"

        /** Chunked single sticker (`relay-sticker-....part`). */
        const val KIND_STICKER: String = "sticker"

        /** Chunked sticker-pack zip (`relay-sticker-pack-....zippart`). */
        const val KIND_PACK: String = "pack"
    }
}

/**
 * Answers [E2eChunkRequest]s on the sender side: re-sends only
 * the missing chunk indices of a retained outgoing transfer,
 * under the SAME transfer id and wire names, plus any requested
 * media keys. The receive path decodes the request packet and
 * hands it here; implementations validate everything (the
 * requester is a peer, so the request is untrusted input) and
 * never throw — a refused or failed re-send is silent, exactly
 * like the media-key responder ([E2eMediaKeyRequester]).
 */
interface E2eChunkRequestHandler {

    /**
     * Handles one request from [address] (the decrypted
     * packet's sender). [subId] is the SIM the request arrived
     * on, [now] the receive time (epoch ms).
     */
    suspend fun onChunkRequest(
        address: String,
        request: E2eChunkRequest,
        subId: Int?,
        now: Long,
    )

    /**
     * Handles one transfer cancel from [address] (see
     * [E2eChunkCancelMessage]): the peer stopped the transfer,
     * so this side stops too — no more dispatch / re-send /
     * recovery for it, and its incomplete rows are removed.
     * Validated against local rows / retained metadata before
     * anything is deleted; never throws.
     */
    suspend fun onChunkCancel(
        address: String,
        cancel: E2eChunkCancelMessage.Cancel,
        now: Long,
    ) {
    }
}
