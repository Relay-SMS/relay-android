/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * E2E encryption (schema v23) — one row per peer address. The key-exchange state
 * machine lives here (design §4.3), keyed by normalized phone number rather than
 * conversation id: the session is with a person, and a thread can be re-created for
 * the same number.
 *
 * Probe budget (design §2.4): at most 3 attempts per 30-day window, at least 24 hours
 * apart. [probeAttempts] counts attempts in the window that started at
 * [windowStartedAt]; [E2ePeerRepository] resets both when the window elapses.
 * [lastProbeAt] is the epoch ms of the last probe sent, for the 24-hour spacing.
 *
 * Bundle-reply rate limit (design §2.3): at most one bundle per sender per day.
 * [lastBundleReplyAt] is the epoch ms of the last bundle reply sent, null when
 * none was ever sent; the probe policy reads it before answering a probe.
 * (This column is not in the §8.1 DDL — the rate limit needs a timestamp to
 * persist against, so it was added with the v22 schema.)
 *
 * Round 48 (schema v23) — media capability (design §2.7): [mediaCapable]
 * says the peer declared it handles encrypted media; [mediaAnnounced]
 * says WE already sent our declaration to this peer; [handshakeChannel]
 * is the channel our outbound handshake packets provably used
 * (`DATA_SMS` / `TEXT_SMS`, null when the handshake predates round 48
 * and no channel was ever recorded). The channel is a raw String, not
 * the `HandshakeChannel` enum: that enum lives in `:app` and this
 * entity in `:data`, and the repository maps between the two.
 *
 * Round 49 (schema v24) — group capability (design §13): the same
 * 0x03 declaration packet carries a second flags bit (bit 1) for
 * encrypted groups, so [groupCapable] says the peer declared it
 * handles encrypted groups and [groupAnnounced] says WE already
 * sent our declaration (both bits) to this peer. A peer whose
 * declaration predates round 49 announced media only, so its
 * group flag stays false until the next declaration — the
 * announce triggers re-send the combined packet when either flag
 * is unset.
 *
 * Round 54 (schema v26) — group-media capability (design §13.7):
 * the same packet carries a third flags bit (bit 2) for encrypted
 * media in groups, so [groupMediaCapable] says the peer declared
 * it handles encrypted group media and [groupMediaAnnounced] says
 * WE already sent our declaration (all three bits) to this peer.
 * A peer whose declaration predates round 54 announced groups
 * without the media bit, so its group-media flag stays false
 * until the next declaration — the announce triggers re-send the
 * combined packet when any flag is unset. The group bit alone no
 * longer implies group media: a round-49 build is group-capable
 * but never group-media-capable.
 *
 * Round 58 (schema v27) — gated automatic `RLYH:` fallback
 * (design §2.4): [lastAutoFallbackAt] is the epoch ms of the last
 * automatic fallback probe sent to this peer (a regular-SMS
 * `RLYH:` probe, sent only when the peer provably runs Relay and
 * the data-SMS handshake is stalled), null when none was ever
 * sent. The fallback's own cap (one per 24 hours) reads it — it
 * is deliberately separate from the data-SMS probe budget
 * ([probeAttempts] / [lastProbeAt]), which an automatic fallback
 * never consumes.
 *
 * Round 60 (schema v28) — automatic re-probe schedule (design
 * §2.4), REMOVED in round 63 (the schedule sent up to 5 visible
 * texts to a non-Relay iPhone contact in the first hour of every
 * probe round, and its "invisible probe" justification is false
 * on iPhone). [retryAttempts] / [retryWindowStartedAt] are
 * RETAINED, unwritten and unread, so no Room schema bump is
 * needed: `recordProbe` still resets them and the timing reset
 * still clears them, but nothing reads them anymore.
 *
 * Chunk recovery (schema v40) — the same packet carries a
 * fourth flags bit (bit 3) for missing-chunk requests, so
 * [chunkRecoveryCapable] says the peer declared it handles
 * CHUNK_REQUEST payloads and [chunkRecoveryAnnounced] says WE
 * already sent our declaration (all four bits) to this peer. A
 * peer whose declaration predates chunk recovery announced
 * group media without the chunk bit, so its chunk-recovery
 * flag stays false until the next declaration — the announce
 * triggers re-send the combined packet when any flag is unset,
 * and no CHUNK_REQUEST is ever sent to a peer that has not
 * declared bit 3.
 *
 * Edit/delete (schema v41) — the same packet carries a fifth
 * flags bit (bit 4) for edit/delete-for-everyone, so
 * [editDeleteCapable] says the peer declared it handles
 * identified texts and edit/delete mutations and
 * [editDeleteAnnounced] says WE already sent our declaration
 * (all five bits) to this peer. A peer whose declaration
 * predates edit/delete announced chunk recovery without the
 * edit/delete bit, so its flag stays false until the next
 * declaration — the announce triggers re-send the combined
 * packet when any flag is unset, and no identified envelope or
 * mutation payload is ever sent to a peer that has not declared
 * bit 4 (it gets the legacy text payload instead).
 *
 * Gap 3 (schema v36) — the mirrored safety number: [safetyNumber]
 * is the peer's FORMATTED safety number (12 groups of 5 digits)
 * as sent by the hub phone over the device link, or null while the
 * peer holds no keys yet. The hub phone does NOT store this column
 * (it derives the number from its keys on demand); only a linked
 * device stores it — the tablet never derives a number, it holds
 * no keys, and the verification sheet displays this string
 * verbatim.
 */
@Entity(tableName = "e2e_peers")
data class E2ePeerEntity(
    /** Normalized phone number — the peer's identity for encryption. */
    @PrimaryKey
    @ColumnInfo(name = "address")
    val address: String,
    /** Where this peer stands in the key exchange. */
    @ColumnInfo(name = "state") val state: E2ePeerState = E2ePeerState.UNKNOWN,
    /** Their Curve25519 identity key, base64, 32 bytes. Null until a bundle arrives. */
    @ColumnInfo(name = "their_curve_key") val theirCurveKey: String? = null,
    /** Their Ed25519 identity key, base64, 32 bytes. Null until a bundle arrives. */
    @ColumnInfo(name = "their_ed_key") val theirEdKey: String? = null,
    /**
     * True once the user compared safety numbers and marked this peer
     * verified. Never sent to the peer; synced to the user's own
     * linked devices over the encrypted device link (round 42).
     */
    @ColumnInfo(name = "verified", defaultValue = "0") val verified: Boolean = false,
    /** Epoch ms of the last probe sent to this peer, null if never probed. */
    @ColumnInfo(name = "last_probe_at") val lastProbeAt: Long? = null,
    /** Probe attempts in the current 30-day window. */
    @ColumnInfo(name = "probe_attempts", defaultValue = "0") val probeAttempts: Int = 0,
    /** Epoch ms the current probe window began, null before the first probe. */
    @ColumnInfo(name = "window_started_at") val windowStartedAt: Long? = null,
    /** Epoch ms of the last bundle reply sent to this peer, null if never replied. */
    @ColumnInfo(name = "last_bundle_reply_at") val lastBundleReplyAt: Long? = null,
    /**
     * Round 58 — epoch ms of the last AUTOMATIC fallback probe sent
     * to this peer (a regular-SMS `RLYH:` probe, only ever sent when
     * the peer provably runs Relay and the data-SMS handshake is
     * stalled), null if none was ever sent. The fallback's own cap
     * (one per 24 hours) reads it; the data-SMS probe budget never
     * does — an automatic fallback never consumes probe attempts.
     */
    @ColumnInfo(name = "last_auto_fallback_at") val lastAutoFallbackAt: Long? = null,
    /**
     * Round 60, retired in round 63 — re-probes sent inside the
     * (removed) retry window. Retained only to avoid a Room
     * schema bump: nothing reads or writes this count anymore
     * except the DAO's probe-record reset and the timing reset,
     * which keep it at 0.
     */
    @ColumnInfo(name = "retry_attempts", defaultValue = "0") val retryAttempts: Int = 0,
    /**
     * Round 60, retired in round 63 — epoch ms the (removed)
     * retry window began. Retained only to avoid a Room schema
     * bump: nothing reads it anymore.
     */
    @ColumnInfo(name = "retry_window_started_at") val retryWindowStartedAt: Long? = null,
    /**
     * Round 48 — true once this peer's phone declared it handles
     * encrypted media (the 0x03 capability packet). False by
     * default: an old build never declares, so media to it stays
     * plain. Set only by the declaration receive path, never by
     * the sender guessing.
     */
    @ColumnInfo(name = "media_capable", defaultValue = "0") val mediaCapable: Boolean = false,
    /**
     * Round 48 — true once WE sent our media-capability
     * declaration to this peer (and the radio accepted it). The
     * thread-open hook sends the declaration exactly once per
     * peer; a failed send leaves this false so the next
     * thread-open retries. Set only after a successful send.
     */
    @ColumnInfo(name = "media_announced", defaultValue = "0") val mediaAnnounced: Boolean = false,
    /**
     * Round 48 — the channel our outbound handshake packets
     * provably used for this peer: `DATA_SMS` or `TEXT_SMS`
     * (the `HandshakeChannel` enum names, stored raw — the enum
     * lives in `:app`). Recorded when a bundle arrives (our probe
     * reached them on that channel) and when a probe arrives
     * while not yet ENCRYPTED (our bundle reply goes out on that
     * channel, and the session establishment proves it arrived).
     * Null when the handshake predates round 48: the declaration
     * then goes out on BOTH channels, once.
     */
    @ColumnInfo(name = "handshake_channel") val handshakeChannel: String? = null,
    /**
     * Round 49 — true once this peer's phone declared it handles
     * encrypted groups (the 0x03 capability packet, flags bit 1).
     * False by default: an old build never declares, so a group
     * with it stays plain. Set only by the declaration receive
     * path, never by the sender guessing.
     */
    @ColumnInfo(name = "group_capable", defaultValue = "0") val groupCapable: Boolean = false,
    /**
     * Round 49 — true once WE sent our capability declaration
     * (media + group bits) to this peer (and the radio accepted
     * it). The declaration is one packet carrying both bits, so
     * one send sets both this and [mediaAnnounced]; a peer
     * announced before round 49 has [mediaAnnounced] true and
     * this false, and the next announce trigger re-sends the
     * combined packet. Set only after a successful send.
     */
    @ColumnInfo(name = "group_announced", defaultValue = "0") val groupAnnounced: Boolean = false,
    /**
     * Round 54 — true once this peer's phone declared it handles
     * encrypted media in groups (the 0x03 capability packet,
     * flags bit 2). False by default: a round-49 build never
     * declares it, so group media with it stays plain even
     * though group text encrypts. Set only by the declaration
     * receive path, never by the sender guessing.
     */
    @ColumnInfo(name = "group_media_capable", defaultValue = "0") val groupMediaCapable: Boolean = false,
    /**
     * Round 54 — true once WE sent our capability declaration
     * (all three bits) to this peer (and the radio accepted it).
     * The declaration is one packet carrying all bits, so one
     * send sets this and [mediaAnnounced] and [groupAnnounced];
     * a peer announced before round 54 has [groupAnnounced]
     * true and this false, and the next announce trigger
     * re-sends the combined packet. Set only after a successful
     * send.
     */
    @ColumnInfo(name = "group_media_announced", defaultValue = "0") val groupMediaAnnounced: Boolean = false,
    /**
     * Chunk recovery — true once this peer's phone declared it
     * handles missing-chunk requests (the 0x03 capability
     * packet, flags bit 3). False by default: an older build
     * never declares it, so no CHUNK_REQUEST payload is ever
     * sent to it. Set only by the declaration receive path,
     * never by the sender guessing.
     */
    @ColumnInfo(name = "chunk_recovery_capable", defaultValue = "0")
    val chunkRecoveryCapable: Boolean = false,
    /**
     * Chunk recovery — true once WE sent our capability
     * declaration (all four bits) to this peer (and the radio
     * accepted it). The declaration is one packet carrying all
     * bits, so one send sets this and the earlier announced
     * flags; a peer announced before chunk recovery has
     * [groupMediaAnnounced] true and this false, and the next
     * announce trigger re-sends the combined packet. Set only
     * after a successful send.
     */
    @ColumnInfo(name = "chunk_recovery_announced", defaultValue = "0")
    val chunkRecoveryAnnounced: Boolean = false,
    /**
     * Edit/delete — true once this peer's phone declared it
     * handles identified texts and edit/delete mutations (the
     * 0x03 capability packet, flags bit 4). False by default: an
     * older build never declares it, so texts to it stay legacy
     * payloads with no message id. Set only by the declaration
     * receive path, never by the sender guessing.
     */
    @ColumnInfo(name = "edit_delete_capable", defaultValue = "0")
    val editDeleteCapable: Boolean = false,
    /**
     * Edit/delete — true once WE sent our capability declaration
     * (all five bits) to this peer (and the radio accepted it).
     * The declaration is one packet carrying all bits, so one
     * send sets this and the earlier announced flags; a peer
     * announced before edit/delete has [chunkRecoveryAnnounced]
     * true and this false, and the next announce trigger
     * re-sends the combined packet. Set only after a successful
     * send.
     */
    @ColumnInfo(name = "edit_delete_announced", defaultValue = "0")
    val editDeleteAnnounced: Boolean = false,
    /**
     * Media delete-for-everyone — true once this peer declared it
     * stores the stable message UUID carried in media key
     * messages (flags bit 5). False by default: an older build
     * ignores the UUID, so media to it carries none and cannot
     * be deleted for everyone.
     */
    @ColumnInfo(name = "media_delete_capable", defaultValue = "0")
    val mediaDeleteCapable: Boolean = false,
    /** True once WE sent our declaration carrying bit 5. */
    @ColumnInfo(name = "media_delete_announced", defaultValue = "0")
    val mediaDeleteAnnounced: Boolean = false,
    /**
     * Avatar MMS: true once this peer declared it intercepts
     * avatar-MMS parts invisibly (flags bit 6). False by
     * default: an older build would show the MMS as a visible
     * bubble, so it only ever receives avatar chunks by SMS.
     */
    @ColumnInfo(name = "avatar_mms_capable", defaultValue = "0")
    val avatarMmsCapable: Boolean = false,
    /** True once WE sent our declaration carrying bit 6. */
    @ColumnInfo(name = "avatar_mms_announced", defaultValue = "0")
    val avatarMmsAnnounced: Boolean = false,
    /** Group Leave: peer declared flags bit 7. */
    @ColumnInfo(name = "group_leave_capable", defaultValue = "0")
    val groupLeaveCapable: Boolean = false,
    /** True once WE sent our declaration carrying bit 7. */
    @ColumnInfo(name = "group_leave_announced", defaultValue = "0")
    val groupLeaveAnnounced: Boolean = false,
    /** Group rejoin: peer declared flags2 bit 0. */
    @ColumnInfo(name = "group_rejoin_capable", defaultValue = "0")
    val groupRejoinCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags2 bit 0. */
    @ColumnInfo(name = "group_rejoin_announced", defaultValue = "0")
    val groupRejoinAnnounced: Boolean = false,
    /** Transfer-key envelope: peer declared flags2 bit 1. */
    @ColumnInfo(name = "transfer_key_capable", defaultValue = "0")
    val transferKeyCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags2 bit 1. */
    @ColumnInfo(name = "transfer_key_announced", defaultValue = "0")
    val transferKeyAnnounced: Boolean = false,
    /** Compact v3 media key: peer declared flags2 bit 2. */
    @ColumnInfo(name = "compact_media_key_capable", defaultValue = "0")
    val compactMediaKeyCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags2 bit 2. */
    @ColumnInfo(name = "compact_media_key_announced", defaultValue = "0")
    val compactMediaKeyAnnounced: Boolean = false,
    /**
     * Compact binary packets: peer declared flags2 bit 3. The
     * column keeps its original binary_media_key name (the bit
     * started as the binary media key, then widened before
     * shipping) so no migration is needed.
     */
    @ColumnInfo(name = "binary_media_key_capable", defaultValue = "0")
    val compactBinaryCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags2 bit 3. */
    @ColumnInfo(name = "binary_media_key_announced", defaultValue = "0")
    val compactBinaryAnnounced: Boolean = false,
    /** Slim v7 transfer envelope: peer declared flags2 bit 5. */
    @ColumnInfo(name = "slim_transfer_capable", defaultValue = "0")
    val slimTransferCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags2 bit 5. */
    @ColumnInfo(name = "slim_transfer_announced", defaultValue = "0")
    val slimTransferAnnounced: Boolean = false,
    /**
     * Disappearing-messages setting sync: peer declared
     * flags2 bit 7. False by default: an older build never
     * receives a setting packet (unknown payload type), so
     * its timer never syncs with ours.
     */
    @ColumnInfo(name = "disappearing_capable", defaultValue = "0")
    val disappearingCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags2 bit 7. */
    @ColumnInfo(name = "disappearing_announced", defaultValue = "0")
    val disappearingAnnounced: Boolean = false,
    /**
     * WebRTC extras transport: peer declared flags3 bit 0.
     * False by default: an older build leaves flags3 zero and
     * never receives WebRTC extras signalling, so its extras
     * stay on the SMS path.
     */
    @ColumnInfo(name = "webrtc_extras_capable", defaultValue = "0")
    val webrtcExtrasCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags3 bit 0. */
    @ColumnInfo(name = "webrtc_extras_announced", defaultValue = "0")
    val webrtcExtrasAnnounced: Boolean = false,
    /**
     * Direct text transport: peer declared flags3 bit 1.
     * False by default: an older build never claims it and
     * its 1:1 texts keep the encrypted SMS path.
     */
    @ColumnInfo(name = "direct_text_capable", defaultValue = "0")
    val directTextCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags3 bit 1. */
    @ColumnInfo(name = "direct_text_announced", defaultValue = "0")
    val directTextAnnounced: Boolean = false,
    /**
     * Direct media transport: peer declared flags3 bit 2.
     * False by default: an older build never claims it and
     * its media keeps the key-SMS + MMS path.
     */
    @ColumnInfo(name = "direct_media_capable", defaultValue = "0")
    val directMediaCapable: Boolean = false,
    /** True once WE sent our declaration carrying flags3 bit 2. */
    @ColumnInfo(name = "direct_media_announced", defaultValue = "0")
    val directMediaAnnounced: Boolean = false,
    /**
     * Direct media stream v2: peer declared flags3 bit 3.
     * False by default: an older build never claims it and
     * its direct media keeps the chunked transfer.
     */
    @ColumnInfo(name = "direct_media_stream_v2_capable", defaultValue = "0")
    val directMediaStreamV2Capable: Boolean = false,
    /** True once WE sent our declaration carrying flags3 bit 3. */
    @ColumnInfo(name = "direct_media_stream_v2_announced", defaultValue = "0")
    val directMediaStreamV2Announced: Boolean = false,
    /** Epoch ms of the last state/key update. */
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /**
     * Gap 3 (schema v36) — the peer's FORMATTED safety number (12
     * groups of 5 digits), mirrored verbatim from the hub phone.
     * Null while the peer holds no keys yet. The tablet never
     * derives this value (it holds no keys); the verification sheet
     * displays it directly.
     */
    @ColumnInfo(name = "safety_number") val safetyNumber: String? = null,
)
