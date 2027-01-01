/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.otp.OtpCodeDetector
import com.relay.sms.ui.security.copyToClipboardSensitive
import com.relay.sms.ui.theme.RelayMotion
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolveBubbleColors

/**
 * Position of a message inside a burst (consecutive messages from the same sender, < 60 s apart).
 * Used to draw distinctive bubble shapes — only [Solo] and [First] carry the classic "tail"
 * corner; middle / last bubbles flatten the joining edge so the burst reads as a single block.
 *
 * The caller (ThreadScreen) computes this; the bubble stays stateless.
 */
enum class BurstPosition { Solo, First, Middle, Last }

@OptIn(ExperimentalFoundationApi::class)
// 21 parameters, past the Detekt 20-parameter threshold: the round-71
// group sender avatar ([senderAvatar] below) is the 21st —
// [LongParameterList] is suppressed above, and the next addition needs a
// bundle like [BubbleMenuToggles].
@Suppress("LongParameterList")
@Composable
fun MessageBubble(
    message: Message,
    showTimestamp: Boolean,
    // Feedback round 4 — statut découplé de l'heure : il s'affiche sur le
    // dernier message sortant d'une rafale, même si son heure est masquée.
    showStatus: Boolean = false,
    burstPosition: BurstPosition = BurstPosition.Solo,
    onTap: () -> Unit = {},
    /** Emitted when the user picks "Supprimer" in the bubble's overflow menu. */
    onDelete: (() -> Unit)? = null,
    onReply: (() -> Unit)? = null,
    onTranslate: (() -> Unit)? = null,
    onReact: (() -> Unit)? = null,
    /**
     * v1.3.11 (F3) — copy the bubble's text body to the clipboard, from the overflow menu.
     * `null` for bubbles without a text payload.
     */
    onCopy: (() -> Unit)? = null,
    /** v1.3.11 (F5) — forward the bubble's text body to another conversation. */
    onForward: (() -> Unit)? = null,
    /**
     * Round 36 phase 2 — edit the bubble's text (note entries
     * only: SMS has no edit). `null` = no Edit entry. The 20th
     * parameter — the Detekt limit; the next addition needs a
     * bundle like [BubbleMenuToggles].
     */
    onEdit: (() -> Unit)? = null,
    /**
     * Round 12 — quick-reaction bar on tap. One bundle parameter instead of
     * two — the bubble sits at the Detekt 20-parameter limit (see
     * [BubbleMenuToggles]). `null` = tap opens the full menu, as before.
     * Round 23 — every message, incoming or outgoing: the old
     * incoming-only gate is what made reactions vanish on the user's own
     * messages (no "React" item, no tap bar — it looked intermittent
     * because it depended on which message was tapped). The local
     * reaction is always allowed; the SMS dispatch to the recipient stays
     * gated to incoming messages in the ViewModel, so reacting to your
     * own message sets the local badge and sends nothing.
     */
    quickReactions: QuickReactionConfig? = null,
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
     * bubble body. Forwarded to [MessageTextWithLinks]; the host (`ThreadScreen`)
     * surfaces a [PhoneActionsDialog] in response.
     */
    onPhoneClick: (String) -> Unit = {},
    /**
     * Feedback round 5 — thread search highlight for this bubble's body: every
     * occurrence of the query, and whether the search is currently sitting on
     * this message. Empty by default: no search, no highlight.
     */
    searchHighlight: SearchHighlight = SearchHighlight(),
    repliedToPreview: ReplyQuotePreview? = null,
    /**
     * Round 72 — tap-to-jump for reply quotes: the quote is its
     * own tappable region; tapping it jumps to the quoted message.
     * Null = the quote is not tappable (the pre-round-72 behaviour).
     */
    onQuoteClick: (() -> Unit)? = null,
    /**
     * v1.3.3 #7 — étiquette d'expéditeur intégrée dans la bulle ("Vous" pour les
     * messages sortants, nom du contact pour les messages reçus). `null` = pas
     * d'étiquette (cas des bulles "Middle" et "Last" dans un burst). Le caller
     * ([com.relay.sms.ui.screens.thread.ThreadScreen]) ne passe l'étiquette
     * que sur la 1ʳᵉ bulle d'un burst pour ne pas surcharger visuellement.
     */
    senderLabel: String? = null,
    /**
     * Round 71 — the sender's avatar for an INCOMING group message
     * (see [GroupMessageAvatar]): drawn at the bubble's bottom-start
     * corner by [BubbleReactionOverlay]. `null` in 1:1 threads and on
     * outgoing bubbles. Round 73 — `null` also on every bubble of a
     * sender run except the LAST: the avatar marks the run's end,
     * it is not repeated on every bubble. The 21st parameter — the
     * bubble sits at the Detekt 20-parameter threshold
     * ([LongParameterList] is suppressed above); the round-73 flag
     * below is the 22nd, and a bundle like [BubbleMenuToggles]
     * remains the route for any further addition.
     */
    senderAvatar: GroupMessageAvatar? = null,
    /**
     * Round 73 — `true` for an INCOMING group message, whether or
     * not this bubble carries the sender's avatar: the avatar
     * shows only on the last bubble of a sender run, but the row
     * keeps the 21dp group start ([groupMessageRowStartPadding])
     * on every bubble of the run, so the run stays aligned and
     * only the avatar appears/disappears. `false` in 1:1 threads
     * and on outgoing bubbles. Resolved by the caller from the
     * conversation + direction — the bubble never derives it from
     * [senderAvatar], which is `null` on non-last bubbles.
     */
    isIncomingGroup: Boolean = false,
    /**
     * v1.11.0 — Sujet 5 apparence : couleur ARGB personnalisée pour la bulle
     * SORTANTE de cette conversation. `null` = la couleur par défaut — le bleu
     * de marque ([com.relay.sms.ui.theme.brandBlue] : bleu fixe hors couleurs
     * dynamiques, `primary` du fond d'écran sinon — round 20) pour un message
     * chiffré, le vert `#3BA803` pour un message en clair (round 47 : la couleur
     * signale le chiffrement, par message). Sélectionnée par l'user dans `AppearanceDialog`
     * parmi [com.relay.sms.ui.theme.BubbleColorPalette.OPTIONS]
     * (palette WCAG-safe). Aucun effet sur les bulles entrantes.
     */
    customBubbleColorArgb: Int? = null,
    /**
     * v1.11.0 — Sujet 3 anti-smishing : raisons détectées sur le corps de ce
     * message. Si non-vide ET message entrant, affiche un
     * [com.relay.sms.ui.components.SmishingBanner] rouge sous la bulle.
     * Calculé en amont (ThreadScreen via [com.relay.sms.domain.smishing
     * .SmishingDetector]) — MessageBubble ne fait que le rendu.
     */
    smishingReasons: List<com.relay.sms.domain.smishing.SmishingReason> = emptyList(),
    /** Privacy toggle: false hides link cards and starts no preview fetch. */
    linkPreviewsEnabled: Boolean = true,
) {
    val isOut = message.isOutgoing
    val cs = MaterialTheme.colorScheme

    // Feedback round 5 — login/authentication code in an incoming message,
    // for the copy pill below. Pure regexes on the body, remembered per body
    // so a busy thread does not re-scan on every recomposition. Outgoing
    // messages never carry a pill — a code the user sent needs no copying.
    // Feedback round 6 — the scan itself is cached per message id
    // ([OtpCodeCache]): the `remember` only survives while the bubble is
    // composed, so scrolling back re-ran the OTP regexes on every first
    // composition.
    val otpCode: String? = remember(message.body, isOut) {
        if (isOut) null else OtpCodeCache.detectFor(message.id, message.body)
    }

    // Round 55 — smart-action pills under the text (Call / Send email /
    // Get directions / Add to calendar / Track package): the same hits the
    // linkify pass renders, so a pill always matches a span in the
    // text. Cached per message id like the OTP scan above.
    val smartPills: List<SmartActionPillData> = remember(message.body, message.id) {
        smartActionPillsFor(message.id, message.body)
    }

    // Round 17 — a message that is only emoji (1–3) renders big with no
    // bubble background; the timestamp stays where it is, below the emoji.
    // The text colour follows: with no blue bubble behind it, an outgoing
    // big emoji (and its time) reads in the surface colour, not white.
    val bigEmoji = remember(message.body) { message.body.isEmojiOnlyMessage() }

    // Outgoing bubbles use a subtle vertical gradient on top of the primary color — gives the
    // bubble depth without committing to a hard shadow or a custom drawable. Incoming bubbles
    // stay flat surfaceContainerHigh so reading them remains restful.
    // Round 47 — the fill and its text resolve together ([resolveBubbleColors]):
    // the default (no custom colour) is blue for an encrypted message and green
    // #3BA803 for a plain one, per message — a thread that turns encrypted keeps
    // its old plain messages green. The blue is still [brandBlue] (round 20:
    // fixed brand blue, or the wallpaper `primary` when dynamic colours are on);
    // the green is fixed in both themes. The text follows the fill: [onBrandBlue]
    // on blue, white on a custom colour (every palette colour is calibrated WCAG
    // AA against white), white on the green too (3.09:1, accepted by design —
    // iMessage uses white on a lighter green; Kristin's call).
    // No new parameter: the encryption state rides [message] (the same flag the
    // lock icon reads), and the bubble is at the Detekt 20-parameter limit.
    val bubbleColors = resolveBubbleColors(
        isOutgoing = isOut,
        encrypted = message.encrypted,
        customBubbleColorArgb = customBubbleColorArgb,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = com.relay.sms.ui.theme.bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    val outgoingBaseColor = bubbleColors.background
    // Feedback round 6 — remembered: building the gradient (and its colour
    // list) on every composition allocated per bubble, per recomposition,
    // for a value that only depends on the outgoing colour.
    val outgoingBrush = remember(outgoingBaseColor) {
        Brush.linearGradient(
            colors = listOf(outgoingBaseColor, outgoingBaseColor.copy(alpha = 0.88f)),
            start = Offset(0f, 0f),
            end = Offset(0f, Float.POSITIVE_INFINITY),
        )
    }
    // Round 17 — sauf le gros emoji : sans fond de bulle, le blanc serait
    // invisible en thème clair, donc il lit la couleur de surface.
    val textColor = if (bigEmoji) cs.onSurface else bubbleColors.text
    // Round 17 — le gros emoji : 64sp au lieu du corps de texte (16sp).
    val textStyle = if (bigEmoji) {
        MaterialTheme.typography.bodyLarge.copy(fontSize = BIG_EMOJI_FONT_SIZE_SP.sp)
    } else {
        MaterialTheme.typography.bodyLarge
    }

    // Feedback round 6 — remembered like the gradient above: a new
    // `RoundedCornerShape` per composition for a value that only depends on
    // direction + burst position.
    val shape = remember(isOut, burstPosition) { bubbleShape(isOut, burstPosition) }

    // Relay — plus de bouton ⋮ à côté de la bulle : un tap sur la bulle ouvre
    // le menu ([BubbleMenu]), un appui long ouvre le menu aussi (la sélection
    // libre est supprimée, round 6), et un tap sur un message FAILED garde
    // le retry ([onTap]). Round 12 — tap on a bubble opens the
    // quick-reaction bar instead ([QuickReactionBar]); long-press still
    // opens the full menu. Round 23 — the tap bar is on EVERY message now:
    // the old incoming-only gate made reactions vanish on outgoing
    // messages, which read as intermittent (see [quickReactions]).
    var menuExpanded by remember { mutableStateOf(false) }
    var quickBarExpanded by remember { mutableStateOf(false) }

    // Feedback round 6 — press-down feedback: while the finger is down the
    // bubble sinks, so a long-press feels like pressing the bubble itself.
    // Kristin 2026-12-26 saw no difference from the original 2dp sink alone:
    // it sat under her finger and finished before a tap could register it.
    // The bubble now also scales to 97%, moving its edges where they stay
    // visible around the finger, on Material standard's default spatial
    // spring (damping 0.9, minimal overshoot — not expressive bounce).
    // The ripple stays (LocalIndication); both transforms ride on top of it
    // in the graphics layer, so layout never shifts.
    val pressSource = remember { MutableInteractionSource() }
    val pressed by pressSource.collectIsPressedAsState()
    val density = LocalDensity.current
    val pressOffsetY by animateFloatAsState(
        targetValue = if (pressed) with(density) { BUBBLE_PRESS_SINK_DP.dp.toPx() } else 0f,
        animationSpec = RelayMotion.defaultSpatial(),
        label = "bubblePressOffsetY",
    )
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) BUBBLE_PRESS_SCALE else 1f,
        animationSpec = RelayMotion.defaultSpatial(),
        label = "bubblePressScale",
    )

    Row(
        modifier = Modifier.fillMaxWidth()
            // Round 72 — an incoming GROUP message starts 21dp in
            // ([groupMessageRowStartPadding]): her design's bubble
            // starts ~21px from the screen edge and her avatar
            // ~12px, against ~10px / ~3px built, so the whole group
            // row moves in and the avatar is no longer jammed
            // against the left edge. 1:1 and outgoing bubbles keep
            // the 12dp start.
            // Round 73 — the 21dp holds on EVERY incoming group
            // bubble, avatar or not ([isIncomingGroup]): the avatar
            // now shows only on the last bubble of a sender run, and
            // keying the padding on the avatar would drop the
            // earlier bubbles to 12dp and make the run ragged.
            .padding(
                start = groupMessageRowStartPadding(isIncomingGroup),
                end = 12.dp,
            )
            .padding(bubbleVerticalPadding(burstPosition)),
        horizontalArrangement = if (isOut) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        // The reply quote lives INSIDE the bubble (round 71 item
        // 18): embedded at the top of the bubble's own fill, on a
        // slightly darker shade of the bubble's actual colour
        // ([darkerQuoteColor]) — never a separate card above it.
        // `weight(1f, fill = false)` : la bulle prend la largeur qu'il lui faut (plafonnée
        // à 320 dp) sans s'étirer sur toute la ligne ; une bulle courte garde sa largeur
        // naturelle, et l'alignement d'entrée ou de sortie est inchangé.
        Column(
            modifier = Modifier.weight(1f, fill = false),
            horizontalAlignment = if (isOut) Alignment.End else Alignment.Start,
        ) {
            // v1.3.0 — wrap dans BubbleReactionOverlay : no-op si pas de réaction (early
            // return interne), sinon affiche le cercle emoji en chevauchement.
            BubbleReactionOverlay(
                reactionEmoji = message.reactionEmoji,
                isOutgoing = isOut,
                // Round 17 — le gros emoji n'a pas de fond : son badge de
                // réaction prend la couleur neutre, pas le bleu sortant.
                bubbleColor = if (isOut && !bigEmoji) {
                    outgoingBaseColor
                } else {
                    com.relay.sms.ui.theme.bubbleIncomingColor(cs)
                },
                // Round 52 emoji fix — badge tap opens the reaction picker
                // (never removes). The callback rides [BubbleMenuToggles]:
                // the bubble is at the Detekt 20-parameter limit, so it has
                // no slot of its own.
                onReactionBadgeTap = toggles?.onReactionBadgeTap ?: {},
                // Round 71 — the sender's avatar on an incoming group
                // bubble (bottom-start corner, opposite the badge).
                senderAvatar = senderAvatar,
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(min = 32.dp, max = 320.dp)
                        // Feedback round 7 — the press transforms must wrap the
                        // WHOLE bubble: they used to sit after the background in
                        // the chain, so only the text inside the layer moved and
                        // the fill stayed put. First in the chain, the fill,
                        // the clip and the content sink and scale together.
                        .graphicsLayer {
                            translationY = pressOffsetY
                            scaleX = pressScale
                            scaleY = pressScale
                        }
                        .clip(shape)
                        // Round 17 — le gros emoji n'a pas de fond de bulle.
                        .then(
                            when {
                                bigEmoji -> Modifier
                                isOut -> Modifier.drawBehind { drawRect(outgoingBrush) }
                                else -> Modifier.background(
                                    com.relay.sms.ui.theme.bubbleIncomingColor(cs),
                                )
                            },
                        )
                        // Tap-to-jump highlight (desktop mirror): the
                        // 3px brand ring around this bubble while it
                        // is the jump landing spot (see
                        // [jumpHighlightRing]) — drawn on top of the
                        // fill, before the click handling, so the
                        // ring follows the bubble's own shape.
                        .then(jumpHighlightRing(shape))
                        // Relay — tap opens the bubble menu ([BubbleMenu]) ; tap on a
                        // FAILED message still retries ([onTap]). Round 12 — tap on
                        // a bubble opens the quick-reaction bar
                        // ([QuickReactionBar]) instead; long-press opens the
                        // full menu. Round 23 — the bar is on every message:
                        // the incoming-only gate is gone (see
                        // [quickReactions]). Feedback round 6 — long-press opens
                        // the menu too (the free text selection is gone);
                        // FAILED keeps its tap-to-retry on tap only.
                        .combinedClickable(
                            interactionSource = pressSource,
                            indication = LocalIndication.current,
                            onClick = {
                                if (
                                    message.status ==
                                    com.relay.sms.domain.model.Message.Status.FAILED
                                ) {
                                    onTap()
                                } else if (quickReactions != null) {
                                    quickBarExpanded = true
                                } else {
                                    menuExpanded = true
                                }
                            },
                            onLongClick = { menuExpanded = true },
                        )
                        // Feedback round 6 — the bubble sinks while pressed
                        // (see pressOffsetY/pressScale above). Feedback round 7 — the
                        // graphicsLayer moved to the START of the chain (before
                        // the clip/background): it used to sit here, after the
                        // background, so only the text moved and the fill stayed.
                        // Feedback round 9 — roomier bubble: 16dp horizontal /
                        // 12dp vertical inside the text (was 14dp / 10dp), to
                        // match the rounder 24dp corners (see [bubbleShape]).
                        .padding(PaddingValues(horizontal = 16.dp, vertical = 12.dp)),
                ) {
                    // v1.3.2 — URLs détectées et rendues cliquables (ouvre le navigateur
                    // système via UriHandler). Fallback texte brut si pas d'URL.
                    //
                    // Y6 audit : sur message FAILED, le tap sur la bulle entière déclenche
                    // un retry ([onTap] ligne ci-dessus). Linkifier les URLs créerait un
                    // conflit de gestes : un tap sur une URL au milieu du body pourrait
                    // soit ouvrir le browser, soit déclencher le retry, voire les deux
                    // selon le device. On désactive la linkification dans ce cas — l'UX
                    // "tap pour réessayer" reste sans ambiguïté. L'URL reste visible en
                    // texte brut ; l'utilisateur peut copier-coller ou retry puis cliquer.
                    Column {
                        // Round 71 item 18 — the reply quote,
                        // embedded at the top of the bubble on a
                        // darker shade of the bubble's actual
                        // colour. The quote keeps the host's text
                        // colour ([textColor] is the bubble text
                        // outgoing, `onSurface` incoming — the
                        // big-emoji case included: an emoji-only
                        // reply has no fill, but the quote box
                        // carries its own darker background, so
                        // it still reads the bubble colour).
                        if (repliedToPreview != null) {
                            ReplyQuoteCard(
                                preview = repliedToPreview,
                                bubbleColor = if (isOut) {
                                    outgoingBaseColor
                                } else {
                                    com.relay.sms.ui.theme.bubbleIncomingColor(cs)
                                },
                                textColor = if (isOut) {
                                    bubbleColors.text
                                } else {
                                    cs.onSurface
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                                onClick = onQuoteClick,
                            )
                        }
                        if (!senderLabel.isNullOrBlank()) {
                            // v1.3.3 #7 — étiquette en gras + couleur de contraste ; padding-bottom
                            // 2dp pour aérer sans agrandir trop la bulle.
                            Text(
                                text = senderLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = textColor,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                modifier = Modifier.padding(bottom = 2.dp),
                            )
                        }
                        // Round 17 — link preview: the first URL in the body
                        // gets its Open Graph card above the text. Skipped on
                        // FAILED messages — the card tap would fight the
                        // tap-to-retry, the same reason the linkify is off
                        // there (see the Y6 note below).
                        if (linkPreviewsEnabled &&
                            message.status != com.relay.sms.domain.model.Message.Status.FAILED
                        ) {
                            LinkPreviewCard(
                                body = message.body,
                                messageId = message.id,
                            )
                        }
                        if (message.status == com.relay.sms.domain.model.Message.Status.FAILED) {
                            Text(
                                text = message.body,
                                style = textStyle,
                                color = textColor,
                            )
                        } else if (message.estUnMmsSansContenu()) {
                            // v1.28.4 — un MMS restauré d'une sauvegarde n'a plus ses pièces
                            // jointes : la bulle le DIT, plutôt que de rester vide.
                            Text(
                                text = androidx.compose.ui.res.stringResource(
                                    com.relay.sms.R.string.bubble_mms_parts_missing,
                                ),
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                                ),
                                color = textColor,
                            )
                        } else {
                            MessageTextWithLinks(
                                text = message.body,
                                messageId = message.id,
                                style = textStyle,
                                color = textColor,
                                onPhoneClick = onPhoneClick,
                                // Round 53 — smart-action taps ride the
                                // toggles bundle: the bubble is at the
                                // parameter limit (see [BubbleMenuToggles]).
                                onSmartAction = toggles?.onSmartAction ?: {},
                                searchHighlight = searchHighlight,
                            )
                        }
                        // Schema v61 — a content-less MMS bubble that a
                        // persisted pending download plausibly belongs
                        // to offers Retry download (or the truthful
                        // expired wording). Renders nothing otherwise.
                        if (message.estUnMmsSansContenu()) {
                            MmsDownloadRetryPill(
                                message = message,
                                textColor = textColor,
                                modifier = Modifier.align(Alignment.Start),
                            )
                        }
                        // Feedback round 5 — detected login code: a copy pill under
                        // the text, incoming messages only (see [OtpCodePill]).
                        // The pill copies by itself (no extra parameter: the bubble
                        // is already at the parameter limit) — clipboard, haptic
                        // and toast all happen inside it.
                        if (otpCode != null) {
                            OtpCodePill(
                                code = otpCode,
                                // Feedback round 8 — 12dp above the pill
                                // (was 8dp): breathing room between the text
                                // and the pill, as in Kristin's screenshot.
                                modifier = Modifier.padding(top = 12.dp).align(Alignment.Start),
                            )
                        }
                        BubbleSmartPills(
                            message = message,
                            smartPills = smartPills,
                            textColor = textColor,
                            onPhoneClick = onPhoneClick,
                            onSmartAction = toggles?.onSmartAction,
                            modifier = Modifier
                                .padding(top = if (otpCode != null) 8.dp else 12.dp)
                                .align(Alignment.Start),
                        )
                        // Round 62 — the "Retry sending" pill on a failed
                        // send: the whole-bubble tap already retries (see
                        // [onTap]), but nothing on the bubble said so — the
                        // status line says "Failed — tap to retry" for SMS
                        // and plain "Not sent" for MMS, so a failed message
                        // read as a dead end. The pill is the visible
                        // affordance, in the smart-action format, and taps
                        // the same [onTap] (the watchdog confirmation still
                        // applies). It sits below the text and above the
                        // timestamp, like the smart pills; the smart pills
                        // themselves are skipped on FAILED, so the two never
                        // compete.
                        if (message.showsRetryPill()) {
                            SmartActionPill(
                                icon = Icons.Outlined.Refresh,
                                labelRes = R.string.thread_retry_sending,
                                onClick = onTap,
                                contentColor = textColor,
                                modifier = Modifier.padding(top = 12.dp).align(Alignment.Start),
                            )
                        }
                        // Relay — heure (+ statut sortant) en petit, en bas à droite,
                        // À L'INTÉRIEUR de la bulle, alignée sur la dernière ligne de texte.
                        // Feedback round 4 — la ligne ne s'étire plus sur toute la
                        // largeur : elle se cale à droite dans la bulle (`align(End)`),
                        // donc elle ne peut plus sortir du fond sur une bulle étroite.
                        // Feedback round 7 — the timestamp is right-aligned again,
                        // like every other text bubble: the round-6 left alignment
                        // (to match the Figma copy-code mockup) is dropped with the
                        // pill's surface fill, so text, pill and time all read as
                        // one bubble again.
                        BubbleTimestamp(
                            message = message,
                            // Feedback round 9 — a detected login code always
                            // shows its time: the arrival time is what tells
                            // you whether the code is still fresh, and the
                            // burst rule (time only on the last message of a
                            // run) hid it as soon as a newer message from the
                            // same sender arrived after it.
                            showTimestamp = showTimestamp || otpCode != null,
                            showStatus = showStatus,
                            textColor = textColor,
                            // Feedback round 5 — 12dp above the timestamp (was 2dp):
                            // the time sat too close under the text.
                            // Round 72 — the timestamp's extra start padding
                            // with a group avatar (see
                            // [groupAvatarTimestampStartPadding]): the time
                            // is right-aligned, so on a wide bubble this
                            // changes nothing, but on a NARROW bubble it
                            // widens the bubble and starts the time 8dp
                            // clear of the avatar instead of jammed
                            // against it (the "Mom Cell" / "Right" case:
                            // the time started 2dp under the avatar's
                            // right edge).
                            modifier = Modifier
                                .padding(
                                    top = 12.dp,
                                    start = groupAvatarTimestampStartPadding(
                                        senderAvatar != null && !isOut,
                                    ),
                                )
                                .align(Alignment.End),
                        )
                    }
                }
            }
            BubbleMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                onCopy = onCopy,
                onEdit = onEdit,
                onForward = onForward,
                onReply = onReply,
                onTranslate = onTranslate,
                onReact = onReact,
                // Round 23 — the menu's top row IS the quick-reaction row
                // (same bundle as the tap bar below); the applied reaction
                // highlights in it, like the desktop popup. Round 54 —
                // only the USER'S OWN reaction highlights: someone
                // else's (or unknown-owner) emoji is not a toggle
                // target, so it must not read as selected.
                quickReactions = quickReactions,
                currentReaction = message.reactionEmoji.takeIf { message.reactionIsOwn },
                toggles = toggles,
                onDelete = onDelete,
            )
            // Round 12 — quick-reaction bar on tap. The "+" reuses
            // [onReact]: it opens the full emoji picker for this message.
            // Round 23 — every message, not just incoming (the gate is
            // gone: see [quickReactions]).
            if (quickReactions != null) {
                QuickReactionBar(
                    expanded = quickBarExpanded,
                    onDismissRequest = { quickBarExpanded = false },
                    recentEmojis = quickReactions.recentEmojis,
                    onEmojiSelected = { emoji ->
                        quickBarExpanded = false
                        quickReactions.onSelect(emoji)
                    },
                    onOpenPicker = {
                        quickBarExpanded = false
                        onReact?.invoke()
                    },
                )
            }
            // v1.7.1 — inline TranslationBlock removed (was rendering an in-app
            // translation result from ML Kit). Translation now happens out-of-process
            // via ACTION_PROCESS_TEXT — the user's chosen translation app shows the
            // result in its own UI, so no in-bubble overlay is needed anymore.
        }
    }
    // v1.11.0 — Sujet 3 anti-smishing : bandeau rouge sous la bulle entrante
    // si le SmishingDetector a flaggé le contenu. Tap → dialog "Pourquoi".
    // N'affecte JAMAIS les bulles sortantes (l'user fait confiance à ce
    // qu'il écrit). Full-width pour maximiser la visibilité.
    if (!isOut && smishingReasons.isNotEmpty()) {
        SmishingBanner(reasons = smishingReasons)
    }
}

/**
 * Round 55 — the smart-action pills under a bubble's text
 * (see [MessageBubble]): bordered capsules in the OTP
 * pill's style, skipped on FAILED (the whole-bubble tap
 * retries, so no pill competes) and on a restored MMS
 * without its parts (no body, no pills). A pill tap
 * performs the action — phone numbers go to the call
 * dialog, the rest to [onSmartAction].
 */
@Composable
private fun BubbleSmartPills(
    message: Message,
    smartPills: List<SmartActionPillData>,
    textColor: androidx.compose.ui.graphics.Color,
    onPhoneClick: (String) -> Unit,
    onSmartAction: ((com.relay.sms.domain.smartactions.SmartAction) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    // Round 55 — smart-action pills under the text, in
    // the OTP pill's style (bordered capsule, icon on
    // the left, label text). Same FAILED skip as the
    // linkify: on a failed message the whole-bubble
    // tap retries, so no pill competes with it. A
    // restored MMS without its parts shows no body,
    // so no pills either. A pill tap performs the
    // action (phone → the call dialog, the rest →
    // onSmartAction), exactly like tapping the span.
    if (message.status !=
        com.relay.sms.domain.model.Message.Status.FAILED &&
        !message.estUnMmsSansContenu() &&
        smartPills.isNotEmpty()
    ) {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            for (pill in smartPills) {
                SmartActionPill(
                    icon = pill.icon,
                    labelRes = pill.labelRes,
                    labelArg = pill.labelArg,
                    contentColor = textColor,
                    onClick = {
                        val number = pill.phoneNumber
                        if (number != null) {
                            onPhoneClick(number)
                        } else {
                            pill.action?.let { action ->
                                onSmartAction?.invoke(action)
                            }
                        }
                    },
                )
            }
        }
    }
}

/**
 * Feedback round 5 — one-tap copy for a detected login/authentication code:
 * the code as a rounded pill under the message text, with a copy glyph.
 *
 * Feedback round 6 — the pill matches the Figma design
 * (02___Thread_copy_code) pixel for pixel: a SURFACE fill with a thin
 * 1dp on-surface border (not the round-5 solid primaryContainer fill),
 * on-surface code text in the regular font (not monospace), and the copy
 * glyph in the same colour. The timestamp sits bottom-left under the pill
 * (see the call site), so text, pill and time all align left.
 *
 * Feedback round 7 — border only: the surface fill is dropped, so the pill
 * is transparent with just its 1dp border, and the timestamp goes back to
 * right-aligned like every other text bubble. Padding grows to 15dp
 * horizontal / 9dp vertical.
 *
 * Feedback round 8 — fully rounded: the pill is a true capsule
 * ([CircleShape], radius = half the height) instead of a fixed 16dp
 * corner. The fixed radius stopped reading as "max rounded" once the
 * round-7 padding made the pill taller, so the corners looked squarer
 * than the height. The gap above the pill grows to 12dp (see the call
 * site) for breathing room between the text and the pill, as in
 * Kristin's thread screenshot (02___Thread_authentication_code).
 *
 * The pill copies by itself — no callback parameter, the bubble is already at
 * the parameter limit: the code goes to the clipboard marked sensitive (no
 * system preview of it, cf. [copyToClipboardSensitive]), with a haptic tick
 * and a toast as confirmation. The pill carries its own `clickable`: it sits
 * inside the bubble's `combinedClickable` (tap opens the menu), and the inner
 * clickable wins, so tapping the pill copies instead of opening the menu.
 */
@Composable
private fun OtpCodePill(
    code: String,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    // Hoisted: stringResource is @Composable and cannot run inside .semantics {}.
    val copyCodeLabel = stringResource(R.string.otp_copy_code)
    Row(
        modifier = modifier
            // Kristin 2026-12-03: a super-long code stops where
            // the bubble does (320dp cap minus its 16dp side
            // padding) instead of running to the screen edges;
            // the code ellipsizes inside, copy still copies all.
            .widthIn(max = 288.dp)
            .clip(CircleShape)
            .border(1.dp, cs.onSurface.copy(alpha = 0.6f), CircleShape)
            .clickable(
                onClick = {
                    context.copyToClipboardSensitive(
                        label = "verification code",
                        text = code,
                    )
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    Toast.makeText(
                        context,
                        R.string.toast_code_copied,
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
            .semantics {
                contentDescription = copyCodeLabel
                role = Role.Button
            }
            .padding(horizontal = 15.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = code,
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(
            imageVector = Icons.Outlined.ContentCopy,
            contentDescription = null,
            tint = cs.onSurface,
            modifier = Modifier.size(14.dp),
        )
    }
}

/**
 * Feedback round 6 — per-message cache for the OTP regex scan
 * ([OtpCodeDetector.detect] runs the keyword + digit regexes over the body).
 * Same shape as [LinkHitCache]: the `remember` in [MessageBubble] only
 * survives while the bubble is composed, so scrolling back re-ran the scan
 * on every first composition. Keyed by message id, validated against the
 * body. Bounded (256 entries, eldest evicted).
 */
private object OtpCodeCache {
    private const val MAX_ENTRIES: Int = 256
    private val entries = object : LinkedHashMap<Long, Pair<String, String?>>(MAX_ENTRIES) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Long, Pair<String, String?>>,
        ): Boolean = size > MAX_ENTRIES
    }

    @Synchronized
    fun detectFor(messageId: Long, body: String): String? {
        val cached = entries[messageId]
        if (cached != null && cached.first == body) return cached.second
        val code = OtpCodeDetector.detect(body)
        entries[messageId] = body to code
        return code
    }
}

/** Round 17 — font size of a big-emoji message (body text is 16sp). */
private const val BIG_EMOJI_FONT_SIZE_SP = 64

/**
 * Press feedback amplitude (Kristin 2026-12-26): a 2dp sink alone was
 * invisible under the finger, so the bubble also scales to 97% — on a
 * typical bubble that moves each edge several dp, clear of the fingertip —
 * and sinks 3dp. Internal so a test can pin the values against drifting
 * back to invisibility.
 */
internal const val BUBBLE_PRESS_SCALE = 0.97f
internal const val BUBBLE_PRESS_SINK_DP = 3

/**
 * Builds the rounded-corner shape that matches the bubble's position in a burst. Solo and first
 * bubbles keep the "tail" corner (4 dp) on the speaker side; mid / last bubbles flatten the
 * joining edge so the burst reads as one connected stack.
 */
private fun bubbleShape(isOut: Boolean, position: BurstPosition): RoundedCornerShape {
    // Feedback round 9 — Relay's own bubble language (Kristin's ask: more
    // padding and rounder, not a Signal copy): the full corners go 20dp →
    // 24dp and the speaker-side tail softens 4dp → 6dp, so the bubbles read
    // rounder and more pill-like while the burst tail cue is kept.
    val tail = 6.dp
    val full = 24.dp
    return when (position) {
        BurstPosition.Solo -> RoundedCornerShape(
            topStart = full,
            topEnd = full,
            bottomStart = if (isOut) full else tail,
            bottomEnd = if (isOut) tail else full,
        )
        BurstPosition.First -> RoundedCornerShape(
            topStart = full,
            topEnd = full,
            bottomStart = if (isOut) full else tail,
            bottomEnd = if (isOut) tail else full,
        )
        BurstPosition.Middle -> RoundedCornerShape(
            topStart = if (isOut) full else tail,
            topEnd = if (isOut) tail else full,
            bottomStart = if (isOut) full else tail,
            bottomEnd = if (isOut) tail else full,
        )
        BurstPosition.Last -> RoundedCornerShape(
            topStart = if (isOut) full else tail,
            topEnd = if (isOut) tail else full,
            bottomStart = full,
            bottomEnd = full,
        )
    }
}

/**
 * v1.3.3 #7 — espacement vertical entre bulles. Feedback round 6 — asymétrique :
 * le haut et le bas se partagent selon la position, pour que deux bulles
 * consécutives du même expéditeur se touchent presque (4dp au total) sans
 * resserrer les frontières de rafale (16dp) :
 *  - Solo : 8dp en haut et en bas (message isolé, de l'air des deux côtés).
 *  - First : 8dp en haut (frontière), 2dp en bas (serré sur la suivante).
 *  - Middle : 2dp des deux côtés.
 *  - Last : 2dp en haut, 8dp en bas (frontière).
 * Avant : une seule valeur symétrique (8dp aux frontières) — une rafale de deux
 * messages avait 8+8 = 16dp entre ses bulles.
 */
private fun bubbleVerticalPadding(position: BurstPosition): PaddingValues = when (position) {
    BurstPosition.Solo -> PaddingValues(vertical = 8.dp)
    BurstPosition.First -> PaddingValues(top = 8.dp, bottom = 2.dp)
    BurstPosition.Middle -> PaddingValues(vertical = 2.dp)
    BurstPosition.Last -> PaddingValues(top = 2.dp, bottom = 8.dp)
}

/** v1.28.4 — un MMS sans texte ni pièce jointe : le cas d'une restauration, jamais d'une réception. */
private fun com.relay.sms.domain.model.Message.estUnMmsSansContenu(): Boolean =
    type == com.relay.sms.domain.model.Message.Type.MMS && body.isBlank() && attachments.isEmpty()

/**
 * Round 62 — the "Retry sending" pill ([SmartActionPill] use sites in
 * [MessageBubble], [MediaAttachmentBubble], [AudioMessageBubble]): a
 * FAILED row always marks an outgoing send, so the status alone decides
 * — the `isOutgoing` check is only a guard against a hypothetical
 * incoming FAILED row, which must never show a retry. The pill makes
 * the existing tap-to-retry visible; it does not add a new retry path.
 */
internal fun com.relay.sms.domain.model.Message.showsRetryPill(): Boolean =
    status == com.relay.sms.domain.model.Message.Status.FAILED && isOutgoing
