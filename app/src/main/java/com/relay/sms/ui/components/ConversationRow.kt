/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.relay.sms.R
import com.relay.sms.data.stickers.hideSignalPackLink
import com.relay.sms.domain.model.Conversation
import com.relay.sms.e2e.PeerProfileResolver
import com.relay.sms.ui.theme.BrandBlocked
import com.relay.sms.ui.theme.BrandDanger
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.LocalMessageTextFactor
import com.relay.sms.ui.theme.MessageTextSize
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.blockedTextColor
import com.relay.sms.ui.theme.scaledBy
import com.relay.sms.ui.util.relativeRowLabel
import com.relay.sms.ui.util.rememberChatFormatters

/**
 * One row of the main conversations list, in the Relay design-system geometry:
 *
 *  - 72dp row (minimum — it grows when the content needs it, e.g. a second preview line
 *    under a disambiguating number), 16dp horizontal inset, 48dp [RelayAvatar] leading,
 *    12dp gap to the text.
 *  - Name 17sp/500, preview 14sp/400 in the secondary colour, two lines; time 13sp in the
 *    secondary colour. The name and preview still follow the message-text-size setting
 *    (see below); the time is layout-fixed.
 *  - Circular unread pill in the brand primary, min 20dp, white count, "99+" cap.
 *  - **Pinned / muted** show as tiny outline icons inline next to the title so they don't fight
 *    the avatar for attention.
 *
 * The name and preview read [RelayText] styles, which an explicit style would otherwise
 * shield from [MessageTextSize]: the factor is read above the wrapper and applied with
 * [scaledBy] so the setting keeps working on this row. The time and the pill count stay
 * fixed — they are layout, not reading text.
 *
 * The component is stateless: tap opens the thread, long-press triggers [onLongClick] (used by
 * [SwipeableConversationRow] to surface the delete confirmation without forcing the user to do
 * a precise drag-to-dismiss gesture).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ConversationRow(
    conversation: Conversation,
    onClick: () -> Unit,
    showAvatars: Boolean = true,
    previewLines: Int = 1,
    /**
     * Current contact / Relay photo, resolved by the list ViewModel. For a 1:1 row it
     * wins over a stored per-conversation custom avatar ([Conversation.avatarUri]),
     * which remains only as the fallback; when both are null the avatar falls back
     * to initials. A group's custom photo still wins.
     */
    contactPhotoUri: String? = null,
    /**
     * Contact photos of the first two members of a group conversation, in address order
     * (null where a member has no photo), resolved by the list ViewModel; null when no
     * member photo was resolved for the group. The group avatar's minis show them; a
     * member without a photo keeps the initials or grey glyph. 1-to-1 rows ignore this.
     */
    groupMemberPhotos: List<String?>? = null,
    /**
     * E2E — this 1:1 conversation has a live encryption session: a
     * lock badge overlaps the avatar's bottom-left. Groups are never
     * encrypted and always pass `false`.
     */
    isEncrypted: Boolean = false,
    /**
     * Round 62 — typing indicators: the peer is typing right now.
     * The 3 animated dots sit in the name row, right after the
     * name (Kristin 2026-12-30: centred in the reserved preview
     * area they sat like a second line below the name, down by
     * the avatar's bottom edge); the whole preview line (blocked
     * prefix, draft, last-message preview) is replaced by the
     * reserved-height empty area, so the row height, name and
     * date do not move. The unread chip stays (it is not part
     * of the preview line).
     */
    isTyping: Boolean = false,
    /**
     * v1.23.x — numéro affiché sous le nom UNIQUEMENT pour lever l'ambiguïté quand plusieurs
     * conversations partagent le même nom de contact (ex. un contact avec un numéro FR et un
     * numéro étranger). `null` = rien affiché (cas normal). Calculé par l'écran liste.
     */
    subtitleNumber: String? = null,
    onLongClick: (() -> Unit)? = null,
    /**
     * v1.25.3 — corbeille de fin de ligne, affichée **uniquement** sur une conversation bloquée.
     * Les conversations bloquées restent désormais dans la liste au lieu d'être supprimées : c'est
     * là, et seulement là, qu'un accès direct à la suppression a du sens. Ailleurs, l'appui long
     * et le balayage l'offrent déjà, et un troisième chemin alourdirait chaque ligne pour rien.
     */
    onDelete: (() -> Unit)? = null,
    /**
     * Kristin 2026-12-24 — the active list-search query, so a row
     * that matched by name or last-message preview highlights the
     * term like the message hits below it already did. Empty when
     * not searching: no highlight, no cost.
     */
    searchQuery: String = "",
) {
    val cs = MaterialTheme.colorScheme
    // Same highlight as MessageSearchRow: bold, white on dark,
    // primary blue on light.
    val searchHighlight = SpanStyle(
        fontWeight = FontWeight.Bold,
        color = if (cs.background.luminance() < 0.5f) Color.White else cs.primary,
    )
    // v1.28.3 — la règle de titre vit sur le modèle (nom choisi > nom résolu > numéros).
    val title = conversation.title
    val unread = conversation.unreadCount > 0

    // v1.25.3 — mise en évidence des conversations bloquées : fond rouge très pâle + bordure.
    // Les modificateurs ne sont composés que dans ce cas, pour ne rien coûter aux lignes
    // normales, qui sont l'écrasante majorité d'une liste.
    val blockedDecoration = if (conversation.blocked) {
        Modifier
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(BrandBlocked.copy(alpha = 0.08f))
            .border(1.dp, BrandBlocked.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
    } else {
        Modifier
    }

    val formatters = rememberChatFormatters()
    // Message-text-size factor, read above [MessageTextSize] (which masks it to 1f inside).
    val textFactor = LocalMessageTextFactor.current
    // Preview text: 14sp on an 18sp line (was [RelayText.Preview], 15sp/20sp) — one point
    // smaller, so two lines fit the row without crowding. The message-text-size setting
    // still scales it, like before.
    val previewStyle =
        RelayText.Preview.copy(fontSize = 14.sp, lineHeight = 18.sp).scaledBy(textFactor)
    // Reserve the configured preview height even when the
    // current preview only fills one line. Otherwise sending
    // a one-word message after a multiline preview shrinks
    // the centered text column and the name / date / badge
    // visibly drop. While typing the preview area keeps the
    // same reserved height (empty — the dots ride the name
    // row), so swapping preview text for dots is stable too.
    val reservedPreviewLines = conversationPreviewReservedLines(previewLines)
    val previewLineHeight = with(LocalDensity.current) { previewStyle.lineHeight.toPx().toDp() }
    val previewReservedHeight = previewLineHeight * reservedPreviewLines
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(blockedDecoration)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The avatar and the name/preview column share one top edge
        // (Kristin 2026-12-15): centring each child separately put the
        // name above the avatar whenever the text column was taller
        // (two preview lines). The Box centres the whole block in the
        // 72dp row; inside it the avatar and text start together, for
        // one- and two-line previews alike.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                if (showAvatars) {
                    // E2E — the lock badge on an encrypted 1:1 row: a small
                    // surface-coloured disc overlapping the avatar's bottom-right
                    // (round 41 — was bottom-left), carrying the lock glyph in
                    // [onSurface] — dark on light, white on dark. The disc
                    // blends into the row background (round 49 — was a brand-blue
                    // disc with a surface ring); the glyph is decorative for
                    // screen readers (the row is announced by its title).
                    Box {
                        ConversationAvatar(conversation, contactPhotoUri, groupMemberPhotos)
                        if (isEncrypted) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .offset(x = 2.dp, y = 2.dp)
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(cs.surface),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_lock_encrypted),
                                    contentDescription = null,
                                    tint = cs.onSurface,
                                    modifier = Modifier.size(9.dp, 11.dp),
                                )
                            }
                        }
                    }
                    // Feedback round 6 — 17dp between the avatar and the text
                    // (was 12dp): a touch more air on the home screen.
                    Spacer(Modifier.width(17.dp))
                }
                // Taille du texte des messages : la colonne de texte seulement — l'avatar écrit ses
                // initiales dans un cercle de taille fixe, qu'un texte agrandi déborderait.
                MessageTextSize {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // The name and (while typing) the dots share
                            // one weighted inner row: the inner row
                            // takes the space the name alone used to
                            // take, so the muted icon and date stay
                            // put, while the name itself only takes
                            // its own width (fill = false) and the
                            // dots sit right after it, aligned with
                            // the name row. A long name still
                            // ellipsizes inside the same bound, now
                            // leaving room for the dots. Blocked rows
                            // never show dots (name + Blocked only),
                            // as before.
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = highlightedSearchText(
                                        title,
                                        searchQuery,
                                        searchHighlight,
                                    ),
                                    style = RelayText.ConvoName.scaledBy(textFactor),
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    // 8dp of air before the dots / date:
                                    // the name cuts off earlier and
                                    // never runs right up against them.
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .padding(end = 8.dp),
                                )
                                if (isTyping && !conversation.blocked) {
                                    TypingIndicatorDots()
                                }
                            }
                            if (conversation.muted) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_volume_mute),
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                    tint = cs.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            // v1.6.1 (audit PERF-03) — `relativeRowLabel` alloue 2 Calendar
                            // par appel ; sur liste de 50 conversations qui recompose lors d'une
                            // arrivée SMS, c'est 100 allocations Calendar inutiles. La clef
                            // `lastMessageAt` garantit le recalcul si la date change réellement.
                            val dateLabel = remember(conversation.lastMessageAt) {
                                formatters.relativeRowLabel(conversation.lastMessageAt)
                            }
                            // Phase 8 — l'heure est du méta-texte de mise en page : style
                            // explicite (elle échappe déjà au coefficient « Taille du texte des
                            // messages ») dans [FixedTypeSize] (elle échappe aussi à l'échelle de
                            // police d'Android).
                            if (!conversation.blocked) {
                                FixedTypeSize {
                                    Text(
                                        text = dateLabel,
                                        // Feedback round 10 — the date reads one
                                        // weight step bolder than the meta text
                                        // (Medium, was Normal) so it stands apart
                                        // from the preview like the reference list.
                                        style = RelayText.Timestamp.copy(
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        color = cs.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        if (!conversation.blocked && !subtitleNumber.isNullOrBlank()) {
                            // v1.23.x — numéro sous le nom pour distinguer deux conversations du même
                            // contact (noms identiques, numéros différents).
                            Text(
                                text = subtitleNumber,
                                style = RelayText.Timestamp.scaledBy(textFactor),
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.size(3.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // Round 62 — typing indicators: the whole
                            // preview line goes away (blocked prefix,
                            // draft and last-message preview included)
                            // and the 3 animated dots show in the
                            // name row instead (2026-12-30 — centred
                            // here they sat like a second line below
                            // the name). The unread chip below stays
                            // — it is not part of the preview line.
                            // The empty Spacer is exactly as tall
                            // as the reserved preview area it replaces,
                            // so the row keeps its height and the
                            // name / date stay put when the peer
                            // starts typing.
                            if (conversation.blocked) {
                                // Blocked row (Kristin 2026-12-10): name +
                                // Blocked only, two lines together — no
                                // preview text, draft, or date.
                                Text(
                                    text = androidx.compose.ui.res.stringResource(
                                        id = com.relay.sms.R.string.conversation_blocked_label,
                                    ),
                                    style = previewStyle.copy(fontWeight = FontWeight.SemiBold),
                                    color = blockedTextColor(cs),
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                            } else if (isTyping) {
                                // Reserved height only — the dots
                                // themselves ride the name row.
                                Spacer(
                                    Modifier.weight(1f).height(previewReservedHeight),
                                )
                            } else {
                                // v1.25.3 — « Bloqué » sur la ligne d'aperçu et non sur celle du titre : cette
                                // dernière se termine par l'horodatage relatif (« jeu. », « 14:32 »), et le
                                // titre prenant toute la largeur restante, le libellé s'y retrouvait collé à
                                // la date, les deux se lisant comme un seul bloc.
                                //
                                // Il double le fond et la bordure : la couleur seule ne doit jamais porter une
                                // information (daltonisme, contraste réduit), et TalkBack n'annonce pas un
                                // fond coloré.
                                val draftText = conversation.draft
                                // Sticker preview: our sticker SVG,
                                // never a paperclip/tag emoji
                                // (Kristin 2026-12-03).
                                val stickerPreview = draftText.isNullOrBlank() &&
                                    hideSignalPackLink(conversation.lastMessagePreview.orEmpty())
                                        .let {
                                            it.startsWith("🏷️") ||
                                                it.contains("relay-sticker")
                                        }
                                // GIF preview: our GIF glyph + "GIF",
                                // never the long file name
                                // (Kristin 2026-12-05).
                                val gifPreview = draftText.isNullOrBlank() &&
                                    isGifPreview(
                                        hideSignalPackLink(
                                            conversation.lastMessagePreview.orEmpty(),
                                        ),
                                    )
                                // Video preview: our videocam glyph +
                                // "Video", never the film emoji, the
                                // file name, or a generic attachment
                                // label for an HD video.
                                val videoPreview = draftText.isNullOrBlank() &&
                                    isVideoPreview(
                                        hideSignalPackLink(
                                            conversation.lastMessagePreview.orEmpty(),
                                        ),
                                    )
                                if (videoPreview) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_videocam),
                                        contentDescription = null,
                                        tint = cs.onSurfaceVariant,
                                        modifier = Modifier
                                            .align(Alignment.Top)
                                            .padding(top = 1.dp)
                                            .size(16.dp),
                                    )
                                    Spacer(Modifier.size(4.dp))
                                }
                                if (gifPreview) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_gif),
                                        contentDescription = null,
                                        tint = cs.onSurfaceVariant,
                                        modifier = Modifier
                                            .align(Alignment.Top)
                                            .padding(top = 1.dp)
                                            .size(16.dp),
                                    )
                                    Spacer(Modifier.size(4.dp))
                                }
                                if (stickerPreview) {
                                    // Inline with the first preview line,
                                    // like the Photo/Video emoji: align
                                    // to the top of the reserved preview
                                    // area (centering dropped it below a
                                    // one-line preview), and keep the gap
                                    // outside the icon size — padding
                                    // inside size(16.dp) squeezed the
                                    // glyph to 12dp wide (Kristin
                                    // 2026-12-05, clipped-looking icon).
                                    Icon(
                                        painter = painterResource(R.drawable.ic_sticker),
                                        contentDescription = null,
                                        tint = cs.onSurfaceVariant,
                                        modifier = Modifier
                                            .align(Alignment.Top)
                                            .padding(top = 1.dp)
                                            .size(16.dp),
                                    )
                                    Spacer(Modifier.size(4.dp))
                                }
                                Text(
                                    text = highlightedSearchText(
                                        if (!draftText.isNullOrBlank()) {
                                            androidx.compose.ui.res.stringResource(
                                                id = com.relay.sms.R.string.conversations_draft_prefix,
                                                draftText,
                                            )
                                        } else {
                                            // v1.27.2 (relecture Codex 2026-08-04) — repli quand l'aperçu est
                                            // vide alors qu'un dernier message existe.
                                            //
                                            // `conversations.last_message_preview` se reconstruit depuis
                                            // `messages.body`, or le corps d'un MMS SANS LÉGENDE est vide : son
                                            // libellé utile (« 🖼️ … », sujet) n'est posé qu'à
                                            // l'insertion et
                                            // aucune colonne ne le porte par message. Tout recalcul d'aperçu le
                                            // perd donc — à la suppression d'un message, à la purge d'historique
                                            // comme à la réconciliation de synchro. La ligne devenait alors
                                            // MUETTE, sans rien dire de ce qu'elle contenait.
                                            //
                                            // Corrigé ici plutôt qu'en base : une colonne supplémentaire
                                            // imposerait une migration Room sur une base chiffrée contenant tous
                                            // les messages, pour un défaut d'affichage. Le repli couvre les
                                            // trois chemins d'un coup.
                                            //
                                            // `lastMessageAt > 0` distingue « message sans texte » de
                                            // « conversation sans aucun message » — cette dernière reste muette,
                                            // ce qui est exact.
                                            //
                                            // E2E — when the latest message is an undecryptable
                                            // placeholder, its stored body is empty: the row says
                                            // so instead of falling back to the attachment label
                                            // (the message is not an attachment, it just could
                                            // not be decrypted). The stored body is untouched.
                                            val preview = hideSignalPackLink(conversation.lastMessagePreview.orEmpty())
                                            if (shouldShowDecryptFailedPreview(
                                                    conversation.lastMessageDecryptFailed,
                                                    preview,
                                                )
                                            ) {
                                                androidx.compose.ui.res.stringResource(
                                                    id = com.relay.sms.R.string.e2e_decrypt_failed,
                                                )
                                            } else if (preview.isBlank() && conversation.lastMessageAt > 0L) {
                                                androidx.compose.ui.res.stringResource(
                                                    id = com.relay.sms.R.string.conversations_preview_attachment,
                                                )
                                            } else if (videoPreview) {
                                                androidx.compose.ui.res.stringResource(
                                                    id = com.relay.sms.R.string.client_notif_media_video,
                                                )
                                            } else if (gifPreview) {
                                                "GIF"
                                            } else if (stickerPreview) {
                                                preview.removePrefix("🏷️ ")
                                                    .let {
                                                        if (it.contains("relay-sticker")) {
                                                            "Sticker"
                                                        } else {
                                                            it
                                                        }
                                                    }
                                            } else {
                                                preview
                                            }
                                        },
                                        searchQuery,
                                        searchHighlight,
                                    ),
                                    style = previewStyle,
                                    color = cs.onSurfaceVariant,
                                    minLines = reservedPreviewLines,
                                    maxLines = reservedPreviewLines,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (unread && !conversation.blocked) {
                                Spacer(Modifier.width(8.dp))
                                UnreadChip(count = conversation.unreadCount)
                            }
                        }
                    }
                }
                if (conversation.blocked && onDelete != null) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            painter = painterResource(R.drawable.ic_trash),
                            contentDescription = androidx.compose.ui.res.stringResource(
                                id = com.relay.sms.R.string.action_delete,
                            ),
                            tint = BrandDanger,
                        )
                    }
                }
            }
        }
    }
}

/** Preview lines reserved by a conversation row, clamped to the supported setting range. */
internal fun conversationPreviewReservedLines(previewLines: Int): Int =
    previewLines.coerceIn(1, 2)

/**
 * The decrypt-failed label replaces only a blank preview. If the
 * stored preview has readable words, those words are what the
 * thread shows last and must stay visible in the list too.
 */
internal fun shouldShowDecryptFailedPreview(
    lastMessageDecryptFailed: Boolean,
    preview: String,
): Boolean = lastMessageDecryptFailed && preview.isBlank()

/**
 * Whether a stored preview is the GIF label: the current
 * "🖼️ GIF" sentinel, or a legacy icon + file-name preview
 * ("🖼️ name.gif") from before the label change.
 */
internal fun isGifPreview(preview: String): Boolean {
    val legacyName = preview.startsWith("🖼️ ") || preview.startsWith("📎 ")
    return preview == "🖼️ GIF" ||
        (legacyName && preview.endsWith(".gif", ignoreCase = true))
}

/**
 * Whether a stored preview is a video label: the current
 * "🎞️ Video" sentinel, a legacy film/paperclip + video-file
 * preview, or an HD chunk wire name that reached the preview.
 * Plain user text that merely mentions a video file is not a
 * media preview, so a label prefix (or the chunk name itself)
 * is required.
 */
internal fun isVideoPreview(preview: String): Boolean {
    val trimmed = preview.trim()
    if (trimmed.startsWith("🎞️")) return true
    val labelledName = trimmed.startsWith("📎 ") || trimmed.startsWith("🖼️ ")
    val chunkName = trimmed.contains("relay-media-") &&
        trimmed.endsWith(".part", ignoreCase = true)
    if (!labelledName && !chunkName) return false
    val name = trimmed.removeSuffix(".part").lowercase()
    return VIDEO_PREVIEW_EXTENSIONS.any { name.endsWith(it) }
}

private val VIDEO_PREVIEW_EXTENSIONS = listOf(
    ".mp4",
    ".mov",
    ".webm",
    ".3gp",
    ".mkv",
)

/**
 * The leading avatar of a list row: two overlapping member avatars for a
 * group with no custom photo, the single avatar otherwise — a custom group
 * photo still wins, and 1-to-1 rows are untouched. The group minis show the
 * members' contact photos when the ViewModel resolved them ([groupMemberPhotos],
 * in address order); a member without a photo keeps the initials or grey glyph.
 */
@Composable
internal fun ConversationAvatar(
    conversation: Conversation,
    contactPhotoUri: String?,
    groupMemberPhotos: List<String?>? = null,
) {
    if (conversation.isGroup && conversation.avatarUri == null) {
        RelayGroupAvatar(
            members = groupMemberAvatars(conversation, groupMemberPhotos ?: emptyList()),
        )
    } else {
        RelayAvatar(
            label = conversation.title,
            customUri = PeerProfileResolver.resolveConversationPhoto(
                isGroup = conversation.isGroup,
                customPhotoUri = conversation.avatarUri,
                resolvedPhotoUri = contactPhotoUri,
            ),
            // A dead winning URI falls through to the other
            // source instead of an empty circle.
            fallbackUri = if (conversation.isGroup) {
                contactPhotoUri
            } else {
                conversation.avatarUri
            },
            isGroup = conversation.isGroup,
            // Feedback round 10 — a 1-to-1 thread with someone who
            // is not a contact (no display name) gets the grey
            // person-glyph avatar instead of digit initials on blue.
            isUnknownContact = !conversation.isGroup &&
                conversation.displayName == null,
        )
    }
}

/**
 * The first two members of a group, as the row's two overlapping avatars
 * see them. Labels come from the group's resolved display name — the
 * contact names joined in address order — and fall back to the raw numbers
 * when the name is missing or its parts don't line up with the addresses
 * (a name containing ", " would split wrong, and a stale name must never
 * put the wrong initials on a member). A member whose label is just their
 * number has no contact name, so they get the unknown-contact grey person
 * glyph instead of digit initials, like a 1-to-1 row. The member photos
 * ([memberPhotos], in address order) come from the list ViewModel — a member
 * with a photo shows it, a member without one keeps the initials or glyph.
 */
private fun groupMemberAvatars(
    conversation: Conversation,
    memberPhotos: List<String?> = emptyList(),
): List<GroupMemberAvatar> {
    val addresses = conversation.addresses
    val labels = conversation.displayName
        ?.split(", ")
        ?.takeIf { it.size == addresses.size }
        ?: addresses.map { it.raw }
    return addresses.take(2).mapIndexed { index, address ->
        val label = labels.getOrNull(index) ?: address.raw
        GroupMemberAvatar(
            label = label,
            isUnknownContact = label == address.raw,
            photoUri = memberPhotos.getOrNull(index),
        )
    }
}

/**
 * Circular pill showing the unread count. Larger than Material's stock `Badge` so the digits
 * are legible without zooming, and shaped so a single digit produces a perfect circle while
 * two-digit values expand into a pill. "99+" is the cap to avoid ridiculous widths.
 * Min 20dp tall, 10dp corners, 12sp semibold count — the reference geometry.
 */
@Composable
private fun UnreadChip(count: Int) {
    val cs = MaterialTheme.colorScheme
    val label = if (count > 99) "99+" else count.toString()
    // Hauteur MINIMALE et non plus fixe : la pastille suit la police d'Android, qui coupait
    // déjà le chiffre au-delà de 22 dp. Coins à 10 dp : à police normale, rendu identique
    // au pixel près (mesuré ; un arrondi à 50 % différait de quelques pixels
    // d'anticrénelage).
    Box(
        modifier = Modifier
            .heightIn(min = 20.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(cs.primary)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        // Phase 8 — le compteur est du méta-texte de mise en page : il reste à 12sp
        // quelle que soit l'échelle de police (voir [FixedTypeSize]).
        FixedTypeSize {
            Text(
                text = label,
                style = RelayText.BubbleMeta.copy(fontWeight = FontWeight.SemiBold),
                color = cs.onPrimary,
                maxLines = 1,
            )
        }
    }
}
