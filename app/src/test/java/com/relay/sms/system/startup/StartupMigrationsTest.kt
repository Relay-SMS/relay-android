/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.system.startup

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.categories.StickyCategoryStore
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.repository.GroupConversationRepair
import com.relay.sms.data.repository.MissingMmsRepair
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.sender.DefaultSmsAppChecker
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2eWireFormat
import com.relay.sms.e2e.EncryptedMessage
import com.relay.sms.e2e.MissedEncryptedRepair
import com.relay.sms.e2e.OlmMessageType
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Base64

/**
 * Pins down the behaviour of the cold-start migration consolidation (v1.24.0, Étage 1.2).
 *
 * The three migrations were moved verbatim; what is genuinely new — and what could silently break
 * things — is the global short-circuit and the fact that they now share one settings read and run
 * sequentially. These tests prove: the guard skips every database access when set, the migrations
 * still run and set their flags when it is not, the guard is only recorded once all three
 * individual flags are, and the dedup flag keeps its "only when clean" semantics.
 */
@Suppress("LargeClass")
class StartupMigrationsTest {

    @TempDir
    lateinit var tmp: File

    private val messageDao = mockk<MessageDao>(relaxed = true)
    private val conversationDao = mockk<ConversationDao>(relaxed = true)
    private val attachmentDao = mockk<AttachmentDao> {
        coEvery { findByLocalUriPrefix(any()) } returns emptyList()
    }
    private val mirror = mockk<ConversationMirror>()
    private val stickyCategories = mockk<StickyCategoryStore>(relaxed = true)
    private val groupRepair = mockk<GroupConversationRepair>()
    private val missingMmsRepair = mockk<MissingMmsRepair>()
    private val missedEncryptedRepair = mockk<MissedEncryptedRepair>()
    private val defaultSmsAppChecker = mockk<DefaultSmsAppChecker>()

    /**
     * 🔴 v1.27.2 — SANS CECI, LES COMPTES DE MOCK S ACCUMULENT ENTRE LES TESTS.
     *
     * Les mocks sont des proprietes de la classe et survivent d une methode a l autre : un
     * `coVerify(exactly = 1)` voyait donc les appels des tests precedents, et le resultat dependait
     * de l ORDRE d execution. Les tests existants passaient par chance — les nouveaux, ajoutes pour
     * LP-05, ont revele le probleme en echouant avec « 2 matching calls found, but needs exactly 1 »
     * en suite complete alors qu ils passaient en isolation.
     *
     * Un test dont le verdict depend de ses voisins ne prouve rien. On repart d une ardoise propre.
     */
    @BeforeEach
    fun resetMocks() {
        clearMocks(
            messageDao,
            conversationDao,
            attachmentDao,
            mirror,
            stickyCategories,
            groupRepair,
            missingMmsRepair,
            missedEncryptedRepair,
            defaultSmsAppChecker,
            answers = false,
        )
        coEvery { attachmentDao.findByLocalUriPrefix(any()) } returns emptyList()
        coEvery { attachmentDao.countKeylessPendingMediaSince(any()) } returns 0
        coEvery { groupRepair.repair() } returns GroupConversationRepair.Result(0, 0, true)
        coEvery { missingMmsRepair.repair() } returns MissingMmsRepair.Result(0, true)
        coEvery { missedEncryptedRepair.repair(any()) } returns MissedEncryptedRepair.Result(0, true)
        every { defaultSmsAppChecker.isDefault() } returns true
    }

    private fun context(): Context = mockk {
        every { cacheDir } returns File(tmp, "cache").apply { mkdirs() }
        every { filesDir } returns File(tmp, "files").apply { mkdirs() }
    }

    /** A SettingsRepository backed by an in-memory state whose `update` applies the transform. */
    private fun fakeSettings(initial: AppSettings): Pair<SettingsRepository, MutableStateFlow<AppSettings>> {
        val state = MutableStateFlow(initial)
        val repo = mockk<SettingsRepository> {
            every { flow } returns state
            coEvery { update(any()) } coAnswers {
                val transform = firstArg<(AppSettings) -> AppSettings>()
                state.value = transform(state.value)
            }
        }
        return repo to state
    }

    private fun migrations(settings: SettingsRepository) = StartupMigrations(
        settings = settings,
        messageDao = dagger.Lazy { messageDao },
        conversationDao = dagger.Lazy { conversationDao },
        attachmentDao = dagger.Lazy { attachmentDao },
        conversationMirror = dagger.Lazy { mirror },
        stickyCategories = dagger.Lazy { stickyCategories },
        groupRepair = dagger.Lazy { groupRepair },
        missingMmsRepair = dagger.Lazy { missingMmsRepair },
        missedEncryptedRepair = dagger.Lazy { missedEncryptedRepair },
        defaultSmsAppChecker = defaultSmsAppChecker,
        context = context(),
        io = Dispatchers.Unconfined,
    )

    @Test
    fun globalGuardSet_skipsEveryLegacyMigration() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val settings = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(startupDbMigrationsDone = true),
            ),
        ).first

        migrations(settings).run()

        // The whole point: an up-to-date install runs none of the LEGACY migrations.
        coVerify(exactly = 0) { messageDao.markAllIncomingAsRead() }
        coVerify(exactly = 0) { conversationDao.recomputeAllUnreadCounts() }
        coVerify(exactly = 0) { attachmentDao.findByLocalUriPrefix(any()) }
    }

    /**
     * 🔴 v1.27.2 (audit Codex du 2026-08-05, LP-05 / LP-07) — LE TEST QUE CODEX RECLAMAIT.
     *
     * Il part de l'etat exact d'une installation VICTIME des deux defauts : tous les anciens
     * drapeaux a `true`, court-circuit global compris. C'est la signature du probleme, pas son
     * absence — une base qui a deduplique sous une region fausse a precisement pose
     * `dedupSameNumberV1230`.
     *
     * Tant que les reparations vivaient derriere `startupDbMigrationsDone`, elles ne tournaient
     * JAMAIS sur le parc qu'elles visent. Ce test echoue si on les y remet.
     */
    @Test
    fun allLegacyFlagsSet_stillRunsTheV1272Repairs() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false // base propre
        val (settings, state) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(
                    startupDbMigrationsDone = true,
                    unreadResetV180 = true,
                    attachmentsMovedToFilesDirV147 = true,
                    dedupSameNumberV1230 = true,
                    staleConversationPreviewsRepairedV1240 = true,
                ),
            ),
        )

        migrations(settings).run()

        // Les deux reparations v1.27.2 ont bien tourne malgre le court-circuit global…
        coVerify(exactly = 1) { mirror.dedupeSameNumberConversations() }
        coVerify(exactly = 1) { conversationDao.deleteAllEmptyConversations() }
        // …et aucune migration heritee n'a ete rejouee au passage.
        coVerify(exactly = 0) { messageDao.markAllIncomingAsRead() }

        val advanced = state.first().advanced
        assertThat(advanced.identityDedupRepairedV1272).isTrue()
        assertThat(advanced.emptyConversationsPurgedV1272).isTrue()
    }

    /**
     * LP-05 garde la semantique « on ne memorise que sur une base propre » : tant que la passe
     * fusionne encore, le drapeau reste faux et on rejoue au demarrage suivant.
     */
    @Test
    fun v1272IdentityRepairStillMerging_doesNotRecordItsFlag() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns true // fusionne encore
        val (settings, state) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(
                    startupDbMigrationsDone = true,
                    dedupSameNumberV1230 = true,
                ),
            ),
        )

        migrations(settings).run()

        val advanced = state.first().advanced
        assertThat(advanced.identityDedupRepairedV1272).isFalse()
        // La purge des coquilles, elle, est idempotente : son drapeau se pose des la premiere passe.
        assertThat(advanced.emptyConversationsPurgedV1272).isTrue()
    }

    @Test
    fun freshState_runsEveryMigration_thenRecordsGlobalCompletion() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false // base clean
        val (settings, state) = fakeSettings(AppSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { messageDao.markAllIncomingAsRead() }
        coVerify(exactly = 1) { conversationDao.recomputeAllUnreadCounts() }
        coVerify(exactly = 1) { attachmentDao.findByLocalUriPrefix(any()) }
        // Deux appels : la reparation v1.27.2 (LP-05) puis la passe heritee. Sur une install
        // neuve les deux tournent, et c'est sans consequence — la dedup est idempotente.
        coVerify(exactly = 2) { mirror.dedupeSameNumberConversations() }

        val advanced = state.first().advanced
        assertThat(advanced.unreadResetV180).isTrue()
        assertThat(advanced.attachmentsMovedToFilesDirV147).isTrue()
        assertThat(advanced.dedupSameNumberV1230).isTrue()
        assertThat(advanced.startupDbMigrationsDone).isTrue()
    }

    @Test
    fun dedupStillMerging_keepsBothDedupAndGlobalFlagUnset_soItReRunsNextColdStart() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns true // still found duplicates
        val (settings, state) = fakeSettings(AppSettings())

        migrations(settings).run()

        val advanced = state.first().advanced
        // The two migrations that finished record their flags…
        assertThat(advanced.unreadResetV180).isTrue()
        assertThat(advanced.attachmentsMovedToFilesDirV147).isTrue()
        // …but dedup did not, so the global guard must stay off and let the next cold start retry.
        assertThat(advanced.dedupSameNumberV1230).isFalse()
        assertThat(advanced.startupDbMigrationsDone).isFalse()
    }

    @Test
    fun individualFlagsAlreadySet_areNotReRun() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, _) = fakeSettings(
            AppSettings().copy(
                // Global guard OFF, but unread+attachments already done individually.
                advanced = AppSettings().advanced.copy(
                    unreadResetV180 = true,
                    attachmentsMovedToFilesDirV147 = true,
                ),
            ),
        )

        migrations(settings).run()

        // Already-done migrations are skipped by their own guard.
        coVerify(exactly = 0) { messageDao.markAllIncomingAsRead() }
        coVerify(exactly = 0) { attachmentDao.findByLocalUriPrefix(any()) }
        // v1.27.2 (audit Codex du 2026-08-05, LP-05) — DEUX passes de deduplication desormais,
        // et c'est voulu : l'ancienne (`dedupSameNumberV1230`) et la reparation sous la regle
        // d'identite E.164 (`identityDedupRepairedV1272`), qui doit rejouer meme sur une base
        // s'etant deja declaree propre sous l'ancienne region. Meme raisonnement que
        // `freshState_runsEveryMigration_thenRecordsGlobalCompletion` : la dedup est idempotente,
        // donc la faire tourner deux fois est sans consequence.
        coVerify(exactly = 2) { mirror.dedupeSameNumberConversations() }
    }

    // ──────── Round 35 — sticky category backfill ────────

    @Test
    fun backfillRunsOnce_andRecordsItsFlag() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { stickyCategories.backfill() } returns 3
        val (settings, state) = fakeSettings(AppSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { stickyCategories.backfill() }
        assertThat(state.first().advanced.stickyCategoryBackfilledV20).isTrue()
        assertThat(state.first().advanced.stickyCategoryBackfilledV22).isTrue()
        assertThat(state.first().advanced.stickyCategoryBackfilledAutopay).isTrue()
        assertThat(state.first().advanced.stickyCategoryBackfilledTempPin).isTrue()
        assertThat(state.first().advanced.stickyCategoryBackfilledHomeWarranty).isTrue()
    }

    @Test
    fun backfillAlreadyDone_isNotReRun() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, _) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(
                    stickyCategoryBackfilledV20 = true,
                    stickyCategoryBackfilledV22 = true,
                    stickyCategoryBackfilledAutopay = true,
                    stickyCategoryBackfilledTempPin = true,
                    stickyCategoryBackfilledHomeWarranty = true,
                ),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 0) { stickyCategories.backfill() }
    }

    /**
     * Spam follow-up — the second pass: an install that already ran
     * the round-35 pass (V20 flag set) still runs the backfill once
     * under the new flag, so conversations the first pass filed as
     * all-plain are re-examined under the new classifier signals.
     */
    @Test
    fun backfillSecondPassRunsWhenV20DoneAndV22NotDone() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { stickyCategories.backfill() } returns 2
        val (settings, state) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(stickyCategoryBackfilledV20 = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { stickyCategories.backfill() }
        assertThat(state.first().advanced.stickyCategoryBackfilledV20).isTrue()
        assertThat(state.first().advanced.stickyCategoryBackfilledV22).isTrue()
    }

    /**
     * Autopay follow-up (2026-12-05) — the third pass: an install that
     * already ran both earlier passes (V20 + V22 flags set, the fleet
     * holding the Mint thread stored Promotional) still runs the
     * backfill once under the new flag, so Promotional-stored threads
     * are re-examined under the completed-autopay signals.
     */
    @Test
    fun backfillThirdPassRunsWhenV20AndV22DoneAndAutopayNotDone() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { stickyCategories.backfill() } returns 1
        val (settings, state) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(
                    stickyCategoryBackfilledV20 = true,
                    stickyCategoryBackfilledV22 = true,
                ),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { stickyCategories.backfill() }
        assertThat(state.first().advanced.stickyCategoryBackfilledAutopay).isTrue()
    }

    /**
     * Temp-PIN follow-up (2026-12-05) — the fourth pass: an install
     * that already ran the three earlier passes (the fleet holding the
     * Verizon thread stored Promotional) still runs the backfill once
     * under the new flag, so Promotional-stored threads are
     * re-examined under the temp-PIN OTP signals.
     */
    @Test
    fun backfillFourthPassRunsWhenEarlierPassesDoneAndTempPinNotDone() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { stickyCategories.backfill() } returns 1
        val (settings, state) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(
                    stickyCategoryBackfilledV20 = true,
                    stickyCategoryBackfilledV22 = true,
                    stickyCategoryBackfilledAutopay = true,
                ),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { stickyCategories.backfill() }
        assertThat(state.first().advanced.stickyCategoryBackfilledTempPin).isTrue()
    }

    /**
     * Home-warranty follow-up (2026-12-28) — the fifth pass: an
     * install that already ran the four earlier passes (the fleet
     * holding the American Home Warranty thread stored Personal)
     * still runs the backfill once under the new flag, so
     * Personal-stored threads are re-examined under the
     * home-warranty pitch pair.
     */
    @Test
    fun backfillFifthPassRunsWhenEarlierPassesDoneAndHomeWarrantyNotDone() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { stickyCategories.backfill() } returns 1
        val (settings, state) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(
                    stickyCategoryBackfilledV20 = true,
                    stickyCategoryBackfilledV22 = true,
                    stickyCategoryBackfilledAutopay = true,
                    stickyCategoryBackfilledTempPin = true,
                ),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { stickyCategories.backfill() }
        assertThat(state.first().advanced.stickyCategoryBackfilledHomeWarranty).isTrue()
    }

    /**
     * Round 35 — the backfill lives BEFORE the global short-circuit, like
     * the v1.27.2 repairs: the fleet it targets (conversations the
     * spammers already reached) already has every legacy flag set. This
     * test fails if it is moved behind the guard.
     */
    @Test
    fun backfillRunsEvenWhenGlobalGuardSet() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { stickyCategories.backfill() } returns 1
        val (settings, state) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(
                    startupDbMigrationsDone = true,
                    unreadResetV180 = true,
                    attachmentsMovedToFilesDirV147 = true,
                    dedupSameNumberV1230 = true,
                    staleConversationPreviewsRepairedV1240 = true,
                ),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { stickyCategories.backfill() }
        assertThat(state.first().advanced.stickyCategoryBackfilledV20).isTrue()
        assertThat(state.first().advanced.stickyCategoryBackfilledV22).isTrue()
    }

    // ──────── Round 50 — group conversation repair ────────

    @Test
    fun groupRepairRunsOnce_andRecordsItsFlagOnACompletePass() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { groupRepair.repair() } returns GroupConversationRepair.Result(2, 1, true)
        val (settings, state) = fakeSettings(AppSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { groupRepair.repair() }
        assertThat(state.first().advanced.groupConversationsRepairedV26).isTrue()
    }

    @Test
    fun groupRepairIncomplete_doesNotRecordItsFlag_soItRetriesNextColdStart() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { groupRepair.repair() } returns GroupConversationRepair.Result(0, 0, false)
        val (settings, state) = fakeSettings(AppSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { groupRepair.repair() }
        assertThat(state.first().advanced.groupConversationsRepairedV26).isFalse()
    }

    @Test
    fun groupRepairAlreadyDone_isNotReRun() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, _) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(groupConversationsRepairedV26 = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 0) { groupRepair.repair() }
    }

    /**
     * Round 50 — the repair lives BEFORE the global short-circuit, like
     * the v1.27.2 repairs and the backfill: the fleet it targets (group
     * threads misfiled as 1:1s by the old import) already has every
     * legacy flag set. This test fails if it is moved behind the guard.
     */
    @Test
    fun groupRepairRunsEvenWhenGlobalGuardSet() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { groupRepair.repair() } returns GroupConversationRepair.Result(1, 0, true)
        val (settings, state) = fakeSettings(
            AppSettings().copy(
                advanced = AppSettings().advanced.copy(
                    startupDbMigrationsDone = true,
                    unreadResetV180 = true,
                    attachmentsMovedToFilesDirV147 = true,
                    dedupSameNumberV1230 = true,
                    staleConversationPreviewsRepairedV1240 = true,
                ),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { groupRepair.repair() }
        assertThat(state.first().advanced.groupConversationsRepairedV26).isTrue()
    }

    // ──────── Round 60 — missing-MMS repair ────────

    private fun importedSettings(): AppSettings = AppSettings().copy(
        advanced = AppSettings().advanced.copy(mmsImportCompleted = true, awaySmsWatermark = 0L),
    )

    /** A decrypt-failed text placeholder row, as the round-62 repair wrote it. */
    private fun decryptFailedPlaceholder(id: Long, conversationId: Long, ciphertext: String) =
        MessageEntity(
            id = id,
            conversationId = conversationId,
            telephonyUri = "content://sms/$id",
            address = "+15551234567",
            body = "",
            type = MessageType.SMS,
            direction = MessageDirection.INCOMING,
            date = 1_700_000_000_000L,
            dateSent = null,
            decryptFailed = true,
            ciphertext = ciphertext,
        )

    /** Kept ciphertext of the given Olm type, as the retry path would parse it. */
    private fun ciphertextOf(type: OlmMessageType): String = Base64.getEncoder().encodeToString(
        E2eWireFormat.encodePayload(
            EncryptedMessage(type, ByteArray(16) { it.toByte() }),
            if (type == OlmMessageType.GROUP) {
                E2eWireFormat.PayloadType.GROUP_TEXT
            } else {
                E2eWireFormat.PayloadType.TEXT
            },
        ),
    )

    @Test
    fun missingMmsRepairRunsOnce_andRecordsItsFlagOnACompletePass() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { missingMmsRepair.repair() } returns MissingMmsRepair.Result(3, true)
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { missingMmsRepair.repair() }
        assertThat(state.first().advanced.missingMmsRepairedV60).isTrue()
    }

    @Test
    fun missingMmsRepairIncomplete_doesNotRecordItsFlag_soItRetriesNextColdStart() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { missingMmsRepair.repair() } returns MissingMmsRepair.Result(0, false)
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { missingMmsRepair.repair() }
        assertThat(state.first().advanced.missingMmsRepairedV60).isFalse()
    }

    @Test
    fun missingMmsRepairSkippedBeforeImport_soAnEmptyDatabaseNeverConsumesItsFlag() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        // AppSettings() has mmsImportCompleted = false: a fresh
        // install whose database is empty.
        val (settings, state) = fakeSettings(AppSettings())

        migrations(settings).run()

        coVerify(exactly = 0) { missingMmsRepair.repair() }
        assertThat(state.first().advanced.missingMmsRepairedV60).isFalse()
    }

    @Test
    fun missingMmsRepairAlreadyDone_isNotReRun() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, _) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(missingMmsRepairedV60 = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 0) { missingMmsRepair.repair() }
    }

    // Round 62 — the missed-encrypted repair: ciphertext fragments
    // that arrived while another app was the default SMS app are
    // re-fed through the live decrypt path on the first cold start
    // after Relay regains default. Same one-shot shape as the
    // round-60 MMS repair, plus the default-app + hub gates.

    @Test
    fun missedEncryptedRepairRunsOnce_andRecordsItsFlagOnACompletePass() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { missedEncryptedRepair.repair(any()) } returns MissedEncryptedRepair.Result(2, true)
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { missedEncryptedRepair.repair(any()) }
        assertThat(state.first().advanced.missedEncryptedRepairedV62).isTrue()
    }

    @Test
    fun missedEncryptedRepairIncomplete_doesNotRecordItsFlag_soItRetriesNextColdStart() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { missedEncryptedRepair.repair(any()) } returns MissedEncryptedRepair.Result(0, false)
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { missedEncryptedRepair.repair(any()) }
        assertThat(state.first().advanced.missedEncryptedRepairedV62).isFalse()
    }

    @Test
    fun missedEncryptedRepairSkippedBeforeImport_soAnEmptyDatabaseNeverConsumesItsFlag() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        // AppSettings() has mmsImportCompleted = false: a fresh
        // install whose database is empty — and which holds no
        // sessions, so every old fragment would decrypt-fail.
        val (settings, state) = fakeSettings(AppSettings())

        migrations(settings).run()

        coVerify(exactly = 0) { missedEncryptedRepair.repair(any()) }
        assertThat(state.first().advanced.missedEncryptedRepairedV62).isFalse()
    }

    @Test
    fun missedEncryptedRepairSkippedWhileAnotherAppIsDefault() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        every { defaultSmsAppChecker.isDefault() } returns false
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        // The scenario IS the regain: while Google Messages (or any
        // other app) is default, nothing is recovered — the pass
        // runs on the first cold start after the user switches back.
        coVerify(exactly = 0) { missedEncryptedRepair.repair(any()) }
        assertThat(state.first().advanced.missedEncryptedRepairedV62).isFalse()
    }

    @Test
    fun missedEncryptedRepairSkippedInClientMode() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, state) = fakeSettings(
            importedSettings().copy(mode = DeviceMode.CLIENT),
        )

        migrations(settings).run()

        // A linked device must never hold an E2E identity; the
        // live path drops fragments there anyway.
        coVerify(exactly = 0) { missedEncryptedRepair.repair(any()) }
        assertThat(state.first().advanced.missedEncryptedRepairedV62).isFalse()
    }

    @Test
    fun missedEncryptedRepairAlreadyDone_isNotReRun() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, _) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(missedEncryptedRepairedV62 = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 0) { missedEncryptedRepair.repair(any()) }
    }

    @Test
    fun missedEncryptedRepairNoAwayWatermark_seedsWithoutScanningHistory() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, state) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(awaySmsWatermark = null),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 0) { missedEncryptedRepair.repair(any()) }
        assertThat(state.first().advanced.missedEncryptedRepairedV62).isTrue()
    }

    // 2026-12-17 (Kristin) — exactly one repair per observed
    // away period: with the flag set, even a keyless pending
    // media row does NOT re-run the pass on resume. Losing the
    // default role clears the flag for the next switch-back.
    @Test
    fun missedEncryptedRepairFlagSet_keylessPendingMedia_doesNotReRunRepair() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { attachmentDao.countKeylessPendingMediaSince(any()) } returns 2
        val (settings, state) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(missedEncryptedRepairedV62 = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 0) { missedEncryptedRepair.repair(any()) }
        assertThat(state.first().advanced.missedEncryptedRepairedV62).isTrue()
    }

    @Test
    fun missedEncryptedRepairIfOwed_flagSetAndNothingPending_doesNotRepair() = runTest {
        val (settings, _) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(missedEncryptedRepairedV62 = true),
            ),
        )

        migrations(settings).repairMissedEncryptedIfOwed()

        coVerify(exactly = 0) { missedEncryptedRepair.repair(any()) }
    }

    // Round 63 — one-shot purge of the decrypt-failed text
    // placeholders the round-62 repair wrote on fresh installs.

    @Test
    fun decryptFailedPlaceholderPurge_removesOldPlaceholders_andRecordsItsFlag() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { messageDao.findDecryptFailedTextPlaceholders(any()) } returns listOf(
            decryptFailedPlaceholder(101L, 11L, ciphertextOf(OlmMessageType.NORMAL)),
            decryptFailedPlaceholder(102L, 12L, ciphertextOf(OlmMessageType.NORMAL)),
        )
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        coVerify(exactly = 1) { messageDao.delete(101L) }
        coVerify(exactly = 1) { messageDao.delete(102L) }
        coVerify(exactly = 1) { messageDao.refreshConversationPreview(11L) }
        coVerify(exactly = 1) { messageDao.refreshConversationPreview(12L) }
        coVerify(exactly = 1) { conversationDao.recomputeUnreadCount(11L) }
        coVerify(exactly = 1) { conversationDao.recomputeUnreadCount(12L) }
        assertThat(state.first().advanced.decryptFailedPlaceholdersPurgedV63).isTrue()
    }

    @Test
    fun decryptFailedPlaceholderPurge_sparesPreKeyPlaceholders() = runTest {
        // A kept PRE_KEY ciphertext can still decrypt on retry
        // (it creates its session on decrypt), so it stays.
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { messageDao.findDecryptFailedTextPlaceholders(any()) } returns listOf(
            decryptFailedPlaceholder(101L, 11L, ciphertextOf(OlmMessageType.PRE_KEY)),
        )
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        coVerify(exactly = 0) { messageDao.delete(any()) }
        assertThat(state.first().advanced.decryptFailedPlaceholdersPurgedV63).isTrue()
    }

    @Test
    fun decryptFailedPlaceholderPurge_runsWhenRound62AlreadyDone_butRepairDoesNotReRun() = runTest {
        // Kristin's phone: the round-62 pass already ran (its flag
        // is set) and wrote the placeholders — the purge must still
        // run under its own flag, while the repair stays done.
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { messageDao.findDecryptFailedTextPlaceholders(any()) } returns listOf(
            decryptFailedPlaceholder(101L, 11L, ciphertextOf(OlmMessageType.NORMAL)),
        )
        val (settings, state) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(missedEncryptedRepairedV62 = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { messageDao.delete(101L) }
        coVerify(exactly = 0) { missedEncryptedRepair.repair(any()) }
        assertThat(state.first().advanced.decryptFailedPlaceholdersPurgedV63).isTrue()
    }

    @Test
    fun decryptFailedPlaceholderPurgeAlreadyDone_isNotReRun() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, _) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(
                    decryptFailedPlaceholdersPurgedV63 = true,
                ),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 0) { messageDao.findDecryptFailedTextPlaceholders(any()) }
    }

    @Test
    fun decryptFailedPlaceholderPurgeFailed_doesNotRecordItsFlag_soItRetriesNextColdStart() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { messageDao.findDecryptFailedTextPlaceholders(any()) } throws
            RuntimeException("db locked")
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        assertThat(state.first().advanced.decryptFailedPlaceholdersPurgedV63).isFalse()
    }

    // Round 68 — one-shot pass that marks the decrypt-failed
    // placeholders still on the phone read (the round-63 purge
    // could not clear them: its predicate missed conflict-marked
    // fragment rows, media failures, and placeholders written
    // after it ran) and recomputes the unread counts.

    @Test
    fun decryptFailedPlaceholderReadPass_marksRowsRead_recomputesCounts_andRecordsItsFlag() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { messageDao.markDecryptFailedAsRead() } returns 3
        // unreadResetV180 already done, so the recompute below is
        // this pass's alone — not the legacy migration's.
        val (settings, state) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(unreadResetV180 = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { messageDao.markDecryptFailedAsRead() }
        coVerify(exactly = 1) { conversationDao.recomputeAllUnreadCounts() }
        assertThat(state.first().advanced.decryptFailedPlaceholdersReadV68).isTrue()
    }

    @Test
    fun decryptFailedPlaceholderReadPass_withNothingToMark_recordsItsFlagWithoutRecomputing() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { messageDao.markDecryptFailedAsRead() } returns 0
        val (settings, state) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(unreadResetV180 = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { messageDao.markDecryptFailedAsRead() }
        coVerify(exactly = 0) { conversationDao.recomputeAllUnreadCounts() }
        assertThat(state.first().advanced.decryptFailedPlaceholdersReadV68).isTrue()
    }

    @Test
    fun decryptFailedPlaceholderReadPassAlreadyDone_isNotReRun() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        val (settings, _) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(
                    decryptFailedPlaceholdersReadV68 = true,
                ),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 0) { messageDao.markDecryptFailedAsRead() }
    }

    @Test
    fun decryptFailedPlaceholderReadPassFailed_doesNotRecordItsFlag_soItRetriesNextColdStart() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { messageDao.markDecryptFailedAsRead() } throws RuntimeException("db locked")
        val (settings, state) = fakeSettings(importedSettings())

        migrations(settings).run()

        assertThat(state.first().advanced.decryptFailedPlaceholdersReadV68).isFalse()
    }

    @Test
    fun blankIncomingSmsPurge_removesRows_andRecordsItsFlag() = runTest {
        coEvery { mirror.dedupeSameNumberConversations() } returns false
        coEvery { messageDao.findBlankIncomingSmsRows() } returns listOf(
            MessageEntity(
                id = 201L,
                conversationId = 21L,
                telephonyUri = "content://sms/201",
                address = "+15551234567",
                body = "",
                type = MessageType.SMS,
                direction = MessageDirection.INCOMING,
                date = 1_700_000_000_000L,
                dateSent = null,
            ),
        )
        val (settings, state) = fakeSettings(
            importedSettings().copy(
                advanced = importedSettings().advanced.copy(startupDbMigrationsDone = true),
            ),
        )

        migrations(settings).run()

        coVerify(exactly = 1) { messageDao.delete(201L) }
        coVerify(exactly = 1) { messageDao.refreshConversationPreview(21L) }
        coVerify(exactly = 1) { conversationDao.recomputeUnreadCount(21L) }
        assertThat(state.first().advanced.blankIncomingSmsPurged20261207).isTrue()
    }
}
