/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.carrier

import android.content.Context
import com.relay.sms.core.ext.canonicalPhone
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/** Which bucket one dispatched SMS segment belongs to. */
enum class EncryptedSmsCategory {
    /** Plain user SMS segments (each radio part of an unencrypted text). */
    PLAIN_SMS,

    /** User encrypted message fragments (texts, reactions, edits, deletes). */
    USER_MESSAGE,

    /** Automatic/internal signals: presence, typing, receipts, probes, profile, keys requests. */
    INTERNAL,

    /** Media/transfer key fragments accompanying MMS media. */
    MEDIA_KEY,
}

/**
 * Which automatic signal one [EncryptedSmsCategory.INTERNAL]
 * segment belongs to (2026-12-16: the automatic total alone
 * could not name what was spending the carrier cap, so the
 * Diagnostics screen breaks it down by kind). Media keys keep
 * their own category and are never in here.
 */
enum class InternalSignalBucket {
    /** Presence VIEWING/STOP packets (1:1 and group). */
    PRESENCE,

    /** Typing START/STOP packets (1:1 and group). */
    TYPING,

    /** Read receipts and last-viewed packets. */
    READ_RECEIPTS,

    /** Profile packets and avatar thumbnail chunks. */
    PROFILE_AVATAR,

    /**
     * Direct-connection setup segments (2026-12-26): the SMS
     * signaling that establishes a direct phone-to-phone
     * connection for extras. Its own automatic row, never
     * part of the Handshake & keys aggregate; also surfaced as
     * [EncryptedSmsSnapshot.directSetupSmsSegments].
     */
    DIRECT_SETUP,

    /** Probes and automatic fallback probes. */
    PROBES,

    /** Bundle replies to probes. */
    BUNDLES,

    /** Capability declarations. */
    CAPABILITY,

    /** Group sender-key distributions/requests and group leave. */
    GROUP_KEYS,

    /** Media-key and missing-chunk requests. */
    KEY_REQUESTS,

    /** Boot/profile status requests and group-name packets. */
    STATUS_REQUESTS,

    /**
     * Handshake/key counts from before the detailed
     * sub-breakdown existed (the old HANDSHAKE_KEYS bucket,
     * migrated on load so the aggregate row stays exact).
     */
    HANDSHAKE_LEGACY,

    /** Edit/delete mutation fragments. */
    MUTATIONS,

    /**
     * Internal segments with no kind recorded — including
     * counts accumulated before the breakdown existed, which
     * load into this bucket so the rows still sum to the
     * automatic total.
     */
    OTHER,
}

/** Encrypted media kind for the diagnostics media breakdown. */
enum class EncryptedMediaKind { IMAGE, VIDEO, GIF, STICKER, OTHER }

/** One cycle's local diagnostic totals. MMS is tracked separately, never as SMS. */
data class EncryptedSmsSnapshot(
    val month: String,
    val plainSegments: Long = 0L,
    val userMessageSegments: Long,
    val internalSegments: Long,
    val mediaKeySegments: Long,
    val mmsDispatched: Long,
    /** Of [mmsDispatched], invisible avatar MMS (attribution, not addition). */
    val avatarMmsDispatched: Long = 0L,
    val encryptedMessagesSent: Long = 0L,
    /** Encrypted media files sent by kind (attribution; MMS/media-key rows carry the cost). */
    val encryptedMediaSent: Map<EncryptedMediaKind, Long> = emptyMap(),
    /** Automatic segments by signal kind; sums to [internalSegments]. */
    val internalBreakdown: Map<InternalSignalBucket, Long> = emptyMap(),
    /** First day of the current counting cycle (carrier-aligned). */
    val cycleStart: LocalDate = LocalDate.now().withDayOfMonth(1),
    /** Day the counts next reset automatically. */
    val nextReset: LocalDate = cycleStart.plusMonths(1),
    /** Day of month the cycle resets on (clamped in short months). */
    val resetDay: Int = 1,
    /**
     * SMS segments per canonical address this cycle (plain +
     * encrypted + automatic + media-key; MMS itself never
     * added) — the per-conversation attribution the thread
     * header pill and Details line read, and the hub sends
     * to linked devices in `messaging_diagnostics`.
     */
    val perAddressSegments: Map<String, Long> = emptyMap(),
    /**
     * Missed-encrypted repair activity this cycle (Kristin,
     * 2026-12-17): how many repair passes ran, how many
     * message sets they attempted (actually fed to decrypt;
     * no-session / lookup skips are not attempts), how many
     * recovered, how many failed, and how many SMS segments
     * were sent while a pass fed its sets. Repair is local
     * decrypt only, so [repairSmsSegments] must stay 0 — it
     * is the canary that proves it. Those segments, if any
     * ever appear, are already inside the totals above; this
     * is an attribution, never an addition.
     */
    val repairRuns: Long = 0L,
    val repairAttempted: Long = 0L,
    val repairRecovered: Long = 0L,
    val repairFailed: Long = 0L,
    val repairSmsSegments: Long = 0L,
    /**
     * Direct-extras measurement (2026-12-26), this cycle.
     * [directSetupSmsSegments] is an attribution subset of
     * [internalSegments] (the DIRECT_SETUP breakdown bucket),
     * never an addition. [directExtrasCarried] counts extras
     * (typing/presence/read) carried over a direct connection
     * instead of SMS. [directConnectedMinutes] is total
     * direct-connected time in whole minutes, summed across
     * peers. [fallbackExtrasSmsSegments] is an attribution
     * subset of [internalSegments]: extras that fell back to
     * SMS (already inside the presence/typing/read buckets).
     * [fallbackExtrasSuppressed] counts extras skipped
     * because no direct connection was available and the SMS
     * fallback was off.
     */
    val directSetupSmsSegments: Long = 0L,
    val directExtrasCarried: Long = 0L,
    /** Edit/delete mutations acked over direct instead of SMS. */
    val directMutationsCarried: Long = 0L,
    /** 1:1 texts acked over direct instead of encrypted SMS fragments. */
    val directTextsCarried: Long = 0L,
    /** 1:1 reactions acked over direct instead of an encrypted SMS. */
    val directReactionsCarried: Long = 0L,
    /** Group fragment sets a member acked over direct (zero SMS). */
    val directGroupCarried: Long = 0L,
    /** Media dispatches (one MMS unit / HD chunk) acked over direct. */
    val directMediaCarried: Long = 0L,
    /** Ciphertext media bytes acked over direct. */
    val directMediaBytesCarried: Long = 0L,
    /** Direct-eligible media dispatches that fell back to MMS once. */
    val directMediaFallbacks: Long = 0L,
    val directConnectedMinutes: Long = 0L,
    val fallbackExtrasSmsSegments: Long = 0L,
    val fallbackExtrasSuppressed: Long = 0L,
) {
    /** Total encrypted media files sent, all kinds. */
    val encryptedMediaTotal: Long get() = encryptedMediaSent.values.sum()

    /** Encrypted-communication segments only (excludes plain SMS). */
    val encryptedSegments: Long
        get() = userMessageSegments + internalSegments + mediaKeySegments

    /** Grand carrier-facing SMS total: plain + every encrypted bucket. */
    val totalSegments: Long get() = plainSegments + encryptedSegments

    /** Automatic segments of one [bucket] kind (0 when none). */
    fun internalSegments(bucket: InternalSignalBucket): Long =
        internalBreakdown[bucket] ?: 0L

    /** Handshake & keys aggregate: every detailed sub-bucket. */
    val handshakeKeySegments: Long
        get() = InternalSignalBucket.entries
            .filter { it in HANDSHAKE_BUCKETS }
            .sumOf { internalSegments(it) }

    companion object {
        /** Sub-buckets summed into the Handshake & keys row. */
        val HANDSHAKE_BUCKETS: Set<InternalSignalBucket> = setOf(
            InternalSignalBucket.PROBES,
            InternalSignalBucket.BUNDLES,
            InternalSignalBucket.CAPABILITY,
            InternalSignalBucket.GROUP_KEYS,
            InternalSignalBucket.KEY_REQUESTS,
            InternalSignalBucket.STATUS_REQUESTS,
            InternalSignalBucket.HANDSHAKE_LEGACY,
        )
    }

    /**
     * Encrypted MESSAGE segments per encrypted message sent (0
     * when none sent yet) — how many fragments one message
     * takes, nothing else. Plain SMS, automatic signals and
     * media keys are all excluded: folding the automatic
     * traffic in read as "260 segments per message" for one
     * emoji after a day of presence heartbeats (2026-12-16),
     * which says nothing about the message itself. The
     * automatic spend has its own rows ([internalBreakdown]).
     */
    val averageSegmentsPerMessage: Double
        get() = if (encryptedMessagesSent == 0L) {
            0.0
        } else {
            userMessageSegments.toDouble() / encryptedMessagesSent.toDouble()
        }
}

/**
 * Local-only diagnostic counter (Kristin, 2026-12-15, after Mint's
 * 20,000 SMS/month cap; plain SMS added 2026-12-16): how many SMS
 * segments Relay dispatched in total this carrier cycle, split into
 * plain SMS and the encrypted-communication buckets.
 *
 * Semantics, exactly: a segment is counted when the radio call
 * (`sendDataMessage` / `sendTextMessage` / fragment
 * `sendMultipartTextMessage`) returns without throwing — i.e.
 * radio-accepted for dispatch. It is NOT carrier-delivered proof:
 * a segment the carrier later blocks was still submitted and may
 * still count against a carrier cap, which is the number this
 * diagnostic exists to approximate. A synchronous radio refusal
 * (throw) is not counted. A retry that actually retransmits counts
 * again, because the carrier sees it again.
 *
 * Coverage: every `RLY1:` fragment and data-SMS packet goes through
 * the two hooks that call [recordSegment] (the fragment sender in
 * this module and the E2E data/text sender in the app module), so
 * encrypted texts, reactions/edits/deletes, media keys, sender-key
 * distributions, key/chunk requests, probes/bundles/capability,
 * presence/typing/read receipts, profile/avatar chunks and boot
 * packets are all counted. Plain SMS parts are counted in their
 * own bucket by the plain sender hook, once per radio part and
 * recipient, with no overlap with encrypted fragments. MMS is
 * counted separately in [EncryptedSmsSnapshot.mmsDispatched] and
 * never added to the SMS total.
 *
 * Per-address attribution is kept alongside the totals so a
 * conversation's Details screen can show its own number (a group
 * sums its members; each member segment is attributed to that
 * member, matching what the carrier sees).
 *
 * Persistence: one small file in app-private storage, rewritten on
 * each increment (segments are at most a few per second even in a
 * burst, and the file is a few hundred bytes). The counting cycle
 * aligns to the carrier's month (Kristin, 2026-12-15): it resets
 * automatically on a user-chosen day of month ([setResetDay],
 * default the 1st = calendar month), and [reset] zeroes now and
 * re-anchors the cycle to today, so resetting on the carrier's
 * refill day keeps every later cycle aligned. Nothing leaves the
 * device — no upload, no analytics.
 */
@Singleton
class EncryptedSmsCounter internal constructor(
    private val file: File?,
    private val today: () -> LocalDate,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        File(context.filesDir, FILE_NAME),
        LocalDate::now,
    )

    private var month: String = currentMonth()
    private var resetDay: Int = 1
    private var cycleStart: LocalDate = today().withDayOfMonth(1)
    private var plainSegments = 0L
    private var userMessageSegments = 0L
    private var internalSegments = 0L
    private var mediaKeySegments = 0L
    private var mmsDispatched = 0L
    private var avatarMmsDispatched = 0L
    private var encryptedMessagesSent = 0L
    private val encryptedMediaByKind = mutableMapOf<EncryptedMediaKind, Long>()
    private val internalByBucket = mutableMapOf<InternalSignalBucket, Long>()
    private val perAddress = mutableMapOf<String, Long>()
    private var repairRuns = 0L
    private var repairAttempted = 0L
    private var repairRecovered = 0L
    private var repairFailed = 0L
    private var repairSmsSegments = 0L
    private var repairFeedDepth = 0
    private var directExtrasCarried = 0L
    private var directMutationsCarried = 0L
    private var directTextsCarried = 0L
    private var directReactionsCarried = 0L
    private var directGroupCarried = 0L
    private var directMediaCarried = 0L
    private var directMediaBytesCarried = 0L
    private var directMediaFallbacks = 0L

    // Milliseconds, so short connections still accumulate;
    // the snapshot exposes whole minutes.
    private var directConnectedMs = 0L
    private var fallbackExtrasSmsSegments = 0L
    private var fallbackExtrasSuppressed = 0L

    init {
        load()
    }

    /**
     * Counts one radio-accepted SMS segment to [address].
     * [bucket] names the signal kind for an
     * [EncryptedSmsCategory.INTERNAL] segment (the breakdown
     * rows); an internal segment recorded without one lands
     * in [InternalSignalBucket.OTHER] so the rows always sum
     * to the automatic total. Ignored for other categories.
     */
    @Synchronized
    fun recordSegment(
        category: EncryptedSmsCategory,
        address: String,
        bucket: InternalSignalBucket? = null,
    ) {
        rollCycleIfNeeded()
        when (category) {
            EncryptedSmsCategory.PLAIN_SMS -> plainSegments++
            EncryptedSmsCategory.USER_MESSAGE -> userMessageSegments++
            EncryptedSmsCategory.INTERNAL -> {
                internalSegments++
                val kind = bucket ?: InternalSignalBucket.OTHER
                internalByBucket[kind] = (internalByBucket[kind] ?: 0L) + 1L
            }
            EncryptedSmsCategory.MEDIA_KEY -> mediaKeySegments++
        }
        val key = address.canonicalPhone()
        if (key.isNotEmpty()) perAddress[key] = (perAddress[key] ?: 0L) + 1L
        // Causal canary: only a segment dispatched while a
        // repair feed call is executing is attributed to
        // repair. The old whole-pass total delta blamed
        // unrelated presence/profile sends that happened
        // during a long historical scan.
        if (repairFeedDepth > 0) repairSmsSegments++
        persist()
    }

    /**
     * Counts one dispatched encrypted message (a text/reply whose
     * fragments all went out; a group message counts once per
     * member dispatch, matching the segment attribution).
     */
    /** Counts one dispatched encrypted media file of [kind]. */
    @Synchronized
    fun recordEncryptedMedia(kind: EncryptedMediaKind) {
        rollCycleIfNeeded()
        encryptedMediaByKind[kind] = (encryptedMediaByKind[kind] ?: 0L) + 1L
        persist()
    }

    @Synchronized
    fun recordEncryptedMessage() {
        rollCycleIfNeeded()
        encryptedMessagesSent++
        persist()
    }

    /** Marks entry into one repair-fed decrypt call. */
    @Synchronized
    fun beginRepairFeed() {
        repairFeedDepth++
    }

    /** Marks exit from one repair-fed decrypt call. */
    @Synchronized
    fun endRepairFeed() {
        repairFeedDepth = (repairFeedDepth - 1).coerceAtLeast(0)
    }

    /**
     * Records one missed-encrypted repair pass (see
     * [EncryptedSmsSnapshot.repairRuns]). [smsSegments] is
     * the SMS segments dispatched while the pass fed its
     * sets — repair sends nothing by design, so any nonzero
     * value is a bug made visible, not a cost to budget.
     */
    @Synchronized
    fun recordRepairRun(
        attempted: Long,
        recovered: Long,
        failed: Long,
        smsSegments: Long,
    ) {
        rollCycleIfNeeded()
        repairRuns++
        repairAttempted += attempted.coerceAtLeast(0L)
        repairRecovered += recovered.coerceAtLeast(0L)
        repairFailed += failed.coerceAtLeast(0L)
        repairSmsSegments += smsSegments.coerceAtLeast(0L)
        persist()
    }

    /**
     * Counts one radio-accepted direct-connection setup SMS
     * segment to [address]: an automatic segment in the
     * DIRECT_SETUP bucket, so it is inside the automatic and
     * grand totals and the per-address attribution, exactly
     * like every other signaling segment.
     */
    @Synchronized
    fun recordDirectSetupSegment(address: String) {
        recordSegment(
            EncryptedSmsCategory.INTERNAL,
            address,
            InternalSignalBucket.DIRECT_SETUP,
        )
    }

    /** Counts one extra carried over a direct connection. */
    @Synchronized
    fun recordDirectExtraCarried() {
        rollCycleIfNeeded()
        directExtrasCarried++
        persist()
    }

    /** Counts one edit/delete acked over a direct connection. */
    @Synchronized
    fun recordDirectMutationCarried() {
        rollCycleIfNeeded()
        directMutationsCarried++
        persist()
    }

    /**
     * Counts one 1:1 text acked over a direct connection.
     * Acked only: a text that fell back to SMS is counted in
     * the user-message segments like any encrypted text, and
     * counting it here too would claim a saving that never
     * happened.
     */
    @Synchronized
    fun recordDirectTextCarried() {
        rollCycleIfNeeded()
        directTextsCarried++
        persist()
    }

    /**
     * Counts one 1:1 reaction acked over a direct
     * connection. Acked only: a reaction that fell back
     * to SMS is counted in the encrypted segments like
     * any encrypted reaction, never as a saving that did
     * not happen.
     */
    @Synchronized
    fun recordDirectReactionCarried() {
        rollCycleIfNeeded()
        directReactionsCarried++
        persist()
    }

    /**
     * Counts one group fragment set a member acked over
     * their direct channel. Acked only, per member: a
     * member who fell back to encrypted SMS fragments is
     * counted in the encrypted segments, never as a saving.
     */
    @Synchronized
    fun recordDirectGroupCarried() {
        rollCycleIfNeeded()
        directGroupCarried++
        persist()
    }

    /**
     * Counts one media dispatch acked over a direct
     * connection (one MMS unit, or one HD chunk) and its
     * ciphertext bytes. Acked only, like direct texts: a
     * dispatch that fell back to MMS is counted by
     * [recordDirectMediaFallback] and the MMS counter, never
     * as a saving that did not happen.
     */
    @Synchronized
    fun recordDirectMediaCarried(bytes: Long) {
        rollCycleIfNeeded()
        directMediaCarried++
        directMediaBytesCarried += bytes.coerceAtLeast(0L)
        persist()
    }

    /**
     * Counts one direct-eligible media dispatch that fell
     * back to its single MMS (attempt failed, refused, or
     * dropped before the ack). Ordinary MMS to a peer
     * without direct-media capability never counts here.
     */
    @Synchronized
    fun recordDirectMediaFallback() {
        rollCycleIfNeeded()
        directMediaFallbacks++
        persist()
    }

    /**
     * Adds one direct connection's lifetime (or one elapsed
     * slice of a live one) to the connected-time total.
     * Summed across peers; negative values count as zero.
     */
    @Synchronized
    fun recordDirectConnectedDuration(durationMs: Long) {
        rollCycleIfNeeded()
        directConnectedMs += durationMs.coerceAtLeast(0L)
        persist()
    }

    /**
     * Counts one radio-accepted fallback-extra SMS segment
     * to [address]: an automatic segment in its signal
     * [bucket] (presence/typing/read), plus the fallback
     * attribution, so the fallback row names what the SMS
     * fallback spent without double-counting the total.
     */
    @Synchronized
    fun recordFallbackExtraSegment(
        address: String,
        bucket: InternalSignalBucket,
    ) {
        rollCycleIfNeeded()
        fallbackExtrasSmsSegments++
        recordSegment(EncryptedSmsCategory.INTERNAL, address, bucket)
    }

    /**
     * Attribution only for one radio-accepted fallback extra:
     * the segment itself was already counted by the data-SMS
     * sender in its signal bucket, so this increments only
     * the fallback row (never the totals again).
     */
    @Synchronized
    fun recordFallbackExtraAttribution() {
        rollCycleIfNeeded()
        fallbackExtrasSmsSegments++
        persist()
    }

    /**
     * Counts one extra skipped because no direct connection
     * was available and the SMS fallback was off.
     */
    @Synchronized
    fun recordFallbackExtraSuppressed() {
        rollCycleIfNeeded()
        fallbackExtrasSuppressed++
        persist()
    }

    /** Counts one dispatched MMS (kept apart from the SMS segment total). */
    @Synchronized
    fun recordMms(avatar: Boolean = false) {
        rollCycleIfNeeded()
        mmsDispatched++
        if (avatar) avatarMmsDispatched++
        persist()
    }

    /** This month's totals (rolling the month first if it changed). */
    @Synchronized
    fun snapshot(): EncryptedSmsSnapshot {
        rollCycleIfNeeded()
        return EncryptedSmsSnapshot(
            month = month,
            plainSegments = plainSegments,
            userMessageSegments = userMessageSegments,
            internalSegments = internalSegments,
            mediaKeySegments = mediaKeySegments,
            mmsDispatched = mmsDispatched,
            avatarMmsDispatched = avatarMmsDispatched,
            encryptedMessagesSent = encryptedMessagesSent,
            encryptedMediaSent = EncryptedMediaKind.entries.associateWith {
                encryptedMediaByKind[it] ?: 0L
            },
            internalBreakdown = InternalSignalBucket.entries.associateWith {
                internalByBucket[it] ?: 0L
            },
            cycleStart = cycleStart,
            nextReset = nextResetDate(),
            resetDay = resetDay,
            perAddressSegments = perAddress.toMap(),
            repairRuns = repairRuns,
            repairAttempted = repairAttempted,
            repairRecovered = repairRecovered,
            repairFailed = repairFailed,
            repairSmsSegments = repairSmsSegments,
            directSetupSmsSegments =
            internalByBucket[InternalSignalBucket.DIRECT_SETUP] ?: 0L,
            directExtrasCarried = directExtrasCarried,
            directMutationsCarried = directMutationsCarried,
            directTextsCarried = directTextsCarried,
            directReactionsCarried = directReactionsCarried,
            directGroupCarried = directGroupCarried,
            directMediaCarried = directMediaCarried,
            directMediaBytesCarried = directMediaBytesCarried,
            directMediaFallbacks = directMediaFallbacks,
            directConnectedMinutes = directConnectedMs / 60_000L,
            fallbackExtrasSmsSegments = fallbackExtrasSmsSegments,
            fallbackExtrasSuppressed = fallbackExtrasSuppressed,
        )
    }

    /**
     * Segments attributed to [addresses] this cycle (a group
     * sums its members). Canonical duplicates count once —
     * the same member listed as `+1…` and `1…` is one member.
     */
    @Synchronized
    fun segmentsFor(addresses: Collection<String>): Long {
        rollCycleIfNeeded()
        return addresses.map { it.canonicalPhone() }.distinct()
            .sumOf { perAddress[it] ?: 0L }
    }

    /**
     * Manual reset: zeroes the counts and re-anchors the cycle
     * to today — the reset day becomes today's day of month, so
     * resetting on the carrier's refill day aligns every later
     * automatic reset with the carrier month.
     */
    @Synchronized
    fun reset() {
        val now = today()
        month = currentMonth()
        cycleStart = now
        resetDay = now.dayOfMonth
        clearCounts()
        persist()
    }

    /**
     * Sets the day of month the cycle resets on (1–31, clamped
     * to the last day in short months). Counts are NOT zeroed:
     * the current cycle runs until the next reset date, so the
     * day can be picked ahead of the carrier's refill.
     */
    @Synchronized
    fun setResetDay(day: Int) {
        resetDay = day.coerceIn(1, 31)
        // A reset day already passed this month must not zero
        // the counts on the spot: the cycle re-anchors to that
        // date (counts kept) and next resets next month.
        val now = today()
        val thisMonth = resetDateIn(now)
        if (!thisMonth.isAfter(now) && thisMonth.isAfter(cycleStart)) {
            cycleStart = thisMonth
        }
        persist()
    }

    private fun currentMonth(): String = today().format(MONTH_FORMAT)

    /** The reset date in [date]'s month for [resetDay] (clamped). */
    private fun resetDateIn(date: LocalDate): LocalDate =
        date.withDayOfMonth(minOf(resetDay, date.lengthOfMonth()))

    /** First reset date strictly after the current cycle start. */
    private fun nextResetDate(): LocalDate {
        val candidate = resetDateIn(cycleStart)
        return if (candidate.isAfter(cycleStart)) {
            candidate
        } else {
            resetDateIn(cycleStart.plusMonths(1))
        }
    }

    private fun rollCycleIfNeeded() {
        val now = today()
        if (!now.isBefore(nextResetDate())) {
            // Latest reset date on or before today starts the
            // new cycle (a phone off for months lands in the
            // current cycle, not a stale one).
            val thisMonth = resetDateIn(now)
            cycleStart = if (!thisMonth.isAfter(now)) {
                thisMonth
            } else {
                resetDateIn(now.minusMonths(1))
            }
            month = currentMonth()
            clearCounts()
            persist()
        }
    }

    private fun clearCounts() {
        plainSegments = 0L
        userMessageSegments = 0L
        internalSegments = 0L
        mediaKeySegments = 0L
        mmsDispatched = 0L
        avatarMmsDispatched = 0L
        encryptedMessagesSent = 0L
        encryptedMediaByKind.clear()
        internalByBucket.clear()
        perAddress.clear()
        repairRuns = 0L
        repairAttempted = 0L
        repairRecovered = 0L
        repairFailed = 0L
        repairSmsSegments = 0L
        directExtrasCarried = 0L
        directMutationsCarried = 0L
        directTextsCarried = 0L
        directReactionsCarried = 0L
        directGroupCarried = 0L
        directMediaCarried = 0L
        directMediaBytesCarried = 0L
        directMediaFallbacks = 0L
        directConnectedMs = 0L
        fallbackExtrasSmsSegments = 0L
        fallbackExtrasSuppressed = 0L
    }

    private fun load() {
        val lines = runCatching { file?.readLines() }.getOrNull() ?: return
        for (line in lines) {
            val parts = line.split('\t')
            if (!loadScalar(parts) && !loadBreakdown(parts) &&
                !loadRepairCount(parts)
            ) {
                loadDirectCount(parts)
            }
        }
        // A pre-cycle file (calendar month only) migrates to a
        // cycle starting on the 1st of its month; a file whose
        // cycle has ended reads as a fresh cycle.
        // Counts accumulated before the per-kind breakdown
        // existed (or any shortfall in it) are unattributed:
        // they land in OTHER so the breakdown rows sum to the
        // automatic total instead of silently under-reporting.
        val unattributed = internalSegments - internalByBucket.values.sum()
        if (unattributed > 0L) {
            internalByBucket[InternalSignalBucket.OTHER] =
                (internalByBucket[InternalSignalBucket.OTHER] ?: 0L) + unattributed
        }
        if (lines.none { it.startsWith("cycleStart\t") }) {
            cycleStart = runCatching {
                LocalDate.parse("$month-01")
            }.getOrDefault(cycleStart)
        }
        rollCycleIfNeeded()
    }

    /** One scalar line from the counter file; false if not scalar. */
    private fun loadScalar(parts: List<String>): Boolean {
        when (parts.firstOrNull()) {
            "month" -> month = parts.getOrNull(1) ?: month
            "resetDay" -> {
                resetDay = (parts.getOrNull(1)?.toIntOrNull() ?: 1).coerceIn(1, 31)
            }
            "cycleStart" -> {
                cycleStart =
                    parts.getOrNull(1)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                        ?: cycleStart
            }
            "plain" -> plainSegments = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            "user" -> userMessageSegments = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            "internal" -> internalSegments = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            "mediaKey" -> mediaKeySegments = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            "mms" -> mmsDispatched = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            "avatarMms" -> avatarMmsDispatched = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            "messages" -> encryptedMessagesSent = parts.getOrNull(1)?.toLongOrNull() ?: 0L
            else -> return false
        }
        return true
    }

    /** One breakdown line from the counter file; false if not one. */
    private fun loadBreakdown(parts: List<String>): Boolean {
        when (parts.firstOrNull()) {
            "mediaKind" -> {
                val kind = parts.getOrNull(1)?.let { name ->
                    EncryptedMediaKind.entries.firstOrNull { it.name == name }
                }
                val count = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                if (kind != null && count > 0L) encryptedMediaByKind[kind] = count
            }
            "internalKind" -> {
                val bucket = parts.getOrNull(1)?.let { name ->
                    if (name == "HANDSHAKE_KEYS") {
                        InternalSignalBucket.HANDSHAKE_LEGACY
                    } else {
                        InternalSignalBucket.entries.firstOrNull { it.name == name }
                    }
                }
                val count = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                if (bucket != null && count > 0L) internalByBucket[bucket] = count
            }
            "addr" -> {
                val address = parts.getOrNull(1).orEmpty()
                val count = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                if (address.isNotEmpty() && count > 0L) perAddress[address] = count
            }
            else -> return false
        }
        return true
    }

    /** One repair-stat line from the counter file (see [load]). */
    private fun loadRepairCount(parts: List<String>): Boolean {
        val count = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        when (parts.firstOrNull()) {
            "repairRuns" -> repairRuns = count
            "repairAttempted" -> repairAttempted = count
            "repairRecovered" -> repairRecovered = count
            "repairFailed" -> repairFailed = count
            "repairSms" -> repairSmsSegments = count
            else -> return false
        }
        return true
    }

    /**
     * One direct-extras line from the counter file (see
     * [load]). Absent in files from before direct extras
     * existed: every count reads as zero. Setup segments
     * need no line of their own — they persist as the
     * DIRECT_SETUP internalKind bucket.
     */
    private fun loadDirectCount(parts: List<String>) {
        val count = (parts.getOrNull(1)?.toLongOrNull() ?: 0L)
            .coerceAtLeast(0L)
        when (parts.firstOrNull()) {
            "directExtrasCarried" -> directExtrasCarried = count
            "directMutationsCarried" -> directMutationsCarried = count
            "directTextsCarried" -> directTextsCarried = count
            "directReactionsCarried" -> directReactionsCarried = count
            "directGroupCarried" -> directGroupCarried = count
            "directMediaCarried" -> directMediaCarried = count
            "directMediaBytesCarried" -> directMediaBytesCarried = count
            "directMediaFallbacks" -> directMediaFallbacks = count
            "directConnectedMs" -> directConnectedMs = count
            "fallbackExtrasSms" -> fallbackExtrasSmsSegments = count
            "fallbackExtrasSuppressed" -> fallbackExtrasSuppressed = count
        }
    }

    private fun persist() {
        val target = file ?: return
        runCatching {
            val text = buildString {
                append("month\t").append(month).append('\n')
                append("resetDay\t").append(resetDay).append('\n')
                append("cycleStart\t").append(cycleStart).append('\n')
                append("plain\t").append(plainSegments).append('\n')
                append("user\t").append(userMessageSegments).append('\n')
                append("internal\t").append(internalSegments).append('\n')
                append("mediaKey\t").append(mediaKeySegments).append('\n')
                append("mms\t").append(mmsDispatched).append('\n')
                append("avatarMms\t").append(avatarMmsDispatched).append('\n')
                append("messages\t").append(encryptedMessagesSent).append('\n')
                append("repairRuns\t").append(repairRuns).append('\n')
                append("repairAttempted\t").append(repairAttempted).append('\n')
                append("repairRecovered\t").append(repairRecovered).append('\n')
                append("repairFailed\t").append(repairFailed).append('\n')
                append("repairSms\t").append(repairSmsSegments).append('\n')
                append("directExtrasCarried\t").append(directExtrasCarried)
                    .append('\n')
                append("directMutationsCarried\t")
                    .append(directMutationsCarried).append('\n')
                append("directTextsCarried\t")
                    .append(directTextsCarried).append('\n')
                append("directReactionsCarried\t")
                    .append(directReactionsCarried).append('\n')
                append("directGroupCarried\t")
                    .append(directGroupCarried).append('\n')
                append("directMediaCarried\t")
                    .append(directMediaCarried).append('\n')
                append("directMediaBytesCarried\t")
                    .append(directMediaBytesCarried).append('\n')
                append("directMediaFallbacks\t")
                    .append(directMediaFallbacks).append('\n')
                append("directConnectedMs\t").append(directConnectedMs)
                    .append('\n')
                append("fallbackExtrasSms\t")
                    .append(fallbackExtrasSmsSegments).append('\n')
                append("fallbackExtrasSuppressed\t")
                    .append(fallbackExtrasSuppressed).append('\n')
                for (kind in EncryptedMediaKind.entries) {
                    append("mediaKind\t").append(kind.name).append('\t')
                        .append(encryptedMediaByKind[kind] ?: 0L).append('\n')
                }
                for (bucket in InternalSignalBucket.entries) {
                    append("internalKind\t").append(bucket.name).append('\t')
                        .append(internalByBucket[bucket] ?: 0L).append('\n')
                }
                for ((address, count) in perAddress) {
                    append("addr\t").append(address).append('\t').append(count).append('\n')
                }
            }
            val tmp = File(target.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                target.writeText(text)
                tmp.delete()
            }
        }
    }

    private companion object {
        const val FILE_NAME = "encrypted-sms-counter.tsv"
        val MONTH_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM")
    }
}
