/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.usecase

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.clientmode.ClientSendGateway
import com.relay.sms.domain.clientmode.NoOpClientSendGateway
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.mms.MmsPayloadBudgetProvider
import com.relay.sms.domain.mms.OutgoingAttachmentStore
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.scheduler.RecurrenceRule
import com.relay.sms.domain.scheduler.ScheduledMessageScheduler
import com.relay.sms.domain.sync.NoOpScheduledSyncSink
import com.relay.sms.domain.sync.ScheduledSyncSink
import java.util.UUID
import javax.inject.Inject

class ScheduleMessageUseCase @Inject constructor(
    private val repo: ScheduledMessageRepository,
    private val scheduler: ScheduledMessageScheduler,
    private val attachmentStore: OutgoingAttachmentStore,
    /**
     * Client mode C3 — the wire send gateway. Default NoOp keeps the
     * hub tests compiling untouched; Hilt always provides the real one.
     */
    private val clientSend: ClientSendGateway = NoOpClientSendGateway,
    /**
     * Round 72 — the live scheduled-message sink. Default NoOp
     * keeps the hub tests compiling untouched; Hilt always provides
     * the real one. A phone-created schedule is broadcast to
     * linked devices as `scheduled_message_new` as soon as it
     * exists, so they learn it without waiting for the next
     * (re)connect.
     */
    private val sink: ScheduledSyncSink = NoOpScheduledSyncSink,
    /** Dynamic MMS payload budget; see [SendMediaMmsUseCase]. */
    private val payloadBudget: MmsPayloadBudgetProvider =
        MmsPayloadBudgetProvider.Conservative,
) {
    /**
     * v1.26.0 — [attachments] non vide programme un **MMS** au lieu d'un SMS.
     *
     * Jusqu'ici la programmation ne transportait que du texte : on pouvait joindre une photo,
     * programmer l'envoi, et seul le texte partait à l'heure dite. La colonne `attachments_json`
     * existait en base sans jamais être écrite ni lue.
     *
     * ## Les fichiers sont rendus durables ICI, pas au moment de l'envoi
     *
     * C'est tout l'enjeu du différé. Le fichier que l'interface prépare vit dans le cache de
     * staging, que [com.relay.sms.security.AutoLockObserver] vide **à chaque verrouillage** et
     * que le système peut purger quand il veut. Un envoi peut attendre des heures : à l'échéance,
     * le fichier aurait disparu et le MMS serait parti amputé — ou pas du tout.
     *
     * On les promeut donc vers `filesDir/mms_attachments/` dès la programmation, exactement comme
     * [SendMediaMmsUseCase] le fait juste avant un envoi immédiat. La promotion est idempotente :
     * un fichier déjà durable est renvoyé tel quel, et la rejouer à l'échéance est sans effet.
     *
     * ## Le plafond de taille est vérifié maintenant, pas à l'échéance
     *
     * [SendMediaMmsUseCase] refuse au-delà de son plafond. Le laisser découvrir ça des heures plus
     * tard transformerait une erreur de saisie en échec constaté trop tard, quand il n'est plus
     * temps de réagir. On applique donc la même limite ici, pendant que l'utilisateur est devant
     * son écran et peut retirer une image.
     */
    suspend operator fun invoke(
        conversationId: Long?,
        addresses: List<PhoneAddress>,
        body: String,
        whenEpochMillis: Long,
        subId: Int?,
        attachments: List<SendMediaMmsUseCase.AttachmentPayload> = emptyList(),
        /**
         * Phase 2 — clé d'idempotence d'un envoi programmé depuis un appareil lié. Stockée
         * sur la ligne, transmise au routeur à l'échéance. `null` pour un envoi programmé
         * depuis le téléphone.
         */
        clientMessageId: String? = null,
        /**
         * Relay Pro — how the schedule repeats after it sends
         * (null = one-time, free). Gated here, the one path every
         * creation rides (phone UI, tablet wire branch, hub
         * applying a linked device's frame), so no entry point can
         * start a series without Pro. An existing series is not
         * re-gated at send time beyond spawning its next
         * occurrence (see ScheduledSendAttempt).
         */
        recurrence: RecurrenceRule? = null,
    ): Outcome<Long> {
        // One early-exit expression (Detekt return cap): the Pro
        // gate and the client wire branch both settle here.
        val early: Outcome<Long>? = when {
            recurrence != null && !ProEntitlement.isPro -> Outcome.Failure(
                AppError.Validation("recurring scheduled messages are Relay Pro"),
            )
            clientSend.isClientMode() -> scheduleFromClient(
                conversationId,
                addresses,
                body,
                whenEpochMillis,
                subId,
                attachments,
                clientMessageId,
                recurrence,
            )
            else -> null
        }
        if (early != null) return early
        for (a in attachments) {
            if (!a.file.exists() || a.file.length() == 0L) {
                return Outcome.Failure(AppError.Validation("attachment file missing or empty"))
            }
        }
        val totalBytes = attachments.sumOf { it.file.length() }
        val attachmentCapBytes = maxOf(
            SendMediaMmsUseCase.MAX_PAYLOAD_BYTES,
            payloadBudget.payloadBudgetBytes(subId),
        )
        if (totalBytes > attachmentCapBytes) {
            return Outcome.Failure(AppError.Validation("payload exceeds cap ($totalBytes B)"))
        }

        val durable = attachments.map { a ->
            a.copy(file = attachmentStore.promoteToDurable(a.file, a.displayName))
        }

        val scheduled = repo.schedule(
            conversationId,
            addresses,
            body,
            whenEpochMillis,
            subId,
            durable,
            clientMessageId,
            recurrence,
        )
        return when (scheduled) {
            is Outcome.Success -> {
                scheduler.scheduleAt(scheduled.value, whenEpochMillis)
                // Round 72 — a phone-created schedule (no client
                // key, in a conversation — the same set the
                // `scheduled_messages` snapshot lists) is broadcast
                // live: linked devices learn it now, not on the
                // next (re)connect. A linked device's own schedule
                // carries its key and is already tracked by that
                // device, and a conversation-less row has nothing
                // to display under — neither crosses the sink.
                if (clientMessageId == null && conversationId != null) {
                    sink.onScheduledCreated(
                        scheduled.value,
                        conversationId,
                        body,
                        whenEpochMillis,
                        recurrence,
                    )
                }
                scheduled
            }
            is Outcome.Failure -> scheduled
        }
    }

    /**
     * Client mode C3 — the schedule lives on the hub phone, which
     * owns the scheduler: the local row is only a record (never
     * armed with WorkManager — see the ScheduledSendAttempt gate),
     * and the `schedule_message` frame carries the key. A media
     * schedule fails here: media sends arrive in C5.
     */
    private suspend fun scheduleFromClient(
        conversationId: Long?,
        addresses: List<PhoneAddress>,
        body: String,
        whenEpochMillis: Long,
        subId: Int?,
        attachments: List<SendMediaMmsUseCase.AttachmentPayload>,
        clientMessageId: String?,
        recurrence: RecurrenceRule?,
    ): Outcome<Long> {
        // Media first, then blank body — the same validation order
        // the inline branch had before the extraction.
        val invalid = when {
            attachments.isNotEmpty() -> AppError.ClientMediaUnsupported
            body.isBlank() -> AppError.Validation("empty message body")
            else -> null
        }
        if (invalid != null) return Outcome.Failure(invalid)
        val key = clientMessageId ?: UUID.randomUUID().toString()
        val created = repo.schedule(
            conversationId,
            addresses,
            body,
            whenEpochMillis,
            subId,
            emptyList(),
            key,
            recurrence,
        )
        if (created is Outcome.Failure) return created
        val rowId = (created as Outcome.Success).value
        // Offline: no record. A local row with no wire schedule
        // would sit in the list pretending the phone will fire it.
        if (!clientSend.scheduleMessage(
                conversationId,
                addresses,
                body,
                whenEpochMillis,
                key,
                recurrence,
            )
        ) {
            runCatching { repo.delete(rowId) }
            return Outcome.Failure(AppError.ClientOffline)
        }
        return Outcome.Success(rowId)
    }
}
