/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.result.runCatchingCancellable
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.stickers.gifPreviewLabel
import com.relay.sms.data.stickers.parseChunkTransfer
import com.relay.sms.data.stickers.stickerPreviewLabel
import com.relay.sms.domain.mms.chunkedTransferMessageId
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 71 — the key-arrival body restore for encrypted-media
 * captions.
 *
 * The thread already shows a captioned encrypted MMS the moment
 * its key lands ([E2eMediaResolver.effectiveCaption] reads the
 * key live), but the conversation list and the notification do
 * not: the list reads the stored `lastMessagePreview` and the
 * notification was posted once, at arrival, with the media
 * label — both frozen from when the MMS arrived with an empty
 * body (the sender omits the plain text part on encrypted
 * dispatch). This restorer closes that gap by writing the
 * decrypted caption into the message body once the key exists,
 * so the list preview, search, sync and the notification all
 * read the same text the bubble already shows.
 *
 * Two arrival orders, one restorer:
 * - **MMS first, key second** — the key-arrival hook
 *   ([E2eReceiveManager], 1:1 `MEDIA_KEY` and group
 *   `GROUP_MEDIA_KEY`) calls [restoreForFileId]: the part is
 *   already stored, the caption decrypts now, the body and
 *   preview are restored, and the caller re-posts the
 *   notification with the caption when the message is still
 *   unread.
 * - **Key first, MMS second** — the sender sends key messages
 *   BEFORE dispatching the MMS, so this is the common order:
 *   the key-arrival hook finds no message yet and does
 *   nothing, and the MMS-ingest hook
 *   ([com.relay.sms.system.receiver.TraitementMmsRecu]) calls
 *   [restoreForMessage] right after the write, before the
 *   notification goes out — the body and preview are restored
 *   and the notification carries the caption from the start.
 *
 * Guards (all best-effort — a failure here must never break
 * the receive path; the thread still shows the caption live):
 * - Only an empty-bodied message is restored: a non-blank body
 *   is a plain caption from an old sender, already stored.
 * - Only the first relay-media attachment's key that decrypts
 *   a caption wins (only the first file's key message carries
 *   one — see [E2eMediaKeyMessage]).
 * - The write itself ([ConversationMirror
 *   .restoreEncryptedCaption]) is idempotent and guarded by
 *   the mirror's newest-wins preview rule, so a late key never
 *   overwrites a newer message's preview, and a second arrival
 *   for the same file is a no-op.
 */
@Singleton
class E2eMediaCaptionRestorer @Inject constructor(
    private val mediaKeys: E2eMediaKeyStore,
    private val resolver: E2eMediaResolver,
    private val attachmentDao: AttachmentDao,
    private val messageDao: MessageDao,
    private val mirror: ConversationMirror,
    // Media delete — applies a pending delete the moment the
    // row gains its UUID. Lazy + nullable default: hand-built
    // tests keep compiling, Hilt provides the real applier.
    private val mutationApplier: dagger.Lazy<E2eMessageMutationApplier>? = null,
) {

    /** A restored caption, with what the caller needs to re-notify. */
    data class RestoredCaption(
        /** The Room id of the message whose body was restored. */
        val messageId: Long,
        /** The conversation the message belongs to. */
        val conversationId: Long,
        /** The sender's address, for the notification. */
        val address: String,
        /** The decrypted caption, now stored as the body. */
        val caption: String,
        /** False when the user already read the message. */
        val wasUnread: Boolean,
    )

    /** Stores an HD leader key's tiny preview (see resolver). */
    fun storeChunkThumbnail(key: E2eMediaKeyMessage.MediaKey) {
        resolver.storeChunkThumbnail(key)
    }

    /**
     * Restores the caption for the message carrying the
     * ciphertext part named for [fileId]
     * (`relay-media-<fileId>.bin`). Null when no key has
     * arrived, the key carries no caption, the part has no
     * message yet (key-first order — the ingest hook retries
     * later), or the message needs no restore.
     */
    suspend fun restoreForFileId(fileId: String): RestoredCaption? {
        val attachment = bestEffort {
            attachmentDao.findByFileName(RelayMediaFilename.fileNameFor(fileId))
        } ?: return null
        return restoreForMessage(attachment.messageId)
    }

    /**
     * The key-arrival notification payload for the message
     * carrying [fileId]'s part, whether or not a caption was
     * restored: an encrypted part that arrived before its key
     * was notification-suppressed at MMS ingest (it might have
     * been an HD chunk), so the key landing is what posts the
     * one notification — caption when there is one, else the
     * chunk/media label. Null when the part or key is absent
     * (key-first order: the MMS ingest notifies as before).
     */
    suspend fun noticeForFileId(fileId: String): RestoredCaption? {
        val attachment = bestEffort {
            attachmentDao.findByFileName(RelayMediaFilename.fileNameFor(fileId))
        }
        // Media delete: stamp + pending delete first — a
        // deleted row posts no notification.
        if (attachment == null ||
            stampAndApplyPendingDelete(attachment.messageId)
        ) {
            return null
        }
        val message = bestEffort { messageDao.findById(attachment.messageId) }
        val key = bestEffort { mediaKeys.get(fileId) }
        if (message == null || key == null) return null
        val body = captionForFileId(fileId)
            ?: message.body.takeIf { it.isNotBlank() }
            ?: encryptedMediaPreviewLabel(key.fileName, key.mime)
        return RestoredCaption(
            messageId = message.id,
            conversationId = message.conversationId,
            address = message.address,
            caption = body,
            wasUnread = !message.read,
        )
    }

    /**
     * Restores the caption for one message, from the first of
     * its relay-media attachments whose key decrypts one. Null
     * when the message is gone, already has a body, has no
     * relay-media attachment or no caption yet, or the mirror
     * reports nothing was written.
     */
    suspend fun restoreForMessage(messageId: Long): RestoredCaption? {
        // Media delete: stamp the stable UUID from the key and
        // apply any pending delete before anything notifies,
        // whatever the caption state.
        val deleted = stampAndApplyPendingDelete(messageId)
        val message = bestEffort { messageDao.findById(messageId) }
            ?.takeIf { it.body.isBlank() }
        if (deleted || message == null) return null
        // No caption: still fix the list preview from the key's
        // original chunk name, so a received sticker previews
        // as a sticker — not the ciphertext part's paperclip
        // (the sender side already does).
        val caption = captionForMessage(messageId)
        val text = caption ?: previewLabelForMessage(messageId) ?: return null
        val restored = bestEffort {
            if (caption != null) {
                mirror.restoreEncryptedCaption(messageId, text)
            } else {
                mirror.restoreEncryptedPreviewLabel(messageId, text)
            }
        } ?: false
        return if (restored) {
            RestoredCaption(
                messageId = messageId,
                conversationId = message.conversationId,
                address = message.address,
                caption = text,
                wasUnread = !message.read,
            )
        } else {
            null
        }
    }

    /**
     * Media delete-for-everyone — stamps the stable UUID a
     * media key carried (`mid`) onto the MMS row when key and
     * part have met, then applies a pending delete stored for
     * it. True when the row was deleted. Best-effort like the
     * rest of this class: a failure leaves the row unidentified
     * (not deletable) rather than breaking the receive path.
     */
    private suspend fun stampAndApplyPendingDelete(messageId: Long): Boolean {
        val row = bestEffort { messageDao.findById(messageId) } ?: return false
        if (row.e2eMessageId == null) {
            val attachments = bestEffort { attachmentDao.findForMessage(messageId) }.orEmpty()
            val stamped = attachments.firstNotNullOfOrNull { attachment ->
                val fileId = RelayMediaFilename.parse(attachment.fileName)
                val key = fileId?.let { bestEffort { mediaKeys.get(it) } }
                // A key sent before the sender stamped `mid`
                // (media-delete declaration still in flight)
                // still names its chunk wire name — the shared
                // UUID derives from the transfer id, matching
                // the sender's heal, so the delete can land.
                key?.messageId ?: chunkedTransferMessageId(key?.fileName)
            }
            if (stamped != null) {
                bestEffort { messageDao.setE2eMessageId(messageId, stamped) }
            }
        }
        val applier = mutationApplier?.let { runCatching { it.get() }.getOrNull() }
            ?: return false
        return bestEffort { applier.applyPendingDeleteForRow(messageId) } ?: false
    }

    /**
     * The first decrypted caption among the message's
     * relay-media attachments, in attachment order. Null when
     * none carries a key with a decryptable caption.
     */
    private suspend fun captionForMessage(messageId: Long): String? {
        val attachments = bestEffort { attachmentDao.findForMessage(messageId) }.orEmpty()
        for (attachment in attachments) {
            val fileId = RelayMediaFilename.parse(attachment.fileName) ?: continue
            val caption = captionForFileId(fileId)
            if (caption != null) return caption
        }
        return null
    }

    /**
     * Preview label from the first key that has arrived, or
     * null. The stored part is octet-stream under a
     * relay-media name, so without the key's original
     * mime/name the list preview stayed a bare paperclip —
     * while the sender's preview showed the image icon and
     * file name (Kristin 2026-12-05, a received GIF).
     */
    private suspend fun previewLabelForMessage(messageId: Long): String? {
        val attachments = bestEffort { attachmentDao.findForMessage(messageId) }.orEmpty()
        for (attachment in attachments) {
            val fileId = RelayMediaFilename.parse(attachment.fileName)
            if (fileId != null) {
                val key = bestEffort { mediaKeys.get(fileId) }
                if (key != null) {
                    return encryptedMediaPreviewLabel(key.fileName, key.mime)
                }
            }
        }
        return null
    }

    /** The decrypted caption on one file's key, or null. */
    private suspend fun captionForFileId(fileId: String): String? {
        val key = bestEffort { mediaKeys.get(fileId) } ?: return null
        return bestEffort { resolver.decryptCaption(key) }?.takeIf { it.isNotBlank() }
    }

    /**
     * Best-effort read/write: a DAO failure (or a resolver
     * failure) is a missed restore, not a receive-path failure
     * — the caption still shows live in the thread. Never
     * swallows cancellation.
     */
    private suspend fun <T> bestEffort(block: suspend () -> T): T? =
        runCatchingCancellable { block() }
            .onFailure { Timber.w(it, "E2E media: caption restore read failed") }
            .getOrNull()
}

/**
 * The conversation-list / notification label for an encrypted
 * media part, from its key's original file name and MIME type
 * — the same emoji + file-name shape the sender's preview
 * carries (`ConversationMirror.mediaPreviewLabel`), so both
 * sides read alike. Stickers and chunk transfers keep their
 * own labels.
 */
internal fun encryptedMediaPreviewLabel(fileName: String?, mime: String): String {
    // A generated relay-media name (synthesized by the binary
    // key decode, or an older sender's part name) is never a
    // label: Kristin saw "🖼️ relay-media-<hash>.png" in a
    // sticker notification (2026-12-26). The kind word stands
    // in; sticker identity now rides the key's sticker flag.
    val displayName = fileName?.takeUnless {
        it.startsWith("relay-media-", ignoreCase = true)
    }
    return stickerPreviewLabel(fileName, mime)
        ?: gifPreviewLabel(fileName, mime)
        ?: parseChunkTransfer(fileName)?.label
        ?: when {
            mime.startsWith("image/", ignoreCase = true) ->
                "🖼️ " + (displayName ?: "Photo")
            mime.startsWith("video/", ignoreCase = true) ->
                "🎞️ " + (displayName ?: "Video")
            mime.startsWith("audio/", ignoreCase = true) ->
                "🎤 " + (displayName ?: "Audio")
            mime.equals("text/x-vcard", ignoreCase = true) ||
                mime.equals("text/vcard", ignoreCase = true) ->
                "👤 " + (displayName ?: "Contact")
            else -> "📎 " + (displayName ?: "Attachment")
        }
}
