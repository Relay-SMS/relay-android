/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.system.receiver

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.mms.IntegrationMmsRecu
import com.relay.sms.data.mms.IntegrationMmsRecu.Resultat
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.data.sms.SimSelfNumber
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.SendingSettings
import com.relay.sms.e2e.E2eMediaCaptionRestorer
import com.relay.sms.e2e.E2eMediaKeyRequester
import com.relay.sms.pdu.EncodedStringValue
import com.relay.sms.pdu.PduBody
import com.relay.sms.pdu.PduPart
import com.relay.sms.pdu.RetrieveConf
import com.relay.sms.system.notifications.IncomingMessageNotifier
import com.relay.sms.system.notifications.MmsFailureNotifier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * v1.28.9 (F17) — **le sort du PDU et les notifications, pour chaque issue de l'écriture.**
 *
 * Le traitement est partagé par le receveur et la reprise : une issue mal rendue garderait un PDU pour
 * rien, ou pire, effacerait la seule copie d'un média non écrit. L'écriture est simulée — elle a son test
 * sur un vrai Room, `IntegrationMmsRecuTest` — ; ce qui est tenu ici, c'est ce qu'on DÉCIDE de chacun de
 * ses résultats, et ce qu'on passe jusqu'à elle.
 */
class TraitementMmsRecuTest {

    private val blocage = mockk<IncomingBlockPolicy> { coEvery { doitEcarter(any()) } returns false }
    private val reglages = mockk<AppSettingsSource> { coEvery { hydratedOrNull() } returns AppSettings() }
    private val identite = mockk<PhoneIdentity> { coEvery { snapshot() } returns PhoneIdentity.Snapshot("FR") }
    private val simSelf = mockk<SimSelfNumber> { every { ownNumber(any()) } answers { null } }
    private val integration = mockk<IntegrationMmsRecu>()
    private val messages = mockk<MessageDao> {
        coEvery { findById(ID) } returns mockk<MessageEntity> { every { conversationId } returns CONVERSATION }
    }
    private val notifier = mockk<IncomingMessageNotifier>(relaxed = true)
    private val echecs = mockk<MmsFailureNotifier>(relaxed = true)
    private val cles = mockk<E2eMediaKeyRequester>(relaxed = true)

    private val traitement =
        TraitementMmsRecu(blocage, reglages, identite, simSelf, integration, messages, notifier, echecs, cles)

    private fun conf() = RetrieveConf().apply {
        setFrom(EncodedStringValue("$ALICE/TYPE=PLMN"))
        setDate(1_700_000_000L)
        setBody(PduBody())
    }

    /** Round 71 — un MMS portant les parties données. */
    private fun confAvecParties(vararg parties: PduPart) = RetrieveConf().apply {
        setFrom(EncodedStringValue("$ALICE/TYPE=PLMN"))
        setDate(1_700_000_000L)
        setBody(PduBody().apply { parties.forEach { addPart(it) } })
    }

    /** Round 71 — une partie média chiffrée (`relay-media-<id>.bin`, octet-stream). */
    private fun partieChiffree(fileId: String) = PduPart().apply {
        setContentType("application/octet-stream".toByteArray(Charsets.US_ASCII))
        setData(byteArrayOf(1, 2, 3))
        setContentLocation(RelayMediaFilename.fileNameFor(fileId).toByteArray(Charsets.US_ASCII))
    }

    /** Round 71 — une partie ordinaire (image, nom usuel). */
    private fun partieOrdinaire() = PduPart().apply {
        setContentType("image/jpeg".toByteArray(Charsets.US_ASCII))
        setData(byteArrayOf(4, 5, 6))
        setContentLocation("photo.jpg".toByteArray(Charsets.US_ASCII))
    }

    /** Round 71 — un binaire ordinaire : le MIME seul ne suffit pas, le nom doit être relay-media. */
    private fun partieBinaireOrdinaire() = PduPart().apply {
        setContentType("application/octet-stream".toByteArray(Charsets.US_ASCII))
        setData(byteArrayOf(7, 8))
        setContentLocation("fichier.bin".toByteArray(Charsets.US_ASCII))
    }

    private suspend fun traiter(resultat: Resultat, conf: RetrieveConf = conf()): TraitementMmsRecu.Issue {
        coEvery { integration.integrer(any(), any(), any(), any(), any(), any()) } returns resultat
        return traitement.traiter(conf, CLE, 1, null) { true }
    }

    @Test
    fun `un expediteur ecarte ne fait rien ecrire, et son PDU part sans etre consigne`() = runTest {
        // L'adresse soumise à la liste noire est déjà NETTOYÉE du suffixe de passerelle (audit H5).
        coEvery { blocage.doitEcarter(ALICE) } returns true

        val issue = traitement.traiter(conf(), CLE, 1, null) { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = false))
        coVerify(exactly = 0) { integration.integrer(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `un MMS sans aucun expediteur n'est pas ecrit sous une adresse vide`() = runTest {
        val sansFrom = RetrieveConf().apply {
            setDate(1_700_000_000L)
            setBody(PduBody())
        }

        val issue = traitement.traiter(sansFrom, CLE, 1, null) { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = false))
        coVerify(exactly = 0) { integration.integrer(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { notifier.notifyIncoming(any(), any(), any(), any()) }
    }

    /** Contrôle : sans `From:`, l'indice de la notification WAP-Push suffit — le garde ne doit pas l'écarter. */
    @Test
    fun `sans From, l'indice WAP-Push donne l'expediteur et le message est ecrit`() = runTest {
        coEvery { integration.integrer(any(), any(), any(), any(), any(), any()) } returns Resultat.Ecrit(ID)
        val sansFrom = RetrieveConf().apply {
            setDate(1_700_000_000L)
            setBody(PduBody())
        }

        val issue = traitement.traiter(sansFrom, CLE, 1, "$ALICE/TYPE=PLMN") { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 1) { notifier.notifyIncoming(ALICE, any(), ID, CONVERSATION) }
    }

    @Test
    fun `un message ecrit est notifie et son PDU part`() = runTest {
        val issue = traiter(Resultat.Ecrit(ID))

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 1) { notifier.notifyIncoming(ALICE, any(), ID, CONVERSATION) }
        coVerify(exactly = 0) { echecs.notifyFailure(any(), any(), any()) }
    }

    @Test
    fun `un media non ecrit garde le PDU et le dit`() = runTest {
        val issue = traiter(Resultat.EcritIncomplet(ID))

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = true, consigner = true))
        coVerify(exactly = 1) { echecs.notifyFailure(MmsFailureNotifier.Reason.DOWNLOAD_FAILED, ALICE, any()) }
        coVerify(exactly = 1) { notifier.notifyIncoming(ALICE, any(), ID, CONVERSATION) }
    }

    @Test
    fun `une reprise qui ne complete toujours pas garde le PDU, sans notifier de nouveau`() = runTest {
        val issue = traiter(Resultat.ToujoursIncomplet(ID))

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = true, consigner = true))
        coVerify(exactly = 0) { notifier.notifyIncoming(any(), any(), any(), any()) }
        coVerify(exactly = 0) { echecs.notifyFailure(any(), any(), any()) }
    }

    /** Un message supprimé depuis est consigné lui aussi : son exemplaire suivant ne doit pas le ressusciter. */
    @Test
    fun `un doublon, une completion ou un message disparu consomment le PDU sans notifier`() = runTest {
        for (resultat in listOf(Resultat.DejaComplet(ID), Resultat.Complete(ID), Resultat.Disparu)) {
            assertThat(traiter(resultat)).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        }
        coVerify(exactly = 0) { notifier.notifyIncoming(any(), any(), any(), any()) }
        coVerify(exactly = 0) { echecs.notifyFailure(any(), any(), any()) }
    }

    @Test
    fun `une notification qui leve ne change pas le sort du PDU`() = runTest {
        coEvery { notifier.notifyIncoming(any(), any(), any(), any()) } throws IllegalStateException("canal")

        val issue = traiter(Resultat.Ecrit(ID))

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
    }

    @Test
    fun `la cle, la SIM et la porte du PDU vont jusqu'a l'ecriture`() = runTest {
        var porteLue = false
        coEvery { integration.integrer(any(), 1, null, false, CLE, any()) } answers {
            porteLue = arg<() -> Boolean>(5).invoke()
            Resultat.DejaComplet(ID)
        }

        val issue = traitement.traiter(conf(), CLE, 1, null) { true }

        assertThat(issue.garderLePdu).isFalse()
        assertThat(porteLue).isTrue()
    }

    @Test
    fun `un MMS de groupe porte ses membres jusqu'a l'ecriture quand le reglage et mon numero le permettent`() =
        runTest {
            coEvery { reglages.hydratedOrNull() } returns
                AppSettings(sending = SendingSettings(groupMms = true, userMsisdn = MOI))
            val vus = mutableListOf<List<PhoneAddress>?>()
            coEvery { integration.integrer(any(), any(), captureNullable(vus), any(), any(), any()) } returns
                Resultat.DejaComplet(ID)
            val conf = conf().apply {
                addTo(EncodedStringValue(MOI))
                addTo(EncodedStringValue(BOB))
            }

            traitement.traiter(conf, CLE, 1, null) { true }

            assertThat(vus.single()?.map { it.raw }).containsExactly(ALICE, BOB).inOrder()
        }

    @Test
    fun `sans mon numero, le meme MMS passe ses participants avec inclutSoi`() = runTest {
        coEvery { reglages.hydratedOrNull() } returns
            AppSettings(sending = SendingSettings(groupMms = true, userMsisdn = null))
        val vus = mutableListOf<List<PhoneAddress>?>()
        val drapeaux = mutableListOf<Boolean>()
        coEvery {
            integration.integrer(any(), any(), captureNullable(vus), capture(drapeaux), any(), any())
        } returns Resultat.DejaComplet(ID)
        val conf = conf().apply {
            addTo(EncodedStringValue(MOI))
            addTo(EncodedStringValue(BOB))
        }

        traitement.traiter(conf, CLE, 1, null) { true }

        // Les participants bruts, nous compris (ALICE est l'expéditrice, MOI et BOB en To).
        assertThat(vus.single()?.map { it.raw }).containsExactly(ALICE, MOI, BOB).inOrder()
        assertThat(drapeaux.single()).isTrue()
    }

    /** Round 14 — sans « Mon numéro » saisi, le numéro de la SIM reconstitue le groupe. */
    @Test
    fun `sans mon numero saisi, le numero SIM reconstitue le groupe sans inclutSoi`() = runTest {
        coEvery { reglages.hydratedOrNull() } returns
            AppSettings(sending = SendingSettings(groupMms = true, userMsisdn = null))
        every { simSelf.ownNumber(any()) } returns MOI
        val vus = mutableListOf<List<PhoneAddress>?>()
        val drapeaux = mutableListOf<Boolean>()
        coEvery {
            integration.integrer(any(), any(), captureNullable(vus), capture(drapeaux), any(), any())
        } returns Resultat.DejaComplet(ID)
        val conf = conf().apply {
            addTo(EncodedStringValue(MOI))
            addTo(EncodedStringValue(BOB))
        }

        traitement.traiter(conf, CLE, 1, null) { true }

        // MOI est retiré grâce à la SIM : les membres sont ceux du groupe, sans drapeau.
        assertThat(vus.single()?.map { it.raw }).containsExactly(ALICE, BOB).inOrder()
        assertThat(drapeaux.single()).isFalse()
    }

    /** Round 14 — le réglage gagne sur la SIM quand il est renseigné (la SIM n'est pas lue). */
    @Test
    fun `mon numero saisi gagne sur le numero SIM`() = runTest {
        coEvery { reglages.hydratedOrNull() } returns
            AppSettings(sending = SendingSettings(groupMms = true, userMsisdn = MOI))
        every { simSelf.ownNumber(any()) } returns BOB
        val vus = mutableListOf<List<PhoneAddress>?>()
        coEvery { integration.integrer(any(), any(), captureNullable(vus), any(), any(), any()) } returns
            Resultat.DejaComplet(ID)
        val conf = conf().apply {
            addTo(EncodedStringValue(MOI))
            addTo(EncodedStringValue(BOB))
        }

        traitement.traiter(conf, CLE, 1, null) { true }

        // MOI (le réglage) est retiré, BOB reste membre : la SIM n'a pas servi.
        assertThat(vus.single()?.map { it.raw }).containsExactly(ALICE, BOB).inOrder()
        verify(exactly = 0) { simSelf.ownNumber(any()) }
    }

    @Test
    fun `sans le reglage, le meme MMS reste une conversation ordinaire`() = runTest {
        coEvery { reglages.hydratedOrNull() } returns
            AppSettings(sending = SendingSettings(groupMms = false, userMsisdn = MOI))
        val vus = mutableListOf<List<PhoneAddress>?>()
        coEvery { integration.integrer(any(), any(), captureNullable(vus), any(), any(), any()) } returns
            Resultat.DejaComplet(ID)
        val conf = conf().apply {
            addTo(EncodedStringValue(MOI))
            addTo(EncodedStringValue(BOB))
        }

        traitement.traiter(conf, CLE, 1, null) { true }

        assertThat(vus).containsExactly(null)
    }

    /** Round 71 — la clé est demandée dès l'arrivée, pas à la prochaine ouverture du fil. */
    @Test
    fun `une partie chiffree ecrite demande sa cle a l'expediteur des l'arrivee`() = runTest {
        val issue = traiter(Resultat.Ecrit(ID), confAvecParties(partieChiffree(FILE_ID)))

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 1) { cles.requestMediaKey(ALICE, FILE_ID, 1, any()) }
    }

    /** Round 71 — une demande par fichier, pas une par partie confondue : deux fichiers, deux demandes. */
    @Test
    fun `chaque partie chiffree demande sa propre cle`() = runTest {
        traiter(Resultat.Ecrit(ID), confAvecParties(partieChiffree(FILE_ID), partieChiffree(AUTRE_FILE_ID)))

        coVerify(exactly = 1) { cles.requestMediaKey(ALICE, FILE_ID, 1, any()) }
        coVerify(exactly = 1) { cles.requestMediaKey(ALICE, AUTRE_FILE_ID, 1, any()) }
    }

    /** Round 71 — ni le MIME seul ni un nom ordinaire ne déclenche de demande. */
    @Test
    fun `une partie ordinaire ne demande aucune cle`() = runTest {
        traiter(Resultat.Ecrit(ID), confAvecParties(partieOrdinaire(), partieBinaireOrdinaire()))

        coVerify(exactly = 0) { cles.requestMediaKey(any(), any(), any(), any()) }
    }

    /** Round 71 — la ligne est écrite même si le média ne l'est pas : la clé est demandée aussi. */
    @Test
    fun `un media non ecrit demande sa cle aussi`() = runTest {
        val issue = traiter(Resultat.EcritIncomplet(ID), confAvecParties(partieChiffree(FILE_ID)))

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = true, consigner = true))
        coVerify(exactly = 1) { cles.requestMediaKey(ALICE, FILE_ID, 1, any()) }
    }

    /** Round 71 — sans nouvelle écriture, rien de nouveau à demander : la passe précédente a déjà demandé. */
    @Test
    fun `sans nouvelle ecriture, aucune cle n'est demandee`() = runTest {
        val conf = confAvecParties(partieChiffree(FILE_ID))
        val sansEcriture = listOf(
            Resultat.DejaComplet(ID),
            Resultat.Complete(ID),
            Resultat.ToujoursIncomplet(ID),
            Resultat.Disparu,
        )
        for (resultat in sansEcriture) {
            traiter(resultat, conf)
        }

        coVerify(exactly = 0) { cles.requestMediaKey(any(), any(), any(), any()) }
    }

    /** Round 71 — une demande qui lève ne change pas le sort du PDU, comme une notification qui lève. */
    @Test
    fun `une demande de cle qui leve ne change pas le sort du PDU`() = runTest {
        val clesQuiLevent = mockk<E2eMediaKeyRequester> {
            coEvery { requestMediaKey(any(), any(), any(), any()) } throws IllegalStateException("radio")
        }
        val traitementLocal = TraitementMmsRecu(
            blocage, reglages, identite, simSelf, integration, messages, notifier, echecs, clesQuiLevent,
        )
        coEvery { integration.integrer(any(), any(), any(), any(), any(), any()) } returns Resultat.Ecrit(ID)

        val issue = traitementLocal.traiter(confAvecParties(partieChiffree(FILE_ID)), CLE, 1, null) { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 1) { notifier.notifyIncoming(ALICE, any(), ID, CONVERSATION) }
    }

    /** Round 71 — la clé est déjà arrivée : la notification porte la légende, pas le libellé média. */
    @Test
    fun `une legende deja dechiffrable est notifiee au lieu du libelle media`() = runTest {
        val restaurateur = mockk<E2eMediaCaptionRestorer> {
            coEvery { restoreForMessage(ID) } returns E2eMediaCaptionRestorer.RestoredCaption(
                messageId = ID,
                conversationId = CONVERSATION,
                address = ALICE,
                caption = "beach day",
                wasUnread = true,
            )
        }
        val traitementLocal = TraitementMmsRecu(
            blocage, reglages, identite, simSelf, integration, messages, notifier, echecs, cles,
            restaurateur,
        )
        coEvery { integration.integrer(any(), any(), any(), any(), any(), any()) } returns Resultat.Ecrit(ID)

        val issue = traitementLocal.traiter(conf(), CLE, 1, null) { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 1) { notifier.notifyIncoming(ALICE, "beach day", ID, CONVERSATION) }
    }

    /** Round 71 — sans légende à restaurer (clé pas encore là), la notification garde le libellé média. */
    @Test
    fun `sans legende a restaurer, la notification garde le libelle media`() = runTest {
        val restaurateur = mockk<E2eMediaCaptionRestorer> {
            coEvery { restoreForMessage(ID) } returns null
        }
        val traitementLocal = TraitementMmsRecu(
            blocage, reglages, identite, simSelf, integration, messages, notifier, echecs, cles,
            restaurateur,
        )
        coEvery { integration.integrer(any(), any(), any(), any(), any(), any()) } returns Resultat.Ecrit(ID)

        val issue = traitementLocal.traiter(conf(), CLE, 1, null) { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 1) { notifier.notifyIncoming(ALICE, "[MMS]", ID, CONVERSATION) }
    }

    /** A text-only MMS part carrying [text] as its caption. */
    private fun partieTexte(text: String) = PduPart().apply {
        setContentType("text/plain".toByteArray(Charsets.US_ASCII))
        setData(text.toByteArray(Charsets.UTF_8))
    }

    private fun traitementAvecMiroir(mirror: ConversationMirror) = TraitementMmsRecu(
        blocage, reglages, identite, simSelf, integration, messages, notifier, echecs, cles,
        null, mirror,
    )

    @Test
    fun `a text-only MMS carrying the lost-phone phrase is handled, never written`() = runTest {
        // Even from a blocked sender: the exact phrase is the
        // authentication, like the plain-SMS branch.
        coEvery { blocage.doitEcarter(ALICE) } returns true
        val phrase = "correct horse battery staple"
        val lostPhone = mockk<com.relay.sms.lostphone.LostPhoneManager> {
            coEvery { handleIncoming(ALICE, phrase, 1) } returns true
        }
        val traitementLocal = TraitementMmsRecu(
            blocage, reglages, identite, simSelf, integration, messages, notifier, echecs, cles,
            null, null, null, null, dagger.Lazy { lostPhone },
        )

        val issue = traitementLocal.traiter(confAvecParties(partieTexte(phrase)), CLE, 1, null) {
            true
        }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 1) { lostPhone.handleIncoming(ALICE, phrase, 1) }
        coVerify(exactly = 0) { integration.integrer(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a group tapback MMS folds onto the quoted message and writes no bubble`() = runTest {
        val mirror = mockk<ConversationMirror> {
            coEvery {
                applyIncomingReaction(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns ConversationMirror.ReactionApplied(CONVERSATION, ID, "Sounds good")
        }
        val conf = confAvecParties(partieTexte("Loved \u201CSounds good\u201D"))

        val issue = traitementAvecMiroir(mirror).traiter(conf, CLE, 1, null) { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 0) { integration.integrer(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { notifier.notifyIncoming(ALICE, any(), ID, CONVERSATION) }
    }

    @Test
    fun `a tapback MMS with no matching message falls back to the text bubble`() = runTest {
        val mirror = mockk<ConversationMirror> {
            coEvery {
                applyIncomingReaction(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns null
        }
        coEvery { integration.integrer(any(), any(), any(), any(), any(), any()) } returns Resultat.Ecrit(ID)
        val conf = confAvecParties(partieTexte("Liked \"a message we never saw\""))

        val issue = traitementAvecMiroir(mirror).traiter(conf, CLE, 1, null) { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 1) { integration.integrer(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a tapback removal MMS folds silently`() = runTest {
        val mirror = mockk<ConversationMirror> {
            coEvery {
                applyIncomingReaction(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns ConversationMirror.ReactionApplied(CONVERSATION, ID, "Sounds good")
        }
        val conf = confAvecParties(partieTexte("Removed a like from \"Sounds good\""))

        val issue = traitementAvecMiroir(mirror).traiter(conf, CLE, 1, null) { true }

        assertThat(issue).isEqualTo(TraitementMmsRecu.Issue(garderLePdu = false, consigner = true))
        coVerify(exactly = 0) { integration.integrer(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { notifier.notifyIncoming(any(), any(), any(), any()) }
    }

    private companion object {
        const val ID = 42L
        const val CONVERSATION = 7L
        const val ALICE = "+33600000001"
        const val BOB = "+33600000002"
        const val MOI = "+33600000009"
        val CLE = "b".repeat(64)

        /** Round 71 — deux ids de fichiers relay-media (16 hex). */
        const val FILE_ID = "0123456789abcdef"
        const val AUTRE_FILE_ID = "fedcba9876543210"
    }
}
