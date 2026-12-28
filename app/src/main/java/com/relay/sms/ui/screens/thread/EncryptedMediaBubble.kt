/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.relay.sms.R
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.voice.VoicePlaybackController
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.e2e.withMediaKey
import com.relay.sms.stickers.ProcessingPill
import com.relay.sms.stickers.TransferShimmerBackground
import com.relay.sms.ui.components.AudioMessageBubble
import com.relay.sms.ui.components.BubbleMenuToggles
import com.relay.sms.ui.components.BubbleTimestamp
import com.relay.sms.ui.components.GroupMessageAvatar
import com.relay.sms.ui.components.MEDIA_CAPTION_MAX_WIDTH
import com.relay.sms.ui.components.MEDIA_IMAGE_WIDTH
import com.relay.sms.ui.components.MediaAttachmentBubble
import com.relay.sms.ui.components.MediaPreviewOverrides
import com.relay.sms.ui.components.MessageTextWithLinks
import com.relay.sms.ui.components.QuickReactionConfig
import com.relay.sms.ui.components.ReplyQuotePreview
import com.relay.sms.ui.components.SearchHighlight
import com.relay.sms.ui.components.groupMessageRowStartPadding
import com.relay.sms.ui.components.jumpHighlightRing
import com.relay.sms.ui.components.modeleImage
import com.relay.sms.ui.components.rememberAttachmentOpener
import com.relay.sms.ui.screens.notes.extractVideoFrame
import com.relay.sms.ui.theme.bubbleIncomingColor
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Round 48 — the media bubble for an INCOMING encrypted MMS
 * message: [MediaAttachmentBubble] / [AudioMessageBubble] with
 * the encrypted-preview seam ([MediaPreviewOverrides]), modelled
 * on [com.relay.sms.ui.screens.notes.NoteMediaAttachmentBubble].
 *
 * Three states, from the key rows (pending is DERIVED — the
 * message row never changes on a key arrival, except the
 * round-71 caption restore, which writes a decrypted caption
 * into the body):
 * - **Pending** — any relay-media attachment has no key yet: the
 *   pending row ("Waiting to decrypt…"), not a bubble. The
 *   wrapper collects the key Flows, so the row flips to the
 *   decrypted bubble the moment the key lands, without
 *   reopening the thread.
 *
 * Round 67 — the pending row also asks for the missing key:
 * the first render of a pending part sends a MEDIA_KEY_REQUEST
 * to its sender (rate-limited to one per file per hour — see
 * [E2eMediaKeyRequester]).
 *
 * Round 69 — the caption: it arrives encrypted in the first
 * file's key message and renders below the pending row (or
 * under the media once decrypted) in the decrypted caption's
 * styling ([E2eMediaResolver.effectiveCaption] — decrypted
 * first, plain MMS text part as the fallback for an old
 * sender). A caption whose key has not landed yet shows
 * nothing — never ciphertext — and a caption-less part shows
 * the row alone.
 * - **Ready** — every relay-media attachment has a key: each
 *   attachment resolves to its EFFECTIVE copy (original
 *   mime/name/size from the key metadata — the stored row
 *   describes the ciphertext part, and dispatch keys off the
 *   MIME) and decrypts on view. Images/GIFs decrypt to memory
 *   (Coil `ByteArray`); video decrypts to a playback file whose
 *   first frame is the model (the file is released immediately
 *   after extraction); audio decrypts to a playback file on
 *   tap. Thumbnails are derived after decrypt only — never
 *   from ciphertext, and Coil's disk cache is disabled for
 *   override models (see `MediaAttachmentBubble`).
 * - **Failed** — the resolver marks the message failed on a
 *   decrypt/verification failure, and the thread re-renders the
 *   "couldn't be decrypted" row (the wrapper unmounts — it has
 *   no failure UI of its own).
 *
 * The ciphertext URI is never handed to Coil, a player or a
 * viewer: image models come from decrypted bytes, playback goes
 * through a decrypted file, and tap-to-open decrypts to a
 * playback file first (the plaintext file lives in the
 * `cacheDir` playback dir until the 24-hour stale purge — the
 * transient-plaintext window documented on
 * [com.relay.sms.e2e.E2eMediaResolver.decryptToPlaybackFile]).
 *
 * INCOMING only: the caller gates on it. Our own outgoing
 * encrypted media renders from the plaintext original the sender
 * kept — the receiver must never try to decrypt our own parts
 * (we hold no key for them; the sender keeps none).
 *
 * Round 49 — the lock rides the delegated bubbles: both
 * [MediaAttachmentBubble] and [AudioMessageBubble] render their
 * timestamp line through
 * [com.relay.sms.ui.components.BubbleTimestamp]
 * ([com.relay.sms.ui.components.shouldShowLock]), so an
 * incoming encrypted photo, video or voice clip shows it with no
 * lock code in this wrapper.
 *
 * 20 parameters, at the Detekt 20-parameter threshold: the round-73
 * incoming-group flag ([isIncomingGroup] below) is the 20th —
 * [LongParameterList] is suppressed, like the other bubbles; the
 * next addition needs a bundle like [BubbleMenuToggles].
 */
@Suppress("LongParameterList")
@Composable
fun EncryptedMediaBubble(
    message: Message,
    showTimestamp: Boolean,
    showStatus: Boolean,
    senderLabel: String?,
    /**
     * Round 71 — the sender's avatar for an INCOMING group message
     * (see [GroupMessageAvatar]): forwarded to the delegated bubble,
     * which draws it at the bottom-start corner. `null` in 1:1
     * threads and on outgoing bubbles. Round 73 — `null` also on
     * every bubble of a sender run except the LAST (see
     * [MessageBubble]).
     */
    senderAvatar: GroupMessageAvatar? = null,
    /**
     * Round 73 — `true` for an INCOMING group message, whether or
     * not this bubble carries the sender's avatar: forwarded to
     * the delegated bubble, which keeps the 21dp group start on
     * every bubble of a sender run (see [MessageBubble]). The
     * 20th parameter — the Detekt limit; any further addition
     * needs a bundle like [BubbleMenuToggles].
     */
    isIncomingGroup: Boolean = false,
    playbackProvider: () -> VoicePlaybackController.PlaybackState,
    repliedToPreview: ReplyQuotePreview?,
    /**
     * Round 72 — tap-to-jump for reply quotes: forwarded to the
     * delegated bubble, whose quote is its own tappable region.
     * Null = the quote is not tappable.
     */
    onQuoteClick: (() -> Unit)? = null,
    searchHighlight: SearchHighlight,
    onDelete: (() -> Unit)?,
    onReply: (() -> Unit)?,
    onReact: (() -> Unit)?,
    quickReactions: QuickReactionConfig?,
    onForward: (() -> Unit)?,
    toggles: BubbleMenuToggles?,
    onCopy: (() -> Unit)?,
    onPhoneClick: (String) -> Unit,
    onSeekPlayback: (Int) -> Unit,
    /**
     * The two-arg playback toggle (`key`, `uri`): the key is the
     * attachment's `localUri` (the ciphertext path — the stable
     * identity, like the notes path), the URI is the decrypted
     * playback file. The one-arg toggle couples key + URI from a
     * single attachment and cannot express "play this plaintext
     * file under that ciphertext identity".
     */
    onTogglePlaybackAt: (String, Uri) -> Unit,
) {
    val context = LocalContext.current
    val entryPoint = remember(context) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            E2eMediaResolverEntryPoint::class.java,
        )
    }
    val resolver = remember(entryPoint) { entryPoint.mediaResolver() }
    // Round 67 — the media-key requester: a pending part asks its
    // sender to re-send the retained key when this bubble renders.
    val mediaKeyRequester = remember(entryPoint) { entryPoint.mediaKeyRequester() }
    val scope = rememberCoroutineScope()

    val attachments = message.attachments
    // The STORED rows, by id: decryption always reads these —
    // the effective copies carry the ORIGINAL filename, which no
    // longer parses to a file id.
    val storedById = remember(attachments) { attachments.associateBy { it.id } }
    val relayFileIds = remember(attachments) {
        attachments.mapNotNull { RelayMediaFilename.parse(it.fileName) }
    }
    // The keys flow is remembered: `observeKeys` builds a new
    // Flow per call, and collecting a fresh instance on every
    // recomposition would restart the collection each time.
    // Initial null = keys not read yet, distinct from a
    // keyless part: an empty-map initial read as "no keys
    // yet", so every encrypted HD part flashed its grey
    // receiving card on thread open before the Room Flow's
    // first map landed (Kristin 2026-12-07). Until that first
    // map, render nothing; a genuinely keyless part shows
    // its card once the read lands.
    val keysFlow = remember(resolver, relayFileIds) { resolver.observeKeys(relayFileIds) }
    val keys by keysFlow.collectAsStateWithLifecycle(initialValue = null)
    val anyPending = keys != null && relayFileIds.any { keys?.get(it) == null }
    // The keyless file ids, for the round-67 recovery request below.
    val pendingFileIds = remember(relayFileIds, keys) {
        if (keys == null) {
            emptyList()
        } else {
            relayFileIds.filter { keys?.get(it) == null }
        }
    }
    // Round 69 — the caption to display: the first decrypted
    // caption among this message's keys (only the first file's
    // key message carries one), else the plain MMS text part
    // for an old sender. The copy carries it into every
    // downstream bubble (caption, copy, forward) so none of
    // them ever reads the stored body directly.
    val effectiveCaption = remember(keys, relayFileIds, message.body) {
        resolver.effectiveCaption(message.body, relayFileIds.map { keys?.get(it) })
    }
    val displayMessage = remember(message, effectiveCaption) {
        if (effectiveCaption != null) message.copy(body = effectiveCaption) else message
    }
    // Keys not read yet: no placeholder flash (see above).
    if (keys == null) return
    if (anyPending) {
        // Round 67 — key recovery: the first render of a pending
        // part asks its sender to re-send the retained key for
        // each keyless file. This fires on thread open AND when a
        // part arrives while the thread is open (a new bubble
        // composes); the requester rate-limits to one request per
        // (sender, file) per hour, so re-renders are no-ops.
        // Round 71 — a part that arrives while the thread is
        // closed gets its request at ingest
        // (TraitementMmsRecu.demanderClesManquantes); this render
        // is the backstop for a request the ingest path could not
        // send, or that went out before the key could be answered.
        LaunchedEffect(pendingFileIds) {
            for (fileId in pendingFileIds) {
                mediaKeyRequester.requestMediaKey(message.address, fileId, message.subId)
            }
        }
        Column(modifier = Modifier.fillMaxWidth()) {
            // A pending part must still occupy the thread: the
            // conversation preview and notification already say
            // a photo arrived, so rendering nothing left only a
            // date pill above an empty thread (Kristin
            // 2026-12-06). No "Waiting to decrypt…" text pill —
            // the receiving card itself is the placeholder, and
            // it flips to the decrypted bubble when the key lands.
            PendingEncryptedMediaCard(
                message = displayMessage,
                showTimestamp = showTimestamp,
                showStatus = showStatus,
                isIncomingGroup = isIncomingGroup,
                onClose = onDelete,
            )
            // Round 69 — the caption: the EFFECTIVE caption
            // (decrypted from the first landed key, else the
            // plain text part for an old sender) renders below
            // the pending row so the thread matches the list
            // preview; a caption whose key has not landed yet
            // shows nothing, and a caption-less part shows the
            // row alone.
            if (displayMessage.body.isNotBlank()) {
                PendingMediaCaption(
                    message = displayMessage,
                    showTimestamp = showTimestamp,
                    showStatus = showStatus,
                    onPhoneClick = onPhoneClick,
                    toggles = toggles,
                    searchHighlight = searchHighlight,
                )
            }
        }
        return
    }
    // Effective attachments: relay-media parts substitute the
    // original mime/name/size from their key; plain parts in the
    // same message pass through unchanged.
    val effective = remember(attachments, keys) {
        attachments.map { attachment ->
            val fileId = RelayMediaFilename.parse(attachment.fileName)
            val key = fileId?.let { keys?.get(it) }
            if (key != null) attachment.withMediaKey(key) else attachment
        }
    }
    // Chunk guard: a sole attachment whose ORIGINAL name is a
    // chunk wire name belongs to a transfer card, never a
    // generic file bubble. The transfer classification reads
    // key names through its own async flow, so after this
    // bubble's key lands the chunk can still be unclassified
    // here — rendering it flashed a relay-media file bubble
    // and jumped the thread per part (Kristin 2026-12-04).
    // Render the receiving card instead of nothing: normally
    // the leader card claims the row a frame later, but if
    // classification never lands the thread must not show a
    // Photo preview above an empty space (Kristin 2026-12-06).
    val soleEffectiveName = effective.singleOrNull()?.fileName
    val isChunkName = shouldShowEncryptedMediaReceivingCard(
        anyKeyPending = false,
        soleEffectiveName = soleEffectiveName,
    )
    if (isChunkName) {
        PendingEncryptedMediaCard(
            message = displayMessage,
            showTimestamp = showTimestamp,
            showStatus = showStatus,
            isIncomingGroup = isIncomingGroup,
            onClose = onDelete,
        )
        return
    }
    val effectiveById = remember(effective) { effective.associateBy { it.id } }

    // Decrypted Coil models, keyed by attachment id — a re-render
    // never re-decrypts. The effect re-runs when the effective
    // list changes (a key landing flips a mime), and skips ids
    // already resolved. A decrypt failure leaves a null model
    // (the neutral placeholder) — and the resolver has already
    // marked the message failed, so the thread re-renders the
    // failed row.
    val models = remember { mutableStateMapOf<Long, Any?>() }
    LaunchedEffect(message.id, effective) {
        for (stored in attachments) {
            if (models.containsKey(stored.id)) continue
            val eff = effectiveById[stored.id] ?: stored
            val model: Any? = when {
                eff.isImage -> when (val res = resolver.decryptToMemory(stored)) {
                    is Outcome.Success -> res.value
                    is Outcome.Failure -> null
                }

                eff.isVideo -> when (val res = resolver.decryptToPlaybackFile(stored)) {
                    is Outcome.Success -> {
                        // The frame extraction is blocking I/O
                        // (MediaMetadataRetriever) — off the
                        // composition thread.
                        val frame = withContext(Dispatchers.IO) {
                            extractVideoFrame(res.value)
                        }
                        resolver.releasePlaybackFile(res.value)
                        frame
                    }

                    is Outcome.Failure -> null
                }

                else -> null
            }
            models[stored.id] = model
        }
    }

    // Tap-to-open: decrypt to a playback file, then hand a copy
    // of the EFFECTIVE attachment (original mime + name, so the
    // viewer picker shows the right type) pointing at the
    // plaintext file to the SHARED remembered-viewer opener — one
    // remembered viewer per media type, never a second
    // preference. The playback file is not released here (there
    // is no way to know when an external viewer finishes); the
    // 24-hour stale purge is the backstop.
    //
    // Round 72 — the playback file resolves through FileProvider
    // (`file_provider_paths.xml` must declare the
    // `e2e_media_playback` cache-path): it did not, so the opener
    // resolved no URI and the tap died silently while the preview
    // — which never touches FileProvider — rendered fine. The
    // entry is added; a decrypt failure still toasts below
    // instead of dying silently, so a future failure is never a
    // dead tap either.
    val defaultOpener = rememberAttachmentOpener()
    val onOpen = remember(resolver, defaultOpener, storedById, scope, context) {
        {
                attachment: Attachment ->
            scope.launch {
                val stored = storedById[attachment.id] ?: attachment
                when (val res = resolver.decryptToPlaybackFile(stored)) {
                    is Outcome.Success -> {
                        defaultOpener(attachment.copy(localUri = res.value.absolutePath))
                    }

                    is Outcome.Failure -> {
                        // Round 72 — a failed tap-to-open is never
                        // silent any more: the resolver marked the
                        // row failed (so the thread re-renders as
                        // the failed row) except on a missing key,
                        // which marks nothing — either way the user
                        // gets a toast instead of a dead tap. Same
                        // Toast mechanism the bubbles already use
                        // ([MessageBubble]'s copy toast) and the
                        // existing `e2e_decrypt_failed` string (all
                        // locales), so no new string and no new UI
                        // pattern.
                        Toast.makeText(
                            context,
                            R.string.e2e_decrypt_failed,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
            Unit
        }
    }
    val overrides = remember(onOpen, resolver, storedById) {
        MediaPreviewOverrides(
            imageModel = { attachment -> models[attachment.id] },
            onOpen = onOpen,
            // Save-to-gallery for encrypted video (its model is
            // a frame, not bytes): decrypt on the save tap only.
            saveBytes = { attachment ->
                val stored = storedById[attachment.id] ?: attachment
                when (val res = resolver.decryptToMemory(stored)) {
                    is Outcome.Success -> res.value
                    is Outcome.Failure -> null
                }
            },
        )
    }

    // Audio playback files, cached per attachment id: the first
    // tap decrypts, later taps reuse the same file — so the
    // playback key (the ciphertext `localUri`) stays bound to one
    // file and pause/resume works. Not released on dispose
    // (playback may outlive the bubble on screen); the 24-hour
    // stale purge is the backstop.
    val playbackFiles = remember { mutableStateMapOf<Long, File>() }
    val onTogglePlayEncrypted: (Attachment) -> Unit = { audio ->
        val key = audio.localUri
        if (playbackProvider().activeKey == key) {
            // Pause/resume: the controller ignores the URI in
            // this branch (the clip is already bound).
            onTogglePlaybackAt(key, Uri.EMPTY)
        } else {
            scope.launch {
                val cached = playbackFiles[audio.id]
                if (cached != null) {
                    onTogglePlaybackAt(key, Uri.fromFile(cached))
                } else {
                    val stored = storedById[audio.id] ?: audio
                    when (val res = resolver.decryptToPlaybackFile(stored)) {
                        is Outcome.Success -> {
                            playbackFiles[audio.id] = res.value
                            onTogglePlaybackAt(key, Uri.fromFile(res.value))
                        }

                        is Outcome.Failure -> {
                            // Round 72 — same as tap-to-open above:
                            // a failed audio decrypt never dies
                            // silently; the toast names it instead of
                            // leaving a dead play tap.
                            Toast.makeText(
                                context,
                                R.string.e2e_decrypt_failed,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }
            }
        }
    }

    // Dispatch mirrors the plain thread item: audio wins over
    // media (a voice note + a photo in one message shows the
    // audio bubble, as on the plain path).
    val mediaAttachments = remember(effective) { effective.filter { !it.isAudio } }
    val mediaAttachment = mediaAttachments.firstOrNull()
    val audio = effective.firstOrNull { it.isAudio }
    when {
        audio != null -> {
            AudioMessageBubble(
                message = displayMessage,
                audio = audio,
                playbackProvider = playbackProvider,
                onTogglePlay = { onTogglePlayEncrypted(audio) },
                onSeekTo = onSeekPlayback,
                onDelete = onDelete,
                onReply = onReply,
                onReact = onReact,
                quickReactions = quickReactions,
                onForward = onForward,
                toggles = toggles,
                repliedToPreview = repliedToPreview,
                onQuoteClick = onQuoteClick,
                showTimestamp = showTimestamp,
                showStatus = showStatus,
                senderLabel = senderLabel,
                senderAvatar = senderAvatar,
                isIncomingGroup = isIncomingGroup,
                // Client mode never sees ciphertext parts (the
                // hub serves decrypted bytes), so no download.
                onRequestDownload = null,
            )
        }

        mediaAttachment != null -> {
            MediaAttachmentBubble(
                message = displayMessage,
                attachment = mediaAttachment,
                autres = mediaAttachments.drop(1),
                showTimestamp = showTimestamp,
                showStatus = showStatus,
                onDelete = onDelete,
                onReply = onReply,
                onReact = onReact,
                quickReactions = quickReactions,
                onCopy = onCopy,
                onForward = onForward,
                toggles = toggles,
                onPhoneClick = onPhoneClick,
                repliedToPreview = repliedToPreview,
                onQuoteClick = onQuoteClick,
                senderLabel = senderLabel,
                senderAvatar = senderAvatar,
                isIncomingGroup = isIncomingGroup,
                searchHighlight = searchHighlight,
                previewOverrides = overrides,
            )
        }
    }
}

/**
 * Whether an incoming encrypted-media row must show the
 * receiving placeholder: its key is still pending, or its
 * effective name is a chunk the transfer card has not claimed
 * yet. Pure, so the preview/thread agreement rule is testable
 * without Compose: a row the list previews as Photo is never
 * an invisible thread item.
 */
internal fun shouldShowEncryptedMediaReceivingCard(
    anyKeyPending: Boolean,
    soleEffectiveName: String?,
): Boolean = anyKeyPending ||
    com.relay.sms.data.stickers.isChunkWireName(soleEffectiveName)

/** Receiving placeholder for pending/unclassified encrypted media. */
@Composable
private fun PendingEncryptedMediaCard(
    message: Message,
    showTimestamp: Boolean,
    showStatus: Boolean,
    isIncomingGroup: Boolean,
    onClose: (() -> Unit)?,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            )
            .width(MEDIA_IMAGE_WIDTH)
            .height(325.dp)
            .clip(RoundedCornerShape(24.dp)),
    ) {
        // Same grey shimmer + centred loader as an incoming HD
        // transfer until the key/classification lands: no centre
        // icon, no spinner, no visible receiving text, and no
        // blurry preview thumb (Kristin 2026-12-24 — the thumb
        // cost ~12 SMS fragments; receiving is shimmer + close
        // only). The type and size are unknown here, so the
        // time stays until the transfer card can show its MB
        // pill.
        TransferShimmerBackground(modifier = Modifier.fillMaxSize())
        // The close button, top-right like the HD transfer
        // card's: same icon and size. There is no transfer to
        // cancel yet (the key/leader has not landed, so no
        // transfer id), so closing deletes this pending row
        // through the thread's existing delete confirmation —
        // no SMS/MMS is spent either way.
        if (onClose != null) {
            IconButton(
                onClick = onClose,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(44.dp),
            ) {
                Icon(
                    painter = painterResource(
                        R.drawable.ic_hd_transfer_cancel,
                    ),
                    contentDescription = stringResource(
                        R.string.action_delete,
                    ),
                    tint = Color.White,
                    modifier = Modifier.size(29.dp),
                )
            }
        }
        // No centre bar (Kristin 2026-12-24): not a chunked
        // transfer yet, so spinner + Processing pill in the
        // timestamp area instead of a looping bar.
        ProcessingPill(
            label = stringResource(R.string.thread_status_processing),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 32.dp),
        )
        BubbleTimestamp(
            message = message,
            showTimestamp = showTimestamp,
            showStatus = showStatus,
            textColor = cs.onSurfaceVariant,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 8.dp),
        )
    }
}

/**
 * Round 69 — the pending part's caption: the EFFECTIVE caption
 * (decrypted from a landed key, else the plain MMS text part
 * for an old sender) rendered below the "Waiting to
 * decrypt…" row, in the same incoming-bubble styling as the
 * decrypted caption ([MediaAttachmentBubble]'s caption block —
 * regular bubble-width max, 24dp corners, incoming fill, linkified
 * text with the timestamp inside). The pending row is
 * incoming-only, so the fill is the incoming colour straight
 * from the scheme (the same value the decrypted caption
 * resolves to for an incoming message).
 */
@Composable
private fun PendingMediaCaption(
    message: Message,
    showTimestamp: Boolean,
    showStatus: Boolean,
    onPhoneClick: (String) -> Unit,
    toggles: BubbleMenuToggles?,
    searchHighlight: SearchHighlight,
) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(24.dp)
    Column(
        modifier = Modifier
            .widthIn(max = MEDIA_CAPTION_MAX_WIDTH)
            .clip(shape)
            .background(bubbleIncomingColor(cs))
            // Tap-to-jump highlight (desktop mirror): the 3px
            // brand ring around this pending-media caption
            // while it is the jump landing spot (see
            // [jumpHighlightRing]).
            .then(jumpHighlightRing(shape))
            // The regular caption padding: 15dp × 9dp.
            .padding(horizontal = 15.dp, vertical = 9.dp),
    ) {
        MessageTextWithLinks(
            text = message.body,
            messageId = message.id,
            style = MaterialTheme.typography.bodyLarge,
            color = cs.onSurface,
            onPhoneClick = onPhoneClick,
            onSmartAction = toggles?.onSmartAction ?: {},
            searchHighlight = searchHighlight,
        )
        BubbleTimestamp(
            message = message,
            showTimestamp = showTimestamp,
            showStatus = showStatus,
            textColor = cs.onSurface,
            // Feedback round 5 — 12dp above the timestamp (was 2dp):
            // the time sat too close under the caption.
            modifier = Modifier.padding(top = 12.dp).align(Alignment.End),
        )
    }
}

/**
 * Whether one stack attachment is a received encrypted
 * single-file part whose stored file is ciphertext: it must
 * render decrypted bytes, never its own URI. Per attachment,
 * not per stack — a stack can mix one of these with a plain
 * photo or a reassembled HD photo (whose effective file is
 * already plaintext), and the old all-or-nothing gate returned
 * no overrides for such a stack, so the encrypted member
 * handed its ciphertext URI to Coil and painted the blank
 * error tile while the plain peek showed (Kristin
 * 2026-12-28, grouped partner photos, top image blank).
 */
internal fun isEncryptedStackAttachment(
    member: Message,
    attachment: Attachment,
): Boolean =
    member.isIncoming && member.encrypted &&
        RelayMediaFilename.parse(attachment.fileName) != null

/**
 * Decrypted preview overrides for a collapsed stack containing
 * received encrypted single-file photos (Kristin 2026-12-27:
 * they stack like the sender's copies now). Null when no
 * member is incoming encrypted relay-media — plain/outgoing/HD
 * stacks load from their own files as before. In a mixed
 * stack the plain/HD members keep loading from their own
 * (plaintext) files through the override model, and only the
 * encrypted members decrypt to memory. Save fetches decrypted
 * bytes on tap for encrypted members, so the stack's save
 * disc never copies ciphertext to the gallery; a failed
 * decrypt returns empty bytes, which blocks the save path's
 * stored-file fallback instead of saving ciphertext.
 */
@Composable
internal fun rememberEncryptedStackOverrides(
    members: List<Message>,
): MediaPreviewOverrides? {
    val encryptedIds = members.flatMap { member ->
        member.attachments
            .filter { isEncryptedStackAttachment(member, it) }
            .map { it.id }
    }.toSet()
    val attachments = members.flatMap { it.attachments }
    val context = LocalContext.current
    val resolver = remember(context) {
        EntryPointAccessors.fromApplication(
            context.applicationContext,
            E2eMediaResolverEntryPoint::class.java,
        ).mediaResolver()
    }
    val models = remember { mutableStateMapOf<Long, Any?>() }
    val visible = attachments.filter { it.id in encryptedIds }.take(3)
    LaunchedEffect(visible.map { it.id }) {
        for (attachment in visible) {
            if (models.containsKey(attachment.id)) continue
            models[attachment.id] = when (
                val res = resolver.decryptToMemory(attachment)
            ) {
                is Outcome.Success -> res.value
                is Outcome.Failure -> null
            }
        }
    }
    if (encryptedIds.isEmpty()) return null
    return remember(resolver, attachments, encryptedIds) {
        MediaPreviewOverrides(
            imageModel = { attachment ->
                if (attachment.id in encryptedIds) {
                    models[attachment.id]
                } else {
                    attachment.modeleImage()
                }
            },
            onOpen = {},
            saveBytes = { attachment ->
                if (attachment.id in encryptedIds) {
                    when (val res = resolver.decryptToMemory(attachment)) {
                        is Outcome.Success -> res.value
                        // Empty, not null: null lets the save
                        // path fall back to the stored file,
                        // which is ciphertext here.
                        is Outcome.Failure -> ByteArray(0)
                    }
                } else {
                    // Plain/HD member: null falls back to its
                    // own plaintext file, as without overrides.
                    null
                }
            },
        )
    }
}
