/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import com.relay.sms.core.result.Outcome
import com.relay.sms.diagnostics.ThreadOpenDiagnostics
import com.relay.sms.direct.DirectMediaCodec
import com.relay.sms.domain.e2e.DirectMediaGate
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.e2e.MediaFileInput
import com.relay.sms.domain.mms.MmsAttachment
import com.relay.sms.domain.mms.chunkedTransferMessageId
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import com.relay.sms.data.local.db.entity.E2ePeerState as StoredPeerState
/**
 * The [E2eMediaGate] implementation (round 48, design §3): decide +
 * encrypt + key-send for one 1:1 MMS, ahead of the PDU build.
 *
 * - **Decide:** ENCRYPTED + media-capable → encrypt; anything else →
 *   plain. A state-read failure fails OPEN to Plain (the mirror write
 *   that follows would fail on the same broken database anyway — the
 *   same rule as [E2eSendManager.decideSend]). A non-ENCRYPTED peer
 *   also triggers a fire-and-forget probe, like the SMS send path:
 *   the key exchange starts now, so the NEXT media send can encrypt.
 * - **Encrypt:** one fresh random 32-byte AES-256-GCM key per file,
 *   via [E2eMediaFilePreparer] (the notes attachment envelope —
 *   `[version:1][iv:12][ciphertext+tag]`, 29 bytes overhead, no new
 *   crypto). The ciphertext lands in a temp file under the app's
 *   private cache (`cacheDir/media_encrypted/`, inside the
 *   system-writeback sandbox), named `relay-media-<id>.bin`
 *   with MIME `application/octet-stream` — the id is the only link
 *   to the key message, so the two must agree exactly.
 * - **Key messages FIRST:** one MEDIA_KEY message per file, over
 *   the encrypted text channel ([E2eSendManager.sendMediaKey]),
 *   sent BEFORE the caller dispatches the MMS — the receiver may
 *   need the key before the part lands, and a key that goes out
 *   after its part is a race. Only after every key is accepted
 *   does the caller dispatch the parts.
 * - **Caption (round 69):** the message's text caption is
 *   encrypted with the FIRST file's key and carried in that
 *   file's key message ([E2eMediaKeyMessage.encryptCaption]) —
 *   the caller omits it from the MMS text part, so no plaintext
 *   caption ever goes on the wire. A caption over
 *   [E2eMediaKeyMessage.MAX_CAPTION_BYTES] UTF-8 bytes refuses
 *   the send visibly, never a plain fallback.
 * - **Retention (round 67):** each key is retained after its key
 *   message is accepted ([E2eMediaKeyStore.storeSent]) so a later
 *   MEDIA_KEY_REQUEST from the receiver can be answered with the
 *   SAME key (same id — see [E2eMediaKeyRequester]). A key whose
 *   message was refused is never retained (the send falls back
 *   to plain, so no encrypted part exists to ask about), and a
 *   key retained for a send that later fails to dispatch is an
 *   orphan the 24-hour prune drops.
 * - **Cap:** the CIPHERTEXT total must fit the caller's cap (the
 *   use case's 300 KB — the envelope adds 29 bytes per file, so
 *   the check runs on the encrypted sizes). Over the cap, the
 *   send is REFUSED loudly — never silently dispatched plain.
 * - **Never silently fail:** any encryption or key-send failure
 *   falls back to plain MMS ([E2eMediaGate.PrepareResult.FallbackToPlain])
 *   and records it in the error log (`e2e-media-fallback`) —
 *   the send is never dropped, and the fallback is never silent.
 *
 * Round 54 — the capability fix (design §8.4): the `!capable`
 * branch now re-declares our capability ([E2eMediaCapabilityManager.announceIfNeeded])
 * before returning Plain, mirroring the probe in the `!ENCRYPTED`
 * branch above it. The current send stays plain (never block the
 * user on a first media send); the peer's announce-back on
 * receipt makes the NEXT media send encrypt. This closes the
 * bundle-sender deferral hole, where a peer's declaration could
 * lag the text session and media went out plain with no log.
 *
 * Temp-file ownership: the caller deletes the returned ciphertext
 * files after dispatch (the PDU builder reads the bytes eagerly,
 * so the files are dead the moment the dispatcher returns). This
 * class deletes its own temp files on every failure path, and
 * prunes stale ones (older than 24h — a process death between
 * prepare and delete) on the next prepare.
 */
@Singleton
class E2eMediaGateImpl @Inject constructor(
    private val peers: E2ePeerRepository,
    private val sendManager: E2eSendManager,
    private val probeManager: E2eProbeManager,
    private val preparer: E2eMediaFilePreparer,
    private val mediaCapability: E2eMediaCapabilityManager,
    private val failureRecorder: E2eFailureRecorder,
    // Round 67 — the sent-key store (retention for the
    // MEDIA_KEY_REQUEST recovery: a key is kept after its key
    // message is accepted, so the receiver can ask for it back
    // by file id).
    private val mediaKeys: E2eMediaKeyStore,
    private val smsCounter: com.relay.sms.data.carrier.EncryptedSmsCounter? = null,
    @ApplicationContext private val context: Context? = null,
    // Direct media (flags3 bit 2): when the peer is
    // eligible, the key SMS is deferred and the key
    // payloads ride the direct BEGIN header instead; the
    // direct gate sends them by SMS only on MMS fallback.
    // Lazy + nullable so hand-built tests keep the
    // key-SMS-first path.
    private val directGate: dagger.Lazy<DirectMediaGate>? = null,
) : E2eMediaGate {

    private fun diag(message: String) {
        context?.let { ThreadOpenDiagnostics(it).append(message) }
    }

    override suspend fun prepareMediaSend(
        address: String,
        files: List<MediaFileInput>,
        maxTotalBytes: Long,
        date: Long,
        subId: Int?,
        caption: String?,
        messageId: String?,
    ): E2eMediaGate.PrepareResult {
        if (files.isEmpty()) return E2eMediaGate.PrepareResult.Plain
        val state = runCatching { peers.state(address) }.getOrNull()
        val capable = state == StoredPeerState.ENCRYPTED &&
            runCatching { peers.isMediaCapable(address) }.getOrDefault(false)
        return when {
            state == null -> E2eMediaGate.PrepareResult.Plain
            state != StoredPeerState.ENCRYPTED -> {
                // Like the SMS send path: a 1:1 send to a peer that
                // is not ENCRYPTED yet starts the key exchange in
                // the background, so the next media send can
                // encrypt.
                probeManager.probeForSend(address, subId)
                E2eMediaGate.PrepareResult.Plain
            }
            !capable -> {
                // Round 54 — the media send itself is a
                // capability-declaration trigger (design §8.4):
                // re-declare OUR capability now, mirroring the
                // probe in the !ENCRYPTED branch above. The peer's
                // announce-back on receipt sends THEIR declaration
                // back, so the NEXT media send encrypts. The
                // current send stays plain — never block the user
                // on a first media send.
                runCatching { mediaCapability.announceIfNeeded(address, subId) }
                E2eMediaGate.PrepareResult.Plain
            }
            else -> {
                // Capability bits added after this peer was last
                // announced (compact binary, Kristin 2026-12-22:
                // media key costing 2 segments on current peers)
                // never re-declared on an existing session, so the
                // peer never declared back and every media key
                // stayed on the 2-segment form. Re-declare once
                // here; the announce-back lands before the next
                // media send, whose key then fits one segment.
                val announced = runCatching {
                    mediaCapability.announceIfNeeded(address, subId)
                }.isSuccess
                diag(
                    "media-send gate encrypted files=${files.size} " +
                        "capabilityAnnounceOk=$announced",
                )
                encryptAll(address, files, maxTotalBytes, date, subId, caption, messageId)
            }
        }
    }

    private suspend fun encryptAll(
        address: String,
        files: List<MediaFileInput>,
        maxTotalBytes: Long,
        date: Long,
        subId: Int?,
        caption: String?,
        messageId: String?,
    ): E2eMediaGate.PrepareResult {
        // Media delete-for-everyone — the stable UUID always
        // rides the key messages and stamps our row, whether or
        // not the peer has declared bit 5 yet. Gating the mint
        // on the declaration stranded media sent while the
        // declaration was still in flight (or lost) on
        // delete-for-me forever, even after both sides updated
        // (Kristin 2026-12-08, E2E sticker). A peer that can
        // store the UUID does; an older build ignores the
        // unknown field, and the mutation manager still
        // re-checks bit 5 at delete time before dispatching.
        // A chunked transfer derives its shared UUID from the
        // transfer id so every chunk row carries the same one;
        // a retry reuses the caller's; anything else mints
        // fresh.
        val mediaMessageId = files.firstNotNullOfOrNull {
            chunkedTransferMessageId(it.file.name)
        } ?: messageId ?: java.util.UUID.randomUUID().toString()
        // Round 69 — a caption too long to ride the key message
        // (99 fragments × 106 bytes) refuses the send visibly:
        // it must never fall back to plain, which would leak
        // the caption (and the media) in the clear.
        val captionBytes = caption?.toByteArray(Charsets.UTF_8)?.size ?: 0
        if (captionBytes > E2eMediaKeyMessage.MAX_CAPTION_BYTES) {
            return E2eMediaGate.PrepareResult.Refuse(
                "caption too long to encrypt ($captionBytes bytes)",
            )
        }
        preparer.pruneStaleCiphertext()
        val dir = preparer.cipherDir()
        val prepared = mutableListOf<PreparedMediaFile>()
        return try {
            for ((index, input) in files.withIndex()) {
                // Round 69 — the caption belongs to the message,
                // not to a file: only the first file's key
                // message carries it.
                val fileCaption = if (index == 0) caption else null
                val peerFlags = runCatching { peers.laterCapabilityFlags(address) }.getOrNull()
                val chunk = parseTransferChunk(input.file.name)
                val transfer = mediaKeys.transferContext(
                    chunk,
                    peerFlags?.transferKeyCapable == true,
                    scope = address,
                    slim = peerFlags?.slimTransferCapable == true && chunk != null &&
                        slimTransferEligible(
                            chunk.transferId,
                            chunk.total,
                            input.mimeType,
                            E2eMediaKeyMessage.chunkName(input.file.name, 1, chunk.total),
                            caption,
                        ),
                )
                when (
                    val one = preparer.prepareOne(
                        input,
                        dir,
                        fileCaption,
                        mediaMessageId,
                        transfer,
                        compactKey = peerFlags?.compactMediaKeyCapable == true,
                        compactBinary = peerFlags?.compactBinaryCapable == true,
                        slimTransfer = peerFlags?.slimTransferCapable == true,
                    )
                ) {
                    is E2eMediaFilePreparer.PrepareOneResult.Ok -> prepared += one.file
                    is E2eMediaFilePreparer.PrepareOneResult.Failed -> return fallback(prepared, one.reason)
                }
            }
            // The cap runs on the CIPHERTEXT total (the envelope
            // adds 29 bytes per file) — and BEFORE any key message
            // goes out, so a refused send leaves no orphan keys.
            val total = prepared.sumOf { it.file.length() }
            if (total > maxTotalBytes) {
                preparer.deleteAll(prepared)
                return E2eMediaGate.PrepareResult.Refuse(
                    "encrypted attachments exceed the MMS size cap ($total bytes)",
                )
            }
            // Keys FIRST: every key message accepted before the
            // caller dispatches any part. A refused key is a
            // value, not an early return (Detekt ReturnCount):
            // the loop records the failure and the `if` below
            // yields the fallback as the `try` value.
            // Direct media: an eligible peer (flags3 bit 2,
            // direct on, hub, unblocked, warm or allowed to
            // start) defers the key SMS — the payloads ride
            // the direct header, and a direct-delivered media
            // spends no key segment. Oversize ops keep the
            // key-SMS path (the codec caps are defensive;
            // a legit MMS unit is far under them).
            val deferKeys = directGate != null &&
                prepared.all {
                    it.keyPayload.size <=
                        DirectMediaCodec.MAX_KEY_PAYLOAD_BYTES
                } &&
                runCatching {
                    val gate = directGate?.get()
                    val chunkedOp = prepared.size <=
                        DirectMediaCodec.MAX_PARTS &&
                        total <= DirectMediaCodec.MAX_TOTAL_BYTES &&
                        prepared.all {
                            it.file.length() <=
                                DirectMediaCodec.MAX_PART_BYTES
                        } &&
                        gate?.isEligible(address) == true
                    // Whole-file streaming (Kristin,
                    // 2026-12-31): a single file over the v1
                    // op caps defers its one key payload into
                    // the BEGIN v2 header instead of an SMS.
                    val wholeFile = prepared.size == 1 &&
                        total <= DirectMediaCodec.MAX_STREAM_BYTES &&
                        gate?.isStreamingEligible(address) == true
                    chunkedOp || wholeFile
                }.getOrDefault(false)
            var keyFailure: String? = null
            for (item in prepared) {
                if (deferKeys) {
                    // Retain for key-request recovery exactly
                    // as an accepted key message would.
                    mediaKeys.storeSent(item.key)
                    continue
                }
                if (keyFailure == null) {
                    // Empty keyPayload = suppressed chunk of a transfer
                    // whose one envelope another chunk carries.
                    val sent = if (item.keyPayload.isEmpty()) {
                        Outcome.Success(Unit)
                    } else {
                        sendManager.sendMediaKey(address, item.keyPayload, date, subId)
                    }
                    diag(
                        "media-send key bytes=${item.keyPayload.size} " +
                            "accepted=${sent !is Outcome.Failure}",
                    )
                    if (sent is Outcome.Failure) {
                        keyFailure = "the media key could not be sent"
                    } else {
                        // Round 67 — retain the key we just sent, so a
                        // later MEDIA_KEY_REQUEST for this file can be
                        // answered with the SAME key (same id). Only
                        // after the key message was accepted: a refused
                        // key means a plain fallback, and no encrypted
                        // part exists to ask about.
                        mediaKeys.storeSent(item.key)
                    }
                }
            }
            if (keyFailure != null) {
                fallback(prepared, keyFailure)
            } else {
                prepared.forEach { item ->
                    smsCounter?.recordEncryptedMedia(
                        when {
                            item.key.fileName?.startsWith("sticker-", true) == true ->
                                com.relay.sms.data.carrier.EncryptedMediaKind.STICKER
                            item.key.mime == "image/gif" ->
                                com.relay.sms.data.carrier.EncryptedMediaKind.GIF
                            item.key.mime.startsWith("image/") ->
                                com.relay.sms.data.carrier.EncryptedMediaKind.IMAGE
                            item.key.mime.startsWith("video/") ->
                                com.relay.sms.data.carrier.EncryptedMediaKind.VIDEO
                            else -> com.relay.sms.data.carrier.EncryptedMediaKind.OTHER
                        },
                    )
                }
                E2eMediaGate.PrepareResult.Encrypted(
                    messageId = mediaMessageId,
                    attachments = prepared.map {
                        MmsAttachment(
                            file = it.file,
                            mimeType = E2eMediaKeyMessage.MEDIA_PART_MIME,
                            kind = MmsAttachment.Kind.OTHER,
                        )
                    },
                    directKeyPayloads = if (deferKeys) {
                        prepared.map { it.keyPayload }
                    } else {
                        null
                    },
                )
            }
        } catch (ce: CancellationException) {
            prepared.forEach { mediaKeys.releaseTransferClaim(it.key.transferId) }
            preparer.deleteAll(prepared)
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "E2E: unexpected media encryption failure")
            fallback(prepared, "unexpected media encryption failure")
        }
    }

    /**
     * Fall back to plain MMS: delete the temp files staged so far,
     * record the failure in the error log (fixed message — no
     * addresses, no filenames), and tell the caller to dispatch
     * the originals plain. Never throws.
     */
    private fun fallback(prepared: List<PreparedMediaFile>, reason: String): E2eMediaGate.PrepareResult {
        prepared.forEach { mediaKeys.releaseTransferClaim(it.key.transferId) }
        preparer.deleteAll(prepared)
        failureRecorder.recordEvent(
            MEDIA_FALLBACK_TAG,
            "Encrypted media failed ($reason); sent plain instead.",
        )
        return E2eMediaGate.PrepareResult.FallbackToPlain
    }

    companion object {
        /** Error-log tag for plain fallbacks (round 48). */
        const val MEDIA_FALLBACK_TAG = "e2e-media-fallback"
    }
}
