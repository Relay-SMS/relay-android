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

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.ui.components.isStickerAttachment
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
     * The members carrying a caption, chronological. A captioned
     * photo groups like any other; collapsed, each caption
     * renders as a regular text bubble below the stack (see
     * [com.relay.sms.ui.components.ImageGroupStackBubble]), and
     * expanded it rejoins its own photo.
     */
    val captionedMembers: List<Message> get() = members.filter { it.body.isNotBlank() }
}

/**
 * Whether [message] can join a photo stack at all.
 *
 * A stack hides everything about its members except the front
 * photo, the count and the last message's timestamp — except
 * captions, which are NOT hidden: a captioned photo groups
 * always, and its caption renders as a regular text bubble
 * below the collapsed stack (the joined caption bar is only
 * for a single image). Anything else carrying extra visible
 * content stays out:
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
 * Incoming ENCRYPTED media is out by construction: its stored
 * MIME is `application/octet-stream` until the key lands and the
 * effective type is resolved inside the bubble, so the thread
 * list cannot know it is a photo. Those bubbles still get the
 * per-image save button; they just never stack. Outgoing
 * encrypted media renders from the plaintext original, whose
 * MIME is the photo's, so it stacks like a plain photo.
 */
internal fun isGroupableImageMessage(message: Message): Boolean =
    !message.decryptFailed &&
        message.replyToMessageId == null &&
        message.attachments.isNotEmpty() &&
        message.attachments.all { attachment ->
            attachment.isImage &&
                !attachment.mimeType.equals("image/gif", ignoreCase = true) &&
                attachment.localUri.isNotBlank() &&
                !attachment.isStickerAttachment()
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
 * hidden). A single message carrying 2+ photos is a stack on its
 * own. There is deliberately no time-gap limit: adjacency in the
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
): Map<Long, ImageGroup> {
    val groups = mutableMapOf<Long, ImageGroup>()
    var runStart = -1

    fun flush(runEndExclusive: Int) {
        if (runStart < 0) return
        val members = messages.subList(runStart, runEndExclusive)
        val imageCount = members.sumOf { it.attachments.size }
        if (imageCount >= 2) {
            val group = ImageGroup(
                key = members.first().id,
                members = members.toList(),
                imageCount = imageCount,
            )
            for (member in members) groups[member.id] = group
        }
        runStart = -1
    }

    for (index in messages.indices) {
        val message = messages[index]
        val previous = messages.getOrNull(index - 1)
        val continuesRun = runStart >= 0 && previous != null &&
            index !in breakBeforeIndices &&
            isGroupableImageMessage(message) &&
            previous.isOutgoing == message.isOutgoing &&
            previous.address.canonicalPhone() == message.address.canonicalPhone() &&
            sameCalendarDay(previous.date, message.date)
        when {
            continuesRun -> Unit // the run absorbs this message
            isGroupableImageMessage(message) -> {
                flush(index)
                runStart = index
            }
            else -> flush(index)
        }
    }
    flush(messages.size)
    return groups
}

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
private const val EXPAND_STAGGER_PER_MEMBER = 0.16f

/** Cap on the total unfold stagger, however many photos the stack holds. */
private const val EXPAND_STAGGER_MAX = 0.48f

/** Whether a stack's image count growth is a live arrival to animate. */
internal fun isStackArrival(
    previousCount: Int?,
    count: Int,
    isIncoming: Boolean,
    grouped: Boolean,
    expanded: Boolean,
): Boolean =
    previousCount != null && count > previousCount &&
        isIncoming && grouped && !expanded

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
