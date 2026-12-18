/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.mms.MmsDispatcher
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import com.relay.sms.profile.OwnProfileRepository
import io.mockk.coEvery
import io.mockk.mockk

/** Shared recording fakes and sender builders for the ProfileSender tests. */
internal class RecordingSender : E2eDataSmsSender {
    val sent = mutableListOf<ByteArray>()
    val sentTexts = mutableListOf<String>()

    override fun sendDataMessage(
        address: String,
        subId: Int?,
        port: Int,
        data: ByteArray,
        kind: DataSmsKind,
    ): Boolean {
        sent += data
        return true
    }

    override fun sendTextMessage(
        address: String,
        subId: Int?,
        text: String,
        kind: DataSmsKind,
    ): Boolean {
        sentTexts += text
        return true
    }

    /** Plain-SMS repair parts decoded back to their chunk indices. */
    fun repairPartIndices(): List<Int> = sentTexts.mapNotNull { text ->
        E2eHandshakeSms.parse(text)?.let { ProfileAvatarSubChunkPacket.decode(it) }
    }.map { it.chunkIndex }
}

internal fun senderWith(
    state: E2ePeerState,
    snapshot: OwnProfileRepository.Snapshot,
    recording: RecordingSender,
    clock: AutomaticSignalClock? = null,
): ProfileSender {
    val peers = mockk<E2ePeerRepository>()
    coEvery { peers.state(any()) } returns state
    val own = mockk<OwnProfileRepository>()
    coEvery { own.snapshot() } returns snapshot
    return ProfileSender(recording, peers, own, signalClock = clock)
}

internal class RecordingMmsDispatcher(var succeeds: Boolean = true) : MmsDispatcher {
    val sent = mutableListOf<Pair<String, ByteArray>>()
    override suspend fun sendVoiceMms(
        localMessageId: Long,
        recipients: List<String>,
        audioFile: java.io.File,
        mimeType: String,
        subId: Int?,
        requestDeliveryReport: Boolean,
    ): Outcome<Unit> = Outcome.Failure(AppError.Validation("unused"))

    override suspend fun sendMediaMms(
        localMessageId: Long,
        recipients: List<String>,
        attachments: List<com.relay.sms.domain.mms.MmsAttachment>,
        textBody: String?,
        subId: Int?,
        requestDeliveryReport: Boolean,
    ): Outcome<Unit> = Outcome.Failure(AppError.Validation("unused"))

    override suspend fun sendInvisibleMms(
        recipient: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        subId: Int?,
    ): Outcome<Unit> {
        sent += fileName to bytes
        return if (succeeds) {
            Outcome.Success(Unit)
        } else {
            Outcome.Failure(AppError.Telephony("dispatch failed"))
        }
    }
}

internal fun senderWithMms(
    snapshot: OwnProfileRepository.Snapshot,
    recording: RecordingSender,
    mms: RecordingMmsDispatcher,
    avatarMmsCapable: Boolean,
    avatarSmsFallback: Boolean? = null,
): ProfileSender {
    val peers = mockk<E2ePeerRepository>()
    coEvery { peers.state(any()) } returns E2ePeerState.ENCRYPTED
    coEvery { peers.laterCapabilityFlags(any()) } returns
        E2ePeerRepository.LaterCapabilityFlags(
            groupMediaCapable = false,
            groupMediaAnnounced = false,
            chunkRecoveryCapable = false,
            chunkRecoveryAnnounced = false,
            editDeleteCapable = false,
            editDeleteAnnounced = false,
            avatarMmsCapable = avatarMmsCapable,
        )
    val own = mockk<OwnProfileRepository>()
    coEvery { own.snapshot() } returns snapshot
    val settings = avatarSmsFallback?.let { fallback ->
        mockk<AppSettingsSource>().also { source ->
            coEvery { source.hydratedOrNull() } returns AppSettings(
                encryption = EncryptionSettings(avatarSmsFallback = fallback),
            )
        }
    }
    return ProfileSender(
        recording,
        peers,
        own,
        avatarMmsDispatcher = mms,
        settings = settings,
    ).also { it.chunkPacingMs = 0 }
}
