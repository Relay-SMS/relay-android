/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import kotlinx.coroutines.flow.Flow

/**
 * DAO for [E2ePeerEntity] — one row per peer address, holding the key-exchange state
 * machine and the probe budget.
 *
 * All access goes through [com.relay.sms.e2e.E2ePeerRepository], which owns the
 * probe-window bookkeeping (attempts reset when the 30-day window elapses) and the
 * get-or-create-UNKNOWN flow. Never call this DAO from the UI layer directly.
 */
@Dao
interface E2ePeerDao {

    @Query("SELECT * FROM e2e_peers WHERE address = :address LIMIT 1")
    suspend fun findByAddress(address: String): E2ePeerEntity?

    /**
     * Live view of one peer's row (null = no row yet). The thread UI
     * collects it: the composer placeholder and the send icon flip the
     * moment the key exchange completes, without reopening the thread.
     */
    @Query("SELECT * FROM e2e_peers WHERE address = :address LIMIT 1")
    fun observeByAddress(address: String): Flow<E2ePeerEntity?>

    /**
     * Live list of the addresses in one state. The conversation list
     * collects the ENCRYPTED set for its avatar lock badges.
     */
    @Query("SELECT address FROM e2e_peers WHERE state = :state")
    fun observeAddressesInState(state: E2ePeerState): Flow<List<String>>

    /** Verified contacts, most recently updated first (Settings → Verified contacts). */
    @Query("SELECT * FROM e2e_peers WHERE verified = 1 ORDER BY updated_at DESC")
    suspend fun verifiedPeers(): List<E2ePeerEntity>

    /** Live view of the verified contacts, most recently updated first (Settings). */
    @Query("SELECT * FROM e2e_peers WHERE verified = 1 ORDER BY updated_at DESC")
    fun observeVerifiedPeers(): Flow<List<E2ePeerEntity>>

    /**
     * E2E sync (§9.2) — the addresses whose peer state is ENCRYPTED:
     * the hub maps them onto the 1:1 conversations it syncs (the
     * `encrypted` flag on `SyncedConversation`). The state is stored
     * as its enum name ([MessageEnumConverters.e2ePeerStateToRaw]),
     * so the literal matches the stored value.
     */
    @Query("SELECT address FROM e2e_peers WHERE state = 'ENCRYPTED'")
    suspend fun encryptedAddresses(): List<String>

    /**
     * E2E sync (§9.2) — the live version of [encryptedAddresses]:
     * re-emits whenever any `e2e_peers` row changes, so a state flip
     * to ENCRYPTED re-emits the hub's conversation list and the
     * engine's whole-DTO diff pushes a `conversation_updated` (the
     * desktop re-renders the row badge + composer placeholder). Room
     * invalidates on any write to the table, not just ENCRYPTED
     * flips — the diff drops the no-change emissions.
     */
    @Query("SELECT address FROM e2e_peers WHERE state = 'ENCRYPTED'")
    fun observeEncryptedAddresses(): Flow<List<String>>

    /**
     * Round 49 (E2E groups, design §13) — the addresses whose
     * peer state is ENCRYPTED AND whose Relay version supports
     * group sender keys: a group encrypts only when EVERY member
     * is in this set. Same invalidation note as
     * [observeEncryptedAddresses]: Room re-emits on any write to
     * the table, and the whole-DTO diff drops the no-change
     * emissions.
     */
    @Query("SELECT address FROM e2e_peers WHERE state = 'ENCRYPTED' AND group_capable = 1")
    suspend fun groupEncryptedAddresses(): List<String>

    /** Round 49 — the live version of [groupEncryptedAddresses]. */
    @Query("SELECT address FROM e2e_peers WHERE state = 'ENCRYPTED' AND group_capable = 1")
    fun observeGroupEncryptedAddresses(): Flow<List<String>>

    /**
     * E2E sync (round 42) — every peer row, address order: the
     * device-link snapshot source (the safety-number + verified
     * set). A stable order keeps the frame stable.
     */
    @Query("SELECT * FROM e2e_peers ORDER BY address ASC")
    suspend fun allPeers(): List<E2ePeerEntity>

    /**
     * E2E sync (round 42) — the live version of [allPeers]:
     * re-emits whenever any `e2e_peers` row changes, so a state
     * flip, a key arrival, or a verified toggle re-sends the full
     * set to every linked device. Room invalidates on any write
     * to the table — the collector dedupes the no-change
     * emissions.
     */
    @Query("SELECT * FROM e2e_peers ORDER BY address ASC")
    fun observeAllPeers(): Flow<List<E2ePeerEntity>>

    /**
     * Inserts a peer row, ignoring the insert if the address already has one —
     * the get-or-create path, safe under concurrent first contact.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(peer: E2ePeerEntity): Long

    // Deliberately no @Update: every write is a targeted UPDATE touching disjoint
    // columns, so a bundle arriving between a read and a write cannot be clobbered
    // by a stale whole-row copy (state + keys are written by different paths).
    @Query("UPDATE e2e_peers SET state = :state, updated_at = :updatedAt WHERE address = :address")
    suspend fun updateState(address: String, state: E2ePeerState, updatedAt: Long)

    /** Records the peer's identity keys from a received bundle. */
    @Query(
        """
        UPDATE e2e_peers
           SET their_curve_key = :curveKey, their_ed_key = :edKey, updated_at = :updatedAt
         WHERE address = :address
        """,
    )
    suspend fun updateKeys(address: String, curveKey: String, edKey: String, updatedAt: Long)

    @Query("UPDATE e2e_peers SET verified = :verified, updated_at = :updatedAt WHERE address = :address")
    suspend fun setVerified(address: String, verified: Boolean, updatedAt: Long)

    /**
     * Gap 3 — mirrors one peer's FORMATTED safety number from the
     * hub (the 12-groups-of-5-digits string, or null while the peer
     * holds no keys yet). Targeted UPDATE, like the other peer
     * writes: the tablet stores the string verbatim and never
     * derives it — it holds no keys. Called only by the
     * safety-number mirror ([com.relay.sms.e2e.E2ePeerRepository
     * .mirrorSafetyNumbers]).
     */
    @Query("UPDATE e2e_peers SET safety_number = :safetyNumber, updated_at = :updatedAt WHERE address = :address")
    suspend fun setSafetyNumber(address: String, safetyNumber: String?, updatedAt: Long)

    /**
     * Round 48 — records that this peer declared it handles
     * encrypted media (the 0x03 capability packet). Targeted
     * UPDATE, like the other peer writes: a bundle arriving
     * between a read and a write cannot be clobbered.
     */
    @Query("UPDATE e2e_peers SET media_capable = :mediaCapable, updated_at = :updatedAt WHERE address = :address")
    suspend fun setMediaCapable(address: String, mediaCapable: Boolean, updatedAt: Long)

    /** Round 48 — records that our declaration went out to this peer (radio accepted it). */
    @Query("UPDATE e2e_peers SET media_announced = :announced, updated_at = :updatedAt WHERE address = :address")
    suspend fun setMediaAnnounced(address: String, announced: Boolean, updatedAt: Long)

    /**
     * Round 49 — records that this peer declared it handles
     * encrypted groups (the 0x03 capability packet, flags bit 1).
     * Targeted UPDATE, like the other peer writes: a bundle
     * arriving between a read and a write cannot be clobbered.
     */
    @Query("UPDATE e2e_peers SET group_capable = :groupCapable, updated_at = :updatedAt WHERE address = :address")
    suspend fun setGroupCapable(address: String, groupCapable: Boolean, updatedAt: Long)

    /** Round 49 — records that our capability declaration went out to this peer (radio accepted it). */
    @Query("UPDATE e2e_peers SET group_announced = :announced, updated_at = :updatedAt WHERE address = :address")
    suspend fun setGroupAnnounced(address: String, announced: Boolean, updatedAt: Long)

    /**
     * Round 54 — records that this peer declared it handles
     * encrypted media in groups (the 0x03 capability packet,
     * flags bit 2). Targeted UPDATE, like the other peer writes.
     */
    @Query(
        """
        UPDATE e2e_peers SET group_media_capable = :groupMediaCapable, updated_at = :updatedAt WHERE address = :address
        """,
    )
    suspend fun setGroupMediaCapable(address: String, groupMediaCapable: Boolean, updatedAt: Long)

    /** Round 54 — records that our capability declaration (all three bits) went out to this peer. */
    @Query("UPDATE e2e_peers SET group_media_announced = :announced, updated_at = :updatedAt WHERE address = :address")
    suspend fun setGroupMediaAnnounced(address: String, announced: Boolean, updatedAt: Long)

    /**
     * Chunk recovery — records that this peer declared it
     * handles missing-chunk requests (the 0x03 capability
     * packet, flags bit 3). Targeted UPDATE, like the other
     * peer writes.
     */
    @Query(
        "UPDATE e2e_peers SET chunk_recovery_capable = :chunkRecoveryCapable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setChunkRecoveryCapable(address: String, chunkRecoveryCapable: Boolean, updatedAt: Long)

    /** Chunk recovery — records that our capability declaration (all four bits) went out. */
    @Query(
        "UPDATE e2e_peers SET chunk_recovery_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setChunkRecoveryAnnounced(address: String, announced: Boolean, updatedAt: Long)

    /**
     * Edit/delete — records that this peer declared it handles
     * identified texts and edit/delete mutations (the 0x03
     * capability packet, flags bit 4). Targeted UPDATE, like the
     * other peer writes.
     */
    @Query(
        "UPDATE e2e_peers SET edit_delete_capable = :editDeleteCapable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setEditDeleteCapable(address: String, editDeleteCapable: Boolean, updatedAt: Long)

    /** Edit/delete — records that our capability declaration (all five bits) went out. */
    @Query(
        "UPDATE e2e_peers SET edit_delete_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setEditDeleteAnnounced(address: String, announced: Boolean, updatedAt: Long)

    /** Media delete — records that this peer declared bit 5. */
    @Query(
        "UPDATE e2e_peers SET media_delete_capable = :mediaDeleteCapable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setMediaDeleteCapable(address: String, mediaDeleteCapable: Boolean, updatedAt: Long)

    /** Media delete — records that our declaration carrying bit 5 went out. */
    @Query(
        "UPDATE e2e_peers SET media_delete_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setMediaDeleteAnnounced(address: String, announced: Boolean, updatedAt: Long)

    /** Avatar MMS: records that this peer declared bit 6. */
    @Query(
        "UPDATE e2e_peers SET avatar_mms_capable = :avatarMmsCapable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setAvatarMmsCapable(address: String, avatarMmsCapable: Boolean, updatedAt: Long)

    /** Avatar MMS: records that our declaration carrying bit 6 went out. */
    @Query(
        "UPDATE e2e_peers SET avatar_mms_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setAvatarMmsAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET group_leave_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setGroupLeaveCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET group_leave_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setGroupLeaveAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET group_rejoin_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setGroupRejoinCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET group_rejoin_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setGroupRejoinAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET transfer_key_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setTransferKeyCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET transfer_key_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setTransferKeyAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET compact_media_key_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setCompactMediaKeyCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET compact_media_key_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setCompactMediaKeyAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET binary_media_key_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setCompactBinaryCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET binary_media_key_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setCompactBinaryAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET slim_transfer_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setSlimTransferCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET slim_transfer_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setSlimTransferAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET disappearing_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setDisappearingCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET disappearing_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setDisappearingAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET webrtc_extras_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setWebrtcExtrasCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET webrtc_extras_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setWebrtcExtrasAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET direct_text_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setDirectTextCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET direct_text_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setDirectTextAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET direct_media_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setDirectMediaCapable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET direct_media_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setDirectMediaAnnounced(address: String, announced: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET direct_media_stream_v2_capable = :capable, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setDirectMediaStreamV2Capable(address: String, capable: Boolean, updatedAt: Long)

    @Query(
        "UPDATE e2e_peers SET direct_media_stream_v2_announced = :announced, " +
            "updated_at = :updatedAt WHERE address = :address",
    )
    suspend fun setDirectMediaStreamV2Announced(address: String, announced: Boolean, updatedAt: Long)

    /**
     * Round 48 — records the channel our outbound handshake
     * packets provably used for this peer (`DATA_SMS` /
     * `TEXT_SMS`, the `HandshakeChannel` enum names stored raw).
     * Null clears it (unused today — recorded channels stay).
     */
    @Query("UPDATE e2e_peers SET handshake_channel = :channel, updated_at = :updatedAt WHERE address = :address")
    suspend fun setHandshakeChannel(address: String, channel: String?, updatedAt: Long)

    /**
     * Records a probe send: the attempt count, the window the attempt belongs to, and
     * the send time. The caller ([com.relay.sms.e2e.E2ePeerRepository]) computes
     * the new values — including the window reset when 30 days have elapsed.
     *
     * Round 63 — the round-60 retry schedule was removed, so the
     * `retry_attempts` / `retry_window_started_at` reset below is
     * vestigial: the columns are retained (no schema bump) but
     * nothing reads them anymore.
     */
    @Query(
        """
        UPDATE e2e_peers
           SET probe_attempts = :attempts, window_started_at = :windowStartedAt,
               last_probe_at = :lastProbeAt, updated_at = :updatedAt,
               retry_attempts = 0, retry_window_started_at = :lastProbeAt
         WHERE address = :address
        """,
    )
    suspend fun recordProbe(
        address: String,
        attempts: Int,
        windowStartedAt: Long,
        lastProbeAt: Long,
        updatedAt: Long,
    )

    /**
     * Records a bundle reply sent to this sender (design §2.3): at most one
     * bundle per sender per day. The caller checks the rate limit first (the
     * probe policy reads the stored timestamp); this only persists the send
     * time.
     */
    @Query(
        """
        UPDATE e2e_peers
           SET last_bundle_reply_at = :lastBundleReplyAt, updated_at = :updatedAt
         WHERE address = :address
        """,
    )
    suspend fun recordBundleReply(address: String, lastBundleReplyAt: Long, updatedAt: Long)

    /**
     * Round 58 — records an automatic fallback probe sent to this
     * peer (a regular-SMS `RLYH:` probe). The caller checks the
     * fallback's own cap first (one per 24 hours, read from this
     * column); this only persists the send time. Targeted UPDATE,
     * like the other peer writes.
     */
    @Query(
        """
        UPDATE e2e_peers
           SET last_auto_fallback_at = :lastAutoFallbackAt, updated_at = :updatedAt
         WHERE address = :address
        """,
    )
    suspend fun recordAutoFallback(address: String, lastAutoFallbackAt: Long, updatedAt: Long)

    /**
     * Round 43 — testing/diagnostic reset (Settings → Advanced):
     * clears the probe-budget and bundle-reply timing for EVERY
     * peer (attempt counts, window starts, last-probe and
     * last-bundle-reply times) and returns every non-ENCRYPTED
     * peer to UNKNOWN, so encryption can be tested again right
     * away instead of waiting out the 24-hour bundle rate limit
     * or the 30-day probe window. Keys, the verified flag and
     * ENCRYPTED states are untouched — a working pair stays
     * encrypted and verified. One statement, so the reset is
     * atomic: no probe or bundle write can land half-way
     * through. The state column stores the enum name (see
     * [E2ePeerState]), so the CASE compares names, like
     * [encryptedAddresses].
     */
    @Query(
        """
        UPDATE e2e_peers
           SET probe_attempts = 0, window_started_at = NULL,
               last_probe_at = NULL, last_bundle_reply_at = NULL,
               last_auto_fallback_at = NULL,
               retry_attempts = 0, retry_window_started_at = NULL,
               state = CASE WHEN state = 'ENCRYPTED' THEN 'ENCRYPTED' ELSE 'UNKNOWN' END,
               updated_at = :updatedAt
        """,
    )
    suspend fun resetTiming(updatedAt: Long)

    /** Deletes a peer's row (panic wipe / reset — its sessions are deleted separately). */
    @Query("DELETE FROM e2e_peers WHERE address = :address")
    suspend fun deleteByAddress(address: String)
}
