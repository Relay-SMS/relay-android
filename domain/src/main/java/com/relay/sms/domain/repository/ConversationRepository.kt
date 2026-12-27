/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.repository

import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.MessageSearchHit
import com.relay.sms.domain.model.MessageState
import com.relay.sms.domain.model.MessageWindow
import com.relay.sms.domain.model.MessageWindowSpec
import com.relay.sms.domain.model.PhoneAddress
import kotlinx.coroutines.flow.Flow

interface ConversationRepository {
    fun observeAll(includeArchived: Boolean = false): Flow<List<Conversation>>
    fun observeVault(): Flow<List<Conversation>>

    /**
     * Vault conversation sync — the Vault list for the sync
     * source, WITHOUT the [observeVault] session gate: a
     * declaring linked device holds Vault conversations
     * behind its own PIN gate, so the hub must stream them
     * whether or not the phone's Vault session is unlocked
     * (and never in a panic-decoy session's UI — this flow
     * feeds only the sync engine, which filters per session).
     * The default delegates to [observeVault] so test fakes
     * keep compiling; the real implementation overrides it.
     */
    fun observeVaultForSync(): Flow<List<Conversation>> = observeVault()

    /**
     * Round 67 — the number of conversations in the Vault, as a
     * Flow. Unlike [observeVault] (which carries content and is
     * gated on the Vault session AND the panic-decoy state), this
     * carries only a count — no content to leak — so the
     * conversation list may read it to decide whether the bottom
     * menu shows its Vault entry. The screen still hides the menu
     * in a panic-decoy session (defense in depth, audit H18).
     */
    fun observeVaultCount(): Flow<Int>

    fun observeOne(id: Long): Flow<Conversation?>

    /**
     * v1.26.1 — `true` quand la conversation existe mais que son contenu est masqué parce que
     * le Coffre s'est refermé pour cette session. Permet à l'écran de fil de distinguer « masqué
     * par le Coffre » de « conversation inexistante » et de ressortir au lieu d'afficher un fil
     * vide dont l'envoi échoue en silence. Toujours `false` en session leurre — voir
     * l'implémentation.
     */
    fun observeVaultHidden(id: Long): Flow<Boolean>

    /**
     * The **entire** thread. Kept unbounded for consumers that need the full history, such as the
     * PDF export. The thread UI uses [observeMessagesWindow] instead.
     */
    fun observeMessages(conversationId: Long): Flow<List<Message>>

    /**
     * A bounded, growable view of the thread: the most recent messages first paint, older ones on
     * demand.
     *
     * @param window emits the current window spec; a new spec re-runs the query in place.
     */
    fun observeMessagesWindow(
        conversationId: Long,
        window: Flow<MessageWindowSpec>,
    ): Flow<MessageWindow>

    /**
     * Feedback round 5 — full-history thread search: ids of the messages in
     * [conversationId] whose body contains [query] (literal, case-insensitive
     * substring), oldest first, over the WHOLE thread — not just the loaded
     * window. Empty when the query is blank; empty when the vault hides the
     * conversation, under the same rule as [observeMessagesWindow]. The match
     * count the thread shows is the size of this list.
     *
     * A `Flow`: Room re-emits on table invalidation, so the count stays fresh if
     * a matching message arrives mid-search.
     */
    fun observeSearchInConversation(conversationId: Long, query: String): Flow<List<Long>>

    /**
     * Issue #59 — the photos and videos of a conversation, most recent first. Empty when the vault
     * hides the conversation, under the same rule as [observeMessages].
     */
    fun observeMedia(conversationId: Long): Flow<List<Attachment>>

    /**
     * Details panel — Files tab: the attachments that are neither photos nor videos, most recent
     * first. Same vault rule as [observeMedia].
     */
    fun observeFiles(conversationId: Long): Flow<List<Attachment>>

    fun observeUnreadConversationCount(): Flow<Int>

    suspend fun findOrCreate(addresses: List<PhoneAddress>): Outcome<Conversation>

    /**
     * Round 62 — typing indicators: the 1:1 conversation id for a
     * sender address, or null when no 1:1 conversation exists for
     * it. Read-only — it never creates a conversation (a typing
     * signal alone must not conjure a thread). The match is the
     * same as the local half of [findOrCreate]: canonical CSV
     * equality, then the 1:1 block-key fallback, so a national
     * format finds the international thread and vice versa.
     * Groups never match: a typing frame carries no group id.
     */
    suspend fun findOneToOneConversationId(address: String): Long?
    suspend fun setPinned(id: Long, pinned: Boolean)
    suspend fun setArchived(id: Long, archived: Boolean)
    suspend fun setMuted(id: Long, muted: Boolean)

    /**
     * Feedback round 5 — épingle (ou retire) le message d'un fil. Un seul
     * message épinglé par conversation : épingler un autre message remplace
     * l'épingle courante. `messageId = null` (avec `pinnedAt = null`) retire
     * l'épingle. `pinnedAt` est la date de l'épinglage (epoch ms), affichée
     * par la bannière du fil.
     */
    suspend fun setPinnedMessage(id: Long, messageId: Long?, pinnedAt: Long?)

    /**
     * v1.28.3 (audit global, X-01) — lecture DIRECTE d'une conversation par son id, sans le
     * masquage du coffre qu'applique [observeOne] : c'est ce qu'il faut à qui décide d'y entrer
     * ou d'en sortir. `null` si elle n'existe pas.
     */
    suspend fun findById(id: Long): Conversation?

    /**
     * v1.14.8 audit R8 — Move bulk atomique : N conversations vers/depuis le coffre dans une
     * SEULE transaction Room. Avant : la VM bouclait `for (id in ids) moveToVault(id, ...)` et
     * un process-kill au milieu laissait l'état partiellement migré sans feedback. Maintenant
     * `withTransaction { ... }` garantit : soit tout passe, soit rien — pas d'état hybride.
     * Retourne le nombre de rows effectivement mises à jour.
     */
    suspend fun bulkMoveToVault(ids: List<Long>, inVault: Boolean): Int
    suspend fun setDraft(id: Long, draft: String?)

    /**
     * v1.11.0 — apparence personnalisée par conversation (Sujet 5). `null` sur
     * un argument = reset à la valeur par défaut (bleu marque pour la bulle,
     * avatar contact natif). Voir [com.relay.sms.data.local.db.dao.ConversationDao.setAppearance].
     * Round 71 item 14 — `bubbleGradientId` = null pour pas de dégradé,
     * sinon l'id du preset ; un dégradé et une couleur unie s'excluent.
     */
    suspend fun setAppearance(
        id: Long,
        bubbleColorArgb: Int?,
        avatarUri: String?,
        bubbleGradientId: String? = null,
    )

    /**
     * Round 62 — color-only appearance write (the sync path): sets
     * just the bubble color, never touching the avatar — unlike
     * [setAppearance], where a null `avatarUri` RESETS it. Used by
     * the `set_chat_color` write-back and by the client-mode
     * appearance send; the phone's own picker still goes through
     * [setAppearance]. Round 71 item 14 — `bubbleGradientId` rides
     * the same write (the `gradient` field of the frame); `null`
     * clears the gradient.
     */
    suspend fun setChatColor(id: Long, bubbleColorArgb: Int?, bubbleGradientId: String? = null)

    /**
     * Round 71 (item 15) — writes the per-chat custom background:
     * the image path (`filesDir`-relative, or null), the solid
     * colour (or null) and the brightness 0.0–1.0 (or null =
     * per-theme default). All three are written together (a clear
     * writes all null). LOCAL-ONLY, like the avatar: no frame is
     * sent to the hub and no linked device (tablet, desktop)
     * receives it — each device picks its own background for a
     * chat. The sync paths ([ConversationMirror] `copy(...)`,
     * `insertSyncedConversationRow`) never touch these columns, so
     * a re-sync can never wipe a background this device chose.
     */
    suspend fun setBackground(id: Long, imagePath: String?, colorArgb: Int?, brightness: Float?)

    /** v1.28.3 — nom choisi d'un groupe, déjà normalisé par [com.relay.sms.domain.model.GroupName]. */
    suspend fun setCustomName(id: Long, name: String?)

    /**
     * Round 44 — self-heal for a stale cached display name on a
     * 1:1 thread: clears the conversation's `displayName` (so the
     * title falls back to the formatted number) when a live lookup
     * definitively says [address] is not a contact. Clears ONLY
     * when the lookup could actually answer (READ_CONTACTS
     * granted) and came back empty; a denied permission, a contact
     * found, and client mode (where the name came from the hub and
     * the local cache is not authoritative) all leave the name
     * untouched. 1:1 only — the caller guarantees it: a group's
     * display name is its joined member names, never one lookup.
     */
    suspend fun clearStaleDisplayName(conversationId: Long, address: String)

    /**
     * Disappearing messages — sets (or clears, [timerMs] `null`)
     * the conversation's timer, recording [changedAtMs] as the
     * change boundary: only messages dated at or after it
     * snapshot the new timer, and messages that snapshot an
     * earlier timer keep expiring under it (turning off does not
     * rescue them). A peer's change passes the peer's change
     * moment, so messages exchanged since it are stamped too; a
     * local pick passes now. Non-positive [timerMs] reads as
     * off. Default no-op so fakes and linked-device stubs
     * compile unchanged.
     */
    suspend fun setDisappearingTimer(
        conversationId: Long,
        timerMs: Long?,
        changedAtMs: Long,
    ) = Unit

    /**
     * Disappearing messages — deletes every message whose
     * expiry has passed at [nowMs], through the same erase path
     * as a manual delete (system copy, attachment files, chunk
     * expansion, pin clearing, preview refresh), scrubs reply
     * quote snapshots that quoted an erased message, and
     * returns every erased row id (chunk siblings included) so
     * the caller can forward linked-device tombstones. Starred
     * and Vault messages are NOT exempt. Default: nothing.
     */
    suspend fun deleteExpiredDisappearingMessages(nowMs: Long): List<Long> = emptyList()

    /**
     * Disappearing messages — the soonest stored expiry, or
     * `null` when nothing is scheduled to disappear. The purge
     * scheduler arms its next sweep from this. Default: `null`.
     */
    suspend fun nextDisappearingExpiryMs(): Long? = null

    suspend fun markRead(id: Long)

    /**
     * Long-press "Mark unread" (desktop parity): re-opens the
     * conversation as unread. Unread is derived — `unread_count`
     * is recomputed from incoming `read = 0` rows — so the mark
     * flips the latest incoming message back to unread and
     * recomputes (badge shows 1). Client mode: local only, no
     * frame exists for mark-unread, so the hub never learns of
     * it and a re-sync may reset it. Room-only, never the system
     * store, and silent — no notification is (re-)posted.
     */
    suspend fun markUnread(id: Long)

    /**
     * v1.14.8 audit H4 — "Tout marquer comme lu" centralisé. Avant : la
     * [com.relay.sms.ui.screens.conversations.ConversationsViewModel] injectait
     * `MessageDao` + `ConversationDao` + `TelephonyReader` et orchestrait elle-même
     * la propagation Room + content://sms+mms. Couche presentation court-circuitée.
     * Maintenant la logique vit dans le repository (qui sait déjà tout ce qu'il faut).
     */
    suspend fun markAllRead()

    /**
     * v1.28.9 (septième note d'Andrew, point 5) — rend ce qu'il est advenu de la conversation : une
     * conversation du coffre est CONSERVÉE sur tout échec, cf. [ConversationDeleteResult].
     */
    suspend fun delete(id: Long): ConversationDeleteResult

    /**
     * v1.27.10 (revue externe GitLab !38458) — supprime TOUTES les conversations du coffre,
     * messages compris, et propage au fournisseur SMS/MMS du systeme comme [delete].
     *
     * Seul appelant legitime : la porte de sortie « PIN du coffre oublie » des Reglages, qui
     * echange l'acces contre la destruction. Cf. `VaultPinManager.forgetVaultPin`.
     *
     * v1.27.11 (meme revue, constat 2) — renvoie un [VaultPurgeResult] et non plus un simple
     * compte. Voir ce type pour la raison : un nombre de succes ne dit pas si le coffre est vide.
     *
     * v1.28.5 (sixieme note d'Andrew, point 2) — [apresPurge] s'execute avec le resultat, AVANT
     * que la barriere d'entree au coffre ne retombe. C'est la que l'appelant decide du PIN : le
     * decider apres le retour laissait une fenetre ou une conversation entrait au coffre entre la
     * relecture de `remaining` et le retrait du PIN. L'appelant choisit ; l'implementation garantit
     * seulement que personne n'entre pendant qu'il choisit.
     */
    suspend fun deleteAllInVault(
        force: Boolean = false,
        apresPurge: suspend (VaultPurgeResult) -> Unit = {},
    ): VaultPurgeResult

    /**
     * Deletes one message. [chunkTransferIds] carries chunked
     * HD/sticker transfer ids the caller already knows (the thread
     * UI classified them): deleting any chunk leader must take the
     * WHOLE transfer, and the UI-known id stays authoritative even
     * when the leader's media-key row no longer resolves its chunk
     * name — that gap left "Receiving HD image…" remnants behind
     * (Kristin 2026-12-04).
     */
    suspend fun deleteMessage(
        messageId: Long,
        chunkTransferIds: Set<String> = emptySet(),
    ): List<Long>

    /**
     * Deletes several messages (a grouped HD send's members) as
     * ONE visible removal: every member's whole chunk transfer
     * expands first, then all rows erase in a single transaction
     * (see ConversationEraser.eraseMessages), so the thread never
     * shows a half-deleted group. Returns every erased row id.
     */
    suspend fun deleteMessages(
        messageIds: List<Long>,
        chunkTransferIds: Set<String> = emptySet(),
    ): List<Long> = messageIds.flatMap { deleteMessage(it, chunkTransferIds) }

    /**
     * Round 62 — deletes EVERY message of the given conversations
     * (the category long-press "Delete all messages"): the same
     * per-message path as [deleteMessage] — system copy, attachment
     * files, preview refresh, pinned-message clearing — so a bulk
     * delete leaves no orphan behind. The conversations themselves
     * stay (empty threads); their category is NOT deleted, only
     * emptied. Returns the number of messages deleted.
     */
    suspend fun deleteAllMessagesInConversations(conversationIds: List<Long>): Int

    /**
     * v1.26.1 (audit F2) — marque ou démarque un message comme favori.
     *
     * `MessageDao.setStarred` existait sans aucun appelant, alors que la purge automatique
     * épargne déjà les favoris (`DELETE … AND starred = 0`) et que l'interface le promet à
     * l'utilisateur. Sans ce chemin d'écriture, la promesse ne protégeait rien.
     */
    suspend fun setMessageStarred(messageId: Long, starred: Boolean)

    /**
     * v1.28.8 (issue #17) — recherche dans le TEXTE des messages, par l'index plein texte.
     *
     * Jamais dans le coffre : c'est aussi ce que voit une session leurre. [archivedOnly] limite aux
     * conversations archivées (écran des archives). Le flux se réémet quand un message arrive ou
     * disparaît : un message supprimé quitte les résultats. Moins de
     * [MessageSearchHit.MIN_QUERY_LENGTH] caractères : liste vide.
     */
    fun observeMessageSearch(query: String, archivedOnly: Boolean): Flow<List<MessageSearchHit>>

    /**
     * v1.3.1 — lookup ponctuel d'un message par id. Retourne `null` si purgé ou supprimé
     * entre-temps. Suspend + indexé sur PRIMARY KEY (négligeable). Utilisé par
     * [com.relay.sms.domain.usecase.SendReactionUseCase] pour cibler le bon
     * expéditeur (anti-bug groupe : on n'envoie qu'à `message.address`, pas à toute la
     * conversation) et pour bloquer les réactions sur messages sortants.
     */
    suspend fun findMessageById(id: Long): Message?

    /**
     * Vault conversation sync — [findMessageById] without the
     * Vault-session mask, for the sync source only: a
     * declaring linked device acting on a Vault message
     * (react, pin, edit, delete, attachment fetch) must not
     * depend on the phone's Vault session being unlocked —
     * its own PIN gate is the second factor, and the engine
     * refuses Vault targets for a non-declaring session
     * before any of these lookups. Never use from UI paths.
     * The default delegates so test fakes keep compiling.
     */
    suspend fun findMessageByIdForSync(id: Long): Message? = findMessageById(id)

    /**
     * Lookup PRIMARY KEY d'un message pour un **re-dispatch** (retry d'envoi), SANS la garde
     * `inVault` de [findMessageById]. Renvoyer ici un message d'une conversation coffre est
     * légitime : l'appelant ([com.relay.sms.domain.usecase.RetrySendUseCase]) ré-émet vers
     * le destinataire d'origine et n'expose jamais le corps à l'UI. **Ne pas utiliser pour un
     * affichage** — utiliser [findMessageById] (gardé) pour tout chemin visible par l'utilisateur.
     */
    suspend fun findMessageForResend(id: Long): Message?

    /**
     * Slice 3 — lookup d'un message par sa **clé d'idempotence** (l'UUID qu'un appareil lié
     * a généré pour cet envoi). `null` si aucune ligne ne porte la clé — envoi jamais vu,
     * ou message purgé depuis. La garde `inVault` est INCONDITIONNELLE, comme les autres
     * lectures de synchronisation : le contenu du coffre ne quitte jamais le téléphone, et
     * une conversation déplacée au coffre après l'envoi ne doit plus répondre à sa clé.
     */
    suspend fun findMessageByClientMessageId(key: String): Message?

    /**
     * Slice 4 — lookup ponctuel d'une pièce jointe par id, pour le
     * téléchargement vers un appareil lié. Aucune garde coffre ici :
     * la colle vérifie l'appartenance (message + conversation
     * non-coffre) avant d'ouvrir les octets.
     */
    suspend fun findAttachmentById(id: Long): Attachment?

    /**
     * Round 63 — pièces jointes d'un message, pour le **renvoi MMS** :
     * [com.relay.sms.domain.usecase.RetrySendUseCase] reconstruit le MMS depuis la ligne
     * stockée + ses fichiers durables. Sans la garde `inVault` de [findMessageById], comme
     * [findMessageForResend] : le renvoi ré-émet vers le destinataire d'origine sans jamais
     * exposer le corps à l'UI. **Ne pas utiliser pour un affichage** — utiliser
     * [observeMedia] / [observeFiles] (gardés) pour tout chemin visible par l'utilisateur.
     */
    suspend fun findAttachmentsForMessage(messageId: Long): List<Attachment>

    /**
     * Attachments of a reaction target, with the EFFECTIVE file
     * name: an encrypted media row stores only its
     * `relay-media-….bin` part name, and the original name (the
     * chunk wire name for HD media, `sticker-…` for a sticker)
     * lives in the media-key table. The reaction sender
     * classifies the medium from that name (`Liked a video`);
     * the stored name would read as a generic attachment and the
     * badge could land on a later sticker. Default: the stored
     * rows as-is (fakes, linked devices whose synced rows carry
     * the effective name already).
     */
    suspend fun findAttachmentsForReactionTarget(messageId: Long): List<Attachment> =
        findAttachmentsForMessage(messageId)

    /**
     * v1.3.1 — pose / change / retire la réaction emoji locale sur [messageId] et retourne
     * le type de transition pour permettre au caller (ViewModel) de décider d'un éventuel
     * envoi SMS en aval. Sémantique :
     *
     *   - [SetReactionResult.Noop]    : la valeur stockée était déjà égale à [emoji]
     *                                   (incluant null → null ou même emoji), ou le message
     *                                   n'existe plus (purgé / supprimé concurrently).
     *   - [SetReactionResult.First]   : transition null → emoji non-null. Premier tap.
     *                                   Le caller envoie un SMS de réaction.
     *   - [SetReactionResult.Changed] : transition emoji A → emoji B (deux non-null distincts).
     *                                   Le caller envoie un SMS avec le nouvel emoji (v1.4.1).
     *   - [SetReactionResult.Removed] : transition emoji → null. Le caller envoie
     *                                   un SMS de retrait (`Removed a like from "…"`, forme Apple).
     *
     * Le mapping est strictement déterministe : un seul update Room par appel, jamais d'écho
     * réseau côté repo. L'envoi SMS éventuel est orchestré par le caller via
     * [com.relay.sms.domain.usecase.SendReactionUseCase].
     */
    suspend fun setReaction(messageId: Long, emoji: String?): SetReactionResult

    /**
     * v1.3.0 — compte combien de messages seraient effacés par un nettoyage manuel à la
     * profondeur [olderThanDays] (jours). Utilisé par le dialog réglages avant confirmation.
     * Ne touche jamais aux favoris ni aux 5 derniers jours (filet interne).
     */
    suspend fun countMessagesToPurge(olderThanDays: Int): Int

    /**
     * v1.3.0 — efface MAINTENANT les messages plus vieux que [olderThanDays] jours, en
     * appliquant le filet interne 5 jours et en épargnant les favoris. Ne touche pas au
     * cycle auto-mensuel (le `lastAutoPurgeAt` n'est pas mis à jour). Retourne le nombre
     * de rows effacées pour feedback UI.
     *
     * v1.28.1 — **la copie systeme part aussi**, ce qui n'etait pas le cas et n'etait ecrit
     * nulle part. La retention est un reglage de confidentialite : laisser les messages dans
     * `content://sms` les gardait lisibles par toute application ayant `READ_SMS`, et le bouton
     * « Resynchroniser » les ramenait tous. La ligne locale part meme si la propagation echoue —
     * voir `ConversationEraser.purgeHistory` pour la regle qui separe ce cas de celui du coffre.
     */
    suspend fun purgeHistoryNow(olderThanDays: Int): Int

    /**
     * Slice 2 — one page of one conversation, newest first: ids
     * strictly below [beforeId] (0 = newest), at most [limit] rows.
     * Reaction sentinels (`hidden = 1`) never appear. A Vault
     * conversation pages like any other (vault conversation
     * sync — the engine gates it per session). Attachments are
     * joined.
     */
    suspend fun messagesBefore(conversationId: Long, beforeId: Long, limit: Int): List<Message>

    /**
     * Slice 2 — messages with id strictly above [afterId], oldest
     * first: the live path and the reconnect delta. Same filters as
     * [messagesBefore].
     */
    suspend fun messagesAfter(conversationId: Long, afterId: Long): List<Message>

    /** Slice 2 — total message count over all conversations, Vault included (sentinels excluded). */
    suspend fun totalMessageCount(): Long

    /** Slice 2 — per-conversation message counts, same scope as [totalMessageCount]. */
    suspend fun messageCountsByConversation(): Map<Long, Int>

    /**
     * Slice 2 — current max message id over non-Vault
     * conversations (0 when the mirror is empty): the cursor
     * scope of a session that did not declare Vault support.
     */
    suspend fun maxMessageId(): Long

    /**
     * Vault conversation sync — [maxMessageId] counting Vault
     * messages too: a declaring session's cursor. The default
     * delegates so test fakes keep compiling; the real
     * implementation overrides it.
     */
    suspend fun maxMessageIdIncludingVault(): Long = maxMessageId()

    /**
     * Slice 2 — live states for a bounded id set, re-emitted on
     * change. Empty [ids] yields one empty emission (never an invalid
     * `IN ()` query).
     */
    fun observeMessageStates(ids: List<Long>): Flow<List<MessageState>>
}
