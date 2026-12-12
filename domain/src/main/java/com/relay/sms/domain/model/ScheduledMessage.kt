/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.model

import com.relay.sms.domain.scheduler.RecurrenceRule

data class ScheduledMessage(
    val id: Long,
    val conversationId: Long?,
    val addresses: List<PhoneAddress>,
    val body: String,
    val scheduledAt: Long,
    val subId: Int?,
    val state: State,
    val createdAt: Long,
    /**
     * v1.26.0 — pieces jointes de l'envoi. Vide = SMS texte, non vide = MMS.
     *
     * Les fichiers pointes sont **durables** (`filesDir/mms_attachments/`), promus des la
     * programmation : un envoi differe peut attendre des heures, alors que les URI du selecteur
     * et le cache de staging ne survivent ni au verrouillage ni au menage systeme.
     */
    val attachments: List<com.relay.sms.domain.usecase.SendMediaMmsUseCase.AttachmentPayload> =
        emptyList(),
    /**
     * Phase 2 — clé d'idempotence d'un envoi programmé depuis un appareil lié (UUID v4 du
     * client). `null` pour les envois programmés depuis le téléphone lui-même. La clé est
     * transmise au routeur à l'échéance ([com.relay.sms.system.scheduler.ScheduledSendAttempt]),
     * qui la tamponne sur la ligne de message produite — exactement comme un envoi immédiat
     * depuis un appareil lié — pour que l'appareil réconcilie son envoi programmé quand le
     * message arrive en `message_new`. Index UNIQUE en base (schéma v17), comme
     * `messages.client_message_id` en v16.
     */
    val clientMessageId: String? = null,
    /**
     * Tablet display — the schedule carries attachments on the
     * hub phone even when [attachments] is empty here: a mirrored
     * hub schedule crosses without its files (the frames carry
     * only the `has_attachments` flag), so an image-only MMS
     * schedule would otherwise render as an empty bubble. The
     * mapper sets it from the stored attachments column (real
     * payloads or the mirror's marker — see
     * [HUB_ATTACHMENTS_MARKER]); display code reads
     * `hasAttachments || attachments.isNotEmpty()`.
     */
    val hasAttachments: Boolean = false,
    /**
     * Relay Pro — how this schedule repeats after it sends
     * (daily / weekly / monthly), or null for the one-time
     * schedule. The next occurrence is a fresh row spawned at
     * send time, so this row still settles SENT like any other.
     */
    val recurrence: RecurrenceRule? = null,
) {
    /**
     * v1.28.3 (F20) — [INTERRUPTED] rejoint les quatre états d'origine.
     *
     * Le verrou technique `SENDING` reste, lui, invisible du domaine : il se projette sur
     * [PENDING], parce qu'un envoi revendiqué depuis dix secondes est encore, pour
     * l'utilisateur, un envoi en attente. [INTERRUPTED] est autre chose — un envoi dont
     * l'issue ne sera jamais connue — et l'écran doit pouvoir le dire.
     */
    enum class State { PENDING, SENT, FAILED, CANCELLED, INTERRUPTED }

    companion object {
        /**
         * Round 72 — the `client_message_id` prefix marking a row
         * that MIRRORS a schedule the hub phone created, not a
         * schedule this device created. The tablet stores the
         * phone's schedules in its own scheduled table (so its
         * Scheduled Messages screen shows them through the flow it
         * already reads), keyed `hub:<phone row id>` — the unique
         * index on `client_message_id` dedups re-deliveries, and
         * the prefix tells the cancel / retry / delete use cases
         * the row lives on the hub (cancel by row id, never retry).
         * A hub-mode leftover has NO key at all; a client-created
         * schedule carries a UUID — neither starts with this
         * prefix, so the three key shapes never collide.
         */
        const val HUB_KEY_PREFIX = "hub:"

        /** The mirror key for the hub phone's scheduled row [hubMessageId]. */
        fun hubKey(hubMessageId: String): String = "$HUB_KEY_PREFIX$hubMessageId"

        /**
         * The hub phone's scheduled-row id when [clientMessageId]
         * is a mirror key, else null. A non-empty remainder is
         * required — a bare `hub:` names no row.
         */
        fun hubMessageId(clientMessageId: String?): String? {
            val id = clientMessageId?.takeIf { it.startsWith(HUB_KEY_PREFIX) }
                ?.removePrefix(HUB_KEY_PREFIX)
            return id?.takeIf { it.isNotEmpty() }
        }

        /**
         * Tablet display — the value the schedule mirror stores
         * in `attachments_json` for a hub schedule whose
         * `has_attachments` flag is true: the files stay on the
         * phone, only the flag crosses. It is deliberately NOT
         * a decodable payload line (no `|` fields), so every
         * attachment-codec reader — send attempt, file purge,
         * conversation eraser — decodes it to NO attachments,
         * exactly as before; only the domain mapper reads its
         * presence as [hasAttachments]. No schema column for a
         * display-only flag.
         */
        const val HUB_ATTACHMENTS_MARKER = "relay:hub-attachments"
    }
}
