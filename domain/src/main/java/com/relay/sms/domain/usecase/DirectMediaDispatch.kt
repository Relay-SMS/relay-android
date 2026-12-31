/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.usecase

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.e2e.DirectMediaGate
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.mms.MediaAttachmentSpec
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.repository.OutgoingMessageMirror

/**
 * The direct-media step shared by the 1:1 media, voice and
 * retry dispatch paths: when [prepared] deferred its key SMS
 * for a direct attempt, offer the ciphertext parts to
 * [DirectMediaGate] BEFORE any MMS dispatch.
 *
 * Returns null when the caller must dispatch the MMS exactly
 * as today (no deferral, or direct fell back after sending
 * the deferred keys by SMS). A non-null outcome is final:
 * Delivered marks the row DELIVERED (the peer acked its
 * insert — stronger than the MMS SENT broadcast), Cancelled
 * reports dispatched so the chunk loop's own cancel check
 * stops the remaining chunks without an error surface, and
 * Failed fails the row visibly instead of dispatching
 * ciphertext whose key never went out.
 */
@Suppress("LongParameterList")
internal suspend fun tryDirectMediaDispatch(
    directGate: DirectMediaGate,
    mirror: OutgoingMessageMirror,
    prepared: E2eMediaGate.PrepareResult.Encrypted,
    address: String,
    localMessageId: Long,
    plaintext: List<MediaAttachmentSpec>,
    caption: String?,
    dateMs: Long,
    subId: Int?,
): Outcome<Unit>? {
    val keyPayloads = prepared.directKeyPayloads ?: return null
    return when (
        val outcome = directGate.attempt(
            DirectMediaGate.Request(
                address = address,
                localMessageId = localMessageId,
                attachments = prepared.attachments,
                keyPayloads = keyPayloads,
                plaintext = plaintext,
                caption = caption,
                dateMs = dateMs,
                subId = subId,
            ),
        )
    ) {
        DirectMediaGate.Outcome.Delivered -> {
            mirror.updateOutgoingStatus(localMessageId, MessageStatus.DELIVERED)
            Outcome.Success(Unit)
        }
        DirectMediaGate.Outcome.Cancelled -> Outcome.Success(Unit)
        DirectMediaGate.Outcome.FallbackToMms -> null
        is DirectMediaGate.Outcome.Failed ->
            Outcome.Failure(AppError.Validation(outcome.message))
    }
}
