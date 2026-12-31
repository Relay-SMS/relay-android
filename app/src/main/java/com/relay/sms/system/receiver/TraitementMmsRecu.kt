/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.system.receiver

import com.relay.sms.core.result.runCatchingCancellable
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.mms.ContenuMmsRecu
import com.relay.sms.data.mms.IntegrationMmsRecu
import com.relay.sms.data.mms.IntegrationMmsRecu.Resultat
import com.relay.sms.data.mms.LecteurRetrieveConf
import com.relay.sms.data.mms.RelayAvatarFilename
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.data.sms.SimSelfNumber
import com.relay.sms.domain.mms.GroupMmsMembers
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.reaction.IncomingReactionDecoder
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.e2e.E2eMediaCaptionRestorer
import com.relay.sms.e2e.E2eMediaKeyRequester
import com.relay.sms.lostphone.LostPhoneManager
import com.relay.sms.pdu.RetrieveConf
import com.relay.sms.system.notifications.ChunkNotificationGate
import com.relay.sms.system.notifications.IncomingMessageNotifier
import com.relay.sms.system.notifications.MmsFailureNotifier
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * v1.28.9 (F17, septième note d'Andrew sur la MR !38458) — **le traitement d'un MMS reçu, écrit une fois**,
 * pour le receveur qui vient de le télécharger comme pour la reprise qui rouvre un PDU gardé.
 *
 * Il vivait en ligne dans `MmsDownloadedReceiver`. La reprise en a besoin à l'identique — mêmes règles
 * d'écartement, même reconstitution de groupe, même écriture, mêmes notifications — et deux copies auraient
 * divergé : c'est le motif de défaut le plus fréquent de ce dépôt.
 *
 * # L'issue
 *
 * [Issue.garderLePdu] : le PDU porte encore ce que la base n'a pas — un média non écrit —, il reste la seule
 * copie et la reprise le rouvrira. [Issue.consigner] : un message de cette transaction a été écrit, par ce
 * passage ou par un précédent ; un autre exemplaire du même MMS n'a plus rien à écrire. C'est vrai aussi d'un
 * message supprimé depuis ([Resultat.Disparu]) : son exemplaire suivant ne doit pas le ressusciter.
 *
 * Une exception remonte : l'appelant garde le PDU.
 */
@Singleton
class TraitementMmsRecu @Inject constructor(
    private val blockPolicy: IncomingBlockPolicy,
    private val settings: AppSettingsSource,
    private val phoneIdentity: PhoneIdentity,
    private val simSelfNumber: SimSelfNumber,
    private val integration: IntegrationMmsRecu,
    private val messageDao: MessageDao,
    private val notifier: IncomingMessageNotifier,
    private val failureNotifier: MmsFailureNotifier,
    // Round 71 — the 1:1 media-key requester (round 67): a
    // keyless encrypted part asks its sender for the key the
    // moment the MMS lands, instead of waiting for the next
    // thread open (see demanderClesManquantes).
    private val mediaKeyRequester: E2eMediaKeyRequester,
    // Round 71 — the key-first caption restore (the sender
    // sends key messages BEFORE the MMS, so the key is usually
    // already stored when the part lands — see
    // [E2eMediaCaptionRestorer]). Nullable with a null default
    // so the existing receiver tests — which construct the
    // processor by hand — keep compiling untouched; Hilt always
    // provides the real restorer. A null restorer leaves the
    // media label in place; the key-arrival hook restores the
    // caption later only when the MMS arrived first.
    private val captionRestorer: E2eMediaCaptionRestorer? = null,
    // Group tapbacks arrive as text-only group MMS (an iPhone
    // "Liked \"…\"" in a group thread): the mirror folds them
    // onto the quoted message like the SMS receiver does, so
    // no text bubble is written. Nullable with a null default
    // for the hand-constructed tests, like [captionRestorer];
    // Hilt provides the real mirror. Incoming parsing is
    // unconditional — it never reads the outgoing reaction
    // format setting.
    private val mirror: ConversationMirror? = null,
    // Chunked HD/sticker transfers notify once, on completion,
    // not once per chunk MMS. Nullable with a null default for
    // the hand-constructed tests, like [captionRestorer]; Hilt
    // provides the real gate. Null = notify every arrival, as
    // before.
    private val chunkGate: ChunkNotificationGate? = null,
    // Avatar-MMS intercept: a sole relay-avatar part is
    // internal profile traffic, stored via the peer profile
    // path with no bubble/notification/system row. Nullable
    // with a null default for hand-constructed tests; the
    // part is swallowed either way, never shown.
    private val handshakeHandler: com.relay.sms.e2e.E2eHandshakeHandler? = null,
    // Lost phone (Pro) — the secret-phrase trigger on a text-only
    // 1:1 MMS. A sender app or carrier can turn the phrase text
    // into an MMS; without this hook it rendered as an ordinary
    // bubble and never fired. Lazy + nullable with a null default,
    // like [captionRestorer]; Hilt provides the real manager. A
    // null manager writes the MMS as before.
    private val lostPhoneManager: dagger.Lazy<LostPhoneManager>? = null,
) {

    data class Issue(val garderLePdu: Boolean, val consigner: Boolean)

    /**
     * @param cle la clé de transaction lue dans le nom du PDU, ou `null` : rien ne reconnaîtra alors un
     *   message déjà écrit.
     * @param indiceExpediteur l'expéditeur annoncé par la notification WAP-Push ; `null` à la reprise.
     * @param pduPresent lu dans la transaction d'écriture : `false` quand le PDU est parti avec son message
     *   pendant le traitement, cf. `ConversationMirror.inscrireMmsRecu`.
     */
    suspend fun traiter(
        conf: RetrieveConf,
        cle: String?,
        subId: Int?,
        indiceExpediteur: String?,
        pduPresent: () -> Boolean,
    ): Issue {
        val contenu = LecteurRetrieveConf.lire(conf, indiceExpediteur, System.currentTimeMillis())
        // v1.28.9 (relecture GPT 5.2 du code F17, constat 3) — ni `From:` ni indice WAP-Push : le message
        // était écrit sous une adresse VIDE, dans une conversation sans numéro à qui répondre. Écarté, comme
        // l'import écarte un MMS du fournisseur sans adresse (`TelephonyReader.readMmsBatched`) et comme la
        // reprise laisse un PDU sans expéditeur. Le PDU n'est pas gardé : aucune passe ne lui trouverait
        // l'expéditeur qui lui manque.
        if (contenu.expediteur.isBlank()) {
            Timber.w("MMS sans expediteur (ni From, ni indice WAP-Push) : ecarte")
            return Issue(garderLePdu = false, consigner = false)
        }
        // The pre-write exits, in their original order: Lost
        // Phone command, blocked sender, avatar/tapback
        // intercept. Non-null = nothing more to write.
        issueAvantEcriture(contenu, subId)?.let { return it }
        val groupe = membresDuGroupe(contenu, subId)
        return when (
            val resultat = integration.integrer(
                contenu,
                subId,
                groupe.adresses,
                groupe.inclutSoi,
                cle,
                pduPresent,
            )
        ) {
            is Resultat.Ecrit -> {
                notifierArrivee(contenu, resultat.messageId)
                demanderClesManquantes(contenu, subId)
                Issue(garderLePdu = false, consigner = true)
            }
            // v1.28.3 (F15) — LE MÉDIA EXISTAIT ET N'A PAS PU ÊTRE ÉCRIT (disque plein, renommage refusé). La
            // ligne part quand même — la légende et la trace valent mieux que rien —, mais le PDU, seule copie
            // du média, est GARDÉ, et l'échec est DIT.
            is Resultat.EcritIncomplet -> {
                signalerMediaNonEcrit(contenu)
                notifierArrivee(contenu, resultat.messageId)
                demanderClesManquantes(contenu, subId)
                Issue(garderLePdu = true, consigner = true)
            }
            is Resultat.ToujoursIncomplet -> Issue(garderLePdu = true, consigner = true)
            is Resultat.DejaComplet, is Resultat.Complete -> Issue(garderLePdu = false, consigner = true)
            Resultat.Disparu -> Issue(garderLePdu = false, consigner = true)
        }
    }

    /**
     * Direct media: the same write + notify + missing-key
     * path as a downloaded 1:1 MMS, for ciphertext parts
     * that arrived over the direct channel instead of a PDU.
     * The caller (the direct receiver) has already checked
     * the peer is encrypted and unblocked and stored the key
     * payloads from the BEGIN header; the block policy is
     * re-checked here as a backstop. No Lost Phone / avatar
     * / tapback intercept: the parts are relay-media
     * ciphertext by construction. Returns the message id
     * when the row is durably stored (new or dedupe hit),
     * [DIRECT_BLOCKED] for a blocked sender, or null when
     * nothing durable was written — the caller acks only a
     * stored row (or a blocked drop), never a failure.
     */
    suspend fun traiterDirect(contenu: ContenuMmsRecu, subId: Int?): Long? {
        if (contenu.expediteur.isBlank()) return null
        if (blockPolicy.doitEcarter(contenu.expediteur)) return DIRECT_BLOCKED
        val cle = "direct-media:" +
            contenu.parties.mapNotNull { it.name }.joinToString(",")
        return when (
            val resultat = integration.integrer(
                contenu,
                subId,
                membres = null,
                inclutSoi = false,
                cle = cle,
                pduPresent = { true },
            )
        ) {
            is Resultat.Ecrit -> {
                notifierArrivee(contenu, resultat.messageId)
                demanderClesManquantes(contenu, subId)
                resultat.messageId
            }
            is Resultat.EcritIncomplet -> {
                signalerMediaNonEcrit(contenu)
                notifierArrivee(contenu, resultat.messageId)
                demanderClesManquantes(contenu, subId)
                null
            }
            is Resultat.DejaComplet -> resultat.messageId
            is Resultat.Complete -> resultat.messageId
            is Resultat.ToujoursIncomplet -> null
            Resultat.Disparu -> null
        }
    }

    /**
     * The exits before any write, in order. Returns the
     * [Issue] to answer with, or `null` to write the MMS
     * normally.
     */
    private suspend fun issueAvantEcriture(contenu: ContenuMmsRecu, subId: Int?): Issue? {
        // Lost phone (Pro) BEFORE the blocklist: the owner may
        // text from a borrowed number, and the exact phrase is
        // the authentication (see [lostPhoneMmsHandled]).
        if (lostPhoneMmsHandled(contenu, subId)) {
            return Issue(garderLePdu = false, consigner = true)
        }
        // v1.26.1 (audit H5) — garde miroir de [MmsWapPushReceiver], posée ici parce que le WAP-Push ne porte
        // pas toujours l'expéditeur. ⚠️ AVANT toute écriture sur le disque : écrit puis abandonné, le média
        // d'un expéditeur bloqué restait dans `filesDir/mms_attachments/`, en clair, sans ligne ni purge pour
        // y mener. v1.27.2 — repli ouvert commun aux trois receveurs (`isBlockedFailOpen`), sans avaler
        // l'annulation. v1.28.3 (F26) — couvre aussi « bloquer les numéros inconnus ».
        if (blockPolicy.doitEcarter(contenu.expediteur)) {
            // Rejet DÉLIBÉRÉ, sur un `true` franc : le message ne doit pas être conservé. Une ERREUR de
            // consultation rend `false` et n'arrive jamais ici.
            Timber.i("Dropping downloaded MMS from blocked sender")
            return Issue(garderLePdu = false, consigner = false)
        }
        // A text-only MMS whose body is a tapback ("Liked
        // \"…\"", "Removed a like from \"…\"", the other
        // reaction shapes the decoder knows) folds onto the
        // quoted message — reaction emoji under that bubble,
        // sender attributed — and writes no bubble of its own.
        // No match (or any failure) falls through to the normal
        // write, so the text shows as-is and nothing is lost.
        if (interceptAvatarMms(contenu, subId) ||
            (contenu.parties.isEmpty() && plierTapback(contenu))
        ) {
            return Issue(garderLePdu = false, consigner = true)
        }
        return null
    }

    /**
     * Lost phone (Pro): a text-only 1:1 MMS whose body is the
     * exact secret phrase is a command, not a conversation —
     * same contract as the plain-SMS branch. Handled = no
     * bubble, no notification, PDU consumed; the manager
     * replies by SMS or records the blocking gate. A non-match
     * falls through untouched. Group MMS never triggers: the
     * phrase is a 1:1 command.
     */
    private suspend fun lostPhoneMmsHandled(contenu: ContenuMmsRecu, subId: Int?): Boolean {
        val legende = contenu.legende?.takeIf { it.isNotBlank() } ?: return false
        if (contenu.parties.isNotEmpty()) return false
        if (!contenu.sujet.isNullOrBlank() ||
            contenu.destinataires.size + contenu.copies.size > 1
        ) {
            return false
        }
        return runCatchingCancellable {
            lostPhoneManager?.get()?.handleIncoming(contenu.expediteur, legende, subId)
        }.onFailure { Timber.w(it, "LostPhone: MMS trigger check failed") }
            .getOrNull() == true
    }

    /**
     * Avatar-MMS intercept: exactly one relay-avatar part,
     * no caption/subject. Stored (or buffered) via the
     * profile path only for a 1:1 shape (at most one
     * to/cc address — the sender never group-sends it); a
     * group-shaped or handler-less part is still swallowed,
     * never a bubble or notification.
     */
    private suspend fun interceptAvatarMms(contenu: ContenuMmsRecu, subId: Int?): Boolean {
        val part = contenu.parties.singleOrNull()?.takeIf {
            RelayAvatarFilename.isAvatarPart(it.mime, it.name) &&
                contenu.legende.isNullOrBlank() && contenu.sujet.isNullOrBlank()
        } ?: return false
        val parsed = RelayAvatarFilename.parse(part.name) ?: return true
        val oneToOne = contenu.destinataires.size + contenu.copies.size <= 1
        if (oneToOne) {
            runCatchingCancellable {
                handshakeHandler?.handleProfileAvatarMms(
                    address = contenu.expediteur,
                    updatedAtMs = parsed.updatedAtMs,
                    avatarHashHex = parsed.avatarHashHex,
                    bytes = part.octets,
                    subId = subId,
                )
            }.onFailure { Timber.w(it, "Avatar MMS intercept failed") }
        }
        return true
    }

    /**
     * Folds a text-only tapback MMS onto its target. `true`
     * when it folded (the caller writes nothing); `false` on
     * no decode, no match, or any failure — the normal MMS
     * write then shows the text as-is. A removal and a re-fold
     * of the identical badge never notify, like the SMS path.
     */
    private suspend fun plierTapback(contenu: ContenuMmsRecu): Boolean {
        val decoded = contenu.legende
            ?.let { IncomingReactionDecoder.decode(it) }
            ?.takeIf { it.kind == IncomingReactionDecoder.DecodedReaction.Kind.Tapback }
        val applied = if (mirror != null && decoded != null) {
            runCatchingCancellable {
                mirror.applyIncomingReaction(
                    address = contenu.expediteur,
                    emoji = decoded.emoji,
                    bodyPrefix = decoded.previewPrefix,
                    kind = decoded.kind,
                    wasTruncated = decoded.wasTruncated,
                    isRemoval = decoded.isRemoval,
                    targetsImage = decoded.targetsImage,
                    targetMedia = decoded.targetMedia,
                    reactionDateMs = contenu.date,
                )
            }.onFailure { Timber.w(it, "MMS tapback fold failed — writing the text as-is") }
                .getOrNull()
        } else {
            null
        }
        val shouldNotify = decoded?.isRemoval == false &&
            applied?.wasAlreadyPresent == false
        if (decoded != null && applied != null && shouldNotify) {
            runCatchingCancellable {
                notifier.notifyIncoming(
                    address = contenu.expediteur,
                    body = decoded.emoji + " " + applied.targetBody.take(80),
                    messageId = applied.targetMessageId,
                    conversationId = applied.conversationId,
                )
            }.onFailure { Timber.w(it, "MMS tapback notification not posted") }
        }
        return applied != null
    }

    /**
     * v1.28.10 — le groupe reconstitué depuis l'en-tête du PDU. [inclutSoi] : la liste porte alors
     * l'utilisateur lui-même — « Mon numéro » n'est pas renseigné — et le miroir doit la rapprocher
     * d'un groupe existant « moins un » au lieu de créer un groupe qui compterait l'utilisateur
     * comme membre.
     */
    private data class GroupeRecu(val adresses: List<PhoneAddress>?, val inclutSoi: Boolean)

    /**
     * v1.28.4 — MMS de groupe : l'en-tête du PDU porte tous les destinataires, nous compris. Réglage actif et
     * « Mon numéro » connu, la conversation est celle du groupe (retrouvée ou créée) ; sinon, conversation
     * ordinaire, comme avant.
     *
     * v1.28.10 — « Mon numéro » absent : le PDU porte quand même le groupe. Trois participants ou plus,
     * c'est un groupe même après nous en avoir retiré un — on passe alors la liste brute, avec
     * [GroupeRecu.inclutSoi], et le miroir la rapproche d'un groupe existant « moins un ». Le groupe est
     * donc retrouvé sans que le numéro soit saisi ; s'il n'existe pas encore, on retombe sur la
     * conversation individuelle de l'expéditeur (on ne peut pas créer un groupe sans savoir qui retirer).
     *
     * Round 14 — avant ce repli, la carte SIM : quand « Mon numéro » n'est pas renseigné, le
     * numéro lu sur la SIM ([SimSelfNumber]) sert de « nous ». Le réglage gagne toujours quand
     * il est renseigné ; la SIM ne fait que le remplacer quand il est vide — et si elle ne rend
     * rien non plus, le repli v1.28.10 ci-dessus s'applique, inchangé.
     */
    private suspend fun membresDuGroupe(contenu: ContenuMmsRecu, subId: Int?): GroupeRecu {
        val envoi = runCatchingCancellable { settings.hydratedOrNull() }.getOrNull()?.sending
        if (envoi?.groupMms != true) return GroupeRecu(null, false)
        val identite = phoneIdentity.snapshot()
        val moi = envoi.userMsisdn?.takeIf { it.isNotBlank() } ?: simSelfNumber.ownNumber(subId)
        val groupe = if (moi != null) {
            GroupeRecu(
                GroupMmsMembers.of(
                    from = contenu.expediteur,
                    to = contenu.destinataires,
                    cc = contenu.copies,
                    self = moi,
                    identityKey = identite::key,
                ),
                inclutSoi = false,
            )
        } else {
            val participants = GroupMmsMembers.participantsOf(
                from = contenu.expediteur,
                to = contenu.destinataires,
                cc = contenu.copies,
                identityKey = identite::key,
            )
            // Moins de trois participants, ce n'est pas un groupe même après nous en
            // avoir retiré un : conversation ordinaire, sans drapeau.
            val liste = participants.takeIf { it.size >= 3 }
            GroupeRecu(liste, inclutSoi = liste != null)
        }
        // Mesure sans numéro : ce que le PDU porte, et ce qu'on en a décidé.
        Timber.i(
            "MMS groupe: reglage=%s monNumero=%s to=%d cc=%d -> membres=%s inclutSoi=%s",
            envoi.groupMms,
            moi != null,
            contenu.destinataires.size,
            contenu.copies.size,
            groupe.adresses?.size,
            groupe.inclutSoi,
        )
        return groupe
    }

    /**
     * Le message est en base : rien de ce qui suit n'est de la persistance, et un échec de notification ne
     * doit pas changer le sort du PDU. Symétrique de `SmsDeliverReceiver` : la ligne relue donne la
     * conversation, pour que la notification puisse être retirée par étiquette à l'ouverture du fil.
     */
    private suspend fun notifierArrivee(contenu: ContenuMmsRecu, messageId: Long) {
        runCatchingCancellable {
            val conversationId = messageDao.findById(messageId)?.conversationId
            if (conversationId == null) {
                Timber.w("MMS: message %d introuvable apres ecriture", messageId)
            } else {
                // Round 71 — the key may already have arrived (the
                // sender sends key messages BEFORE the MMS): the
                // caption decrypts now, the body + preview are
                // restored, and the notification carries the
                // caption instead of the media label. When the key
                // has not arrived yet the restore is a no-op and
                // the key-arrival hook restores it later.
                val caption = captionRestorer?.restoreForMessage(messageId)?.caption
                // Media delete: a pending delete applied by the
                // restorer removed the row — post nothing.
                if (messageDao.findById(messageId) == null) return@runCatchingCancellable
                // A chunk of an incomplete HD/sticker transfer
                // posts nothing; the completing chunk posts the
                // one notification, captioned or with the kind
                // label (🎞️ Video, never the chunk part's 📎).
                val decision = chunkGate?.decisionForMessage(conversationId, messageId)
                if (decision !is ChunkNotificationGate.Decision.Suppress) {
                    val label = (decision as? ChunkNotificationGate.Decision.Complete)?.label
                    notifier.notifyIncoming(
                        address = contenu.expediteur,
                        body = caption ?: label ?: contenu.libelleApercu,
                        messageId = messageId,
                        conversationId = conversationId,
                    )
                }
            }
        }.onFailure { Timber.w(it, "MMS: notification d'arrivee non postee") }
    }

    private suspend fun signalerMediaNonEcrit(contenu: ContenuMmsRecu) {
        runCatchingCancellable {
            failureNotifier.notifyFailure(MmsFailureNotifier.Reason.DOWNLOAD_FAILED, senderAddress = contenu.expediteur)
        }.onFailure { Timber.w(it, "MMS: notification d'echec non postee") }
    }

    /**
     * Round 71 — the MMS ingest key request: a freshly written
     * message whose parts include an encrypted-media part asks
     * its sender for the key NOW, at ingest, instead of waiting
     * for the next thread open (the thread-open trigger in
     * [com.relay.sms.ui.screens.thread.EncryptedMediaBubble]
     * stays untouched — this is its backstop, not its
     * replacement). The key SMS and the MMS deliver
     * independently, so a photo that arrived while the thread
     * was closed sat on "Waiting to decrypt…" until the thread
     * opened; the request goes out with the arrival, so the key
     * is usually already stored when the thread opens. Only a
     * freshly written row triggers it — a duplicate, a retry
     * that completes nothing, or a deleted message has no new
     * part to ask about (and the earlier pass already asked).
     * The requester itself skips a part whose key has already
     * landed and rate-limits to one request per (sender, file)
     * per hour, so a retried PDU or a multi-part MMS never spams
     * the sender — one request per keyless file, no more.
     * Best-effort, like a notification: a failure here must
     * never change the PDU's fate.
     */
    private suspend fun demanderClesManquantes(contenu: ContenuMmsRecu, subId: Int?) {
        runCatchingCancellable {
            for (partie in contenu.parties) {
                if (RelayMediaFilename.isEncryptedPart(partie.mime, partie.name)) {
                    val fileId = RelayMediaFilename.parse(partie.name)
                    if (fileId != null) {
                        mediaKeyRequester.requestMediaKey(contenu.expediteur, fileId, subId)
                    }
                }
            }
        }.onFailure { Timber.w(it, "MMS: media key request at ingest failed") }
    }

    companion object {
        /** [traiterDirect] sentinel: blocked sender, dropped on purpose. */
        const val DIRECT_BLOCKED: Long = -1L
    }
}
