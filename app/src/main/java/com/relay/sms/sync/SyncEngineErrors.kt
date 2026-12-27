/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

/**
 * The sync engine's canned error frames, split out of
 * SyncEngine.kt (the file sits at Detekt's function limit):
 * each answers a failure with the generic wording a linked
 * device may see — never the internal cause.
 */

internal fun noSmsAccessError(): String =
    SyncProtocol.encodeSyncError(
        SyncProtocol.SyncError(
            code = SyncProtocol.SyncError.HUB_NO_SMS_ACCESS,
            message = "Relay on the phone needs SMS permission to sync messages.",
        ),
    )

internal fun mirrorEmptyError(): String =
    SyncProtocol.encodeSyncError(
        SyncProtocol.SyncError(
            code = SyncProtocol.SyncError.HUB_MIRROR_EMPTY,
            message = "Relay on the phone hasn't imported any messages yet.",
        ),
    )

internal fun syncErrorInternal(): String =
    SyncProtocol.encodeSyncError(
        SyncProtocol.SyncError(
            code = SyncProtocol.SyncError.INTERNAL,
            message = "Sync failed on the phone. Try again.",
        ),
    )

/**
 * Vault conversation sync — the generic mutation refusal a
 * non-declaring session gets for a Vault message: the same
 * shape the source answers for an unknown or ineligible id,
 * so the Vault row cannot be probed.
 */
internal fun vaultMutationRefusal(message: String): MessageMutationResult =
    MessageMutationResult(
        ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
            message = message,
        ),
    )

internal fun sendFailedInternal(request: SyncProtocol.SendMessage): String =
    SyncProtocol.encodeMessageFailed(
        SyncProtocol.MessageFailed(
            clientMessageId = request.clientMessageId,
            conversationId = request.conversationId,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The message could not be sent.",
        ),
    )
