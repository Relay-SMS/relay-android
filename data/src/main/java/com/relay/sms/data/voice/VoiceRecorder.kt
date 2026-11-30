package com.relay.sms.data.voice

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import com.relay.sms.core.result.AppError
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.SendingSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Records a single voice clip to a 3GP file in the app's private cache, suitable for
 * attaching to an outgoing MMS. The container is always 3GP (`audio/3gpp`) — what the
 * MMS path and the desktop's `extractAmrFrom3gp` expect — while the codec inside it
 * follows the Sending settings ([VoiceRecordingConfigResolver]): AMR-WB wideband
 * (16 kHz, 12.65 kbps) by default, AMR-NB narrowband (8 kHz, 12.2 kbps) when the
 * "Compatible voice format" switch is on. The encoder is the system encoder (mandated
 * by every Android version since 2.0); no third-party library is used.
 *
 * **v1.3.6** — format basculé AAC/MP4 (audio/mp4) → AMR-NB/3GP (audio/3gpp). Le format AAC,
 * pourtant techniquement supporté par les MMSC, était silencieusement rejeté par certaines
 * combinaisons (observé sur Redmi 9A Android 10 Go + Orange/SFR, 2026-05-16) : la bulle locale
 * s'affichait mais le PDU était refusé côté serveur, statut "non envoyé". AMR-NB est le codec
 * audio MMS historique universel (RFC 3267, OMA-MMS depuis 2002), accepté sans exception par
 * tous les MMSC + toutes les ROMs Android — c'est le codec utilisé par Mi Messages, Google
 * Messages legacy, Samsung Messages. Légère baisse de qualité (8 kHz mono 12.2 kbps fixe)
 * compensée par la compatibilité universelle ; reste totalement intelligible pour la voix
 * (référence : GSM-FR codec téléphonique standard 12.2 kbps).
 *
 * **Round 71** — default to better sound: the default codec is now AMR-WB (G.722.2,
 * wideband 16 kHz, mode 2 at 12.65 kbps — the standard HD-voice mode; see
 * [VoiceRecordingConfigResolver] for why mode 2 wins over the 23.85 kbps top mode
 * and why AAC stays rejected). The compat switch restores the exact v1.3.6 AMR-NB
 * values above. The length limit is now a switch too, OFF by default:
 *
 * Caps (applied ONLY when the "Limit voice message length" switch is ON):
 *   - duration: [MAX_DURATION_MS] (120 s)
 *   - file size: [MAX_SIZE_BYTES] (280 KB) — empirically the tightest cap shared by all
 *     French MMSCs (Free, Orange, SFR, Bouygues). AMR-NB 12.2 kbps × 120 s ≈ 183 KB,
 *     confortablement sous le cap ; AMR-WB 12.65 kbps × 120 s ≈ 190 KB, idem.
 *
 * With the limit OFF a recording runs until the user stops it — and can grow past the
 * carrier's 280 KB MMS cap. That is caught at SEND time, not here: the send path
 * refuses an over-cap clip with a visible error (see `ThreadViewModel.doSendVoice`
 * and `SendVoiceMmsUseCase.refusPrealable`), never a silent drop.
 *
 * Concurrency: only one recording at a time. A second [record] call while one is active emits
 * [Event.Failed] with [AppError.Telephony] "recorder busy" and closes immediately.
 *
 * Security:
 *   - Files live in [Context.getCacheDir]/voice_mms (app-private, not on external storage).
 *   - No content is logged — only timing/state.
 *   - [pruneOld] purges files older than 24 h. Caller is responsible for invoking it (typically
 *     on app start) so a forgotten draft does not linger on disk indefinitely.
 */
@Singleton
class VoiceRecorder @Inject constructor(
    @ApplicationContext private val context: Context,
    // Audit M-7 (v1.14.8) — Dispatcher injecté pour le ticker amplitude (cohérence avec
    // pattern projet `@DefaultDispatcher`). Avant : `Dispatchers.Default` statique non testable.
    @com.relay.sms.di.DefaultDispatcher private val defaultDispatcher: kotlinx.coroutines.CoroutineDispatcher,
    // Round 71 — the codec + caps follow the Sending settings, read once per recording
    // (see [record]). Same wiring as the other data-layer settings readers
    // (e.g. `ModeAwareContactRepository`): the interface lives in `:domain`, the
    // binding in `RepositoryModule.bindAppSettingsSource`.
    private val settings: AppSettingsSource,
) {

    sealed interface Event {
        /** Emitted every [TICK_INTERVAL_MS] with elapsed time and current peak amplitude (0..32767). */
        data class Tick(val elapsedMs: Long, val amplitude: Int) : Event

        /**
         * Recording finished cleanly. [cappedByLimit] is true when the MediaRecorder hit
         * [MAX_DURATION_MS] or [MAX_SIZE_BYTES] on its own — which can only happen with the
         * "Limit voice message length" switch ON, since the caps are not set otherwise;
         * false when the caller asked to stop.
         */
        data class Completed(val result: Result, val cappedByLimit: Boolean) : Event

        /** Recording failed or stop() threw (e.g., recorded < 1 s — codec rejects). */
        data class Failed(val error: AppError) : Event
    }

    data class Result(
        val file: File,
        val durationMs: Long,
        val sizeBytes: Long,
        val mimeType: String,
    )

    private class Session(
        val recorder: MediaRecorder,
        val file: File,
        val startNs: Long,
        val channel: ProducerScope<Event>,
    ) {
        /** Latched once [finalize] / [cancel] has run; subsequent calls become no-ops. */
        @Volatile var finalized: Boolean = false
    }

    private val lock = Any()

    /** Active session, if any. Reads and writes go through [lock]. */
    @Volatile private var current: Session? = null

    /**
     * Starts a recording. Collect the returned cold [Flow] from a coroutine. The recording stops
     * when the consumer calls [stop] (clean stop → [Event.Completed]), [cancel] (file deleted →
     * Flow closes silently), the duration/size cap is reached — only when the "Limit voice
     * message length" switch is ON (→ [Event.Completed] with `cappedByLimit = true`) — or an
     * underlying [MediaRecorder] error is reported.
     *
     * The codec + caps are resolved ONCE per recording, from the Sending settings at the
     * moment [record] starts ([VoiceRecordingConfigResolver]): a toggle flipped mid-recording
     * does not retune the in-flight session. The read uses [AppSettingsSource.hydratedOrNull]
     * (not `state.value`): on a cold process the state would silently render the defaults —
     * which happen to BE the defaults here (better sound, no limit), but the explicit read
     * keeps the recorder honest if a future default ever changes. An unreadable store
     * falls back to those same defaults.
     *
     * The Flow auto-closes after the terminal event so a single collection corresponds to a
     * single recording session.
     */
    fun record(): Flow<Event> = callbackFlow {
        // Reject re-entry. We do NOT auto-cancel the previous session — that would surprise the
        // caller; surface "busy" so the UI can react explicitly.
        synchronized(lock) {
            if (current != null) {
                trySend(Event.Failed(AppError.Telephony("recorder busy")))
                close()
                return@callbackFlow
            }
        }

        // Round 71 — codec + caps from Settings → Sending, resolved once per session.
        val sending = settings.hydratedOrNull()?.sending ?: SendingSettings()
        val config = VoiceRecordingConfigResolver.resolve(
            compatibleVoiceFormat = sending.voiceCompatibleFormat,
            limitVoiceLength = sending.limitVoiceLength,
        )

        val dir = recordingsDir().also { it.mkdirs() }
        val file = File(dir, "voice-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.3gp")

        val recorder = newMediaRecorder()
        try {
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                // Round 71 : 3GP container, codec from the settings — AMR-WB wideband by
                // default, AMR-NB narrowband when the compat switch is on. The container
                // never changes: it is what the MMS path and the desktop's
                // `extractAmrFrom3gp` expect. The setAudio{SamplingRate,EncodingBitRate}
                // calls are hints the encoder maps onto its modes (AMR-NB: 8 kHz mono
                // 12.2 kbps mode 7; AMR-WB: 16 kHz mono 12.65 kbps mode 2) — passed
                // explicitly to keep the intent readable, as before.
                setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                setAudioEncoder(
                    when (config.codec) {
                        VoiceCodec.AMR_NB -> MediaRecorder.AudioEncoder.AMR_NB
                        VoiceCodec.AMR_WB -> MediaRecorder.AudioEncoder.AMR_WB
                    },
                )
                setAudioChannels(1)
                setAudioSamplingRate(config.sampleRateHz)
                setAudioEncodingBitRate(config.bitrateBps)
                // Round 71 — the caps are set ONLY when the limit switch is ON; with it
                // OFF the recording runs until the user stops it (the send path refuses
                // an over-cap clip with a visible error instead).
                config.maxDurationMs?.let { setMaxDuration(it) }
                config.maxFileSizeBytes?.let { setMaxFileSize(it) }
                setOutputFile(file.absolutePath)
            }
        } catch (t: Throwable) {
            // Configuration errors (e.g., AudioSource.MIC rejected by SecurityManager when the
            // RECORD_AUDIO permission is missing) surface here.
            Timber.w(t, "MediaRecorder configuration failed")
            safeRelease(recorder)
            file.delete()
            trySend(Event.Failed(mapError(t)))
            close()
            return@callbackFlow
        }

        val session = Session(recorder, file, System.nanoTime(), this)

        recorder.setOnInfoListener { _, what, _ ->
            when (what) {
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED,
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ->
                    finalize(session, cappedByLimit = true)
            }
        }
        recorder.setOnErrorListener { _, what, extra ->
            Timber.w("MediaRecorder error what=$what extra=$extra")
            cancelInternal(session, AppError.Telephony("MediaRecorder error $what/$extra"))
        }

        try {
            recorder.prepare()
            recorder.start()
        } catch (t: Throwable) {
            Timber.w(t, "MediaRecorder.start() threw")
            safeRelease(recorder)
            file.delete()
            trySend(Event.Failed(mapError(t)))
            close()
            return@callbackFlow
        }

        synchronized(lock) { current = session }

        // Amplitude ticker. Runs off the main thread so a stalled UI doesn't drop ticks.
        val tickerJob = launch(defaultDispatcher) {
            while (isActive && !session.finalized) {
                val elapsed = (System.nanoTime() - session.startNs) / 1_000_000
                val amp = runCatching { session.recorder.maxAmplitude }.getOrDefault(0)
                trySend(Event.Tick(elapsed, amp))
                delay(TICK_INTERVAL_MS)
            }
        }

        awaitClose {
            tickerJob.cancel()
            // Defensive: if the consumer cancelled the Flow without calling stop()/cancel(),
            // treat it as a cancel — release the recorder and drop the partial file.
            //
            // Audit M-8: the `finalized` check + write must happen **inside the same
            // synchronized block**. The previous code read `!session.finalized` outside the
            // lock and only then claimed it inside, leaving a window where a concurrent
            // [stop] or [cancel] could finalise the session AND release the recorder
            // between the two — yielding a double `MediaRecorder.release()` call, which
            // pushes the native code into undefined state (occasional crash).
            val didClaimHere = synchronized(lock) {
                if (current === session && !session.finalized) {
                    session.finalized = true
                    current = null
                    true
                } else {
                    false
                }
            }
            if (didClaimHere) {
                safeRelease(session.recorder)
                session.file.delete()
            }
        }
    }

    /**
     * Asks the active recording to stop cleanly. Finalises the 3GP file and emits
     * [Event.Completed] on the active Flow, then closes it. No-op if no session is active.
     */
    fun stop() {
        val session = synchronized(lock) { current } ?: return
        finalize(session, cappedByLimit = false)
    }

    /**
     * Cancels the active recording, releases the recorder, and deletes the audio file. The
     * active Flow closes without a terminal [Event.Completed]. No-op if no session is active.
     */
    fun cancel() {
        val session = synchronized(lock) { current } ?: return
        cancelInternal(session, error = null)
    }

    /**
     * Removes recording files older than 24 h from the cache. Safe to call at app start.
     * Active recordings are protected by the [current] reference (the in-flight file is held
     * open by [MediaRecorder] anyway).
     */
    fun pruneOld() {
        val dir = recordingsDir()
        if (!dir.exists()) return
        val cutoff = System.currentTimeMillis() - PRUNE_AGE_MS
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (f.lastModified() < cutoff) f.delete()
            }
        }
    }

    private fun finalize(session: Session, cappedByLimit: Boolean) {
        synchronized(lock) {
            if (session.finalized) return
            session.finalized = true
        }
        val stopOk = runCatching { session.recorder.stop() }.isSuccess
        safeRelease(session.recorder)
        synchronized(lock) { if (current === session) current = null }

        if (!stopOk || session.file.length() == 0L) {
            // recorder.stop() throws RuntimeException when the clip is too short (no frames
            // committed). Treat as a soft failure — the caller can retry.
            session.file.delete()
            session.channel.trySend(Event.Failed(AppError.Telephony("recording too short")))
            session.channel.close()
            return
        }

        val durationMs = (System.nanoTime() - session.startNs) / 1_000_000
        val result = Result(
            file = session.file,
            durationMs = durationMs,
            sizeBytes = session.file.length(),
            mimeType = MIME_AUDIO_3GPP,
        )
        session.channel.trySend(Event.Completed(result, cappedByLimit))
        session.channel.close()
    }

    private fun cancelInternal(session: Session, error: AppError?) {
        synchronized(lock) {
            if (session.finalized) return
            session.finalized = true
        }
        safeRelease(session.recorder)
        session.file.delete()
        synchronized(lock) { if (current === session) current = null }
        if (error != null) session.channel.trySend(Event.Failed(error))
        session.channel.close()
    }

    private fun recordingsDir(): File = File(context.cacheDir, RECORDINGS_DIR)

    private fun newMediaRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()

    private fun safeRelease(recorder: MediaRecorder) {
        runCatching { recorder.reset() }
        runCatching { recorder.release() }
    }

    private fun mapError(t: Throwable): AppError = when (t) {
        is SecurityException -> AppError.Permission("android.permission.RECORD_AUDIO")
        else -> AppError.Telephony("recorder failed", t)
    }

    companion object {
        /**
         * **v1.3.6** : audio/3gpp (conteneur 3GP + codec AMR-NB) — format MMS audio
         * historique universel (RFC 3267, OMA-MMS depuis 2002). Précédemment audio/mp4
         * (AAC) de v1.1 à v1.3.5, silencieusement rejeté par certaines combinaisons
         * MMSC × ROM (cf. KDoc en tête de fichier).
         *
         * Round 71 — the MIME stays `audio/3gpp` for the AMR-WB default too: it names
         * the CONTAINER, not the codec, and the 3GP container never changes. Every
         * consumer (MMS send, E2E media gate, desktop sync) keys on the container
         * type, so no downstream change is needed for the new codec.
         */
        const val MIME_AUDIO_3GPP: String = "audio/3gpp"

        /**
         * Duration cap, applied ONLY when the "Limit voice message length" switch is ON
         * (round 71). v1.3.0 : 60 s → 120 s. AMR-NB à 12.2 kbps mono 8 kHz génère
         * ~183 KB pour 120 s (12_200 b/s × 120 s = 183 000 B + ~3 KB d'overhead 3GP),
         * confortablement sous [MAX_SIZE_BYTES] ; AMR-WB à 12.65 kbps ≈ 190 KB, idem.
         */
        const val MAX_DURATION_MS: Int = 120_000

        /**
         * Size cap, applied ONLY when the "Limit voice message length" switch is ON
         * (round 71). **v1.3.3** : 280 KB — cap empirique compatible avec **tous** les
         * MMSCs FR (Free, Orange, SFR, Bouygues). Le cap antérieur (450 KB v1.3.0–v1.3.2)
         * provoquait des `RESULT_ERROR_GENERIC_FAILURE` côté radio SFR (~300 KB limite
         * observée 2026-05-16). 280 KB laisse une marge pour les headers MMS + SMIL
         * sous le ceiling carrier le plus strict. Conservé en v1.3.6 malgré la baisse de
         * payload AMR-NB : marge de sécurité supplémentaire pour futurs MMSC inconnus.
         *
         * It is ALSO the send-time refusal threshold now: with the limit OFF a clip can
         * grow past it, and the send path refuses it with a visible error instead of
         * letting the carrier drop it silently (see `ThreadViewModel.doSendVoice`).
         */
        // Audit C3 (v1.14.8) — Source unique. Avant : valeur dupliquée ici et dans
        // ThreadViewModel.CARRIER_PAYLOAD_CAP_BYTES (mêmes 280 * 1024, noms différents).
        const val MAX_SIZE_BYTES: Long = com.relay.sms.core.mms.MmsConstants.CARRIER_PAYLOAD_CAP_BYTES

        const val TICK_INTERVAL_MS: Long = 100L

        private const val RECORDINGS_DIR: String = "voice_mms"
        private const val PRUNE_AGE_MS: Long = 24L * 60L * 60L * 1000L
    }
}
