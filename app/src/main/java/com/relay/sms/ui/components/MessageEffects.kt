/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.relay.sms.domain.model.Message

/**
 * Kristin 2026-12-28 — the fourteen keyword message effects and when each
 * one plays. A matching message sent or received while the thread is
 * open plays live, and — her correction the same day — opening a
 * thread plays the effect for a matching message that has not been
 * read yet. No replays: once an effect has played (or been suppressed
 * by the Appearance toggle / system reduce-motion) for a message,
 * reopening the thread never plays it again.
 *
 * Read state alone cannot promise that: a message can trigger live,
 * or play on opening, and the process can die before the deferred
 * mark-read lands, leaving it unread for the next open. So the host
 * also records a durable per-conversation, per-effect watermark —
 * the highest message id that effect has already played or been
 * suppressed for — in [MessageEffectPlayedStore]. Opening plays an
 * effect only for an unread incoming match past its watermark.
 * Local only: no SMS, no network, nothing synced to linked devices
 * (desktop has no effects yet, a named parity gap; the tablet shares
 * this code and keeps its own watermarks).
 */
enum class MessageEffectKind(val trigger: (String) -> Boolean) {
    FIREWORKS(::fireworksTrigger),
    BIRTHDAY(::birthdayTrigger),
    VALENTINE(::valentineTrigger),
    GOOD_MORNING(::goodMorningTrigger),
    GOOD_NIGHT(::goodNightTrigger),
    EASTER(::easterTrigger),
    MOTHERS_DAY(::mothersDayTrigger),
    FATHERS_DAY(::fathersDayTrigger),
    THANKSGIVING(::thanksgivingTrigger),
    CHRISTMAS(::christmasTrigger),
    RESURRECTION_DAY(::resurrectionTrigger),
    SUMMER_BEACH(::summerTrigger),
    WINTER(::winterTrigger),
    GOOD_FRIDAY(::goodFridayTrigger),
}

/** The slice of a message the opening/live decisions read. */
data class MessageEffectCandidate(
    val id: Long,
    val body: String,
    val incoming: Boolean,
    val read: Boolean,
    val dateMillis: Long = 0L,
)

/** Every effect whose trigger phrases [body] contains. */
fun messageEffectsFor(body: String): Set<MessageEffectKind> =
    MessageEffectKind.entries.filterTo(mutableSetOf()) { it.trigger(body) }

/**
 * The effects to play when a thread opens: one per distinct effect
 * matched by an unread incoming message past that effect's
 * played-through watermark. Already-read and outgoing matches never
 * play on entry, however recent. Suppression (Appearance toggle off
 * or system reduce-motion) plays nothing; the caller still records
 * [openingMessageEffectWatermarks] so a suppressed opening cannot
 * become a later replay.
 */
fun openingMessageEffects(
    candidates: List<MessageEffectCandidate>,
    playedThrough: Map<MessageEffectKind, Long>,
    enabled: Boolean,
    reduceMotion: Boolean,
): Set<MessageEffectKind> {
    if (!enabled || reduceMotion) return emptySet()
    return openingMessageEffectWatermarks(candidates)
        .filterValues { newestId -> newestId > 0L }
        .filter { (kind, newestId) -> newestId > (playedThrough[kind] ?: 0L) }
        .keys
}

/**
 * Per effect, the newest unread incoming matching message id in
 * [candidates] — the watermark an opening records whether or not
 * the effect was allowed to play.
 */
fun openingMessageEffectWatermarks(
    candidates: List<MessageEffectCandidate>,
): Map<MessageEffectKind, Long> {
    val watermarks = mutableMapOf<MessageEffectKind, Long>()
    candidates
        .filter { it.incoming && !it.read }
        .forEach { candidate ->
            messageEffectsFor(candidate.body).forEach { kind ->
                val current = watermarks[kind] ?: 0L
                if (candidate.id > current) watermarks[kind] = candidate.id
            }
        }
    return watermarks
}

/**
 * The effects to play for a message sent or received while the
 * thread is open. Either direction counts, as before; suppression
 * plays nothing and the caller records the message id as that
 * effect's watermark either way.
 */
fun liveMessageEffects(
    body: String,
    enabled: Boolean,
    reduceMotion: Boolean,
): Set<MessageEffectKind> =
    if (!enabled || reduceMotion) emptySet() else messageEffectsFor(body)

/**
 * One live decision over every message that appeared (or whose body
 * filled in) since the opening snapshot: which effects play, seeded
 * by the newest matching message id, and the watermarks to record
 * whether or not they played.
 */
data class LiveMessageEffectDecision(
    val playMessageIds: Map<MessageEffectKind, Long>,
    val watermarks: Map<MessageEffectKind, Long>,
)

/**
 * Kristin 2026-12-28 — effects sometimes did not fire, with no
 * pattern, and sending the same text again worked. The live path
 * only ever examined the window's LAST row (the newest by date)
 * and only when its id beat every id in the opening snapshot, so
 * a matching message was silently swallowed whenever it was not
 * that row: two messages landing in one window emission (only the
 * last was checked), a message dated before the row above it
 * (delayed SMS, a peer clock ahead of this phone — the matching
 * send inserts mid-window and the last row never changes), or a
 * body that filled in after its row landed (same id, so the old
 * id-keyed effect never re-ran). The decision therefore runs over
 * ALL new/changed candidates past the opening baseline id —
 * position in the window and date order no longer matter — while
 * the baseline keeps older-page loads (ids at or below it) from
 * replaying history, and the watermark keeps a body fill-in from
 * replaying an effect that already played for that message.
 */
fun liveMessageEffectDecision(
    candidates: List<MessageEffectCandidate>,
    baselineMaxId: Long,
    playedThrough: Map<MessageEffectKind, Long>,
    enabled: Boolean,
    reduceMotion: Boolean,
): LiveMessageEffectDecision = messageEffectDecision(
    candidates.filter { it.id > baselineMaxId },
    playedThrough,
    enabled,
    reduceMotion,
)

/**
 * How far before the host composed a message in the opening window
 * may be dated and still count as having arrived while the thread
 * was opening. Carrier timestamps can lag arrival by a few
 * seconds; the watermark still stops any repeat.
 */
private const val OPENING_LIVE_SLACK_MS: Long = 10_000L

/**
 * The opening snapshot's live arrivals: a message sent or received
 * while the first window was still loading is already IN that
 * window, so the opening decision (unread incoming only) ignored
 * an outgoing match and the live path then treated it as seen —
 * sent right after opening, it never played. A match dated at or
 * after the host composed (minus [OPENING_LIVE_SLACK_MS] for
 * carrier-clock lag) that is not already handled as an unread
 * incoming opening play therefore plays live-style, once, under
 * the same watermark rule.
 */
fun openingLiveMessageEffectDecision(
    candidates: List<MessageEffectCandidate>,
    hostStartedAtMillis: Long,
    playedThrough: Map<MessageEffectKind, Long>,
    enabled: Boolean,
    reduceMotion: Boolean,
): LiveMessageEffectDecision = messageEffectDecision(
    candidates.filter { candidate ->
        candidate.dateMillis >= hostStartedAtMillis - OPENING_LIVE_SLACK_MS &&
            !(candidate.incoming && !candidate.read)
    },
    playedThrough,
    enabled,
    reduceMotion,
)

private fun messageEffectDecision(
    candidates: List<MessageEffectCandidate>,
    playedThrough: Map<MessageEffectKind, Long>,
    enabled: Boolean,
    reduceMotion: Boolean,
): LiveMessageEffectDecision {
    val watermarks = mutableMapOf<MessageEffectKind, Long>()
    candidates.forEach { candidate ->
        messageEffectsFor(candidate.body).forEach { kind ->
            val current = watermarks[kind] ?: 0L
            if (candidate.id > current) watermarks[kind] = candidate.id
        }
    }
    if (!enabled || reduceMotion) {
        return LiveMessageEffectDecision(emptyMap(), watermarks)
    }
    val playMessageIds = watermarks.filter { (kind, newestId) ->
        newestId > (playedThrough[kind] ?: 0L)
    }
    return LiveMessageEffectDecision(playMessageIds, watermarks)
}

/**
 * Durable played-through watermarks, one per conversation and
 * effect, in their own preferences file. Writes commit
 * synchronously: the whole point is surviving a process death
 * between an effect playing and the deferred mark-read landing,
 * and the write is a handful of longs.
 */
class MessageEffectPlayedStore(context: Context) {

    private val prefs =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun playedThrough(conversationId: Long): Map<MessageEffectKind, Long> =
        MessageEffectKind.entries.associateWith { kind ->
            prefs.getLong(key(conversationId, kind), 0L)
        }

    /** Advances each watermark in [watermarks]; never moves one back. */
    fun record(conversationId: Long, watermarks: Map<MessageEffectKind, Long>) {
        if (watermarks.isEmpty()) return
        val editor = prefs.edit()
        var changed = false
        watermarks.forEach { (kind, messageId) ->
            val key = key(conversationId, kind)
            if (messageId > prefs.getLong(key, 0L)) {
                editor.putLong(key, messageId)
                changed = true
            }
        }
        if (changed) editor.commit()
    }

    private fun key(conversationId: Long, kind: MessageEffectKind): String =
        "$conversationId:${kind.name}"

    private companion object {
        const val PREFS_NAME: String = "message-effects-played"
    }
}

/**
 * Renders the fourteen effect overlays for one thread and decides when
 * each plays. [messages] is the loaded window (newest by date last);
 * [messagesLoaded] separates a still-loading thread from a loaded
 * empty one, so the opening decision waits for the first window —
 * which still carries the unread flags, because mark-read is
 * deferred past the open transition — instead of evaluating an
 * empty list and missing the unread match. [windowAtTail] is false
 * while the window is anchored away from the newest messages
 * (search jump / paging newer): appearances then are paging, not
 * arrivals, so the decision defers until the tail is back.
 *
 * The opening decision runs once per composition. After it, every
 * window emission is diffed against the bodies already seen, and
 * each new or body-changed message past the opening baseline is a
 * live candidate wherever it sits in the window (see
 * [liveMessageEffectDecision] for the misses the old last-row-only
 * check caused). The seen set survives a pause, so a message that
 * arrived while the app was covered plays on return instead of
 * being swallowed by a fresh opening snapshot; live plays still
 * require the thread resumed, so nothing plays unseen.
 */
@Composable
fun MessageEffectsHost(
    conversationId: Long,
    messages: List<Message>,
    messagesLoaded: Boolean,
    enabled: Boolean,
    windowAtTail: Boolean = true,
) {
    val context = LocalContext.current
    val store = remember(context) { MessageEffectPlayedStore(context) }
    var playTokens by remember(conversationId) {
        mutableStateOf<Map<MessageEffectKind, Long>>(emptyMap())
    }
    var resumed by remember(conversationId) { mutableStateOf(false) }
    var openingEvaluated by remember(conversationId) { mutableStateOf(false) }
    var openingDeferredToTail by remember(conversationId) {
        mutableStateOf(false)
    }
    var baselineMaxId by remember(conversationId) { mutableLongStateOf(0L) }
    val seenBodies = remember(conversationId) { mutableMapOf<Long, String>() }
    val hostStartedAtMillis = remember(conversationId) {
        System.currentTimeMillis()
    }

    LifecycleResumeEffect(conversationId) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }

    LaunchedEffect(resumed, messagesLoaded, windowAtTail, messages, enabled) {
        if (!resumed || !messagesLoaded) return@LaunchedEffect
        // Read per decision, not remembered: flipping the system
        // animator scale while the thread is open takes effect on
        // the next message, not the next composition.
        val reduceMotion = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
        val candidates = messages.map { message ->
            MessageEffectCandidate(
                id = message.id,
                body = message.body,
                incoming = message.isIncoming,
                read = message.read,
                dateMillis = message.date,
            )
        }
        if (!windowAtTail) {
            // Anchored away from the tail: track what is loaded so
            // paging is never mistaken for arrivals, and run the
            // opening decision when the tail window returns.
            candidates.forEach { seenBodies[it.id] = it.body }
            openingDeferredToTail = true
            return@LaunchedEffect
        }
        if (!openingEvaluated || openingDeferredToTail) {
            val firstOpening = !openingEvaluated
            openingEvaluated = true
            openingDeferredToTail = false
            baselineMaxId = maxOf(
                baselineMaxId,
                candidates.maxOfOrNull { it.id } ?: 0L,
            )
            candidates.forEach { seenBodies[it.id] = it.body }
            val playedThrough = store.playedThrough(conversationId)
            val watermarks = openingMessageEffectWatermarks(candidates)
            val openingPlay = openingMessageEffects(
                candidates = candidates,
                playedThrough = playedThrough,
                enabled = enabled,
                reduceMotion = reduceMotion,
            ).associateWith { kind -> watermarks[kind] ?: baselineMaxId }
            // A match sent/received while the first window loaded
            // is already inside it; play it live-style (first
            // opening only — a return to the tail after anchoring
            // must not replay what was sent while looking away).
            val liveDuringOpen = if (firstOpening) {
                openingLiveMessageEffectDecision(
                    candidates = candidates,
                    hostStartedAtMillis = hostStartedAtMillis,
                    playedThrough = playedThrough,
                    enabled = enabled,
                    reduceMotion = reduceMotion,
                )
            } else {
                LiveMessageEffectDecision(emptyMap(), emptyMap())
            }
            // Record before playing: a death mid-animation must not
            // replay on the next open, and a suppressed opening
            // records too, so it cannot surface later once the
            // toggle flips.
            store.record(conversationId, watermarks)
            store.record(conversationId, liveDuringOpen.watermarks)
            val toPlay = openingPlay + liveDuringOpen.playMessageIds
            if (toPlay.isNotEmpty()) {
                playTokens = playTokens + toPlay.mapValues { (kind, id) ->
                    playToken(kind, id)
                }
            }
            return@LaunchedEffect
        }
        // Live: every message that appeared or whose body changed
        // since the last emission, wherever it sits in the window.
        val changed = candidates.filter { seenBodies[it.id] != it.body }
        candidates.forEach { seenBodies[it.id] = it.body }
        if (changed.isEmpty()) return@LaunchedEffect
        val decision = liveMessageEffectDecision(
            candidates = changed,
            baselineMaxId = baselineMaxId,
            playedThrough = store.playedThrough(conversationId),
            enabled = enabled,
            reduceMotion = reduceMotion,
        )
        store.record(conversationId, decision.watermarks)
        if (decision.playMessageIds.isNotEmpty()) {
            playTokens = playTokens +
                decision.playMessageIds.mapValues { (kind, id) ->
                    playToken(kind, id)
                }
        }
    }

    FireworksOverlay(playToken = playTokens[MessageEffectKind.FIREWORKS] ?: 0L)
    BirthdayOverlay(playToken = playTokens[MessageEffectKind.BIRTHDAY] ?: 0L)
    ValentineOverlay(playToken = playTokens[MessageEffectKind.VALENTINE] ?: 0L)
    GoodMorningOverlay(playToken = playTokens[MessageEffectKind.GOOD_MORNING] ?: 0L)
    GoodNightOverlay(playToken = playTokens[MessageEffectKind.GOOD_NIGHT] ?: 0L)
    EasterOverlay(playToken = playTokens[MessageEffectKind.EASTER] ?: 0L)
    MothersDayOverlay(playToken = playTokens[MessageEffectKind.MOTHERS_DAY] ?: 0L)
    FathersDayOverlay(playToken = playTokens[MessageEffectKind.FATHERS_DAY] ?: 0L)
    ThanksgivingOverlay(playToken = playTokens[MessageEffectKind.THANKSGIVING] ?: 0L)
    ChristmasOverlay(playToken = playTokens[MessageEffectKind.CHRISTMAS] ?: 0L)
    ResurrectionDayOverlay(playToken = playTokens[MessageEffectKind.RESURRECTION_DAY] ?: 0L)
    SummerBeachOverlay(playToken = playTokens[MessageEffectKind.SUMMER_BEACH] ?: 0L)
    WinterOverlay(playToken = playTokens[MessageEffectKind.WINTER] ?: 0L)
    GoodFridayOverlay(playToken = playTokens[MessageEffectKind.GOOD_FRIDAY] ?: 0L)
}

/** A distinct, non-zero token per effect play, doubling as its seed. */
private fun playToken(kind: MessageEffectKind, messageId: Long): Long =
    messageId * 16L + kind.ordinal + 1L
