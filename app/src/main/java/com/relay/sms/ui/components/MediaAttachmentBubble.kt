/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

@file:Suppress("TooManyFunctions")

package com.relay.sms.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.relay.sms.R
import com.relay.sms.diagnostics.ThreadOpenDiagnostics
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.reaction.IncomingReactionDecoder
import com.relay.sms.stickers.HdCompletionScrim
import com.relay.sms.stickers.HdDimScrim
import com.relay.sms.stickers.ProcessingPill
import com.relay.sms.stickers.StickerImage
import com.relay.sms.stickers.rememberMediaTileBitmap
import com.relay.sms.stickers.rememberStickerImageLoader
import com.relay.sms.stickers.rememberVideoImageLoader
import com.relay.sms.sync.client.ClientDownloadState
import com.relay.sms.ui.screens.thread.mediaSendingProgressVisible
import com.relay.sms.ui.theme.RelayMotion
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.bubbleIncomingColor
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolveBubbleColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import kotlin.math.roundToInt

/**
 * The photo tile's size, everywhere a photo renders (thread,
 * notes, captioned/joined bubbles, the grouped stack): 240dp
 * wide, 325dp tall — the grouped-photos mockup's bubble ratio
 * (223:302) at the established 240dp width, slightly taller than
 * the old 240×320dp cap. Video frames and the client-mode
 * download tile share it so the layout never jumps between
 * states. Stickers keep their square tile (they render bare,
 * uncropped by design).
 */
internal val MEDIA_IMAGE_WIDTH = 240.dp
internal val MEDIA_IMAGE_HEIGHT = 325.dp

/**
 * The single-MMS Sending surface over a real media bubble:
 * the image at 50% under the shared dim scrim with the
 * centred loading bar, exactly like the Processing tile it
 * replaces (Kristin 2026-12-23: the real bubble showed the
 * image at full opacity, so Processing -> Sending snapped
 * brighter). Completion fades the scrim out instead of
 * snapping 50% -> 100%. No cancel button: one MMS already
 * handed to Android cannot be recalled.
 */
@Composable
private fun BoxScope.SendingMediaOverlay(
    sending: Boolean,
    shape: androidx.compose.ui.graphics.Shape,
    messageId: Long = -1L,
) {
    var sawSending by remember { mutableStateOf(false) }
    if (sending) sawSending = true
    val overlayContext = LocalContext.current
    LaunchedEffect(sending, messageId) {
        ThreadOpenDiagnostics(overlayContext).append(
            "media-send loader message=$messageId visible=$sending",
        )
    }
    if (sending) {
        HdDimScrim(modifier = Modifier.matchParentSize().clip(shape))
        // No centre bar (Kristin 2026-12-24): a single MMS is
        // not a chunked transfer, so no indeterminate bar
        // looping over the tile — spinner + Processing pill in
        // the timestamp area, gone the moment the row is Sent
        // or Read (mediaSendingProgressVisible).
        ProcessingPill(
            label = stringResource(R.string.thread_status_processing),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 16.dp, bottom = 8.dp),
        )
    } else if (sawSending) {
        Box(modifier = Modifier.matchParentSize().clip(shape)) {
            HdCompletionScrim(fadeFromDimmed = true)
        }
    }
}

/**
 * A separate media caption is a regular text bubble, so it
 * uses the normal bubble cap rather than squeezing into the
 * 240dp photo width (Kristin 2026-12-06). A joined
 * single-image caption remains image-width as one bubble —
 * unless it is long, when it separates to this width too
 * (see [mediaCaptionJoined]).
 */
internal val MEDIA_CAPTION_MAX_WIDTH = 320.dp

/**
 * One slot's grow/slide transform during a photo-stack
 * expansion: [translationYFraction] of the slot's own height,
 * [rotationDegrees] toward the thread centre, uniform [scale]
 * and [alpha]. Pure so the deck motion is unit-testable.
 */
internal data class ImageGroupRevealTransform(
    val alpha: Float,
    val translationYFraction: Float,
    val rotationDegrees: Float,
    val scale: Float,
)

/**
 * The deck grow/slide at [fraction] (0 = still in the stack,
 * 1 = settled in its slot): the photo is fanned at the peek
 * layers' tilt and slightly small, then grows into place as
 * its slot opens below the first photo. It never translates
 * upward — Kristin 2026-12-07: members appeared above/past
 * the first image and then came down behind it; they must
 * only emerge below it. A sent stack mirrors the tilt.
 */
internal fun imageGroupRevealTransform(
    fraction: Float,
    outgoing: Boolean,
): ImageGroupRevealTransform {
    val f = fraction.coerceIn(0f, 1f)
    // Desktop keyframe stops: 0% / 60% / 100%.
    val stop = if (f <= 0.6f) {
        val t = f / 0.6f
        ImageGroupRevealTransform(
            alpha = 0.55f + 0.37f * t,
            translationYFraction = 0f,
            rotationDegrees = 2.2f - 1.4f * t,
            scale = 0.96f + 0.025f * t,
        )
    } else {
        val t = (f - 0.6f) / 0.4f
        ImageGroupRevealTransform(
            alpha = 0.92f + 0.08f * t,
            translationYFraction = 0f,
            rotationDegrees = 0.8f - 0.8f * t,
            scale = 0.985f + 0.015f * t,
        )
    }
    return ImageGroupRevealTransform(
        alpha = stop.alpha,
        translationYFraction = stop.translationYFraction,
        rotationDegrees = if (outgoing) {
            -stop.rotationDegrees
        } else {
            stop.rotationDegrees
        },
        scale = stop.scale,
    )
}

/**
 * The photo-stack reveal on one slot (a member item, or one
 * photo inside a multi-photo message): while the tap's
 * staggered reveal runs, the slot grows/slides out of the
 * deck into its place (Kristin 2026-12-06 — she likes the
 * grow/slide and does not want to lose it). The slot's
 * layout height animates with the fraction (the pre-round-3
 * motion Kristin called almost perfect): round 3's
 * final-height expansion threw the view to the bottom of
 * large groups and opened E2E groups upward, because the
 * instant pin's large negative offset cannot be represented
 * by `scrollToItem`. Height animation plus the per-frame
 * leader anchor in the thread screen keeps the first photo
 * at the top while the rest spill below it, pushing the
 * thread down. The photo is bottom-anchored in its growing
 * slot and clipped TO THE SLOT (clipToBounds outermost), so
 * it only ever emerges below the first photo — the old
 * negative translation moved the clipped slice up over the
 * leader (Kristin 2026-12-07).
 */
internal fun Modifier.imageGroupReveal(
    fraction: Float?,
    outgoing: Boolean = false,
): Modifier = if (fraction != null && fraction < 1f) {
    val transform = imageGroupRevealTransform(fraction, outgoing)
    val heightFraction = fraction.coerceIn(0f, 1f)
    this
        .clipToBounds()
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val slotHeight = (placeable.height * heightFraction).roundToInt()
            layout(placeable.width, slotHeight) {
                placeable.place(0, slotHeight - placeable.height)
            }
        }
        .graphicsLayer {
            alpha = transform.alpha
            translationY = transform.translationYFraction * size.height
            rotationZ = transform.rotationDegrees
            scaleX = transform.scale
            scaleY = transform.scale
            clip = true
            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
        }
} else {
    this
}

/**
 * The leader photo's slot during expansion: its height
 * interpolates from the collapsed stack tile height to the
 * natural-aspect height with the reveal [fraction], so the
 * leader item never jumps height in the first expanded
 * frame and displaces the texts above it (the original SMS
 * flash). Top-anchored and clipped like the stack tile.
 */
internal fun Modifier.imageGroupLeaderReveal(
    fraction: Float?,
    collapsedHeight: Dp,
): Modifier = if (fraction != null && fraction < 1f) {
    val f = fraction.coerceIn(0f, 1f)
    this
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val collapsedPx = collapsedHeight.roundToPx()
            val slotHeight = collapsedPx +
                ((placeable.height - collapsedPx) * f).roundToInt()
            layout(placeable.width, slotHeight.coerceAtLeast(0)) {
                placeable.place(0, 0)
            }
        }
        .graphicsLayer { clip = true }
} else {
    this
}

/**
 * The leader caption's slot during a photo-stack spill: its
 * height and alpha grow with the spill [fraction] while the
 * departing captions shrink by the complementary share, so
 * the caption height transfers instead of popping back at
 * full height in the frame the progress clears (that pop
 * shoved the whole group up for one frame — Kristin
 * 2026-12-07). Top-anchored and clipped, like the departing
 * captions it trades places with. At fraction 1 (or null)
 * it is the identity, so the settled layout is untouched.
 */
internal fun Modifier.imageGroupCaptionReveal(
    fraction: Float?,
): Modifier = if (fraction != null && fraction < 1f) {
    val f = fraction.coerceIn(0f, 1f)
    this
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val slotHeight = (placeable.height * f).roundToInt()
            layout(placeable.width, slotHeight) {
                placeable.place(0, 0)
            }
        }
        .graphicsLayer {
            alpha = f
            clip = true
        }
} else {
    this
}

/**
 * v1.3.3 bug #2 — bulle dédiée aux pièces jointes **non-audio** (image / vidéo /
 * fichier). Le tap ouvre la PJ via [Intent.ACTION_VIEW] + FileProvider URI dans
 * l'app système associée au MIME type (Galerie pour image, lecteur vidéo, etc.).
 *
 * Architecture :
 *
 *   - **Image** : thumbnail rendu par Coil ([AsyncImage]) avec contentScale = Crop,
 *     240×325 dp (the grouped-photos mockup's 223:302 ratio at the
 *     established 240dp width). Tap → `ACTION_VIEW`.
 *   - **Vidéo** : première frame en vignette (Coil [VideoFrameDecoder],
 *     même taille/forme que l'image) avec le disque lecture des messages
 *     vocaux centré dessus. Si la frame ne se décode pas (vidéo corrompue,
 *     URI `content://` morte), repli sur l'icône play + libellé. Tap →
 *     `ACTION_VIEW` ouvre le player système.
 *   - **Autre fichier** : icône doc + nom + taille. Tap → `ACTION_VIEW` (chooser).
 *
 * Sécurité : URI émise via [FileProvider.getUriForFile] avec
 * `FLAG_GRANT_READ_URI_PERMISSION` strict — l'app cible ne peut PAS lire d'autre
 * fichier que celui partagé. Cohérent avec l'audit F1 PDF Tech (allowed roots).
 *
 * Cohérence visuelle : reuse [outgoingBubbleColor] / [bubbleIncomingColor] et le
 * [BubbleMenu] (delete/reply/react) du pattern existant — l'utilisateur a
 * les mêmes actions que sur les bulles texte/audio.
 *
 * Round 49 — the lock on an encrypted photo / video / file rides
 * [BubbleTimestamp] ([shouldShowLock]): the overlay pill and the
 * caption block both call it, so no lock code lives in this file.
 */
// 20 parameters, at the Detekt threshold: the notes round added `previewOverrides`,
// the encrypted-preview seam — it cannot be dropped, and bundling the menu
// callbacks into a config object would churn every call site for no behaviour
// gain. The repo already baselines LongParameterList for ThreadViewModel and
// SettingsScreen.
@Suppress("LongParameterList")
@Composable
fun MediaAttachmentBubble(
    message: Message,
    attachment: Attachment,
    /**
     * v1.28.3 (audit global, X-04 — mesuré sur le S9) — **les autres pièces jointes du même
     * message**, affichées sous la première. F16 avait appris au receveur à garder toutes les
     * parties d'un MMS ; l'écran, lui, continuait de n'en montrer qu'une — trois photos reçues,
     * trois fichiers écrits, une seule bulle. Le correctif de données n'avait pas son jumeau
     * d'affichage.
     */
    autres: List<Attachment> = emptyList(),
    showTimestamp: Boolean,
    // Feedback round 4 — statut découplé de l'heure (voir [MessageBubble]).
    showStatus: Boolean = false,
    // Client mode C2 — nullable, like the other menu actions: `null`
    // hides the entry (a linked device cannot delete or reply in C2).
    onDelete: (() -> Unit)? = null,
    onReply: (() -> Unit)? = null,
    onReact: (() -> Unit)?,
    /**
     * Round 22 — the quick-reaction bundle ([QuickReactionConfig]), the
     * same one [MessageBubble] gets. Round 23 — it feeds the reaction row
     * at the top of the long-press menu ([BubbleMenu]) instead of a
     * separate bar: tap still opens the viewer, long-press opens the menu
     * (whose top row IS the quick reactions). Every message, incoming or
     * outgoing — the old incoming-only gate is gone.
     */
    quickReactions: QuickReactionConfig? = null,
    /**
     * v1.3.11 (F3) — copy the caption (`message.body`) to the clipboard. Caller passes
     * `null` when the message has no caption to avoid an inert "Copier" menu entry.
     */
    onCopy: (() -> Unit)? = null,
    /** v1.3.11 (F5) — forward the attachment (+ caption if any) to another conversation. */
    onForward: (() -> Unit)? = null,
    /**
     * Feedback round 5 — bascule « épingler » ([BubbleMenuToggles]) ;
     * l'état épinglé est lu sur la conversation (un seul message épinglé
     * par fil), pas sur [message]. Un seul paramètre pour la bascule : la
     * bulle texte est à la limite Detekt de 20 paramètres. Round 23 —
     * pin only: the star toggle is gone with the menu's "Star" entry.
     */
    toggles: BubbleMenuToggles? = null,
    /**
     * v1.3.11 (F4) — invoked when the user taps a phone number rendered inside the
     * caption block. Forwarded to [MessageTextWithLinks]; the host (`ThreadScreen`)
     * surfaces a [PhoneActionsDialog] in response.
     */
    onPhoneClick: (String) -> Unit = {},
    repliedToPreview: com.relay.sms.ui.components.ReplyQuotePreview? = null,
    /**
     * Round 72 — tap-to-jump for reply quotes: the quote is its
     * own tappable region; tapping it jumps to the quoted message.
     * Null = the quote is not tappable (the pre-round-72 behaviour).
     */
    onQuoteClick: (() -> Unit)? = null,
    /** v1.3.3 #7 — étiquette d'expéditeur ; voir [MessageBubble] pour la sémantique. */
    senderLabel: String? = null,
    /**
     * Round 71 — the sender's avatar for an INCOMING group message
     * (see [GroupMessageAvatar]): drawn at the bubble's bottom-start
     * corner by [BubbleReactionOverlay]. `null` in 1:1 threads and on
     * outgoing bubbles. Round 73 — `null` also on every bubble of a
     * sender run except the LAST (see [MessageBubble]). The 21st
     * parameter — the Detekt 20-parameter threshold is suppressed
     * above; the round-73 flag below is the 22nd.
     */
    senderAvatar: GroupMessageAvatar? = null,
    /**
     * Round 73 — `true` for an INCOMING group message, whether or
     * not this bubble carries the sender's avatar: the row keeps
     * the 21dp group start on every bubble of a sender run (see
     * [MessageBubble]).
     */
    isIncomingGroup: Boolean = false,
    /**
     * Feedback round 5 — thread search highlight for the caption, same
     * semantics as [MessageBubble.searchHighlight]: every occurrence of the
     * query in `message.body`, current when the search is sitting on this
     * message. Empty by default.
     */
    searchHighlight: SearchHighlight = SearchHighlight(),
    /**
     * Client mode C5 — the download states for this message's
     * attachments, keyed by local attachment id. Empty in hub mode:
     * the previews render as before.
     */
    downloadStates: Map<Long, ClientDownloadState> = emptyMap(),
    /**
     * Client mode C5 — asks the downloader for an attachment's bytes
     * (tap-to-download / tap-to-retry, and the auto-request on
     * render). Null in hub mode: the previews render as before.
     */
    onRequestDownload: ((Long) -> Unit)? = null,
    /**
     * Notes — the encrypted-preview seam ([MediaPreviewOverrides]):
     * when non-null, the previews load from
     * [MediaPreviewOverrides.imageModel] instead of the attachment's
     * own URI (ciphertext for a note attachment), and taps go to
     * [MediaPreviewOverrides.onOpen] instead of the remembered-viewer
     * opener. A null model renders the neutral placeholder — the
     * ciphertext URI is never handed to Coil.
     */
    previewOverrides: MediaPreviewOverrides? = null,
    /**
     * Notes — the note's bubble colour (the AppearanceDialog palette,
     * WCAG-safe for white text), or null for the default brand blue.
     * Outgoing only, like [MessageBubble.customBubbleColorArgb].
     * Was the 20th parameter: the round-71 sender avatar above is
     * the 21st, past the Detekt 20-parameter threshold (suppressed
     * above, like the text bubble).
     */
    customBubbleColorArgb: Int? = null,
    /**
     * Expanded gallery member (Kristin 2026-12-03): the collapsed
     * stack cover-crops every photo to the uniform tile; once
     * expanded, each photo shows at its actual aspect (240dp wide,
     * height from its real dimensions). False everywhere else.
     */
    naturalImageAspect: Boolean = false,
    /**
     * Photo-stack unfold, per attachment (first attachment
     * first): while this message's stack spills out from a tap,
     * each photo's staggered share. A multi-photo MMS carries
     * the whole stack in one message, so its extra photos fold
     * here — the member-item unfold alone left them appearing
     * at once (Kristin 2026-12-04). Empty when no unfold runs.
     */
    groupExpandFractions: List<Float> = emptyList(),
    /** True when this message leads its expanding stack. */
    groupExpandIsLeader: Boolean = false,
    /**
     * Photo-stack unfold, the leader caption's share of the
     * spill (raw progress): the caption slot grows and fades
     * into its final place as the departing captions shrink
     * under the leader by the complementary share, so the
     * caption height transfers during the spill instead of
     * popping back at full height when the progress clears
     * — that pop shoved the whole group up for one frame
     * before the anchor re-pinned it (Kristin 2026-12-07,
     * captioned group SMS flash at the end). Null when no
     * spill runs or this bubble carries no leader caption.
     */
    groupExpandCaptionFraction: Float? = null,
) {
    val isOut = message.isOutgoing
    val cs = MaterialTheme.colorScheme
    // Round 47 — the fill and its text resolve together
    // ([resolveBubbleColors], like [MessageBubble]): the default (no
    // custom colour) is blue for an encrypted message and green
    // `#3BA803` for a plain one, per message — a sent photo in an
    // encrypted thread is still plain MMS today (media encryption
    // is a later round), so it is green: the colour signals whether
    // THIS message went out encrypted. A custom colour still wins.
    // Notes — the note message carries encrypted = true
    // ([toDisplayMessage]), so note media keeps the blue default.
    val bubbleColors = resolveBubbleColors(
        isOutgoing = isOut,
        encrypted = message.encrypted,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    val bgColor = bubbleColors.background
    val outgoingTextColor = bubbleColors.text
    // Feedback round 9 — same rounder bubble language as the text bubbles
    // (24dp corners; was 18dp).
    val shape = RoundedCornerShape(24.dp)

    // X-04 — une seule fonction d'ouverture, paramétrée par la pièce jointe touchée.
    // Round 33 — Relay's own viewer picker ([rememberAttachmentOpener]):
    // media opens resolve the remembered viewer or raise the picker.
    // Notes — the override wins when present: the note opener decrypts
    // to a playback file first, then calls this same picker on the
    // plaintext copy (one remembered viewer per type, shared).
    val defaultOpener = rememberAttachmentOpener()
    val ouvrir: (Attachment) -> Unit = previewOverrides?.onOpen ?: defaultOpener

    // Relay — plus de bouton ⋮ à côté de la bulle : un tap sur la bulle ouvre
    // le menu. Le tap sur une vignette garde l'ouverture de la pièce jointe ;
    // l'appui long sur la vignette ouvre le menu — avant, le `clickable`
    // interne consommait le geste et l'appui long ne faisait rien sur la
    // vignette, donc une image/GIF sans légende n'avait AUCUN chemin vers le
    // menu ni vers les réactions (round 22). Round 23 — the menu's top row
    // IS the quick-reaction row ([BubbleMenu]), so one long-press reaches
    // both the reactions and the items; the round-22 long-press quick bar
    // is gone, replaced by the menu row.
    var menuExpanded by remember { mutableStateOf(false) }
    // Round 23 — long-press opens the full menu (the reaction row is
    // inside it). Shared by the outer column (caption area) and the
    // thumbnails below.
    val onLongPress: () -> Unit = { menuExpanded = true }

    Row(
        // Feedback round 5 — `fillMaxWidth` was missing: without it the row
        // wrapped its content and `Arrangement.End` did nothing, so a SENT
        // image landed on the left like a received one (text and audio rows
        // both fill the width). The overlaid timestamp pill is untouched.
        // Round 72 — an incoming GROUP message starts 21dp in (see
        // [groupMessageRowStartPadding], [MessageBubble]): her
        // design's avatar sits ~12px from the screen edge, not ~3px.
        // Round 73 — the 21dp holds on EVERY incoming group bubble,
        // avatar or not ([isIncomingGroup]): the avatar now shows
        // only on the last bubble of a sender run.
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            )
            .heightIn(min = 32.dp),
        horizontalArrangement = if (isOut) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
            modifier = Modifier.combinedClickable(
                onClick = { menuExpanded = true },
                onLongClick = onLongPress,
            )
                // Tap-to-jump highlight (desktop mirror): the
                // 3px brand ring around the media stack while
                // this message is the jump landing spot (see
                // [jumpHighlightRing]). The stack has no single
                // bubble body (quote box + thumbnails + caption
                // box), so the ring outlines the whole stack.
                .then(jumpHighlightRing(shape)),
        ) {
            // Round 71 item 18 — the reply quote, at the top of
            // the media stack: a box in the bubble's own fill
            // ([bgColor]) carrying the darker quote inside it.
            // A media bubble has no solid text box to embed the
            // quote in (the image IS the bubble), so the quote
            // gets its own bubble-coloured box flush against the
            // preview — the same stack as the caption box below
            // it, not a separate card floating above the bubble.
            // With a caption, the quote still sits above the
            // image (first in the stack, like the text bubble);
            // the caption keeps its own box below.
            if (repliedToPreview != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(bgColor)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    ReplyQuoteCard(
                        preview = repliedToPreview,
                        bubbleColor = bgColor,
                        textColor = if (isOut) outgoingTextColor else cs.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onQuoteClick,
                    )
                }
                Spacer(Modifier.size(4.dp))
            }
            if (!senderLabel.isNullOrBlank()) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    modifier = Modifier.padding(
                        start = if (isOut) 0.dp else 4.dp,
                        end = if (isOut) 4.dp else 0.dp,
                        // A few dp of air between the name and
                        // the media below it (Kristin 2026-12-02:
                        // the name sat right on the video).
                        bottom = 6.dp,
                    ),
                )
            }
            // Feedback round 4 — l'heure (+ statut) est TOUJOURS dans la bulle :
            // sans légende, elle est en surimpression en bas à droite de la
            // dernière vignette (pastille sombre pour rester lisible sur
            // n'importe quelle image, dans les deux thèmes) ; avec une légende,
            // elle vit dans le fond de la légende (voir ci-dessous). Avant, elle
            // se plaçait sous la vignette, hors de tout fond de bulle.
            // Round 72 — the caption-less overlay pill below anchors to
            // the outer Box, whose bottom edge sits BELOW the thumbnail
            // whenever [BubbleReactionOverlay] reserves room for the
            // badge or the group avatar hanging off its bottom edge
            // (see [overlayTimestampBottomPadding]).
            val hasVisibleReaction = message.reactionEmoji?.let {
                IncomingReactionDecoder.isVisibleEmoji(it)
            } == true
            val hasBottomAvatar = senderAvatar != null && !isOut
            val overlayPillBottomPadding = overlayTimestampBottomPadding(
                hasVisibleReaction = hasVisibleReaction,
                hasBottomAvatar = hasBottomAvatar,
            )
            // Joined image+caption bubble: with a caption on a
            // SINGLE image/video message the preview and the
            // caption bar are ONE bubble the full image width
            // (240dp) — the image's top corners rounded and its
            // bottom square, the caption bar's top square and
            // its bottom rounded, no gap between them. Incoming,
            // outgoing and encrypted (which delegates here) all
            // render through this same stack. A multi-image
            // message's caption is a regular text bubble below
            // the images (the separate box), like a file
            // attachment's caption below its tile.
            val hasCaption = message.body.isNotBlank()
            val joinedCaption = mediaCaptionJoined(
                hasCaption = hasCaption,
                attachments = listOf(attachment) + autres,
                body = message.body,
            )
            // The save disc beside every RECEIVED photo (see
            // [saveableImageFor]).
            val anySaveButton = (listOf(attachment) + autres).any {
                saveableImageFor(it, isOut, previewOverrides) != null
            }
            // Expanded stack member carrying several photos with
            // no caption: every photo shows the message time on
            // its own tile (Kristin 2026-12-28 — expanded, every
            // image carries its timestamp), not one pill at the
            // column's bottom. Status rides the last photo only,
            // like a single image bubble. A captioned member
            // keeps its caption-bar time instead of duplicating
            // it on every tile.
            val perPhotoTimestampPills = naturalImageAspect &&
                !hasCaption && autres.isNotEmpty() && showTimestamp
            // Caption-path fix (Kristin 2026-12-03): a SEPARATE
            // caption (multi-image / file) is narrower than the
            // media above it, so the reaction badge / avatar
            // overlay wraps the CAPTION alone — wrapping the whole
            // stack anchored the badge to the photo's right edge
            // at the caption's bottom, floating it far right of a
            // short caption (her emoji under a photo stack). A
            // joined caption is image-width, so the whole-stack
            // wrap stays correct there, and captionless media
            // keeps it too.
            val separateCaption = hasCaption && !joinedCaption
            val previewsContent: @Composable () -> Unit = {
                Box(
                    modifier = if (groupExpandIsLeader) {
                        Modifier.imageGroupLeaderReveal(
                            fraction = groupExpandFractions.firstOrNull(),
                            collapsedHeight = stackTileHeight(
                                (listOf(attachment) + autres.take(2))
                                    .map { it.width to it.height },
                            ),
                        )
                    } else if (autres.isNotEmpty()) {
                        // Multi-photo member: per-photo fold here
                        // (its item does not fold). A single-photo
                        // member folds as an item instead.
                        Modifier.imageGroupReveal(
                            fraction = groupExpandFractions.firstOrNull(),
                            outgoing = isOut,
                        )
                    } else {
                        Modifier
                    },
                ) {
                    MediaPreviewRow(
                        attachment = attachment,
                        previewShape = if (joinedCaption) joinedMediaShape() else shape,
                        bgColor = bgColor,
                        isOutgoing = isOut,
                        onLongClick = onLongPress,
                        onClick = { ouvrir(attachment) },
                        downloadState = downloadStates[attachment.id],
                        onRequestDownload = onRequestDownload,
                        previewOverrides = previewOverrides,
                        outgoingTextColor = outgoingTextColor,
                        naturalImageAspect = naturalImageAspect,
                    )
                    SendingMediaOverlay(
                        sending = mediaSendingProgressVisible(
                            message,
                            listOf(attachment) + autres,
                        ),
                        shape = if (joinedCaption) {
                            joinedMediaShape()
                        } else {
                            shape
                        },
                        messageId = message.id,
                    )
                    if (perPhotoTimestampPills) {
                        ExpandedPhotoTimestampPill(
                            message = message,
                            showStatus = false,
                            anySaveButton = anySaveButton,
                            modifier = Modifier.align(Alignment.BottomEnd),
                        )
                    }
                }
                // X-04 — les pièces jointes suivantes, empilées sous la première, chacune avec son
                // propre tap-to-view. La réaction et la légende restent celles du message.
                // On a joined bubble they stack flush (square
                // corners, no gap) so the stack stays one bubble.
                // Each extra photo carries its own unfold slot
                // (gap included), so a multi-photo MMS spills out
                // phased like separate-message groups.
                autres.forEachIndexed { index, autre ->
                    Column(
                        horizontalAlignment = if (isOut) {
                            Alignment.End
                        } else {
                            Alignment.Start
                        },
                        modifier = Modifier.imageGroupReveal(
                            groupExpandFractions.getOrNull(index + 1),
                            outgoing = isOut,
                        ),
                    ) {
                        if (!joinedCaption) {
                            Spacer(Modifier.size(4.dp))
                        }
                        Box {
                            MediaPreviewRow(
                                attachment = autre,
                                previewShape = if (joinedCaption) {
                                    RoundedCornerShape(0.dp)
                                } else {
                                    shape
                                },
                                bgColor = bgColor,
                                isOutgoing = isOut,
                                onLongClick = onLongPress,
                                onClick = { ouvrir(autre) },
                                downloadState = downloadStates[autre.id],
                                onRequestDownload = onRequestDownload,
                                previewOverrides = previewOverrides,
                                outgoingTextColor = outgoingTextColor,
                                naturalImageAspect = naturalImageAspect,
                            )
                            if (perPhotoTimestampPills) {
                                ExpandedPhotoTimestampPill(
                                    message = message,
                                    showStatus = showStatus &&
                                        index == autres.lastIndex,
                                    anySaveButton = anySaveButton,
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd),
                                )
                            }
                        }
                    }
                }
            }
            val captionContent: @Composable () -> Unit = {
                MediaCaptionBar(
                    message = message,
                    joinedCaption = joinedCaption,
                    timestampOwnRow = true,
                    shape = shape,
                    bgColor = bgColor,
                    textColor = if (isOut) outgoingTextColor else cs.onSurface,
                    showTimestamp = showTimestamp,
                    showStatus = showStatus,
                    onPhoneClick = onPhoneClick,
                    toggles = toggles,
                    searchHighlight = searchHighlight,
                )
            }
            Box {
                if (separateCaption) {
                    Column(
                        horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
                    ) {
                        previewsContent()
                        BubbleReactionOverlay(
                            reactionEmoji = message.reactionEmoji,
                            isOutgoing = isOut,
                            bubbleColor = bgColor,
                            onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                            senderAvatar = senderAvatar,
                        ) {
                            // The caption slot (gap included)
                            // grows with the spill while the
                            // departing captions shrink — height
                            // transfer, no pop at settle. The
                            // overlay reserve outside it stays
                            // constant through the spill.
                            Column(
                                horizontalAlignment = if (isOut) {
                                    Alignment.End
                                } else {
                                    Alignment.Start
                                },
                                modifier = Modifier.imageGroupCaptionReveal(
                                    groupExpandCaptionFraction,
                                ),
                            ) {
                                Spacer(Modifier.size(4.dp))
                                captionContent()
                            }
                        }
                    }
                } else {
                    BubbleReactionOverlay(
                        reactionEmoji = message.reactionEmoji,
                        isOutgoing = isOut,
                        bubbleColor = bgColor,
                        onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                        senderAvatar = senderAvatar,
                        // The badge hangs on the photo's corner, not
                        // under the save disc widening the stack.
                        badgeEndInset = if (anySaveButton) {
                            SAVE_IMAGE_BUTTON_SIZE + SAVE_IMAGE_BUTTON_GAP
                        } else {
                            0.dp
                        },
                    ) {
                        Column(
                            horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
                        ) {
                            previewsContent()
                            if (hasCaption) {
                                // Joined caption slot grows with
                                // the spill (height transfer —
                                // see the separate-caption path).
                                Box(
                                    modifier = Modifier.imageGroupCaptionReveal(
                                        groupExpandCaptionFraction,
                                    ),
                                ) {
                                    captionContent()
                                }
                            }
                        }
                    }
                }
                if (message.body.isBlank() && !perPhotoTimestampPills) {
                    ExpandedPhotoTimestampPill(
                        message = message,
                        showTimestamp = showTimestamp,
                        showStatus = showStatus,
                        anySaveButton = anySaveButton,
                        bottomPadding = overlayPillBottomPadding,
                        modifier = Modifier.align(Alignment.BottomEnd),
                    )
                }
            }
            // Round 62 — the "Retry sending" pill on a failed send: a
            // failed MMS (the common case — a shared image, like the one
            // Kristin reported with just "Not sent" and no way to retry)
            // has NO tap retry at all — a tap opens the viewer or the
            // menu, never [toggles.onRetryFailed] — so the pill is the
            // first retry affordance on this bubble. It sits below the
            // image / caption, on the bubble's side, in the smart-action
            // format. Note the pill only makes the retry VISIBLE: the
            // underlying MMS retry is still refused (see
            // [BubbleMenuToggles.onRetryFailed]), so the tap surfaces
            // the existing "can't be resent" message.
            if (message.showsRetryPill()) {
                SmartActionPill(
                    icon = Icons.Outlined.Refresh,
                    labelRes = R.string.thread_retry_sending,
                    onClick = { toggles?.onRetryFailed?.invoke() },
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            BubbleMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                onCopy = onCopy,
                onForward = onForward,
                onReply = onReply,
                onReact = onReact,
                // Round 23 — the menu's top row IS the quick-reaction row
                // (same bundle [MessageBubble] gets); the applied reaction
                // highlights in it, like the desktop popup. Round 54 —
                // only the USER'S OWN reaction highlights (see
                // [MessageBubble] — someone else's emoji is not a
                // toggle target).
                quickReactions = quickReactions,
                currentReaction = message.reactionEmoji.takeIf { message.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
        }
    }
}

/**
 * The collapsed photo stack: 2+ consecutive photos from one
 * sender as one bubble (the grouped-photos mockup). The oldest
 * photo is the front card; up to two more peek out behind it
 * on the side away from the screen edge (right for a received
 * stack, left for a sent one), TILTED toward that side like a
 * deck of cards — each peek card rotated a few degrees more
 * than the one in front of it, its bottom kept at the front
 * card's bottom so nothing overlaps below the stack — and the
 * rest stay hidden behind the stack whatever the count. The
 * count pill sits top-start inside the front photo
 * ("5 Photos"); when the caller says this stack ends its
 * sender run, the timestamp pill sits bottom-end (the
 * mockup's right side, ~16dp in from the front photo's right
 * edge) and carries the LAST photo's time (and status, on a
 * sent stack). A received stack gets the save disc to its
 * right, saving every photo in the group. Captioned members'
 * captions render as regular text bubbles below the stack, in
 * chronological order — the joined caption bar is only for a
 * single image.
 *
 * Tap expands (the caller flips the group open and the member
 * items unfold below this spot); long-press opens the usual
 * bubble menu for the FIRST member, so reactions / reply /
 * delete stay reachable while collapsed. The reaction badge
 * shows the first visible reaction in the group — a reaction on
 * a hidden photo must not disappear with it — and the group
 * sender avatar rides the stack like a normal bubble's.
 */
@Suppress("LongParameterList")
@Composable
fun ImageGroupStackBubble(
    /** The group's messages, chronological (oldest first). */
    members: List<Message>,
    imageCount: Int,
    senderLabel: String? = null,
    senderAvatar: GroupMessageAvatar? = null,
    isIncomingGroup: Boolean = false,
    customBubbleColorArgb: Int? = null,
    /**
     * Unified timestamp run rule, resolved by the caller from
     * the group's LAST member and the message after the group:
     * a same-sender text/emoji right below carries the time
     * instead of this stack.
     */
    showTimestamp: Boolean = true,
    /** Delivery-status twin of [showTimestamp] for a sent stack. */
    showStatus: Boolean = true,
    onExpand: () -> Unit,
    onDelete: (() -> Unit)? = null,
    onReply: (() -> Unit)? = null,
    onReact: (() -> Unit)? = null,
    quickReactions: QuickReactionConfig? = null,
    onForward: (() -> Unit)? = null,
    toggles: BubbleMenuToggles? = null,
    /** Tap on a phone number inside a caption bubble below the stack. */
    onPhoneClick: (String) -> Unit = {},
    /**
     * Arrival animation trigger: the caller increments this
     * when a newly arrived photo joins this stack while it is
     * on screen, and the deepest peek card slides up into the
     * stack. Zero (the initial value) never animates, so a
     * stack scrolling into view stays still.
     */
    arrivalKey: Int = 0,
    /**
     * Notes — decrypted Coil models for the stack's photos (see
     * [MediaPreviewOverrides]); null = load from each attachment's
     * own URI, as in threads. A note's stored file is ciphertext,
     * so its stack must never hand that URI to Coil.
     */
    previewOverrides: MediaPreviewOverrides? = null,
) {
    val first = members.first()
    val isOut = first.isOutgoing
    val cs = MaterialTheme.colorScheme
    val bubbleColors = resolveBubbleColors(
        isOutgoing = isOut,
        encrypted = first.encrypted,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    val shape = RoundedCornerShape(24.dp)
    val attachments = members.flatMap { it.attachments }
    val front = attachments.first()
    // Two peek edges at most, however many photos hide behind.
    val peeks = attachments.drop(1).take(STACK_PEEK_COUNT)
    val reaction = members.firstNotNullOfOrNull { member ->
        member.reactionEmoji?.takeIf { IncomingReactionDecoder.isVisibleEmoji(it) }
    }
    var menuExpanded by remember { mutableStateOf(false) }
    // Deck geometry (the grouped mockup): the peek cards come
    // out of the SIDE only — never above the front card's top
    // edge (Kristin 2026-12-02: the raised peeks covered the
    // sender name). Each peek is scaled down 5% per depth and
    // offset sideways only (no upward shift), tilting ~3.5°
    // per depth toward the peek side: the scale insets its top
    // by ~8dp/16dp, more than the tilt raises its top corner
    // (~7dp/13dp), so the top stays below the front top and
    // the bottom above the front bottom. The sideways offset
    // (19dp per depth) compensates the scale so the visible
    // sliver still reaches 13dp per depth past the front edge,
    // which is what the layout reserves.
    val peekLayoutStepX = 13.dp
    val peekCardStepX = 19.dp
    val peekCardStepY = 0.dp
    val stackWidth = MEDIA_IMAGE_WIDTH + peekLayoutStepX * peeks.size
    // Kristin's smallest-image rule (2026-12-04): size the
    // stack tile with the most constrained visible layer in
    // mind, so a square front is not cover-zoomed into the
    // full portrait tile while its back layer towers over it.
    val stackHeight = stackTileHeight(
        (listOf(front) + peeks).map { it.width to it.height },
    )
    // Arrival: a photo joining the stack slides up into it —
    // the deepest peek card rises from below with a subtle
    // settle and fades in (standard motion, Kristin 2026-12-26).
    // Slow spatial: at default speed the join read as a snap
    // (Kristin 2026-12-26). Driven only by [arrivalKey] changes
    // after first composition.
    val arrivalProgress = remember { Animatable(1f) }
    LaunchedEffect(arrivalKey) {
        if (arrivalKey > 0) {
            arrivalProgress.snapTo(0f)
            arrivalProgress.animateTo(
                targetValue = 1f,
                animationSpec = RelayMotion.slowSpatial(),
            )
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
                top = 3.dp,
                bottom = 3.dp,
            ),
        horizontalArrangement = if (isOut) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(horizontalAlignment = if (isOut) Alignment.End else Alignment.Start) {
            if (!senderLabel.isNullOrBlank()) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurface,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    modifier = Modifier.padding(
                        start = if (isOut) 0.dp else 4.dp,
                        end = if (isOut) 4.dp else 0.dp,
                        // The mockup's name-to-image gap; the
                        // peeks never rise above the front card
                        // (see the deck geometry below), so no
                        // extra clearance per peek.
                        bottom = 6.dp,
                    ),
                )
            }
            // Caption-path fix (Kristin 2026-12-03): with
            // captions below the stack, the badge / avatar
            // overlay wraps the CAPTIONS alone (anchored to the
            // last caption's inner edge — wrapping the whole
            // stack floated the heart far right of her narrow
            // emoji caption), and the run timestamp/status moves
            // off the stack pill into the last caption bubble,
            // right-aligned like a text bubble's. Captionless
            // stacks keep the whole-stack wrap + pill.
            val captionedMembers =
                com.relay.sms.ui.screens.thread.imageGroupCaptionedMembers(members)
            val stackRowContent: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(width = stackWidth, height = stackHeight)
                            .then(jumpHighlightRing(shape)),
                    ) {
                        // Behind cards first (farthest peek drawn
                        // first), then the front card on top. A
                        // received stack peeks right, a sent one
                        // peeks left, so the edges always face the
                        // middle of the screen.
                        peeks.asReversed().forEachIndexed { reversedIndex, peek ->
                            val depth = peeks.size - reversedIndex
                            // The deepest peek carries the arrival
                            // slide: it rises into the stack from
                            // below (the newest photo joining the
                            // deck, even when the newest itself
                            // hides behind two peeks).
                            val isDeepestPeek = depth == peeks.size
                            val arrival = if (isDeepestPeek) {
                                arrivalProgress.value
                            } else {
                                1f
                            }
                            Box(
                                modifier = Modifier
                                    .offset(
                                        x = if (isOut) {
                                            peekLayoutStepX * peeks.size -
                                                peekCardStepX * depth
                                        } else {
                                            peekCardStepX * depth
                                        },
                                        y = peekCardStepY * depth +
                                            56.dp * (1f - arrival.coerceIn(0f, 1f)),
                                    )
                                    .graphicsLayer {
                                        // Tilt toward the peek side,
                                        // ~3.5° more per depth (the
                                        // mockup's deck). A sent
                                        // stack mirrors: peeks left,
                                        // tilted left.
                                        rotationZ = (if (isOut) -1f else 1f) *
                                            STACK_PEEK_TILT_DEGREES * depth
                                        // Scaled down per depth so
                                        // the tilted top corner
                                        // stays below the front
                                        // card's top edge.
                                        val peekScale = 1f - 0.05f * depth
                                        scaleX = peekScale
                                        scaleY = peekScale
                                        alpha = arrival.coerceIn(0f, 1f)
                                    }
                                    // Uniform cover tile, clipped:
                                    // a taller peek photo can never
                                    // poke out below the front card.
                                    .size(
                                        width = MEDIA_IMAGE_WIDTH,
                                        height = stackHeight,
                                    )
                                    .clip(shape),
                            ) {
                                ImagePreview(
                                    attachment = peek,
                                    modelOverride = previewOverrides?.imageModel?.invoke(peek),
                                    hasOverride = previewOverrides != null,
                                    shape = shape,
                                    bgColor = bubbleColors.background,
                                    onLongClick = { menuExpanded = true },
                                    onClick = onExpand,
                                    uniformTile = true,
                                    uniformTileHeight = stackHeight,
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .offset(
                                    x = if (isOut) {
                                        peekLayoutStepX * peeks.size
                                    } else {
                                        0.dp
                                    },
                                    y = 0.dp,
                                )
                                .size(
                                    width = MEDIA_IMAGE_WIDTH,
                                    height = stackHeight,
                                )
                                .clip(shape),
                        ) {
                            ImagePreview(
                                attachment = front,
                                modelOverride = previewOverrides?.imageModel?.invoke(front),
                                hasOverride = previewOverrides != null,
                                shape = shape,
                                bgColor = bubbleColors.background,
                                onLongClick = { menuExpanded = true },
                                onClick = onExpand,
                                uniformTile = true,
                                uniformTileHeight = stackHeight,
                            )
                            // Count pill, top-start inside the
                            // front photo (the mockup).
                            Text(
                                text = pluralStringResource(
                                    R.plurals.image_group_photo_count,
                                    imageCount,
                                    imageCount,
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(start = 10.dp, top = 10.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(Color.Black.copy(alpha = 0.45f))
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                            // Sending bar, no close button: a
                            // pending member is one MMS in
                            // flight (see
                            // [mediaSendingProgressVisible]).
                            SendingMediaOverlay(
                                sending = members.any { member ->
                                    mediaSendingProgressVisible(
                                        member,
                                        member.attachments,
                                    )
                                },
                                shape = shape,
                            )
                            // Timestamp pill, bottom-end of the
                            // front photo (the mockup's right
                            // side: the pill's right edge ~16dp
                            // in from the photo's), carrying the
                            // last photo's time / status.
                            BubbleTimestamp(
                                message = members.last(),
                                showTimestamp = showTimestamp && captionedMembers.isEmpty(),
                                showStatus = showStatus && captionedMembers.isEmpty(),
                                textColor = Color.White,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 16.dp, bottom = 8.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black.copy(alpha = 0.5f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (!isOut) {
                        Spacer(Modifier.width(SAVE_IMAGE_STACK_BUTTON_GAP))
                        SaveImageButton(
                            // Overrides = encrypted/note stack:
                            // save decrypted bytes, never the
                            // ciphertext file.
                            images = attachments.mapNotNull {
                                saveableImageFor(it, false, previewOverrides)
                            },
                        )
                    }
                }
            }
            if (captionedMembers.isEmpty()) {
                BubbleReactionOverlay(
                    reactionEmoji = reaction,
                    isOutgoing = isOut,
                    bubbleColor = bubbleColors.background,
                    onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                    senderAvatar = senderAvatar,
                    badgeEndInset = if (!isOut) {
                        SAVE_IMAGE_BUTTON_SIZE + SAVE_IMAGE_STACK_BUTTON_GAP
                    } else {
                        0.dp
                    },
                ) {
                    stackRowContent()
                }
            } else {
                stackRowContent()
                BubbleReactionOverlay(
                    reactionEmoji = reaction,
                    isOutgoing = isOut,
                    bubbleColor = bubbleColors.background,
                    onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                    senderAvatar = senderAvatar,
                ) {
                    Column(
                        horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
                    ) {
                        captionedMembers.forEachIndexed { index, captioned ->
                            Spacer(Modifier.size(4.dp))
                            StackCaptionBubble(
                                message = captioned,
                                isOutgoing = isOut,
                                customBubbleColorArgb = customBubbleColorArgb,
                                onExpand = onExpand,
                                onLongClick = { menuExpanded = true },
                                onPhoneClick = onPhoneClick,
                                toggles = toggles,
                                // The last caption carries the
                                // stack's run time/status (the
                                // last photo's), right-aligned.
                                timestampMessage = if (
                                    index == captionedMembers.lastIndex
                                ) {
                                    members.last()
                                } else {
                                    null
                                },
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                            )
                        }
                    }
                }
            }
            BubbleMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                onForward = onForward,
                onReply = onReply,
                onReact = onReact,
                quickReactions = quickReactions,
                currentReaction = first.reactionEmoji.takeIf { first.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
        }
    }
}

/** Peek edges behind a collapsed photo stack, at most. */
private const val STACK_PEEK_COUNT = 2

/** Peek-card tilt per depth, in degrees (the grouped mockup's deck). */
private const val STACK_PEEK_TILT_DEGREES = 3.5f

/**
 * One captioned member's caption below a collapsed stack: a
 * regular text bubble (wrap width, 24dp corners, 15dp × 9dp
 * caption padding, the member's own bubble colours — an
 * encrypted member's caption bubble is blue like its photo).
 * Tap expands the stack like tapping the stack itself;
 * long-press opens the stack's menu. Linkified like every
 * caption.
 */
@Suppress("LongParameterList")
@Composable
internal fun StackCaptionBubble(
    message: Message,
    isOutgoing: Boolean,
    customBubbleColorArgb: Int?,
    onExpand: () -> Unit,
    onLongClick: () -> Unit,
    onPhoneClick: (String) -> Unit,
    toggles: BubbleMenuToggles?,
    /** The stack's last photo, when this caption carries its time. */
    timestampMessage: Message? = null,
    showTimestamp: Boolean = false,
    showStatus: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val colors = resolveBubbleColors(
        isOutgoing = isOutgoing,
        encrypted = message.encrypted,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    // Caption-path fix: an emoji-only caption gets the
    // standalone big-emoji treatment (64sp, no bubble fill) —
    // the caption path rendered it small in a bubble while a
    // standalone emoji message in the same group rendered big
    // (Kristin 2026-12-03). The timestamp sits on its own row,
    // right-aligned under the caption like a text bubble's.
    val bigEmoji = message.body.isEmojiOnlyMessage()
    val textColor = if (bigEmoji || !isOutgoing) cs.onSurface else colors.text
    Column(
        modifier = Modifier
            // Regular text-bubble width: long captions wrap
            // like ordinary messages instead of squeezing into
            // the photo width. The reaction overlay wraps this
            // caption, so its badge follows the caption edge.
            .widthIn(max = MEDIA_CAPTION_MAX_WIDTH)
            .clip(RoundedCornerShape(24.dp))
            .then(if (bigEmoji) Modifier else Modifier.background(colors.background))
            .combinedClickable(onClick = onExpand, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MessageTextWithLinks(
            text = message.body,
            messageId = message.id,
            style = if (bigEmoji) {
                MaterialTheme.typography.bodyLarge.copy(fontSize = 64.sp)
            } else {
                MaterialTheme.typography.bodyLarge
            },
            color = textColor,
            onPhoneClick = onPhoneClick,
            onSmartAction = toggles?.onSmartAction ?: {},
        )
        if (timestampMessage != null) {
            BubbleTimestamp(
                message = timestampMessage,
                showTimestamp = showTimestamp,
                showStatus = showStatus,
                textColor = textColor,
                modifier = Modifier.align(Alignment.End),
            )
        }
    }
}

/**
 * A sticker, by name marker, the Telegram type, or sticker shape.
 * The name arm contains (not startsWith) and the shape arm covers
 * known/probed dimensions, matching [isAnimatedStickerCandidate]:
 * an older row whose marker was stripped must not group into a
 * photo stack or grow a save disc once its shape is known
 * (Kristin 2026-12-16, old stickers boxed in the thread).
 * Shape alone is not proof, though: a probed-opaque small image
 * is a photo (Maria's bunny greeting cards, Kristin 2026-12-28 —
 * downscaled inside the sticker canvas, opaque edge to edge),
 * so the shape arm stands down on a `hasTransparency == false`
 * verdict; the marker/Telegram arms never do.
 */
internal fun Attachment.isStickerAttachment(): Boolean =
    isStickerMarkerAttachment() ||
        isTelegramSticker() ||
        isStickerShapedRaster()

/** The name-marker arm alone: conclusive, whatever the shape/opacity. */
internal fun Attachment.isStickerMarkerAttachment(): Boolean =
    fileName?.contains("sticker", ignoreCase = true) == true

/**
 * Whether the save disc belongs beside this attachment: a real
 * photo or video, not a sticker (stickers render bare and are
 * not gallery material). GIFs count — they save as GIFs.
 */
internal fun Attachment.isSaveableImage(): Boolean =
    (isImage || isVideo) && !isStickerAttachment()

/**
 * The saveable form of [attachment], or null when no save disc
 * belongs beside it: an outgoing photo/video (already the
 * user's), a sticker, media whose bytes have not landed in
 * client mode, or — with an override (encrypted media / notes)
 * — media whose decrypted bytes are not available yet, where
 * saving the stored file would copy ciphertext into the
 * gallery. An encrypted video's model is a frame bitmap, so its
 * bytes come from the override's save provider instead.
 */
internal fun saveableImageFor(
    attachment: Attachment,
    isOutgoing: Boolean,
    previewOverrides: MediaPreviewOverrides?,
): SaveableImage? {
    if (isOutgoing || !attachment.isSaveableImage()) return null
    val overrideBytes = previewOverrides?.imageModel?.invoke(attachment) as? ByteArray
    val saveBytes = previewOverrides?.saveBytes
    if (previewOverrides != null && overrideBytes == null && saveBytes == null) return null
    if (previewOverrides == null && attachment.localUri.isBlank()) return null
    return SaveableImage(
        attachment,
        overrideBytes,
        saveBytes?.let { provider -> { provider(attachment) } },
    )
}

/**
 * One expanded-stack photo's own timestamp pill, styled like
 * the captionless bubble's overlay pill. The lock rides it
 * through [BubbleTimestamp]; [showStatus] is true only on
 * the member's last photo.
 */
@Composable
private fun ExpandedPhotoTimestampPill(
    message: Message,
    showStatus: Boolean,
    anySaveButton: Boolean,
    modifier: Modifier = Modifier,
    showTimestamp: Boolean = true,
    bottomPadding: androidx.compose.ui.unit.Dp = 8.dp,
) {
    BubbleTimestamp(
        message = message,
        showTimestamp = showTimestamp,
        showStatus = showStatus,
        textColor = Color.White,
        modifier = modifier
            .padding(
                end = if (anySaveButton) {
                    8.dp + SAVE_IMAGE_BUTTON_SIZE + SAVE_IMAGE_BUTTON_GAP
                } else {
                    8.dp
                },
                bottom = bottomPadding,
            )
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.5f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/**
 * One preview with its save disc to the right, vertically
 * centred on the photo (the mockup). The caption bar below keeps
 * the photo's width and start edge, so a joined bubble reads as
 * one bubble with the disc beside its photo half.
 */
@Suppress("LongParameterList")
@Composable
private fun MediaPreviewRow(
    attachment: Attachment,
    previewShape: androidx.compose.ui.graphics.Shape,
    bgColor: Color,
    isOutgoing: Boolean,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
    downloadState: ClientDownloadState?,
    onRequestDownload: ((Long) -> Unit)?,
    previewOverrides: MediaPreviewOverrides?,
    outgoingTextColor: Color,
    naturalImageAspect: Boolean = false,
) {
    // A sticker whose marker/dimensions are missing (old
    // encrypted key, generated name) must not carry a photo's
    // save disc (Kristin 2026-12-28: the grouped cat sticker
    // showed one). The legacy header probe classifies it;
    // cached results seed instantly, and its landing
    // recomposes this row so the disc drops.
    val overrideModel = previewOverrides?.imageModel?.invoke(attachment)
    val (probedDimensions, _) = rememberProbedStickerDimensions(
        attachment = attachment,
        modelOverride = overrideModel,
        hasOverride = previewOverrides != null,
        enabled = previewOverrides == null || overrideModel != null,
        onSystemPart = {},
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        MediaPreview(
            attachment,
            previewShape,
            bgColor,
            isOutgoing,
            onLongClick = onLongClick,
            onClick = onClick,
            downloadState = downloadState,
            onRequestDownload = onRequestDownload,
            imageModel = previewOverrides?.imageModel,
            previewOverrides = previewOverrides,
            outgoingTextColor = outgoingTextColor,
            naturalImageAspect = naturalImageAspect,
        )
        saveableImageFor(
            attachment.withProbedDimensions(probedDimensions),
            isOutgoing,
            previewOverrides,
        )?.let { saveable ->
            Spacer(Modifier.width(SAVE_IMAGE_BUTTON_GAP))
            SaveImageButton(images = listOf(saveable))
        }
    }
}

/** Une pièce jointe, selon son type : vignette, icône vidéo ou icône de fichier. */
@Composable
private fun MediaPreview(
    attachment: Attachment,
    shape: androidx.compose.ui.graphics.Shape,
    bgColor: androidx.compose.ui.graphics.Color,
    isOutgoing: Boolean,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
    downloadState: ClientDownloadState? = null,
    onRequestDownload: ((Long) -> Unit)? = null,
    /**
     * Notes — the decrypted Coil model resolver (see
     * [MediaPreviewOverrides.imageModel]). Null = no override: the
     * previews load from the attachment's own URI, as before.
     */
    imageModel: ((Attachment) -> Any?)? = null,
    /**
     * The full override seam, for the file card's download icon:
     * saving needs the decrypted bytes, not just the model.
     */
    previewOverrides: MediaPreviewOverrides? = null,
    /**
     * Notes — the text colour on an outgoing tile: the bubble's
     * resolved text colour ([resolveBubbleColors] — [onBrandBlue]
     * on blue, white on green and on a custom bubble colour).
     */
    outgoingTextColor: androidx.compose.ui.graphics.Color,
    naturalImageAspect: Boolean = false,
) {
    // Client mode C5 — no bytes yet: the download tile replaces the
    // type preview entirely (a blank URI would render a hole). The
    // tile only shows for a synced row (`hubAttachmentId != null`)
    // in client mode (`onRequestDownload != null`): a hub-mode row
    // with a missing file has nothing to download, and keeps the old
    // placeholder behavior. A `Downloaded` state means the bytes
    // landed and the row is about to re-emit with its URI — the type
    // preview renders meanwhile, as before.
    val downloadable = attachment.hubAttachmentId != null && onRequestDownload != null
    val awaitingBytes = attachment.localUri.isBlank() &&
        downloadState != ClientDownloadState.Downloaded
    if (downloadable && awaitingBytes) {
        DownloadTile(
            attachment = attachment,
            state = downloadState,
            shape = shape,
            bgColor = bgColor,
            isOutgoing = isOutgoing,
            onLongClick = onLongClick,
            onRequestDownload = onRequestDownload,
            outgoingTextColor = outgoingTextColor,
        )
        return
    }
    when {
        attachment.isImage || attachment.isTelegramSticker() -> ImagePreview(
            attachment = attachment,
            shape = shape,
            bgColor = bgColor,
            onLongClick = onLongClick,
            onClick = onClick,
            modelOverride = imageModel?.invoke(attachment),
            hasOverride = imageModel != null,
            naturalAspect = naturalImageAspect,
        )
        attachment.mimeType.startsWith("video/", ignoreCase = true) ->
            VideoPreview(
                attachment = attachment,
                shape = shape,
                bgColor = bgColor,
                isOutgoing = isOutgoing,
                onLongClick = onLongClick,
                onClick = onClick,
                modelOverride = imageModel?.invoke(attachment),
                hasOverride = imageModel != null,
                outgoingTextColor = outgoingTextColor,
            )
        else -> IconAttachment(
            attachment = attachment,
            icon = painterResource(fileTypeIconRes(attachment)),
            iconLabelRes = R.string.attachment_file_label,
            shape = shape,
            bgColor = bgColor,
            isOutgoing = isOutgoing,
            onLongClick = onLongClick,
            onClick = onClick,
            outgoingTextColor = outgoingTextColor,
            previewOverrides = previewOverrides,
        )
    }
}

/**
 * Client mode C5 — the tile for an attachment whose bytes have not
 * landed yet: same size/shape as the image tile (240 dp box,
 * rounded, bubble colour), so the thread layout never jumps when
 * the bytes arrive.
 *
 * Auto-request on render when the state is missing or
 * [ClientDownloadState.NotDownloaded] (the desktop rule: the user
 * never has to tap). A failed download needs a deliberate tap — a
 * failed download must not loop — and an empty file is final (the
 * bytes genuinely do not exist on the phone). Long-press still
 * opens the menu.
 */
@Composable
private fun DownloadTile(
    attachment: Attachment,
    state: ClientDownloadState?,
    shape: androidx.compose.ui.graphics.Shape,
    bgColor: androidx.compose.ui.graphics.Color,
    isOutgoing: Boolean,
    onLongClick: () -> Unit,
    onRequestDownload: (Long) -> Unit,
    /** Notes — the text colour on an outgoing tile (white on a custom bubble colour). */
    outgoingTextColor: androidx.compose.ui.graphics.Color,
) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val thumb = attachment.hubAttachmentId?.let {
        java.io.File(context.cacheDir, "sync_thumbs/$it.jpg")
    }?.takeIf { it.isFile }
    val textColor = if (isOutgoing) outgoingTextColor else cs.onSurface
    if (state == null || state is ClientDownloadState.NotDownloaded) {
        LaunchedEffect(attachment.id) { onRequestDownload(attachment.id) }
    }
    Box(
        modifier = Modifier
            .size(
                width = MEDIA_IMAGE_WIDTH,
                height = if (attachment.isGifAttachment()) {
                    gifTileHeight(attachment.width, attachment.height)
                } else {
                    MEDIA_IMAGE_HEIGHT
                },
            )
            .clip(shape)
            .background(bgColor)
            .combinedClickable(
                onClick = {
                    // Downloading + Empty are not tappable: a
                    // download already runs, and an empty file has
                    // nothing to fetch.
                    if (state == null || state is ClientDownloadState.NotDownloaded ||
                        state is ClientDownloadState.Failed
                    ) {
                        onRequestDownload(attachment.id)
                    }
                },
                onLongClick = onLongClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (thumb != null) {
            AsyncImage(
                model = thumb,
                contentDescription = null,
                contentScale = imagePreviewContentScale(attachment.isGifAttachment()),
                modifier = Modifier.fillMaxSize().alpha(0.5f),
            )
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(16.dp),
        ) {
            when (state) {
                is ClientDownloadState.Downloading -> {
                    CircularProgressIndicator(color = textColor)
                    Spacer(Modifier.size(12.dp))
                    val label = if (state.totalBytes > 0) {
                        val percent = (state.receivedBytes * 100 / state.totalBytes).toInt()
                        "$percent%"
                    } else {
                        stringResource(R.string.client_attachment_downloading)
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = textColor,
                    )
                }
                is ClientDownloadState.Failed -> {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        tint = textColor,
                        modifier = Modifier.size(40.dp),
                    )
                    Spacer(Modifier.size(12.dp))
                    Text(
                        text = stringResource(R.string.client_attachment_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = textColor,
                    )
                }
                is ClientDownloadState.Empty -> {
                    Icon(
                        imageVector = Icons.Outlined.AttachFile,
                        contentDescription = null,
                        tint = textColor,
                        modifier = Modifier.size(40.dp),
                    )
                    Spacer(Modifier.size(12.dp))
                    Text(
                        text = stringResource(R.string.client_attachment_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = textColor,
                    )
                }
                // NotDownloaded / no state yet / Downloaded (unreachable
                // here — MediaPreview filters it): tap to download.
                else -> {
                    Icon(
                        imageVector = Icons.Outlined.Download,
                        contentDescription = null,
                        tint = textColor,
                        modifier = Modifier.size(40.dp),
                    )
                    Spacer(Modifier.size(12.dp))
                    Text(
                        text = stringResource(R.string.client_attachment_tap_download),
                        style = MaterialTheme.typography.bodyMedium,
                        color = textColor,
                    )
                }
            }
            attachment.fileName?.takeIf { it.isNotBlank() }?.let { name ->
                Spacer(Modifier.size(8.dp))
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor.copy(alpha = 0.7f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Round 36 — whether the image tile paints the bubble colour
 * behind the image: only when NO image will render — a note whose
 * override model is null (decrypting, or the decrypt failed). A
 * loaded image (a photo, a GIF, a transparent sticker PNG) never
 * gets the colour behind it: its transparent pixels show the
 * thread, so a sticker renders bare. The plain path ([hasOverride]
 * false) always has an image to try — or the error painter's tile
 * on failure — so it never needs the placeholder.
 */
internal fun imagePreviewShowsPlaceholderBackground(
    hasOverride: Boolean,
    modelOverride: Any?,
): Boolean = hasOverride && modelOverride == null

/**
 * Round 72 — the bottom padding of the caption-less overlay
 * timestamp pill ([BubbleTimestamp] over the thumbnail in
 * [MediaAttachmentBubble]): the pill anchors to the outer Box,
 * whose bottom edge sits BELOW the media stack whenever
 * [BubbleReactionOverlay] reserves room for the badge (20dp) or
 * the group avatar ([GROUP_AVATAR_BOTTOM_RESERVE], 10dp) hanging
 * off its bottom edge. Without compensation the pill was pushed
 * 20dp down with a reaction, landing 12dp BELOW the thumbnail in
 * the exact band the badge occupies, so the badge covered the
 * pill's right end (the lock — Kristin's round-71 screenshot,
 * the timestamp pill floating below the "Dang looks sooo
 * good" bubble). With a reaction the pill sits 4dp higher still,
 * the same 8dp clearance the text bubbles keep between their
 * timestamp line and the badge (the badge intrudes ~4dp above
 * the thumbnail's bottom edge). The overlay wraps the whole
 * stack (joined caption included), so the reserve is always at
 * the stack's bottom — however many attachments it holds.
 */
internal fun overlayTimestampBottomPadding(
    hasVisibleReaction: Boolean,
    hasBottomAvatar: Boolean,
): Dp = when {
    // 20dp = the badge reserve, +4dp = the extra lift.
    hasVisibleReaction -> 8.dp + 20.dp + 4.dp
    // [GROUP_AVATAR_BOTTOM_RESERVE] = the avatar reserve: the
    // pill keeps its usual 8dp spot over the thumbnail.
    hasBottomAvatar -> 8.dp + GROUP_AVATAR_BOTTOM_RESERVE
    else -> 8.dp
}

/**
 * Joined image+caption bubble — whether the caption bar joins
 * the preview into one bubble: only with a caption, only for a
 * SINGLE image/video tile. A multi-image message's caption is
 * a regular text bubble below the images, never a joined bar
 * (and a collapsed stack's captions likewise sit below the
 * stack); a file tile is a variable-width row, so its caption
 * keeps the separate box too. Pure, so the gate is
 * unit-tested.
 */
internal fun mediaCaptionJoined(
    hasCaption: Boolean,
    attachments: List<Attachment>,
    body: String = "",
): Boolean = hasCaption && attachments.size == 1 &&
    attachments.all { it.isImage || it.isVideo } &&
    // An emoji-only caption never joins: it renders big with
    // no bubble fill below the (fully rounded) image, like a
    // standalone emoji message (Kristin 2026-12-03).
    !body.isEmojiOnlyMessage() &&
    // A LONG caption never joins either: the joined bar is
    // pinned to the 240dp image width, so a long MMS text
    // (Kristin's spam flyer, 2026-12-06) wrapped into a tall
    // narrow column instead of the normal 320dp bubble width.
    // Past the cap it renders as the separate regular caption
    // bubble below the fully rounded image, like a
    // multi-image caption. Short captions keep the joined
    // one-bubble look.
    body.trim().length <= JOINED_CAPTION_MAX_CHARS

/** Longest caption that still joins the image-width bar. */
internal const val JOINED_CAPTION_MAX_CHARS = 160

/** The joined bubble's image shape: top corners rounded (24dp), bottom square. */
internal fun joinedMediaShape(): RoundedCornerShape = RoundedCornerShape(
    topStart = 24.dp,
    topEnd = 24.dp,
    bottomStart = 0.dp,
    bottomEnd = 0.dp,
)

/** The joined bubble's caption-bar shape: top square, bottom corners rounded (24dp). */
internal fun joinedCaptionShape(): RoundedCornerShape = RoundedCornerShape(
    topStart = 0.dp,
    topEnd = 0.dp,
    bottomStart = 24.dp,
    bottomEnd = 24.dp,
)

/**
 * The caption bar under a media preview: caption text at the
 * bar's full width, time/status on its own row below it,
 * right-aligned like a text bubble's.
 *
 * The own row is also what clears the group sender avatar: its
 * 36dp backing disc hangs off the bubble's bottom-start corner
 * (offset -10dp / +10dp, see [BubbleReactionOverlay]), so it
 * reaches 26dp above the bubble's bottom edge and 26dp in from
 * its left edge — over caption text that starts 15dp in and,
 * inset, ends 9dp above the bottom (Kristin's screenshot: the
 * avatar covered the first letter of the caption's last line,
 * with the time inset on that same line). With the time on its
 * own row the caption's last line ends 29dp above the bottom
 * (9dp bar padding + the 14dp meta line + the 6dp gap), 3dp
 * clear of the disc. The avatar only rides the last bubble of a
 * sender run, where the timestamp shows, so the meta row is
 * there whenever the avatar is; when no meta renders the
 * spaced column adds no phantom gap.
 */
@Composable
private fun MediaCaptionBar(
    message: Message,
    joinedCaption: Boolean,
    timestampOwnRow: Boolean,
    shape: RoundedCornerShape,
    bgColor: Color,
    textColor: Color,
    showTimestamp: Boolean,
    showStatus: Boolean,
    onPhoneClick: (String) -> Unit,
    toggles: BubbleMenuToggles?,
    searchHighlight: SearchHighlight,
) {
    val bigEmoji = message.body.isEmojiOnlyMessage()
    val captionTextColor = if (bigEmoji) {
        MaterialTheme.colorScheme.onSurface
    } else {
        textColor
    }
    val barModifier = Modifier
        .then(
            // Joined: exactly the image width (one bubble with
            // the photo). Separate: hug the caption + timestamp
            // row up to the regular text-bubble cap — a short
            // caption still hugs its content, while a long one
            // wraps like an ordinary message.
            if (joinedCaption) {
                Modifier.width(MEDIA_IMAGE_WIDTH)
            } else {
                Modifier.widthIn(max = MEDIA_CAPTION_MAX_WIDTH)
            },
        )
        .clip(if (joinedCaption) joinedCaptionShape() else shape)
        .then(if (bigEmoji) Modifier else Modifier.background(bgColor))
        // The regular bubble's caption padding: 16dp × 12dp.
        .padding(horizontal = 16.dp, vertical = 12.dp)
    if (timestampOwnRow || bigEmoji) {
        Column(
            modifier = barModifier,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MediaCaptionText(
                message = message,
                textColor = captionTextColor,
                onPhoneClick = onPhoneClick,
                toggles = toggles,
                searchHighlight = searchHighlight,
            )
            BubbleTimestamp(
                message = message,
                showTimestamp = showTimestamp,
                showStatus = showStatus,
                textColor = captionTextColor,
                modifier = Modifier.align(Alignment.End),
            )
        }
    } else {
        Row(
            verticalAlignment = Alignment.Bottom,
            modifier = barModifier,
        ) {
            MediaCaptionText(
                message = message,
                textColor = captionTextColor,
                onPhoneClick = onPhoneClick,
                toggles = toggles,
                searchHighlight = searchHighlight,
                // Joined: fill the image-width bar so the time
                // sits at its right edge. Separate: wrap the
                // caption (fill = false) so a short caption
                // hugs its text + timestamp instead of
                // stretching to the image width.
                modifier = if (joinedCaption) {
                    Modifier.weight(1f)
                } else {
                    Modifier.weight(1f, fill = false)
                },
            )
            Spacer(Modifier.width(8.dp))
            BubbleTimestamp(
                message = message,
                showTimestamp = showTimestamp,
                showStatus = showStatus,
                textColor = captionTextColor,
            )
        }
    }
}

/** The caption text itself, linkified like a plain SMS body. */
@Composable
private fun MediaCaptionText(
    message: Message,
    textColor: Color,
    onPhoneClick: (String) -> Unit,
    toggles: BubbleMenuToggles?,
    searchHighlight: SearchHighlight,
    modifier: Modifier = Modifier,
) {
    // v1.3.11 (F4) — linkify the caption so phone numbers + URLs
    // inside an image / file / video caption are tappable just
    // like in a plain SMS body. Round 47 — [textColor] is the
    // bubble's resolved text colour: [onBrandBlue] on the blue
    // fill, white on the green fill and on a custom colour,
    // on-surface incoming.
    MessageTextWithLinks(
        text = message.body,
        messageId = message.id,
        style = if (message.body.isEmojiOnlyMessage()) {
            MaterialTheme.typography.bodyLarge.copy(fontSize = 64.sp)
        } else {
            MaterialTheme.typography.bodyLarge
        },
        color = textColor,
        onPhoneClick = onPhoneClick,
        // Round 53 — smart-action taps ride the toggles bundle
        // (see [BubbleMenuToggles]).
        onSmartAction = toggles?.onSmartAction ?: {},
        searchHighlight = searchHighlight,
        modifier = modifier,
    )
}

/**
 * Thumbnail image via Coil. Tap = ACTION_VIEW; round 22 — long-press opens
 * the menu (round 23: the menu's top row IS the quick-reaction row, so the
 * round-22 long-press quick bar is gone).
 *
 * Round 16 — the image loads through a local loader with the GIF decoder
 * (`io.coil-kt:coil-gif`), so animated GIFs play in the thread instead of
 * showing a static first frame. Same pattern as the video-frame loader in
 * [VideoPreview]. The 1dp border is gone: it read as a blue outline in
 * dark mode — the rounded clip alone shapes the bubble.
 */
/**
 * Tile height for a photo preview: the uniform cover tile
 * ([MEDIA_IMAGE_HEIGHT]) normally — every stack member identical,
 * whatever the photo's real height — and the photo's actual
 * aspect at tile width for an expanded gallery member (capped so
 * an extreme panorama/portrait cannot swallow the thread).
 * Unknown dimensions keep the uniform tile.
 */
internal fun naturalAspectTileHeight(
    naturalAspect: Boolean,
    widthPx: Int?,
    heightPx: Int?,
): androidx.compose.ui.unit.Dp {
    if (!naturalAspect || widthPx == null || heightPx == null) {
        return MEDIA_IMAGE_HEIGHT
    }
    if (widthPx <= 0 || heightPx <= 0) {
        return MEDIA_IMAGE_HEIGHT
    }
    val aspectHeight = MEDIA_IMAGE_WIDTH * (heightPx.toFloat() / widthPx.toFloat())
    return aspectHeight.coerceIn(80.dp, 560.dp)
}

/**
 * Collapsed stack tile height from the visible layers'
 * dimensions (Kristin 2026-12-04: size with the smallest
 * image in mind). The most constrained layer — the smallest
 * natural height at tile width — sets the tile, clamped so
 * a panorama cannot flatten the stack and a portrait group
 * keeps the full uniform tile. Every layer then cover-crops
 * to that one size: no side gaps, no mismatched heights,
 * and the constrained photo is not excessively zoomed.
 * Unknown dimensions keep the fixed uniform tile.
 */
internal fun stackTileHeight(
    dimensions: List<Pair<Int?, Int?>>,
): androidx.compose.ui.unit.Dp {
    val smallest = dimensions.mapNotNull { (widthPx, heightPx) ->
        if (widthPx == null || heightPx == null) {
            null
        } else if (widthPx <= 0 || heightPx <= 0) {
            null
        } else {
            MEDIA_IMAGE_WIDTH * (heightPx.toFloat() / widthPx.toFloat())
        }
    }.minOrNull() ?: return MEDIA_IMAGE_HEIGHT
    return smallest.coerceIn(200.dp, MEDIA_IMAGE_HEIGHT)
}

@Suppress("CyclomaticComplexMethod")
@Composable
private fun ImagePreview(
    attachment: Attachment,
    shape: androidx.compose.ui.graphics.Shape,
    bgColor: androidx.compose.ui.graphics.Color,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
    /**
     * Notes — the decrypted model (see [MediaPreviewOverrides]).
     * Only read when [hasOverride] is true.
     */
    modelOverride: Any? = null,
    /**
     * Notes — true when the caller overrides the model. A null
     * [modelOverride] with an override in place means the bytes are
     * not available (decrypting, or the decrypt failed): the neutral
     * placeholder renders, and the attachment URI — ciphertext for a
     * note — is never handed to Coil.
     */
    hasOverride: Boolean = false,
    /**
     * Expanded gallery member: height follows the photo's real
     * aspect at the tile width instead of the uniform cover tile
     * (the collapsed stack always cover-crops to 240×325 so peek
     * cards of different heights never poke out unevenly).
     */
    naturalAspect: Boolean = false,
    /**
     * Collapsed stack member: even an animated image takes the
     * uniform 240×325 cover tile (a lone animated sticker keeps
     * its square box).
     */
    uniformTile: Boolean = false,
    /** Stack tile height from [stackTileHeight] when [uniformTile]. */
    uniformTileHeight: androidx.compose.ui.unit.Dp = MEDIA_IMAGE_HEIGHT,
) {
    val context = LocalContext.current
    // The shared sticker loader: GIF + animated WebP (API 28+).
    val gifImageLoader = rememberStickerImageLoader()
    // Round 36 — the bubble colour behind the image ONLY when no
    // image will render (see [imagePreviewShowsPlaceholderBackground]):
    // round 34 painted it unconditionally, which put a blue tile
    // behind every transparent image — every sticker, in threads
    // AND notes, since both render here.
    val showPlaceholderBackground =
        imagePreviewShowsPlaceholderBackground(hasOverride, modelOverride)
    val isGif = attachment.isGifAttachment()
    // A GIF's stored dimensions are often missing (incoming MMS,
    // encrypted media whose key carries no size): the decoded
    // intrinsic size, reported by Coil on success, sizes the
    // tile instead so the whole frame shows at its real aspect.
    var loadedGifSize by remember(attachment.id, attachment.localUri) {
        mutableStateOf<Pair<Int, Int>?>(null)
    }
    // System-store fallback (Kristin 2026-12-15): an older
    // outgoing photo whose local file was pruned (sent before
    // durable outgoing storage) still has its bytes in the
    // system MMS store. Resolve that part off-thread and load
    // it instead of painting the solid bubble-colour error
    // tile. Also armed by a Coil error below (a dead
    // content:// row whose part id moved). Plain path only —
    // an override model is decrypted bytes, never a file.
    var systemPartUri by remember(attachment.id, attachment.localUri) {
        mutableStateOf<Uri?>(null)
    }
    var systemPartTried by remember(attachment.id, attachment.localUri) {
        mutableStateOf(false)
    }
    var loadFailed by remember(attachment.id, attachment.localUri) {
        mutableStateOf(false)
    }
    val localMissing = !hasOverride && attachmentLocalBytesMissing(attachment)
    LaunchedEffect(attachment.id, localMissing, loadFailed) {
        if (hasOverride || systemPartTried) return@LaunchedEffect
        if (!localMissing && !loadFailed) return@LaunchedEffect
        systemPartTried = true
        val resolved = withContext(Dispatchers.IO) {
            resolveSystemMmsPartUri(context, attachment)
        }
        if (resolved != null) {
            systemPartUri = resolved
            loadFailed = false
        }
    }
    // Legacy sticker probe (Kristin 2026-12-16): an old sticker
    // row can carry neither the `sticker-` name marker (stripped
    // before round 33) nor stored dimensions, so it fell through
    // to the 240×325 cover-crop photo tile and rendered boxed
    // with its edges cut. A lone PNG/WebP with unknown dimensions
    // probes its header off-thread (local bytes, else the system
    // MMS part) and a sticker-shaped result renders bare like a
    // fresh send. While probing, the square sticker box is
    // reserved and nothing paints — never a cropped photo first.
    // Grouped members skip the probe: the stack tile is uniform
    // by design. Cached results seed the state, so a scroll
    // remount neither re-probes nor flashes.
    val (probedDimensions, probePending) = rememberProbedStickerDimensions(
        attachment = attachment,
        modelOverride = modelOverride,
        hasOverride = hasOverride,
        enabled = !uniformTile && !naturalAspect &&
            (!hasOverride || modelOverride != null),
        onSystemPart = { partUri ->
            if (systemPartUri == null) {
                systemPartUri = partUri
                systemPartTried = true
            }
        },
    )
    val effectiveAttachment = attachment.withProbedDimensions(probedDimensions)
    val isStickerCandidate = effectiveAttachment.isAnimatedStickerCandidate()
    val tileHeight = imagePreviewTileHeightWithProbe(
        probePending = probePending,
        isStickerCandidate = isStickerCandidate,
        uniformTile = uniformTile,
        uniformTileHeight = uniformTileHeight,
        isGif = isGif,
        naturalAspect = naturalAspect,
        attachment = effectiveAttachment,
        loadedGifSize = loadedGifSize,
    )
    val showImage = !probePending && (!hasOverride || modelOverride != null)
    // Reassembled HD tile: same cached bitmap the Sending card
    // painted, no crossfade and a neutral surface behind it —
    // never the bubble-colour fallback tile that flashed
    // progress→sent (Kristin 2026-12-10).
    val isHdTile = !hasOverride && hdTileTransferId(attachment.localUri) != null
    val hdTilePainter = ColorPainter(
        MaterialTheme.colorScheme.surfaceContainerHigh,
    )
    val previewMemoryCacheKey = imagePreviewMemoryCacheKey(
        hasOverride,
        systemPartUri,
        isHdTile,
        attachment,
    )
    // Paint the staged chip / Processing tile decode
    // synchronously when it is already cached: AsyncImage
    // resolves even a memory hit behind its placeholder, so
    // the Processing -> Sending swap flashed grey/blank for
    // a frame (Kristin 2026-12-23). Animated images keep the
    // AsyncImage path (a still bitmap would freeze them).
    val cachedTileBitmap = rememberMediaTileBitmap(
        gifImageLoader,
        if (isGif || isStickerCandidate) null else previewMemoryCacheKey,
    )
    Box(
        modifier = Modifier
            .widthIn(min = 80.dp, max = MEDIA_IMAGE_WIDTH)
            .heightIn(min = 80.dp, max = tileHeight)
            // A lone sticker floats bare: no rounded bubble clip
            // over its canvas (Kristin 2026-12-04 — an animated
            // thumbs-up cut off at the top). The collapsed photo
            // stack keeps its uniform rounded tile; stickers are
            // excluded from grouping, so that path is photos.
            .clip(
                imagePreviewClipShape(
                    isStickerCandidate,
                    uniformTile,
                    naturalAspect,
                    shape,
                ),
            )
            .then(
                when {
                    showPlaceholderBackground -> Modifier.background(bgColor)
                    isHdTile -> Modifier.background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                    )
                    else -> Modifier
                },
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        // v1.3.10 (P5) — Coil `.size(px)` cap so multi-megapixel incoming MMS images (2048×1536
        // iPhone shots are routine) are downsampled at decode time instead of decoding the full
        // bitmap and scaling on the GPU. Without the cap, a thread with 10 photo MMS easily
        // allocates 120 MiB of Bitmap on the Java heap → OOM on Android Go (Redmi 9A, 2 GiB RAM).
        // 480 px ≈ 240 dp × 2 density factor (xxhdpi) — sharp on every device, ~230 KiB per image.
        if (
            showImage &&
            imagePreviewUsesStickerRenderer(
                isStickerCandidate,
                uniformTile,
                naturalAspect,
            )
        ) {
            // Animated WebP / APNG / .tgs stickers animate through
            // the own-code renderer; Coil alone would show a still
            // (or nothing). Fit, never Crop: the whole sticker
            // canvas stays inside the square box, so artwork
            // moving toward an edge is not cut off (the central
            // renderer coerces Crop too — this states it here).
            StickerImage(
                model = modelOverride ?: systemPartUri ?: attachment.modeleImage(),
                contentDescription = attachment.fileName
                    ?: stringResource(R.string.attachment_image_label),
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(
                    width = MEDIA_IMAGE_WIDTH,
                    height = tileHeight,
                ),
                error = ColorPainter(Color.Transparent),
                fallback = ColorPainter(Color.Transparent),
            )
        } else if (showImage && cachedTileBitmap != null) {
            Image(
                bitmap = cachedTileBitmap,
                contentDescription = attachment.fileName
                    ?: stringResource(R.string.attachment_image_label),
                contentScale = imagePreviewContentScale(isGif),
                modifier = Modifier.size(
                    width = MEDIA_IMAGE_WIDTH,
                    height = tileHeight,
                ),
            )
        } else if (showImage) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(modelOverride ?: systemPartUri ?: attachment.modeleImage())
                    .size(THUMBNAIL_PX)
                    .crossfade(
                        // A just-sent photo must never fade in
                        // over the tile it replaces.
                        imagePreviewCrossfade(
                            uniformTile,
                            naturalAspect,
                            isHdTile = isHdTile,
                        ) && attachment.localUri.isBlank(),
                    )
                    // HD stack front/peek: the reassembled cache
                    // file lands AFTER first compose at the same
                    // path (size 0 → full). Keying the cache on
                    // size forces a reload when it lands, instead
                    // of staying grey until scroll remounts it
                    // (Kristin 2026-12-04).
                    .memoryCacheKey(previewMemoryCacheKey)
                    .diskCacheKey(
                        imagePreviewModelCacheKey(hasOverride, systemPartUri, attachment),
                    )
                    // Round 48 — an override model is decrypted
                    // plaintext (notes / encrypted media): Coil
                    // must never write it to its disk cache (the
                    // plain path keeps its cache — those bytes are
                    // already on disk unencrypted).
                    .diskCachePolicy(
                        if (hasOverride) CachePolicy.DISABLED else CachePolicy.ENABLED,
                    )
                    .build(),
                imageLoader = gifImageLoader,
                contentDescription = attachment.fileName ?: stringResource(R.string.attachment_image_label),
                contentScale = imagePreviewContentScale(isGif),
                modifier = Modifier.size(width = MEDIA_IMAGE_WIDTH, height = tileHeight),
                onSuccess = { state ->
                    if (isGif) {
                        val intrinsic = state.painter.intrinsicSize
                        loadedGifSizeOrNull(intrinsic.width, intrinsic.height)
                            ?.let { loadedGifSize = it }
                    }
                },
                // F-11 — les MMS importés du système stockent `content://mms/part/N` sans copie
                // locale (contrairement aux MMS temps réel copiés dans filesDir). Si le provider
                // Telephony est purgé (réinstallation, changement temporaire d'app SMS par défaut,
                // suppression cross-app), l'URI devient invalide → Coil échoue. On rend alors un
                // tile neutre (au lieu d'un trou blanc) et on logue pour diagnostic.
                // Neutral tile, never the bubble colour: a
                // missing photo must not render as a solid blue
                // block indistinguishable from a sent bubble
                // (Kristin 2026-12-15). The icon overlay below
                // marks it honestly once loading has failed.
                placeholder = if (isHdTile || localMissing) hdTilePainter else null,
                error = hdTilePainter,
                fallback = hdTilePainter,
                onError = {
                    Timber.w("MMS thumbnail load failed for attachment %d", attachment.id)
                    if (!hasOverride && systemPartUri == null) loadFailed = true
                },
            )
            if (loadFailed && systemPartUri == null) {
                Icon(
                    imageVector = Icons.Outlined.Image,
                    contentDescription = stringResource(R.string.attachment_image_label),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(40.dp),
                )
            }
        }
    }
}

/**
 * Round 13 — video thumbnail: the first frame, decoded by Coil's
 * [VideoFrameDecoder] (`io.coil-kt:coil-video`), with Kristin's voice-message
 * play disc ([R.drawable.ic_play_circle], 48dp) centred on top. Tap still
 * opens the video in the system player ([ouvrirPieceJointe]) — the disc is a
 * visual cue, not an in-bubble player.
 *
 * The decoder only applies when Coil reports a `video/` MIME type for the
 * source ([VideoFrameDecoder.Factory] gates on it): `content://mms/part/N`
 * parts resolve it via `ContentResolver.getType`, files via their extension.
 * The [ImageLoader] is the shared video-frame loader
 * ([rememberVideoImageLoader]) so the app-wide Coil setup is
 * untouched and the frame cache survives scroll remounts —
 * `RealImageLoader` appends all the default fetchers/decoders
 * on top of the added factory, so a plain
 * `.components { add(...) }` there does NOT drop them.
 *
 * Fallback: if the frame cannot be decoded (corrupt/unsupported video, dead
 * `content://` URI — the same failure mode [ImagePreview] already handles),
 * [onError] swaps in the plain [IconAttachment] below, so the bubble never
 * shows a blank hole. While the frame is loading, the outlined play icon
 * shows underneath on the bubble colour instead of an empty tile.
 *
 * Play icon: by itself, no halo/scrim ring (Kristin 2026-12-03).
 */
@Composable
private fun VideoPreview(
    attachment: Attachment,
    shape: androidx.compose.ui.graphics.Shape,
    bgColor: androidx.compose.ui.graphics.Color,
    isOutgoing: Boolean,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
    /**
     * Notes — the decrypted model (see [MediaPreviewOverrides]):
     * for a note video, a frame [android.graphics.Bitmap] extracted
     * by the caller (the playback file has no extension, so Coil's
     * video-frame decoder would not match it). Only read when
     * [hasOverride] is true.
     */
    modelOverride: Any? = null,
    /**
     * Notes — true when the caller overrides the model. A null
     * [modelOverride] with an override in place renders the play-icon
     * tile, the same fallback as a failed frame decode.
     */
    hasOverride: Boolean = false,
    /** Notes — the text colour on an outgoing tile (white on a custom bubble colour). */
    outgoingTextColor: androidx.compose.ui.graphics.Color,
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    // The shared video-frame loader: a per-bubble loader lost
    // its memory cache on scroll-out, so the frame
    // re-extracted (grey tile, then snap-in) on every
    // scroll-back.
    val videoImageLoader = rememberVideoImageLoader()
    // Keyed on the video itself so a different attachment resets the state
    // (a recycled list item must not keep the previous video's loaded/failed).
    var thumbLoaded by remember(attachment.localUri) { mutableStateOf(false) }
    var thumbFailed by remember(attachment.localUri) { mutableStateOf(false) }
    // Reassembled HD video: the transfer-key entry the
    // Sending card / complete placeholder decoded, painted
    // synchronously below — keying by file length+mtime
    // missed that entry and flashed the solid bubble colour
    // before the frame snapped in (Kristin 2026-12-26).
    val isHdTile = !hasOverride &&
        hdTileTransferId(attachment.localUri) != null
    val videoMemoryCacheKey =
        videoPreviewMemoryCacheKey(hasOverride, attachment)
    // The staged chip / Processing tile first frame, painted
    // synchronously at the swap (AsyncImage resolves even a
    // memory hit behind its placeholder — Kristin 2026-12-23).
    val cachedFrameBitmap =
        rememberMediaTileBitmap(videoImageLoader, videoMemoryCacheKey)
    // Notes — no decrypted model yet (decrypting / failed): the
    // play-icon tile, the same fallback as a failed frame decode.
    if (thumbFailed || (hasOverride && modelOverride == null)) {
        IconAttachment(
            attachment = attachment,
            icon = rememberVectorPainter(Icons.Outlined.PlayCircleOutline),
            iconLabelRes = R.string.attachment_video_label,
            shape = shape,
            bgColor = bgColor,
            isOutgoing = isOutgoing,
            onLongClick = onLongClick,
            onClick = onClick,
            outgoingTextColor = outgoingTextColor,
            // An override video's stored file is ciphertext.
            showDownload = !hasOverride,
        )
    } else {
        Box(
            modifier = Modifier
                .widthIn(min = 80.dp, max = MEDIA_IMAGE_WIDTH)
                .heightIn(min = 80.dp, max = MEDIA_IMAGE_HEIGHT)
                .clip(shape)
                // HD tile: neutral surface behind the frame,
                // never the solid bubble colour — a cache
                // miss (evicted frame, scroll-back) must not
                // flash blue before the thumbnail lands,
                // same rule as the HD photo tile.
                .background(
                    if (isHdTile) cs.surfaceContainerHigh else bgColor,
                )
                .combinedClickable(onClick = onClick, onLongClick = onLongClick),
            contentAlignment = Alignment.Center,
        ) {
            // Underneath: the old video tile's outlined play icon, visible
            // while the frame loads (and briefly if it errors, before the
            // swap above). Same tint as the bubble text.
            Icon(
                imageVector = Icons.Outlined.PlayCircleOutline,
                contentDescription = null,
                tint = if (isOutgoing && !isHdTile) {
                    outgoingTextColor
                } else {
                    cs.onSurface
                },
                modifier = Modifier.size(48.dp),
            )
            // v1.3.10 (P5) — same 480px decode cap as [ImagePreview] so a
            // 4K video frame is downsampled at decode time, not on the GPU.
            // No error/fallback painter: a failed load must stay transparent
            // so the icon underneath (then the [IconAttachment] swap) shows.
            if (cachedFrameBitmap != null) {
                Image(
                    bitmap = cachedFrameBitmap,
                    contentDescription = attachment.fileName
                        ?: stringResource(R.string.attachment_video_label),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(
                        width = MEDIA_IMAGE_WIDTH,
                        height = MEDIA_IMAGE_HEIGHT,
                    ),
                )
            } else {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(modelOverride ?: attachment.modeleImage())
                        .size(THUMBNAIL_PX)
                        // No crossfade: on a cache miss it faded the
                        // frame in over the grey tile (the snap-in
                        // Kristin reported); a memory hit paints
                        // instantly either way.
                        .crossfade(false)
                        // Same length+mtime entry the staged chip
                        // and optimistic tile decoded (see
                        // ImagePreview): the first frame paints
                        // from cache at the swap, no grey tile.
                        .memoryCacheKey(videoMemoryCacheKey)
                        .diskCacheKey(
                            videoPreviewDiskCacheKey(hasOverride, attachment),
                        )
                        // Round 48 — an override model is decrypted
                        // plaintext (notes / encrypted media): Coil
                        // must never write it to its disk cache (see
                        // [ImagePreview]).
                        .diskCachePolicy(
                            if (hasOverride) CachePolicy.DISABLED else CachePolicy.ENABLED,
                        )
                        .build(),
                    imageLoader = videoImageLoader,
                    contentDescription = attachment.fileName
                        ?: stringResource(R.string.attachment_video_label),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(width = MEDIA_IMAGE_WIDTH, height = MEDIA_IMAGE_HEIGHT),
                    onSuccess = { thumbLoaded = true },
                    onError = {
                        Timber.w(
                            "MMS video thumbnail load failed for attachment %d",
                            attachment.id,
                        )
                        thumbFailed = true
                    },
                )
            }
            if (thumbLoaded || cachedFrameBitmap != null) {
                // Play icon by itself, 48dp, centred on the frame
                // — no border/halo/scrim ring around it (Kristin
                // 2026-12-03). No own clickable: the tap falls
                // through to the Box and opens the video.
                Icon(
                    painter = painterResource(R.drawable.ic_play_circle),
                    contentDescription = stringResource(R.string.attachment_video_label),
                    tint = Color.White,
                    modifier = Modifier.size(48.dp),
                )
            }
        }
    }
}

/**
 * v1.3.3 Z1 — ce que Coil doit charger. Il accepte File OU Uri ; on évite File("content://...") qui
 * échoue en silence à l'affichage.
 */
internal fun Attachment.modeleImage(): Any =
    if (localUri.startsWith("content://")) Uri.parse(localUri) else File(localUri)

/**
 * Ouvre une pièce jointe dans l'application du système associée à son type.
 *
 * v1.3.3 Z1 audit fix — `localUri` peut être :
 *   (1) un absolute file path (cache MMS, voice_mms, vault decrypt — fichiers app)
 *   (2) une `content://mms/part/N` URI (MMS importés du système Android via
 *       TelephonyReader → ConversationMirror.bulkImportMmsFromTelephony)
 * L'ancien code wrappait aveuglément `File(localUri)` → FileProvider throw sur (2)
 * = aucun MMS image historique ne pouvait s'ouvrir. On détecte le scheme avant.
 */
internal fun ouvrirPieceJointe(
    context: android.content.Context,
    cible: Attachment,
    /**
     * Round 33 — the viewer to open with (Relay's remembered
     * "Always" choice): `setPackage`, so the intent goes straight
     * to that app with no resolver. `null` = the plain intent,
     * which lets Android offer its own Just once / Always.
     */
    packageName: String? = null,
) {
    runCatching {
        val targetUri = cible.toShareableUri(context)
        if (targetUri == null) {
            Timber.w("ouvrirPieceJointe: cannot resolve URI for %s", cible.localUri)
            return@runCatching
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(targetUri, cible.mimeType)
            if (packageName != null) setPackage(packageName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // Round 32 — the plain intent, NOT createChooser: a chooser
        // forces the pick every time and never offers "Always". The
        // plain intent lets Android offer "Just once" / "Always", so
        // a default sticks after the first tap. Round 33 — the
        // system resolver still cannot be trusted to offer "Always"
        // for a non-top app, so media opens go through Relay's own
        // picker ([rememberAttachmentOpener]) instead; this stays
        // the low-level open, with or without a remembered package.
        context.startActivity(intent)
    }.onFailure { Timber.w(it, "Failed to open attachment %d", cible.id) }
}

/**
 * v1.3.3 Z1 — résout `localUri` en une [Uri] partageable via Intent. Pour les paths
 * `content://...` (MMS importés du système), on retourne l'URI tel quel ; pour les
 * fichiers locaux app (cache / files), on encapsule dans FileProvider pour ne pas
 * exposer un `file://` direct (Android 7+ refuse).
 *
 * Retourne `null` si le fichier n'existe pas (cas path stale après nettoyage cache).
 *
 * Round 33 — internal, not private: the viewer picker
 * ([rememberAttachmentOpener]) resolves the URI itself to query
 * the handlers for it before opening.
 */
internal fun com.relay.sms.domain.model.Attachment.toShareableUri(
    context: android.content.Context,
): Uri? {
    if (localUri.isBlank()) return null
    if (localUri.startsWith("content://")) {
        return Uri.parse(localUri)
    }
    // v1.6.1 (audit SEC-09) — canonicalFile + whitelist filesDir/cacheDir defense-in-depth.
    // FileProvider.getUriForFile() throw IllegalArgumentException si le path est hors des
    // répertoires déclarés dans file_provider_paths.xml — c'est la protection effective —
    // mais le whitelist explicite ici garantit qu'un `localUri` traversant (`../` injecté
    // via PDU MMS corrompu ou migration DB) est rejeté AVANT même de toucher FileProvider.
    val canonicalFile = runCatching { File(localUri).canonicalFile }.getOrNull()
    if (canonicalFile == null || !canonicalFile.exists()) {
        // Pruned local file: the system MMS store still holds
        // the part (see SystemMmsPart.kt) — open that instead
        // of dying silently.
        return resolveSystemMmsPartUri(context, this)
    }
    val allowedPrefixes = listOf(
        runCatching { context.filesDir.canonicalPath }.getOrNull(),
        runCatching { context.cacheDir.canonicalPath }.getOrNull(),
    ).filterNotNull()
    val absolutePath = canonicalFile.absolutePath
    return if (allowedPrefixes.none {
            absolutePath.startsWith(it + File.separator) || absolutePath == it
        }
    ) {
        Timber.w("Attachment.toShareableUri: path outside app sandbox, refusing")
        null
    } else {
        runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", canonicalFile)
        }.getOrNull()
    }
}

/** Icône + nom + taille pour vidéo / fichier. Tap = ACTION_VIEW ; round 22 —
 * appui long = menu (round 23 : la rangée de réactions rapides est EN HAUT du menu).
 *
 * Item 9 — Kristin's layout: the file name, the size underneath it
 * (smaller, dimmer), then an Open button under that — a
 * [SmartActionPill] (bordered capsule, icon left) wired to the same
 * opener as the row tap, which keeps working too. */
@Composable
private fun IconAttachment(
    attachment: Attachment,
    icon: androidx.compose.ui.graphics.painter.Painter,
    iconLabelRes: Int,
    shape: androidx.compose.ui.graphics.Shape,
    bgColor: androidx.compose.ui.graphics.Color,
    isOutgoing: Boolean,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
    /** Notes — the text colour on an outgoing tile (white on a custom bubble colour). */
    outgoingTextColor: androidx.compose.ui.graphics.Color,
    /** Decrypted-bytes seam for the download icon; null = plain stored file. */
    previewOverrides: MediaPreviewOverrides? = null,
    /** False where the stored bytes must never be saved as-is (encrypted video). */
    showDownload: Boolean = true,
) {
    val cs = MaterialTheme.colorScheme
    // Round 47 — the bubble's resolved text colour (see [bgColor] above):
    // [onBrandBlue] on the blue fill, white on the green fill and on a
    // custom colour.
    val textColor = if (isOutgoing) outgoingTextColor else cs.onSurface
    // v1.3.10 — fill the bubble for BOTH directions. Before, outgoing got only a 1.5 dp
    // border around a transparent interior; that pattern relied on the body placeholder text
    // ("📎 filename.pdf") underneath to fill the visual space. With the v1.3.10 body /
    // previewLabel decoupling, outgoing files without a user caption have body = "" → the
    // bordered shell looks like a hollow white blob. Filling with the bubble colour
    // (text in the resolved colour, see above) keeps all outgoing bubble types coherent.
    Row(
        // Top-aligned so the enlarged icon spans the filename +
        // size lines (Kristin 2026-12-08), not the Open pill below.
        verticalAlignment = Alignment.Top,
        modifier = Modifier
            .widthIn(min = 160.dp, max = 280.dp)
            .clip(shape)
            .background(bgColor)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // With a size line the icon box is 40dp: the document
        // glyphs are inset in their viewBox, so the visible glyph
        // spans the filename line's top to the size line's bottom.
        Icon(
            painter = icon,
            contentDescription = stringResource(iconLabelRes),
            tint = textColor,
            modifier = Modifier.size(if (attachment.sizeBytes > 0) 40.dp else 28.dp),
        )
        Spacer(Modifier.size(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = attachment.fileName?.let(::trimFileNameForDisplay)
                    ?: stringResource(iconLabelRes),
                style = MaterialTheme.typography.bodyMedium,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (attachment.sizeBytes > 0) {
                // v1.28.12 — la taille passe par le formateur de la PLATEFORME, qui lit la
                // configuration du contexte : il écrit donc l'unité dans la langue de
                // l'application, et le séparateur décimal avec.
                //
                // ⚠️ Elle était écrite à la main, en français : « 1,2 Mo » s'affichait sous
                // CHAQUE pièce jointe, y compris pour un lecteur allemand, italien, espagnol
                // ou anglais. Aucun contrôle ne pouvait le voir — ce texte n'était pas dans
                // `strings.xml`, et c'est exactement le motif des SMS de sécurité partis en
                // français à tout le monde. Relevé par deux audits indépendants le
                // 2026-09-17, chacun de son côté.
                Text(
                    text = android.text.format.Formatter.formatShortFileSize(
                        LocalContext.current,
                        attachment.sizeBytes,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = textColor.copy(alpha = 0.7f),
                )
            }
            // Item 9 — the Open button, under the name + size: a
            // smart-action pill (bordered capsule, icon left) on the
            // same opener as the row tap. The row tap still opens
            // too — the pill is the visible affordance, not the only
            // path (same pattern as the retry pill below the media
            // stack).
            SmartActionPill(
                icon = Icons.Outlined.OpenInNew,
                labelRes = R.string.attachment_open,
                onClick = onClick,
                contentColor = textColor,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        // The download icon at the right edge, like desktop
        // (Kristin 2026-12-08): saves a copy, never opens.
        if (showDownload && fileCardShowsDownload(attachment, previewOverrides)) {
            Spacer(Modifier.size(4.dp))
            FileCardDownloadButton(
                attachment = attachment,
                previewOverrides = previewOverrides,
                tint = textColor,
            )
        }
    }
}

/**
 * Item 9 — the file-row icon, by file type (the desktop Files
 * tab's categories, same mapping): a vCard gets the
 * person-in-a-circle, a PDF the document with "PDF" lettering,
 * Word + plain text the document with text lines, audio the mic,
 * PowerPoint and everything else the blank document — the
 * desktop's document icon. All five drawables already exist
 * (black strokes, tinted by the call site, like `ic_document`):
 * the PDF one is the same icon as the uploaded `document-pdf.svg`
 * at a smaller viewBox, the text one the same icon as
 * `document-text-outline.svg`, the contact one a verbatim copy of
 * `person-circle-outline.svg` (see `ic_person_circle`).
 */
private fun fileTypeIconRes(attachment: Attachment): Int {
    val lowerName = (attachment.fileName ?: "").lowercase()
    val mime = attachment.mimeType.lowercase()
    val isVcf = lowerName.endsWith(".vcf") ||
        mime == "text/vcard" || mime == "text/x-vcard" || mime == "application/vcard"
    val isPdf = lowerName.endsWith(".pdf") || mime == "application/pdf"
    val isWordOrText = lowerName.endsWith(".doc") || lowerName.endsWith(".docx") ||
        lowerName.endsWith(".txt") || mime == "text/plain" ||
        mime == "application/msword" ||
        mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    // One `when`, one return (Detekt ReturnCount).
    return when {
        isVcf -> R.drawable.ic_person_circle
        isPdf -> R.drawable.ic_export_pdf
        isWordOrText -> R.drawable.ic_note
        attachment.isAudio -> R.drawable.ic_mic_outline
        else -> R.drawable.ic_document
    }
}

/**
 * Coil downsample target for MMS image previews. 480 px ≈ 240 dp × 2× density factor (xxhdpi),
 * which is the actual upper bound used by [ImagePreview]'s 240 dp thumbnail box. Capping the
 * decode here keeps a 12 MiB photo at ~230 KiB of bitmap memory — critical on Android Go.
 */
internal const val THUMBNAIL_PX: Int = 480

/** True for a Telegram .tgs sticker attachment (by MIME type or file name). */
internal fun Attachment.isTelegramSticker(): Boolean =
    mimeType.equals("application/x-tgsticker", ignoreCase = true) ||
        fileName?.endsWith(".tgs", ignoreCase = true) == true

/**
 * True when this attachment may be an animated sticker needing the
 * own-code renderer (animated WebP / APNG / .tgs): sent stickers
 * carry the `sticker-` file-name prefix, .tgs carries its
 * extension. A sticker received from another app (no prefix)
 * still routes here when it is sticker-shaped — WebP or PNG no
 * larger than the 512px sticker side — so its animation plays
 * instead of a Coil still; the renderer sniffs the bytes and a
 * static image simply renders as one. Ordinary photos (larger,
 * or JPEG/HEIC) stay on the plain Coil path.
 */
internal fun Attachment.isAnimatedStickerCandidate(): Boolean =
    isTelegramSticker() ||
        // Contains, not startsWith: stored names can carry the
        // marker mid-name (sticker-out-…, out-sticker-…) after
        // staging/promotion renames, and dimensions are often
        // unknown for received MMS, so the name arm must not be
        // narrower than the Details sticker filter's.
        fileName?.contains("sticker", ignoreCase = true) == true ||
        isStickerShapedRaster()

/**
 * The clip shape for an [ImagePreview]: a lone sticker gets the
 * plain rectangle (no rounded bubble clip over its canvas);
 * photos, the collapsed stack's uniform tile, and expanded
 * group members keep the caller's rounded [shape]. Pure,
 * unit-tested.
 */
/**
 * Whether [ImagePreview] renders through the sticker renderer
 * (Fit, whole canvas). A grouped photo never does: small
 * PNG/WebP photos are sticker-shaped by size alone, and Fit
 * inside the uniform stack tile left the front card narrower
 * than its back layers with dark side gaps (Kristin
 * 2026-12-04). Collapsed stack members cover-crop to the
 * uniform tile and expanded members cover-crop at tile width,
 * every layer the same size; stickers are excluded from
 * grouping, so a lone sticker keeps Fit and is never cropped.
 */
internal fun imagePreviewUsesStickerRenderer(
    isStickerCandidate: Boolean,
    uniformTile: Boolean,
    naturalAspect: Boolean,
): Boolean = isStickerCandidate && !uniformTile && !naturalAspect

internal fun imagePreviewClipShape(
    isStickerCandidate: Boolean,
    uniformTile: Boolean,
    naturalAspect: Boolean,
    shape: androidx.compose.ui.graphics.Shape,
): androidx.compose.ui.graphics.Shape =
    if (isStickerCandidate && !uniformTile && !naturalAspect) {
        RectangleShape
    } else {
        shape
    }

/**
 * WebP/PNG no larger than the 512px sticker side (dimensions
 * must be known) and not probed opaque: a fully opaque small
 * image is a photo the carrier downscaled, not a sticker
 * (Kristin 2026-12-28, Maria's bunny cards). Unprobed
 * (`hasTransparency == null`) keeps the shape verdict — the
 * safe side, a sticker must never group or grow a save disc.
 */
internal fun Attachment.isStickerShapedRaster(): Boolean {
    val raster = mimeType.equals("image/webp", ignoreCase = true) ||
        mimeType.equals("image/png", ignoreCase = true)
    val w = width
    val h = height
    return raster && hasTransparency != false &&
        w != null && h != null && w in 1..STICKER_SIDE_PX && h in 1..STICKER_SIDE_PX
}

/** The sticker render side: a raster no larger than this may be a sticker (see above). */
private const val STICKER_SIDE_PX = 512
