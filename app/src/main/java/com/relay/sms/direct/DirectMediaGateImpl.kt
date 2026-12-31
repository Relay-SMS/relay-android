/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.relay.sms.core.result.Outcome
import com.relay.sms.data.carrier.EncryptedSmsCounter
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.e2e.DirectMediaGate
import com.relay.sms.domain.mms.chunkedTransferId
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eSendManager
import com.relay.sms.e2e.HdTransferCancelStore
import com.relay.sms.system.carrier.CarrierBlockStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The [DirectMediaGate] implementation: eligibility,
 * the bounded connection attempt, the direct stream, and
 * the exactly-once MMS fallback decision (deferred keys
 * by SMS first, then the caller dispatches the MMS).
 *
 * Eligibility is re-checked at attempt time, not just at
 * prepare time: the connection may have dropped, direct
 * may have been switched off, or a carrier block may have
 * landed between the two. A warm channel is usable even
 * in carrier-safe mode (no SMS is spent); STARTING a
 * connection never happens in carrier-safe mode, a
 * carrier-block cooldown, client mode, or to a blocked
 * peer — those sends keep key SMS + MMS.
 *
 * Sends to one peer serialize: an HD transfer is already
 * sequential, and a sticker racing a photo must not
 * interleave DATA on the channel (the receiver tolerates
 * it, but the ack waits and backpressure read cleaner
 * one op at a time).
 */
@Singleton
class DirectMediaGateImpl @Inject constructor(
    private val settings: SettingsRepository,
    private val peers: E2ePeerRepository,
    private val blockedRepo: BlockedNumberRepository,
    private val carrierBlock: CarrierBlockStore,
    private val directManager: DirectExtrasManager,
    private val sendManager: dagger.Lazy<E2eSendManager>,
    private val providerWriter: DirectMediaProviderWriter,
    private val cancelStore: HdTransferCancelStore,
    private val messageDao: MessageDao,
    private val smsCounter: EncryptedSmsCounter?,
) : DirectMediaGate {

    private val mutexLock = Any()
    private val sendMutexes = mutableMapOf<String, Mutex>()

    private fun mutexFor(address: String): Mutex =
        synchronized(mutexLock) { sendMutexes.getOrPut(address) { Mutex() } }

    override suspend fun isEligible(address: String): Boolean =
        eligible(address, streaming = false)

    override suspend fun isStreamingEligible(address: String): Boolean =
        eligible(address, streaming = true)

    private suspend fun eligible(address: String, streaming: Boolean): Boolean {
        val appSettings = settings.hydratedOrNull() ?: return false
        val capable = runCatching {
            val flags = peers.laterCapabilityFlags(address)
            peers.state(address) == E2ePeerState.ENCRYPTED &&
                flags.directMediaCapable &&
                (!streaming || flags.directMediaStreamV2Capable)
        }.getOrDefault(false)
        val blocked = runCatching { blockedRepo.isBlocked(address) }
            .getOrDefault(false)
        return DirectMediaPolicy.eligible(
            directEnabled = appSettings.encryption.directExtras,
            clientMode = appSettings.mode == DeviceMode.CLIENT,
            peerBlocked = blocked,
            peerDirectMediaCapable = capable,
            connected = directManager.isConnected(address),
            mayStartConnection = !appSettings.sending.carrierSafeMode &&
                !carrierBlock.isSignalBlocked(),
        )
    }

    override suspend fun attempt(
        request: DirectMediaGate.Request,
    ): DirectMediaGate.Outcome = mutexFor(request.address).withLock {
        attemptLocked(request)
    }

    @Suppress("ReturnCount")
    private suspend fun attemptLocked(
        request: DirectMediaGate.Request,
    ): DirectMediaGate.Outcome {
        val transferId = request.plaintext.firstNotNullOfOrNull { spec ->
            chunkedTransferId(spec.displayName ?: spec.file.name)
        }
        var lastCancelCheckMs = 0L
        var lastCancelVerdict = false
        val isCancelled: suspend () -> Boolean = {
            val now = System.currentTimeMillis()
            if (now - lastCancelCheckMs < CANCEL_CHECK_INTERVAL_MS) {
                lastCancelVerdict
            } else {
                lastCancelCheckMs = now
                // Kristin 2026-12-31 — a receiver cancel over
                // direct counts exactly like a local cancel:
                // stop this chunk, tombstone so no next chunk
                // starts, and never fall back to MMS.
                val peerCancelled = transferId != null &&
                    directManager.isPeerTransferCancelled(transferId)
                if (peerCancelled && transferId != null) {
                    cancelStore.cancel(transferId)
                }
                val transferCancelled = peerCancelled ||
                    (transferId != null && cancelStore.isCancelled(transferId))
                lastCancelVerdict = transferCancelled ||
                    messageDao.findById(request.localMessageId) == null
                lastCancelVerdict
            }
        }
        if (isCancelled()) return DirectMediaGate.Outcome.Cancelled

        // Re-check eligibility: a peer that stopped being
        // eligible since prepare falls back with its keys.
        if (!isEligible(request.address)) {
            // Suppressed before any attempt: no failure
            // pill is owed for this fallback.
            return fallback(request, recordFailureNotice = false)
        }
        val connected = directManager.ensureConnectedForMedia(
            request.address,
            request.subId,
            isCancelled,
        )
        when (connected) {
            DirectMediaSendResult.CANCELLED ->
                return DirectMediaGate.Outcome.Cancelled
            DirectMediaSendResult.FALLBACK ->
                return fallback(request, recordFailureNotice = true)
            DirectMediaSendResult.DELIVERED -> Unit
        }
        val parts = request.attachments.mapIndexed { index, attachment ->
            DirectMediaCodec.Part(
                name = attachment.file.name,
                totalBytes = attachment.file.length().toInt(),
                keyPayload = request.keyPayloads.getOrElse(index) {
                    ByteArray(0)
                },
            )
        }
        val result = directManager.sendMediaDirect(
            address = request.address,
            parts = parts,
            partFiles = request.attachments.map { it.file },
            sentAtMs = request.dateMs,
            isCancelled = isCancelled,
        )
        return when (result) {
            DirectMediaSendResult.DELIVERED -> {
                // Direct bolt: peer acked the media insert.
                runCatching { messageDao.markViaDirect(request.localMessageId) }
                    .onFailure { Timber.w(it, "Direct media bolt stamp failed") }
                smsCounter?.recordDirectMediaCarried(
                    parts.sumOf { it.totalBytes.toLong() },
                )
                providerWriter.writeOutgoing(
                    localMessageId = request.localMessageId,
                    recipient = request.address,
                    plaintext = request.plaintext,
                    ciphertext = request.attachments,
                    caption = request.caption,
                )
                DirectMediaGate.Outcome.Delivered
            }
            DirectMediaSendResult.CANCELLED ->
                DirectMediaGate.Outcome.Cancelled
            DirectMediaSendResult.FALLBACK ->
                fallback(request, recordFailureNotice = true)
        }
    }

    override suspend fun attemptWholeFile(
        request: DirectMediaGate.WholeFileRequest,
    ): DirectMediaGate.Outcome = mutexFor(request.address).withLock {
        attemptWholeFileLocked(request)
    }

    /**
     * Whole-file streaming (Kristin, 2026-12-31): no chunks
     * on direct. Fallback sends NO key SMS — the caller
     * restarts chunked MMS, whose slim envelope carries
     * its own key. Past half progress, one whole-stream
     * retry first (BEGIN dedupes a lost-final-ack insert).
     */
    @Suppress("ReturnCount")
    private suspend fun attemptWholeFileLocked(
        request: DirectMediaGate.WholeFileRequest,
    ): DirectMediaGate.Outcome {
        val transferId = request.transferId.lowercase()
        var lastCancelCheckMs = 0L
        var lastCancelVerdict = false
        val isCancelled: suspend () -> Boolean = {
            val now = System.currentTimeMillis()
            if (now - lastCancelCheckMs < CANCEL_CHECK_INTERVAL_MS) {
                lastCancelVerdict
            } else {
                lastCancelCheckMs = now
                val peerCancelled =
                    directManager.isPeerTransferCancelled(transferId)
                if (peerCancelled) cancelStore.cancel(transferId)
                val rowGone = request.localMessageId > 0L &&
                    messageDao.findById(request.localMessageId) == null
                lastCancelVerdict = peerCancelled ||
                    cancelStore.isCancelled(transferId) || rowGone
                lastCancelVerdict
            }
        }
        if (isCancelled()) return DirectMediaGate.Outcome.Cancelled
        if (!isStreamingEligible(request.address)) {
            return DirectMediaGate.Outcome.FallbackToMms
        }
        val sha256 = runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            request.attachment.file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest()
        }.getOrNull() ?: return DirectMediaGate.Outcome.FallbackToMms

        var retried = false
        while (true) {
            when (
                val connected = directManager.ensureConnectedForMedia(
                    request.address,
                    request.subId,
                    isCancelled,
                )
            ) {
                DirectMediaSendResult.CANCELLED ->
                    return DirectMediaGate.Outcome.Cancelled
                DirectMediaSendResult.FALLBACK -> {
                    smsCounter?.recordDirectMediaFallback()
                    directManager.recordPendingMediaFailureNotice(
                        request.address,
                    )
                    return DirectMediaGate.Outcome.FallbackToMms
                }
                DirectMediaSendResult.DELIVERED -> Unit
            }
            val outcome = directManager.sendMediaStreamDirect(
                address = request.address,
                transferId = transferId,
                partName = request.attachment.file.name,
                ciphertextFile = request.attachment.file,
                sha256 = sha256,
                keyPayload = request.keyPayload,
                sentAtMs = request.dateMs,
                isCancelled = isCancelled,
                onProgress = request.onProgress,
            )
            when (outcome.result) {
                DirectMediaSendResult.DELIVERED -> {
                    runCatching {
                        messageDao.markViaDirect(request.localMessageId)
                    }.onFailure {
                        Timber.w(it, "Direct stream bolt stamp failed")
                    }
                    smsCounter?.recordDirectMediaCarried(
                        request.attachment.file.length(),
                    )
                    providerWriter.writeOutgoing(
                        localMessageId = request.localMessageId,
                        recipient = request.address,
                        plaintext = listOf(request.plaintext),
                        ciphertext = listOf(request.attachment),
                        caption = request.caption,
                    )
                    return DirectMediaGate.Outcome.Delivered
                }
                DirectMediaSendResult.CANCELLED ->
                    return DirectMediaGate.Outcome.Cancelled
                DirectMediaSendResult.FALLBACK -> {
                    if (DirectMediaPolicy.shouldRetryStream(
                            outcome.progressFraction,
                            retried,
                        ) && !isCancelled()
                    ) {
                        retried = true
                        continue
                    }
                    smsCounter?.recordDirectMediaFallback()
                    directManager.recordPendingMediaFailureNotice(
                        request.address,
                    )
                    return DirectMediaGate.Outcome.FallbackToMms
                }
            }
        }
    }

    /**
     * The one MMS fallback: deferred keys by SMS first
     * (exactly the pre-direct order), then the caller
     * dispatches the MMS. A refused key SMS fails the row
     * visibly instead of dispatching undecryptable
     * ciphertext — and never plain.
     */
    private suspend fun fallback(
        request: DirectMediaGate.Request,
        recordFailureNotice: Boolean,
    ): DirectMediaGate.Outcome {
        smsCounter?.recordDirectMediaFallback()
        for (payload in request.keyPayloads) {
            if (payload.isEmpty()) continue
            val sent = runCatching {
                sendManager.get().sendMediaKey(
                    request.address,
                    payload,
                    request.dateMs,
                    request.subId,
                )
            }.getOrNull()
            if (sent == null || sent is Outcome.Failure) {
                Timber.w(
                    "Direct media: fallback key SMS refused; " +
                        "media row fails visibly, never plain",
                )
                return DirectMediaGate.Outcome.Failed(
                    "the media key could not be sent",
                )
            }
        }
        // The MMS fallback is now decided and the keys
        // are on their way: only now may the parked
        // media-failure pill record, so it never claims
        // an MMS for media that failed outright above.
        if (recordFailureNotice) {
            directManager.recordPendingMediaFailureNotice(request.address)
        }
        return DirectMediaGate.Outcome.FallbackToMms
    }
}

private const val CANCEL_CHECK_INTERVAL_MS: Long = 250L
