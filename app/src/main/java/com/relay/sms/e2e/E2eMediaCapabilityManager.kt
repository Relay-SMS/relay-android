/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.domain.repository.BlockedNumberRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Capability signaling (round 48 media, round 49 groups, design
 * §2.7 / §13): the "I can do encrypted media / encrypted groups"
 * declaration, and the record of who declared what.
 *
 * The probe/bundle packets have NO spare byte (both are validated
 * magic + version + type + exact length, and old builds drop
 * anything else), so the capability signal could not ride inside
 * the handshake — it is a NEW handshake packet type (`0x03`, see
 * [E2eHandshake]), sent AFTER the session is established, on the
 * SAME channel the handshake used ([HandshakeChannel]). One
 * packet announces BOTH capabilities: the flags byte carries the
 * media bit (bit 0) and the group bit (bit 1) — a round-48 build
 * reads the media bit and ignores the group bit, a round-49
 * build reads both. The announced flags stay separate per
 * capability, so a peer announced in round 48 (media only) still
 * gets the round-49 declaration: the unset group flag re-fires
 * the thread-open trigger.
 *
 * Round 54 — a third announced flag ([E2ePeerRepository.laterCapabilityFlags])
 * for the group-media bit (bit 2): a peer announced in round 49
 * (media + groups) still gets the round-54 declaration, since the
 * unset group-media flag re-fires the thread-open trigger. The
 * same three-flag rule gates the announce-back.
 *
 * Chunk recovery — a fourth announced flag
 * ([E2ePeerRepository.laterCapabilityFlags]) for the
 * missing-chunk-request bit (bit 3): a peer announced before
 * chunk recovery still gets the new declaration, since the
 * unset chunk-recovery flag re-fires the thread-open trigger.
 * The same four-flag rule gates the announce-back. An older
 * build ignores bit 3 (reserved bits are ignored on decode),
 * so declaring to it is harmless — it just never declares back,
 * and no CHUNK_REQUEST payload is ever sent to it.
 *
 * Edit/delete — a fifth announced flag for the edit/delete bit
 * (bit 4): a peer announced before edit/delete still gets the
 * new declaration, since the unset edit/delete flag re-fires
 * the thread-open trigger. The same five-flag rule gates the
 * announce-back. An older build ignores bit 4, so declaring to
 * it is harmless — it just never declares back, and it only
 * ever receives legacy text payloads, never an identified
 * envelope or a mutation.
 *
 * WebRTC extras — flags and flags2 are full, so this
 * capability rides flags3 bit 0 (the byte after flags2), with
 * its own announced flag like every later bit: a peer announced
 * before flags3 existed still gets the declaration carrying
 * it, since the unset flag re-fires the thread-open trigger.
 * An older build ignores flags3 (it is padding to its decoder),
 * so declaring to it is harmless — it just never declares back,
 * and no WebRTC extras signalling is ever sent to it. The
 * bounded re-declare proxy (see [announceIfNeeded]) was this
 * bit, moved here from disappearing.
 *
 * Direct text — flags3 bit 1, with its own announced flag
 * like every later bit: a peer announced before direct text
 * existed still gets the declaration carrying it. An older
 * build ignores the bit, so declaring to it is harmless —
 * it just never declares back, and its 1:1 texts keep the
 * encrypted SMS path.
 *
 * Direct media — flags3 bit 2, same shape: an older build
 * ignores it, never declares back, and its media keeps the
 * key-SMS + MMS path.
 *
 * Direct media stream v2 — flags3 bit 3, same shape: an
 * older build ignores it, never declares back, and its
 * direct media keeps the chunked transfer instead of the
 * whole-file stream. The bounded re-declare proxy is this
 * newest bit now, moved here from direct media.
 *
 * Three send triggers, all best-effort and idempotent (a duplicate
 * declaration is a no-op on receipt — the flag just sets again):
 *
 * 1. **Session establishment** ([announceNow]): the bundle receiver
 *    announces when the bundle lands ([E2eHandshakeHandler]), and
 *    the bundle sender announces when the first pre-key message
 *    arrives ([E2eReceiveManager]) — both sides of a NEW exchange
 *    declare exactly once, on the channel the exchange proved.
 * 2. **Thread open** ([announceIfNeeded]): an already-ENCRYPTED peer
 *    whose session predates round 48 never fires an establishment
 *    event, so opening their thread sends the declaration once
 *    ([E2eProbeManager] — the same funnel as the probe trigger).
 *    The [E2ePeerRepository.isMediaAnnounced] flag makes it
 *    one-shot per peer; a failed send leaves the flag clear, so
 *    the next thread-open retries.
 * 3. **Announce-back** ([onDeclarationReceived]): receiving a
 *    declaration from a peer we have not announced to yet sends
 *    ours back, so capability becomes symmetric as soon as EITHER
 *    side announces — neither side waits for the other to open
 *    the thread first.
 *
 * Channel selection: the peer row records the channel our outbound
 * handshake packets provably used
 * ([E2ePeerRepository.handshakeChannel]) — a bundle arriving on a
 * channel proves our probe reached them on it, and a pre-key
 * message proves our bundle reply did. The declaration goes out
 * on THAT channel. When no channel is recorded (a handshake from
 * before round 48), the declaration goes out on BOTH channels —
 * and BOTH sends happen even if the first is accepted: radio
 * acceptance proves nothing about carrier delivery for data SMS
 * (the partner pair's line accepts the send and drops the segment
 * downstream — that is the whole reason the text channel exists).
 * The flag marks announced when at least one send is accepted.
 *
 * The discovery toggle does NOT gate declarations: the toggle
 * stops DISCOVERING new Relay contacts (probes to strangers), and
 * a declaration goes to an already-ENCRYPTED peer — no discovery
 * is involved, and no segment is spent on anyone we do not already
 * encrypt with. The blocked check DOES apply: a blocked peer gets
 * nothing, like on every other send path.
 *
 * All methods never throw: a diagnostics-grade failure (a dead
 * database, a failing sender) returns `false` instead of breaking
 * the handshake or the thread-open path that called it.
 *
 * Round 57 — declaration traffic is visible in the error log
 * ([E2eFailureRecorder.recordEvent]): a send under
 * `e2e-capability-sent` (with the channel and the address), a
 * blocked-peer refusal under `e2e-capability-blocked` (with the
 * address), and a radio refusal on every attempted channel under
 * `e2e-capability-send-failed` (with the address). A received
 * declaration is recorded ONCE, by [E2eHandshakeHandler] under
 * `e2e-capability-received` (with the address and the flags) —
 * this manager does not record receipt itself, so one incoming
 * packet leaves one entry. The sender also records each accepted
 * send (`e2e-sms-accepted`) and each synchronous refusal (under
 * the kind's failure tag), so a declaration leaves two traces at
 * different layers. The already-announced / not-ENCRYPTED no-ops
 * record nothing: every thread-open on an announced peer would
 * otherwise spam the 10-report rotation.
 */

/**
 * The capability bits one declaration packet carried, as
 * decoded from its flags bytes (see [E2eMediaCapabilityManager]).
 * Grouped so [E2eMediaCapabilityManager.onDeclarationReceived]
 * takes one parameter for the whole declaration instead of
 * one per bit — each new bit is a field here, not a new
 * parameter. Defaults match a bare media declaration: an
 * older build's packet declares media and nothing later.
 */
data class DeclaredCapabilities(
    val mediaCapable: Boolean = true,
    val groupCapable: Boolean = false,
    val groupMediaCapable: Boolean = false,
    val chunkRecoveryCapable: Boolean = false,
    val editDeleteCapable: Boolean = false,
    val mediaDeleteCapable: Boolean = false,
    val avatarMmsCapable: Boolean = false,
    val groupLeaveCapable: Boolean = false,
    val groupRejoinCapable: Boolean = false,
    val transferKeyCapable: Boolean = false,
    val compactMediaKeyCapable: Boolean = false,
    val compactBinaryCapable: Boolean = false,
    val slimTransferCapable: Boolean = false,
    val disappearingCapable: Boolean = false,
    val webrtcExtrasCapable: Boolean = false,
    val directTextCapable: Boolean = false,
    val directMediaCapable: Boolean = false,
    val directMediaStreamV2Capable: Boolean = false,
)

@Singleton
class E2eMediaCapabilityManager @Inject constructor(
    private val peers: E2ePeerRepository,
    private val dataSmsSender: E2eDataSmsSender,
    private val blockedRepo: BlockedNumberRepository,
    private val recorder: E2eFailureRecorder,
) {
    // Bounded re-declare when we are fully announced but the
    // peer never declared direct media stream v2 back (deadlock: both
    // sides announced before the bit existed / declaration or
    // announce-back lost, Kristin 2026-12-22/23 media key
    // still 2 segments, capability 0). At most one accepted
    // re-declare per peer per hour in this process; a refused
    // send does NOT consume the bound (the 7485018d bound was
    // consumed before the send, so one radio refusal — or a
    // thread-open trigger before Diagnostics reset / before
    // the peer updated — sealed the process). The packet asks
    // for an announce-back so symmetry closes in one round.
    private val lastRedeclaredAt = mutableMapOf<String, Long>()

    /**
     * Thread-open trigger: sends our declaration to an ENCRYPTED
     * peer we have not announced to yet. Returns `true` when a
     * declaration went out on this call; `false` when nothing was
     * sent (already announced, not ENCRYPTED, blocked, or the
     * radio refused both channels). A `false` from a refused send
     * is retried on the next thread-open — the announced flags
     * are only set after an accepted send. Round 49: the
     * declaration re-fires when EITHER capability flag is unset —
     * a peer announced in round 48 (media only) still needs the
     * round-49 declaration, which carries the group bit. Round
     * 54: the same rule with THREE flags — a peer announced in
     * round 49 (media + groups) still needs the round-54
     * declaration, which carries the group-media bit. Chunk
     * recovery: the same rule with FOUR flags — a peer
     * announced before chunk recovery still needs the new
     * declaration, which carries the chunk-recovery bit.
     * Edit/delete: the same rule with FIVE flags. Media
     * delete: the same rule with SIX flags (bit 5).
     */
    suspend fun announceIfNeeded(
        address: String,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        return runCatching {
            if (peers.state(address) != E2ePeerState.ENCRYPTED) return@runCatching false
            // The re-declare proxy is the NEWEST bit
            // (direct media stream v2, flags3 bit 3), moved
            // here from direct media: a peer fully announced
            // before this bit existed must still get one
            // declaration carrying it (asking for an
            // announce-back), or neither side ever learns the
            // other can stream media whole over the direct
            // channel. Bounded like before: at most one
            // accepted re-declare per peer per hour in this
            // process, so an old build that never declares
            // flags3 bit 3 costs at most that.
            val peerCapable = peers.laterCapabilityFlags(address).directMediaStreamV2Capable
            if (!isFullyAnnounced(address)) {
                // Ask for announce-back whenever the peer has
                // not declared direct media stream v2: a plain
                // declaration to a fully-announced peer on an
                // older build gets no reply, leaving capable
                // false forever.
                return@runCatching announce(
                    address,
                    subId,
                    now,
                    announceBackRequested = !peerCapable,
                )
            }
            if (peerCapable) return@runCatching false
            val key = address.canonicalPhone()
            val last = lastRedeclaredAt[key]
            if (last != null && now - last < REDECLARE_MIN_INTERVAL_MS) {
                return@runCatching false
            }
            val sent = announce(address, subId, now, announceBackRequested = true)
            if (sent) lastRedeclaredAt[key] = now
            sent
        }.getOrDefault(false)
    }

    /**
     * Establishment trigger: sends our declaration now, whether or
     * not we announced before — a re-establishment (key change,
     * reinstall) re-declares, so a peer that wiped its state
     * re-learns our capability with the new session. Still gated
     * on ENCRYPTED + not blocked: a declaration without a session
     * is meaningless. Returns `true` when a declaration went out.
     */
    suspend fun announceNow(
        address: String,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        return runCatching {
            if (peers.state(address) != E2ePeerState.ENCRYPTED) return@runCatching false
            announce(address, subId, now)
        }.getOrDefault(false)
    }

    /**
     * A declaration arrived from this peer: record the
     * capabilities they declared (media and/or groups, as
     * decoded from the flags byte), and announce back when we
     * have not announced to them yet (the symmetric close — see
     * the class KDoc). Called by [E2eHandshakeHandler] after its
     * blocked check, so no second blocked check happens here;
     * the announce-back re-checks anyway (cheap, and the
     * handler's check is about the inbound packet, this one
     * about the outbound send).
     *
     * The announce-back is gated on ENCRYPTED, like every other
     * declaration: a declaration without a session is
     * meaningless, and the sender cannot be mid-exchange here
     * without one — the bundle side only gains a session when
     * the first encrypted message arrives, and that arrival
     * fires its own announce (see the class KDoc), so a peer
     * that is PROBING now still declares once it is ENCRYPTED.
     * Round 49: the announce-back fires when EITHER announced
     * flag is unset. Round 54: the same rule with THREE flags.
     * Chunk recovery: the same rule with FOUR flags.
     * Edit/delete: the same rule with FIVE flags.
     * Never throws.
     */
    suspend fun onDeclarationReceived(
        address: String,
        subId: Int?,
        now: Long = System.currentTimeMillis(),
        declared: DeclaredCapabilities = DeclaredCapabilities(),
        announceBackRequested: Boolean = false,
        channel: HandshakeChannel? = null,
    ) {
        runCatching {
            // The declaration's own channel is the channel
            // this peer chose for handshake packets: record
            // it when none is proven yet, so the announce-back
            // below goes out once on that channel instead of
            // on BOTH (2026-12-17 +6 handshake: two peers ×
            // both-channel declarations). A recorded channel
            // is never overwritten — a bundle-proven channel
            // outranks a declaration's.
            if (channel != null && peers.handshakeChannel(address) == null) {
                peers.recordHandshakeChannel(address, channel, now)
            }
            // Capable flags are monotonic: a stale declaration
            // from an older build (or a delayed duplicate) must
            // never overwrite a capability the peer already
            // declared — that re-sealed the compact-binary
            // deadlock after it had closed.
            val existing = peers.laterCapabilityFlags(address)
            peers.setMediaCapable(address, declared.mediaCapable || peers.isMediaCapable(address), now)
            peers.setGroupCapable(address, declared.groupCapable || peers.isGroupCapable(address), now)
            peers.setLaterCapabilityFlags(
                address,
                groupMediaCapable = declared.groupMediaCapable || existing.groupMediaCapable,
                chunkRecoveryCapable = declared.chunkRecoveryCapable || existing.chunkRecoveryCapable,
                editDeleteCapable = declared.editDeleteCapable || existing.editDeleteCapable,
                mediaDeleteCapable = declared.mediaDeleteCapable || existing.mediaDeleteCapable,
                avatarMmsCapable = declared.avatarMmsCapable || existing.avatarMmsCapable,
                groupLeaveCapable = declared.groupLeaveCapable || existing.groupLeaveCapable,
                groupRejoinCapable = declared.groupRejoinCapable || existing.groupRejoinCapable,
                transferKeyCapable = declared.transferKeyCapable || existing.transferKeyCapable,
                compactMediaKeyCapable = declared.compactMediaKeyCapable || existing.compactMediaKeyCapable,
                compactBinaryCapable = declared.compactBinaryCapable || existing.compactBinaryCapable,
                slimTransferCapable = declared.slimTransferCapable || existing.slimTransferCapable,
                disappearingCapable = declared.disappearingCapable || existing.disappearingCapable,
                webrtcExtrasCapable = declared.webrtcExtrasCapable || existing.webrtcExtrasCapable,
                directTextCapable = declared.directTextCapable || existing.directTextCapable,
                directMediaCapable = declared.directMediaCapable || existing.directMediaCapable,
                directMediaStreamV2Capable = declared.directMediaStreamV2Capable ||
                    existing.directMediaStreamV2Capable,
                now = now,
            )
            Timber.i(
                "E2E: peer declared capabilities (media=${declared.mediaCapable}, groups=${declared.groupCapable}, " +
                    "groupMedia=${declared.groupMediaCapable}, chunkRecovery=${declared.chunkRecoveryCapable}, " +
                    "editDelete=${declared.editDeleteCapable}, mediaDelete=${declared.mediaDeleteCapable}, " +
                    "avatarMms=${declared.avatarMmsCapable}, groupLeave=${declared.groupLeaveCapable}, " +
                    "groupRejoin=${declared.groupRejoinCapable}, transferKey=${declared.transferKeyCapable}, " +
                    "compactMediaKey=${declared.compactMediaKeyCapable}, " +
                    "compactBinary=${declared.compactBinaryCapable}, " +
                    "slimTransfer=${declared.slimTransferCapable}, " +
                    "disappearing=${declared.disappearingCapable}, " +
                    "webrtcExtras=${declared.webrtcExtrasCapable}, " +
                    "directText=${declared.directTextCapable}, " +
                    "directMedia=${declared.directMediaCapable}, " +
                    "directMediaStreamV2=${declared.directMediaStreamV2Capable})",
            )
            // No receipt event here: [E2eHandshakeHandler] already
            // recorded this packet under `e2e-capability-received`
            // (with the address and the flags) before calling us —
            // one incoming packet, one entry.
            if (peers.state(address) == E2ePeerState.ENCRYPTED &&
                (announceBackRequested || !isFullyAnnounced(address))
            ) {
                announce(address, subId, now)
            }
        }.onFailure { Timber.w(it, "E2E: capability declaration handling failed") }
    }

    /**
     * Whether every capability flag was already announced to
     * this peer — media, groups, group media, chunk recovery
     * and edit/delete. Any unset flag re-fires the declaration:
     * a peer
     * announced before a later bit existed still needs the
     * packet that carries it.
     */
    private suspend fun isFullyAnnounced(address: String): Boolean {
        if (!peers.isMediaAnnounced(address) || !peers.isGroupAnnounced(address)) return false
        val later = peers.laterCapabilityFlags(address)
        return later.groupMediaAnnounced && later.chunkRecoveryAnnounced &&
            later.editDeleteAnnounced && later.mediaDeleteAnnounced &&
            later.avatarMmsAnnounced && later.groupLeaveAnnounced &&
            later.groupRejoinAnnounced && later.transferKeyAnnounced &&
            later.compactMediaKeyAnnounced && later.compactBinaryAnnounced &&
            later.slimTransferAnnounced && later.disappearingAnnounced &&
            later.webrtcExtrasAnnounced && later.directTextAnnounced &&
            later.directMediaAnnounced && later.directMediaStreamV2Announced
    }

    /**
     * Sends one declaration on the peer's proven channel (or both
     * channels when none is recorded — see the class KDoc) and
     * marks the peer announced (every capability flag — one
     * packet announces them all, flags3 included) only when at
     * least one send was accepted: a refused send leaves every
     * announced flag clear for the next trigger.
     * Returns `true` when at least one send went out. Blocked
     * peers get nothing.
     */
    private suspend fun announce(
        address: String,
        subId: Int?,
        now: Long,
        announceBackRequested: Boolean = false,
    ): Boolean {
        if (runCatching { blockedRepo.isBlocked(address) }.getOrDefault(false)) {
            recorder.recordEvent(
                CAPABILITY_BLOCKED_TAG,
                "Capability declaration refused for $address: number is blocked.",
            )
            return false
        }
        val packet = E2eHandshake.encodeCapabilityDeclaration(announceBackRequested)
        // Which channels accepted the declaration, for the log
        // line: the no-proven-channel branch attempts BOTH, so
        // both names can appear even when only one was accepted.
        val acceptedChannels = mutableListOf<String>()
        val sent = when (peers.handshakeChannel(address)) {
            HandshakeChannel.DATA_SMS -> sendData(address, subId, packet).also {
                if (it) acceptedChannels += HandshakeChannel.DATA_SMS.name
            }
            HandshakeChannel.TEXT_SMS -> sendText(address, subId, packet).also {
                if (it) acceptedChannels += HandshakeChannel.TEXT_SMS.name
            }
            // No proven channel (a pre-round-48 handshake): both
            // channels, unconditionally — a data send the radio
            // accepts may still be dropped downstream, so the
            // text send is not skipped when the data send is
            // accepted. Announced when either is accepted.
            null -> {
                val dataSent = sendData(address, subId, packet)
                val textSent = sendText(address, subId, packet)
                if (dataSent) acceptedChannels += HandshakeChannel.DATA_SMS.name
                if (textSent) acceptedChannels += HandshakeChannel.TEXT_SMS.name
                dataSent || textSent
            }
        }
        if (sent) {
            peers.setMediaAnnounced(address, true, now)
            peers.setGroupAnnounced(address, true, now)
            peers.setLaterCapabilityFlags(
                address,
                groupMediaAnnounced = true,
                chunkRecoveryAnnounced = true,
                editDeleteAnnounced = true,
                mediaDeleteAnnounced = true,
                avatarMmsAnnounced = true,
                groupLeaveAnnounced = true,
                groupRejoinAnnounced = true,
                transferKeyAnnounced = true,
                compactMediaKeyAnnounced = true,
                compactBinaryAnnounced = true,
                slimTransferAnnounced = true,
                disappearingAnnounced = true,
                webrtcExtrasAnnounced = true,
                directTextAnnounced = true,
                directMediaAnnounced = true,
                directMediaStreamV2Announced = true,
                now = now,
            )
            Timber.i("E2E: capability declaration sent")
            recorder.recordEvent(
                CAPABILITY_SENT_TAG,
                "Capability declaration sent to $address " +
                    "(channel=${acceptedChannels.joinToString("+")}).",
            )
        } else {
            recorder.recordEvent(
                CAPABILITY_SEND_FAILED_TAG,
                "Capability declaration refused by radio for $address " +
                    "on every attempted channel.",
            )
        }
        return sent
    }

    private companion object {
        /** Minimum spacing between accepted direct-media-stream-v2 re-declares per peer. */
        const val REDECLARE_MIN_INTERVAL_MS = 60L * 60L * 1000L

        /** Error-log tag for a sent capability declaration. */
        const val CAPABILITY_SENT_TAG = "e2e-capability-sent"

        /** Error-log tag for a blocked-peer declaration refusal. */
        const val CAPABILITY_BLOCKED_TAG = "e2e-capability-blocked"

        /** Error-log tag for a radio-refused declaration (all channels). */
        const val CAPABILITY_SEND_FAILED_TAG = "e2e-capability-send-failed"
    }

    private fun sendData(address: String, subId: Int?, packet: ByteArray): Boolean =
        dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = packet,
            kind = DataSmsKind.CAPABILITY,
        )

    private fun sendText(address: String, subId: Int?, packet: ByteArray): Boolean =
        dataSmsSender.sendTextMessage(
            address = address,
            subId = subId,
            text = E2eHandshakeSms.encode(packet),
            kind = DataSmsKind.CAPABILITY,
        )
}
