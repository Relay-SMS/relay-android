/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The original work
 * is copyright its respective holders and is licensed under the Apache
 * License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

import androidx.compose.runtime.mutableStateOf
import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test
import java.util.Calendar

/**
 * Photo stacking: 2+ consecutive photos from one sender render as
 * one stack (see [computeImageGroups]). The rule is adjacency in
 * the thread — same sender, same day, nothing between, and
 * matching captions: a caption is intervening text, so a
 * captioned photo and a later photo are separate sends and
 * never stack (only an identical caption — one carrier-split
 * send — or a captioned multi-photo message stacks with a
 * caption). Anything else carrying extra visible content
 * (quote, a non-photo attachment, a GIF, a sticker, bytes not
 * yet landed) never joins, because the stack would hide it.
 */
@Suppress("LargeClass") // One stacking rule, pinned case by case.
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
        hasTransparency: Boolean? = null,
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
        hasTransparency = hasTransparency,
    )

    private fun msg(
        id: Long,
        date: Long,
        outgoing: Boolean = false,
        address: String = if (outgoing) "me" else "+33612345678",
        body: String = "",
        attachments: List<Attachment> = listOf(attachment(id * 10, id)),
        replyToMessageId: Long? = null,
        status: Message.Status = Message.Status.RECEIVED,
        encrypted: Boolean = false,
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
        status = status,
        errorCode = null,
        attachmentsCount = attachments.size,
        subId = null,
        scheduledAt = null,
        attachments = attachments,
        replyToMessageId = replyToMessageId,
        encrypted = encrypted,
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
    fun `a caption between sends breaks the stack`() {
        // Kristin 2026-12-06: an image sent with a caption, then
        // later another image with its own caption, grouped into
        // one stack. They are separate sends and stay separate.
        val first = msg(1, at(10), body = "look")
        val second = msg(2, at(10), body = "and this")
        assertThat(computeImageGroups(listOf(first, second))).isEmpty()
        // Captioned then uncaptioned, and the reverse, likewise.
        val plain = msg(3, at(10))
        assertThat(computeImageGroups(listOf(first, plain))).isEmpty()
        assertThat(computeImageGroups(listOf(plain, first))).isEmpty()
        // The uncaptioned run after a captioned photo still stacks.
        val groups = computeImageGroups(
            listOf(first, plain, msg(4, at(10))),
        )
        assertThat(groups.keys).containsExactly(3L, 4L)
    }

    @Test
    fun `identical captions stack as one carrier-split send`() {
        val first = msg(1, at(10), body = "same caption")
        val second = msg(2, at(10), body = "same caption")
        val groups = computeImageGroups(listOf(first, second))
        assertThat(groups.keys).containsExactly(1L, 2L)
        assertThat(groups.getValue(1L).captionedMembers.map { it.id })
            .containsExactly(1L)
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
        assertThat(folded).containsExactly(0f, 0f, 0f).inOrder()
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
    fun `leader photo slot interpolates with the spill progress`() {
        // Restored height spill (Kristin 2026-12-06): round
        // 3's final-height expansion threw large groups to
        // their bottom. The leader fraction is the raw
        // progress, so its slot interpolates from the stack
        // tile height to natural aspect instead of jumping.
        val portrait = { id: Long ->
            attachment(id, 1, width = 1000, height = 2000)
        }
        val multi = msg(
            1,
            at(10),
            attachments = listOf(portrait(10), portrait(11), portrait(12)),
            body = "caption",
        )
        val group = computeImageGroups(listOf(multi)).getValue(1L)
        val folded = imageGroupAttachmentExpandFractions(
            androidx.compose.runtime.mutableStateOf(0f),
            group,
            multi,
        )
        assertThat(folded).containsExactly(0f, 0f, 0f).inOrder()
        val mid = imageGroupAttachmentExpandFractions(
            androidx.compose.runtime.mutableStateOf(0.5f),
            group,
            multi,
        )
        assertThat(mid[0]).isEqualTo(0.5f)
        val done = imageGroupAttachmentExpandFractions(
            androidx.compose.runtime.mutableStateOf(1f),
            group,
            multi,
        )
        assertThat(done).containsExactly(1f, 1f, 1f).inOrder()
    }

    @Test
    fun `consecutive duplicate captions collapse to one`() {
        // Carrier-split MMS: two members, same caption text —
        // the stack showed it twice (Kristin 2026-12-06).
        val first = msg(
            1,
            at(10),
            attachments = listOf(attachment(10, 1)),
            body = "same caption",
        )
        val second = msg(
            2,
            at(10),
            attachments = listOf(attachment(11, 2)),
            body = "same caption",
        )
        val third = msg(
            3,
            at(10),
            attachments = listOf(attachment(12, 3)),
            body = "other caption",
        )
        val captioned = imageGroupCaptionedMembers(listOf(first, second, third))
        assertThat(captioned.map { it.id }).containsExactly(1L, 3L).inOrder()
    }

    @Test
    fun `reveal transform grows and slides out of the deck`() {
        // Kristin 2026-12-06: keep the grow/slide animation.
        // Kristin 2026-12-07: members must only emerge below
        // the first photo, never translate up over it.
        val start = com.relay.sms.ui.components.imageGroupRevealTransform(
            fraction = 0f,
            outgoing = false,
        )
        assertThat(start.alpha).isWithin(0.001f).of(0.55f)
        assertThat(start.translationYFraction).isWithin(0.001f).of(0f)
        assertThat(start.rotationDegrees).isWithin(0.001f).of(2.2f)
        assertThat(start.scale).isWithin(0.001f).of(0.96f)
        val mid = com.relay.sms.ui.components.imageGroupRevealTransform(
            fraction = 0.6f,
            outgoing = false,
        )
        assertThat(mid.alpha).isWithin(0.001f).of(0.92f)
        assertThat(mid.translationYFraction).isWithin(0.001f).of(0f)
        assertThat(mid.rotationDegrees).isWithin(0.001f).of(0.8f)
        assertThat(mid.scale).isWithin(0.001f).of(0.985f)
        val done = com.relay.sms.ui.components.imageGroupRevealTransform(
            fraction = 1f,
            outgoing = false,
        )
        assertThat(done.alpha).isWithin(0.001f).of(1f)
        assertThat(done.translationYFraction).isWithin(0.001f).of(0f)
        assertThat(done.rotationDegrees).isWithin(0.001f).of(0f)
        assertThat(done.scale).isWithin(0.001f).of(1f)
        // A sent stack mirrors the deck tilt.
        val sent = com.relay.sms.ui.components.imageGroupRevealTransform(
            fraction = 0f,
            outgoing = true,
        )
        assertThat(sent.rotationDegrees).isWithin(0.001f).of(-2.2f)
        // No upward translation at any point; grow is monotonic.
        val fractions = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        val transforms = fractions.map { fraction ->
            com.relay.sms.ui.components.imageGroupRevealTransform(
                fraction = fraction,
                outgoing = false,
            )
        }
        assertThat(transforms.map { it.translationYFraction })
            .isInOrder()
        assertThat(transforms.map { it.scale }).isInOrder()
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
    fun `received encrypted photos stack like the sender copies`() {
        // Kristin 2026-12-27: two sent photos stacked for the
        // sender, separate on the partner phone — the stored
        // MIME is octet-stream until the key name resolves it.
        fun received(id: Long, fileId: String) = msg(
            id,
            at(10),
            encrypted = true,
            attachments = listOf(
                attachment(
                    id * 10,
                    id,
                    mimeType = "application/octet-stream",
                    fileName = "relay-media-$fileId.bin",
                ),
            ),
        )
        val messages = listOf(
            received(1, "0123456789abcdef"),
            received(2, "fedcba9876543210"),
        )
        val keyNames = mapOf(
            "0123456789abcdef" to "relay-media-0123456789abcdef.jpeg",
            "fedcba9876543210" to "relay-media-fedcba9876543210.jpeg",
        )
        // Keyless: nobody knows they are photos yet.
        assertThat(computeImageGroups(messages)).isEmpty()
        val effective = messages.mapNotNull { message ->
            encryptedPhotoEffectiveMessage(message, keyNames)
                ?.let { message.id to it }
        }.toMap()
        val groups = computeImageGroups(
            messages,
            effectiveMessages = effective,
        )
        assertThat(groups.keys).containsExactly(1L, 2L)
        assertThat(groups.getValue(1L).imageCount).isEqualTo(2)
        // A sticker key name never stacks as a photo.
        val sticker = encryptedPhotoEffectiveMessage(
            messages.first(),
            mapOf("0123456789abcdef" to "sticker-0123456789abcdef.webp"),
        )
        assertThat(sticker).isNull()
    }

    @Test
    fun `a lone in-flight photo stays out of a finished stack until done`() {
        // Kristin 2026-12-26: a new photo joining an already
        // sent group while still sending reads as done. It
        // stays separate, then joins once finished.
        val finished = listOf(
            msg(1, at(10), outgoing = true, status = Message.Status.SENT),
            msg(2, at(10), outgoing = true, status = Message.Status.SENT),
        )
        val sending = msg(
            3,
            at(11),
            outgoing = true,
            status = Message.Status.PENDING,
        )
        val whileSending = computeImageGroups(finished + sending)
        assertThat(whileSending.keys).containsExactly(1L, 2L)
        assertThat(whileSending.getValue(1L).imageCount).isEqualTo(2)

        val done = sending.copy(status = Message.Status.SENT)
        val after = computeImageGroups(finished + done)
        assertThat(after.keys).containsExactly(1L, 2L, 3L)
        assertThat(after.getValue(1L).imageCount).isEqualTo(3)
    }

    @Test
    fun `photos sent together stack while in flight, apart from older stack`() {
        // A multi-photo send shows together (count + bar) even
        // below an older finished stack, and stays together
        // as its members finish one by one.
        val older = listOf(
            msg(1, at(10), outgoing = true, status = Message.Status.SENT),
            msg(2, at(10), outgoing = true, status = Message.Status.SENT),
        )
        val batch = listOf(
            msg(3, at(11), outgoing = true, status = Message.Status.PENDING),
            msg(4, at(11) + 20_000, outgoing = true, status = Message.Status.PENDING),
        )
        val groups = computeImageGroups(older + batch)
        assertThat(groups.getValue(1L).members.map { it.id })
            .containsExactly(1L, 2L).inOrder()
        assertThat(groups.getValue(3L).members.map { it.id })
            .containsExactly(3L, 4L).inOrder()

        val firstDone = batch[0].copy(status = Message.Status.SENT)
        val stillTogether = computeImageGroups(older + firstDone + batch[1])
        assertThat(stillTogether.getValue(3L).members.map { it.id })
            .containsExactly(3L, 4L).inOrder()
    }

    @Test
    fun `a listed in-flight chunked photo stays out of a finished stack`() {
        // Chunked HD: the anchor's own status can read SENT
        // (last present chunk dispatched) while later chunks
        // have not been created yet, so the caller lists it.
        val messages = listOf(
            msg(1, at(10), outgoing = true, status = Message.Status.SENT),
            msg(2, at(10), outgoing = true, status = Message.Status.SENT),
            msg(3, at(11), outgoing = true, status = Message.Status.SENT),
        )
        val groups = computeImageGroups(messages, inFlightIds = setOf(3L))
        assertThat(groups.keys).containsExactly(1L, 2L)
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

    @Test
    fun `leader caption is not blanked during the spill and grows with progress`() {
        // Caption height transfer (Kristin 2026-12-07 group SMS
        // flash): the leader caption grows into place with the
        // spill progress as the departing captions shrink, so
        // nothing pops back at full height when the progress
        // clears and shoves the group up for a frame.
        val leader = msg(1, at(10), body = "All ready!")
        val member = msg(2, at(10), body = "All ready!")
        val group = computeImageGroups(listOf(leader, member)).getValue(1L)
        assertThat(imageGroupBubbleMessage(leader, group).body).isEqualTo("All ready!")
        // The consecutive duplicate (carrier split) stays blank.
        assertThat(imageGroupBubbleMessage(member, group).body).isEmpty()
        val progress = mutableStateOf(0.4f)
        assertThat(imageGroupCaptionExpandFraction(progress, group, leader)).isEqualTo(0.4f)
        assertThat(imageGroupCaptionExpandFraction(progress, group, member)).isNull()
        assertThat(imageGroupCaptionExpandFraction(null, group, leader)).isNull()
        // A captionless leader has no caption slot to grow.
        val bareLeader = msg(3, at(10))
        val bareGroup = computeImageGroups(listOf(bareLeader, msg(4, at(10)))).getValue(3L)
        assertThat(imageGroupCaptionExpandFraction(progress, bareGroup, bareLeader)).isNull()
    }

    @Test
    fun `encrypted stack attachment is per attachment not per stack`() {
        // Kristin 2026-12-28: grouped partner photos, top image
        // blank. A stack mixing an encrypted single-file photo
        // with a plain (or reassembled HD) photo must still
        // decrypt the encrypted member — the old all-or-nothing
        // gate gave the whole stack no overrides and the
        // encrypted front loaded its ciphertext URI.
        val encryptedPart = attachment(
            10,
            1,
            mimeType = "image/jpeg",
            fileName = "relay-media-0123456789abcdef.bin",
        )
        val encryptedMember = msg(
            1,
            at(10),
            attachments = listOf(encryptedPart),
            encrypted = true,
        )
        val plainPart = attachment(20, 2)
        val plainMember = msg(2, at(10), attachments = listOf(plainPart))
        assertThat(isEncryptedStackAttachment(encryptedMember, encryptedPart)).isTrue()
        assertThat(isEncryptedStackAttachment(plainMember, plainPart)).isFalse()
        // A reassembled HD member is encrypted at message level
        // but its effective file is plaintext: no decrypt.
        val hdPart = attachment(30, 3, fileName = "0123456789abcdef0123456789abcdef.jpg")
        val hdMember = msg(3, at(10), attachments = listOf(hdPart), encrypted = true)
        assertThat(isEncryptedStackAttachment(hdMember, hdPart)).isFalse()
        // Outgoing encrypted media renders from the plaintext
        // original, never through the decrypt seam.
        val outgoing = msg(
            4,
            at(10),
            outgoing = true,
            attachments = listOf(encryptedPart.copy(id = 40, messageId = 4)),
            encrypted = true,
        )
        assertThat(
            isEncryptedStackAttachment(outgoing, outgoing.attachments.single()),
        ).isFalse()
    }

    @Test
    fun `expanded stack members each show their own timestamp`() {
        // Kristin 2026-12-28: tapping a grouped pair open showed
        // a timestamp on only one photo — the one-per-run rule
        // suppressed the earlier member's. Expanded, every
        // member shows its time; collapsed keeps the single
        // stack timestamp judged from the last photo.
        val first = msg(1, at(10))
        val second = msg(2, at(10) + 30_000)
        assertThat(imageGroupMemberShowTimestamp(true, first, second)).isTrue()
        assertThat(imageGroupMemberShowTimestamp(true, second, null)).isTrue()
        // A photo followed by a photo keeps its own time
        // (2026-12-30); collapsed members render nothing, so
        // this only matters for an unstacked pair.
        assertThat(imageGroupMemberShowTimestamp(false, first, second)).isTrue()
        assertThat(imageGroupMemberShowTimestamp(false, second, null)).isTrue()
        val group = computeImageGroups(listOf(first, second)).getValue(1L)
        assertThat(imageGroupShowTimestamp(group, null)).isTrue()
        // A same-sender text right after the stack takes the
        // collapsed timestamp; the stack pill shows none.
        val after = text(3, at(10) + 40_000)
        assertThat(imageGroupShowTimestamp(group, after)).isFalse()
        // Kristin 2026-12-30: a same-sender PHOTO right after
        // the stack does not take its time — the stack keeps
        // its last photo's date, and an unstacked photo
        // followed by a photo keeps its own too.
        val photoAfter = msg(4, at(10) + 40_000)
        assertThat(imageGroupShowTimestamp(group, photoAfter)).isTrue()
        assertThat(imageGroupMemberShowTimestamp(false, first, photoAfter)).isTrue()
    }

    @Test
    fun `an unclassified sticker candidate never groups with a photo`() {
        // Kristin 2026-12-28: a coast photo grouped with a
        // transparent cat sticker as "2 Photos" on the partner
        // phone. The sticker's old media key carried no sticker
        // flag, so its effective form was a dimension-less
        // relay-media PNG — an unclassified candidate, which
        // must stay out of stacks until probed.
        val photo = msg(1, at(10))
        val sticker = msg(
            2,
            at(10) + 30_000,
            encrypted = true,
            attachments = listOf(
                attachment(
                    20,
                    2,
                    mimeType = "image/png",
                    fileName = "relay-media-0123456789abcdef.png",
                ),
            ),
        )
        assertThat(isUnclassifiedStickerCandidate(sticker)).isTrue()
        assertThat(computeImageGroups(listOf(photo, sticker))).isEmpty()
        // Probed sticker-shaped (non-square, both sides within
        // the 512 canvas): still no group, ever.
        val probedSticker = sticker.copy(
            attachments = listOf(
                sticker.attachments.single().copy(width = 512, height = 384),
            ),
        )
        assertThat(computeImageGroups(listOf(photo, probedSticker))).isEmpty()
        // Probed larger than the sticker canvas: a real PNG
        // photo, and it groups like any photo.
        val probedPhoto = sticker.copy(
            attachments = listOf(
                sticker.attachments.single().copy(width = 1080, height = 1350),
            ),
        )
        val groups = computeImageGroups(listOf(photo, probedPhoto))
        assertThat(groups.getValue(1L).imageCount).isEqualTo(2)
    }

    @Test
    fun `two consecutive photos group and a candidate between breaks the run`() {
        val first = msg(1, at(10))
        val second = msg(2, at(10) + 30_000)
        assertThat(
            computeImageGroups(listOf(first, second)).getValue(1L).imageCount,
        ).isEqualTo(2)
        // A plain incoming dimension-less WebP (generated name,
        // no marker) is a candidate too, and it breaks adjacency
        // instead of being skipped over.
        val candidate = msg(
            3,
            at(10) + 40_000,
            attachments = listOf(
                attachment(
                    30,
                    3,
                    mimeType = "image/webp",
                    fileName = "in-1234-abcd.webp",
                ),
            ),
        )
        val third = msg(4, at(10) + 50_000)
        val groups = computeImageGroups(listOf(first, second, candidate, third))
        assertThat(groups.keys).containsExactly(1L, 2L)
        // The candidate beside stackable neighbours is a probe
        // target; a lone candidate is not.
        assertThat(
            stickerCandidateProbeTargets(
                listOf(first, second, candidate, third),
            ).map { it.id },
        ).containsExactly(3L)
        assertThat(stickerCandidateProbeTargets(listOf(candidate))).isEmpty()
        // A captioned PNG is a photo with a caption, never a
        // candidate; outgoing dimension-less PNGs are ours and
        // group as before.
        val captioned = candidate.copy(body = "look at this")
        assertThat(isUnclassifiedStickerCandidate(captioned)).isFalse()
        val outgoing = msg(
            5,
            at(10),
            outgoing = true,
            attachments = listOf(
                attachment(50, 5, mimeType = "image/png", fileName = "shot.png"),
            ),
        )
        assertThat(isUnclassifiedStickerCandidate(outgoing)).isFalse()
        // A chunked HD leader is a known photo despite candidate
        // metadata and still stacks.
        val hdLeader = candidate.copy(id = 6)
        val hdGroups = computeImageGroups(
            listOf(first, hdLeader),
            knownPhotoIds = setOf(6L),
        )
        assertThat(hdGroups.getValue(1L).imageCount).isEqualTo(2)
    }

    @Test
    fun `plain group opaque sticker-sized cards from one sender stack`() {
        // Kristin 2026-12-28, tester screenshot: plain SMS
        // group, Maria sent two bunny greeting cards
        // back-to-back and they rendered as two separate full
        // images. The MMS parts are PNGs downscaled inside the
        // 512px sticker canvas with stored dimensions, so the
        // shape-only rule read them as stickers. Probed fully
        // opaque, they are photos and stack like any
        // consecutive same-sender images.
        fun card(id: Long, date: Long, address: String = "+33612345678") = msg(
            id,
            date,
            address = address,
            attachments = listOf(
                attachment(
                    id * 10,
                    id,
                    mimeType = "image/png",
                    fileName = "in-$id.png",
                    width = 426,
                    height = 512,
                    hasTransparency = false,
                ),
            ),
        )
        val first = card(1, at(20))
        val second = card(2, at(20) + 30_000)
        assertThat(isUnclassifiedStickerCandidate(first)).isFalse()
        val groups = computeImageGroups(listOf(first, second))
        assertThat(groups.keys).containsExactly(1L, 2L)
        assertThat(groups.getValue(1L).imageCount).isEqualTo(2)
        // A different group member's card between them breaks
        // the run: two people's photos never stack together.
        val other = card(3, at(20) + 40_000, address = "+33687654321")
        assertThat(computeImageGroups(listOf(first, other))).isEmpty()
        val interleaved = computeImageGroups(listOf(first, other, second))
        assertThat(interleaved).isEmpty()
        // Captioned card, then a later card: separate sends,
        // separate topics — never one stack (Kristin
        // 2026-12-06), opacity verdict or not.
        val captioned = card(4, at(20)).copy(body = "sleep well")
        assertThat(computeImageGroups(listOf(captioned, second))).isEmpty()
        assertThat(computeImageGroups(listOf(first, captioned))).isEmpty()
    }

    @Test
    fun `unprobed or transparent sticker-sized images never stack`() {
        // The same card shape before the transparency probe
        // lands: a candidate, out of stacks until verdicted —
        // and both neighbours are probe targets, so the pair
        // classifies (then stacks, above) instead of never.
        fun shaped(id: Long, date: Long, verdict: Boolean?) = msg(
            id,
            date,
            attachments = listOf(
                attachment(
                    id * 10,
                    id,
                    mimeType = "image/png",
                    fileName = "in-$id.png",
                    width = 512,
                    height = 512,
                    hasTransparency = verdict,
                ),
            ),
        )
        val unprobedFirst = shaped(1, at(20), verdict = null)
        val unprobedSecond = shaped(2, at(20) + 30_000, verdict = null)
        assertThat(isUnclassifiedStickerCandidate(unprobedFirst)).isTrue()
        assertThat(
            computeImageGroups(listOf(unprobedFirst, unprobedSecond)),
        ).isEmpty()
        assertThat(
            stickerCandidateProbeTargets(
                listOf(unprobedFirst, unprobedSecond),
            ).map { it.id },
        ).containsExactly(1L, 2L)
        // Verdicted transparent: a real sticker, never a stack
        // member and no longer a probe target.
        val stickerFirst = shaped(3, at(20), verdict = true)
        val stickerSecond = shaped(4, at(20) + 30_000, verdict = true)
        assertThat(isUnclassifiedStickerCandidate(stickerFirst)).isFalse()
        assertThat(
            computeImageGroups(listOf(stickerFirst, stickerSecond)),
        ).isEmpty()
        assertThat(
            stickerCandidateProbeTargets(listOf(stickerFirst, stickerSecond)),
        ).isEmpty()
        // A captioned sticker-shaped multi-photo message is a
        // photo send and stacks on its own, caption riding it.
        val captionedMulti = msg(
            5,
            at(20),
            body = "both bunnies",
            attachments = listOf(
                attachment(
                    50,
                    5,
                    mimeType = "image/png",
                    fileName = "in-5a.png",
                    width = 426,
                    height = 512,
                ),
                attachment(
                    51,
                    5,
                    mimeType = "image/png",
                    fileName = "in-5b.png",
                    width = 512,
                    height = 512,
                ),
            ),
        )
        assertThat(
            computeImageGroups(listOf(captionedMulti)).getValue(5L).imageCount,
        ).isEqualTo(2)
    }
}
