/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test
import java.util.Calendar

/**
 * Photo stacking: 2+ consecutive photos from one sender render as
 * one stack (see [computeImageGroups]). The rule is adjacency in
 * the thread — same sender, same day, nothing between. A
 * captioned photo groups always (its caption renders below the
 * stack); anything else carrying extra visible content (quote,
 * a non-photo attachment, a GIF, a sticker, bytes not yet
 * landed) never joins, because the stack would hide it.
 */
class ImageGroupingTest {

    private fun at(hour: Int, dayOffset: Int = 0): Long =
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DATE, dayOffset)
        }.timeInMillis

    private fun attachment(
        id: Long,
        messageId: Long,
        mimeType: String = "image/jpeg",
        fileName: String? = "photo$id.jpg",
        localUri: String = "/data/photo$id.jpg",
        width: Int? = null,
        height: Int? = null,
    ) = Attachment(
        id = id,
        messageId = messageId,
        mimeType = mimeType,
        fileName = fileName,
        sizeBytes = 1_000L,
        localUri = localUri,
        width = width,
        height = height,
        durationMs = null,
    )

    private fun msg(
        id: Long,
        date: Long,
        outgoing: Boolean = false,
        address: String = if (outgoing) "me" else "+33612345678",
        body: String = "",
        attachments: List<Attachment> = listOf(attachment(id * 10, id)),
        replyToMessageId: Long? = null,
    ) = Message(
        id = id,
        conversationId = 1L,
        address = address,
        body = body,
        type = Message.Type.MMS,
        direction = if (outgoing) Message.Direction.OUTGOING else Message.Direction.INCOMING,
        date = date,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.RECEIVED,
        errorCode = null,
        attachmentsCount = attachments.size,
        subId = null,
        scheduledAt = null,
        attachments = attachments,
        replyToMessageId = replyToMessageId,
    )

    private fun text(id: Long, date: Long, outgoing: Boolean = false) =
        msg(id, date, outgoing = outgoing, body = "hi", attachments = emptyList())

    @Test
    fun `two consecutive photos from one sender stack`() {
        val groups = computeImageGroups(listOf(msg(1, at(10)), msg(2, at(10))))
        assertThat(groups.keys).containsExactly(1L, 2L)
        assertThat(groups.getValue(1L).key).isEqualTo(1L)
        assertThat(groups.getValue(2L).imageCount).isEqualTo(2)
        assertThat(groups.getValue(1L).members.map { it.id }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `a single photo does not stack`() {
        assertThat(computeImageGroups(listOf(msg(1, at(10))))).isEmpty()
    }

    @Test
    fun `one message carrying several photos stacks on its own`() {
        val multi = msg(
            1,
            at(10),
            attachments = listOf(attachment(10, 1), attachment(11, 1), attachment(12, 1)),
        )
        val groups = computeImageGroups(listOf(multi))
        assertThat(groups.getValue(1L).imageCount).isEqualTo(3)
    }

    @Test
    fun `a text between photos breaks the stack`() {
        val groups = computeImageGroups(
            listOf(msg(1, at(10)), text(2, at(10)), msg(3, at(10)), msg(4, at(10))),
        )
        assertThat(groups.keys).containsExactly(3L, 4L)
    }

    @Test
    fun `a sender change breaks the stack`() {
        val groups = computeImageGroups(
            listOf(
                msg(1, at(10), address = "+33612345678"),
                msg(2, at(10), address = "+33687654321"),
                msg(3, at(10), address = "+33687654321"),
            ),
        )
        assertThat(groups.keys).containsExactly(2L, 3L)
    }

    @Test
    fun `a direction change breaks the stack`() {
        val groups = computeImageGroups(
            listOf(msg(1, at(10)), msg(2, at(10), outgoing = true), msg(3, at(10), outgoing = true)),
        )
        assertThat(groups.keys).containsExactly(2L, 3L)
    }

    @Test
    fun `a day change breaks the stack`() {
        val groups = computeImageGroups(
            listOf(msg(1, at(23)), msg(2, at(1, dayOffset = 1)), msg(3, at(2, dayOffset = 1))),
        )
        assertThat(groups.keys).containsExactly(2L, 3L)
    }

    @Test
    fun `a notice index breaks the stack`() {
        val groups = computeImageGroups(
            listOf(msg(1, at(10)), msg(2, at(10)), msg(3, at(10))),
            breakBeforeIndices = setOf(1),
        )
        assertThat(groups.keys).containsExactly(2L, 3L)
    }

    @Test
    fun `captioned photos group always`() {
        val captioned = msg(1, at(10), body = "look")
        val plain = msg(2, at(10))
        val alsoCaptioned = msg(3, at(10), body = "and this")
        val groups = computeImageGroups(listOf(captioned, plain, alsoCaptioned))
        assertThat(groups.keys).containsExactly(1L, 2L, 3L)
        assertThat(groups.getValue(1L).captionedMembers.map { it.id })
            .containsExactly(1L, 3L).inOrder()
    }

    @Test
    fun `a captioned multi-photo message stacks on its own`() {
        val multi = msg(
            1,
            at(10),
            body = "both of these",
            attachments = listOf(attachment(10, 1), attachment(11, 1)),
        )
        val groups = computeImageGroups(listOf(multi))
        assertThat(groups.getValue(1L).imageCount).isEqualTo(2)
        assertThat(groups.getValue(1L).captionedMembers.map { it.id })
            .containsExactly(1L)
    }

    @Test
    fun `quoted gif sticker and pending photos never join`() {
        val quoted = msg(2, at(10), replyToMessageId = 99L)
        val gif = msg(
            3,
            at(10),
            attachments = listOf(attachment(30, 3, mimeType = "image/gif", fileName = "x.gif")),
        )
        val sticker = msg(
            4,
            at(10),
            attachments = listOf(
                attachment(40, 4, mimeType = "image/webp", fileName = "sticker-cat.webp"),
            ),
        )
        val pending = msg(
            5,
            at(10),
            attachments = listOf(attachment(50, 5, localUri = "")),
        )
        val plain = msg(6, at(10))
        val groups = computeImageGroups(listOf(quoted, gif, sticker, pending, plain))
        assertThat(groups).isEmpty()
    }

    @Test
    fun `unfold fraction staggers members and keeps overshoot`() {
        // The stack itself never folds.
        assertThat(imageGroupMemberExpandFraction(0f, 0, 3)).isEqualTo(1f)
        // Members start folded and finish fully out, in order.
        assertThat(imageGroupMemberExpandFraction(0f, 1, 3)).isEqualTo(0f)
        assertThat(imageGroupMemberExpandFraction(0f, 2, 3)).isEqualTo(0f)
        assertThat(imageGroupMemberExpandFraction(1f, 1, 3)).isEqualTo(1f)
        assertThat(imageGroupMemberExpandFraction(1f, 2, 3)).isEqualTo(1f)
        // Mid-spring the earlier member is further out.
        val early = imageGroupMemberExpandFraction(0.5f, 1, 3)
        val late = imageGroupMemberExpandFraction(0.5f, 2, 3)
        assertThat(early).isGreaterThan(late)
        // Spring overshoot carries through for the bounce.
        assertThat(imageGroupMemberExpandFraction(1.05f, 2, 3)).isGreaterThan(1f)
    }

    @Test
    fun `multi-photo message folds its extra photos phased`() {
        // One standard MMS carrying three photos: the leader is
        // member 0, so the member-item fraction never folds —
        // the per-photo fractions must (Kristin 2026-12-04: HD
        // groups spilled phased, standard groups opened fast).
        val multi = msg(
            1,
            at(10),
            attachments = listOf(attachment(10, 1), attachment(11, 1), attachment(12, 1)),
        )
        val group = computeImageGroups(listOf(multi)).getValue(1L)
        val folded = imageGroupAttachmentExpandFractions(
            androidx.compose.runtime.mutableStateOf(0f),
            group,
            multi,
        )
        assertThat(folded).containsExactly(1f, 0f, 0f).inOrder()
        val mid = imageGroupAttachmentExpandFractions(
            androidx.compose.runtime.mutableStateOf(0.5f),
            group,
            multi,
        )
        assertThat(mid[1]).isGreaterThan(mid[2])
        val done = imageGroupAttachmentExpandFractions(
            androidx.compose.runtime.mutableStateOf(1f),
            group,
            multi,
        )
        assertThat(done).containsExactly(1f, 1f, 1f).inOrder()
        // No unfold running: no fractions, photos render plain.
        assertThat(imageGroupAttachmentExpandFractions(null, group, multi)).isEmpty()
    }

    @Test
    fun `leader slot interpolates collapsed to natural height`() {
        // Portrait MMS photo: collapsed stack tile clamps to
        // 325dp, natural height at tile width is 480dp. The
        // first expanded frame must keep the collapsed height
        // (no one-frame leader jump displacing the next bubble),
        // then grow to natural across the spill.
        assertThat(imageGroupLeaderExpandFraction(0f, 325f, 480f))
            .isWithin(0.001f).of(325f / 480f)
        assertThat(imageGroupLeaderExpandFraction(1f, 325f, 480f)).isEqualTo(1f)
        val mid = imageGroupLeaderExpandFraction(0.5f, 325f, 480f)
        assertThat(mid).isGreaterThan(325f / 480f)
        assertThat(mid).isLessThan(1f)
        // Landscape first photo: slot shrinks from the clamped
        // stack height down to natural, never jumps either.
        assertThat(imageGroupLeaderExpandFraction(0f, 200f, 120f))
            .isWithin(0.001f).of(200f / 120f)
        // Unknown dimensions / E2E HD: both heights are the
        // uniform tile, fraction stays 1 (no change).
        assertThat(imageGroupLeaderExpandFraction(0f, 325f, 325f)).isEqualTo(1f)
        assertThat(imageGroupLeaderExpandFraction(0.5f, 325f, 325f)).isEqualTo(1f)
    }

    @Test
    fun `multi-photo leader fraction starts at collapsed height`() {
        val portrait = { id: Long ->
            attachment(id, 1, width = 1000, height = 2000)
        }
        val multi = msg(
            1,
            at(10),
            attachments = listOf(portrait(10), portrait(11), portrait(12)),
        )
        val group = computeImageGroups(listOf(multi)).getValue(1L)
        val folded = imageGroupAttachmentExpandFractions(
            androidx.compose.runtime.mutableStateOf(0f),
            group,
            multi,
        )
        assertThat(folded[0]).isWithin(0.001f).of(325f / 480f)
        assertThat(folded.drop(1)).containsExactly(0f, 0f).inOrder()
        val done = imageGroupAttachmentExpandFractions(
            androidx.compose.runtime.mutableStateOf(1f),
            group,
            multi,
        )
        assertThat(done).containsExactly(1f, 1f, 1f).inOrder()
    }

    @Test
    fun `departing captions are the non-leader captions only`() {
        // Collapsed, every caption renders below the stack inside
        // the leader item; expanded, each rejoins its own photo.
        // Only the non-leader captions leave the leader item, so
        // only they need the shrink-away continuity slot — the
        // leader's own caption stays put either way.
        val leader = msg(1, at(10), body = "first")
        val second = msg(2, at(10), body = "second")
        val third = msg(3, at(10))
        val fourth = msg(4, at(10), body = "fourth")
        val group = computeImageGroups(
            listOf(leader, second, third, fourth),
        ).getValue(1L)
        assertThat(imageGroupDepartingCaptions(group, leader).map { it.id })
            .containsExactly(2L, 4L)
            .inOrder()
        // A non-leader member never carries departing captions.
        assertThat(imageGroupDepartingCaptions(group, second)).isEmpty()
        // A captionless group departs nothing.
        val plain = computeImageGroups(
            listOf(msg(5, at(10)), msg(6, at(10))),
        ).getValue(5L)
        assertThat(imageGroupDepartingCaptions(plain, plain.first)).isEmpty()
    }

    @Test
    fun `departing caption fraction shrinks across the spill`() {
        // Full height in the first expanded frame (the leader
        // item matches its collapsed height exactly), gone when
        // the spill lands, linear between — never a one-frame
        // drop of the whole caption block.
        assertThat(imageGroupDepartingCaptionFraction(0f)).isEqualTo(1f)
        assertThat(imageGroupDepartingCaptionFraction(0.5f)).isEqualTo(0.5f)
        assertThat(imageGroupDepartingCaptionFraction(1f)).isEqualTo(0f)
        assertThat(imageGroupDepartingCaptionFraction(1.05f)).isEqualTo(0f)
        assertThat(imageGroupDepartingCaptionFraction(-0.1f)).isEqualTo(1f)
    }

    @Test
    fun `chunked images stack while sending and receiving`() {
        // Two chunked HD images: leaders 1 and 4, hidden parts
        // between. Both carry the effective photo form (sender
        // preview / reassembled), so they stack even mid-flight;
        // the collapsed card shows aggregate progress.
        fun chunkLeader(id: Long) = msg(
            id,
            at(10),
            attachments = listOf(
                attachment(
                    id * 10,
                    id,
                    mimeType = "application/octet-stream",
                    fileName = "relay-media-abc-1-of-9.jpg.part",
                ),
            ),
        )
        val messages = listOf(
            chunkLeader(1),
            msg(2, at(10), attachments = listOf(attachment(20, 2, mimeType = "application/octet-stream"))),
            msg(3, at(10), attachments = listOf(attachment(30, 3, mimeType = "application/octet-stream"))),
            chunkLeader(4),
            msg(5, at(10), attachments = listOf(attachment(50, 5, mimeType = "application/octet-stream"))),
        )
        val effectiveBoth = mapOf(1L to msg(1, at(10)), 4L to msg(4, at(10)))
        val groups = computeImageGroups(
            messages,
            hiddenIds = setOf(2L, 3L, 5L),
            effectiveMessages = effectiveBoth,
        )
        assertThat(groups.keys).containsExactly(1L, 4L)
        assertThat(groups.getValue(1L).imageCount).isEqualTo(2)
    }

    @Test
    fun `a mixed photo and video message never joins`() {
        val mixed = msg(
            1,
            at(10),
            attachments = listOf(
                attachment(10, 1),
                attachment(11, 1, mimeType = "video/mp4", fileName = "x.mp4"),
            ),
        )
        assertThat(computeImageGroups(listOf(mixed, msg(2, at(10))))).isEmpty()
    }
}
