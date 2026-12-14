/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.vault

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import com.relay.sms.R
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.Note
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.NoteRepository
import com.relay.sms.domain.settings.LockMode
import com.relay.sms.domain.usecase.ToggleConversationStateUseCase
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.PeerProfileResolver
import com.relay.sms.security.VaultManager
import com.relay.sms.ui.components.BottomMenuDestination
import com.relay.sms.ui.components.ConversationRow
import com.relay.sms.ui.components.MainOverflowMenuButton
import com.relay.sms.ui.components.RelayBottomMenu
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayEmptyState
import com.relay.sms.ui.components.RelayRow
import com.relay.sms.ui.components.RelaySheet
import com.relay.sms.ui.components.RelaySnackbarHost
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.TopSearchPill
import com.relay.sms.ui.components.bottomMenuSelectAction
import com.relay.sms.ui.components.showError
import com.relay.sms.ui.screens.conversations.ConversationListItem
import com.relay.sms.ui.screens.conversations.MainMenuViewModel
import com.relay.sms.ui.screens.conversations.conversationSections
import com.relay.sms.ui.screens.conversations.isConversationEncrypted
import com.relay.sms.ui.screens.conversations.shouldGroupByDate
import com.relay.sms.ui.screens.conversations.splitPinnedSections
import com.relay.sms.ui.screens.conversations.trierListItems
import com.relay.sms.ui.screens.license.ProLicenseNavigator
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.screens.notes.NoteRow
import com.relay.sms.ui.security.StrongBiometrics
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class VaultViewModel @Inject constructor(
    repo: ConversationRepository,
    private val vault: VaultManager,
    private val toggle: ToggleConversationStateUseCase,
    private val settings: SettingsRepository,
    private val vaultPin: com.relay.sms.security.VaultPinManager,
    private val biometricGate: com.relay.sms.ui.security.BiometricGate,
    // v1.13.0 audit SEC-2 — vaultPinRequired flow appelle `isVaultPinConfigured`
    // qui fait un DataStore.first() (I/O). Routé via `withContext(io)` pour ne
    // pas bloquer le Main thread pendant le cold-start.
    @com.relay.sms.di.IoDispatcher private val io: kotlinx.coroutines.CoroutineDispatcher,
    /**
     * Round 62 — the vault rows' avatars + lock badges, mirroring
     * [com.relay.sms.ui.screens.conversations.ConversationsViewModel]:
     * contact photos from the contacts provider, encrypted
     * addresses from the E2E peer repository (minus blocked members
     * for groups). Nullable with null defaults so existing tests
     * keep compiling untouched; Hilt always provides the real
     * collaborators. No contacts repo yields no photos (initials
     * stay the fallback); no peer repo yields no badges.
     */
    private val contacts: ContactRepository? = null,
    private val e2ePeers: E2ePeerRepository? = null,
    private val blockedRepo: BlockedNumberRepository? = null,
    /**
     * Note category/Vault — the vault notes. Nullable with a null
     * default so existing tests keep compiling; Hilt provides the
     * real repository.
     */
    private val noteRepo: NoteRepository? = null,
    /**
     * Avatar fallback (2026-12-05) — the pushed Relay profiles,
     * so a vault row whose contact entry has no photo still
     * shows the Relay avatar (and the Relay name when it
     * wins). Nullable with a null default, same precedent as
     * [contacts]; Hilt provides the real store.
     */
    private val peerProfileStore: PeerProfileStore? = null,
) : ViewModel() {
    val state: StateFlow<List<Conversation>> =
        repo.observeVault().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    /**
     * Note category/Vault — the notes in the Vault, empty while
     * the vault session is closed (the same data-layer gate
     * `observeVault` applies to conversations: the screen's reveal
     * gate is the second barrier, not the only one).
     */
    val vaultNotes: StateFlow<List<Note>> = combine(
        noteRepo?.observeVaultNotes() ?: flowOf(emptyList()),
        vault.unlockedInSession,
    ) { notes, open -> if (open) notes else emptyList() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    /** Note category/Vault — moves one note out of the Vault. */
    fun moveNoteOutOfVault(noteId: Long) {
        viewModelScope.launch { noteRepo?.setInVault(noteId, false) }
    }

    /**
     * Avatar fallback (2026-12-05) — the pushed Relay profiles +
     * the address-book toggle, the inputs the photo/name
     * resolution below reads (see [PeerProfileResolver]): toggle
     * ON, the contact photo wins and the Relay avatar shows when
     * the contact has none; toggle OFF, the Relay avatar wins.
     * A null store (tests) reads as no profiles.
     */
    private val peerProfiles: StateFlow<Map<String, PeerProfileStore.Record>> =
        (peerProfileStore?.flow ?: flowOf(emptyMap()))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    private val useAddressBookPhotos: StateFlow<Boolean> = settings.state
        .map { it.conversations.useAddressBookPhotos }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), true)

    /** One address's resolved photo URI under the toggle, or null. */
    private suspend fun resolvedPhoto(
        raw: String,
        profiles: Map<String, PeerProfileStore.Record>,
        useAddressBook: Boolean,
    ): String? {
        val contactPhoto = contacts?.let { repo ->
            runCatching { repo.lookupByPhone(raw)?.photoUri }.getOrNull()
        }
        val peerPhoto = PeerProfileResolver.peerAvatarFile(peerProfileStore, profiles, raw)
            ?.let { android.net.Uri.fromFile(it).toString() }
        return PeerProfileResolver.resolvePhoto(useAddressBook, contactPhoto, peerPhoto)
    }

    /**
     * Round 62 — photos for the vault rows, same shape as
     * the list's [com.relay.sms.ui.screens.conversations
     * .ConversationsViewModel.contactPhotos]: a current contact /
     * Relay photo wins over a stored 1:1 custom avatar
     * ([Conversation.avatarUri]), groups are skipped (their
     * member photos come from
     * [groupMemberPhotos]), and a denied `READ_CONTACTS` just
     * yields no contact photos. Until round 62 the vault passed
     * nothing here, so every vault row fell back to initials
     * even when the contact had a photo. Avatar fallback
     * (2026-12-05): a contact with no photo falls back to the
     * pushed Relay avatar, whatever the toggle.
     */
    private val contactPhotoTick = MutableStateFlow(0L)

    /** Re-resolves [contactPhotos] (call from ON_RESUME, like the list). */
    fun refreshContactPhotos() {
        contactPhotoTick.update { it + 1 }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val contactPhotos: StateFlow<Map<Long, String>> =
        combine(
            state,
            contactPhotoTick,
            peerProfiles,
            peerProfileStore?.avatarVersion ?: flowOf(0L),
            useAddressBookPhotos,
        ) { rows, tick, profiles, _, useAddressBook ->
            Triple(tick, rows, profiles to useAddressBook)
        }
            .map { (tick, rows, profileState) ->
                Triple(
                    tick,
                    rows
                        .filter { !it.isGroup }
                        .map { it.id to it.firstAddress?.raw },
                    profileState,
                )
            }
            .distinctUntilChanged()
            .mapLatest { (_, keys, profileState) ->
                val (profiles, useAddressBook) = profileState
                withContext(io) {
                    keys
                        .mapNotNull { (id, phone) ->
                            val raw = phone ?: return@mapNotNull null
                            resolvedPhoto(raw, profiles, useAddressBook)
                                ?.let { id to it }
                        }
                        .toMap()
                }
            }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Round 62 — photos of the first two members of each
     * vault group, same shape as the list's
     * [com.relay.sms.ui.screens.conversations
     * .ConversationsViewModel.groupMemberPhotos], each member
     * resolved like [contactPhotos] (Relay avatar fallback).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val groupMemberPhotos: StateFlow<Map<Long, List<String?>>> =
        combine(
            state,
            contactPhotoTick,
            peerProfiles,
            peerProfileStore?.avatarVersion ?: flowOf(0L),
            useAddressBookPhotos,
        ) { rows, tick, profiles, _, useAddressBook ->
            Triple(tick, rows, profiles to useAddressBook)
        }
            .map { (tick, rows, profileState) ->
                Triple(
                    tick,
                    rows
                        .filter { it.isGroup && it.avatarUri == null }
                        .map { it.id to it.addresses.take(2).map { addr -> addr.raw } },
                    profileState,
                )
            }
            .distinctUntilChanged()
            .mapLatest { (_, keys, profileState) ->
                val (profiles, useAddressBook) = profileState
                withContext(io) {
                    keys
                        .mapNotNull { (id, phones) ->
                            val photos = phones.map { raw ->
                                resolvedPhoto(raw, profiles, useAddressBook)
                            }
                            if (photos.any { it != null }) id to photos else null
                        }
                        .toMap()
                }
            }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Avatar fallback (2026-12-05), name half — the pushed Relay
     * display name per 1:1 vault row, for rows where that name
     * wins (no contact name, or the address-book toggle off).
     * The screen copies it over the row's `displayName` before
     * search, so searching the Relay name finds the row too; a
     * custom name still wins in the row title.
     */
    private val oneToOnePeerDisplayNames: StateFlow<Map<Long, String>> =
        combine(state, peerProfiles, useAddressBookPhotos) { rows, profiles, useAddressBook ->
            rows
                .filter {
                    val nameMayWin = it.displayName.isNullOrBlank() || !useAddressBook
                    !it.isGroup && nameMayWin
                }
                .mapNotNull { conv ->
                    val canonical = conv.firstAddress?.raw?.canonicalPhone()
                        ?: return@mapNotNull null
                    profiles[canonical]?.displayName?.takeIf { it.isNotBlank() }
                        ?.let { conv.id to it }
                }.toMap()
        }.distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * The recomposed title per vault group row, same rule as
     * the main list: the stored title is joined from contact
     * names only, so toggle OFF a Relay member's pushed name
     * belongs in it (their photo already switches).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val groupDisplayNames: StateFlow<Map<Long, String>> =
        combine(
            state,
            contactPhotoTick,
            peerProfiles,
            useAddressBookPhotos,
        ) { rows, tick, profiles, useAddressBook ->
            Triple(tick, rows, profiles to useAddressBook)
        }
            .map { (tick, rows, profileState) ->
                Triple(
                    tick,
                    rows
                        .filter { it.isGroup && it.customName.isNullOrBlank() }
                        .map {
                            PeerProfileResolver.GroupTitleInput(
                                key = it.id,
                                addresses = it.addresses.map { addr -> addr.raw },
                                storedTitle = it.displayName,
                            )
                        },
                    profileState,
                )
            }
            .distinctUntilChanged()
            .mapLatest { (_, groups, profileState) ->
                val (profiles, useAddressBook) = profileState
                withContext(io) {
                    PeerProfileResolver.resolveGroupTitles(
                        useAddressBookPhotos = useAddressBook,
                        groups = groups,
                        pushedName = { raw ->
                            profiles[raw.canonicalPhone()]?.displayName
                        },
                        contactName = { raw ->
                            contacts?.let { repo ->
                                runCatching {
                                    repo.lookupByPhone(raw)?.displayName
                                }.getOrNull()
                            }
                        },
                    )
                }
            }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /** The display-name override per row: 1:1 pushed names + group titles. */
    val peerDisplayNames: StateFlow<Map<Long, String>> =
        combine(oneToOnePeerDisplayNames, groupDisplayNames) { oneToOne, groups ->
            oneToOne + groups
        }.distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Round 62 — the addresses with a live encryption session,
     * same source as the list's
     * [com.relay.sms.ui.screens.conversations
     * .ConversationsViewModel.encryptedAddresses]: the vault row
     * shows its avatar lock badge when its address is in this set.
     * Until round 62 the vault passed `isEncrypted = false` (the
     * [ConversationRow] default), so no vault row ever showed the
     * badge.
     */
    val encryptedAddresses: StateFlow<Set<String>> = (
        e2ePeers?.observeEncryptedAddresses() ?: flowOf(emptySet())
        ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptySet())

    /**
     * Round 62 — the addresses that can take part in an encrypted
     * group, same source as the list's
     * [com.relay.sms.ui.screens.conversations
     * .ConversationsViewModel.groupEncryptedAddresses] (blocked
     * members subtracted).
     */
    val groupEncryptedAddresses: StateFlow<Set<String>> = combine(
        e2ePeers?.observeGroupEncryptedAddresses() ?: flowOf(emptySet()),
        blockedRepo?.observe() ?: flowOf(emptyList()),
    ) { groupEncrypted, blocked ->
        val blockedCanonical = blocked.map { it.normalizedNumber.canonicalPhone() }.toSet()
        groupEncrypted - blockedCanonical
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptySet())

    /**
     * v1.25.4 — conditions d'entrée du Coffre, **ou `null` tant qu'elles ne sont pas lues**.
     *
     * Elles étaient exposées en deux `StateFlow` distincts, chacun avec une valeur de repli
     * (`LockMode.OFF`, `false`) servie tant que le DataStore n'avait pas répondu. L'effet d'entrée
     * partait sur ces valeurs de repli, tombait dans la branche « aucun verrou configuré » et
     * appelait `markUnlocked()` : **le Coffre s'ouvrait tout seul, avant tout second facteur**, et
     * son contenu s'affichait derrière le dialogue de PIN qui arrivait ensuite.
     *
     * Un repli qui signifie « pas de verrou » est un choix qui échoue du mauvais côté. Ici
     * l'absence de réponse se dit `null`, et l'appelant n'a alors rien à décider : il attend.
     *
     * Regroupées en un seul état parce qu'elles se lisent ensemble : deux flux séparés se
     * résolvent à deux instants différents, et c'est exactement l'intervalle entre les deux qui
     * ouvrait la faille.
     */
    data class EntryGate(val lockMode: LockMode, val pinRequired: Boolean)

    val entryGate: StateFlow<EntryGate?> = settings.flow
        .map { s ->
            EntryGate(
                lockMode = s.security.lockMode,
                // v1.13.0 audit SEC-2 — `isVaultPinConfigured` fait un DataStore.first() (I/O),
                // routé via `withContext(io)` pour ne pas bloquer le Main pendant le cold-start.
                // Flag ON mais hash absent (restauration incohérente) ⇒ traité comme OFF :
                // l'utilisateur pourra reconfigurer depuis les Réglages.
                pinRequired = if (!s.security.vaultPinEnabled) {
                    false
                } else {
                    kotlinx.coroutines.withContext(io) { vaultPin.isVaultPinConfigured() }
                },
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    /**
     * v1.13.0 — verify suspend pour le `PinEntryDialog`.
     *
     * v1.27.10 — renvoie desormais un [com.relay.sms.security.PinVerdict] : le dialogue
     * doit distinguer « mauvais PIN » de « temporisation en cours ».
     */
    suspend fun verifyVaultPin(candidate: CharArray): com.relay.sms.security.PinVerdict =
        vaultPin.verifyVaultPin(candidate)

    /** v1.27.10 — millisecondes de temporisation restantes, pour le compte a rebours du dialogue. */
    suspend fun vaultLockoutRemainingMs(): Long = vaultPin.vaultLockoutRemainingMs()

    /**
     * v1.13.1 — `true` si l'user a déjà déverrouillé le coffre dans la session
     * courante (via PIN coffre OU biométrie OU `lockMode != BIOMETRIC`). Le
     * flag vit dans [VaultManager.sessionUnlocked] (Singleton, AtomicBoolean),
     * donc persiste à travers les navigations ThreadScreen ↔ VaultScreen et
     * les recompositions Compose. Évite le re-prompt PIN à chaque retour
     * arrière sur le VaultScreen.
     *
     * `lock()` est appelé sur autoLock / panic / process kill → reset à false
     * → l'user re-saisira son PIN coffre au prochain accès, comportement
     * attendu.
     */
    fun isVaultSessionUnlocked(): Boolean = vault.isVaultUnlockedInSession

    /**
     * v1.27.2 — la session du Coffre, **observable**. Voir [VaultManager.unlockedInSession] pour
     * le défaut que ça ferme : l'écran gardait un état déverrouillé figé et annonçait « le coffre
     * est vide » au lieu de redemander le second facteur.
     */
    val vaultSessionOpen: StateFlow<Boolean> = vault.unlockedInSession

    /**
     * v1.14.0 — verrouille explicitement le coffre. Appelé à chaque sortie
     * EXPLICITE de [VaultScreen] (tap back, system back, cancel PIN dialog,
     * biometric refused). PAS appelé lors d'une navigation vers une conv
     * vault (ThreadScreen) — le retour `ON_PAUSE` Compose ne déclenche RIEN,
     * `sessionUnlocked` persiste à travers l'aller-retour ThreadScreen
     * ↔ VaultScreen (cf. fix v1.13.1).
     *
     * Round 72 — PAS appelé non plus sur un changement d'onglet (menu
     * bas) : la session reste ouverte d'un onglet à l'autre tant que
     * l'app est au premier plan, sinon chaque retour sur le Coffre
     * redemanderait le second facteur. Elle se referme toujours en
     * arrière-plan (`lockVaultOnLeave`, actif par défaut) et sur
     * retour arrière depuis le Coffre.
     *
     * Idempotent. Si déjà locked, no-op.
     */
    fun lockVaultSession() = vault.lock()

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    /**
     * v1.13.0 — sélection multiple. Symétrique de
     * [com.relay.sms.ui.screens.conversations.ConversationsViewModel] mais
     * pour l'action "Sortir N conv du coffre". Pas de protection PanicDecoy ici
     * car l'écran lui-même est inatteignable en PanicDecoy (gated dans AppRoot).
     */
    private val _selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedIds: StateFlow<Set<Long>> = _selectedIds.asStateFlow()
    val selectionMode: StateFlow<Boolean> = _selectedIds
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    sealed interface Event {
        data class MovedOut(val count: Int) : Event
        data class MoveOutFailed(val count: Int) : Event
    }

    /**
     * Audit P0-1 (v1.2.0): the vault is gated by [VaultManager.sessionUnlocked] which arms the
     * `moveToVault` / `moveOutOfVault` write paths. Until this VM was wired, the flag was never
     * raised, so write operations either silently failed (when properly routed) OR succeeded
     * through the legacy bypass — depending on which path the caller took. We mark the session
     * unlocked the moment the user reaches this screen because reaching it implies they already
     * passed the AppLock (PIN / biometric / disabled lock), so it is a fair second-factor.
     */
    fun markUnlocked() = vault.markUnlocked()

    /** v1.25.3 — voir [com.relay.sms.ui.security.BiometricGate]. Le coffre exige la même
     *  preuve cryptographique que l'écran de verrouillage : il garde des conversations. */
    suspend fun prepareBiometricGate() = biometricGate.prepare()

    fun confirmBiometricGate(cipher: javax.crypto.Cipher?): Boolean = biometricGate.confirm(cipher)

    fun toggleSelection(id: Long) {
        _selectedIds.update { current -> if (current.contains(id)) current - id else current + id }
    }

    fun clearSelection() {
        _selectedIds.update { emptySet() }
    }

    /**
     * v1.11.0 — Trou #2 Vault polish : sortir une conv du coffre depuis le
     * long-press dans [VaultScreen]. La session est déjà unlocked (markUnlocked
     * appelé au LaunchedEffect d'entrée), donc le guard
     * [VaultManager.moveOutOfVault] accepte. L'opération émet un Event
     * pour le snackbar (succès / échec).
     */
    fun moveOutOfVault(conversationId: Long) {
        viewModelScope.launch {
            val outcome = toggle.requestMoveToVault(conversationId, intoVault = false)
            _events.trySend(
                when (outcome) {
                    is Outcome.Success -> Event.MovedOut(count = 1)
                    is Outcome.Failure -> Event.MoveOutFailed(count = 1)
                },
            )
        }
    }

    /**
     * v1.13.0 — bulk move-out symétrique de
     * [com.relay.sms.ui.screens.conversations.ConversationsViewModel.bulkMoveSelectedToVault].
     *
     * v1.14.8 R8 — Remplace la boucle itérative N×requestMoveToVault par UN appel
     * [VaultManager.requestBulkMoveToVault] qui wrap les N updates dans une transaction Room
     * atomique. Garantit : soit tout passe, soit rien (rollback en cas de process-kill / erreur).
     */
    fun bulkMoveSelectedOut() = viewModelScope.launch {
        val ids = _selectedIds.value.toList()
        if (ids.isEmpty()) return@launch
        val outcome = toggle.requestBulkMoveToVault(ids = ids, intoVault = false)
        clearSelection()
        _events.trySend(
            when (outcome) {
                is Outcome.Success<Int> -> {
                    if (outcome.value > 0) {
                        Event.MovedOut(count = outcome.value)
                    } else {
                        Event.MoveOutFailed(count = ids.size)
                    }
                }
                is Outcome.Failure -> Event.MoveOutFailed(count = ids.size)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(
    onBack: () -> Unit,
    /**
     * Set when a Vault thread was hidden by the background relock:
     * once this gate passes, reopen that thread (once) instead of
     * leaving the user on the Vault list — or, as before, popping
     * through to Messages.
     */
    reopenConversationId: Long? = null,
    onOpenThread: (Long) -> Unit,
    // Round 72 — the Vault is a top-level tab now, a peer of the
    // conversation list: the bottom menu switches tabs (see the
    // bottomBar below), it no longer pops back to the list.
    onOpenMessages: () -> Unit,
    onOpenScheduledMessages: () -> Unit,
    // Morning bundle — the search pill's 3-dot menu (same menu as
    // the main screen): navigation callbacks for its items.
    onComposeGroup: () -> Unit = {},
    onNewNote: () -> Unit = {},
    onOpenNote: (Long) -> Unit = {},
    onOpenArchived: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    viewModel: VaultViewModel = hiltViewModel(),
    mainMenuViewModel: MainMenuViewModel = hiltViewModel(),
) {
    val rows by viewModel.state.collectAsStateWithLifecycle()
    val vaultNotes by viewModel.vaultNotes.collectAsStateWithLifecycle()
    // Round 62 — the vault rows' avatars + lock badges (see the
    // ViewModel): photos resolved like the list's, badges from the
    // same encrypted-address sets.
    val contactPhotos by viewModel.contactPhotos.collectAsStateWithLifecycle()
    val groupMemberPhotos by viewModel.groupMemberPhotos.collectAsStateWithLifecycle()
    val peerDisplayNames by viewModel.peerDisplayNames.collectAsStateWithLifecycle()
    val encryptedAddresses by viewModel.encryptedAddresses.collectAsStateWithLifecycle()
    val groupEncryptedAddresses by viewModel.groupEncryptedAddresses.collectAsStateWithLifecycle()
    // v1.25.4 — `null` tant que les réglages n'ont pas répondu. Voir [VaultViewModel.EntryGate].
    val entryGate by viewModel.entryGate.collectAsStateWithLifecycle()
    val gateResolved = entryGate != null
    // v1.13.0 — sélection multiple bulk move-out.
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val selectionMode by viewModel.selectionMode.collectAsStateWithLifecycle()
    // Date labels (2026-12-09) — the Vault groups like the main
    // list: the shared sort mode decides date grouping, and the
    // app locale sets the week boundary.
    val sortMode by mainMenuViewModel.sortMode.collectAsStateWithLifecycle()
    // Opt-in bottom tabs (off by default): the selected Vault
    // tab always renders here as the way back — see
    // bottomMenuDestinations.
    val showVaultTab by mainMenuViewModel.showVaultTab.collectAsStateWithLifecycle()
    val showScheduledTab by mainMenuViewModel.showScheduledTab.collectAsStateWithLifecycle()

    /*
     * v1.25.4 — le Coffre ne réagit qu'une fois sa destination réellement au premier plan.
     *
     * Sous un `NavHost`, l'écran qu'on dépile et celui qu'on découvre sont composés **en même
     * temps** le temps de la transition. Le Coffre y enregistrait donc ses `BackHandler` alors que
     * le geste de retour parti depuis la conversation n'était pas encore terminé — et comme
     * `OnBackPressedDispatcher` donne la priorité au callback enregistré en dernier, c'est le
     * Coffre qui en recevait la fin. Un seul retour produisait deux dépilements : la conversation,
     * puis le Coffre. D'où le dialogue de second facteur qui « essaie d'apparaître et disparaît
     * aussitôt », et le retour direct à la liste.
     *
     * Le garde de la v1.25.2 rendait `lockedOnBack` idempotent, ce qui empêchait le Coffre d'être
     * dépilé DEUX fois — pas d'être dépilé pour un retour qui ne lui était pas destiné.
     *
     * `LocalLifecycleOwner` est ici la `NavBackStackEntry` du Coffre : elle n'atteint `RESUMED`
     * qu'une fois la transition finie. Tant qu'on n'y est pas, ni les `BackHandler` ni le dialogue
     * de PIN ne sont armés, donc rien ne peut capter un geste destiné à l'écran précédent.
     */
    val navEntryOwner = LocalLifecycleOwner.current
    val navEntryState by navEntryOwner.lifecycle.currentStateAsState()
    val navEntryResumed = navEntryState.isAtLeast(Lifecycle.State.RESUMED)

    // Round 62 — a contact photo changed while the vault was away
    // shows on return, like the list's ON_RESUME refresh.
    LaunchedEffect(navEntryResumed) {
        if (navEntryResumed) viewModel.refreshContactPhotos()
    }

    // v1.14.0 — wrap onBack pour verrouiller le coffre à CHAQUE sortie
    // explicite. PAS sur push ThreadScreen (composable ne quitte pas la nav
    // stack, juste mise en pause par le push d'écran au-dessus). Le wrapping
    // est centralisé pour ne pas oublier un call site (top-bar back, system
    // back, PIN cancel, biometric refused).
    // v1.25.2 — garde d'idempotence : sortir du Coffre ne doit se produire qu'UNE fois. Sans ça,
    // pendant l'animation de pop (VaultScreen glisse en sortie ~160 ms), un second Retour rapide
    // atteignait encore le BackHandler de VaultScreen (toujours composé le temps de la transition)
    // et rappelait `lockedOnBack` → double `popBackStack` → dépilement de Conversations → NavHost
    // vide = page blanche bloquée. L'AtomicBoolean (remember sans clé, stable sur toute la vie du
    // composable) rend tout appel suivant no-op. Une nouvelle entrée dans le Coffre = nouveau garde.
    val backGuard = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val lockedOnBack: () -> Unit = remember(onBack, backGuard) {
        {
            if (backGuard.compareAndSet(false, true)) {
                viewModel.lockVaultSession()
                onBack()
            }
        }
    }

    // v1.13.0 — système back en mode sélection ⇒ sortir du mode sélection.
    // v1.25.4 — armé seulement une fois la destination au premier plan (cf. [navEntryResumed]).
    androidx.activity.compose.BackHandler(enabled = selectionMode && navEntryResumed) {
        viewModel.clearSelection()
    }
    // v1.14.0 — système back HORS mode sélection ⇒ lock + onBack.
    androidx.activity.compose.BackHandler(enabled = !selectionMode && navEntryResumed) {
        lockedOnBack()
    }

    // v1.11.0 — Trou #3 Vault polish : BiometricPrompt à l'entrée si l'user
    // a `lockMode = BIOMETRIC`. Second-factor distinct du déverrouillage
    // initial de l'app (protège contre l'épaule curieuse pendant que l'app
    // est ouverte). Pour les autres lockMode, on entre direct car l'user
    // a déjà passé son PIN/pattern principal (ou aucun lock).
    //
    // `null` = pas encore évalué. `true` = autorisé, liste visible.
    // `false` = refusé, on revient en arrière sans rien dévoiler.
    // v1.13.1 — init depuis `VaultManager.sessionUnlocked` pour ne pas re-déclencher
    // BiometricPrompt sur un retour ThreadScreen → VaultScreen. Le Singleton state
    // est l'autorité pour "déjà déverrouillé dans la session courante".
    var unlocked by remember {
        mutableStateOf<Boolean?>(if (viewModel.isVaultSessionUnlocked()) true else null)
    }
    // v1.27.2 (audit externe Gemini 2026-08-04) — la biométrie est le SEUL second facteur de ce
    // coffre (aucun code coffre configuré) et elle est indisponible. On ne peut donc pas
    // authentifier : on l'explique au lieu d'ouvrir. Cf. l'effet d'entrée plus bas.
    var biometricUnavailable by remember { mutableStateOf(false) }

    // v1.27.2 — 🔴 « LE COFFRE EST VIDE » ALORS QU'IL NE L'ÉTAIT PAS.
    //
    // Constaté sur appareil par Patrice le 2026-08-05 : Coffre ouvert, application mise en
    // arrière-plan, retour — l'écran annonçait un coffre vide.
    //
    // `unlocked` ci-dessus est lu **une seule fois**, à la composition. Quand la session se ferme
    // en arrière-plan — ce que fait `lockVaultOnLeave`, actif par défaut — cet écran ne le voyait
    // pas : il se croyait encore déverrouillé, recevait de `observeVault` la liste vide que la
    // garde d'accès rend justement dans ce cas, et concluait « vide ».
    //
    // Le contenu était donc bien protégé, et les données intactes en base. Mais l'affichage
    // mentait, et dans le sens le plus inquiétant qui soit : celui de la perte de données.
    //
    // On suit désormais la session. `wasOpen` évite de sortir dès la première composition, avant
    // que le second facteur n'ait eu le temps d'ouvrir la session : seule une transition
    // ouvert → fermé fait sortir.
    // Round 72 — the Vault is a top-level tab now, so its back-stack
    // entry is popped with saved state on a tab switch and restored
    // on return (see AppRoot.navigateToTopLevel). `wasOpen` is
    // deliberately plain `remember`, NOT `rememberSaveable`: a
    // restored entry whose session closed while it was away (the
    // vault locks on background by default) must re-run the entry
    // gate and re-prompt — with a saved `wasOpen = true` the effect
    // below would instead pop the screen the instant it returns,
    // bouncing the user back to the list before any prompt. Within
    // one composition lifetime the behaviour is unchanged: only an
    // open → closed transition pops.
    val sessionOpen by viewModel.vaultSessionOpen.collectAsStateWithLifecycle()
    var wasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(sessionOpen) {
        if (sessionOpen) {
            wasOpen = true
        } else if (wasOpen) {
            // La session a été fermée sous nos pieds. On ne montre rien et on sort : rentrer dans
            // le Coffre redemandera le second facteur, ce qui est la vérité de l'état.
            unlocked = null
            onBack()
        }
    }
    val ctx = LocalContext.current

    // v1.13.0 — si le PIN/pass distinct coffre est ON, on attend la validation
    // du PinEntryDialog avant d'enchaîner sur le flow biométrique. Le PinDialog
    // est rendu plus bas, son onSuccess flippe `vaultPinPassed=true` puis le
    // LaunchedEffect ci-dessous se relance via la clé composite et procède.
    // v1.13.1 — initialisation depuis `VaultManager.sessionUnlocked` (Singleton,
    // AtomicBoolean) pour préserver le déverrouillage à travers les navigations
    // ThreadScreen ↔ VaultScreen. Sans ça, le retour arrière depuis ThreadScreen
    // recompose VaultScreen, le `remember` revient à `false`, et le dialog PIN
    // ré-apparaît furtivement (bug v1.13.0 remonté user). Le sessionUnlocked
    // est reset par autoLock / panic / process kill → re-prompt attendu.
    var vaultPinPassed by remember {
        mutableStateOf(viewModel.isVaultSessionUnlocked())
    }
    // v1.25.4 — tant que [gateResolved] est faux on ne sait pas si un PIN est exigé : on ne
    // prétend donc pas que la porte est ouverte, et [revealContent] plus bas garde le contenu
    // masqué pendant ce temps.
    val pinGateOpen = entryGate?.pinRequired == true && !vaultPinPassed

    VaultReopenThreadEffect(
        reopenConversationId,
        gateResolved,
        pinGateOpen,
        unlocked,
        sessionOpen,
        navEntryResumed,
        onOpenThread,
    )

    // v1.13.0 — détecte la présence d'un capteur biométrique pour proposer le
    // bouton "Utiliser la biométrie" dans le PinEntryDialog. Lecture pure côté
    // BiometricManager, pas d'effet de bord.
    // v1.25.3 (audit H2) — Classe 3 exigée, via l'unique politique [StrongBiometrics] : le coffre
    // acceptait jusqu'ici la Classe 2 (reconnaissance faciale 2D), soit une photo du visage.
    val biometricAvailable = remember(ctx) { StrongBiometrics.isAvailable(ctx) }

    // v1.13.0 — helper biométrique factorisé. Appelé soit par le LaunchedEffect
    // (lockMode=BIOMETRIC) soit par le bouton "Utiliser la biométrie" du
    // PinEntryDialog. onError = ce qu'on fait si l'user annule ou si une erreur
    // matérielle se produit (différencié : LaunchedEffect → onBack ; bouton
    // dialog → garder le dialog ouvert pour retentative PIN/pass).
    val triggerBiometric = rememberVaultBiometricTrigger(
        ctx = ctx,
        viewModel = viewModel,
        navEntryOwner = navEntryOwner,
        onBiometricSuccess = {
            vaultPinPassed = true
            viewModel.markUnlocked()
            unlocked = true
        },
    )

    // v1.11.0 audit S1 — key = Unit (pas lockMode) pour éviter qu'un changement
    // de lockMode pendant que le prompt est en vol re-déclenche un second
    // BiometricPrompt (UX cassée sur certains OEMs Samsung/Xiaomi qui empilent
    // deux prompts simultanés). Le snapshot lockMode est lu UNE seule fois à
    // l'entrée de l'écran ; si l'user change son lockMode après être entré, ça
    // n'a pas d'effet sur cette session — comportement attendu.
    // v1.13.0 — clé composite (…, pinGateOpen) : à la 1ère composition le
    // pinGateOpen=true skip le bloc auth (return@LaunchedEffect immédiat).
    // Quand le user valide le PIN (vaultPinPassed=true), pinGateOpen passe à
    // false ET la key du LaunchedEffect change → relance qui passe le gate.
    //
    // v1.25.4 — la clé `Unit` devient [gateResolved]. Avec `Unit`, l'effet partait dès la
    // première composition, quand les réglages n'étaient pas encore lus : `lockMode` valait
    // encore son repli `OFF`, la branche `else` concluait « aucun verrou » et appelait
    // `markUnlocked()`. Le Coffre s'ouvrait donc **avant** le second facteur, et son contenu
    // restait affiché derrière le dialogue de PIN qui apparaissait juste après.
    //
    // Passer de faux à vrai relance l'effet une fois, avec les vraies valeurs. Une modification
    // ultérieure des réglages ne le relance pas : [gateResolved] reste vrai, ce qui préserve
    // l'instantané voulu ci-dessus.
    LaunchedEffect(gateResolved, pinGateOpen) {
        val gate = entryGate ?: return@LaunchedEffect
        if (pinGateOpen) return@LaunchedEffect
        val currentLockMode = gate.lockMode
        if (unlocked == true) return@LaunchedEffect
        when (currentLockMode) {
            LockMode.BIOMETRIC -> {
                if (!StrongBiometrics.isAvailable(ctx)) {
                    // v1.27.2 (audit externe Gemini 2026-08-04) — on N'OUVRE PLUS.
                    //
                    // Avant : « l'utilisateur a déjà passé le verrouillage principal, on
                    // accepte ». Le repli échouait du mauvais côté. Sur ce chemin — mode
                    // biométrique ET aucun code coffre configuré — la biométrie est le SEUL
                    // second facteur du Coffre : la rendre indisponible le supprimait
                    // entièrement. Retirer ses empreintes, ou un capteur en panne, et le Coffre
                    // s'ouvrait tout seul pour quiconque tient le téléphone déverrouillé.
                    //
                    // L'asymétrie était parlante : [com.relay.sms.ui.screens.lock.LockScreen]
                    // retombe sur le PIN quand la biométrie manque ; ici on retombait sur RIEN.
                    //
                    // Pourquoi refuser plutôt que retomber sur le PIN principal : sur ce chemin
                    // il l'a DÉJÀ saisi pour ouvrir l'application (LockScreen bascule sur le PIN
                    // dès que la biométrie manque). Le redemander ne prouverait rien de plus et
                    // ne serait qu'une mise en scène. Le second facteur du Coffre doit être un
                    // secret DISTINCT — c'est le code coffre, et il se configure dans les
                    // Réglages, hors du Coffre : personne n'est enfermé dehors.
                    biometricUnavailable = true
                    return@LaunchedEffect
                }
                triggerBiometric {
                    // User refused or hardware error → on quitte sans dévoiler la
                    // liste. Le markUnlocked n'est PAS appelé → le filtre repo
                    // continue à retourner emptyList() si PanicDecoy + safe fallback.
                    // v1.14.0 — lockVault + back pour cohérence "session non
                    // ouverte" (le user n'est jamais entré, pas besoin de lock
                    // explicite mais defensive — sessionUnlocked est déjà false).
                    unlocked = false
                    lockedOnBack()
                }
            }
            else -> {
                // Pas de biométrie configurée comme lock principal → entrée directe.
                // L'user a déjà fait son authentification primaire (PIN, pattern,
                // ou pas de lock du tout) pour ouvrir Relay.
                viewModel.markUnlocked()
                unlocked = true
            }
        }
    }

    // v1.13.1 — long-press hors sélection ouvre un ActionsSheet (single-conv
    // quick action "Sortir du coffre" + entrée mode sélection multiple). Le
    // sheet reprend la UX "appui long → action rapide" attendue par les utilisateurs,
    // sur le sheet partagé du design system.
    var vaultSheetTarget by remember { mutableStateOf<Long?>(null) }
    var vaultNoteSheetTarget by remember { mutableStateOf<Long?>(null) }
    val snackbarHost = remember { SnackbarHostState() }
    VaultSnackbarEvents(viewModel, snackbarHost, ctx)

    // Round 72 — the top search pill (see [rememberVaultSearch]).
    // Avatar fallback (2026-12-05), name half: the winning Relay
    // name rides on the row copy, so the row title and the search
    // pill both see it (a custom name still wins in the title).
    val displayRows = remember(rows, peerDisplayNames) {
        rows.map { row ->
            peerDisplayNames[row.id]?.let { row.copy(displayName = it) } ?: row
        }
    }
    val vaultSearch = rememberVaultSearch(displayRows)
    // Note category/Vault — vault notes under the same search pill
    // (title match, like the main list's note search).
    val visibleVaultNotes = remember(vaultSearch.query, vaultNotes) {
        val q = vaultSearch.query.trim()
        if (q.isEmpty()) {
            vaultNotes
        } else {
            vaultNotes.filter { it.title.contains(q, ignoreCase = true) }
        }
    }
    // Date labels (2026-12-09) — conversations and notes merge
    // into one list sorted like the main list, so the shared
    // section builder can head them Pinned / Today / Yesterday /
    // This week / This month / Older. Searching flattens the
    // sections, exactly like the main list.
    val vaultItems = remember(vaultSearch.visibleRows, visibleVaultNotes, sortMode) {
        vaultListItems(vaultSearch.visibleRows, visibleVaultNotes, sortMode)
    }
    val (pinnedVaultItems, otherVaultItems) = remember(vaultItems, vaultSearch.query) {
        splitPinnedSections(vaultItems, vaultSearch.query.isNotBlank())
    }

    Scaffold(
        topBar = topBar@{
            if (selectionMode) {
                VaultSelectionTopBar(
                    selectedIds = selectedIds,
                    onClearSelection = { viewModel.clearSelection() },
                    onBulkMoveOut = { viewModel.bulkMoveSelectedOut() },
                )
                return@topBar
            }
            // Round 72 — no title bar and no back button on a
            // top-level tab: the top is the search pill, like the
            // conversation list's. Selection mode above still wins
            // over the pill while selecting.
            TopSearchPill(
                query = vaultSearch.query,
                onQueryChange = vaultSearch.onQueryChange,
                trailingMenu = {
                    val menuClientMode by mainMenuViewModel.isClientMode
                        .collectAsStateWithLifecycle()
                    MainOverflowMenuButton(
                        sortMode = sortMode,
                        isClientMode = menuClientMode,
                        archived = false,
                        snackbarHost = snackbarHost,
                        onMarkAllRead = mainMenuViewModel::markAllAsRead,
                        onNewGroup = onComposeGroup,
                        onNewNote = onNewNote,
                        onOpenArchived = onOpenArchived,
                        onOpenSettings = onOpenSettings,
                        onSortModeChange = mainMenuViewModel::setSortMode,
                    )
                },
            )
        },
        snackbarHost = { RelaySnackbarHost(snackbarHost) },
        bottomBar = {
            // Round 72 — the bottom menu (Messages / Vault /
            // Scheduled), like the conversation list's. Vault and
            // Scheduled are opt-in tabs now (off by default), but
            // the selected Vault tab always renders here as the
            // way back. The old rows.isNotEmpty() guard is gone:
            // an empty Vault still shows the menu, so the
            // user can switch tabs from here. Vault is selected;
            // tapping Messages or Scheduled switches tabs (the
            // vault session stays open across tab switches — it
            // locks on background and on system back, see
            // [lockedOnBack] — so returning here needs no
            // re-prompt). Tapping Vault is a no-op (already here).
            // No decoy gate needed: the Vault screen itself is
            // unreachable in a panic-decoy session.
            RelayBottomMenu(
                selected = BottomMenuDestination.VAULT,
                showVaultTab = showVaultTab,
                showScheduledTab = showScheduledTab,
                onSelect = { destination ->
                    bottomMenuSelectAction(
                        destination,
                        onOpenMessages = onOpenMessages,
                        onOpenVault = {},
                        onOpenScheduledMessages = onOpenScheduledMessages,
                    )
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // v1.25.4 — le dévoilement exige les TROIS conditions, et plus le seul `unlocked`.
            //
            // `pinGateOpen` ne commandait jusqu'ici que l'affichage du dialogue de PIN, pas le
            // contenu : un `unlocked` passé à vrai par ailleurs laissait donc la liste du Coffre
            // lisible **derrière** ce dialogue. Et tant que les réglages ne sont pas lus, on ne
            // sait pas encore si un PIN sera exigé — afficher pendant cet intervalle reviendrait
            // à parier que non.
            //
            // Deuxième barrière, volontairement redondante avec la garde de l'effet d'entrée :
            // celle-ci décide de ne pas ouvrir, celle-là de ne rien montrer. Il faut que les deux
            // cèdent pour que le contenu fuie.
            // A pending reopen (return from an external viewer after
            // an actual relock) never flashes the Vault list: the
            // neutral placeholder holds until the gate passes and
            // the same thread reopens, or the gate is cancelled.
            val revealContent = gateResolved && !pinGateOpen && unlocked == true &&
                reopenConversationId == null
            when {
                !revealContent -> {
                    // Auth en cours, refusée, ou réglages pas encore lus : neutre, aucun contenu
                    // du Coffre dévoilé. Même placeholder dans les trois cas — l'écran ne doit pas
                    // laisser deviner laquelle des trois situations il traverse.
                    //
                    // v1.11.0 audit U2 — sur refus, `onBack()` est déjà appelé depuis le callback
                    // `onAuthenticationError` ; ce placeholder évite le flash blanc entre la
                    // recomposition et le `popBackStack` effectif (1-2 frames sur appareil lent).
                    Text(
                        text = stringResource(R.string.vault_biometric_pending),
                        style = RelayText.Preview,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(24.dp),
                    )
                }
                else -> {
                    if (vaultItems.isEmpty()) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            if (vaultSearch.query.isNotBlank()) {
                                // Round 72 — a query with no matches
                                // says so, instead of the "vault is
                                // empty" explainer (the vault is not
                                // empty — the filter just matches
                                // nothing).
                                Text(
                                    text = stringResource(R.string.thread_search_no_results),
                                    style = RelayText.Preview,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(horizontal = 24.dp),
                                )
                            } else {
                                // Round 17 — Kristin's own vault icon (bubbles
                                // + padlock) and the encryption explainer body.
                                // Barebones licensing — empty Vault
                                // explains Pro; populated stays viewable.
                                val isPro = rememberIsPro()
                                val vaultEntitlement = com.relay.sms.ui.screens.license.rememberEntitlement()
                                RelayEmptyState(
                                    iconRes = R.drawable.ic_vault,
                                    headline = stringResource(R.string.vault_empty),
                                    body = stringResource(
                                        if (isPro) R.string.vault_empty_body else R.string.pro_explain_body,
                                    ),
                                    buttonText = if (isPro) null else proCtaText(vaultEntitlement),
                                    onButtonClick = if (isPro) null else ProLicenseNavigator.open,
                                    // Round 18 — Kristin's icon at its designed size (80dp),
                                    // like her mockup, not the shared 48dp default.
                                    iconSize = 80.dp,
                                )
                            }
                        }
                    } else {
                        VaultList(
                            pinned = pinnedVaultItems,
                            other = otherVaultItems,
                            groupByDate = shouldGroupByDate(
                                vaultSearch.query.isNotBlank(),
                                sortMode,
                            ),
                            contactPhotos = contactPhotos,
                            groupMemberPhotos = groupMemberPhotos,
                            encryptedAddresses = encryptedAddresses,
                            groupEncryptedAddresses = groupEncryptedAddresses,
                            selectedIds = selectedIds,
                            selectionMode = selectionMode,
                            onOpenThread = onOpenThread,
                            onToggleSelection = { viewModel.toggleSelection(it) },
                            onShowActions = { vaultSheetTarget = it },
                            onOpenNote = onOpenNote,
                            onShowNoteActions = { vaultNoteSheetTarget = it },
                        )
                    }
                }
            }
        }
    }

    // v1.13.0 — PinEntryDialog gate quand vaultPinRequired ET pas encore validé.
    // Rendu HORS du Scaffold pour qu'il flotte au-dessus du fond neutre.
    // Succès PIN/pass → on considère le second-factor VALIDÉ et on entre direct
    // (markUnlocked + unlocked=true). On NE re-prompt PAS la biométrie d'app
    // au-dessus (double second-factor = friction inutile : l'user a déjà
    // démontré qu'il connaît le secret distinct du coffre).
    // Annulation → onBack() (sortie de l'écran).
    // v1.25.4 — pas avant que la destination ne soit au premier plan : présenté pendant la
    // transition, ce dialogue captait lui aussi la fin du geste de retour venu de la conversation
    // et se refermait dans la foulée en appelant `onCancel` — donc `lockedOnBack`.
    // v1.27.2 (audit externe Gemini 2026-08-04) — biométrie indisponible et aucun code coffre :
    // on explique et on ressort, au lieu d'ouvrir. Un dialogue plutôt qu'un message éphémère,
    // qui ne s'afficherait pas puisqu'on quitte l'écran dans la foulée.
    // ⚠️ `navEntryResumed` OBLIGATOIRE, même raison que le dialogue de PIN juste en dessous :
    // présenté pendant l'animation de retour, ce dialogue capterait la fin du geste venu de
    // l'écran précédent et se refermerait aussitôt en appelant `lockedOnBack` — le dépilement
    // parasite corrigé en v1.25.4. Omise à la première écriture de ce correctif, rattrapée à la
    // relecture.
    if (biometricUnavailable && navEntryResumed) {
        VaultBiometricUnavailableDialog(
            onDismiss = {
                biometricUnavailable = false
                lockedOnBack()
            },
        )
    }

    if (pinGateOpen && navEntryResumed) {
        com.relay.sms.ui.components.PinEntryDialog(
            title = stringResource(R.string.vault_pin_dialog_title),
            description = stringResource(R.string.vault_pin_dialog_subtitle),
            confirmLabel = stringResource(R.string.vault_pin_dialog_unlock),
            onVerify = { candidate -> viewModel.verifyVaultPin(candidate) },
            probeLockout = { viewModel.vaultLockoutRemainingMs() },
            onVerified = {
                vaultPinPassed = true
                viewModel.markUnlocked()
                unlocked = true
            },
            onCancel = { lockedOnBack() },
            onUseBiometric = if (biometricAvailable) {
                {
                    triggerBiometric {
                        // Annulation biométrique → on RESTE sur le dialog PIN
                        // (vaultPinPassed inchangé). L'user peut retenter
                        // PIN/pass ou cancel pour sortir.
                    }
                }
            } else {
                null
            },
        )
    }

    // v1.13.1 — ActionsSheet single-conv : long-press sur un row vault ouvre
    // ce sheet avec (a) action rapide "Sortir du coffre" pour la conv ciblée,
    // (b) entrée en mode sélection multiple si l'user veut batch. Restaure le
    // pattern v1.12 attendu (appui long = action rapide) sans perdre le multi.
    val pendingNoteSheet = vaultNoteSheetTarget
    if (pendingNoteSheet != null) {
        VaultActionsSheet(
            onDismiss = { vaultNoteSheetTarget = null },
            onMoveOut = {
                viewModel.moveNoteOutOfVault(pendingNoteSheet)
                vaultNoteSheetTarget = null
            },
        )
    }

    val pendingSheet = vaultSheetTarget
    if (pendingSheet != null) {
        VaultActionsSheet(
            onDismiss = { vaultSheetTarget = null },
            onMoveOut = {
                viewModel.moveOutOfVault(pendingSheet)
                vaultSheetTarget = null
            },
            onBulkSelect = {
                viewModel.toggleSelection(pendingSheet)
                vaultSheetTarget = null
            },
        )
    }
}

/**
 * Date labels (2026-12-09) — the Vault's merged rows in main-list
 * order: conversations and notes together under the shared sort
 * (pinned first, then recency, or unread-first), ready for the
 * shared Pinned / Today / Yesterday section builder. Pure so the
 * merge is unit-testable without a Compose host.
 */
internal fun vaultListItems(
    conversations: List<Conversation>,
    notes: List<Note>,
    sortMode: com.relay.sms.domain.settings.SortMode,
): List<ConversationListItem> = trierListItems(
    conversations.map { ConversationListItem.ConversationItem(it) } +
        notes.map { ConversationListItem.NoteItem(it) },
    sortMode,
)

/**
 * Date labels (2026-12-09) — the Vault rows under the main list's
 * shared sections (Pinned / Today / Yesterday / This week / This
 * month / Older), extracted from [VaultScreen] (Detekt LongMethod).
 */
@Composable
private fun VaultList(
    pinned: List<ConversationListItem>,
    other: List<ConversationListItem>,
    groupByDate: Boolean,
    contactPhotos: Map<Long, String>,
    groupMemberPhotos: Map<Long, List<String?>>,
    encryptedAddresses: Set<String>,
    groupEncryptedAddresses: Set<String>,
    selectedIds: Set<Long>,
    selectionMode: Boolean,
    onOpenThread: (Long) -> Unit,
    onToggleSelection: (Long) -> Unit,
    onShowActions: (Long) -> Unit,
    onOpenNote: (Long) -> Unit,
    onShowNoteActions: (Long) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        // Same row gap as the main list, so the
        // shared section headers sit identically.
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        conversationSections(
            pinned = pinned,
            other = other,
            groupByDate = groupByDate,
            itemContent = { item ->
                when (item) {
                    is ConversationListItem.ConversationItem -> {
                        val c = item.conversation
                        VaultConversationRowItem(
                            conversation = c,
                            contactPhotoUri = contactPhotos[c.id],
                            groupMemberPhotos = groupMemberPhotos[c.id],
                            isEncrypted = isConversationEncrypted(
                                c,
                                encryptedAddresses,
                                groupEncryptedAddresses,
                            ),
                            isSelected = selectedIds.contains(c.id),
                            selectionMode = selectionMode,
                            onOpenThread = onOpenThread,
                            onToggleSelection = onToggleSelection,
                            onShowActions = onShowActions,
                        )
                    }
                    is ConversationListItem.NoteItem -> {
                        val note = item.note
                        NoteRow(
                            note = note,
                            onClick = { onOpenNote(note.id) },
                            onLongClick = { onShowNoteActions(note.id) },
                        )
                    }
                    // Relay announcements never enter the Vault (the
                    // row is main-list only and cannot be vaulted);
                    // the branch exists for exhaustiveness.
                    is ConversationListItem.AnnouncementItem -> Unit
                }
            },
        )
    }
}

/** Move-out snackbar events, extracted from [VaultScreen] (Detekt LongMethod). */
@Composable
private fun VaultSnackbarEvents(
    viewModel: VaultViewModel,
    snackbarHost: SnackbarHostState,
    ctx: android.content.Context,
) {
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is VaultViewModel.Event.MovedOut -> {
                    val msg = if (event.count <= 1) {
                        ctx.getString(R.string.vault_move_out_done)
                    } else {
                        ctx.resources.getQuantityString(
                            R.plurals.vault_bulk_move_out_done,
                            event.count,
                            event.count,
                        )
                    }
                    snackbarHost.showSnackbar(msg)
                }
                is VaultViewModel.Event.MoveOutFailed ->
                    snackbarHost.showError(ctx.getString(R.string.vault_move_out_failed))
            }
        }
    }
}

/**
 * Reopen-after-relock: fire only once every gate condition that
 * reveals Vault content also holds, and only while this
 * destination is resumed (never from under another screen).
 */
@Composable
private fun VaultReopenThreadEffect(
    reopenConversationId: Long?,
    gateResolved: Boolean,
    pinGateOpen: Boolean,
    unlocked: Boolean?,
    sessionOpen: Boolean,
    resumed: Boolean,
    onOpenThread: (Long) -> Unit,
) {
    val reopenGuard = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    LaunchedEffect(
        reopenConversationId,
        gateResolved,
        pinGateOpen,
        unlocked,
        sessionOpen,
        resumed,
    ) {
        if (
            shouldReopenVaultThread(
                reopenConversationId, gateResolved, pinGateOpen, unlocked,
                sessionOpen, resumed, reopenGuard.get(),
            ) && reopenGuard.compareAndSet(false, true)
        ) {
            onOpenThread(requireNotNull(reopenConversationId))
        }
    }
}

/**
 * Whether a Vault thread/gallery must leave for the gate on
 * resume. [hiddenAtResume] is a fresh repository read taken after
 * the destination resumed — not the retained StateFlow value,
 * which can replay a stale `true` from before an external-viewer
 * trip. Session still open ⇒ hidden reads false ⇒ stay in the
 * thread; only an actual relock routes through the gate.
 */
internal fun shouldLeaveForVaultGate(hiddenAtResume: Boolean): Boolean = hiddenAtResume

/**
 * Whether the Vault gate may reopen the thread that the background
 * relock hid. Every content-reveal condition must hold; a locked,
 * unresolved, covered, or already-reopened gate never navigates.
 */
/**
 * The reopen target still pending for this Vault entry: once
 * consumed (the thread reopened, or the user intentionally
 * backed from it to the Vault list), the entry's argument must
 * never force the thread open again or keep the list hidden.
 */
internal fun effectiveVaultReopenId(
    reopenConversationId: Long?,
    consumed: Boolean,
): Long? = if (consumed) null else reopenConversationId

internal fun shouldReopenVaultThread(
    reopenConversationId: Long?,
    gateResolved: Boolean,
    pinGateOpen: Boolean,
    unlocked: Boolean?,
    sessionOpen: Boolean,
    resumed: Boolean,
    alreadyReopened: Boolean,
): Boolean =
    reopenConversationId != null &&
        gateResolved &&
        !pinGateOpen &&
        unlocked == true &&
        sessionOpen &&
        resumed &&
        !alreadyReopened

/**
 * Round 72 — whether a vault row matches the top search pill's
 * query: the contact name, any address (raw or normalized number),
 * or the last-message preview, case-insensitive. A blank query
 * matches everything. Pure (no Compose) so the filter is
 * unit-testable without a Compose host.
 */
internal fun vaultQueryMatches(conversation: Conversation, query: String): Boolean {
    val needle = query.trim()
    if (needle.isEmpty()) return true
    if (conversation.displayName?.contains(needle, ignoreCase = true) == true) return true
    val matchesAddress = conversation.addresses.any { address ->
        address.raw.contains(needle, ignoreCase = true) ||
            address.normalized.contains(needle, ignoreCase = true)
    }
    if (matchesAddress) return true
    return conversation.lastMessagePreview?.contains(needle, ignoreCase = true) == true
}

/**
 * Round 62 — one vault row, extracted out of [VaultScreen] so the
 * screen stays under Detekt's LongMethod ceiling (it was already
 * near it before the vault avatars + lock badge landed): the row
 * carries the avatar + badge inputs the list rows already have
 * (current contact / Relay photo over a stored 1:1 custom avatar, group member
 * minis, encrypted lock badge bottom-right on the avatar) plus the
 * v1.13.0 selection behaviour (tap toggles in selection mode,
 * long-press toggles or opens the actions sheet).
 */
@Composable
private fun VaultConversationRowItem(
    conversation: Conversation,
    contactPhotoUri: String?,
    groupMemberPhotos: List<String?>?,
    isEncrypted: Boolean,
    isSelected: Boolean,
    selectionMode: Boolean,
    onOpenThread: (Long) -> Unit,
    onToggleSelection: (Long) -> Unit,
    onShowActions: (Long) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // v1.13.0 — background tinted en selected + check overlay
    val rowBg = if (isSelected) cs.primaryContainer.copy(alpha = 0.35f) else cs.surface
    Box(modifier = Modifier.background(rowBg)) {
        ConversationRow(
            conversation = conversation,
            contactPhotoUri = contactPhotoUri,
            groupMemberPhotos = groupMemberPhotos,
            isEncrypted = isEncrypted,
            // v1.13.0 — tap en sélection = toggle, sinon ouvre
            // le thread comme avant.
            onClick = {
                if (selectionMode) {
                    onToggleSelection(conversation.id)
                } else {
                    onOpenThread(conversation.id)
                }
            },
            // v1.13.1 — long-press : si en sélection, toggle
            // (cohérent avec Gmail). Sinon, ouvre l'ActionsSheet
            // legacy qui offre (a) "Sortir du coffre" quick action
            // single-conv, (b) "Sélection multiple..." pour
            // entrer en mode batch. Restaure le flow v1.12 que
            // l'user attend, sans perdre le multi-select v1.13.
            onLongClick = {
                if (selectionMode) {
                    onToggleSelection(conversation.id)
                } else {
                    onShowActions(conversation.id)
                }
            },
        )
        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 16.dp)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(cs.primary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_checkmark),
                    contentDescription = stringResource(R.string.selected),
                    tint = cs.onPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * The biometric-unavailable explanation dialog, extracted from
 * [VaultScreen] so the screen stays under Detekt's LongMethod
 * ceiling. Dismissing it leaves the Vault (see the call site).
 */
@Composable
private fun VaultBiometricUnavailableDialog(onDismiss: () -> Unit) {
    RelayDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.vault_biometric_unavailable_title),
        content = {
            Text(
                text = stringResource(R.string.vault_biometric_unavailable_body),
                style = RelayText.Preview,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            RelayTextButton(
                text = stringResource(R.string.action_confirm),
                onClick = onDismiss,
                confirm = true,
            )
        },
    )
}

/**
 * The long-press actions sheet for a vault row (conversation or
 * note), extracted from [VaultScreen] so the screen stays under
 * Detekt's LongMethod ceiling. [onBulkSelect] is the conversation
 * sheet's extra "select multiple" row; notes pass null.
 */
@Composable
private fun VaultActionsSheet(
    onDismiss: () -> Unit,
    onMoveOut: () -> Unit,
    onBulkSelect: (() -> Unit)? = null,
) {
    RelaySheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.vault_actions_title),
                style = RelayText.ConvoName,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            RelayRow(
                title = stringResource(R.string.vault_move_out),
                onClick = onMoveOut,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.LockOpen,
                        contentDescription = null,
                        tint = brandBlue(),
                        modifier = Modifier.size(22.dp),
                    )
                },
            )
            if (onBulkSelect != null) {
                RelayRow(
                    title = stringResource(R.string.bulk_select_multiple),
                    onClick = onBulkSelect,
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_checkmark),
                            contentDescription = null,
                            tint = brandBlue(),
                            modifier = Modifier.size(22.dp),
                        )
                    },
                )
            }
        }
    }
}

/**
 * The vault biometric prompt trigger, extracted from [VaultScreen]
 * so the screen stays under Detekt's LongMethod ceiling.
 * [onBiometricSuccess] flips the screen's gate state once the
 * Keystore-backed confirmation passes.
 */
@Composable
private fun rememberVaultBiometricTrigger(
    ctx: android.content.Context,
    viewModel: VaultViewModel,
    navEntryOwner: androidx.lifecycle.LifecycleOwner,
    onBiometricSuccess: () -> Unit,
): (onError: () -> Unit) -> Unit {
    val currentOnBiometricSuccess by rememberUpdatedState(onBiometricSuccess)
    val gateScope = androidx.compose.runtime.rememberCoroutineScope()
    // v1.25.4 — mêmes deux gardes que [com.relay.sms.ui.screens.lock.LockScreen], absents ici
    // alors que la v1.25.3 y a introduit la même fenêtre asynchrone (`prepareBiometricGate` est
    // suspend et touche le matériel sécurisé avant que le prompt ne parte). Le coffre garde des
    // conversations : il n'a aucune raison d'être moins protégé que l'écran de verrouillage.
    val promptInFlight = remember { mutableStateOf(false) }
    return remember(gateScope, navEntryOwner) {
        fun(onError: () -> Unit) {
            val activity = ctx.findVaultActivity()
            if (activity == null) {
                onError()
            } else if (!promptInFlight.value) {
                // Un prompt déjà en vol fait tomber l'appel dans l'absence de branche `else` :
                // on l'ignore en silence, sans `onError`. Celui-ci ramène en arrière ou rouvre le
                // dialogue PIN, ce qui saborderait le prompt effectivement affiché.
                //
                // Le drapeau se lève **ici**, avant le `launch` : `prepareBiometricGate()` est
                // suspend, donc le lever à l'intérieur laisserait deux appels rapprochés franchir
                // le garde pendant la préparation. Contrairement au `LaunchedEffect` de
                // [com.relay.sms.ui.screens.lock.LockScreen], que le changement de clé annule
                // avant de le relancer, ce lambda est appelable depuis deux endroits (l'effet
                // d'entrée et le bouton du dialogue PIN) et rien ne sérialise ses invocations.
                promptInFlight.value = true
                gateScope.launch {
                    // `handedOff` distingue « le prompt est parti, les callbacks ont la main » de
                    // « on a renoncé avant » — seul ce second cas doit rabaisser le drapeau.
                    var handedOff = false
                    try {
                        // v1.25.3 — clé Keystore adossée à la biométrie, préparée hors thread
                        // principal. `Invalidated` est traité comme une indisponibilité : c'est
                        // [LockScreen] qui désarme le réglage au prochain déverrouillage de l'app,
                        // le coffre n'ayant pas autorité sur le mode de verrouillage global.
                        val prepared = viewModel.prepareBiometricGate()
                        val gateCipher = when (prepared) {
                            is com.relay.sms.ui.security.BiometricGate.Prepared.Ready -> prepared.cipher
                            else -> {
                                onError()
                                return@launch
                            }
                        }
                        val executor = androidx.core.content.ContextCompat.getMainExecutor(activity)
                        val prompt = androidx.biometric.BiometricPrompt(
                            activity,
                            executor,
                            object : androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                                override fun onAuthenticationSucceeded(
                                    result: androidx.biometric.BiometricPrompt.AuthenticationResult,
                                ) {
                                    promptInFlight.value = false
                                    // Sans `doFinal` accepté par le Keystore, le succès annoncé
                                    // n'est adossé à aucune clé : on refuse l'ouverture du coffre.
                                    if (viewModel.confirmBiometricGate(result.cryptoObject?.cipher)) {
                                        currentOnBiometricSuccess()
                                    } else {
                                        onError()
                                    }
                                }

                                override fun onAuthenticationError(
                                    errorCode: Int,
                                    errString: CharSequence,
                                ) {
                                    promptInFlight.value = false
                                    onError()
                                }
                            },
                        )
                        val info = androidx.biometric.BiometricPrompt.PromptInfo.Builder()
                            .setTitle(ctx.getString(R.string.vault_biometric_title))
                            .setSubtitle(ctx.getString(R.string.vault_biometric_subtitle))
                            .setNegativeButtonText(ctx.getString(R.string.action_cancel))
                            .setAllowedAuthenticators(StrongBiometrics.AUTHENTICATORS)
                            .setConfirmationRequired(false)
                            .build()
                        // v1.25.4 — `withResumed` : passé `onSaveInstanceState`, androidx.biometric
                        // 1.1.0 renonce silencieusement (test `isStateSaved()`, journalisation puis
                        // retour) et n'appelle **aucun** callback. Le coffre restait alors sans
                        // prompt et sans repli, `onError` n'étant jamais atteint — il fallait sortir
                        // au bouton retour. On attend le premier plan au lieu de renoncer.
                        navEntryOwner.lifecycle.withResumed {
                            prompt.authenticate(
                                info,
                                androidx.biometric.BiometricPrompt.CryptoObject(gateCipher),
                            )
                            handedOff = true
                        }
                    } finally {
                        // Renoncement avant l'envoi (clé indisponible, annulation pendant
                        // l'attente) : aucun callback ne viendra rabaisser le drapeau, et le
                        // laisser levé condamnerait toute tentative ultérieure.
                        if (!handedOff) promptInFlight.value = false
                    }
                }
            }
        }
    }
}

/**
 * v1.11.0 — helper local pour remonter le `FragmentActivity` à partir du
 * `LocalContext` Compose. Copie volontaire du même helper privé de
 * [com.relay.sms.ui.screens.lock.LockScreen] : pas exposé en util
 * partagé pour limiter la surface API (3 lignes triviales). Si un 3ᵉ
 * call site apparait, factoriser dans `core.ui.findFragmentActivity()`.
 */
private tailrec fun android.content.Context.findVaultActivity(): androidx.fragment.app.FragmentActivity? = when (this) {
    is androidx.fragment.app.FragmentActivity -> this
    is android.content.ContextWrapper -> baseContext.findVaultActivity()
    is android.app.Activity -> null
    else -> null
}

/**
 * Round 72 — the Vault's top search pill state. The query is
 * per-screen state: it survives tab switches with the saved
 * back-stack entry, so returning to the Vault keeps the filter
 * the user typed. The pill filters the rows by name, number, and
 * last-message preview (see [vaultQueryMatches]). Extracted from
 * [VaultScreen] — the screen is at Detekt's LongMethod ceiling.
 */
@Composable
private fun rememberVaultSearch(rows: List<Conversation>): VaultSearchState {
    var query by rememberSaveable { mutableStateOf("") }
    val visibleRows = remember(query, rows) {
        if (query.isBlank()) rows else rows.filter { vaultQueryMatches(it, query) }
    }
    return VaultSearchState(
        query = query,
        visibleRows = visibleRows,
        onQueryChange = { query = it },
    )
}

/** The search state [rememberVaultSearch] owns. */
private data class VaultSearchState(
    val query: String,
    val visibleRows: List<Conversation>,
    val onQueryChange: (String) -> Unit,
)

/**
 * The Vault's selection-mode top bar (selected count + clear +
 * move-out), extracted from [VaultScreen] — the screen is at
 * Detekt's LongMethod ceiling.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VaultSelectionTopBar(
    selectedIds: Set<Long>,
    onClearSelection: () -> Unit,
    onBulkMoveOut: () -> Unit,
) {
    TopAppBar(
        title = {
            Text(
                text = androidx.compose.ui.res.pluralStringResource(
                    id = R.plurals.conversations_selection_count,
                    count = selectedIds.size,
                    selectedIds.size,
                ),
            )
        },
        navigationIcon = {
            IconButton(onClick = onClearSelection) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.action_cancel),
                )
            }
        },
        actions = {
            IconButton(onClick = onBulkMoveOut) {
                Icon(
                    Icons.Outlined.LockOpen,
                    contentDescription = stringResource(R.string.bulk_vault_move_out),
                )
            }
        },
    )
}

/** Upsell CTA: "Try Pro free" only when never trialed. */
@androidx.compose.runtime.Composable
private fun proCtaText(
    entitlement: com.relay.sms.domain.licensing.Entitlement,
): String = androidx.compose.ui.res.stringResource(
    if (!entitlement.trialUsed) R.string.pro_try_free else R.string.pro_upgrade_now,
)
