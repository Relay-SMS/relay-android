/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

// The file is named for the grouping rule, not for its single
// data class — the file-name rule is suppressed file-wide.
@file:Suppress("MatchingDeclarationName")

package com.relay.sms.ui.screens.thread

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.ui.components.isEmojiOnlyMessage
import com.relay.sms.ui.components.isStickerMarkerAttachment
import com.relay.sms.ui.components.isStickerShapedRaster
import com.relay.sms.ui.components.isTelegramSticker
import java.util.Calendar

/**
 * One run of consecutive photo messages that renders as a single
 * stacked bubble until the user taps it open (see
 * [com.relay.sms.ui.components.ImageGroupStackBubble]).
 *
 * [key] is the FIRST (oldest) member's message id: the stack sits
 * where that message sits, and expanding reveals the rest below
 * it, in chronological order. [members] is chronological.
 * [imageCount] counts attachments, not messages — one MMS can
 * carry several photos, and they count toward the stack's
 * "N Photos" pill like photos from separate messages.
 */
internal data class ImageGroup(
    val key: Long,
    val members: List<Message>,
    val imageCount: Int,
) {
    val first: Message get() = members.first()
    val last: Message get() = members.last()

    /** Every photo in the group, chronological (save-all order). */
    val attachments: List<Attachment> get() = members.flatMap { it.attachments }

    /**
     * The members carrying a caption, chronological. Only a
     * captioned multi-photo message (or a carrier split carrying
     * one identical caption) stacks with a caption; collapsed,
     * the caption renders as a regular text bubble below the
     * stack (see
     * [com.relay.sms.ui.components.ImageGroupStackBubble]), and
     * expanded it rejoins its own photo.
     */
    val captionedMembers: List<Message> get() = imageGroupCaptionedMembers(members)
}

/**
 * Captioned members with consecutive duplicate captions
 * collapsed to one: a carrier-split multi-photo MMS can
 * arrive as two messages carrying the same caption text,
 * which rendered the caption twice under the stack
 * (Kristin 2026-12-06, 16-photo SMS group).
 */
internal fun imageGroupCaptionedMembers(members: List<Message>): List<Message> =
    members.filter { it.body.isNotBlank() }
        .fold(mutableListOf()) { acc, member ->
            if (acc.lastOrNull()?.body != member.body) acc.add(member)
            acc
        }

/**
 * Whether [message] can join a photo stack at all.
 *
 * A stack hides everything about its members except the front
 * photo, the count and the last message's timestamp. A caption
 * is intervening text between sends (Kristin 2026-12-06): an
 * image sent with a caption and a later image — captioned or
 * not — are separate sends and never stack together. The one
 * exception is a carrier-split multi-photo MMS arriving as
 * several messages carrying the SAME caption, which is one
 * send; its caption renders below the collapsed stack.
 * Anything else carrying extra visible content stays out:
 * - a reply quote (it would be hidden),
 * - a non-photo attachment (video / file / audio mixed in),
 * - a GIF or a sticker (not a photo; stickers render bare and
 *   square, and a GIF in a stack would animate behind the front
 *   photo for nothing),
 * - an attachment whose bytes have not landed (client-mode
 *   download pending — the stack front would be a download tile,
 *   and save-all could not save it),
 * - an undecryptable placeholder.
 *
 * Incoming ENCRYPTED media's stored MIME is
 * `application/octet-stream`; the caller resolves its effective
 * form from the landed media key's original file name
 * ([encryptedPhotoEffectiveMessage]) so a received photo stacks
 * exactly like the sender's copy (Kristin 2026-12-27: two sent
 * photos stacked for the sender, separate for the partner).
 * Until the key lands it cannot stack — nobody knows it is a
 * photo yet. Outgoing encrypted media renders from the
 * plaintext original, whose MIME is the photo's.
 */
internal fun isGroupableImageMessage(
    message: Message,
    knownPhoto: Boolean = false,
): Boolean {
    // Stickers are sent bare: a captioned sticker-shaped image
    // is a photo with a caption (the desktop/Details body arm),
    // while the marker/Telegram arms are conclusive either way.
    // A probed-opaque shaped image is a photo even bare
    // ([isStickerShapedRaster] stands down on that verdict).
    val bareBody = message.body.isBlank() || message.body.isEmojiOnlyMessage()
    return !message.decryptFailed &&
        message.replyToMessageId == null &&
        message.attachments.isNotEmpty() &&
        (knownPhoto || !isUnclassifiedStickerCandidate(message)) &&
        message.attachments.all { attachment ->
            attachment.isImage &&
                !attachment.mimeType.equals("image/gif", ignoreCase = true) &&
                attachment.localUri.isNotBlank() &&
                !attachment.isStickerMarkerAttachment() &&
                !attachment.isTelegramSticker() &&
                !(bareBody && attachment.isStickerShapedRaster())
        }
}

/**
 * An incoming PNG/WebP that might be a sticker but is not
 * classified yet: no sticker name marker, sent bare (blank or
 * emoji-only body — stickers are sent bare, a captioned PNG
 * is a photo with a caption), and either no stored dimensions
 * or sticker-shaped dimensions with no transparency verdict.
 * Kristin 2026-12-28: an old encrypted cat sticker grouped
 * with a coast photo as "2 Photos" on the partner phone. Its
 * media key predated the binary sticker flag, so the landed
 * key name was `relay-media-….png` with no marker, the stored
 * row carried no dimensions, and the effective-form grouping
 * read it as a photo — the tile's legacy dimension probe
 * never ran because grouped members skip it. A candidate
 * never groups until its header is probed (the thread probes
 * candidates that could stack and fills the dimensions +
 * transparency verdict in): larger than the sticker canvas
 * groups once probed, sticker-shaped stays out only when
 * transparent/animated — later that day Maria's two opaque
 * bunny greeting cards in a plain SMS group, downscaled
 * inside the canvas with stored dimensions from the import
 * probe, never stacked because shape alone read them as
 * stickers. Fully opaque is a photo and groups.
 * Outgoing media is never a candidate — our own sticker sends
 * stage under the `sticker-` name and our photos carry
 * dimensions. The desktop grouping has excluded candidates
 * the same way since 2026-12-27.
 */
internal fun isUnclassifiedStickerCandidate(message: Message): Boolean {
    if (!message.isIncoming) return false
    if (message.body.isNotBlank() && !message.body.isEmojiOnlyMessage()) {
        return false
    }
    return message.attachments.any { attachment ->
        val stickerType =
            attachment.mimeType.equals("image/png", ignoreCase = true) ||
                attachment.mimeType.equals("image/webp", ignoreCase = true)
        val unknownDimensions =
            (attachment.width ?: 0) <= 0 || (attachment.height ?: 0) <= 0
        stickerType &&
            attachment.hasTransparency == null &&
            (unknownDimensions || attachment.isStickerShapedRaster()) &&
            !attachment.isStickerMarkerAttachment() &&
            !attachment.isTelegramSticker()
    }
}

/**
 * Candidate messages worth a header-dimension probe: ones that
 * could actually stack once classified — a multi-photo message,
 * or a candidate beside a same-sender, same-day, caption-
 * compatible groupable photo or fellow candidate. A lone
 * candidate's tile probes itself when it renders; probing
 * every candidate in the window would decrypt media nobody
 * is looking at. [effectiveMessages] carries the encrypted
 * effective forms (and probed dimensions) like
 * [computeImageGroups].
 */
internal fun stickerCandidateProbeTargets(
    messages: List<Message>,
    hiddenIds: Set<Long> = emptySet(),
    effectiveMessages: Map<Long, Message> = emptyMap(),
    knownPhotoIds: Set<Long> = emptySet(),
): List<Message> {
    val visible = messages.filter { it.id !in hiddenIds }
        .map { effectiveMessages[it.id] ?: it }
    fun stackable(message: Message): Boolean =
        message.id in knownPhotoIds ||
            isGroupableImageMessage(message) ||
            isUnclassifiedStickerCandidate(message)
    fun neighboursStack(a: Message, b: Message): Boolean =
        stackable(a) && stackable(b) &&
            a.isOutgoing == b.isOutgoing &&
            a.address.canonicalPhone() == b.address.canonicalPhone() &&
            sameCalendarDay(a.date, b.date) &&
            imageGroupCaptionsCompatible(a.body, b.body)
    return visible.filterIndexed { index, message ->
        val besideStackable =
            visible.getOrNull(index - 1)?.let {
                neighboursStack(it, message)
            } == true ||
                visible.getOrNull(index + 1)?.let {
                    neighboursStack(message, it)
                } == true
        isUnclassifiedStickerCandidate(message) &&
            message.id !in knownPhotoIds &&
            (message.attachments.size >= 2 || besideStackable)
    }
}

/**
 * The effective (grouping) form of an incoming encrypted
 * single-file photo message, or null when it is not one: every
 * attachment is a relay-media ciphertext part whose landed key
 * names a photo file. The copy carries the photo MIME but
 * keeps the stored relay-media name, so decryption still
 * resolves its key; the stored attachment (ciphertext URI) is
 * untouched, and the stack renders decrypted models through
 * preview overrides, never that URI. Stickers (key name
 * `sticker-…`), GIFs, chunk parts (`.part`) and keyless parts
 * return null and never stack.
 */
internal fun encryptedPhotoEffectiveMessage(
    message: Message,
    keyNames: Map<String, String?>,
): Message? {
    if (!message.isIncoming || !message.encrypted ||
        message.attachments.isEmpty()
    ) {
        return null
    }
    val effective = message.attachments.map { attachment ->
        val keyName = RelayMediaFilename.parse(attachment.fileName)
            ?.let { keyNames[it] }
        val mime = when (keyName?.substringAfterLast('.', "")?.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            else -> null
        }
        if (mime == null ||
            keyName?.contains("sticker", ignoreCase = true) == true
        ) {
            null
        } else {
            attachment.copy(mimeType = mime)
        }
    }
    if (effective.any { it == null }) return null
    return message.copy(attachments = effective.filterNotNull())
}

/**
 * Groups consecutive photo messages in [messages] (chronological)
 * into stacks of 2+ photos. Returns the group for every member
 * message id; a message absent from the map renders normally.
 *
 * The rule: adjacent messages (nothing between them in the
 * thread) that are each [isGroupableImageMessage], from the same
 * sender (direction + canonical address, so a group thread never
 * stacks two people's photos together) and on the same calendar
 * day (a day separator between two photos breaks the stack — the
 * separator rides inside the later message's item and would be
 * hidden). Captions must also match exactly: both blank (photos
 * sent back-to-back), or the identical caption on every member
 * (one carrier-split send). A captioned photo next to an
 * uncaptioned or differently captioned one is a separate send
 * and breaks the run. A single message carrying 2+ photos is a
 * stack on its own, caption or not. There is deliberately no
 * time-gap limit for uncaptioned photos: adjacency in the
 * thread is the definition of back-to-back, and a stack's
 * timestamp pill shows the last photo's time.
 *
 * [breakBeforeIndices] are chronological indices a stack must not
 * cross (the caller passes the messages an E2E notice renders
 * above — a notice inside a collapsed stack would be hidden).
 */
internal fun computeImageGroups(
    messages: List<Message>,
    breakBeforeIndices: Set<Int> = emptySet(),
    /**
     * Messages that render nothing (chunk-transfer parts): skipped
     * entirely, so adjacency is judged between visible bubbles.
     */
    hiddenIds: Set<Long> = emptySet(),
    /**
     * Effective form of a message for grouping (a chunked HD
     * image's leader, carrying the sender preview / reassembled
     * photo): groupability and stack content read this instead
     * of the raw chunk row.
     */
    effectiveMessages: Map<Long, Message> = emptyMap(),
    /**
     * Anchor ids still sending/receiving (chunked transfers not
     * yet finished, or with a failed chunk). A lone in-flight
     * photo does NOT join a stack of finished photos while it
     * sends — the stack would claim it is done and hide its
     * progress in the aggregate (Kristin 2026-12-26); it stays
     * its own card and joins once finished. Photos sent
     * together still stack while in flight (count + aggregate
     * bar): adjacency in the same in-flight state, or dates
     * within [IMAGE_GROUP_BATCH_WINDOW_MS] of each other, mark
     * one batch — the window keeps a batch together as its
     * members finish one by one. A plain outgoing photo still
     * PENDING counts as in flight without being listed here.
     */
    inFlightIds: Set<Long> = emptySet(),
    /**
     * Messages known to be photos despite unclassified
     * sticker-candidate metadata (chunked HD leaders: the
     * transfer itself proves a photo, and its effective
     * attachment carries no dimensions until reassembled).
     */
    knownPhotoIds: Set<Long> = emptySet(),
): Map<Long, ImageGroup> {
    val groups = mutableMapOf<Long, ImageGroup>()
    var runMembers = mutableListOf<Message>()

    fun flush() {
        if (runMembers.isEmpty()) return
        val imageCount = runMembers.sumOf { it.attachments.size }
        if (imageCount >= 2) {
            val group = ImageGroup(
                key = runMembers.first().id,
                members = runMembers.toList(),
                imageCount = imageCount,
            )
            for (member in runMembers) groups[member.id] = group
        }
        runMembers = mutableListOf()
    }

    var previousVisible: Message? = null
    for (index in messages.indices) {
        val raw = messages[index]
        if (raw.id in hiddenIds) continue
        val message = effectiveMessages[raw.id] ?: raw
        val previous = previousVisible
        // A finished batch leader (see [leadsInFlightBatch])
        // breaks from a finished run ahead of it when the
        // gap says separate sends; a run already carrying
        // an in-flight member is the batch itself and keeps
        // absorbing its finished members.
        val batchBreak = previous != null && runMembers.isNotEmpty() &&
            isGroupableImageMessage(message, message.id in knownPhotoIds) &&
            runMembers.none { isImageInFlight(it, inFlightIds) } &&
            !isImageInFlight(previous, inFlightIds) &&
            !isImageInFlight(message, inFlightIds) &&
            kotlin.math.abs(message.date - previous.date) >
            IMAGE_GROUP_BATCH_WINDOW_MS &&
            leadsInFlightBatch(
                messages,
                hiddenIds,
                effectiveMessages,
                breakBeforeIndices,
                inFlightIds,
                knownPhotoIds,
                index,
                message,
            )
        val continuesRun = runMembers.isNotEmpty() && previous != null &&
            index !in breakBeforeIndices &&
            !batchBreak &&
            isGroupableImageMessage(message, message.id in knownPhotoIds) &&
            previous.isOutgoing == message.isOutgoing &&
            previous.address.canonicalPhone() == message.address.canonicalPhone() &&
            sameCalendarDay(previous.date, message.date) &&
            imageGroupCaptionsCompatible(previous.body, message.body) &&
            imageGroupFlightCompatible(previous, message, inFlightIds)
        when {
            continuesRun -> runMembers.add(message)
            isGroupableImageMessage(message, message.id in knownPhotoIds) -> {
                flush()
                runMembers.add(message)
            }
            else -> flush()
        }
        previousVisible = message
    }
    flush()
    return groups
}

// Whether the finished photo at [index] leads a batch
// whose later members are still in flight: the chain of
// adjacent groupable photos within the batch window of
// each other contains an in-flight photo. Such a leader
// must not merge into an older finished stack ahead of
// it — the batch stays its own stack (count + progress)
// until its last member finishes, then the whole batch
// joins the older stack like a lone finished photo does.
private fun leadsInFlightBatch(
    messages: List<Message>,
    hiddenIds: Set<Long>,
    effectiveMessages: Map<Long, Message>,
    breakBeforeIndices: Set<Int>,
    inFlightIds: Set<Long>,
    knownPhotoIds: Set<Long>,
    index: Int,
    leader: Message,
): Boolean {
    var chainPrevious = leader
    for (nextIndex in index + 1 until messages.size) {
        if (nextIndex in breakBeforeIndices) return false
        val rawNext = messages[nextIndex]
        if (rawNext.id in hiddenIds) continue
        val next = effectiveMessages[rawNext.id] ?: rawNext
        val inChain = isGroupableImageMessage(next, next.id in knownPhotoIds) &&
            chainPrevious.isOutgoing == next.isOutgoing &&
            chainPrevious.address.canonicalPhone() ==
            next.address.canonicalPhone() &&
            sameCalendarDay(chainPrevious.date, next.date) &&
            imageGroupCaptionsCompatible(chainPrevious.body, next.body) &&
            kotlin.math.abs(next.date - chainPrevious.date) <=
            IMAGE_GROUP_BATCH_WINDOW_MS
        if (!inChain) return false
        if (isImageInFlight(next, inFlightIds)) return true
        chainPrevious = next
    }
    return false
}

/**
 * Whether two adjacent photo messages may stack together,
 * caption-wise: both uncaptioned (sent back-to-back), or the
 * identical caption (one carrier-split send). Any other pairing
 * means a caption sits between two separate sends, so they
 * stay separate bubbles with their own captions (Kristin
 * 2026-12-06).
 */
internal fun imageGroupCaptionsCompatible(previousBody: String, body: String): Boolean =
    previousBody.trim() == body.trim()

/**
 * How close two adjacent photos' dates must be to count as one
 * send batch when only one of them is still in flight. A
 * multi-photo send dispatches its photos seconds apart; a new
 * photo sent minutes after a finished stack is a separate
 * send and stays separate until it finishes.
 */
internal const val IMAGE_GROUP_BATCH_WINDOW_MS = 90_000L

/** Still sending/receiving: listed, or a plain outgoing PENDING. */
internal fun isImageInFlight(message: Message, inFlightIds: Set<Long>): Boolean =
    message.id in inFlightIds ||
        (message.isOutgoing && message.status == Message.Status.PENDING)

/**
 * Whether two adjacent photos may stack given their flight
 * state (see [computeImageGroups]' inFlightIds): same state
 * always may; mixed states only inside one send batch.
 */
internal fun imageGroupFlightCompatible(
    previous: Message,
    message: Message,
    inFlightIds: Set<Long>,
): Boolean =
    isImageInFlight(previous, inFlightIds) == isImageInFlight(message, inFlightIds) ||
        kotlin.math.abs(message.date - previous.date) <= IMAGE_GROUP_BATCH_WINDOW_MS

/**
 * One member's share of a tapped stack's unfold: the global
 * spring [progress] (0 → 1, overshooting slightly for the
 * subtle bounce) mapped to this member's own 0 → 1, staggered
 * so the photos slide out of the deck one after another
 * instead of all at once. The first member (index 0, the stack
 * itself) is always fully out — it never folds. The stagger
 * caps so a long stack's last photos do not have to rush.
 * Values above 1 are the spring's overshoot, kept so the
 * member's slot bounces a touch past its natural height.
 */
internal fun imageGroupMemberExpandFraction(
    progress: Float,
    memberIndex: Int,
    memberCount: Int,
): Float {
    if (memberIndex <= 0 || memberCount <= 1) return 1f
    val delay = minOf((memberIndex - 1) * EXPAND_STAGGER_PER_MEMBER, EXPAND_STAGGER_MAX)
    return ((progress - delay) / (1f - delay)).coerceAtLeast(0f)
}

/** Unfold stagger between successive photos, in spring-progress units. */
private const val EXPAND_STAGGER_PER_MEMBER = 0.22f

/** Cap on the total unfold stagger, however many photos the stack holds. */
private const val EXPAND_STAGGER_MAX = 0.55f

/** Whether a stack's image count growth is a live arrival to animate. */
internal fun isStackArrival(
    previousCount: Int?,
    count: Int,
    grouped: Boolean,
    expanded: Boolean,
): Boolean =
    previousCount != null && count > previousCount &&
        grouped && !expanded

/** Photos this item represents, grouped or lone (arrival tracking). */
internal fun stackImageCountOf(group: ImageGroup?, msg: Message): Int =
    group?.imageCount
        ?: if (isGroupableImageMessage(msg)) msg.attachments.size else 0

/** This message's index inside its group, or -1 when ungrouped. */
internal fun imageGroupMemberIndexOf(group: ImageGroup?, msg: Message): Int =
    group?.members?.indexOfFirst { it.id == msg.id } ?: -1

private fun sameCalendarDay(a: Long, b: Long): Boolean {
    val ca = Calendar.getInstance().apply { timeInMillis = a }
    val cb = Calendar.getInstance().apply { timeInMillis = b }
    return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
        ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
}

/**
 * This member's staggered share of the photo-stack unfold spring,
 * or null when no unfold is running (the first member — the stack
 * itself — never folds). A plain function: the progress state is
 * read in the caller's composition, exactly where it was read
 * inline in the thread item.
 */
internal fun imageGroupExpandFraction(
    imageGroupExpandProgress: androidx.compose.runtime.State<Float>?,
    imageGroup: ImageGroup?,
    msg: Message,
): Float? {
    val imageGroupMemberIndex = imageGroupMemberIndexOf(imageGroup, msg)
    if (imageGroup == null || imageGroupMemberIndex <= 0) return null
    // Stagger by the member's first PHOTO, not its member slot:
    // a multi-photo MMS ahead of it holds several places in the
    // spill, and this member flows out after all of them.
    val offset = imageGroup.members
        .take(imageGroupMemberIndex)
        .sumOf { it.attachments.size }
    return imageGroupExpandProgress?.let {
        imageGroupMemberExpandFraction(it.value, offset, imageGroup.imageCount)
    }
}

/**
 * The member-ITEM unfold fraction: only a single-photo member
 * folds as an item. A multi-photo message folds per photo
 * inside its bubble ([imageGroupAttachmentExpandFractions]),
 * so nothing folds twice.
 */
internal fun imageGroupItemExpandFraction(
    imageGroupExpandProgress: androidx.compose.runtime.State<Float>?,
    imageGroup: ImageGroup?,
    msg: Message,
): Float? = if (msg.attachments.size <= 1) {
    imageGroupExpandFraction(imageGroupExpandProgress, imageGroup, msg)
} else {
    null
}

/**
 * Per-photo reveal fractions for one member message's own
 * attachments, in attachment order — empty when no reveal is
 * running. The fractions drive the height-animated
 * grow/slide spill (restored 2026-12-06 after round 3's
 * final-height expansion threw large groups to their bottom
 * and opened E2E groups upward; Kristin: the prior motion
 * was almost perfect, only the flashing was wrong). The
 * leader's first photo carries the raw progress so its slot
 * interpolates from the collapsed tile height to natural
 * aspect instead of jumping. Departing captions shrink
 * under the leader while the leader caption grows into
 * place by the complementary share, so the caption height
 * transfers with no pop when the spill settles.
 */
internal fun imageGroupAttachmentExpandFractions(
    imageGroupExpandProgress: androidx.compose.runtime.State<Float>?,
    imageGroup: ImageGroup?,
    msg: Message,
): List<Float> {
    if (imageGroupExpandProgress == null || imageGroup == null) return emptyList()
    val memberIndex = imageGroupMemberIndexOf(imageGroup, msg)
    if (memberIndex < 0) return emptyList()
    val offset = imageGroup.members.take(memberIndex).sumOf { it.attachments.size }
    return msg.attachments.indices.map { index ->
        if (offset + index == 0) {
            imageGroupExpandProgress.value
        } else {
            imageGroupMemberExpandFraction(
                imageGroupExpandProgress.value,
                offset + index,
                imageGroup.imageCount,
            )
        }
    }
}

/**
 * Whether a collapsed photo stack carries the run timestamp: the
 * stack stands for its LAST photo, so the unified run rule is
 * judged from that photo against the first message AFTER the
 * whole group — a same-sender text/emoji right after the stack
 * takes the time, and the stack pill shows none (Kristin
 * 2026-12-02). Judging from the first photo (where the stack
 * renders) would use the wrong gap/day. A same-sender PHOTO
 * right after the stack does not take its time: that photo
 * carries its own pill, and the stack keeps its last photo's
 * (Kristin 2026-12-30 — one group's front photo showed no
 * date because a later photo followed the stack).
 */
internal fun imageGroupShowTimestamp(
    group: ImageGroup,
    nextAfterGroup: com.relay.sms.domain.model.Message?,
): Boolean = isLastOfSenderRun(group.last, nextAfterGroup) ||
    (nextAfterGroup != null && isPhotoMessage(nextAfterGroup))

/** Whether [message] carries a photo attachment (any image MIME). */
internal fun isPhotoMessage(message: Message): Boolean =
    message.attachments.any { it.mimeType.startsWith("image/") }

/** Delivery-status twin of [imageGroupShowTimestamp] for a sent stack. */
internal fun imageGroupShowStatus(
    group: ImageGroup,
    nextAfterGroup: com.relay.sms.domain.model.Message?,
): Boolean = isLastOutgoingOfRun(group.last, nextAfterGroup)

/**
 * Whether one member of a photo stack shows its own timestamp.
 * Collapsed, the stack carries the single run timestamp
 * ([imageGroupShowTimestamp] on the leader) and members render
 * nothing. Expanded, EVERY member shows its own time — Kristin
 * 2026-12-28: tapping a grouped pair open showed a timestamp
 * on only one photo, because the one-per-run rule suppressed
 * the earlier member's. The lock rides the timestamp line, so
 * each expanded encrypted member shows its lock too; delivery
 * status keeps the run rule (last outgoing / failed), exactly
 * like a single image bubble, so a Read label never replaces
 * a time Kristin asked to see.
 */
internal fun imageGroupMemberShowTimestamp(
    expanded: Boolean,
    message: Message,
    next: Message?,
): Boolean = expanded || isLastOfSenderRun(message, next) ||
    // A photo followed by another photo keeps its own time
    // even when the pair did not stack (caption/day/flight
    // break) — the later photo's pill is its own, not this
    // one's (Kristin 2026-12-30, second image dateless).
    (next != null && isPhotoMessage(message) && isPhotoMessage(next))

/**
 * Arrival slide key: a newly arrived or newly sent photo joining this lone
 * photo/stack slides the deepest peek up into the deck
 * (ImageGroupStackBubble's arrivalKey); a stack scrolling into
 * view never animates.
 */
@Composable
internal fun rememberStackArrivalKey(
    msg: Message,
    imageGroup: ImageGroup?,
    imageGroupExpanded: Boolean,
): Int {
    val stackImageCount = stackImageCountOf(imageGroup, msg)
    var previousStackImageCount by remember(msg.id) {
        mutableStateOf<Int?>(null)
    }
    var stackArrivalKey by remember(msg.id) { mutableStateOf(0) }
    LaunchedEffect(stackImageCount) {
        val previous = previousStackImageCount
        if (
            isStackArrival(
                previous,
                stackImageCount,
                imageGroup != null,
                imageGroupExpanded,
            )
        ) {
            stackArrivalKey++
        }
        previousStackImageCount = stackImageCount
    }
    return stackArrivalKey
}

/**
 * Departing captions: while this stack spills, the collapsed
 * captions shrink under the leader as the leader caption
 * grows into its final place above (height transfer, so
 * nothing pops when the progress clears).
 */
@Composable
internal fun DepartingCaptionsSlot(
    msg: Message,
    imageGroup: ImageGroup?,
    imageGroupExpanded: Boolean,
    imageGroupExpandProgress: State<Float>?,
    isIncomingGroup: Boolean,
    bubbleColorArgb: Int?,
    onPhoneClick: (String) -> Unit,
) {
    val group = imageGroup
    if (group != null && showDepartingCaptions(msg, group, imageGroupExpanded, imageGroupExpandProgress)) {
        com.relay.sms.ui.components.DepartingGroupCaptions(
            captionedMembers = group.captionedMembers,
            fraction = 1f - (imageGroupExpandProgress?.value ?: 1f),
            isOutgoing = msg.isOutgoing,
            isIncomingGroup = isIncomingGroup,
            customBubbleColorArgb = bubbleColorArgb,
            onPhoneClick = onPhoneClick,
        )
    }
}

/** Whether [msg] is the leader of a stack currently spilling open. */
internal fun showDepartingCaptions(
    msg: Message,
    imageGroup: ImageGroup,
    imageGroupExpanded: Boolean,
    imageGroupExpandProgress: State<Float>?,
): Boolean =
    imageGroupExpanded &&
        msg.id == imageGroup.key &&
        imageGroupExpandProgress != null

/**
 * The message a grouped member's bubble renders: only a
 * consecutive duplicate caption (carrier-split MMS) is
 * blanked, so no caption ever shows twice. The leader's
 * caption is NOT blanked while the stack spills: it grows
 * into its final place with the spill progress
 * ([imageGroupCaptionExpandFraction]) as the departing
 * captions shrink under the leader, so the caption height
 * transfers instead of vanishing and popping back at full
 * height when the progress clears. That pop grew the
 * thread below the leader in one frame, shoving the whole
 * group up before the anchor could re-pin it — the
 * one-frame refresh/flash at the end of a captioned group
 * SMS expansion (Kristin 2026-12-07; captionless E2E 1:1
 * groups never grew, so they never flashed).
 */
internal fun imageGroupBubbleMessage(
    msg: Message,
    imageGroup: ImageGroup?,
): Message {
    val memberIndex = imageGroupMemberIndexOf(imageGroup, msg)
    val duplicateCaption = imageGroup != null &&
        memberIndex > 0 &&
        imageGroup.members[memberIndex - 1].body == msg.body &&
        msg.body.isNotBlank()
    return if (duplicateCaption) {
        msg.copy(body = "")
    } else {
        msg
    }
}

/**
 * The leader caption's share of the spill: the raw progress
 * while its stack unfolds, so the caption slot grows and
 * fades in as the departing captions shrink by the
 * complementary share — total caption height stays
 * continuous and nothing grows in the frame the progress
 * clears. Null when no spill runs or this message does not
 * lead the spilling stack (the caption, when the group has
 * one, always rides the leader: captions in a stack are
 * identical, and duplicates past the leader are blanked).
 */
internal fun imageGroupCaptionExpandFraction(
    imageGroupExpandProgress: State<Float>?,
    imageGroup: ImageGroup?,
    msg: Message,
): Float? {
    if (imageGroupExpandProgress == null || imageGroup == null) return null
    val leaderCaption = msg.id == imageGroup.key && msg.body.isNotBlank()
    return if (leaderCaption) imageGroupExpandProgress.value else null
}

/**
 * Where a tapped stack leader item's top should sit for the
 * spill: at the header when it starts below it (phase 1
 * slides it up), or where it already is when its photo is
 * already at the top (no excursion of the bubble above).
 * [prePhotoHeightPx] is the furniture above the photo inside
 * the item — only that much may sit above the header, so
 * the photo itself never starts behind it (Kristin
 * 2026-12-07: the second group opened up behind the header).
 */
internal fun expansionDesiredLeaderTopPx(
    leaderTopPx: Int?,
    topBarHeightPx: Int,
    prePhotoHeightPx: Int,
): Int = if (leaderTopPx == null) {
    topBarHeightPx
} else {
    leaderTopPx.coerceIn(
        topBarHeightPx - prePhotoHeightPx.coerceAtLeast(0),
        topBarHeightPx,
    )
}

/**
 * Whether the expansion anchor must re-pin: the leader's
 * measured top has drifted from the top phase 1 chose.
 * Growth below the leader in the reversed list pushes it
 * up (a smaller offset), including the final growth and
 * caption restoration after the spill settles — the old
 * progress-only anchor missed those and the group jumped
 * up once fully expanded (Kristin 2026-12-07). A leader
 * that is not laid out yet needs no pin; one already at
 * the desired top must not be pinned again, so the
 * correction terminates instead of fighting the scroll.
 */
internal fun expansionAnchorNeedsPin(
    leaderOffsetPx: Int?,
    desiredLeaderTopPx: Int,
): Boolean = leaderOffsetPx != null && leaderOffsetPx != desiredLeaderTopPx
