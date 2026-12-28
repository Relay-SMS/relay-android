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
 * Kristin 2026-12-28 — the thirteen keyword message effects and when each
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
}

/** The slice of a message the opening decision reads. */
data class MessageEffectCandidate(
    val id: Long,
    val body: String,
    val incoming: Boolean,
    val read: Boolean,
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
 * Renders the thirteen effect overlays for one thread and decides when
 * each plays. [messages] is the loaded window (newest last);
 * [messagesLoaded] separates a still-loading thread from a loaded
 * empty one, so the opening decision waits for the first window —
 * which still carries the unread flags, because mark-read is
 * deferred past the open transition — instead of evaluating an
 * empty list and missing the unread match.
 *
 * The opening decision runs once per resume episode: first entry,
 * and again when returning to a thread that stayed composed behind
 * another screen or a stopped app, where a message that arrived
 * meanwhile is still unread and has not played. Live plays require
 * the thread resumed, so an arrival while covered waits for the
 * opening decision on return instead of playing unseen.
 */
@Composable
fun MessageEffectsHost(
    conversationId: Long,
    messages: List<Message>,
    messagesLoaded: Boolean,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val store = remember(context) { MessageEffectPlayedStore(context) }
    val reduceMotion = remember(context) {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }
    var playTokens by remember(conversationId) {
        mutableStateOf<Map<MessageEffectKind, Long>>(emptyMap())
    }
    var resumed by remember(conversationId) { mutableStateOf(false) }
    var openingEvaluated by remember(conversationId) { mutableStateOf(false) }
    var newestSeenId by remember(conversationId) { mutableLongStateOf(0L) }

    LifecycleResumeEffect(conversationId) {
        resumed = true
        onPauseOrDispose {
            resumed = false
            openingEvaluated = false
        }
    }

    // Opening: once per resume episode, after the first window lands.
    LaunchedEffect(resumed, messagesLoaded, messages) {
        if (!resumed || !messagesLoaded || openingEvaluated) return@LaunchedEffect
        openingEvaluated = true
        newestSeenId = messages.maxOfOrNull { it.id } ?: 0L
        val candidates = messages.map {
            MessageEffectCandidate(
                id = it.id,
                body = it.body,
                incoming = it.isIncoming,
                read = it.read,
            )
        }
        val watermarks = openingMessageEffectWatermarks(candidates)
        val toPlay = openingMessageEffects(
            candidates = candidates,
            playedThrough = store.playedThrough(conversationId),
            enabled = enabled,
            reduceMotion = reduceMotion,
        )
        // Record before playing: a death mid-animation must not
        // replay on the next open, and a suppressed opening records
        // too, so it cannot surface later once the toggle flips.
        store.record(conversationId, watermarks)
        if (toPlay.isNotEmpty()) {
            playTokens = playTokens + toPlay.associateWith { kind ->
                playToken(kind, watermarks[kind] ?: newestSeenId)
            }
        }
    }

    // Live: a newer message than the opening snapshot, while resumed.
    val newest = messages.lastOrNull()
    LaunchedEffect(resumed, openingEvaluated, newest?.id) {
        if (!resumed || !openingEvaluated || newest == null) return@LaunchedEffect
        if (newest.id <= newestSeenId) return@LaunchedEffect
        newestSeenId = newest.id
        val matching = messageEffectsFor(newest.body)
        if (matching.isEmpty()) return@LaunchedEffect
        // A newer window page can surface an old matching message
        // the opening snapshot never saw; the watermark keeps one
        // that already played or was suppressed from replaying here.
        val playedThrough = store.playedThrough(conversationId)
        store.record(
            conversationId,
            matching.associateWith { newest.id },
        )
        val toPlay = liveMessageEffects(newest.body, enabled, reduceMotion)
            .filterTo(mutableSetOf()) { kind ->
                newest.id > (playedThrough[kind] ?: 0L)
            }
        if (toPlay.isNotEmpty()) {
            playTokens = playTokens + toPlay.associateWith { kind ->
                playToken(kind, newest.id)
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
}

/** A distinct, non-zero token per effect play, doubling as its seed. */
private fun playToken(kind: MessageEffectKind, messageId: Long): Long =
    messageId * 16L + kind.ordinal + 1L
