package com.relay.sms.domain.mms

import java.io.File

/**
 * Description fournie par l'appelant d'une pièce jointe MMS **sortante** à miroiter en base
 * (domaine). Distinct de [MmsAttachment] (qui décrit la pièce pour l'encodage PDU) : celui-ci
 * porte les métadonnées d'affichage (dimensions, durée) de la ligne Room. Ne dépend que de [File]
 * (JDK).
 */
data class MediaAttachmentSpec(
    val file: File,
    val mimeType: String,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    /**
     * Item 9 — the user-facing original name (the picked file's
     * display name, or the wire `file_name` for a linked-device
     * upload). The mirror row already stores `file.name`, which
     * the promotion now sets to this name, so the field is carried
     * for completeness — the durable file IS the display name.
     */
    val displayName: String? = null,
)
