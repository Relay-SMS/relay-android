/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.profile.OwnProfileRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 74 — profile sync (Relay-to-Relay, data SMS): the send
 * side. One [ProfilePacket] (type `0x0F` — the display name,
 * the write time, and the avatar hash) as a data SMS on the
 * handshake port, via the same sender the probes use —
 * invisible, never stored, no new permission. When the sender
 * has an avatar thumbnail, its chunks follow
 * ([ProfileAvatarChunkPacket], type `0x10` — one data SMS per
 * chunk, at most ~30 for a 96 px thumbnail).
 *
 * Gate: ENCRYPTED peers only. A profile is personal data, and
 * a peer that has not proven to run Relay (no session) gets
 * nothing — unlike the group name, which syncs to plain
 * groups too. Plain (non-encrypted) peers are SKIPPED, not
 * sent to: the channel supports it (a data SMS to any number
 * is invisible either way), but sending a name in the clear
 * to a phone that never proved to run Relay spends a segment
 * to tell a stranger our display name, and the avatar chunks
 * would spend ~30. The name and avatar reach a plain peer
 * only after the handshake completes and they become
 * ENCRYPTED — the next profile push (or their boot answer)
 * delivers it then.
 *
 * Triggers (the profile is pushed when it changes and when a
 * peer is discovered / connected):
 * - on change: [SettingsViewModel] calls [sendToAllEncrypted]
 *   after every profile save (name or avatar), and the hub
 *   calls it after applying a linked device's `set_profile`
 *   write-back;
 * - on peer boot: [BootStatusResponder] answers a boot
 *   request with our profile (the booting peer asked what it
 *   missed — our profile is part of the answer);
 * - on session establishment / rescue: [sendCurrentProfile]
 *   from the bundle-received and first-decrypt paths, so a
 *   profile saved before the peer was ENCRYPTED (or before
 *   their build understood profile packets) self-heals
 *   instead of waiting for an edit or a reboot;
 * - on group join / rename: the group-name sender's
 *   callers pass the member list through [sendToGroupMembers]
 *   when the group is encrypted.
 *
 * The send is best-effort, returning the radio's verdict
 * like a probe send. The radio calls run on IO: a profile
 * save happens on the main thread, and ~30 chunk sends there
 * froze the UI (ANR) — chunk order is preserved by sending
 * sequentially inside the one IO block: the local profile
 * already landed before this runs, so a refused send only
 * loses the sync (the next change retries it — there is no
 * heartbeat to re-send, unlike typing). One data SMS per
 * peer for the name packet, plus one per avatar chunk.
 */
@Singleton
class ProfileSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
    private val peerRepository: E2ePeerRepository,
    private val ownProfileRepository: OwnProfileRepository,
) {

    /**
     * Sends the CURRENT profile to [address] when that peer is
     * ENCRYPTED — the self-heal trigger for session
     * establishment / rescue. A profile saved before the peer
     * became ENCRYPTED (or before the peer's build understood
     * profile packets) was never delivered, and no edit or
     * reboot may ever come to retry it; establishment is the
     * moment both sides prove Relay, so the profile goes out
     * then. An EMPTY profile (no name, no avatar) still
     * sends: it is the clear that removes a stale avatar the
     * peer stored from an earlier install or a removed photo
     * — skipping it left the old face showing forever when
     * the removal announce was lost and the session later
     * re-established. A never-edited profile stamps 0, which
     * would lose last-writer-wins against that stale record,
     * so the clear is stamped now (the owner having no
     * avatar is the current truth either way).
     */
    suspend fun sendCurrentProfile(address: String, subId: Int?): Boolean {
        val state = runCatching { peerRepository.state(address) }.getOrNull()
        if (state != E2ePeerState.ENCRYPTED) return false
        val snapshot = runCatching { ownProfileRepository.snapshot() }.getOrNull()
            ?: return false
        val sendable = if (snapshot.updatedAtMs == 0L) {
            snapshot.copy(updatedAtMs = System.currentTimeMillis())
        } else {
            snapshot
        }
        return sendProfile(address, subId, sendable)
    }

    /**
     * Sends our profile to [address] (the name packet, then
     * the avatar chunks when [snapshot] carries a thumbnail),
     * from the subscription [subId] (`null` = the system
     * default). Returns `true` when the name packet was
     * accepted (the chunks are best-effort after it). The
     * caller checks the ENCRYPTED gate — see
     * [sendToAllEncrypted] / [sendToGroupMembers].
     */
    suspend fun sendProfile(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
        includeChunks: Boolean = true,
    ): Boolean {
        val packet = encodePacket(snapshot) ?: return false
        // Off the main thread: SmsManager.sendDataMessage can
        // block, and the avatar chunks multiply that by ~30.
        return withContext(Dispatchers.IO) {
            if (!sendPacket(address, subId, packet)) return@withContext false
            if (shouldSendAvatarChunks(includeChunks, snapshot)) {
                sendChunksAndRepeat(address, subId, snapshot, packet)
            }
            true
        }
    }

    /** The profile packet bytes for [snapshot], or null when it cannot encode. */
    private fun encodePacket(snapshot: OwnProfileRepository.Snapshot): ByteArray? =
        runCatching {
            ProfilePacket.encode(
                snapshot.displayName,
                snapshot.updatedAtMs,
                snapshot.avatarHashHex,
            )
        }.getOrNull()

    /** One profile packet data SMS; true when the radio accepted it. */
    private fun sendPacket(address: String, subId: Int?, packet: ByteArray): Boolean =
        dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = packet,
            kind = DataSmsKind.PROFILE,
        )

    /**
     * The avatar chunk burst for [address], then the profile
     * packet again: if the first packet was lost, the
     * completed thumbnail sits in the receiver's orphan
     * buffer and this repeat is what lets it land instead of
     * expiring. One extra segment.
     */
    private fun sendChunksAndRepeat(
        address: String,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
        packet: ByteArray,
    ) {
        val thumbnail = snapshot.thumbnailBytes ?: return
        sendThumbnailChunks(address, subId, snapshot.updatedAtMs, thumbnail)
        sendPacket(address, subId, packet)
    }

    /**
     * Sends our profile to every ENCRYPTED 1:1 peer. Best
     * effort per peer: one peer's failure never blocks the
     * rest. Returns `true` when at least one peer's name
     * packet was accepted. The profile-change trigger.
     *
     * Two phases: the small profile packet goes to EVERY
     * peer first, then the avatar chunk bursts. The old
     * per-peer packet+burst sequence meant a slow/refused
     * burst to the first peer (up to ~30 data SMS) delayed
     * — or, when the sending scope was cancelled, entirely
     * starved — the announcement to every later peer, who
     * kept the old avatar with no repair trigger. Now every
     * peer learns the new name/hash (and can ask for the
     * thumbnail) before any burst starts.
     */
    suspend fun sendToAllEncrypted(
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
    ): Boolean {
        val addresses = runCatching { peerRepository.encryptedAddresses() }.getOrNull()
            ?: return false
        val packet = encodePacket(snapshot) ?: return false
        return withContext(Dispatchers.IO) {
            val announced = addresses.filter { address ->
                runCatching { sendPacket(address, subId, packet) }.getOrDefault(false)
            }
            if (shouldSendAvatarChunks(includeChunks = true, snapshot)) {
                for (address in announced) {
                    runCatching {
                        sendChunksAndRepeat(address, subId, snapshot, packet)
                    }
                }
            }
            announced.isNotEmpty()
        }
    }

    /**
     * Sends our profile to every member of an encrypted group
     * ([memberAddresses] = the thread's addresses, the other
     * members — never ourselves). Each member is gated on
     * ENCRYPTED individually ([E2ePeerRepository.state]) — a
     * member whose handshake has not completed yet is skipped
     * and picks the profile up on the next push. Returns `true`
     * when at least one member's name packet was accepted.
     *
     * Round 74 — no caller wires this yet, deliberately: every
     * member it would reach already has an ENCRYPTED peer row,
     * and [sendToAllEncrypted] (the profile-change trigger +
     * the boot answer) already covers every ENCRYPTED row — so
     * a group member with a session gets the profile without a
     * group-specific send. This stays as the hook for a future
     * group-establishment trigger (send the profile when a
     * group session first establishes, before the next
     * profile change or boot answer).
     */
    suspend fun sendToGroupMembers(
        memberAddresses: List<String>,
        subId: Int?,
        snapshot: OwnProfileRepository.Snapshot,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        var anySent = false
        for (address in memberAddresses) {
            val state = runCatching { peerRepository.state(address) }.getOrNull()
            if (state != E2ePeerState.ENCRYPTED) continue
            if (sendProfile(address, subId, snapshot)) anySent = true
        }
        return anySent
    }

    private fun shouldSendAvatarChunks(
        includeChunks: Boolean,
        snapshot: OwnProfileRepository.Snapshot,
    ): Boolean = includeChunks &&
        snapshot.avatarHashHex != null &&
        snapshot.thumbnailBytes?.isNotEmpty() == true

    /** One thumbnail, chunked, one data SMS per chunk. Best-effort: a refused chunk is skipped. */
    private fun sendThumbnailChunks(
        address: String,
        subId: Int?,
        updatedAtMs: Long,
        thumbnail: ByteArray,
    ) {
        val chunks = runCatching { ProfileAvatarChunkPacket.chunk(thumbnail) }.getOrNull()
            ?: return
        for ((index, payload) in chunks.withIndex()) {
            val packet = runCatching {
                ProfileAvatarChunkPacket.encode(updatedAtMs, index, chunks.size, payload)
            }.getOrNull() ?: return
            dataSmsSender.sendDataMessage(
                address = address,
                subId = subId,
                port = E2eHandshake.E2E_DATA_SMS_PORT,
                data = packet,
                kind = DataSmsKind.PROFILE_AVATAR,
            )
        }
    }
}
