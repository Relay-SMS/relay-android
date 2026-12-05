/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.data.mms

import android.content.Context
import com.relay.sms.core.mms.MmsConstants
import com.relay.sms.domain.mms.OutgoingAttachmentStore
import com.relay.sms.domain.mms.isChunkedTransferName
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Promotes an outgoing MMS attachment from its **volatile** staging cache into the app's
 * **durable** attachment store just before the message is committed to Room + dispatched.
 *
 * **Why** : the UI stages user-picked media in `cacheDir/media_outgoing/` and recorded voice
 * clips in `cacheDir/voice_mms/`. Those cache directories are intentionally prunable, swept by
 * [com.relay.sms.system.scheduler.TelephonySyncWorker.pruneStaleOutboundCaches] (24 h) and by
 * [com.relay.sms.security.purgerBrouillonsSortants] when the app goes to background.
 *
 * ⚠️ v1.28.12 (audit B1) — ce commentaire affirmait que ces dossiers ne tiennent que des
 * *abandoned drafts* et qu'ils sont « wiped wholesale » à chaque cycle de verrouillage. C'était faux,
 * et c'est cette phrase même qui a servi à justifier la purge en bloc côté `AutoLockObserver` : un
 * brouillon VIVANT y vit aussi, tant que l'utilisateur n'a pas envoyé. La purge en bloc est
 * désormais réservée au verrou réellement mordu ; sinon elle procède par âge.
 *
 * Once a message is **sent**, its `AttachmentEntity.localUri` keeps pointing at that same cache path,
 * so the file it references gets deleted out from under the row — the bubble then renders an
 * empty tile when the thread is reopened later (bug pré-existant depuis v1.2.3).
 *
 * Moving the file into `filesDir/mms_attachments/` — the exact same durable root the **inbound**
 * path already uses (cf. [com.relay.sms.system.receiver.MmsDownloadedReceiver] `persistAttachment`,
 * v1.14.7) — makes outgoing attachments survive identically to incoming ones: exempt from the
 * cache pruners / lock purge, declared in `file_provider_paths.xml` for share/open, whitelisted by
 * [MmsSystemWriteback] and [com.relay.sms.ui.components.MediaAttachmentBubble], and wiped only
 * by [com.relay.sms.security.PanicService].
 *
 * Fail-open by design: if the move cannot complete (IO error, rename + copy both fail), we return
 * the **original** staged file so the send still proceeds. The worst case then degrades to today's
 * pre-existing behaviour for that one file — never worse.
 */
@Singleton
class OutgoingAttachmentStoreImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : OutgoingAttachmentStore {

    /**
     * Moves [staged] into `filesDir/mms_attachments/` and returns the durable [File]. Idempotent
     * for files already inside the durable root (returned unchanged). Returns [staged] untouched on
     * any failure so the caller can still dispatch the MMS.
     *
     * Item 9 — when [displayName] carries a usable original name,
     * the durable copy keeps it (sanitized by
     * [durableAttachmentFileName]) instead of the generated
     * `out-…` name. A name already present in the dir gets
     * `" (2)"`, `" (3)"`, … before the extension (see
     * [resolveDurableTarget]) — exactly as Kristin asked. A file
     * already inside the durable root is returned unchanged, so a
     * retry never becomes `" (2)"`.
     *
     * Chunked-transfer wire names are the exception: a missing-
     * chunk re-send stages the same chunk under its exact wire
     * name, and the original chunk's durable copy already sits
     * in the dir under that name. Appending `" (2)"` would make
     * the name unparseable as a chunk (the media key carries
     * this file name), so the staged copy replaces the durable
     * one in place — same transfer, same index, same bytes.
     */
    override fun promoteToDurable(staged: File, displayName: String?): File {
        val dir = File(context.filesDir, ATTACHMENTS_DIR)
        // Already durable (e.g. re-entrancy) — nothing to do.
        val canonicalDir = runCatching { dir.canonicalPath }.getOrNull()
        val canonicalStaged = runCatching { staged.canonicalPath }.getOrNull()
        if (canonicalDir != null && canonicalStaged != null &&
            canonicalStaged.startsWith(canonicalDir + File.separator)
        ) {
            return staged
        }
        return try {
            if (!dir.exists()) dir.mkdirs()
            val ext = staged.extension.ifBlank { "bin" }
            val target = resolveDurableTarget(dir, durableAttachmentFileName(staged.name, ext, displayName))
            // Same partition (both under /data/data/<pkg>/), so rename normally succeeds; fall back
            // to copy + delete for the rare cross-volume / locked-file case. An existing target
            // is a chunk wire name being re-sent (see above): replace it in place.
            if (!target.exists() && staged.renameTo(target)) {
                target
            } else {
                staged.copyTo(target, overwrite = target.exists())
                runCatching { staged.delete() }
                target
            }
        } catch (t: Throwable) {
            Timber.w(t, "OutgoingAttachmentStore: promote failed for %s, keeping staged path", staged.name)
            staged
        }
    }

    internal companion object {
        /**
         * Durable attachment root (filesDir), shared with the inbound writer [EcrivainDePiecesSurDisque]
         * (v1.28.9 — it replaces `MmsDownloadedReceiver.ATTACHMENTS_DIR`, gone with F17). MUST stay in sync
         * with the `<files-path name="attachments" .../>` entry in `res/xml/file_provider_paths.xml`, and the
         * wipe list in `PanicService.nukeEverything`.
         */
        const val ATTACHMENTS_DIR: String = "mms_attachments"
    }
}

/**
 * Item 9 — the durable filename for a promoted outgoing
 * attachment.
 *
 * With a usable [displayName] (the picked file's original name,
 * or the wire `file_name` for a linked-device upload) the durable
 * copy KEEPS it: sanitized the way the sync uploader's
 * [stagedFileName] already sanitizes a client-supplied name —
 * path separators stripped, control chars dropped, trimmed, stem
 * capped, extension kept — with the staged file's own extension
 * as the authoritative one (a display name without one gains it).
 * The `sticker-` prefix rule survives: a name already starting
 * with it keeps it, and a staged sticker name still earns it when
 * no display name is given.
 *
 * Without a usable display name (`null`, blank, `.` / `..`) the
 * historical shape stays: `out-<timestamp>-<uuid>.<ext>`, with
 * the `sticker-` prefix when the staged name carries it (round
 * 33 follow-up — the Photos tab's filename arm depends on it).
 *
 * The name is unique only per call: two promotions of the same
 * display name return the same candidate — the caller
 * ([OutgoingAttachmentStoreImpl.promoteToDurable],
 * [resolveDurableTarget]) owns the dir and appends `" (2)"`,
 * `" (3)"`, … on collision.
 *
 * Extracted from [OutgoingAttachmentStoreImpl.promoteToDurable] to be
 * testable without a `Context`, like `selecteurOutboxPossedee`.
 * Public (not `internal`): the linked-device send path
 * ([com.relay.sms.sync.client.ClientSendManager]) names its durable
 * copy the same way.
 */
fun durableAttachmentFileName(stagedName: String, extension: String, displayName: String? = null): String {
    val ext = extension.ifBlank { "bin" }
    val stickerPrefix = if (
        stagedName.startsWith(MmsConstants.STICKER_FILENAME_PREFIX, ignoreCase = true)
    ) {
        MmsConstants.STICKER_FILENAME_PREFIX
    } else {
        ""
    }
    val sanitized = sanitizeDurableStem(displayName)
    if (sanitized != null) {
        // A sticker display name already carries its prefix — never
        // double it; a staged sticker name earns it here too.
        val prefix = if (sanitized.startsWith(MmsConstants.STICKER_FILENAME_PREFIX, ignoreCase = true)) {
            ""
        } else {
            stickerPrefix
        }
        return "$prefix$sanitized.$ext"
    }
    val unique = "out-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"
    return "$stickerPrefix$unique.$ext"
}

/**
 * Item 9 — the stem of a client-supplied display name, reduced
 * to a bare basename the way the sync uploader's `stagedFileName`
 * does it: path separators stripped (a malicious or sloppy name
 * must never pick the path), control chars dropped, trimmed, stem
 * capped at [MAX_DURABLE_STEM_CHARS]. `null` when nothing usable
 * remains (blank, `.`, `..`) — the caller falls back to the
 * generated `out-…` name.
 */
internal fun sanitizeDurableStem(displayName: String?): String? {
    val base = displayName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.filter { it.code >= 0x20 }
        ?.trim()
        .orEmpty()
    if (base.isEmpty() || base == "." || base == "..") return null
    // The extension is the staged file's own (see
    // [durableAttachmentFileName]) — a display-name extension longer
    // than a real one is part of the stem, not an extension.
    val ownExt = base.substringAfterLast('.', "")
        .takeIf { it.isNotEmpty() && it.length <= MAX_EXTENSION_CHARS }
        ?.let { ".$it" }
        .orEmpty()
    val stem = if (ownExt.isNotEmpty()) base.dropLast(ownExt.length) else base
    // A trailing dot (e.g. "report.") would double with the
    // staged extension ("report..pdf") — drop it; a stem of only
    // dots falls through to the generated fallback below.
    return stem.trimEnd('.').take(MAX_DURABLE_STEM_CHARS).takeIf { it.isNotEmpty() }
}

/**
 * Item 9 — the collision rule for a durable name, shared by the
 * promotion and the linked-device copy: the candidate as-is when
 * free, else `" (2)"`, `" (3)"`, … before the extension, exactly
 * as Kristin asked. Pure filesystem (no `Context`), so the
 * plain-JVM tests drive it against a temp dir. The check-then-use
 * is best-effort — a concurrent creation still fails the move /
 * copy itself, which fails open to the staged file.
 *
 * Chunked-transfer wire names never take the suffix: the name
 * IS the chunk's identity (transfer id + index), a re-sent
 * chunk must keep it byte-for-byte or the receiver cannot parse
 * it, and the existing file is the same chunk's earlier copy —
 * callers replace it in place.
 *
 * Public (not `internal`): the linked-device send path
 * ([com.relay.sms.sync.client.ClientSendManager]) resolves its
 * durable copy the same way.
 */
fun resolveDurableTarget(dir: File, candidateName: String): File {
    val candidate = File(dir, candidateName)
    if (!candidate.exists() || isChunkedTransferName(candidateName)) return candidate
    val stem = candidateName.substringBeforeLast('.', candidateName)
    val ext = candidateName.substringAfterLast('.', "").takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
    var n = 2
    while (true) {
        val next = File(dir, "$stem ($n)$ext")
        if (!next.exists()) return next
        n++
    }
}

/** A durable stem longer than this is capped (the extension is kept). */
private const val MAX_DURABLE_STEM_CHARS = 100

/** An extension longer than this is treated as part of the stem, not an extension. */
private const val MAX_EXTENSION_CHARS = 10
