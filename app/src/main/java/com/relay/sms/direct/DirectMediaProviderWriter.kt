/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import android.content.Context
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.mms.MmsSystemWriteback
import com.relay.sms.domain.mms.MediaAttachmentSpec
import com.relay.sms.domain.mms.MmsAttachment
import com.relay.sms.domain.model.Attachment
import com.relay.sms.e2e.E2eMediaResolver
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The system-provider (`content://mms`) row for a
 * direct-carried media message, both directions.
 *
 * An MMS dispatch writes this row as a side effect
 * (sender outbox; group inbox) — a direct transfer has no
 * carrier PDU, so without this writer the message would
 * vanish from Android storage and from any other SMS app
 * the user switches to. The row follows the existing
 * readable-storage rule exactly:
 *
 * - plaintext-storage toggle ON and the conversation is
 *   not in the Vault: READABLE parts (original mime/name,
 *   decrypted on the receiving side) plus the caption.
 * - toggle OFF, not Vault: the CIPHERTEXT parts
 *   (`relay-media-<id>.bin`, octet-stream, no caption) —
 *   the same row an MMS dispatch would have left.
 * - Vault conversation: NO provider row, whatever the
 *   toggle says. A Vault lookup failure suppresses too:
 *   privacy fails closed.
 *
 * Best-effort throughout, like [MmsSystemWriteback] itself:
 * a refused provider insert never withholds the direct ack
 * or fails the send — the Room row is the durable copy,
 * and an MMS fallback would not produce a readable row on
 * the receiving side either. The provider row is linked
 * onto the Room row (`mms_system_id` + `telephony_uri`) so
 * the telephony import dedupes instead of importing a
 * plain duplicate.
 */
@Singleton
class DirectMediaProviderWriter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val messageDao: MessageDao,
    private val attachmentDao: AttachmentDao,
    private val writeback: MmsSystemWriteback,
    private val mediaResolver: E2eMediaResolver,
) {

    /** Which provider row a conversation gets. */
    internal enum class Mode { READABLE, CIPHERTEXT, NONE }

    internal suspend fun modeFor(conversationId: Long?): Mode {
        if (conversationId == null) return Mode.NONE
        val inVault = runCatching {
            messageDao.isConversationInVault(conversationId)
        }.getOrNull() ?: return Mode.NONE
        if (inVault) return Mode.NONE
        val readable = settings.hydratedOrNull()
            ?.encryption?.plaintextSystemStorage ?: false
        return if (readable) Mode.READABLE else Mode.CIPHERTEXT
    }

    /**
     * Sender side, after the peer acked: outbox row (flipped
     * to SENT) with the plaintext specs when readable, the
     * ciphertext parts when not, none in the Vault.
     */
    suspend fun writeOutgoing(
        localMessageId: Long,
        recipient: String,
        plaintext: List<MediaAttachmentSpec>,
        ciphertext: List<MmsAttachment>,
        caption: String?,
    ) {
        runCatching {
            val conversationId = messageDao.findById(localMessageId)?.conversationId
            val mode = modeFor(conversationId)
            if (mode == Mode.NONE) return
            val parts = when (mode) {
                Mode.READABLE -> plaintext.map { spec ->
                    MmsAttachment(spec.file, spec.mimeType, kindFor(spec.mimeType))
                }
                Mode.CIPHERTEXT -> ciphertext
                Mode.NONE -> return
            }
            if (parts.isEmpty() || parts.any { !it.file.isFile }) return
            val systemId = writeback.insertOutbox(
                recipients = listOf(recipient),
                attachments = parts,
                textBody = if (mode == Mode.READABLE) caption else null,
            ) ?: return
            writeback.markSent(systemId)
            link(localMessageId, systemId)
        }.onFailure { Timber.w(it, "Direct media: outgoing provider row failed") }
    }

    /**
     * Receiver side, after the durable Room insert: inbox
     * row with decrypted readable parts when allowed (the
     * key payload arrived in the BEGIN header, so the parts
     * decrypt now), ciphertext parts when not, none in the
     * Vault. A part that cannot decrypt (key missing or
     * verification failed) downgrades the whole row to
     * ciphertext rather than writing a partial readable row.
     */
    suspend fun writeIncoming(
        messageId: Long,
        sender: String,
        dateMs: Long,
    ) {
        var tempDir: File? = null
        try {
            val conversationId = messageDao.findById(messageId)?.conversationId
            val mode = modeFor(conversationId)
            if (mode == Mode.NONE) return
            val rows = attachmentDao.findForMessage(messageId)
            if (rows.isEmpty()) return
            val readable = if (mode == Mode.READABLE) {
                tempDir = File(
                    context.cacheDir,
                    "direct_media_provider/${UUID.randomUUID()}",
                ).apply { mkdirs() }
                readableParts(rows, tempDir)
            } else {
                null
            }
            val parts = readable?.first ?: rows.map { row ->
                MmsAttachment(
                    File(row.localUri),
                    row.mimeType,
                    kindFor(row.mimeType),
                )
            }
            if (parts.any { !it.file.isFile }) return
            val write = writeback.insertInbox(
                sender = sender,
                to = emptyList(),
                cc = emptyList(),
                threadRecipients = listOf(sender),
                attachments = parts,
                textBody = readable?.second,
                dateMs = dateMs,
            ) ?: return
            link(messageId, write.mmsId)
        } catch (t: Throwable) {
            Timber.w(t, "Direct media: incoming provider row failed")
        } finally {
            tempDir?.let { runCatching { it.deleteRecursively() } }
        }
    }

    /**
     * Decrypted provider parts + caption, or null when any
     * part cannot decrypt. Plaintext lives only in [dir]
     * for the duration of the provider insert (the caller
     * deletes it), never durably.
     */
    private suspend fun readableParts(
        rows: List<com.relay.sms.data.local.db.entity.AttachmentEntity>,
        dir: File,
    ): Pair<List<MmsAttachment>, String?>? {
        val parts = mutableListOf<MmsAttachment>()
        var caption: String? = null
        for ((index, row) in rows.withIndex()) {
            val attachment = Attachment(
                id = row.id,
                messageId = row.messageId,
                mimeType = row.mimeType,
                fileName = row.fileName,
                sizeBytes = row.sizeBytes,
                localUri = row.localUri,
                width = row.width,
                height = row.height,
                durationMs = row.durationMs,
            )
            val key = mediaResolver.keyFor(attachment) ?: return null
            if (caption == null) caption = mediaResolver.decryptCaption(key)
            val plaintext = when (val result = mediaResolver.decryptToMemory(attachment)) {
                is Outcome.Success -> result.value
                is Outcome.Failure -> return null
            }
            val name = safeName(key.fileName, index)
            val file = File(dir, name)
            try {
                file.writeBytes(plaintext)
            } finally {
                plaintext.fill(0)
            }
            parts += MmsAttachment(file, key.mime, kindFor(key.mime))
        }
        return parts to caption
    }

    private suspend fun link(messageId: Long, systemId: Long) {
        runCatching {
            messageDao.setMmsSystemId(messageId, systemId)
            messageDao.setTelephonyUri(messageId, "content://mms/$systemId")
        }.onFailure { Timber.w(it, "Direct media: provider link failed") }
    }

    private fun kindFor(mime: String): MmsAttachment.Kind = when {
        mime.startsWith("audio/", ignoreCase = true) -> MmsAttachment.Kind.AUDIO
        mime.startsWith("image/", ignoreCase = true) -> MmsAttachment.Kind.IMAGE
        mime.startsWith("video/", ignoreCase = true) -> MmsAttachment.Kind.VIDEO
        else -> MmsAttachment.Kind.OTHER
    }

    /** A provider-safe basename for the decrypted part. */
    private fun safeName(original: String?, index: Int): String {
        val base = original
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.filter { it.code in 32..126 && it !in "\"'<>|?*" }
            ?.trim()
            ?.take(80)
        return if (base.isNullOrBlank() || base == "." || base == "..") {
            "media-$index.bin"
        } else {
            "$index-$base"
        }
    }
}
