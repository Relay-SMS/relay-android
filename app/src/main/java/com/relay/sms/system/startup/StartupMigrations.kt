/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.system.startup

import android.content.Context
import com.relay.sms.data.categories.StickyCategoryStore
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.repository.GroupConversationRepair
import com.relay.sms.data.repository.MissingMmsRepair
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.notification.ConversationNotificationCanceller
import com.relay.sms.domain.sender.DefaultSmsAppChecker
import com.relay.sms.domain.settings.AdvancedSettings
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eWireFormat
import com.relay.sms.e2e.MissedEncryptedRepair
import com.relay.sms.e2e.OlmMessageType
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs the one-shot cold-start migrations that **open the SQLCipher database**.
 *
 * v1.24.0 — before this collaborator, `MainApplication.onCreate` launched three of these as
 * separate `appScope.launch` blocks, each with its own `settingsRepository.flow.first()` read.
 * They all hit the same encrypted database, so running them in parallel produced only lock
 * contention, and every cold start re-read the settings three times just to check flags that were
 * usually already set.
 *
 * Here they run **sequentially, after a single settings read**, and — the real win — a global
 * guard ([AdvancedSettings.startupDbMigrationsDone]) lets an up-to-date install return **without
 * opening SQLCipher at all**. Each migration keeps its own flag as the source of truth; the global
 * guard is only set once all three individual flags are, so it can never skip work that has not
 * actually completed.
 *
 * The lighter cold-start repairs that never touch the database (emergency-state repair, monotonic
 * drift, blocklist import) stay in `MainApplication`: moving them here would add risk without any
 * database-contention benefit.
 *
 * The DAOs are [Lazy] because this class is resolved from `MainApplication` on the main thread; a
 * direct injection would provision `AppDatabase` there. [run] is called from an IO coroutine, where
 * `get()` is safe.
 */
@Singleton
class StartupMigrations @Inject constructor(
    private val settings: SettingsRepository,
    private val messageDao: Lazy<MessageDao>,
    private val conversationDao: Lazy<ConversationDao>,
    private val attachmentDao: Lazy<AttachmentDao>,
    private val conversationMirror: Lazy<ConversationMirror>,
    private val stickyCategories: Lazy<StickyCategoryStore>,
    private val groupRepair: Lazy<GroupConversationRepair>,
    private val missingMmsRepair: Lazy<MissingMmsRepair>,
    private val missedEncryptedRepair: Lazy<MissedEncryptedRepair>,
    private val defaultSmsAppChecker: DefaultSmsAppChecker,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
    // Cancels notifications for conversations the blank-SMS
    // purge touches. Nullable default keeps hand-constructed
    // tests compiling; Hilt provides the real canceller.
    private val notificationCanceller: Lazy<ConversationNotificationCanceller>? = null,
) {

    /**
     * Serializes the missed-encrypted repair: the cold-start pass
     * and the on-resume regain trigger can race, and feeding the
     * same fragment set twice concurrently could double-notify.
     */
    private val missedEncryptedRepairMutex = Mutex()

    /**
     * Runs every pending database migration, then records completion globally.
     *
     * Must be called from a background coroutine — it opens SQLCipher, which the caller must never
     * do on the main thread (cf. `LegacyZeroKeyRekey`).
     */
    suspend fun run() = withContext(io) {
        val advanced = runCatching { settings.flow.first().advanced }.getOrNull() ?: return@withContext

        // v1.24.0 — réparation one-shot des aperçus de conversation périmés par des suppressions
        // sous ≤ 1.23.4. INDÉPENDANTE de la garde globale : elle doit tourner même sur une install
        // déjà migrée qui passe à 1.24.0. Ciblée (ne touche que les conversations dont le dernier
        // message a été supprimé), donc sûre à exécuter une fois.
        if (!advanced.staleConversationPreviewsRepairedV1240) {
            runCatching {
                val fixed = messageDao.get().repairStaleConversationPreviews()
                settings.update { s ->
                    s.copy(advanced = s.advanced.copy(staleConversationPreviewsRepairedV1240 = true))
                }
                if (fixed > 0) Timber.i("Repaired %d stale conversation preview(s)", fixed)
            }.onFailure { Timber.w(it, "stale conversation preview repair failed") }
        }

        // 🔴 v1.27.2 (audit Codex du 2026-08-05, LP-05 / LP-07) — DEUX REPARATIONS QUI DOIVENT
        // TOURNER SUR UN PARC DEJA MARQUE.
        //
        // Elles sont placees AVANT le court-circuit global, comme la reparation des apercus
        // ci-dessus, et pour la meme raison : une installation VICTIME des deux defauts a
        // precisement deja tous les anciens drapeaux a `true`. C est la signature du probleme, pas
        // son absence. Les gader derriere `startupDbMigrationsDone` revenait a ne jamais reparer
        // les bases que ces correctifs visent.
        runCatching { repairIdentityDedupV1272(advanced) }
            .onFailure { Timber.w(it, "v1.27.2 identity dedup repair failed") }
        runCatching { purgeEmptyConversationsV1272(advanced) }
            .onFailure { Timber.w(it, "v1.27.2 empty conversations purge failed") }

        // v1.28.12 (S7) — le format de réaction du parc existant, ramené une fois au défaut de
        // la v1.14.4. Ici encore AVANT le court-circuit, et pour la raison déjà écrite au-dessus :
        // le parc visé est précisément celui qui a tous les anciens drapeaux à `true`. Ne touche
        // pas la base — c'est une seule écriture DataStore.
        runCatching {
            // La langue RÉSOLUE de l'application : elle suit la langue par application (API 33+)
            // quand il y en a une, la langue système sinon — donc exactement celle dans laquelle
            // l'utilisateur lit ses écrans, et celle qui dit si la forme française a du sens.
            val langue = context.resources.configuration.locales[0].language
            if (settings.migrerFormatDeReaction(langue)) {
                Timber.i("v1.28.12 migration: reaction format READABLE_FR -> EMOJI_WITH_QUOTE")
            }
        }.onFailure { Timber.w(it, "v1.28.12 reaction format migration failed") }

        // Migration du format de réaction vers IOS_TAPBACK : les «» de
        // EMOJI_WITH_QUOTE arrivaient en <<>> côté correspondant. Même
        // placement qu'au-dessus (AVANT le court-circuit) pour la même raison :
        // le parc visé a déjà tous les anciens drapeaux à `true`.
        runCatching {
            if (settings.migrerFormatVersIosTapback()) {
                Timber.i("migration: reaction format EMOJI_WITH_QUOTE -> IOS_TAPBACK")
            }
        }.onFailure { Timber.w(it, "reaction format iOS tapback migration failed") }

        // Round 35 (schema v20) — le backfill one-shot des catégories
        // collantes. Même placement (AVANT le court-circuit) pour la même
        // raison : le parc visé — les conversations que les démarcheurs
        // ont déjà atteintes — a déjà tous les anciens drapeaux à `true`.
        // Borné (une requête plafonnée par conversation) et idempotent ;
        // un échec ne bloque pas le démarrage, la passe rejoue au
        // prochain cold start (le drapeau ne se pose qu'au succès).
        // Spam follow-up (schema v22) — une seconde passe rejoue le même
        // backfill sous un second drapeau : le classifieur a gagné de
        // nouveaux signaux depuis la première passe.
        // Autopay follow-up (2026-12-05) — une troisième passe sous un
        // troisième drapeau : signaux d'autopay complété (échantillon
        // Mint classé Promotional sur le seul expéditeur), et les fils
        // stockés PROMOTIONAL sont réexaminés (upgrade seulement).
        // Temp-PIN follow-up (2026-12-05) — une quatrième passe sous un
        // quatrième drapeau : PIN temporaire avec mention de validité /
        // appel en cours (échantillon Verizon classé Promotional).
        // Home-warranty follow-up (2026-12-28) — une cinquième passe
        // sous un cinquième drapeau : le démarcheur « home warranty »
        // (phrase d'éligibilité/couverture + prochaine étape de vente)
        // classé Personal rejoint Promotional.
        runCatching { backfillStickyCategories(advanced) }
            .onFailure { Timber.w(it, "sticky category backfill failed") }

        // Round 50 — one-shot repair of group threads the pre-round-50
        // import filed as 1:1s. Same placement (BEFORE the
        // short-circuit) for the same reason: the installs it targets
        // already have every old flag set. The flag is set only after
        // a complete pass (a provider read failure retries at the next
        // cold start); an exception here must not block startup.
        runCatching { repairGroupConversations(advanced) }
            .onFailure { Timber.w(it, "group conversation repair failed") }

        // Round 60 — one-shot repair of MMS the import dropped for
        // having no parts yet (voice messages). Same placement
        // (BEFORE the short-circuit) for the same reason: the
        // installs it targets already have every old flag set. The
        // flag is set only after a complete pass; an exception here
        // must not block startup.
        runCatching { repairMissingMms(advanced) }
            .onFailure { Timber.w(it, "missing MMS repair failed") }

        // Round 63 — one-shot purge of the decrypt-failed text
        // placeholders the round-62 repair wrote on fresh installs
        // (see [purgeDecryptFailedPlaceholdersV63]). Same placement
        // (BEFORE the short-circuit) for the same reason: the
        // installs it targets already have
        // `missedEncryptedRepairedV62` set. Runs BEFORE the repair
        // itself, so the old rows are gone before any new pass.
        // The flag is set only after a complete pass; an exception
        // here must not block startup.
        runCatching { purgeDecryptFailedPlaceholdersV63(advanced) }
            .onFailure { Timber.w(it, "decrypt-failed placeholder purge failed") }

        // Round 62 — one-shot repair of encrypted messages that
        // arrived while another app was the default SMS app (see
        // [MissedEncryptedRepair]). Same placement (BEFORE the
        // short-circuit) for the same reason: the installs it
        // targets already have every old flag set. The flag is set
        // only after a complete pass; an exception here must not
        // block startup.
        runCatching { repairMissedEncrypted(advanced) }
            .onFailure { Timber.w(it, "missed encrypted repair failed") }

        // Round 68 — one-shot pass that marks the decrypt-failed
        // placeholders still on the phone read (see
        // [markDecryptFailedPlaceholdersReadV68]). Same placement
        // (BEFORE the short-circuit) for the same reason: the
        // installs it targets already have every old flag set.
        // It runs AFTER the round-62 repair on purpose: the
        // purge in round 63 ran BEFORE the repair, so
        // placeholders the repair wrote in that same cold start
        // survived it — this pass must see those too. The flag
        // is set only after a complete pass; an exception here
        // must not block startup.
        runCatching { markDecryptFailedPlaceholdersReadV68(advanced) }
            .onFailure { Timber.w(it, "decrypt-failed placeholder read pass failed") }

        // 2026-12-07 — blank incoming SMS purge (see
        // [purgeBlankIncomingSms]). Before the short-circuit:
        // affected installs have every old flag set.
        runCatching { purgeBlankIncomingSms(advanced) }
            .onFailure { Timber.w(it, "blank incoming SMS purge failed") }

        // Global short-circuit: an up-to-date install does no migration work and never opens the
        // database. This is the whole point of the consolidation.
        if (advanced.startupDbMigrationsDone) return@withContext

        runCatching { unreadResetV180(advanced) }
            .onFailure { Timber.w(it, "v1.8.0 migration unreadResetV180 failed") }
        runCatching { migrateAttachmentsToFilesDirIfNeeded(advanced) }
            .onFailure { Timber.w(it, "v1.14.7 attachments migration failed") }
        runCatching { dedupeSameNumberConversations(advanced) }
            .onFailure { Timber.w(it, "dedupeSameNumberConversations failed") }

        maybeMarkAllDone()
    }

    /**
     * Sets the global short-circuit only when all three individual flags are set. Re-reads the
     * settings once (the flags may have flipped during this run). Safe by construction: a migration
     * still pending keeps its own flag false, so the guard stays off and we re-run next cold start.
     */
    private suspend fun maybeMarkAllDone() {
        runCatching {
            val a = settings.flow.first().advanced
            val allDone = a.unreadResetV180 && a.attachmentsMovedToFilesDirV147 && a.dedupSameNumberV1230
            if (allDone && !a.startupDbMigrationsDone) {
                settings.update { s -> s.copy(advanced = s.advanced.copy(startupDbMigrationsDone = true)) }
            }
        }.onFailure { Timber.w(it, "startupDbMigrationsDone flag update failed") }
    }

    // ---------------------------------------------------------------------------------------------
    // Migration bodies — moved VERBATIM from MainApplication (v1.24.0). Only the injected
    // collaborator names changed; the logic and audit history are unchanged.
    // ---------------------------------------------------------------------------------------------

    /**
     * v1.8.0 (post-audit fix unread badges) — purge l'état legacy v1.7.1 : marque tous les
     * INCOMING lus + recompute les compteurs. Le flag `unreadResetV180` empêche le rejeu.
     */
    private suspend fun unreadResetV180(advanced: AdvancedSettings) {
        if (advanced.unreadResetV180) return
        val touched = messageDao.get().markAllIncomingAsRead()
        conversationDao.get().recomputeAllUnreadCounts()
        settings.update { s -> s.copy(advanced = s.advanced.copy(unreadResetV180 = true)) }
        Timber.i(
            "v1.8.0 migration unreadResetV180 done: marked %d incoming messages as read",
            touched,
        )
    }

    /**
     * 🔴 v1.27.2 (audit Codex du 2026-08-05, LP-05) — rejoue la déduplication avec **l'identité
     * région-aware corrigée**.
     *
     * `dedupSameNumberV1230` ne peut pas servir de garde : une installation victime du défaut l'a
     * déjà à `true`. Elle avait comparé les numéros sur une région lue **avant hydratation** —
     * donc souvent celle de la SIM au lieu du réglage — conclu que la base était propre, et posé le
     * drapeau. Le correctif d'identité ne rejouait jamais là où il servait.
     *
     * Le drapeau n'est posé que si la passe rend `false`, c'est-à-dire si plus rien n'a été
     * fusionné : tant qu'elle travaille encore, on rejoue au démarrage suivant. Même contrat que
     * la passe d'origine, nouveau numéro de version.
     */
    private suspend fun repairIdentityDedupV1272(advanced: AdvancedSettings) {
        if (advanced.identityDedupRepairedV1272) return
        val merged = conversationMirror.get().dedupeSameNumberConversations()
        if (!merged) {
            settings.update { s -> s.copy(advanced = s.advanced.copy(identityDedupRepairedV1272 = true)) }
            Timber.i("v1.27.2 identity dedup repair: base propre")
        } else {
            Timber.i("v1.27.2 identity dedup repair: doublons fusionnes, rejeu au prochain demarrage")
        }
    }

    /**
     * 🔴 v1.27.2 (audit Codex du 2026-08-05, LP-07) — retire les conversations **coquilles** déjà
     * créées avant le correctif.
     *
     * Le nettoyage ajouté à `reconcileDeletions` ne s'applique qu'aux conversations dont un message
     * vient d'être supprimé. Une coquille déjà vide n'a plus aucun message : elle ne peut donc plus
     * être candidate, et restait affichée indéfiniment — sans aperçu, datée du 1ᵉʳ janvier 1970.
     *
     * ⚠️ Mêmes gardes que [ConversationDao.deleteIfEmpty] : brouillon, envoi programmé, Coffre.
     * « Aucun message » ne veut pas dire « rien à perdre ».
     */
    private suspend fun purgeEmptyConversationsV1272(advanced: AdvancedSettings) {
        if (advanced.emptyConversationsPurgedV1272) return
        val removed = conversationDao.get().deleteAllEmptyConversations()
        settings.update { s -> s.copy(advanced = s.advanced.copy(emptyConversationsPurgedV1272 = true)) }
        if (removed > 0) Timber.i("v1.27.2: %d conversation(s) coquille(s) retiree(s)", removed)
    }

    /**
     * Round 35 (schema v20) — classe les conversations 1:1 d'étrangers
     * déjà en base à partir du corps COMPLET de leurs messages entrants
     * récents (voir [StickyCategoryStore.backfill]), pour qu'elles
     * rejoignent leur onglet sans attendre un nouveau message. Les
     * drapeaux ne se posent qu'après une passe complète : en cas
     * d'échec, la passe rejoue au prochain cold start.
     *
     * Spam follow-up (schema v22) — une seconde passe sous un second
     * drapeau : le classifieur a gagné de nouveaux signaux depuis la
     * première passe, donc les conversations classées tout-plain à
     * l'époque sont réexaminées. Une seule invocation du backfill,
     * gardée par les deux drapeaux : une installation fraîche pose les
     * deux d'un coup, une installation déjà passée en v20 ne rejoue
     * que la seconde passe.
     *
     * Autopay follow-up (2026-12-05) — une troisième passe sous un
     * troisième drapeau, même mécanique : le classifieur a gagné les
     * signaux d'autopay complété et le backfill réexamine les fils
     * stockés PROMOTIONAL (upgrade vers Transactions/OTP seulement,
     * jamais de rétrogradation), donc le fil Mint déjà classé
     * Promotional rejoint Transactions sans attendre un nouveau
     * message. Une seule invocation, gardée par les trois drapeaux.
     *
     * Temp-PIN follow-up (2026-12-05) — une quatrième passe sous un
     * quatrième drapeau, même mécanique : le détecteur OTP a gagné les
     * PIN temporaires avec mention de validité / appel en cours, donc
     * le fil Verizon déjà classé Promotional rejoint OTP sans attendre
     * un nouveau message. Une seule invocation, gardée par les quatre
     * drapeaux.
     *
     * Home-warranty follow-up (2026-12-28) — une cinquième passe sous
     * un cinquième drapeau, même mécanique : le classifieur a gagné la
     * paire « home warranty » (phrase d'éligibilité/couverture +
     * prochaine étape de vente), donc le fil American Home Warranty
     * déjà reçu et classé Personal rejoint Promotional sans attendre
     * un nouveau message. Une seule invocation, gardée par les cinq
     * drapeaux.
     */
    private suspend fun backfillStickyCategories(advanced: AdvancedSettings) {
        if (stickyCategoryBackfillComplete(advanced)) return
        val stored = stickyCategories.get().backfill()
        settings.update { s ->
            s.copy(
                advanced = s.advanced.copy(
                    stickyCategoryBackfilledV20 = true,
                    stickyCategoryBackfilledV22 = true,
                    stickyCategoryBackfilledAutopay = true,
                    stickyCategoryBackfilledTempPin = true,
                    stickyCategoryBackfilledHomeWarranty = true,
                ),
            )
        }
        if (stored > 0) Timber.i("sticky category backfill: %d conversation(s) filed", stored)
    }

    private fun stickyCategoryBackfillComplete(advanced: AdvancedSettings): Boolean = listOf(
        advanced.stickyCategoryBackfilledV20,
        advanced.stickyCategoryBackfilledV22,
        advanced.stickyCategoryBackfilledAutopay,
        advanced.stickyCategoryBackfilledTempPin,
        advanced.stickyCategoryBackfilledHomeWarranty,
    ).all { it }

    /**
     * Round 50 — re-files the group threads the pre-round-50 MMS import
     * filed as 1:1s (see [GroupConversationRepair]). The flag is set
     * only when the pass completed: a provider read failure leaves it
     * unset so the pass retries at the next cold start.
     *
     * Round 52 — the flag is V25: the V24 pass ran with a broken
     * provider lookup (wrong URI — it read the thread's messages,
     * not the thread row), so every install re-runs the pass once
     * with the fixed lookup.
     *
     * Member-ID fix — the flag is V26: the V25 pass ran with a
     * broken `canonical-addresses` read (column 0 is the recipient
     * `_id`, not the address), so groups came back with ids as
     * members. V26 re-runs the pass with the fixed lookup, plus
     * the CorrectMembers arm that heals those groups in place.
     */
    private suspend fun repairGroupConversations(advanced: AdvancedSettings) {
        if (advanced.groupConversationsRepairedV26) return
        val result = groupRepair.get().repair()
        if (result.complete) {
            settings.update { s ->
                s.copy(advanced = s.advanced.copy(groupConversationsRepairedV26 = true))
            }
        }
        if (result.repaired > 0 || result.merged > 0 || result.corrected > 0) {
            Timber.i(
                "group conversation repair: %d re-filed, %d merged, %d corrected (complete=%b)",
                result.repaired,
                result.merged,
                result.corrected,
                result.complete,
            )
        }
    }

    /**
     * Round 60 — re-imports MMS the import dropped because they
     * had no parts yet when it ran (see [MissingMmsRepair]). The
     * flag is set only when the pass completed: a provider read
     * failure leaves it unset so the pass retries at the next cold
     * start. Gated on `mmsImportCompleted`: on a fresh install the
     * database is empty, the pass would "complete" having repaired
     * nothing, and the flag would then never re-run it — the same
     * empty-database trap as the group repair's V24 flag.
     */
    private suspend fun repairMissingMms(advanced: AdvancedSettings) {
        if (advanced.missingMmsRepairedV60) return
        if (!advanced.mmsImportCompleted) return
        val result = missingMmsRepair.get().repair()
        if (result.complete) {
            settings.update { s ->
                s.copy(advanced = s.advanced.copy(missingMmsRepairedV60 = true))
            }
        }
        if (result.repaired > 0) {
            Timber.i(
                "missing MMS repair: %d message(s) re-imported (complete=%b)",
                result.repaired,
                result.complete,
            )
        }
    }

    /**
     * Round 63 — one-shot purge of the decrypt-failed text
     * placeholders the round-62 repair wrote on fresh installs
     * (see [MissedEncryptedRepair]): the repair fed old `RLY1:`
     * fragments from installs whose identity keys were wiped,
     * and every undecryptable set became a placeholder row plus
     * a notification. Those rows can never decrypt — the keys
     * are gone — so they are deleted from Room.
     *
     * Scope is exact, and it is what makes the purge safe:
     * [com.relay.sms.data.local.db.dao.MessageDao
     * .findDecryptFailedTextPlaceholders] matches only
     * `decrypt_failed = 1` rows with a kept ciphertext, an
     * empty body, incoming, SMS, dated before this pass. A
     * real message never carries `decrypt_failed = 1`, so no
     * real message can match; media decrypt failures carry a
     * NULL ciphertext and are excluded. One exception is
     * spared: a kept PRE_KEY ciphertext can still decrypt on
     * a later retry ([E2eWireFormat.parsePayload] names its
     * type without crypto — a pre-key message creates its
     * session on decrypt), so those rows stay. GROUP
     * placeholders are purged: the v1 kept-envelope retry
     * does not cover groups, so they can never recover
     * either. Unparseable kept ciphertext can never decrypt
     * (the retry parses it first), so it is purged too.
     *
     * Only the Room row is deleted — never the system-provider
     * fragment SMS it mirrors, and never a conversation. Each
     * touched conversation gets its preview and unread count
     * recomputed, so no stale preview or badge survives a
     * deleted latest message. The flag is set only after a
     * complete pass: a failed read leaves it unset so the pass
     * retries at the next cold start. No default-app or mode
     * gate: the rows exist on the phone either way, and the
     * purge holds no E2E identity.
     */
    /**
     * 2026-12-07 — one-shot purge of blank incoming SMS rows:
     * binary protocol packets stripped to an empty body became
     * bubbles, unread badges, and notifications (99+ flood).
     * Scope is exact (see MessageDao.findBlankIncomingSmsRows):
     * hidden sentinels, encrypted/decrypt-failed rows, media,
     * and starred rows are excluded. Room rows only; previews
     * and unread counts recomputed, notifications cancelled.
     */
    private suspend fun purgeBlankIncomingSms(advanced: AdvancedSettings) {
        if (advanced.blankIncomingSmsPurged20261207) return
        val rows = messageDao.get().findBlankIncomingSmsRows()
        val touched = HashSet<Long>()
        for (row in rows) {
            messageDao.get().delete(row.id)
            touched += row.conversationId
        }
        for (conversationId in touched) {
            messageDao.get().refreshConversationPreview(conversationId)
            conversationDao.get().recomputeUnreadCount(conversationId)
            runCatching {
                notificationCanceller?.get()?.cancelAllForConversation(conversationId)
            }
        }
        settings.update { s ->
            s.copy(advanced = s.advanced.copy(blankIncomingSmsPurged20261207 = true))
        }
        if (rows.isNotEmpty()) {
            Timber.i("blank incoming SMS purge: %d row(s) removed", rows.size)
        }
    }

    private suspend fun purgeDecryptFailedPlaceholdersV63(advanced: AdvancedSettings) {
        if (advanced.decryptFailedPlaceholdersPurgedV63) return
        val now = System.currentTimeMillis()
        val candidates = messageDao.get().findDecryptFailedTextPlaceholders(now)
        var purged = 0
        val touched = HashSet<Long>()
        for (row in candidates) {
            if (isRetryablePreKeyPlaceholder(row.ciphertext)) continue
            messageDao.get().delete(row.id)
            touched += row.conversationId
            purged++
        }
        for (conversationId in touched) {
            messageDao.get().refreshConversationPreview(conversationId)
            conversationDao.get().recomputeUnreadCount(conversationId)
        }
        settings.update { s ->
            s.copy(advanced = s.advanced.copy(decryptFailedPlaceholdersPurgedV63 = true))
        }
        if (purged > 0) {
            Timber.i("decrypt-failed placeholder purge: %d placeholder(s) removed", purged)
        }
    }

    /**
     * Round 63 — whether a kept ciphertext is a PRE_KEY payload,
     * which the retry path can still decrypt (it creates its
     * session on decrypt) even though no session exists now.
     * Pure wire-format parsing, never crypto. False for a null,
     * blank, unparseable, or non-pre-key ciphertext.
     */
    private fun isRetryablePreKeyPlaceholder(ciphertext: String?): Boolean {
        if (ciphertext.isNullOrBlank()) return false
        val bytes = runCatching { Base64.getDecoder().decode(ciphertext) }.getOrNull()
            ?: return false
        val payload = runCatching { E2eWireFormat.parsePayload(bytes) }.getOrNull()
            ?: return false
        return payload.message.type == OlmMessageType.PRE_KEY
    }

    /**
     * Round 68 — one-shot pass that marks every still-unread
     * decrypt-failed row read and recomputes the unread counts,
     * clearing the stale badges (10/4/18 on Kristin's phone).
     * New placeholders insert read since round 68, so this only
     * heals rows written by earlier rounds.
     *
     * Why the round-63 purge did not clear them — verified from
     * the code, three blind spots in its predicate
     * (`decrypt_failed = 1 AND ciphertext IS NOT NULL AND
     * body = '' AND direction = 0 AND type = 0 AND date < now`):
     * - a placeholder whose insert conflicted on the UNIQUE
     *   `telephony_uri` keeps the already-mirrored fragment row
     *   (body `RLY1:…`, not `''`) — `markDecryptFailed` flags
     *   that row, and the purge's `body = ''` misses it;
     * - media decrypt failures carry a NULL ciphertext
     *   ([MessageDao.markMediaDecryptFailed]) and still render
     *   "This message couldn't be decrypted." — the purge's
     *   `ciphertext IS NOT NULL` misses them;
     * - the purge ran BEFORE the round-62 repair in the same
     *   cold start, so placeholders the repair wrote there
     *   survived it, and the purge flag was already set.
     *
     * The pass uses [MessageDao.markDecryptFailedAsRead], which
     * matches on `decrypt_failed = 1` alone (no body /
     * ciphertext / type / date filter — a real message never
     * carries `decrypt_failed = 1`, so no real message can
     * match) and only marks rows read, deleting nothing. The
     * counts are recomputed from `read = 0` rows
     * ([ConversationDao.recomputeAllUnreadCounts]), so marking
     * read + recompute clears the badge. The flag is set only
     * after a complete pass; a failed read leaves it unset so
     * the pass retries at the next cold start. No default-app
     * or mode gate: the rows exist on the phone either way, and
     * the pass holds no E2E identity.
     */
    private suspend fun markDecryptFailedPlaceholdersReadV68(advanced: AdvancedSettings) {
        if (advanced.decryptFailedPlaceholdersReadV68) return
        val marked = messageDao.get().markDecryptFailedAsRead()
        if (marked > 0) {
            conversationDao.get().recomputeAllUnreadCounts()
        }
        settings.update { s ->
            s.copy(advanced = s.advanced.copy(decryptFailedPlaceholdersReadV68 = true))
        }
        if (marked > 0) {
            Timber.i("decrypt-failed placeholder read pass: %d row(s) marked read", marked)
        }
    }

    /**
     * Round 62 — recovers encrypted messages that arrived while
     * another app was the default SMS app (see
     * [MissedEncryptedRepair]). The flag is set only when the pass
     * completed: a provider read failure leaves it unset so the
     * pass retries at the next cold start. Round 70 — a
     * per-sender session-lookup failure does NOT leave it unset:
     * that sender's sets are skipped and the pass still
     * completes, so one bad sender cannot block the flag for
     * everyone (see [MissedEncryptedRepair]). Gated on
     * `mmsImportCompleted` (a fresh install holds no sessions —
     * every old fragment would decrypt-fail into a placeholder),
     * on Relay being the default SMS app (the scenario IS the
     * regain: the pass must run on the first cold start after the
     * user switches back, and never while another app is default),
     * and on hub mode (a linked device must never hold an E2E
     * identity — the live path drops fragments there anyway).
     *
     * Losing the role clears the flag (see
     * TelephonySyncManager.checkDefaultSmsReturn), so each
     * observed away period is repaired exactly once on regain
     * (2026-12-17, Kristin) — never on ordinary resumes, and
     * never merely because Relay became default: the pass
     * feeds only fragment sets Room has not handled (the new
     * encrypted messages that landed while away), and a
     * repair-fed failure sends no probe or other automatic
     * SMS. The earlier keyless-pending-media re-trigger ran
     * the pass on every resume and is removed.
     */
    private suspend fun repairMissedEncrypted(advanced: AdvancedSettings) {
        missedEncryptedRepairMutex.withLock {
            repairMissedEncryptedLocked(advanced)
        }
    }

    /**
     * The same repair, callable outside cold start: MainActivity
     * calls this on resume after the default-SMS return check, so
     * regaining the role with the process alive repairs without
     * waiting for a cold start. Reads fresh settings; every gate
     * in [repairMissedEncrypted] still applies, so a resume that
     * owes nothing costs one settings read.
     */
    suspend fun repairMissedEncryptedIfOwed() = withContext(io) {
        val advanced = runCatching { settings.flow.first().advanced }.getOrNull()
            ?: return@withContext
        repairMissedEncrypted(advanced)
    }

    private suspend fun repairMissedEncryptedLocked(advanced: AdvancedSettings) {
        // One gate for the static preconditions (import, default
        // app): Detekt's ReturnCount caps this function at four
        // returns, and the checks share one meaning — "do not run
        // yet".
        if (!advanced.mmsImportCompleted || !defaultSmsAppChecker.isDefault()) {
            return
        }
        val mode = runCatching { settings.flow.first().mode }.getOrNull() ?: return
        if (mode != DeviceMode.HUB || advanced.missedEncryptedRepairedV62) return
        val afterId = advanced.awaySmsWatermark
        if (afterId == null) {
            // No observed away period: merely being default
            // is not a repair trigger, and historical sets
            // must not be scanned/attempted. Seed complete;
            // losing the role later clears the flag and
            // snapshots a watermark for that away period.
            settings.update { s ->
                s.copy(advanced = s.advanced.copy(missedEncryptedRepairedV62 = true))
            }
            return
        }
        val result = missedEncryptedRepair.get().repair(afterId)
        if (result.complete) {
            settings.update { s ->
                s.copy(advanced = s.advanced.copy(missedEncryptedRepairedV62 = true))
            }
        }
        if (result.repaired > 0) {
            Timber.i(
                "missed encrypted repair: %d message(s) recovered (complete=%b)",
                result.repaired,
                result.complete,
            )
        }
    }

    /**
     * v1.22.x — dédup one-heal des doublons de conversations du même numéro. On ne mémorise la
     * complétion QUE lorsque la base est propre (retour `false` = rien à fusionner) : tant que la
     * passe fusionne encore des doublons, on re-scanne au prochain cold-start.
     */
    private suspend fun dedupeSameNumberConversations(advanced: AdvancedSettings) {
        if (advanced.dedupSameNumberV1230) return
        val merged = conversationMirror.get().dedupeSameNumberConversations()
        if (!merged) {
            settings.update { s -> s.copy(advanced = s.advanced.copy(dedupSameNumberV1230 = true)) }
        }
    }

    /**
     * v1.14.7 — déplace les attachments MMS reçus de `cacheDir/mms_incoming/` (volatile) vers
     * `filesDir/mms_attachments/` (persistant) et réécrit les `AttachmentEntity.local_uri`.
     *
     * Corps déplacé verbatim ; `cacheDir`/`filesDir` deviennent `context.cacheDir`/`context.filesDir`.
     */
    private suspend fun migrateAttachmentsToFilesDirIfNeeded(advanced: AdvancedSettings) {
        if (advanced.attachmentsMovedToFilesDirV147) return

        val oldDir = File(context.cacheDir, "mms_incoming")
        val newDir = File(context.filesDir, "mms_attachments").apply { mkdirs() }
        // v1.14.7 audit S1 — canonicalFile sur newDir pour le path-traversal check ultérieur.
        val newDirCanonical = runCatching { newDir.canonicalFile }.getOrNull() ?: run {
            Timber.w("v1.14.7 migration: cannot canonicalize newDir %s", newDir.absolutePath)
            return
        }
        val oldPrefixAbs = oldDir.absolutePath + File.separator

        val candidates = runCatching {
            attachmentDao.get().findByLocalUriPrefix(oldPrefixAbs)
        }.getOrDefault(emptyList())

        if (candidates.isEmpty()) {
            // Pas de migration à faire — on flippe le flag pour éviter de re-tenter à chaque cold-start.
            runCatching {
                settings.update { s -> s.copy(advanced = s.advanced.copy(attachmentsMovedToFilesDirV147 = true)) }
            }
            return
        }

        Timber.i("v1.14.7 attachments migration: %d rows to move from cacheDir to filesDir", candidates.size)

        var moved = 0
        var skipped = 0
        for (att in candidates) {
            val srcFile = File(att.localUri)
            val fileName = srcFile.name
            val dstFile = File(newDir, fileName)
            val dstCanonical = runCatching { dstFile.canonicalFile }.getOrNull()
            if (dstCanonical == null || !dstCanonical.toPath().startsWith(newDirCanonical.toPath())) {
                Timber.w("v1.14.7 migration: path traversal rejected for %s → %s", att.localUri, dstFile.absolutePath)
                continue
            }
            runCatching {
                if (!srcFile.exists()) {
                    // Fichier source disparu (cache déjà clearé par Android) — on flippe quand même
                    // le local_uri vers le nouveau chemin pour ne pas confondre ce row orphelin avec
                    // les futurs MMS reçus qui iront direct dans filesDir.
                    skipped++
                    if (att.localUri != dstFile.absolutePath) {
                        attachmentDao.get().updateLocalUri(att.id, dstFile.absolutePath)
                    }
                    return@runCatching
                }
                if (dstFile.exists()) {
                    // Destination existe déjà (re-migration partielle, ou collision de nom) — on
                    // garde la destination + supprime la source pour ne pas laisser de doublon.
                    runCatching { srcFile.delete() }
                    attachmentDao.get().updateLocalUri(att.id, dstFile.absolutePath)
                    moved++
                    return@runCatching
                }
                val renamed = srcFile.renameTo(dstFile)
                if (!renamed) {
                    // Fallback : copy + delete (cas partition différente, rare sur Android moderne).
                    srcFile.inputStream().use { input ->
                        dstFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    runCatching { srcFile.delete() }
                }
                attachmentDao.get().updateLocalUri(att.id, dstFile.absolutePath)
                moved++
            }.onFailure { Timber.w(it, "v1.14.7 migration: failed to move %s", att.localUri) }
        }

        Timber.i("v1.14.7 attachments migration: moved=%d skipped=%d", moved, skipped)
        runCatching {
            settings.update { s -> s.copy(advanced = s.advanced.copy(attachmentsMovedToFilesDirV147 = true)) }
        }
    }
}
