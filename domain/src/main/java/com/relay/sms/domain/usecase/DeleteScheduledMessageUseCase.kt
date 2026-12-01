package com.relay.sms.domain.usecase

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.clientmode.ClientSendGateway
import com.relay.sms.domain.clientmode.NoOpClientSendGateway
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.scheduler.ScheduledMessageScheduler
import com.relay.sms.domain.sync.NoOpScheduledSyncSink
import com.relay.sms.domain.sync.ScheduledSyncSink
import javax.inject.Inject

/**
 * v1.25.3 (audit H6) — retire définitivement un envoi programmé de la liste.
 *
 * Le `cancel` du scheduler est fait même sur une ligne déjà en échec : il est idempotent, et il
 * garantit qu'aucun `WorkRequest` résiduel ne se réveillera sur un id qui n'existe plus (le
 * worker rendrait alors `UNKNOWN_ID`, sans dégât mais pour rien). Complémentaire de
 * [CancelScheduledMessageUseCase], qui garde la ligne en `CANCELLED` comme trace.
 */
class DeleteScheduledMessageUseCase @Inject constructor(
    private val repo: ScheduledMessageRepository,
    private val scheduler: ScheduledMessageScheduler,
    /**
     * Client mode C3 — the wire send gateway. Default NoOp keeps the
     * hub tests compiling untouched; Hilt always provides the real
     * one. A delete in client mode cancels the schedule on the hub
     * first (a local-only delete would leave a message that still
     * fires) — the same rule as [CancelScheduledMessageUseCase].
     */
    private val clientSend: ClientSendGateway = NoOpClientSendGateway,
    /**
     * Round 72 — the live scheduled-message sink. Default NoOp
     * keeps the hub tests compiling untouched; Hilt always provides
     * the real one. Deleting a schedule is a cancellation for the
     * linked devices: they drop it live as
     * `scheduled_message_cancelled`. This is also the path the
     * sync source's cancels take (they delete through here), so a
     * desktop-initiated cancel by row id reaches the tablet as a
     * broadcast, not just as the ack to the requesting session.
     */
    private val sink: ScheduledSyncSink = NoOpScheduledSyncSink,
) {
    /**
     * v1.26.0 — supprime aussi les pieces jointes durables de l'envoi.
     *
     * Ces fichiers ont ete promus dans `filesDir/mms_attachments/` a la programmation, hors
     * d'atteinte des purges de cache : sans ce menage, une programmation avec photo annulee
     * laisserait son image sur le telephone pour toujours.
     *
     * ⚠️ v1.26.1 (audit B2) — CE PARAGRAPHE ETAIT FAUX et contredisait
     * [CancelScheduledMessageUseCase], qui supprime bel et bien les fichiers a l'annulation tout
     * en conservant la ligne `CANCELLED`. Il affirmait « la suppression n'a lieu QU'ICI » et
     * « les fichiers vivent tant que la ligne existe » : ni l'un ni l'autre n'etait vrai.
     *
     * La regle REELLE, ecrite des deux cotes :
     * - **annulation** → les fichiers partent tout de suite. Aucune liste n'affiche l'etat
     *   `CANCELLED` (`observePending` = PENDING/SENDING, `observeFailed` = FAILED), donc la ligne
     *   est inatteignable : ses fichiers resteraient sur le telephone pour toujours, invisibles
     *   et indelogeables. Sauf si le worker a deja revendique l'envoi — dans ce cas on n'y touche
     *   pas, il est en train de les lire.
     * - **apres un envoi reussi** → on ne touche a rien : ce sont les `AttachmentEntity` du
     *   message envoye qui pointent vers ces memes fichiers, les effacer viderait les bulles.
     * - **suppression explicite** (ici) → la ligne ET ses fichiers partent ensemble.
     */
    suspend operator fun invoke(id: Long): Outcome<Unit> {
        // Round 72 — client mode: the schedule lives on the hub, so
        // the wire cancel goes FIRST (a local-only delete would
        // leave a message that still fires with no way to cancel
        // it). A mirrored phone schedule cancels by its row id; a
        // schedule this device created cancels by its client key;
        // a keyless row is a hub-mode leftover with no wire
        // schedule. Offline keeps the row, like the cancel path.
        if (clientSend.isClientMode()) {
            val row = repo.findById(id)
            val hubId = ScheduledMessage.hubMessageId(row?.clientMessageId)
            val key = row?.clientMessageId
            val sent = when {
                hubId != null -> clientSend.cancelScheduledById(hubId)
                key != null -> clientSend.cancelScheduled(key)
                else -> true
            }
            if (!sent) return Outcome.Failure(AppError.ClientOffline)
        }
        scheduler.cancel(id)
        repo.deleteWithAttachments(id)
        // Round 72 — the schedule is really gone: tell linked
        // devices live. On a linked device this is a no-op (its
        // server is not running — the hub broadcasts when it
        // processes the wire cancel).
        sink.onScheduledCancelled(id)
        return Outcome.Success(Unit)
    }
}
