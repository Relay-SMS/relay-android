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

/** Which encrypted-communication bucket one dispatched SMS segment belongs to. */
enum class EncryptedSmsCategory {
    /** User encrypted message fragments (texts, reactions, edits, deletes). */
    USER_MESSAGE,

    /** Automatic/internal signals: presence, typing, receipts, probes, profile, keys requests. */
    INTERNAL,

    /** Media/transfer key fragments accompanying MMS media. */
    MEDIA_KEY,
}

/** One cycle's local diagnostic totals. MMS is tracked separately, never as SMS. */
data class EncryptedSmsSnapshot(
    val month: String,
    val userMessageSegments: Long,
    val internalSegments: Long,
    val mediaKeySegments: Long,
    val mmsDispatched: Long,
    val encryptedMessagesSent: Long = 0L,
    /** First day of the current counting cycle (carrier-aligned). */
    val cycleStart: LocalDate = LocalDate.now().withDayOfMonth(1),
    /** Day the counts next reset automatically. */
    val nextReset: LocalDate = cycleStart.plusMonths(1),
    /** Day of month the cycle resets on (clamped in short months). */
    val resetDay: Int = 1,
) {
    val totalSegments: Long get() = userMessageSegments + internalSegments + mediaKeySegments

    /** Total segments per encrypted message sent (0 when none sent yet). */
    val averageSegmentsPerMessage: Double
        get() = if (encryptedMessagesSent == 0L) {
            0.0
        } else {
            totalSegments.toDouble() / encryptedMessagesSent.toDouble()
        }
}

/**
 * Local-only diagnostic counter (Kristin, 2026-12-15, after Mint's
 * 20,000 SMS/month cap): how many SMS segments Relay dispatched for
 * encrypted communication this calendar month.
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
 * packets are all counted. Plain SMS is never counted. MMS is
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
    private var userMessageSegments = 0L
    private var internalSegments = 0L
    private var mediaKeySegments = 0L
    private var mmsDispatched = 0L
    private var encryptedMessagesSent = 0L
    private val perAddress = mutableMapOf<String, Long>()

    init {
        load()
    }

    /** Counts one radio-accepted encrypted SMS segment to [address]. */
    @Synchronized
    fun recordSegment(category: EncryptedSmsCategory, address: String) {
        rollCycleIfNeeded()
        when (category) {
            EncryptedSmsCategory.USER_MESSAGE -> userMessageSegments++
            EncryptedSmsCategory.INTERNAL -> internalSegments++
            EncryptedSmsCategory.MEDIA_KEY -> mediaKeySegments++
        }
        val key = address.canonicalPhone()
        if (key.isNotEmpty()) perAddress[key] = (perAddress[key] ?: 0L) + 1L
        persist()
    }

    /**
     * Counts one dispatched encrypted message (a text/reply whose
     * fragments all went out; a group message counts once per
     * member dispatch, matching the segment attribution).
     */
    @Synchronized
    fun recordEncryptedMessage() {
        rollCycleIfNeeded()
        encryptedMessagesSent++
        persist()
    }

    /** Counts one dispatched MMS (kept apart from the SMS segment total). */
    @Synchronized
    fun recordMms() {
        rollCycleIfNeeded()
        mmsDispatched++
        persist()
    }

    /** This month's totals (rolling the month first if it changed). */
    @Synchronized
    fun snapshot(): EncryptedSmsSnapshot {
        rollCycleIfNeeded()
        return EncryptedSmsSnapshot(
            month = month,
            userMessageSegments = userMessageSegments,
            internalSegments = internalSegments,
            mediaKeySegments = mediaKeySegments,
            mmsDispatched = mmsDispatched,
            encryptedMessagesSent = encryptedMessagesSent,
            cycleStart = cycleStart,
            nextReset = nextResetDate(),
            resetDay = resetDay,
        )
    }

    /** Segments attributed to [addresses] this month (a group sums its members). */
    @Synchronized
    fun segmentsFor(addresses: Collection<String>): Long {
        rollCycleIfNeeded()
        return addresses.sumOf { perAddress[it.canonicalPhone()] ?: 0L }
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
        userMessageSegments = 0L
        internalSegments = 0L
        mediaKeySegments = 0L
        mmsDispatched = 0L
        encryptedMessagesSent = 0L
        perAddress.clear()
    }

    private fun load() {
        val lines = runCatching { file?.readLines() }.getOrNull() ?: return
        for (line in lines) {
            val parts = line.split('\t')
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
                "user" -> userMessageSegments = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                "internal" -> internalSegments = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                "mediaKey" -> mediaKeySegments = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                "mms" -> mmsDispatched = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                "messages" -> encryptedMessagesSent = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                "addr" -> {
                    val address = parts.getOrNull(1).orEmpty()
                    val count = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                    if (address.isNotEmpty() && count > 0L) perAddress[address] = count
                }
            }
        }
        // A pre-cycle file (calendar month only) migrates to a
        // cycle starting on the 1st of its month; a file whose
        // cycle has ended reads as a fresh cycle.
        if (lines.none { it.startsWith("cycleStart\t") }) {
            cycleStart = runCatching {
                LocalDate.parse("$month-01")
            }.getOrDefault(cycleStart)
        }
        rollCycleIfNeeded()
    }

    private fun persist() {
        val target = file ?: return
        runCatching {
            val text = buildString {
                append("month\t").append(month).append('\n')
                append("resetDay\t").append(resetDay).append('\n')
                append("cycleStart\t").append(cycleStart).append('\n')
                append("user\t").append(userMessageSegments).append('\n')
                append("internal\t").append(internalSegments).append('\n')
                append("mediaKey\t").append(mediaKeySegments).append('\n')
                append("mms\t").append(mmsDispatched).append('\n')
                append("messages\t").append(encryptedMessagesSent).append('\n')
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
