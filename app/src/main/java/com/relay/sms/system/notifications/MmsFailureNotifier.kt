package com.relay.sms.system.notifications

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.relay.sms.MainActivity
import com.relay.sms.R
import com.relay.sms.core.ext.stripMmsAddressSuffix
import com.relay.sms.system.mmsdownload.MmsDownloadRetryReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.absoluteValue

/**
 * Audit R1/R2 (v1.14.8) — Notification d'échec de réception MMS.
 *
 * Avant : un MMS dont la taille dépassait le plafond interne de sanity (~100 MB) OU dont le download
 * échouait (timeout MMSC, PDU corrompu, perte signal) était simplement loggué et silencieusement
 * ignoré. L'utilisateur n'avait aucune information qu'un contact lui avait écrit. Désormais,
 * une notification non-intrusive (canal FAILED, IMPORTANCE_DEFAULT) est postée pour signaler
 * la perte et inviter à un retry contextuel (signal, settings MMS opérateur).
 *
 * Conception :
 *   - Channel réutilisé : [NotificationChannelInitializer.CHANNEL_FAILED] (déjà existant pour
 *     les échecs d'envoi outgoing). Sémantique cohérente côté user : "un message n'a pas pu
 *     transiter, voici pourquoi".
 *   - Tap → MainActivity (default landing) — pas de route deep-link spécifique car le MMS
 *     n'existe pas en Room (zéro row, exprès pour ne pas créer de fantôme).
 *   - Notification IDs stables par (kind, addressHash) pour qu'un MMS retry produise une mise
 *     à jour de la notif existante plutôt qu'une seconde notif identique.
 *   - Respect runtime POST_NOTIFICATIONS (API 33+) — silent no-op si refusé.
 */
@Singleton
class MmsFailureNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    // v1.28.3 (F08) — la politique de confidentialite des notifications, celle-la meme que
    // [IncomingMessageNotifier]. Elle vivait ici en copie privee ; elle est desormais UNE, parce
    // qu'un troisieme notificateur allait en demander une troisieme. Cf.
    // [CorrespondentVisibilityPolicy].
    private val visibilite: CorrespondentVisibilityPolicy,
    private val categoryMuteGate: CategoryMuteGate,
) {

    enum class Reason { TOO_LARGE, DOWNLOAD_FAILED, EXPIRED }

    /**
     * v1.28.3 (F08) — **applique enfin la politique de confidentialite des notifications.**
     *
     * Cette notification construisait son texte avec l'adresse BRUTE de l'expediteur et la
     * posait sans consulter quoi que ce soit : ni `previewMode`, ni `in_vault`, ni la session
     * leurre. Son jumeau entrant, [IncomingMessageNotifier], applique les trois depuis des
     * versions. Ce qui fuitait n'est pas le corps — le MMS n'a justement pas ete telecharge —
     * mais l'IDENTITE du correspondant, sur l'ecran de verrouillage, pour quelqu'un qui avait
     * explicitement demande que les apercus n'y figurent pas.
     *
     * Les trois gardes, dans l'ordre ou ils comptent :
     *
     *  - **session leurre** : rien du tout. Une notification nommant un correspondant du coffre
     *    trahirait devant l'agresseur ce que le mode leurre existe pour cacher ;
     *  - **conversation du coffre** : rien non plus. On ne connait ici qu'une adresse, alors le
     *    rapprochement se fait par elle ; en cas d'ECHEC de lecture on ne notifie pas — meme
     *    repli sur que l'audit H16 a pose sur le jumeau entrant, pour la meme raison : le cout
     *    du repli sur est une notification manquee, celui du repli permissif est le nom d'un
     *    correspondant protege sur un ecran verrouille ;
     *  - **`previewMode`** : l'expediteur devient generique des que l'utilisateur a demande que
     *    les apercus soient masques. Le motif de l'echec, lui, reste visible — c'est
     *    l'information utile, et elle ne designe personne.
     */
    suspend fun notifyFailure(
        reason: Reason,
        senderAddress: String?,
        sizeBytes: Long? = null,
        // Schema v61 — the persisted pending download behind a
        // DOWNLOAD_FAILED: its presence adds the Retry download action.
        // Null (no persisted row, or EXPIRED) offers no retry.
        pendingId: Long? = null,
    ) {
        if (
            categoryMuteGate.isMuted(
                address = senderAddress,
                body = null,
                senderName = null,
                isContact = false,
            )
        ) {
            return
        }
        // Gateway decoration ("/TYPE=PLMN") is never part of the sender's
        // address: strip it before visibility checks, display, and IDs.
        val cleanSenderAddress = senderAddress?.stripMmsAddressSuffix()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) return
        }
        val anonyme = context.getString(R.string.mms_failure_notification_body_unknown_sender)
        val sender = when (visibilite.verdictPour(cleanSenderAddress)) {
            CorrespondentVisibilityPolicy.Verdict.TAIRE -> return
            CorrespondentVisibilityPolicy.Verdict.ANONYMISER -> anonyme
            CorrespondentVisibilityPolicy.Verdict.NOMMER -> cleanSenderAddress.orEmpty()
        }
        val body = when (reason) {
            Reason.TOO_LARGE -> context.getString(
                R.string.mms_failure_notification_body_too_large,
                sender,
                ((sizeBytes ?: 0L) / 1024L).toInt(),
            )
            Reason.DOWNLOAD_FAILED -> context.getString(
                R.string.mms_failure_notification_body_download_failed,
                sender,
            )
            Reason.EXPIRED -> context.getString(
                R.string.mms_failure_notification_body_expired,
                sender,
            )
        }
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            // ID unique par (reason, sender) pour qu'un retry update la notif au lieu d'en
            // empiler une nouvelle. `absoluteValue` car Int.MIN_VALUE.absoluteValue est négatif.
            (reason.ordinal * 31 + (cleanSenderAddress?.hashCode() ?: 0)).absoluteValue,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(
            context, NotificationChannelInitializer.CHANNEL_FAILED,
        )
            .setSmallIcon(R.drawable.ic_notification_message)
            .setContentTitle(context.getString(R.string.mms_failure_notification_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            // v1.28.3 (audit global D-02) — le jumeau entrant suivait `previewMode` sur l'écran
            // verrouillé depuis SEC-01 ; celui-ci laissait le défaut du framework.
            .setVisibility(visibilite.ecranVerrouille().versNotificationCompat())
        // Schema v61 — Retry download, only while the carrier still
        // holds the MMS (a persisted row exists). The expired wording
        // deliberately carries no action: there is nothing to retry.
        if (reason == Reason.DOWNLOAD_FAILED && pendingId != null) {
            val retryIntent = Intent(context, MmsDownloadRetryReceiver::class.java).apply {
                action = MmsDownloadRetryReceiver.ACTION_RETRY_DOWNLOAD
                putExtra(MmsDownloadRetryReceiver.EXTRA_PENDING_ID, pendingId)
            }
            val retryPi = PendingIntent.getBroadcast(
                context,
                (pendingId.hashCode() and 0x7FFFFFFF),
                retryIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            notif.addAction(0, context.getString(R.string.mms_retry_download), retryPi)
        }
        val built = notif.build()
        runCatching {
            NotificationManagerCompat.from(context).notify(
                notificationId(reason, cleanSenderAddress),
                built,
            )
        }
    }

    /**
     * Schema v61 — a download that finally succeeded dismisses its
     * failure (and any expired) notification for that sender.
     */
    fun dismissFailure(senderAddress: String?) {
        val cleanSenderAddress = senderAddress?.stripMmsAddressSuffix()
        val manager = NotificationManagerCompat.from(context)
        runCatching { manager.cancel(notificationId(Reason.DOWNLOAD_FAILED, cleanSenderAddress)) }
        runCatching { manager.cancel(notificationId(Reason.EXPIRED, cleanSenderAddress)) }
    }

    private fun notificationId(reason: Reason, cleanSenderAddress: String?): Int =
        NOTIF_ID_BASE + (reason.ordinal * 31 + (cleanSenderAddress?.hashCode() ?: 0))
            .absoluteValue % 10_000

    companion object {
        // Plage dédiée [80_000 .. 89_999] — évite les collisions avec les autres notifiers
        // (incoming = 1xx, sent = 2xx, safety call = 5xx, emergency = 7xx).
        private const val NOTIF_ID_BASE = 80_000
    }
}
