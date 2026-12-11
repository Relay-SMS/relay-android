package com.relay.sms.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.e2e.PeerProfileResolver
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * v1.3.11 (F5) — backs the [ForwardMessageSheet] with the recent conversations list.
 *
 * Observes [ConversationRepository.observeAll] so the picker stays in sync if a new
 * conversation is created (e.g. by a SMS arriving while the sheet is open).
 *
 * The "current" conversation (where the user is about to forward FROM) is intentionally
 * NOT excluded here — the source `ThreadScreen` passes its own [conversationId] when it
 * calls [filtered] so we can hide that single row at the picker level without coupling
 * this ViewModel to the navigation back-stack.
 */
@HiltViewModel
class ForwardPickerViewModel @Inject constructor(
    private val conversationRepo: ConversationRepository,
    private val contacts: ContactRepository,
    private val settings: SettingsRepository,
    @IoDispatcher private val io: CoroutineDispatcher,
    /**
     * Avatar fallback (2026-12-05) — the pushed Relay profiles,
     * so a peer whose contact entry has no photo still shows
     * their Relay avatar here (and their Relay name when it
     * wins). Nullable with a null default so existing tests
     * keep compiling; Hilt provides the real store.
     */
    private val peerProfileStore: PeerProfileStore? = null,
) : ViewModel() {

    // v1.6.1 (audit QUAL-17) — @Stable pour Compose recomposition skipping.
    @androidx.compose.runtime.Stable
    data class UiState(
        val conversations: List<Conversation> = emptyList(),
        val excludedConversationId: Long = -1L,
    )

    private val _state = MutableStateFlow(UiState())

    /**
     * v1.27.9 — **texte saisi, en état Compose (snapshot), plus un champ de [UiState].**
     * `OutlinedTextField` exige que la valeur remontée par `onValueChange` lui revienne dans
     * la MÊME recomposition ; via `StateFlow` + `collectAsStateWithLifecycle` elle revenait au
     * mieux une frame plus tard et le champ réappliquait une valeur — et un curseur — périmés.
     * Même patron que [com.relay.sms.ui.screens.conversations.ConversationsViewModel]
     * et [com.relay.sms.ui.screens.compose.ComposeViewModel] : les trois champs de
     * recherche de l'app suivent la même règle.
     */
    var searchInput by mutableStateOf("")
        private set

    init {
        viewModelScope.launch {
            conversationRepo.observeAll(includeArchived = false).collect { list ->
                // v1.25.3 — `observeAll` ne filtre plus les conversations bloquées : elles
                // restent visibles dans la liste principale, signalées en rouge. Ici en
                // revanche elles n'ont rien à faire — on ne propose pas de transférer un
                // message vers un correspondant qu'on vient de bloquer.
                val selectable = list.filterNot { it.blocked }
                _state.update { it.copy(conversations = selectable) }
            }
        }
    }

    fun setQuery(q: String) {
        searchInput = q
    }

    /**
     * Sets the source conversation to exclude from the filtered list. Called from the
     * composable's `LaunchedEffect(currentConversationId)` — passing a fresh id while the
     * sheet is open (rare but possible on configuration changes) just re-filters.
     */
    fun setExcludedConversation(id: Long) {
        if (_state.value.excludedConversationId == id) return
        _state.update { it.copy(excludedConversationId = id) }
    }

    /**
     * v1.27.9 — résultats filtrés exposés en [StateFlow] **dérivé**, comme dans
     * [com.relay.sms.ui.screens.compose.ComposeViewModel].
     *
     * Ils étaient auparavant recalculés **dans le lambda de `_state.update`**, donc sur le
     * thread appelant — celui de `onValueChange`, c'est-à-dire le Main — et ce lambda est
     * rejouable : la boucle CAS de [MutableStateFlow.update] le réexécute si une émission
     * Room arrive pendant la frappe, ce qui refaisait le filtre O(n·m) plusieurs fois par
     * touche. La mémoïsation voulue en v1.3.11 (« P1 ») est conservée — le filtre ne tourne
     * toujours qu'au changement de requête ou de liste, jamais dans une recomposition — mais
     * il tourne désormais sur [io], et `filtered` ne peut plus désynchroniser d'avec
     * [searchInput] puisqu'il en dérive au lieu d'être stocké à côté.
     */
    val filtered: StateFlow<List<Conversation>> = combine(
        snapshotFlow { searchInput.trim() }.distinctUntilChanged(),
        _state,
    ) { query, state -> computeFiltered(state, query) }
        .flowOn(io)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    /**
     * The pushed Relay profiles + the address-book toggle, the
     * two inputs the avatar fallback resolves from (see
     * [PeerProfileResolver]): toggle ON, the contact photo
     * wins and the Relay avatar shows when the contact has
     * none; toggle OFF, the Relay avatar wins. A null store
     * (tests) reads as no profiles.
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
        val contactPhoto = runCatching { contacts.lookupByPhone(raw)?.photoUri }
            .getOrNull()
        val peerPhoto = PeerProfileResolver.peerAvatarFile(peerProfileStore, profiles, raw)
            ?.let { android.net.Uri.fromFile(it).toString() }
        return PeerProfileResolver.resolvePhoto(useAddressBook, contactPhoto, peerPhoto)
    }

    /**
     * Round 56 — photos for the sheet's rows, keyed by conversation id.
     * Same source as the list: the cached `ContactRepository` lookup on IO,
     * with the pushed Relay avatar as the fallback when the contact has
     * no photo (avatar fallback, 2026-12-05 — this flow used to read the
     * contact photo alone, so a Relay-only avatar showed initials here
     * while the list showed the photo). A current contact / Relay
     * photo wins over a stored 1:1 custom avatar, so those rows
     * resolve here too; groups are skipped (their member
     * photos come from [groupMemberPhotos]), and a denied `READ_CONTACTS`
     * just yields no contact photos — the Relay avatar still shows.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val contactPhotos: StateFlow<Map<Long, String>> = combine(
        _state,
        peerProfiles,
        peerProfileStore?.avatarVersion ?: flowOf(0L),
        useAddressBookPhotos,
    ) { state, profiles, _, useAddressBook -> Triple(state, profiles, useAddressBook) }
        .map { (state, profiles, useAddressBook) ->
            Triple(
                state.conversations
                    .filter { !it.isGroup }
                    .map { it.id to it.firstAddress?.raw },
                profiles,
                useAddressBook,
            )
        }
        .distinctUntilChanged()
        .mapLatest { (keys, profiles, useAddressBook) ->
            withContext(io) {
                keys.mapNotNull { (id, phone) ->
                    val raw = phone ?: return@mapNotNull null
                    resolvedPhoto(raw, profiles, useAddressBook)?.let { id to it }
                }.toMap()
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Round 56 — photos of the first two members of each group conversation,
     * keyed by conversation id, each member resolved like [contactPhotos]
     * (contact photo first under the toggle, Relay avatar as fallback).
     * A group with a custom avatar is skipped, and an entry is emitted
     * only when at least one of the two members has a photo (a member
     * without one leaves a null slot, so the minis keep their address
     * order).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val groupMemberPhotos: StateFlow<Map<Long, List<String?>>> = combine(
        _state,
        peerProfiles,
        peerProfileStore?.avatarVersion ?: flowOf(0L),
        useAddressBookPhotos,
    ) { state, profiles, _, useAddressBook -> Triple(state, profiles, useAddressBook) }
        .map { (state, profiles, useAddressBook) ->
            Triple(
                state.conversations
                    .filter { it.isGroup && it.avatarUri == null }
                    .map { it.id to it.addresses.take(2).map { addr -> addr.raw } },
                profiles,
                useAddressBook,
            )
        }
        .distinctUntilChanged()
        .mapLatest { (keys, profiles, useAddressBook) ->
            withContext(io) {
                keys.mapNotNull { (id, phones) ->
                    val photos = phones.map { raw ->
                        resolvedPhoto(raw, profiles, useAddressBook)
                    }
                    if (photos.any { it != null }) id to photos else null
                }.toMap()
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Avatar fallback (2026-12-05), name half — the pushed Relay
     * display name per 1:1 conversation, for rows where that name
     * wins: no contact name (the row's `displayName`, resolved by
     * the mirror), or the address-book toggle off. The sheet
     * applies it over the row label; a custom name still wins
     * there.
     */
    private val oneToOnePeerDisplayNames: StateFlow<Map<Long, String>> =
        combine(_state, peerProfiles, useAddressBookPhotos) { state, profiles, useAddressBook ->
            state.conversations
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
     * The recomposed title per group row, same rule as the
     * main list: the stored title is joined from contact
     * names only, so toggle OFF a Relay member's pushed name
     * belongs in it (their photo already switches).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val groupDisplayNames: StateFlow<Map<Long, String>> = combine(
        _state,
        peerProfiles,
        useAddressBookPhotos,
    ) { state, profiles, useAddressBook -> Triple(state, profiles, useAddressBook) }
        .map { (state, profiles, useAddressBook) ->
            Triple(
                state.conversations
                    .filter { it.isGroup && it.customName.isNullOrBlank() }
                    .map {
                        PeerProfileResolver.GroupTitleInput(
                            key = it.id,
                            addresses = it.addresses.map { addr -> addr.raw },
                            storedTitle = it.displayName,
                        )
                    },
                profiles,
                useAddressBook,
            )
        }
        .distinctUntilChanged()
        .mapLatest { (groups, profiles, useAddressBook) ->
            withContext(io) {
                PeerProfileResolver.resolveGroupTitles(
                    useAddressBookPhotos = useAddressBook,
                    groups = groups,
                    pushedName = { raw ->
                        profiles[raw.canonicalPhone()]?.displayName
                    },
                    contactName = { raw ->
                        runCatching {
                            contacts.lookupByPhone(raw)?.displayName
                        }.getOrNull()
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
     * Round 56 — whether avatars show at all, same setting as the list: off hides
     * the leading avatar in the sheet's rows too.
     */
    val showAvatars: StateFlow<Boolean> = settings.state
        .map { it.conversations.showAvatars }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), true)

    /**
     * Pure filter: case-insensitive substring on display name OR substring on any stored
     * address raw (digit prefixes like "0612" work because `PhoneAddress.raw` keeps the
     * user-typed format alongside the normalized form).
     */
    private fun computeFiltered(state: UiState, query: String): List<Conversation> {
        val source = state.conversations.filter { it.id != state.excludedConversationId }
        if (query.isEmpty()) return source
        return source.filter { conv ->
            (conv.displayName?.contains(query, ignoreCase = true) == true) ||
                conv.addresses.any { it.raw.contains(query) }
        }
    }
}
