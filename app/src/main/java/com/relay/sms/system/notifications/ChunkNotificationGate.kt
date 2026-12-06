/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import android.content.Context
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.stickers.ChunkTransferRef
import com.relay.sms.data.stickers.parseChunkTransfer
import com.relay.sms.e2e.E2eMediaKeyStore
import com.relay.sms.system.scheduler.ChunkRecoveryWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One notification per chunked transfer, posted when it completes
 * (Kristin 2026-12-03: an HD video arrived as a ton of Android
 * notifications, one per chunk MMS, each with a paperclip).
 *
 * A chunk message's stored attachment name is the encrypted part
 * name (`relay-media-<id>.bin`); the chunk wire name — which
 * carries the transfer id, part index/total and media kind — is
 * the original file name on its media key (the sender sends key
 * messages before the MMS, so the key is usually already stored
 * when a chunk lands). On a linked tablet the synced row carries
 * the chunk name directly. Either way the effective name parses
 * through [parseChunkTransfer].
 *
 * Decisions: not a chunk (notify as before), a chunk of an
 * incomplete transfer (suppress), or the chunk that completes
 * the transfer (notify once, with the kind label — 🎞️ Video /
 * 🖼️ Photo / 🏷️ Sticker — never 📎). Completeness counts the
 * distinct part indices present in the conversation, so chunks
 * arriving out of order still complete exactly once, on whichever
 * part lands last. A chunk whose key has not arrived yet cannot
 * be recognised as a chunk — but its encrypted part name is
 * recognisable, so it suppresses too (Kristin 2026-12-04: HD
 * chunks landing before their keys each notified). The
 * key-arrival hook re-decides and posts the one notification
 * then: completion for a chunk transfer, the media label for a
 * plain encrypted photo/video.
 *
 * This gate is also where an incomplete transfer is first
 * known, so it kicks the background chunk-recovery check chain
 * ([ChunkRecoveryWorker.scheduleCheck]): five-minute checks
 * while the transfer stays incomplete, stopping when it
 * completes. The kick is deduped by unique-work KEEP, so a
 * burst of chunk arrivals queues at most one pending check.
 */
@Singleton
class ChunkNotificationGate @Inject constructor(
    private val attachmentDao: AttachmentDao,
    private val mediaKeys: E2eMediaKeyStore,
    // Nullable with a null default so hand-built tests keep
    // compiling; Hilt always provides the real context. Null =
    // no recovery kick (tests only).
    @ApplicationContext private val context: Context? = null,
) {

    sealed interface Decision {
        /** Not a chunk message — notify exactly as before. */
        data object NotChunk : Decision

        /** A chunk of a still-incomplete transfer — no notification. */
        data object Suppress : Decision

        /** The completing chunk — notify once with [label]. */
        data class Complete(val label: String) : Decision
    }

    suspend fun decisionForMessage(conversationId: Long, messageId: Long): Decision {
        val own = attachmentDao.findForMessage(messageId)
        val ownRefs = effectiveRefs(own.map { it.fileName })
        val ref = ownRefs.firstOrNull()
        if (ref == null) {
            // Encrypted part, key not yet arrived: it may be a
            // chunk — suppress now, the key-arrival hook posts
            // the one notification when it can tell.
            val pendingFileIds = own
                .filter {
                    RelayMediaFilename.isEncryptedPart(it.mimeType, it.fileName)
                }
                .mapNotNull { RelayMediaFilename.parse(it.fileName) }
            if (pendingFileIds.isNotEmpty()) {
                val known = mediaKeys.namesFor(pendingFileIds.distinct())
                if (pendingFileIds.any { it !in known }) {
                    // May be a chunk whose key is still in flight:
                    // kick the recovery checks; if it turns out to
                    // be a plain photo, the first check finds no
                    // incomplete transfer and the chain stops.
                    kickRecoveryCheck()
                    return Decision.Suppress
                }
            }
            return Decision.NotChunk
        }
        val conversation = attachmentDao.findForConversation(conversationId)
        // A re-sent chunk whose index another message already
        // carries never re-notifies (Kristin 2026-12-05, desktop
        // per-chunk "file" popups — same rule here): the original
        // chunk completes, or already completed, the transfer.
        // The key-arrival re-decision is unaffected — there this
        // message is the only carrier of its index.
        val duplicate = effectiveRefs(
            conversation.filter { it.messageId != messageId }.map { it.fileName },
        ).any {
            it.transferId == ref.transferId &&
                it.kindKey == ref.kindKey &&
                it.index == ref.index
        }
        if (duplicate) return Decision.Suppress
        val present = effectiveRefs(conversation.map { it.fileName }).filter {
            it.transferId == ref.transferId && it.kindKey == ref.kindKey
        }.map { it.index }.toSet()
        return if (present.size >= ref.total) {
            Decision.Complete(ref.label)
        } else {
            kickRecoveryCheck()
            Decision.Suppress
        }
    }

    /** Starts (or no-ops into) the five-minute recovery check chain. */
    private fun kickRecoveryCheck() {
        context?.let { ChunkRecoveryWorker.scheduleCheck(it) }
    }

    /** Chunk refs for stored names, resolving encrypted part names via their keys. */
    private suspend fun effectiveRefs(fileNames: List<String?>): List<ChunkTransferRef> {
        val direct = fileNames.mapNotNull { parseChunkTransfer(it) }
        val fileIds = fileNames.mapNotNull { RelayMediaFilename.parse(it) }
        if (fileIds.isEmpty()) return direct
        val names = mediaKeys.namesFor(fileIds.distinct())
        return direct + names.values.mapNotNull { parseChunkTransfer(it) }
    }
}
