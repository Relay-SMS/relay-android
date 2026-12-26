/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The media-key request / recovery pair (round 67 for 1:1,
 * extended to group sends in round 72), the mirror of the
 * group sender-key request
 * ([E2eGroupSessionManager.requestSenderKey] /
 * `onKeyRequestReceived`).
 *
 * The problem: the media key travels as a separate E2E data SMS
 * and the MMS part via the carrier, linked only by file id. When
 * the key SMS is lost in transit — or arrives but fails to
 * decrypt (a stale session after a reinstall) — the receiver has
 * a ciphertext part and no key, and 1:1 had no recovery: the
 * re-probe re-establishes the session but never re-sends the key,
 * so the image stuck on "Waiting to decrypt…" until the 24-hour
 * prune. The sender keeps the plaintext file, but it did NOT
 * retain the key (prepare generated, sent, discarded), and
 * re-encrypting would mint a new id that does not match the part
 * already on the receiver.
 *
 * The two halves:
 * - **Requester** ([requestMediaKey]): the receiver asks the
 *   sender to re-send the key for one file id, as a
 *   MEDIA_KEY_REQUEST control message. Triggered when a pending
 *   part is first rendered — opening a thread that contains one,
 *   or a part arriving while the thread is open (see
 *   [com.relay.sms.ui.screens.thread.EncryptedMediaBubble]) —
 *   and, since round 71, when the MMS lands at ingest (see
 *   [com.relay.sms.system.receiver.TraitementMmsRecu]), so a
 *   part that arrives while the thread is closed is already
 *   unlocked when the thread opens.
 *   Rate-limited to one request per (sender, file) per hour, in
 *   memory, like the group request: a part that stays keyless
 *   must not spam the sender on every thread open. Skipped when
 *   the key is already stored (it may have landed between the
 *   render and the request).
 * - **Responder** ([onMediaKeyRequestReceived]): the sender
 *   looks the retained key up by file id
 *   ([E2eMediaKeyStore.get] — retained at send time by
 *   [E2eMediaGateImpl] for 1:1 sends, by
 *   [E2eGroupSessionManager] for group sends since round 72)
 *   and re-sends the SAME key (same id) via
 *   [E2eSendManager.sendMediaKey]. An unknown file id — we never
 *   sent that file — or a malformed request is ignored silently.
 *   Rate-limited the same way (one re-send per (requester, file)
 *   per hour, in memory): the requester already limits itself,
 *   so this is the backstop against a buggy or hostile peer.
 *   Fire-and-forget — a failed re-send just means the part stays
 *   pending until the next request. A group member asks the same
 *   way (the request names the file id, not the group — fired at
 *   MMS ingest and on thread render for group parts exactly as
 *   for 1:1), and the answer is the same 1:1 MEDIA_KEY: the
 *   receiver stores it by file id whatever path the key took.
 *
 * Both sides are best-effort and never throw: a recovery trigger
 * must not crash the thread render or the fragment path.
 */
@Singleton
class E2eMediaKeyRequester @Inject constructor(
    private val sendManager: E2eSendManager,
    private val mediaKeys: E2eMediaKeyStore,
    // Carrier-safe pauses automatic key requests/re-sends.
    // Nullable for hand-built tests; Hilt provides both.
    private val settings: com.relay.sms.domain.settings.AppSettingsSource? = null,
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
    // Compact-key capability of the requester (nullable for tests).
    private val peers: E2ePeerRepository? = null,
    // 2026-12-15 — while another app is the default SMS app, a
    // key request is futile automatic traffic: the answer lands
    // in the other app and Relay never sees it live (the
    // missed-encrypted repair feeds it on regain instead).
    // Nullable for hand-built tests; Hilt provides it.
    private val defaultSmsAppChecker:
    com.relay.sms.domain.sender.DefaultSmsAppChecker? = null,
    // Persisted automatic-signal clocks (2026-12-17 unlock
    // +8): the hourly request/re-send limits must survive a
    // process restart, or every unlock re-asks. Nullable
    // for hand-built tests (in-memory clock).
    signalClock: AutomaticSignalClock? = null,
) {

    private val clock: AutomaticSignalClock =
        signalClock ?: AutomaticSignalClock(null as java.io.File?)

    private suspend fun carrierPaused(): Boolean =
        carrierBlockStore?.isAutomaticBlocked() == true ||
            settings?.hydratedOrNull()?.sending?.carrierSafeMode == true

    // Persisted request clocks in [clock]: "media-key-req:
    // <sender>:<file>" and "media-key-resend:<requester>:
    // <file>". Requester-side and responder-side limits, each
    // one per hour — the group pair's shape (see
    // GroupKeyRequestClock). Persisted since 2026-12-17: the
    // in-memory version re-armed on every process restart, so
    // each unlock could re-ask and draw a key re-send.

    /**
     * Asks [address] to re-send the media key for [fileId].
     * Silent when rate-limited (a request went out for this
     * (sender, file) within the hour) or when the key has
     * arrived since the caller checked.
     */
    suspend fun requestMediaKey(address: String, fileId: String, subId: Int?, now: Long = System.currentTimeMillis()) {
        runCatching {
            if (carrierPaused()) return
            // Non-default: do not send, and do not burn the hourly
            // clock — the first render after Relay regains the
            // role must ask immediately if the repair did not
            // already recover the key from the provider.
            if (defaultSmsAppChecker?.isDefault() == false) return
            val sender = address.canonicalPhone()
            if (isRateLimited("media-key-req", sender, fileId, now)) return
            if (mediaKeys.get(fileId) != null) return
            markRequested("media-key-req", sender, fileId, now)
            sendManager.sendMediaKeyRequest(
                sender,
                E2eMediaKeyRequestMessage.encode(fileId),
                now,
                subId,
            )
        }.onFailure { Timber.w(it, "E2E: media key request failed") }
    }

    /**
     * Handles a received media-key request (payload type `0x09`,
     * after Olm decryption): re-sends our retained key for the
     * requested file to the requester. Silent unless every check
     * passes — an unknown file id, a malformed request, or a
     * re-send inside the hourly window is ignored.
     */
    suspend fun onMediaKeyRequestReceived(
        address: String,
        plaintext: String,
        subId: Int?,
        now: Long,
    ) {
        runCatching {
            if (carrierPaused()) return
            val fileId = E2eMediaKeyRequestMessage.decode(plaintext) ?: return
            val requester = address.canonicalPhone()
            if (isRateLimited("media-key-resend", requester, fileId, now)) return
            val key = mediaKeys.get(fileId) ?: return
            markRequested("media-key-resend", requester, fileId, now)
            val flags = runCatching {
                peers?.laterCapabilityFlags(requester)
            }.getOrNull()
            val payload = transferEnvelopePayload(
                key,
                compactBinary = flags?.compactBinaryCapable == true,
                slimTransfer = flags?.slimTransferCapable == true,
            )
                ?: singleKeyPayload(key, flags)
            // A short (16-byte) key only rides the v9 binary
            // form; if the requester never declared bit 6 there
            // is no decodable form to re-send — send nothing
            // rather than a key message they cannot read.
            if (payload != null) {
                sendManager.sendMediaKey(requester, payload, now, subId)
            }
        }.onFailure { Timber.w(it, "E2E: media key re-send failed") }
    }

    /**
     * The single-file key form for [flags]: v9/v4 binary for
     * binary peers, compact JSON for bit-2 peers, verbose JSON
     * otherwise. A short key has no JSON form (both JSON
     * decoders require 32 bytes), so it re-sends only to a
     * bit-6 peer; null otherwise.
     */
    private fun singleKeyPayload(
        key: E2eMediaKeyMessage.MediaKey,
        flags: E2ePeerRepository.LaterCapabilityFlags?,
    ): ByteArray? = when {
        key.key.size == E2eMediaKeyMessage.SHORT_KEY_BYTES ->
            if (flags?.slimTransferCapable == true) {
                E2eMediaKeyMessage.encodeBinary(key)
            } else {
                null
            }
        flags?.compactBinaryCapable == true ->
            E2eMediaKeyMessage.encodeBinary(key)
                ?: E2eMediaKeyMessage.encodeCompact(key).toByteArray(Charsets.UTF_8)
        flags?.compactMediaKeyCapable == true ->
            E2eMediaKeyMessage.encodeCompact(key).toByteArray(Charsets.UTF_8)
        else -> E2eMediaKeyMessage.encode(key).toByteArray(Charsets.UTF_8)
    }

    /**
     * Rebuilds the one transfer envelope from the retained
     * leader row — binary (v6) for a compact-binary requester,
     * the JSON envelope otherwise.
     */
    private suspend fun transferEnvelopePayload(
        key: E2eMediaKeyMessage.MediaKey,
        compactBinary: Boolean,
        slimTransfer: Boolean = false,
    ): ByteArray? {
        val transferId = key.transferId
        val leader = transferId?.let { mediaKeys.transferLeader(it) }
        val master = leader?.transferMaster
        val total = leader?.chunkTotal
        val leaderName = if (leader != null && total != null) {
            leader.fileName?.let { E2eMediaKeyMessage.chunkName(it, 1, total) }
        } else {
            null
        }
        val complete = transferId != null && leader != null && master != null
        val named = total != null && leaderName != null
        return if (complete && named) {
            val envelope = E2eMediaKeyMessage.TransferKey(
                transferId = E2eMediaKeyMessage.wireTransferId(transferId),
                master = master,
                total = total,
                mime = leader.mime,
                leaderName = leaderName,
                chunkBytes = com.relay.sms.data.stickers.STICKER_PACK_CHUNK_BYTES,
                captionB64 = leader.captionB64,
                // No thumb re-send: it costs ~10 SMS fragments
                // (see E2eMediaFilePreparer); the key is what
                // recovery needs.
                thumbB64 = null,
                messageId = leader.messageId,
            )
            // A 16-byte slim master only rides slim; the
            // v6/JSON forms require 32 bytes, so a slim
            // envelope that cannot re-encode returns null
            // and the caller falls back to the single key.
            val json = if (master.size == E2eMediaKeyMessage.KEY_BYTES) {
                E2eMediaKeyMessage.encodeTransfer(envelope)
                    .toByteArray(Charsets.UTF_8)
            } else {
                null
            }
            if (slimTransfer) {
                E2eMediaKeyMessage.encodeTransferSlim(envelope)
                    ?: E2eMediaKeyMessage.encodeTransferBinary(envelope)
                    ?: json
            } else if (compactBinary) {
                E2eMediaKeyMessage.encodeTransferBinary(envelope) ?: json
            } else {
                json
            }
        } else {
            null
        }
    }

    private fun isRateLimited(
        prefix: String,
        address: String,
        fileId: String,
        now: Long,
    ): Boolean {
        val entry = clock.get("$prefix:$address:$fileId") ?: return false
        // Finite cap (2026-12-17): hourly forever meant a
        // permanently keyless part could spend a request (and
        // draw a re-send) every hour indefinitely.
        return entry.count >= MAX_KEY_REQUESTS ||
            now - entry.atMs < KEY_REQUEST_INTERVAL_MS
    }

    private fun markRequested(
        prefix: String,
        address: String,
        fileId: String,
        now: Long,
    ) {
        val key = "$prefix:$address:$fileId"
        val count = (clock.get(key)?.count ?: 0) + 1
        clock.put(key, AutomaticSignalClock.Entry(now, count = count))
    }

    companion object {
        /** Requester- and responder-side limit: one per (peer, file) per hour. */
        const val KEY_REQUEST_INTERVAL_MS: Long = 3_600_000L

        /** Requests/re-sends per (peer, file), ever. */
        const val MAX_KEY_REQUESTS: Int = 6
    }
}
