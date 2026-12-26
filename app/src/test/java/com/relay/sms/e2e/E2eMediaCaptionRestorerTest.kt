/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.AttachmentEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 71 — the key-arrival body restore: a decrypted caption
 * lands in the empty body of the MMS whose relay-media part the
 * key belongs to, and only there.
 *
 * The key store is real (over the fake DAO, like the receive
 * tests); the resolver and the DAOs are mocks, so the tests hold
 * the restore logic, not the crypto or Room.
 *
 * Every test ends with a void assertion — JUnit silently skips a
 * `@Test` whose `runTest` body returns a value.
 */
class E2eMediaCaptionRestorerTest {

    private companion object {
        const val FILE_ID = "0123456789abcdef"
        const val OTHER_FILE_ID = "fedcba9876543210"
        const val MSG_ID = 42L
        const val CONV_ID = 7L
        const val BOB = "+33612345678"
        const val NOW = 1_800_000_000_000L
        const val CAPTION = "beach day"
    }

    private val mediaKeyDao = FakeE2eMediaKeyDao()
    private val mediaKeys = E2eMediaKeyStore(mediaKeyDao)
    private val resolver = mockk<E2eMediaResolver>()
    private val attachmentDao = mockk<AttachmentDao>()
    private val messageDao = mockk<MessageDao>()
    private val mirror = mockk<ConversationMirror>()

    private val restorer = E2eMediaCaptionRestorer(mediaKeys, resolver, attachmentDao, messageDao, mirror)

    private fun key(
        fileId: String,
        captionB64: String? = "cap-envelope",
        mime: String = "image/jpeg",
        fileName: String = "photo.jpg",
    ) = E2eMediaKeyMessage.MediaKey(
        id = fileId,
        key = ByteArray(32) { it.toByte() },
        mime = mime,
        sizeBytes = 100L,
        sha256Hex = "ab".repeat(32),
        fileName = fileName,
        captionB64 = captionB64,
    )

    private fun message(body: String = "", read: Boolean = false) = MessageEntity(
        id = MSG_ID,
        conversationId = CONV_ID,
        telephonyUri = null,
        address = BOB,
        body = body,
        type = MessageType.MMS,
        direction = MessageDirection.INCOMING,
        date = NOW,
        dateSent = NOW,
        read = read,
        encrypted = true,
    )

    private fun attachment(messageId: Long, fileName: String) = AttachmentEntity(
        messageId = messageId,
        mimeType = "application/octet-stream",
        fileName = fileName,
        sizeBytes = 100L,
        localUri = "/tmp/$fileName",
    )

    private suspend fun storeKey(fileId: String, captionB64: String? = "cap-envelope") {
        assertThat(mediaKeys.store(key(fileId, captionB64), NOW)).isTrue()
    }

    @Test
    fun `restoreForFileId restores the caption into an empty-bodied message`() = runTest {
        storeKey(FILE_ID)
        every { resolver.decryptCaption(any()) } returns CAPTION
        coEvery { attachmentDao.findByFileName("relay-media-$FILE_ID.bin") } returns
            attachment(MSG_ID, "relay-media-$FILE_ID.bin")
        coEvery { messageDao.findById(MSG_ID) } returns message()
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns
            listOf(attachment(MSG_ID, "relay-media-$FILE_ID.bin"))
        coEvery { mirror.restoreEncryptedCaption(MSG_ID, CAPTION) } returns true

        val restored = restorer.restoreForFileId(FILE_ID)

        assertThat(restored).isEqualTo(
            E2eMediaCaptionRestorer.RestoredCaption(
                messageId = MSG_ID,
                conversationId = CONV_ID,
                address = BOB,
                caption = CAPTION,
                wasUnread = true,
            ),
        )
        coVerify(exactly = 1) { mirror.restoreEncryptedCaption(MSG_ID, CAPTION) }
    }

    @Test
    fun `restoreForFileId does nothing when no key has arrived`() = runTest {
        coEvery { attachmentDao.findByFileName("relay-media-$FILE_ID.bin") } returns
            attachment(MSG_ID, "relay-media-$FILE_ID.bin")
        coEvery { messageDao.findById(MSG_ID) } returns message()
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns
            listOf(attachment(MSG_ID, "relay-media-$FILE_ID.bin"))

        assertThat(restorer.restoreForFileId(FILE_ID)).isNull()
        coVerify(exactly = 0) { mirror.restoreEncryptedCaption(any(), any()) }
    }

    @Test
    fun `restoreForFileId does nothing when the part has no message yet`() = runTest {
        storeKey(FILE_ID)
        coEvery { attachmentDao.findByFileName("relay-media-$FILE_ID.bin") } returns null

        assertThat(restorer.restoreForFileId(FILE_ID)).isNull()
        coVerify(exactly = 0) { messageDao.findById(any()) }
        coVerify(exactly = 0) { mirror.restoreEncryptedCaption(any(), any()) }
    }

    @Test
    fun `restoreForFileId restores the preview label when the key carries no caption`() =
        runTest {
            storeKey(FILE_ID, captionB64 = null)
            every { resolver.decryptCaption(any()) } returns null
            coEvery { attachmentDao.findByFileName("relay-media-$FILE_ID.bin") } returns
                attachment(MSG_ID, "relay-media-$FILE_ID.bin")
            coEvery { messageDao.findById(MSG_ID) } returns message()
            coEvery { attachmentDao.findForMessage(MSG_ID) } returns
                listOf(attachment(MSG_ID, "relay-media-$FILE_ID.bin"))
            coEvery {
                mirror.restoreEncryptedPreviewLabel(MSG_ID, "🖼️ photo.jpg")
            } returns true

            val restored = restorer.restoreForFileId(FILE_ID)

            assertThat(restored?.caption).isEqualTo("🖼️ photo.jpg")
            coVerify(exactly = 0) { mirror.restoreEncryptedCaption(any(), any()) }
            coVerify(exactly = 1) {
                mirror.restoreEncryptedPreviewLabel(MSG_ID, "🖼️ photo.jpg")
            }
        }

    /**
     * Kristin 2026-12-05 — a received encrypted GIF previewed
     * as a bare paperclip while the sender's preview showed
     * the image icon and file name. The key's original
     * mime/name now drive the receiver's preview label too.
     */
    @Test
    fun `restoreForMessage labels a received gif like the sender preview`() = runTest {
        assertThat(
            mediaKeys.store(
                key(
                    FILE_ID,
                    captionB64 = null,
                    mime = "image/gif",
                    fileName = "hanukkah.gif",
                ),
                NOW,
            ),
        ).isTrue()
        every { resolver.decryptCaption(any()) } returns null
        coEvery { messageDao.findById(MSG_ID) } returns message()
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns
            listOf(attachment(MSG_ID, "relay-media-$FILE_ID.bin"))
        coEvery {
            mirror.restoreEncryptedPreviewLabel(MSG_ID, "🖼️ GIF")
        } returns true

        val restored = restorer.restoreForMessage(MSG_ID)

        assertThat(restored?.caption).isEqualTo("🖼️ GIF")
        coVerify(exactly = 1) {
            mirror.restoreEncryptedPreviewLabel(MSG_ID, "🖼️ GIF")
        }
    }

    @Test
    fun `encrypted preview label matches sender shapes`() {
        assertThat(encryptedMediaPreviewLabel("x.gif", "image/gif"))
            .isEqualTo("🖼️ GIF")
        assertThat(encryptedMediaPreviewLabel("clip.mp4", "video/mp4"))
            .isEqualTo("🎞️ clip.mp4")
        assertThat(encryptedMediaPreviewLabel(null, "image/png"))
            .isEqualTo("🖼️ Photo")
        assertThat(encryptedMediaPreviewLabel("doc.pdf", "application/pdf"))
            .isEqualTo("📎 doc.pdf")
        // Generated relay-media names never show verbatim.
        assertThat(
            encryptedMediaPreviewLabel(
                "relay-media-37686d71473ca48c.png",
                "image/png",
            ),
        ).isEqualTo("🖼️ Photo")
    }

    @Test
    fun `restoreForMessage leaves a plain caption alone`() = runTest {
        coEvery { messageDao.findById(MSG_ID) } returns message(body = "plain caption")
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns emptyList()

        assertThat(restorer.restoreForMessage(MSG_ID)).isNull()
        // The media-delete stamp still checks attachments for a
        // stable UUID, whatever the caption state; it must not
        // restore over the plain caption.
        coVerify(exactly = 1) { attachmentDao.findForMessage(MSG_ID) }
        coVerify(exactly = 0) { mirror.restoreEncryptedCaption(any(), any()) }
    }

    @Test
    fun `restoreForMessage returns null when the message is gone`() = runTest {
        coEvery { messageDao.findById(MSG_ID) } returns null

        assertThat(restorer.restoreForMessage(MSG_ID)).isNull()
        coVerify(exactly = 0) { mirror.restoreEncryptedCaption(any(), any()) }
    }

    @Test
    fun `restoreForMessage returns null when no attachment is relay-media`() = runTest {
        coEvery { messageDao.findById(MSG_ID) } returns message()
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns
            listOf(attachment(MSG_ID, "photo.jpg"))

        assertThat(restorer.restoreForMessage(MSG_ID)).isNull()
        coVerify(exactly = 0) { mirror.restoreEncryptedCaption(any(), any()) }
    }

    @Test
    fun `restoreForMessage tries each relay-media attachment in order`() = runTest {
        storeKey(OTHER_FILE_ID)
        every { resolver.decryptCaption(any()) } returns CAPTION
        coEvery { messageDao.findById(MSG_ID) } returns message()
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns listOf(
            attachment(MSG_ID, "relay-media-$FILE_ID.bin"),
            attachment(MSG_ID, "relay-media-$OTHER_FILE_ID.bin"),
        )
        coEvery { mirror.restoreEncryptedCaption(MSG_ID, CAPTION) } returns true

        val restored = restorer.restoreForMessage(MSG_ID)

        assertThat(restored?.caption).isEqualTo(CAPTION)
        coVerify(exactly = 1) { mirror.restoreEncryptedCaption(MSG_ID, CAPTION) }
    }

    @Test
    fun `restoreForMessage reports a read message as read`() = runTest {
        storeKey(FILE_ID)
        every { resolver.decryptCaption(any()) } returns CAPTION
        coEvery { messageDao.findById(MSG_ID) } returns message(read = true)
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns
            listOf(attachment(MSG_ID, "relay-media-$FILE_ID.bin"))
        coEvery { mirror.restoreEncryptedCaption(MSG_ID, CAPTION) } returns true

        val restored = restorer.restoreForMessage(MSG_ID)

        assertThat(restored?.wasUnread).isFalse()
    }

    @Test
    fun `restoreForMessage returns null when the mirror reports no restore`() = runTest {
        storeKey(FILE_ID)
        every { resolver.decryptCaption(any()) } returns CAPTION
        coEvery { messageDao.findById(MSG_ID) } returns message()
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns
            listOf(attachment(MSG_ID, "relay-media-$FILE_ID.bin"))
        coEvery { mirror.restoreEncryptedCaption(MSG_ID, CAPTION) } returns false

        assertThat(restorer.restoreForMessage(MSG_ID)).isNull()
    }

    @Test
    fun `restoreForMessage skips a blank decrypted caption`() = runTest {
        storeKey(FILE_ID)
        every { resolver.decryptCaption(any()) } returns "   "
        coEvery { messageDao.findById(MSG_ID) } returns message()
        coEvery { attachmentDao.findForMessage(MSG_ID) } returns
            listOf(attachment(MSG_ID, "relay-media-$FILE_ID.bin"))
        coEvery {
            mirror.restoreEncryptedPreviewLabel(MSG_ID, "🖼️ photo.jpg")
        } returns true

        // The blank caption never lands in the body; the
        // preview label stands in instead.
        assertThat(restorer.restoreForMessage(MSG_ID)?.caption)
            .isEqualTo("🖼️ photo.jpg")
        coVerify(exactly = 0) { mirror.restoreEncryptedCaption(any(), any()) }
    }
}
