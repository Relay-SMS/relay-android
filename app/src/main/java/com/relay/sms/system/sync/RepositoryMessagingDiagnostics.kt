/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.relay.sms.data.carrier.EncryptedMediaKind
import com.relay.sms.data.carrier.EncryptedSmsCounter
import com.relay.sms.data.carrier.EncryptedSmsSnapshot
import com.relay.sms.data.carrier.InternalSignalBucket
import com.relay.sms.sync.MessagingDiagnosticsSyncSource
import com.relay.sms.sync.SyncProtocol

/**
 * Messaging diagnostics — the hub counter behind
 * `messaging_diagnostics` and its reset write-backs: the
 * same counter the phone's Diagnostics screen reads. The
 * hub is authoritative; the counts never leave the device
 * link. A null counter (tests) answers null and the frame
 * is skipped. Split out of [RepositoryE2eSyncSource] so it
 * stays under the Detekt TooManyFunctions ceiling.
 */
class RepositoryMessagingDiagnostics(
    private val counter: EncryptedSmsCounter?,
) : MessagingDiagnosticsSyncSource {

    override suspend fun messagingDiagnostics(): SyncProtocol.MessagingDiagnostics? =
        counter?.snapshot()?.toSynced()

    override suspend fun setDiagnosticsResetDay(
        resetDay: Int,
    ): SyncProtocol.MessagingDiagnostics? {
        val wired = counter ?: return null
        wired.setResetDay(resetDay)
        return wired.snapshot().toSynced()
    }

    override suspend fun resetMessagingDiagnostics(): SyncProtocol.MessagingDiagnostics? {
        val wired = counter ?: return null
        wired.reset()
        return wired.snapshot().toSynced()
    }
}

/** Messaging diagnostics — the hub counter snapshot → its wire DTO. */
private fun EncryptedSmsSnapshot.toSynced(): SyncProtocol.MessagingDiagnostics =
    SyncProtocol.MessagingDiagnostics(
        month = month,
        plainSegments = plainSegments,
        userMessageSegments = userMessageSegments,
        internalSegments = internalSegments,
        internalPresenceSegments = internalSegments(InternalSignalBucket.PRESENCE),
        internalTypingSegments = internalSegments(InternalSignalBucket.TYPING),
        internalReadReceiptSegments = internalSegments(InternalSignalBucket.READ_RECEIPTS),
        internalProfileAvatarSegments = internalSegments(InternalSignalBucket.PROFILE_AVATAR),
        internalHandshakeKeySegments = handshakeKeySegments,
        internalProbeSegments = internalSegments(InternalSignalBucket.PROBES),
        internalBundleSegments = internalSegments(InternalSignalBucket.BUNDLES),
        internalCapabilitySegments = internalSegments(InternalSignalBucket.CAPABILITY),
        internalGroupKeySegments = internalSegments(InternalSignalBucket.GROUP_KEYS),
        internalKeyRequestSegments = internalSegments(InternalSignalBucket.KEY_REQUESTS),
        internalStatusRequestSegments = internalSegments(InternalSignalBucket.STATUS_REQUESTS),
        internalHandshakeLegacySegments = internalSegments(InternalSignalBucket.HANDSHAKE_LEGACY),
        internalMutationSegments = internalSegments(InternalSignalBucket.MUTATIONS),
        internalOtherSegments = internalSegments(InternalSignalBucket.OTHER),
        mediaKeySegments = mediaKeySegments,
        mmsDispatched = mmsDispatched,
        avatarMmsDispatched = avatarMmsDispatched,
        encryptedMessagesSent = encryptedMessagesSent,
        encryptedMediaImages = encryptedMediaSent[EncryptedMediaKind.IMAGE] ?: 0L,
        encryptedMediaVideos = encryptedMediaSent[EncryptedMediaKind.VIDEO] ?: 0L,
        encryptedMediaGifs = encryptedMediaSent[EncryptedMediaKind.GIF] ?: 0L,
        encryptedMediaStickers = encryptedMediaSent[EncryptedMediaKind.STICKER] ?: 0L,
        encryptedMediaOther = encryptedMediaSent[EncryptedMediaKind.OTHER] ?: 0L,
        cycleStart = cycleStart.toString(),
        nextReset = nextReset.toString(),
        resetDay = resetDay,
        perAddressSegments = perAddressSegments,
        repairRuns = repairRuns,
        repairAttempted = repairAttempted,
        repairRecovered = repairRecovered,
        repairFailed = repairFailed,
        repairSmsSegments = repairSmsSegments,
        directSetupSmsSegments = directSetupSmsSegments,
        directExtrasCarried = directExtrasCarried,
        directTextsCarried = directTextsCarried,
        directMediaCarried = directMediaCarried,
        directMediaBytesCarried = directMediaBytesCarried,
        directMediaFallbacks = directMediaFallbacks,
        directConnectedMinutes = directConnectedMinutes,
        fallbackExtrasSmsSegments = fallbackExtrasSmsSegments,
        fallbackExtrasSuppressed = fallbackExtrasSuppressed,
    )
