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
import com.relay.sms.domain.e2e.DirectMediaGate
import com.relay.sms.domain.e2e.E2eGroupSendGate
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.e2e.MediaFileInput
import com.relay.sms.domain.mms.MmsAttachment
import com.relay.sms.domain.mms.MmsDispatcher
import com.relay.sms.domain.mms.isChunkedTransferName
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.SendErrorCode
import com.relay.sms.domain.ownnumber.OwnNumberEnsurer
import com.relay.sms.domain.reply.E2eReplyEnvelope
import com.relay.sms.domain.reply.PlainSmsReplyCodec
import com.relay.sms.domain.reply.ReplyQuote
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.OutgoingMessageMirror
import com.relay.sms.domain.sender.SmsSender
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/**
 * Re-dispatches a previously [MessageStatus.FAILED] outgoing message.
 *
 * Idempotence note (audit M-1): when the previous failure was tagged with
 * [SendErrorCode.WATCHDOG_TIMEOUT], the message *may* in fact have been delivered by the radio
 * — we simply never received the sent-broadcast confirmation. Retrying in that case can
 * produce a duplicate SMS at the recipient. We log a clear warning so the dev surfaces this
 * in telemetry; the UI layer is expected to display a confirmation dialog on those retries
 * (covered in v1.1 UX polish, the data side is already wired here).
 *
 * E2E (design §3.4) — retrying an encrypted message re-sends the FULL
 * fragment set with the SAME message id (the receiver dedupes by
 * sender + id + index): the gate re-sends the stored ciphertext bytes
 * when the row still holds them, so the retry is byte-identical to the
 * first attempt. A failed encrypted message is NEVER retried in plain.
 *
 * Round 63 — MMS retry: a failed 1:1 MMS is rebuilt from its stored
 * row + attachments ([reconstruireMms]) and re-dispatched through the
 * same MMS path the first attempt used ([MmsDispatcher.sendMediaMms],
 * [MmsDispatcher.sendVoiceMms] for a voice note), so the PDU encoding,
 * the system-outbox writeback and the async sent-broadcast status
 * updates are identical. The stored files are the durable copies the
 * original send promoted, already compressed under the carrier cap, so
 * nothing is re-encoded. A failed encrypted MMS re-encrypts through
 * [E2eMediaGate] and is NEVER retried plain. A real group-MMS row retries
 * as a group (see [isGroupMmsRow] for how it is told from a group echo,
 * which is still refused: nothing was ever dispatched for the echo itself).
 */
class RetrySendUseCase @Inject constructor(
    private val conversationRepo: ConversationRepository,
    private val sender: SmsSender,
    private val mirror: OutgoingMessageMirror,
    // v1.27.2 (audit de cohérence 2026-08-04) — cf. la garde de liste noire ci-dessous.
    private val blockedRepo: BlockedNumberRepository,
    /**
     * E2E send gate. Default [E2eSendGate.NoOp] keeps the existing
     * tests compiling untouched; Hilt always provides the real gate
     * (bound in `E2eModule`).
     */
    private val e2eGate: E2eSendGate = E2eSendGate.NoOp,
    /**
     * Round 63 — MMS dispatcher. Default [MmsDispatcher.NoOp] keeps
     * the existing tests compiling untouched; Hilt always provides
     * the real sender (bound in `RepositoryModule`).
     */
    private val mmsDispatcher: MmsDispatcher = MmsDispatcher.NoOp,
    /**
     * Round 63 — 1:1 media-encryption gate, same role as in
     * [SendMediaMmsUseCase] / [SendVoiceMmsUseCase]. Default
     * [E2eMediaGate.NoOp] keeps the existing tests compiling
     * untouched; Hilt always provides the real gate (bound in
     * `E2eModule`).
     */
    private val mediaGate: E2eMediaGate = E2eMediaGate.NoOp,
    /**
     * Group media-encryption gate, for retrying an encrypted group MMS
     * through the same preparation as its first send. Default
     * [E2eGroupSendGate.NoOp] keeps tests compiling; Hilt provides the real
     * gate (bound in `E2eModule`).
     */
    private val groupGate: E2eGroupSendGate = E2eGroupSendGate.NoOp,
    /**
     * Own-number guard for a group-MMS retry, same role as in
     * [EnvoyerMessageUseCase]. Default [OwnNumberEnsurer.NoOp].
     */
    private val ownNumberEnsurer: OwnNumberEnsurer = OwnNumberEnsurer.NoOp,
    /** Dynamic MMS payload budget; see [SendMediaMmsUseCase]. */
    private val payloadBudget: com.relay.sms.domain.mms.MmsPayloadBudgetProvider =
        com.relay.sms.domain.mms.MmsPayloadBudgetProvider.Conservative,
    /** Direct media (flags3 bit 2); see [SendMediaMmsUseCase]. */
    private val directGate: DirectMediaGate = DirectMediaGate.NoOp,
) {
    suspend operator fun invoke(messageId: Long): Outcome<Unit> {
        val msg = conversationRepo.findMessageForResend(messageId)
            ?: return Outcome.Failure(AppError.NotFound("message"))
        refusPrealable(msg)?.let { return Outcome.Failure(it) }
        if (SendErrorCode.mayHaveReachedRecipient(msg.errorCode)) {
            Timber.w(
                "Retry of message %d: previous attempt may have reached the recipient",
                messageId,
            )
        }
        return dispatchRetry(msg, messageId)
    }

    /**
     * Round 63 — the rebuild + dispatch tail of [invoke], split out
     * so `invoke` stays under Detekt's ReturnCount cap (4): the
     * rebuild refusal, the attempt lookup, and the final dispatch
     * are three returns here, and `invoke` keeps three of its own.
     * Order is load-bearing: the MMS reconstruction runs BEFORE
     * `resetOutgoingForRetry` — a refusal here (missing attachment
     * file) must leave the row FAILED, not PENDING with no way out.
     */
    private suspend fun dispatchRetry(msg: Message, messageId: Long): Outcome<Unit> {
        // Round 63 — reconstruction MMS AVANT la rétrogradation : un
        // refus ici (fichier joint disparu) doit laisser la ligne en
        // FAILED, pas en PENDING sans issue.
        val mmsRebuild = if (msg.type == Message.Type.MMS) {
            when (val loaded = reconstruireMms(msg)) {
                is Outcome.Success -> loaded.value
                is Outcome.Failure -> return Outcome.Failure(loaded.error)
            }
        } else {
            null
        }
        // v1.26.1 (audit M8) — rétrogradation DÉLIBÉRÉE : `updateOutgoingStatus` est désormais
        // monotone et refuserait ce retour en arrière depuis `FAILED`.
        //
        // v1.28.3 (F23) — et c'est précisément cette rétrogradation qui rouvrait la porte. En
        // ramenant la ligne au bas de l'échelle monotone, elle rendait de nouveau applicable
        // l'accusé TARDIF de la tentative précédente : un `FAILED` en retard d'une minute
        // écrivait `3`, sommet de l'échelle, que le succès réel de cette nouvelle tentative ne
        // pouvait plus jamais promouvoir — bulle rouge définitive sur un message reçu. La
        // rétrogradation ouvre donc désormais une TENTATIVE numérotée, et c'est ce numéro que
        // l'on transmet à la pile téléphonie pour que ses accusés soient reconnaissables.
        val attempt = mirror.resetOutgoingForRetry(messageId)
            ?: return Outcome.Failure(AppError.NotFound("message"))
        return if (mmsRebuild != null) {
            dispatchMms(msg, messageId, attempt, mmsRebuild)
        } else {
            dispatcher(msg, messageId, attempt)
        }
    }

    /**
     * Les refus qui précèdent toute écriture, regroupés en une décision — comme
     * `refusPrealable` dans les trois use cases d'envoi. Tous deux sont posés AVANT
     * `resetOutgoingForRetry` : rétrograder puis refuser laisserait la ligne en `PENDING`, ni
     * envoyée ni en échec.
     *
     * 1. **Group rows: the echo is refused, a real group MMS retries as a
     *    group.** The echo carries the member list as its address and was
     *    never dispatched itself — nothing must be sent to "a;b" for it.
     *    A group-MMS row carries the same address shape but IS the dispatch;
     *    [isGroupMmsRow] tells them apart, and its retry re-dispatches one
     *    MMS to the members (blocked members excluded, own number ensured,
     *    exactly like the first group send).
     * 2. **v1.27.2 (audit de cohérence 2026-08-04) — la liste noire garde aussi le RENVOI.** Les
     *    trois chemins d'envoi la consultent ; ce quatrième ne le faisait pas : bloquer un
     *    correspondant puis toucher une bulle rouge antérieure ré-émettait vers le numéro tout
     *    juste bloqué. Inconditionnelle, comme l'est en pratique celle des trois jumeaux.
     *    v1.28.3 (F21) — erreur TYPÉE, pour que l'écran puisse dire pourquoi rien ne repart.
     *
     * Round 63 — le refus MMS historique (audit global B-1) n'existe plus : un MMS 1-à-1 en
     * échec est reconstruit depuis le stockage et renvoyé par [dispatchMms]. Les refus MMS
     * restants sont posés ailleurs : fichier joint manquant dans [reconstruireMms] (AVANT la
     * rétrogradation), message chiffré non re-chiffrable dans [dispatchMmsChiffre] (après —
     * mais la branche d'échec partagée remet alors la ligne en FAILED).
     */
    private suspend fun refusPrealable(msg: Message): AppError? {
        if (';' in msg.address && !isGroupMmsRow(msg)) {
            Timber.i("Retry refused: message %d is a group echo row", msg.id)
            return AppError.GroupEchoRetryUnsupported
        }
        // Blocked members are excluded from a group retry (as on the first
        // group send); the retry is refused only when nobody is left.
        if (retryRecipients(msg).isEmpty()) {
            Timber.i("Retry refused: every recipient is blocked")
            return AppError.RecipientBlocked
        }
        if (isGroupMmsRow(msg) && !ownNumberEnsurer.ensureForGroupSend()) {
            return AppError.OwnNumberMissing
        }
        return null
    }

    /**
     * A real group-MMS dispatch row, as opposed to a group echo copy. Both
     * carry the `a;b` member list, but the dispatch row is type MMS and
     * either still holds its system row id (every async failure and the
     * watchdog keep it) or is text-only — an echo of a group text is type
     * SMS, and an echo of group media carries attachments with no system
     * row. The one shape that stays refused is a group-media dispatch that
     * failed synchronously before its system row existed: indistinguishable
     * from a media echo, so it keeps the safe refusal.
     */
    private fun isGroupMmsRow(msg: Message): Boolean =
        ';' in msg.address &&
            msg.type == Message.Type.MMS &&
            (msg.mmsSystemId != null || msg.attachmentsCount == 0)

    /** The members a retry may dispatch to: the row's recipients minus blocked ones. */
    private suspend fun retryRecipients(msg: Message): List<String> =
        msg.address.split(';').filter { it.isNotBlank() && !blockedRepo.isBlocked(it) }

    private suspend fun dispatcher(msg: Message, messageId: Long, attempt: Int): Outcome<Unit> {
        // E2E — the mirror holds the PLAINTEXT for an encrypted message;
        // the gate re-sends the stored ciphertext bytes (same fragment
        // set, same id) and never falls back to plain. A plain message
        // keeps the historical path byte-identically.
        val result = if (msg.encrypted) {
            // Item 7 — a retry of an encrypted reply re-encrypts
            // the ENVELOPE (not the bare body) when the stored
            // bytes are gone: the fresh encrypt must stay a
            // TEXT_REPLY, or the peer would receive the reply text
            // with no quote. The normal path re-sends the stored
            // bytes, which carry their own type — this only covers
            // the corrupt-row fallback. Scoped to non-blank bodies:
            // an encrypted GROUP send's per-member sentinel rows
            // carry an empty body, and their fallback keeps today's
            // behaviour (a 1:1 TEXT re-encrypt — group retries are
            // refused for the echo row already).
            // Edit/delete — a retry preserves the message's stable
            // UUID: the stored-ciphertext path re-sends the exact
            // identified envelope, and this re-encrypt fallback
            // rebuilds the SAME envelope (same id, same revision)
            // instead of minting a new identity the peer could
            // never edit/delete against the original. A row with
            // no id (legacy send) retries legacy, as before.
            val identifiedId = msg.e2eMessageId
                ?.takeIf { E2eMessageMutationCodec.isValidMessageId(it) }
            val envelope = if (msg.body.isNotBlank()) {
                msg.replyToMessageId?.let { targetId ->
                    runCatching { conversationRepo.findMessageById(targetId) }.getOrNull()?.let {
                        E2eReplyEnvelope.encode(
                            ReplyQuote(it.address, it.body),
                            msg.body,
                            identifiedId,
                        )
                    }
                }
            } else {
                null
            }
            val identified = if (envelope == null && identifiedId != null &&
                msg.body.isNotBlank()
            ) {
                E2eMessageMutationCodec.encodeIdentified(
                    identifiedId,
                    rev = msg.editRevision,
                    at = msg.editedAt ?: msg.date,
                    body = msg.body,
                )
            } else {
                null
            }
            e2eGate.sendEncrypted(
                localMessageId = messageId,
                address = msg.address,
                body = envelope ?: identified ?: msg.body,
                date = msg.date,
                subId = msg.subId,
                requestDeliveryReport = false,
                attempt = attempt,
                payloadType = when {
                    envelope != null -> E2ePayloadType.TEXT_REPLY
                    identified != null -> E2ePayloadType.IDENTIFIED_TEXT
                    else -> E2ePayloadType.TEXT
                },
            )
        } else {
            sender.send(messageId, msg.address, retryReplyBlock(msg, msg.body), msg.subId, attempt = attempt)
        }
        return when (result) {
            is Outcome.Success -> Outcome.Success(Unit)
            is Outcome.Failure -> echecApresRemise(messageId, attempt, result)
        }
    }

    /**
     * Round 63 — renvoi d'un MMS reconstruit. Même remise que le
     * premier envoi ([MmsDispatcher.sendMediaMms], ou
     * [MmsDispatcher.sendVoiceMms] pour une note vocale en clair),
     * donc même PDU, même writeback OUTBOX, même accusé asynchrone
     * via `MmsSentReceiver`.
     *
     * Pas de numéro de tentative transmis au dispatcher : l'accusé
     * MMS n'a pas besoin du `requestCode` numéroté de F23 côté SMS —
     * `MmsSentReceiver` écarte un accusé tardif en confrontant le
     * `mmsSystemId` du broadcast à celui persisté en Room, et
     * `dispatchMms` supprime la row système précédente avant d'en
     * insérer une nouvelle. `requestDeliveryReport = false` comme le
     * renvoi SMS : rien dans l'app ne consomme les accusés de
     * remise MMS, le SENT vient du broadcast d'envoi dans les deux
     * cas.
     */
    private suspend fun dispatchMms(
        msg: Message,
        messageId: Long,
        attempt: Int,
        rebuild: MmsRebuild,
    ): Outcome<Unit> {
        // A chunked-transfer chunk re-encrypts on retry even if
        // its row is not flagged encrypted (a row minted before
        // chunks refused plain): dispatchMmsChiffre refuses rather
        // than ever dispatching the chunk plain.
        val chunked = rebuild.attachments.any { isChunkedTransferName(it.file.name) }
        // A group-MMS row re-dispatches to its members (blocked excluded);
        // a 1:1 row to its one address. refusPrealable already refused the
        // all-blocked case, so this list is non-empty here.
        val recipients = retryRecipients(msg)
        val result = if (msg.encrypted || chunked) {
            dispatchMmsChiffre(msg, rebuild, recipients)
        } else if (rebuild.isVoice && recipients.size == 1) {
            val audio = rebuild.attachments.single()
            mmsDispatcher.sendVoiceMms(
                localMessageId = messageId,
                recipients = recipients,
                audioFile = audio.file,
                mimeType = audio.mimeType,
                subId = msg.subId,
                requestDeliveryReport = false,
            )
        } else {
            mmsDispatcher.sendMediaMms(
                localMessageId = messageId,
                recipients = recipients,
                attachments = rebuild.attachments,
                textBody = rebuild.textBody?.let { retryReplyBlock(msg, it) },
                subId = msg.subId,
                requestDeliveryReport = false,
            )
        }
        return when (result) {
            is Outcome.Success -> Outcome.Success(Unit)
            is Outcome.Failure -> echecApresRemise(messageId, attempt, result)
        }
    }

    /**
     * Item 7 — a plain retry re-sends the reply block, not the
     * bare text: the mirror row holds the reply text without the
     * scaffolding, so the block is rebuilt from the quoted target
     * (looked up by the row's [Message.replyToMessageId]). An
     * encrypted message never reaches here — it re-sends its
     * stored ciphertext bytes (see [dispatcher]). A missing
     * target (or a lookup failure) falls back to the stored body:
     * the retry still goes out, just without the quote. The
     * signature, when the stored body carries one, lands inside
     * the block — the peer reads it as part of the reply text.
     */
    private suspend fun retryReplyBlock(msg: Message, body: String): String {
        val targetId = msg.replyToMessageId ?: return body
        val target = runCatching { conversationRepo.findMessageById(targetId) }.getOrNull()
            ?: return body
        return PlainSmsReplyCodec.encode(ReplyQuote(target.address, target.body), body)
    }

    /**
     * Round 63 — renvoi d'un MMS chiffré : même préparation que le
     * premier envoi ([E2eMediaGate.prepareMediaSend] sur les fichiers
     * PLAINTEXTE stockés — la ligne miroir les garde, comme côté
     * texte), puis remise des parties chiffrées. Un message chiffré
     * n'est JAMAIS renvoyé en clair : `Plain` (pair plus chiffré)
     * comme `FallbackToPlain` (chiffrement en échec) refusent avec le
     * message habituel au lieu d'émettre. `Refuse` (chiffré au-dessus
     * du plafond) échoue avec le motif du gate, comme au premier
     * envoi.
     */
    private suspend fun dispatchMmsChiffre(
        msg: Message,
        rebuild: MmsRebuild,
        recipients: List<String>,
    ): Outcome<Unit> {
        if (recipients.size > 1) return dispatchGroupMmsChiffre(msg, rebuild, recipients)
        // Voix : pas de plafond au premier envoi (SendVoiceMmsUseCase),
        // on n'en met pas au renvoi non plus ; média : le plafond 300 Ko
        // du premier envoi (SendMediaMmsUseCase).
        val cap = if (rebuild.isVoice) {
            Long.MAX_VALUE
        } else {
            maxOf(
                SendMediaMmsUseCase.MAX_PAYLOAD_BYTES,
                payloadBudget.payloadBudgetBytes(msg.subId),
            )
        }
        val prepared = mediaGate.prepareMediaSend(
            address = msg.address,
            files = rebuild.attachments.map { MediaFileInput(it.file, it.mimeType) },
            maxTotalBytes = cap,
            date = msg.date,
            subId = msg.subId,
            // Round 69 — the stored caption re-encrypts with the
            // first file's fresh key, exactly like the first send
            // (the mirror row keeps the plaintext sender copy).
            caption = rebuild.textBody,
            // Media delete — reuse the row's stable UUID so the
            // retry names the same message on the receiver.
            messageId = msg.e2eMessageId,
        )
        return when (prepared) {
            is E2eMediaGate.PrepareResult.Encrypted -> {
                if (prepared.messageId != msg.e2eMessageId) {
                    mirror.stampE2eMessageId(msg.id, prepared.messageId)
                }
                try {
                    // Direct media first when the gate deferred
                    // the key SMS (a retry is a fresh attempt;
                    // chunks already acked direct are not
                    // re-sent, only this row's parts move).
                    val directOutcome = tryDirectMediaDispatch(
                        directGate = directGate,
                        mirror = mirror,
                        prepared = prepared,
                        address = msg.address,
                        localMessageId = msg.id,
                        plaintext = rebuild.attachments.map {
                            com.relay.sms.domain.mms.MediaAttachmentSpec(
                                it.file,
                                it.mimeType,
                            )
                        },
                        caption = rebuild.textBody,
                        dateMs = msg.date,
                        subId = msg.subId,
                    )
                    directOutcome ?: mmsDispatcher.sendMediaMms(
                        localMessageId = msg.id,
                        recipients = recipients,
                        attachments = prepared.attachments,
                        textBody = null,
                        subId = msg.subId,
                        requestDeliveryReport = false,
                    )
                    // Voix chiffrée : sendMediaMms, pas sendVoiceMms
                    // — ce dernier force le genre AUDIO dans le SMIL,
                    // alors que la partie chiffrée est un octet-stream
                    // OTHER (cf. SendVoiceMmsUseCase).
                    // Round 69 — an encrypted re-send carries NO
                    // plain caption: it rides the first file's key
                    // message, like the first send.
                } finally {
                    // Les fichiers chiffrés sont lus par le builder
                    // pendant la remise ; après, ils sont morts.
                    prepared.attachments.forEach { runCatching { it.file.delete() } }
                }
            }
            is E2eMediaGate.PrepareResult.Refuse ->
                Outcome.Failure(AppError.Validation(prepared.message))
            is E2eMediaGate.PrepareResult.Plain,
            E2eMediaGate.PrepareResult.FallbackToPlain,
            -> {
                Timber.w(
                    "MMS retry refused: encrypted message %d cannot re-encrypt, never plain",
                    msg.id,
                )
                Outcome.Failure(AppError.MmsRetryUnsupported)
            }
        }
    }

    /**
     * Encrypted group-MMS retry: same preparation as the first group send
     * ([E2eGroupSendGate.prepareGroupMediaSend] — fresh per-file keys wrapped
     * in the sender key, caption riding the first key message, no plain text
     * part). A group that can no longer encrypt refuses; an encrypted group
     * message is NEVER retried plain.
     */
    private suspend fun dispatchGroupMmsChiffre(
        msg: Message,
        rebuild: MmsRebuild,
        recipients: List<String>,
    ): Outcome<Unit> {
        val prepared = groupGate.prepareGroupMediaSend(
            memberAddresses = recipients,
            files = rebuild.attachments.map { MediaFileInput(it.file, it.mimeType) },
            maxTotalBytes = maxOf(
                SendMediaMmsUseCase.MAX_PAYLOAD_BYTES,
                payloadBudget.payloadBudgetBytes(msg.subId),
            ),
            date = msg.date,
            subId = msg.subId,
            caption = rebuild.textBody,
            messageId = msg.e2eMessageId,
        )
        return when (prepared) {
            is E2eGroupSendGate.GroupMediaPrepareResult.Encrypted -> {
                if (prepared.messageId != msg.e2eMessageId) {
                    mirror.stampE2eMessageId(msg.id, prepared.messageId)
                }
                try {
                    mmsDispatcher.sendMediaMms(
                        localMessageId = msg.id,
                        recipients = recipients,
                        attachments = prepared.attachments,
                        textBody = null,
                        subId = msg.subId,
                        requestDeliveryReport = false,
                    )
                } finally {
                    prepared.attachments.forEach { runCatching { it.file.delete() } }
                }
            }
            is E2eGroupSendGate.GroupMediaPrepareResult.Refuse ->
                Outcome.Failure(AppError.Validation(prepared.message))
            E2eGroupSendGate.GroupMediaPrepareResult.Plain -> {
                Timber.w(
                    "Group MMS retry refused: encrypted message %d cannot re-encrypt, never plain",
                    msg.id,
                )
                Outcome.Failure(AppError.MmsRetryUnsupported)
            }
        }
    }

    /**
     * Round 63 — échec synchrone, partagé par les deux dispatchers :
     * cet échec-ci est bien celui de la tentative qu'on vient
     * d'ouvrir, et il ne doit pas s'appliquer si une relance l'a déjà
     * remplacée.
     */
    private suspend fun echecApresRemise(
        messageId: Long,
        attempt: Int,
        result: Outcome.Failure,
    ): Outcome<Unit> {
        mirror.updateOutgoingStatus(
            messageId,
            MessageStatus.FAILED,
            errorCode = SendErrorCode.SYNCHRONOUS,
            attempt = attempt,
        )
        return result
    }

    /**
     * Round 63 — reconstruit un MMS en échec depuis sa ligne stockée
     * + ses pièces jointes durables. Les fichiers sont ceux que
     * l'envoi d'origine a promus en stockage durable (déjà
     * recompressés sous le plafond opérateur par l'UI) : on les
     * réutilise tels quels, sans ré-encoder — même destinataire,
     * même légende, mêmes octets.
     *
     * Refus, sans rien envoyer ni envoyer à moitié : un fichier
     * joint disparu du disque (ou vide) refuse avec le message « ne
     * peut pas être renvoyé » existant — un MMS partiel mentirait
     * sur ce qui est parti.
     */
    private suspend fun reconstruireMms(msg: Message): Outcome<MmsRebuild> {
        val stored = conversationRepo.findAttachmentsForMessage(msg.id)
        if (stored.isEmpty() && msg.body.isBlank()) {
            Timber.i("MMS retry refused: message %d has no attachments and no text to rebuild", msg.id)
            return Outcome.Failure(AppError.MmsRetryUnsupported)
        }
        val missing = stored.firstOrNull { File(it.localUri).let { f -> !f.exists() || f.length() == 0L } }
        if (missing != null) {
            Timber.w("MMS retry refused: attachment file missing for message %d", msg.id)
            return Outcome.Failure(AppError.MmsRetryUnsupported)
        }
        val isVoice = isVoiceRow(msg, stored)
        return Outcome.Success(
            MmsRebuild(
                attachments = stored.map { a ->
                    MmsAttachment(
                        file = File(a.localUri),
                        mimeType = a.mimeType,
                        kind = when {
                            a.mimeType.startsWith("image/", ignoreCase = true) -> MmsAttachment.Kind.IMAGE
                            a.mimeType.startsWith("video/", ignoreCase = true) -> MmsAttachment.Kind.VIDEO
                            a.mimeType.startsWith("audio/", ignoreCase = true) -> MmsAttachment.Kind.AUDIO
                            else -> MmsAttachment.Kind.OTHER
                        },
                    )
                },
                isVoice = isVoice,
                // Le corps d'une ligne vocale est l'aperçu « 🎤 m:ss »
                // écrit par le miroir, pas une légende : l'envoyer
                // comme partie texte afficherait une ligne parasite
                // chez le destinataire.
                textBody = if (isVoice) null else msg.body.ifBlank { null },
            ),
        )
    }

    /**
     * Round 63 — une ligne vocale : une seule pièce jointe audio, et
     * le corps est l'aperçu « 🎤 m:ss » du miroir (même format que
     * `formatDurationLabel`), pas une légende saisie. Sans ce test,
     * le renvoi vocal repartirait avec son aperçu en partie texte.
     */
    private fun isVoiceRow(msg: Message, stored: List<Attachment>): Boolean {
        if (stored.size != 1) return false
        val audio = stored.first()
        val durationMs = audio.durationMs ?: return false
        if (!audio.isAudio) return false
        val totalSec = (durationMs / 1000).coerceAtLeast(0)
        return msg.body == "🎤 %d:%02d".format(totalSec / 60, totalSec % 60)
    }

    /** Round 63 — un MMS reconstruit, prêt à repartir. */
    private data class MmsRebuild(
        val attachments: List<MmsAttachment>,
        val isVoice: Boolean,
        val textBody: String?,
    )
}
