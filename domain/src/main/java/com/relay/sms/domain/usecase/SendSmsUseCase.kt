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
import com.relay.sms.domain.e2e.E2eGroupSendGate
import com.relay.sms.domain.e2e.E2eMessageMutationCodec
import com.relay.sms.domain.e2e.E2ePayloadType
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.e2e.FirstTextMarker
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.SendReport
import com.relay.sms.domain.reply.E2eReplyEnvelope
import com.relay.sms.domain.reply.PlainSmsReplyCodec
import com.relay.sms.domain.reply.ReplyQuote
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.OutgoingMessageMirror
import com.relay.sms.domain.sender.DefaultSmsAppChecker
import com.relay.sms.domain.sender.SentSmsRecorder
import com.relay.sms.domain.sender.SmsSender
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import kotlinx.coroutines.flow.first
import timber.log.Timber
import javax.inject.Inject

/**
 * Public API for sending a text SMS.
 *
 * Performs (in order):
 *  1. Default-SMS-app guard
 *  2. Blocked-number guard for each recipient
 *  3. Optional signature append from settings
 *  4. For each recipient: insert sent row in Android provider, mirror in Room, dispatch SmsManager
 *
 * For multi-recipient broadcasts each recipient becomes its own row (one private SMS each).
 *
 * E2E (design §3.4) — a 1:1 text-only send to an ENCRYPTED peer goes out
 * encrypted: the decision is taken at the top of [invoke] (before the
 * multi-recipient fan-out), the mirror row holds the plaintext with
 * `encrypted = 1`, and the fragments go out through the normal
 * [SmsSender] path with the plaintext never touching the system sent
 * box. A 1:1 send to a peer that is not ENCRYPTED triggers a probe in
 * the background and sends plain. A 1:1 reaction ([e2ePayloadType] is
 * [E2ePayloadType.REACTION]) encrypts as a reaction payload instead of
 * leaking as plain SMS.
 * A message over the 8,000-character encrypted cap is REFUSED — never
 * silently sent plain.
 *
 * E2E groups (design §13) — a group text encrypts when EVERY member is
 * ENCRYPTED + group-capable: the same fragment set fans out to each
 * member as individual SMS (regardless of the group-MMS setting — the
 * router routes encrypted groups to this path). Round 60 (r): each
 * member's mirror row is a HIDDEN tracking sentinel (empty mirror body,
 * `hidden = 1` — like the reaction sentinels), NOT a visible message:
 * a 1:1 row carrying the group plaintext rendered as an ordinary sent
 * 1:1 message in each member's thread, although only ciphertext
 * fragments of a group message go out to them. The group echo carries
 * the plaintext with `encrypted = 1` and is the only visible row. A
 * group that is not fully encrypted sends plain (its members get a
 * background probe); an over-cap or failed encryption fails the send —
 * the group thread gets a FAILED echo, never a plain send. Group MMS
 * and group media stay plain; group reactions encrypt when the group
 * is encrypted (round 54) — a reaction that fails to encrypt fails
 * visibly with NO failed echo (the tapback text must never paint as a
 * bubble).
 */
class SendSmsUseCase @Inject constructor(
    private val defaultAppManager: DefaultSmsAppChecker,
    private val sentSmsRecorder: SentSmsRecorder,
    private val sender: SmsSender,
    private val mirror: OutgoingMessageMirror,
    private val blockedRepo: BlockedNumberRepository,
    private val settings: AppSettingsSource,
    /**
     * E2E send gate. Default [E2eSendGate.NoOp] keeps the existing
     * `:domain` tests compiling untouched; Hilt always provides the
     * real gate (bound in `E2eModule`).
     */
    private val e2eGate: E2eSendGate = E2eSendGate.NoOp,
    /**
     * E2E groups (design §13) — the encrypted-group send gate.
     * Default [E2eGroupSendGate.NoOp] keeps the existing `:domain`
     * tests compiling untouched (every group sends plain, exactly
     * as before); Hilt always provides the real gate (bound in
     * `E2eModule`).
     */
    private val groupGate: E2eGroupSendGate = E2eGroupSendGate.NoOp,
) {
    private val envoi = EnvoiParDestinataire(blockedRepo, mirror)

    /**
     * Les trois gardes qui precedent toute ecriture, regroupes en une seule decision.
     *
     * Factorises en v1.28.3 (F21) : l'ajout d'une issue distinguant « tous bloques » d'une panne
     * de telephonie portait `invoke` a cinq sorties. Les regrouper vaut mieux que d'excuser le
     * compte — ces trois refus repondent tous a la meme question, « a-t-on le droit d'envoyer ».
     */
    private fun refusPrealable(recipients: List<PhoneAddress>, body: String): AppError? = when {
        !defaultAppManager.isDefault() -> AppError.NotDefaultSmsApp
        recipients.isEmpty() -> AppError.Validation("no recipients")
        body.isBlank() -> AppError.Validation("body is blank")
        else -> null
    }

    suspend operator fun invoke(
        recipients: List<PhoneAddress>,
        body: String,
        subId: Int? = null,
        /**
         * Optional contextual-reply target (#8). When non-null, the persisted outgoing row is
         * tagged with this local message id so the UI can render the quoted excerpt above the
         * bubble. The replied-to row is **not** required to exist in the same conversation; we
         * tolerate dangling refs (deleted source) at the UI layer.
         */
        replyToMessageId: Long? = null,
        /**
         * Item 7 — the reply snapshot (quoted sender + text), from
         * the composer's armed reply target. The mirror row needs
         * only [replyToMessageId] (the target is local); the wire
         * needs the snapshot: a plain send carries the visible
         * block ([PlainSmsReplyCodec.encode]), an encrypted send
         * carries the envelope ([E2eReplyEnvelope.encode]) under
         * the `TEXT_REPLY` payload type. Null = not a reply.
         */
        replyQuote: ReplyQuote? = null,
        /**
         * v1.3.1 — quand `false`, on n'ajoute PAS la signature utilisateur au corps. Default
         * `true` pour la compatibilité ascendante (envois texte/médias standards). Mis à
         * `false` par [SendReactionUseCase] : un emoji de réaction doit rester un emoji seul,
         * sinon (a) le SMS bascule en multi-part = facturation ×2/×3, (b) le destinataire
         * reçoit "❤️\n--\nPat" qui pollue le fil et casse la sémantique "réaction".
         */
        appendSignature: Boolean = true,
        /**
         * v1.4.1 — when non-null, overrides what the Room mirror stores as the row's
         * `body` (the on-wire SMS body sent via `SmsManager` and mirrored into the
         * system inbox `content://sms` remains the regular [body] / `finalBody`,
         * untouched). Used by [SendReactionUseCase] to send a Tapback reaction to
         * the correspondent while NOT painting a redundant outgoing text bubble in
         * the reactor's own thread — the empty `""` row is filtered out at the DAO
         * `observeForConversation` query level. Default `null` = mirror the wire
         * body as-is (regular text SMS).
         */
        localMirrorBody: String? = null,
        /**
         * v1.28.3 (groupes) — `true` quand l'envoi est fait DEPUIS un fil de groupe : une copie
         * locale est alors écrite dans ce fil, cf. [OutgoingMessageMirror.upsertGroupEcho].
         * Volontairement opt-in : le Safety call et le mode urgence envoient aussi à plusieurs,
         * sans qu'un « groupe » doive apparaître dans la liste.
         */
        echoInGroup: Boolean = false,
        /**
         * Slice 3 — clé d'idempotence d'un envoi fait depuis un appareil lié. Une seule ligne
         * la porte : l'écho de groupe quand il y en a un, sinon la ligne du destinataire
         * unique. Jamais sur plusieurs lignes — la colonne porte un index UNIQUE, et deux
         * lignes avec la même clé feraient échouer l'insertion (IGNORE → id -1).
         */
        clientMessageId: String? = null,
        /**
         * E2E (design §3.2) — the payload kind when this send goes out
         * encrypted. [E2ePayloadType.TEXT] (the default) is an ordinary
         * message; [E2ePayloadType.REACTION] is a reaction, passed only
         * by [SendReactionUseCase] after it has established that the
         * reaction is single-target in a 1:1 conversation — or that
         * the reaction is in an encrypted group (all members, via
         * [groupSendPlan]). A reaction payload encrypts the formatted
         * tapback body; the receiver folds it onto its target instead
         * of showing a bubble.
         */
        e2ePayloadType: E2ePayloadType = E2ePayloadType.TEXT,
    ): Outcome<SendReport> {
        refusPrealable(recipients, body)?.let { return Outcome.Failure(it) }

        // Audit H3 (v1.14.8) — on évite `flow.first()` sur CHAQUE envoi (ouverture DataStore +
        // désérialisation, 5-15 ms).
        //
        // v1.27.2 — mais pas via `state.value`, qui rend les valeurs PAR DÉFAUT tant que le
        // processus n'est pas hydraté. Cet envoi n'est pas toujours déclenché depuis l'interface :
        // le Safety call et le mode urgence passent ici depuis un worker réveillé à froid, et la
        // réponse rapide depuis une notification aussi. On y lisait alors `defaultSubId = null`
        // — le SMS d'urgence partait de la SIM système au lieu de celle choisie, donc d'un autre
        // numéro que celui que les contacts reconnaissent — et une signature vide.
        //
        // [AppSettingsSource.hydratedOrNull] ne coûte rien quand le processus est chaud, ce qui
        // reste le cas de tous les envois faits depuis l'interface.
        //
        // Repli sur les valeurs par défaut si les réglages sont illisibles : ici elles ne
        // dégradent que du confort (pas de signature, SIM système, pas d'accusé de réception).
        // Refuser l'envoi coûterait le message lui-même — y compris un message d'urgence.
        val s = settings.hydratedOrNull() ?: AppSettings()
        val signature = s.conversations.signature?.takeIf { it.isNotBlank() }
        val signatureSuffix = if (appendSignature && signature != null) "\n--\n$signature" else ""
        val finalBody = "$body$signatureSuffix"
        // Item 7 — the wire forms of a reply. A plain send carries
        // the visible block around the UNSIGNED body, the signature
        // going after the closing separator (so the block stays
        // parseable and the signature stays visible); an encrypted
        // send carries the envelope around the FINAL body (the peer
        // stores the same text the sender's mirror row holds). The
        // mirror row itself always keeps [finalBody] + the id.
        val plainWireBody = replyQuote?.let {
            PlainSmsReplyCodec.encode(it, body) + signatureSuffix
        } ?: finalBody
        val e2eBody = replyQuote?.let { E2eReplyEnvelope.encode(it, finalBody) } ?: finalBody
        val effectivePayloadType =
            if (replyQuote != null && e2ePayloadType == E2ePayloadType.TEXT) {
                E2ePayloadType.TEXT_REPLY
            } else {
                e2ePayloadType
            }
        val deliveryReports = s.sending.deliveryReports
        val effectiveSubId = subId ?: s.sending.defaultSubId

        // E2E (design §3.4 + §2.4) — the encryption decision for a 1:1
        // send, taken BEFORE the fan-out. A 1:1 text (`localMirrorBody
        // == null`) or a 1:1 reaction (`e2ePayloadType == REACTION`,
        // which only SendReactionUseCase passes, and only once it has
        // established single-target + 1:1 conversation) consults the
        // gate; multi-recipient sends consult the GROUP gate instead
        // (below — [groupSendPlan], which also admits group
        // reactions), and any other reaction never encrypts, but a
        // 1:1 reaction still triggers a probe (sending to the thread
        // is intent to talk). A peer that is not ENCRYPTED gets a
        // background probe and a plain send; an over-cap encrypted
        // send is refused here, before any row is written — never
        // silently sent plain.
        val singleRecipient = recipients.singleOrNull()
        val e2eDecision =
            if (singleRecipient != null &&
                (localMirrorBody == null || e2ePayloadType == E2ePayloadType.REACTION)
            ) {
                // Item 7 — the decision sees the ENVELOPE body, so
                // the 8,000-character cap covers the snapshot too.
                e2eGate.decideSend(singleRecipient.raw, e2eBody)
            } else {
                null
            }
        // Edit/delete — the wire form actually dispatched. It
        // starts as the legacy form above; an ENCRYPTED decision
        // for a peer that declared edit/delete capability
        // upgrades an ordinary text to an identified envelope
        // (or a reply envelope carrying the id), minting the
        // stable UUID the visible row will store. A peer without
        // the capability — and a reaction, which is never
        // identified — keeps the legacy payload byte-identically,
        // so an old build never receives an unknown type. An
        // identified envelope that would push the plaintext over
        // the cap also stays legacy: the message still sends, it
        // just cannot be edited or deleted for everyone.
        val now = System.currentTimeMillis()
        val wireForm = identifiedWireForm(
            capable = (e2eDecision as? E2eSendGate.Decision.Encrypted)
                ?.editDeleteCapable == true,
            compactBinaryCapable = (e2eDecision as? E2eSendGate.Decision.Encrypted)
                ?.compactBinaryCapable == true,
            localMirrorBody = localMirrorBody,
            payloadType = effectivePayloadType,
            replyQuote = replyQuote,
            finalBody = finalBody,
            legacyBody = e2eBody,
            identifiedType = E2ePayloadType.IDENTIFIED_TEXT,
            now = now,
        )
        val wireBody = wireForm.body
        val wireBytes = wireForm.bytes
        val wirePayloadType = wireForm.payloadType
        val e2eMessageId = wireForm.e2eMessageId
        val e2eEncrypted = when (e2eDecision) {
            is E2eSendGate.Decision.Encrypted -> true
            E2eSendGate.Decision.RefuseOverCap -> return Outcome.Failure(
                AppError.Validation("message too long to send encrypted"),
            )
            E2eSendGate.Decision.Plain -> {
                // Plain implies a single recipient (the decision is only
                // consulted for one); the safe call is for the compiler.
                singleRecipient?.let { e2eGate.probeForSend(it.raw, effectiveSubId) }
                false
            }
            null -> {
                if (singleRecipient != null) {
                    e2eGate.probeForSend(singleRecipient.raw, effectiveSubId)
                }
                false
            }
        }

        // First-text marker (Kristin, 2026-12-05) — the first plain
        // 1:1 text this install sends to a not-yet-connected peer
        // carries the lookalike first letter ([FirstTextMarker]) so
        // a receiving Relay auto-connects without blind probing.
        // Ordinary texts only: no groups (single recipient, no group
        // echo), no encrypted sends (Plain decision), no reactions
        // or replies, and `appendSignature` separates ordinary sends
        // from the safety-call / emergency / "I'm OK" texts, which
        // pass false and must go out byte-identical. Every ordinary
        // path funnels through here — thread, scheduled, notification
        // reply, and desktop/tablet sends via the hub — so the claim
        // is once per peer across all of them. Only the WIRE body is
        // marked: the mirror row and the system sent box keep the
        // user's own text. An unsuitable body (URL, code, quote)
        // marks nothing and consumes no claim.
        val markerClaim = firstTextMarkerClaim(
            recipient = singleRecipient,
            decision = e2eDecision,
            localMirrorBody = localMirrorBody,
            payloadType = effectivePayloadType,
            replyQuote = replyQuote,
            appendSignature = appendSignature,
            echoInGroup = echoInGroup,
            finalBody = finalBody,
        )
        val markedWireBody = markerClaim?.second
        val dispatchedPlainBody = markedWireBody ?: plainWireBody

        // v1.28.3 (F21) — un destinataire bloqué laisse une TRACE, dans le miroir local
        // UNIQUEMENT : rien n'est parti, et écrire chez le fournisseur système une ligne
        // « envoyée » qui ne l'est pas mentirait aux autres applications SMS de l'appareil. Le
        // `telephonyUri` reste donc `null`. Statut posé en deux temps par l'aide :
        // `upsertOutgoingSms` n'écrit pas de code d'erreur, et la promotion monotone refuserait
        // ensuite d'en poser un sur une ligne déjà au sommet de l'échelle.
        // v1.28.4 — boucle, écho et verdict vivent dans [EnvoiParDestinataire].
        //
        // ⚠️ v1.28.12 (audit de cohérence, C1) — **le paramètre `respectBlocklistOnIncoming` a
        // été RETIRÉ de la signature.** Il commandait le `if` de blocage dans les trois copies de
        // la boucle d'envoi ; la factorisation de la v1.28.4 a réuni ces copies ici, où le
        // blocage est désormais INCONDITIONNEL — et elle a nettoyé la signature des deux jumeaux
        // MMS, mais pas celle-ci. Le paramètre survivait donc seul, sans KDoc, sans appelant
        // (une seule occurrence dans tout le dépôt : sa propre déclaration) et sans le moindre
        // effet.
        //
        // Aucun trou de sécurité : le comportement du défaut `true` — bloquer — est le seul qui
        // se soit jamais exécuté. Mais quelqu'un qui écrirait un jour
        // `invoke(..., respectBlocklistOnIncoming = false)` croirait tenir un levier, et
        // enverrait à un numéro bloqué sans que rien ne l'avertisse. Ce dépôt retire ces
        // drapeaux morts plutôt que de les laisser décorer une signature — quatre précédents,
        // dont `AdvancedSettings.isDefaultSmsApp` ce matin même.
        //
        // Si un vrai besoin de contournement apparaît, il se pose sur
        // [EnvoiParDestinataire.parDestinataire], pour que les TROIS voies d'envoi restent
        // alignées par construction — ce que la v1.28.4 cherchait précisément à obtenir.
        // Slice 3 — la clé ne va que sur UNE ligne : l'écho quand il y en a un, sinon la ligne
        // du destinataire unique. Un envoi multi-destinataires sans écho (Safety call, mode
        // urgence) ne porte jamais de clé — ces appelants n'en passent pas.
        val cleSurLigne = clientMessageId.takeIf { !echoInGroup && recipients.size == 1 }
        val cleSurEcho = clientMessageId.takeIf { echoInGroup && localMirrorBody != "" }

        // E2E groups (design §13) — the encryption decision for a
        // group text send, taken BEFORE the fan-out like the 1:1
        // decision above. A refusal (over the cap) returns here,
        // before any row is written or the radio touched. An
        // encrypted group TEXT writes its echo PENDING before
        // encrypting (the optimistic bubble — see [groupSendPlan]),
        // so an encrypt failure returns with that echo FAILED; the
        // plaintext NEVER goes out instead either way.
        val groupPlan = when (
            val plan = groupSendPlan(
                recipients = recipients,
                finalBody = finalBody,
                replyQuote = replyQuote,
                effectiveSubId = effectiveSubId,
                now = now,
                echoInGroup = echoInGroup,
                localMirrorBody = localMirrorBody,
                clientMessageId = cleSurEcho,
                replyToMessageId = replyToMessageId,
                payloadType = effectivePayloadType,
            )
        ) {
            is Outcome.Success -> plan.value
            is Outcome.Failure -> return Outcome.Failure(plan.error)
        }
        val groupFragments = groupPlan?.fragments
        val groupEncrypted = groupFragments != null
        // The optimistic echo [groupSendPlan] already wrote for an
        // encrypted group text (null on every other path): the
        // fan-out's echo step promotes it instead of inserting a
        // second echo.
        val earlyEchoId = groupPlan?.earlyEchoId
        // Relay direct groups: members who acked the fragment
        // set over their open 1:1 channel (partial direct).
        val directGroupMembers = mutableSetOf<String>()
        val outcome = envoi.parDestinataire(
            recipients = recipients,
            sansRemise = "no message dispatched",
            miroir = { r, bloque ->
                // Round 60 (r) — encrypted group sends: the per-member
                // rows are delivery-tracking SENTINELS only, not
                // messages. A 1:1 row carrying the group plaintext
                // rendered as an ordinary sent 1:1 message in each
                // member's thread (sender-side only — receivers file
                // into the group only), although only ciphertext
                // fragments of a GROUP message ever go out to the
                // member. So the member rows mirror an empty body
                // (`""`), exactly like the reaction sentinels: the
                // real mirror sets `hidden = 1`, skips the
                // conversation touch (no preview, no sort change),
                // and the thread / list / search / sync queries all
                // exclude `hidden = 1` rows. The row id still exists
                // — the fragment sent/delivery intents track against
                // it, and a radio failure still fails it — but
                // nothing about it ever renders. The echo below keeps
                // the plaintext: it is the only visible row. Plain
                // group sends are untouched (a real SMS does go to
                // each member); 1:1 sends are untouched (the row IS
                // the message); group reactions already pass `""`.
                val memberMirrorBody = if (groupEncrypted) "" else localMirrorBody
                if ((e2eEncrypted || groupEncrypted) && !bloque) {
                    // E2E — the mirror row holds the PLAINTEXT with
                    // `encrypted = 1` — for a 1:1 send. For an
                    // encrypted GROUP send the row holds `""` instead
                    // (see above); the plaintext NEVER goes into the
                    // system sent box either way (the fragment
                    // ciphertext rows are written by the send step,
                    // next to the radio send, so the row has no
                    // `telephonyUri` — like a group echo).
                    mirror.upsertOutgoingSms(
                        address = r.raw,
                        body = finalBody,
                        date = now,
                        telephonyUri = null,
                        subId = effectiveSubId,
                        initialStatus = MessageStatus.PENDING,
                        replyToMessageId = replyToMessageId,
                        localMirrorBody = memberMirrorBody,
                        clientMessageId = cleSurLigne,
                        encrypted = true,
                        // Edit/delete — the stable UUID lives on
                        // the visible 1:1 row only; an encrypted
                        // group's per-member sentinels never carry
                        // it (the echo does).
                        e2eMessageId = if (groupEncrypted) null else e2eMessageId,
                    )
                } else {
                    mirror.upsertOutgoingSms(
                        address = r.raw,
                        body = finalBody,
                        date = now,
                        telephonyUri = if (bloque) {
                            null
                        } else {
                            sentSmsRecorder.insertSentSms(
                                address = r.raw,
                                body = finalBody,
                                date = now,
                                subId = effectiveSubId,
                            )
                        },
                        subId = effectiveSubId,
                        initialStatus = MessageStatus.PENDING,
                        replyToMessageId = replyToMessageId,
                        localMirrorBody = memberMirrorBody,
                        clientMessageId = cleSurLigne,
                    )
                }
            },
            envoi = { localId, r ->
                // The fragments are read into a local first: the
                // smart cast needs a direct null check — the
                // `groupEncrypted` flag alone does not narrow the
                // nullable fragment list.
                val fragments = groupFragments
                if (fragments != null) {
                    dispatchGroupMember(
                        localId = localId,
                        address = r.raw,
                        fragments = fragments,
                        date = now,
                        subId = effectiveSubId,
                        deliveryReports = deliveryReports,
                        plainBody = groupPlainBody(earlyEchoId, finalBody, r.raw),
                        directGroupMembers = directGroupMembers,
                    )
                } else if (e2eEncrypted) {
                    dispatchEncrypted(
                        localId = localId,
                        address = r.raw,
                        finalBody = finalBody,
                        wireBytes = wireBytes,
                        wireBody = wireBody,
                        wirePayloadType = wirePayloadType,
                        decision = e2eDecision,
                        e2eMessageId = e2eMessageId,
                        localMirrorBody = localMirrorBody,
                        appendSignature = appendSignature,
                        echoInGroup = echoInGroup,
                        now = now,
                        subId = effectiveSubId,
                        deliveryReports = deliveryReports,
                    )
                } else {
                    sender.send(localId, r.raw, dispatchedPlainBody, effectiveSubId, deliveryReports)
                }
            },
            // v1.28.3 (groupes) — la copie dans le fil du groupe. Pas pour une réaction (corps
            // local vide, filtré à l'affichage).
            echoDeGroupe = if (echoInGroup && localMirrorBody != "") {
                { statut ->
                    // Encrypted group text: the echo already exists
                    // (PENDING, written before encrypting) — promote
                    // it to the frozen whole-send status. Every
                    // other group send inserts its echo here, as
                    // before.
                    if (earlyEchoId != null) {
                        promoteGroupEcho(
                            earlyEchoId,
                            statut,
                            recipients,
                            directGroupMembers,
                        )
                    } else {
                        mirror.upsertGroupEcho(
                            addresses = recipients,
                            body = localMirrorBody ?: finalBody,
                            date = now,
                            subId = effectiveSubId,
                            status = statut,
                            replyToMessageId = replyToMessageId,
                            clientMessageId = cleSurEcho,
                            encrypted = groupEncrypted,
                        )
                    }
                }
            } else {
                null
            },
        )
        // E2E groups — the first encrypted group message IS the
        // activation event (design §6.4): record the notice once per
        // conversation, on the send side (the receive side records it
        // on the first decrypted group message). Only when at least
        // one member's fragments dispatched — a wholly failed send
        // records nothing, and the next successful send records it.
        // Best-effort: a failure here must never fail a send that
        // already dispatched.
        recordGroupActivation(groupEncrypted, outcome, recipients, now)
        // First-text marker: a send that never dispatched (blocked
        // recipient, radio refusal) gives the claim back, so the
        // retry — not some later text — carries the marker.
        releaseMarkerClaim(markerClaim, outcome)
        return outcome
    }

    /** Records the group activation notice after a dispatched encrypted group send. */
    // Plaintext system storage (2026-12-29): a group text
    // (early echo present, so not a reaction) leaves a
    // readable per-member sent-box row when the toggle is
    // on; off keeps ciphertext fragment rows. A member in
    // a Vault conversation always keeps fragments, toggle
    // or not.
    /**
     * One encrypted group member's dispatch, partial direct
     * (Kristin 2027-01-01): a connected member rides their
     * open 1:1 channel and spends no SMS; anyone else
     * (unconnected, old build, no ack) gets the encrypted
     * SMS fragment set exactly once. Never a plain fallback.
     */
    @Suppress("LongParameterList")
    private suspend fun dispatchGroupMember(
        localId: Long,
        address: String,
        fragments: List<String>,
        date: Long,
        subId: Int?,
        deliveryReports: Boolean,
        plainBody: String?,
        directGroupMembers: MutableSet<String>,
    ): Outcome<Unit> =
        if (e2eGate.sendDirectGroupFragments(address, fragments)) {
            directGroupMembers += address
            Outcome.Success(Unit)
        } else {
            sendGroupFragments(
                localMessageId = localId,
                destination = address,
                fragments = fragments,
                date = date,
                subId = subId,
                requestDeliveryReport = deliveryReports,
                plainBody = plainBody,
            )
        }

    /**
     * Promotes the encrypted group echo to its frozen
     * whole-send status. Every member acked direct: the
     * echo is Delivered with the bolt. Partial direct keeps
     * SENT and no bolt — the bolt never claims more than
     * every member direct.
     */
    private suspend fun promoteGroupEcho(
        echoId: Long,
        status: MessageStatus,
        recipients: List<PhoneAddress>,
        directGroupMembers: Set<String>,
    ): Long {
        val allDirect = status == MessageStatus.SENT &&
            recipients.isNotEmpty() &&
            recipients.all { it.raw in directGroupMembers }
        mirror.updateOutgoingStatus(
            echoId,
            if (allDirect) MessageStatus.DELIVERED else status,
        )
        if (allDirect) mirror.markViaDirect(echoId)
        return echoId
    }

    private suspend fun groupPlainBody(
        earlyEchoId: Long?,
        finalBody: String,
        recipientAddress: String,
    ): String? = if (earlyEchoId != null &&
        (settings.hydratedOrNull()?.encryption?.plaintextSystemStorage ?: false) &&
        !groupGate.isVaultRecipient(recipientAddress)
    ) {
        finalBody
    } else {
        null
    }

    private suspend fun recordGroupActivation(
        groupEncrypted: Boolean,
        outcome: Outcome<SendReport>,
        recipients: List<PhoneAddress>,
        now: Long,
    ) {
        if (groupEncrypted && outcome is Outcome.Success) {
            runCatching { groupGate.recordGroupActivated(recipients.map { it.raw }, now) }
                .onFailure { Timber.w(it, "E2E: group activation notice failed") }
        }
    }

    /** Gives back a first-text marker claim whose send never dispatched. */
    private suspend fun releaseMarkerClaim(
        markerClaim: Pair<PhoneAddress, String>?,
        outcome: Outcome<SendReport>,
    ) {
        if (markerClaim != null && outcome is Outcome.Failure) {
            e2eGate.releaseFirstTextMarker(markerClaim.first.raw)
        }
    }

    /**
     * The first-text marker claim for one send (see the call site):
     * the recipient plus the marked wire body when this send is an
     * ordinary plain 1:1 text, the body is suitable to mark, and
     * the one-time claim succeeds — `null` otherwise, with no claim
     * consumed.
     */
    private suspend fun firstTextMarkerClaim(
        recipient: PhoneAddress?,
        decision: E2eSendGate.Decision?,
        localMirrorBody: String?,
        payloadType: E2ePayloadType,
        replyQuote: ReplyQuote?,
        appendSignature: Boolean,
        echoInGroup: Boolean,
        finalBody: String,
    ): Pair<PhoneAddress, String>? {
        val ordinaryPlainText = recipient != null &&
            decision == E2eSendGate.Decision.Plain &&
            localMirrorBody == null &&
            payloadType == E2ePayloadType.TEXT &&
            replyQuote == null &&
            appendSignature &&
            !echoInGroup
        if (!ordinaryPlainText || recipient == null) return null
        val marked = FirstTextMarker.mark(finalBody) ?: return null
        return if (e2eGate.claimFirstTextMarker(recipient.raw)) {
            recipient to marked
        } else {
            null
        }
    }

    /**
     * One encrypted 1:1 dispatch: direct text first when
     * eligible (see [directTextEligible]), else the encrypted
     * SMS fragments — exactly one of the two carries it.
     */
    @Suppress("LongParameterList")
    private suspend fun dispatchEncrypted(
        localId: Long,
        address: String,
        finalBody: String,
        wireBytes: ByteArray?,
        wireBody: String,
        wirePayloadType: E2ePayloadType,
        decision: E2eSendGate.Decision?,
        e2eMessageId: String?,
        localMirrorBody: String?,
        appendSignature: Boolean,
        echoInGroup: Boolean,
        now: Long,
        subId: Int?,
        deliveryReports: Boolean,
    ): Outcome<Unit> {
        // Direct text (Slice 1): an identified 1:1
        // text to a flags3-bit-1 peer tries the
        // already-open direct channel first. The
        // peer acks only after its durable insert,
        // so an acked text spends no SMS and lands
        // DELIVERED; anything else (not connected,
        // direct off, client mode, blocked, no ack
        // from an older build) falls through to the
        // encrypted SMS fragments below exactly
        // once, and the envelope UUID dedupes a
        // late direct copy against them. A reaction
        // tries direct too (below), never a
        // legacy envelope (no UUID to dedupe on),
        // never the safety/emergency sends
        // (`appendSignature` false — they must not
        // wait out an ack timeout), never a group.
        // Reaction direct (Kristin, 2027-01-01): a 1:1
        // reaction to an ENCRYPTED peer tries the warm
        // channel first, mirroring edit/delete — acked
        // fold spends no SMS; anything else (not
        // connected, direct off, client mode, blocked,
        // no ack from an older build) falls through to
        // the encrypted SMS fragments below exactly
        // once, and the idempotent tapback fold dedupes
        // a late direct copy. Never starts a
        // connection. Groups never reach here (their
        // fragments dispatch separately), plain and
        // non-Relay reactions never encrypt, so they
        // keep today's tapback SMS byte-identically.
        val reactionAcked = wirePayloadType == E2ePayloadType.REACTION &&
            decision is E2eSendGate.Decision.Encrypted &&
            !echoInGroup &&
            e2eGate.sendDirectReaction(address, finalBody, now)
        if (reactionAcked) return Outcome.Success(Unit)
        val directAcked = directTextEligible(
            decision = decision,
            e2eMessageId = e2eMessageId,
            payloadType = wirePayloadType,
            localMirrorBody = localMirrorBody,
            appendSignature = appendSignature,
            echoInGroup = echoInGroup,
        ) && e2eGate.sendDirectText(
            localMessageId = localId,
            address = address,
            plainBody = finalBody,
            envelope = wireBytes ?: wireBody.toByteArray(Charsets.UTF_8),
            isReply = wirePayloadType == E2ePayloadType.TEXT_REPLY,
            date = now,
            subId = subId,
        )
        return if (directAcked) {
            Outcome.Success(Unit)
        } else if (wireBytes != null) {
            e2eGate.sendEncryptedBytes(
                localMessageId = localId,
                address = address,
                body = wireBytes,
                date = now,
                subId = subId,
                requestDeliveryReport = deliveryReports,
                payloadType = wirePayloadType,
            )
        } else {
            e2eGate.sendEncrypted(
                localMessageId = localId,
                address = address,
                body = wireBody,
                date = now,
                subId = subId,
                requestDeliveryReport = deliveryReports,
                payloadType = wirePayloadType,
            )
        }
    }

    /**
     * Direct text (Slice 1) eligibility, before the gate's
     * own live checks (connected, direct on, client mode,
     * blocked): an ENCRYPTED decision whose peer declared
     * flags3 bit 1, an identified envelope (the UUID is the
     * exactly-once dedupe key), an ordinary text or reply
     * payload, and an ordinary send — no reaction sentinel,
     * no safety/emergency send, no group echo.
     */
    private fun directTextEligible(
        decision: E2eSendGate.Decision?,
        e2eMessageId: String?,
        payloadType: E2ePayloadType,
        localMirrorBody: String?,
        appendSignature: Boolean,
        echoInGroup: Boolean,
    ): Boolean =
        (decision as? E2eSendGate.Decision.Encrypted)?.directTextCapable == true &&
            e2eMessageId != null &&
            (
                payloadType == E2ePayloadType.IDENTIFIED_TEXT ||
                    payloadType == E2ePayloadType.TEXT_REPLY
                ) &&
            localMirrorBody == null &&
            appendSignature &&
            !echoInGroup

    /**
     * The wire form of one encrypted text: legacy, or
     * identified when capable. [bytes] is the compact binary
     * form (flags2 bit 3) when one was built — it is not valid
     * UTF-8, so it travels through the gates' byte twins and
     * [body] then holds only the legacy spelling (unused).
     */
    private data class IdentifiedWireForm(
        val body: String,
        val payloadType: E2ePayloadType,
        val e2eMessageId: String?,
        val bytes: ByteArray? = null,
    )

    /**
     * Edit/delete — upgrades an ordinary encrypted text to an
     * identified envelope (or a reply envelope carrying the id)
     * only when the peer / every group member declared bit 4,
     * in the compact binary form when they also declared
     * flags2 bit 3 (a reply uses the binary form on bit 3
     * alone, without an id). A reaction, a non-capable peer,
     * or an envelope that would exceed the cap keeps the
     * legacy payload byte-identically, so an old build never
     * receives an unknown type and the message still sends
     * (it just cannot be edited or deleted for everyone).
     */
    private fun identifiedWireForm(
        capable: Boolean,
        compactBinaryCapable: Boolean,
        localMirrorBody: String?,
        payloadType: E2ePayloadType,
        replyQuote: ReplyQuote?,
        finalBody: String,
        legacyBody: String,
        identifiedType: E2ePayloadType,
        now: Long,
    ): IdentifiedWireForm {
        val legacy = IdentifiedWireForm(legacyBody, payloadType, null)
        if (localMirrorBody != null || payloadType == E2ePayloadType.REACTION) {
            return legacy
        }
        if (!capable && !(compactBinaryCapable && replyQuote != null)) {
            return legacy
        }
        val candidateId = if (capable) E2eMessageMutationCodec.newMessageId() else null
        if (compactBinaryCapable) {
            // Compact binary (flags2 bit 3): 25 bytes of
            // overhead instead of the JSON envelope's ~88, so a
            // short text fits one SMS segment. The id rides
            // only with edit/delete capability, like the JSON
            // form; a reply without it is still identified by
            // its payload type alone.
            val binary = if (replyQuote != null) {
                E2eReplyEnvelope.encodeBinary(replyQuote, finalBody, candidateId)
            } else {
                E2eMessageMutationCodec.encodeIdentifiedBinary(
                    checkNotNull(candidateId),
                    rev = 0,
                    at = now,
                    body = finalBody,
                )
            }
            return if (finalBody.length <= E2eMessageMutationCodec.MAX_WIRE_CHARS) {
                IdentifiedWireForm(
                    body = legacyBody,
                    payloadType = if (replyQuote != null) {
                        E2ePayloadType.TEXT_REPLY
                    } else {
                        identifiedType
                    },
                    e2eMessageId = candidateId,
                    bytes = binary,
                )
            } else {
                legacy
            }
        }
        val candidateBody = replyQuote?.let {
            E2eReplyEnvelope.encode(it, finalBody, candidateId)
        } ?: E2eMessageMutationCodec.encodeIdentified(
            checkNotNull(candidateId),
            rev = 0,
            at = now,
            body = finalBody,
        )
        return if (candidateBody.length <= E2eMessageMutationCodec.MAX_WIRE_CHARS) {
            IdentifiedWireForm(
                body = candidateBody,
                payloadType = if (replyQuote != null) {
                    E2ePayloadType.TEXT_REPLY
                } else {
                    identifiedType
                },
                e2eMessageId = candidateId,
            )
        } else {
            legacy
        }
    }

    /**
     * E2E groups (design §13) — the fragment set for an encrypted
     * group text send, or null when this send is not one.
     *
     * Only a send FROM a group thread qualifies: `echoInGroup`
     * with at least two recipients and a real text body
     * (`localMirrorBody == null`) — or a group reaction
     * (`localMirrorBody` is `""` with [E2ePayloadType.REACTION],
     * admitted since round 54: [SendReactionUseCase] pre-decides
     * the group gate and passes the encrypted attempt here). A
     * multi-recipient broadcast (Safety call, emergency mode) is
     * not a group send — each recipient gets a private SMS, no
     * echo — and any other reaction stays plain.
     *
     * - [Outcome.Success] with a [GroupSendPlan]: the group is
     *   encrypted — the caller fans the SAME fragments out to
     *   every member as individual SMS (the group MMS path has no
     *   encrypted-text channel). For a group TEXT the plan also
     *   carries the echo row this method already wrote PENDING
     *   BEFORE encrypting — the optimistic bubble: encrypting
     *   (sender-key distribution included) and fanning out to
     *   every member used to finish before any visible row
     *   existed, so the bubble lagged the tap. The caller
     *   promotes that echo to the frozen whole-send status
     *   instead of inserting a second one. A group REACTION
     *   writes no echo (it is not a bubble), so its plan carries
     *   no echo id.
     * - [Outcome.Success] with null: plain — the members get a
     *   background probe (sending to the thread is intent to
     *   talk; the exchange that flips the group to encrypted
     *   starts here) and the existing plain path runs. The router
     *   probes too, for the group-MMS transport — the probe
     *   manager gates the duplicate (24-hour spacing), so no
     *   member is probed twice for one send.
     * - [Outcome.Failure]: a refusal (over the 8,000-character
     *   cap — before any row is written) or an encrypt failure —
     *   nothing is sent, and for an encrypt failure the
     *   optimistic echo is promoted to FAILED so the user sees
     *   the failure where they sent it. The plaintext NEVER goes
     *   out instead. A REACTION failure writes NO echo: the
     *   tapback text (`Liked "…"`) must never paint as a failed
     *   bubble in the group thread — the caller surfaces the
     *   failure (snack / SEND_FAILED) and the local badge stays
     *   set.
     */
    private suspend fun groupSendPlan(
        recipients: List<PhoneAddress>,
        finalBody: String,
        /**
         * Item 7 — the reply snapshot, when this is a reply: the
         * wire body is the reply envelope around [finalBody].
         * [finalBody] stays the plaintext the FAILED echo (and
         * the mirror rows) hold.
         */
        replyQuote: ReplyQuote?,
        effectiveSubId: Int?,
        now: Long,
        echoInGroup: Boolean,
        localMirrorBody: String?,
        clientMessageId: String?,
        replyToMessageId: Long?,
        payloadType: E2ePayloadType,
    ): Outcome<GroupSendPlan?> {
        // A group reaction carries no mirror body (""), but its
        // REACTION payload still qualifies it as a group send.
        val qualifiesAsGroupSend = localMirrorBody == null ||
            payloadType == E2ePayloadType.REACTION
        if (!echoInGroup || recipients.size < 2 || !qualifiesAsGroupSend) {
            return Outcome.Success(null)
        }
        val memberAddresses = recipients.map { it.raw }
        // The legacy wire form the decision's cap check sees: the
        // reply envelope for a reply, the final body otherwise.
        val legacyWireBody = replyQuote?.let { E2eReplyEnvelope.encode(it, finalBody) }
            ?: finalBody
        return when (val decision = groupGate.decideGroupSend(memberAddresses, legacyWireBody)) {
            is E2eGroupSendGate.Decision.Encrypted -> {
                // Edit/delete — only when EVERY member declared
                // bit 4 does the group text become an identified
                // envelope (or a reply envelope carrying the id),
                // with the stable UUID stored on the echo. One
                // member without the capability, a reaction, or
                // an envelope that would exceed the cap keeps the
                // legacy group payload for the whole group, so no
                // member ever receives an unknown type.
                val wireForm = identifiedWireForm(
                    capable = decision.editDeleteCapable,
                    compactBinaryCapable = decision.compactBinaryCapable,
                    localMirrorBody = localMirrorBody,
                    payloadType = payloadType,
                    replyQuote = replyQuote,
                    finalBody = finalBody,
                    legacyBody = legacyWireBody,
                    identifiedType = E2ePayloadType.GROUP_IDENTIFIED_TEXT,
                    now = now,
                )
                val wireBody = wireForm.body
                val wireBytes = wireForm.bytes
                val wirePayloadType = wireForm.payloadType
                val e2eMessageId = wireForm.e2eMessageId
                // The optimistic bubble: a group TEXT echo lands
                // PENDING before encrypting (see the KDoc above).
                // A REACTION writes no echo at all.
                val earlyEchoId = if (payloadType != E2ePayloadType.REACTION) {
                    mirror.upsertGroupEcho(
                        addresses = recipients,
                        body = finalBody,
                        date = now,
                        subId = effectiveSubId,
                        status = MessageStatus.PENDING,
                        replyToMessageId = replyToMessageId,
                        clientMessageId = clientMessageId,
                        encrypted = true,
                        e2eMessageId = e2eMessageId,
                    )
                } else {
                    null
                }
                val encryptOutcome = if (wireBytes != null) {
                    groupGate.encryptGroupMessageBytes(
                        memberAddresses,
                        wireBytes,
                        effectiveSubId,
                        now,
                        wirePayloadType,
                    )
                } else {
                    groupGate.encryptGroupMessage(
                        memberAddresses,
                        wireBody,
                        effectiveSubId,
                        now,
                        wirePayloadType,
                    )
                }
                when (val encrypted = encryptOutcome) {
                    is Outcome.Success -> Outcome.Success(
                        GroupSendPlan(encrypted.value.fragments, earlyEchoId),
                    )
                    is Outcome.Failure -> {
                        // The encrypt failed (no own number, no key):
                        // the optimistic echo goes FAILED — never a
                        // plain send — and the caller reports the
                        // failure. No per-recipient rows: nothing went
                        // out to anyone, so there is nothing to track.
                        if (earlyEchoId != null) {
                            mirror.updateOutgoingStatus(
                                earlyEchoId,
                                MessageStatus.FAILED,
                            )
                        }
                        Outcome.Failure(encrypted.error)
                    }
                }
            }
            E2eGroupSendGate.Decision.RefuseOverCap -> Outcome.Failure(
                AppError.Validation("message too long to send encrypted"),
            )
            E2eGroupSendGate.Decision.RefuseEnded -> Outcome.Failure(
                AppError.Validation("this group has ended"),
            )
            E2eGroupSendGate.Decision.Plain -> {
                recipients.forEach { e2eGate.probeForSend(it.raw, effectiveSubId) }
                Outcome.Success(null)
            }
        }
    }

    /**
     * E2E groups (design §13.4) — fans one encrypted fragment set
     * out to ONE member, tracked against that member's mirror row.
     *
     * **Per-member fragment tracking (the open integration
     * question, decided in round 49, REVERSED in round 60):**
     * round 49 kept the existing per-recipient 1:1 rows — the same
     * rows the plain group path already writes ("chaque ligne
     * d'envoi vit dans la conversation 1-à-1 du destinataire") —
     * as the tracking rows, each carrying the plaintext with
     * `encrypted = 1` (exactly like a 1:1 encrypted row), so the
     * per-fragment sent/delivery intents could update the row and
     * the delivery receiver could hold DELIVERED until ALL of
     * that member's fragments reported — independently per member,
     * since the tracker is keyed by (message id, attempt). The
     * echo row in the group thread kept its existing role: the
     * frozen whole-send status (SENT when every member's
     * fragments were accepted by the radio, FAILED otherwise),
     * never updated by async reports.
     *
     * Round 60 (r) reverses the VISIBLE half of that decision: a
     * 1:1 row carrying the group plaintext rendered as an ordinary
     * sent 1:1 message in each member's thread (sender-side only),
     * although only ciphertext fragments of a GROUP message go out
     * to the member — the rows misrepresented what happened. The
     * per-member rows are now HIDDEN tracking sentinels (empty
     * mirror body, `hidden = 1`, like the reaction sentinels):
     * the fragment intents still track against the row id, a radio
     * failure still fails it, and the echo still freezes the
     * whole-send status — but nothing about the row ever renders
     * (thread, conversation list, search, export, and sync all
     * exclude `hidden = 1`). The cost, accepted with the reversal:
     * per-member DELIVERED ticks are no longer surfaced anywhere
     * (they were only ever visible in the phantom 1:1 rows); the
     * echo's SENT/FAILED on radio accept is the delivery signal
     * the sender sees. The diagnostic-only alternative (no
     * per-member rows at all) stays rejected for the same reason
     * as in round 49: a member's radio failure would be invisible,
     * and the echo could never say who failed — the sentinel
     * keeps the failure attributable per member (the row status
     * and the `SendReport.failed` list name the member) without
     * painting a message.
     *
     * The dispatched fragments are written to the system sent
     * box in ONE batch (the ciphertext SMS are stored like any
     * SMS, design §3.1) instead of one provider insert per
     * fragment. A fragment the radio refuses fails the member's
     * send at once; later fragments are not attempted — a
     * partial set is undecryptable anyway, and the row's FAILED
     * status is the signal to retry the whole send. Only the
     * fragments the radio accepted land in the sent box, exactly
     * the set the per-fragment inserts used to leave there.
     */
    private fun sendGroupFragments(
        localMessageId: Long,
        destination: String,
        fragments: List<String>,
        date: Long,
        subId: Int?,
        requestDeliveryReport: Boolean,
        plainBody: String? = null,
    ): Outcome<Unit> {
        val dispatched = ArrayList<String>(fragments.size)
        for ((index, fragment) in fragments.withIndex()) {
            val result = sender.sendFragment(
                localMessageId = localMessageId,
                destination = destination,
                text = fragment,
                fragmentIndex = index,
                fragmentTotal = fragments.size,
                subId = subId,
                requestDeliveryReport = requestDeliveryReport,
            )
            if (result is Outcome.Failure) {
                sentSmsRecorder.insertSentSmsBatch(destination, dispatched, date, subId)
                return result
            }
            dispatched += fragment
        }
        // Plaintext system storage (2026-12-29): one readable
        // sent-box row per member instead of fragment rows;
        // the import's group-echo dedupe already skips these
        // beside the echo. OFF keeps fragments.
        val plaintext = plainBody?.takeIf { it.isNotBlank() }
        if (plaintext != null) {
            sentSmsRecorder.insertSentSms(
                address = destination,
                body = plaintext,
                date = date,
                subId = subId,
            )
        } else {
            sentSmsRecorder.insertSentSmsBatch(
                destination,
                dispatched,
                date,
                subId,
            )
        }
        return Outcome.Success(Unit)
    }

    /**
     * An encrypted group send ready to fan out: the fragment set
     * plus, for a group text, the optimistic echo row already
     * written PENDING (see [groupSendPlan]). [earlyEchoId] is
     * null for a group reaction, which has no echo.
     */
    private data class GroupSendPlan(
        val fragments: List<String>,
        val earlyEchoId: Long?,
    )
}
