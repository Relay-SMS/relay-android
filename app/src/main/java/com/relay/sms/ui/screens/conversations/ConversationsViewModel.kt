/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.conversations

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.ext.foldForSearch
import com.relay.sms.core.ext.normalizePhone
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.data.sms.DefaultSmsAppManager
import com.relay.sms.data.sync.TelephonySyncManager
import com.relay.sms.di.ApplicationScope
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.announcements.RelayAnnouncementsSummary
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.MessageSearchHit
import com.relay.sms.domain.model.Note
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.NoteRepository
import com.relay.sms.domain.settings.AdvancedSettings
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.settings.SortMode
import com.relay.sms.domain.usecase.ToggleConversationStateUseCase
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.PeerProfileResolver
import com.relay.sms.security.AppLockManager
import com.relay.sms.sync.client.ClientSyncEngine
import com.relay.sms.sync.client.ClientSyncUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Round 11 — one tab in the category row: `null` is All, otherwise the
 * category. [unreadCount] is the summed unread of that category's
 * conversations (total unread for All); [muted] comes from
 * `conversations.mutedCategories`. Round 67 — [displayName] is the
 * user-chosen rename of a built-in category (`null` = the default
 * label from the strings); the classifier still files by [category].
 */
data class CategoryTab(
    val category: MessageCategory?,
    val unreadCount: Int,
    val muted: Boolean,
    val displayName: String? = null,
    /** Categories overhaul — the built-in's chosen colour, if any. */
    val colorArgb: Int? = null,
)

/**
 * State holder for the [ConversationsScreen]. Exposes a single [UiState] driven by four flows
 * (Room repository, persisted settings, local search query, telephony sync state) and a small
 * set of mutation methods.
 *
 * The search filters conversations by display name, raw / normalized phone numbers, and last
 * message preview — case- and accent-insensitive, client-side because the dataset stays modest.
 * v1.28.8 (issue #17): the TEXT of every message is searched too, through the full-text index
 * ([messageHits]); before, a message older than the last one of its conversation was never found.
 *
 * The SMS import is no longer driven from this ViewModel — it is owned by [TelephonySyncManager],
 * a singleton registered in [com.relay.sms.MainApplication.onCreate] that listens on the
 * system `content://sms` URI. We just surface its [TelephonySyncManager.state] so the screen
 * can show a banner during the very first sync.
 *
 * LargeClass is suppressed: this is the single state holder for the
 * whole list screen (conversations, notes, categories, selection,
 * search), and splitting it would scatter one UiState across
 * holders. Pure helpers live at top level below instead.
 */
@Suppress("LargeClass", "TooManyFunctions")
@HiltViewModel
class ConversationsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repo: ConversationRepository,
    private val settings: SettingsRepository,
    private val toggle: ToggleConversationStateUseCase,
    private val mirror: ConversationMirror,
    private val contacts: ContactRepository,
    private val syncManager: TelephonySyncManager,
    private val appLock: AppLockManager,
    // Round 64 — [BlockNumberUseCase] / [UnblockNumberUseCase] were
    // removed here (Detekt LongParameterList: the constructor sat at
    // the threshold, and the round-64 custom-category repo pushed it
    // over). Both were trivial wrappers around the blocklist repo
    // already injected below as
    // [ConversationsOptionalDeps.blockedRepo] (`repo.block` /
    // `repo.unblock`, same `Outcome`), so [block] / [unblock] call
    // the repo directly. Behaviour in production is identical (Hilt
    // always provides the repo); a null repo (tests) simply blocks
    // nothing, like the badge path.
    private val iAmOk: com.relay.sms.domain.usecase.IAmOkUseCase,
    // v1.6.1 (audit QUAL-03) — privé : la screen passe désormais par
    // [buildChangeDefaultIntent] au lieu de manipuler le manager directement.
    private val defaultAppManager: DefaultSmsAppManager,
    // Audit H4 (v1.14.8) — `MessageDao`, `ConversationDao` et `TelephonyReader` retirés des
    // dépendances directes du VM. La logique "tout marquer comme lu" est désormais dans
    // [ConversationRepository.markAllRead]. Le VM respecte data → domain → presentation.
    @IoDispatcher private val io: CoroutineDispatcher,
    // Round 13 fix — the application scope (outlives this ViewModel) for the
    // category-choice write in [selectCategory]: `viewModelScope` is cancelled
    // when the screen/app closes, which could drop the write if the user shut
    // the app right after tapping a tab. The app scope is not cancelled, so the
    // DataStore write flushes even if the ViewModel is cleared immediately.
    @ApplicationScope private val appScope: CoroutineScope,
    // Client mode C2 — the sync engine, lazy: resolving it builds the
    // mirror graph (Room + the sync-state tables); a hub phone never
    // touches it, and the list only resolves it in client mode.
    private val syncEngine: dagger.Lazy<ClientSyncEngine>,
    /**
     * Notes — the note repository. Its [NoteRepository.observeAllNotes]
     * rides the packed combine arm below (the outer combine is at the
     * 5-arg typed limit), so the list merges notes with conversations.
     */
    private val noteRepo: NoteRepository,
    /**
     * E2E — the peer repository, for the list's lock badges: the
     * addresses whose peer state is ENCRYPTED ([encryptedAddresses]).
     */
    private val e2ePeers: E2ePeerRepository,
    /**
     * Round 74 — the five nullable optional dependencies, grouped
     * in [ConversationsOptionalDeps] so this constructor stays
     * under Detekt's LongParameterList threshold (the five
     * optionals pushed it to 21): the typing store (round 62,
     * [typingConversationIds]), the blocklist (round 49,
     * [groupEncryptedAddresses]), the custom categories (round
     * 64), the scheduled-messages repo (round 71,
     * [hasScheduledMessages]) and the peer-profile store (round
     * 74, [peerProfiles] / [peerAvatarUris]). All display-only —
     * a null one reads as "no data" (see the holder's KDoc).
     */
    private val optionalDeps: ConversationsOptionalDeps,
) : ViewModel() {

    private val archivedFlag: Boolean = savedStateHandle.get<Boolean>("archived") ?: false

    /**
     * Client mode C2 — the sync state, as a SEPARATE flow (the
     * UiState combine is already at the 5-arg typed limit): IDLE in
     * hub mode, the engine's state in client mode. The list renders
     * the hub-not-default notice, the progress row and the error
     * row from this.
     */
    val clientSyncUi: StateFlow<ClientSyncUiState> = settings.flow
        .map { it.mode }
        .distinctUntilChanged()
        .flatMapLatest { mode ->
            if (mode == DeviceMode.CLIENT) syncEngine.get().ui else flowOf(ClientSyncUiState())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ClientSyncUiState())

    /**
     * E2E — the addresses with a live encryption session, as a SEPARATE
     * flow (the UiState combine is already at the 5-arg typed limit). A
     * conversation is encrypted when it is 1:1 and its single address
     * is in this set; the row shows its avatar lock badge then. No mode
     * branch: on a linked device the rows are DERIVED — the client
     * mirror records ENCRYPTED from the synced conversation flag
     * (phase 2), so the badge renders in client mode too.
     */
    val encryptedAddresses: StateFlow<Set<String>> = e2ePeers
        .observeEncryptedAddresses()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /**
     * Round 62 — typing indicators: the conversation ids whose
     * peer is typing right now, as a SEPARATE flow (the UiState
     * combine is already at the 5-arg typed limit), mirroring
     * [encryptedAddresses]. The list replaces the whole preview
     * line of those rows with just the 3 animated dots. A null
     * manager (tests) yields an empty set.
     */
    val typingConversationIds: StateFlow<Set<Long>> = (
        optionalDeps.typingManager?.typingConversationIds ?: flowOf(emptySet())
        ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /**
     * Round 49 (E2E groups, design §13) — the addresses that can
     * take part in an encrypted group: ENCRYPTED + group-capable,
     * MINUS the blocked addresses (a group with a blocked member
     * never encrypts — the provider's MEMBER_BLOCKED). A group is
     * encrypted when EVERY member is in this set ([isConversationEncrypted]);
     * the row shows its avatar lock badge then. The blocklist
     * entries are normalized numbers, canonicalized before the
     * subtraction (a `+1`-stored block must still subtract the
     * 10-digit member). No mode branch, like
     * [encryptedAddresses]: on a linked device the rows are
     * DERIVED from the synced conversation flag.
     */
    val groupEncryptedAddresses: StateFlow<Set<String>> = combine(
        e2ePeers.observeGroupEncryptedAddresses(),
        optionalDeps.blockedRepo?.observe() ?: flowOf(emptyList()),
    ) { groupEncrypted, blocked ->
        val blockedCanonical = blocked.map { it.normalizedNumber.canonicalPhone() }.toSet()
        groupEncrypted - blockedCanonical
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /**
     * Round 64 — whether the Vault holds at least one conversation, as
     * a SEPARATE flow (the UiState combine is already at the 5-arg
     * typed limit). The bottom menu's visibility reads this: the menu
     * shows only when the Vault has content. Round 67 — the count
     * comes from [ConversationRepository.observeVaultCount], NOT from
     * [observeVault]: the gated flow renders empty whenever the Vault
     * session is locked (which is always, on the list — the session
     * only unlocks inside VaultScreen, and the move-to-Vault path
     * deliberately does not arm it), so the menu never appeared after
     * a move to Vault. The count carries no content, so no gate
     * applies here; the screen still hides the menu in a panic-decoy
     * session (defense in depth, audit H18).
     */
    val vaultHasContent: StateFlow<Boolean> = repo.observeVaultCount()
        .map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * Round 71 — whether at least one scheduled message is still
     * actionable, as a SEPARATE flow (same shape as
     * [vaultHasContent], same reason). The bottom menu's "Scheduled"
     * item shows only then; when the last scheduled message is
     * sent, cancelled or deleted the count flow goes to 0 and the
     * item disappears. The count itself comes from the scheduled
     * repo's `observeVisibleCount` — pending + failed rows, so a
     * failed row keeps its entry point (its retry / remove actions
     * live on the Scheduled screen).
     */
    val hasScheduledMessages: StateFlow<Boolean> = (
        optionalDeps.scheduledRepo?.observeVisibleCount() ?: flowOf(0)
        ).map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Client mode C2 — re-issues the sync request after an error (the Retry affordance). */
    fun retryClientSync() {
        viewModelScope.launch { syncEngine.get().retry() }
    }

    /** Client mode — resumes a paused sync run where it stopped (the Resume affordance). */
    fun resumeClientSync() {
        viewModelScope.launch { syncEngine.get().resume() }
    }

    /**
     * Client mode — the user tapped Import messages on the main
     * list and picked how much to bring over. Nothing imports
     * before this choice (Kristin 2026-12-25: a client may not
     * want the history), so this is the only start of a first
     * sync from the conversation screen.
     */
    fun chooseClientSyncMode(mode: String) {
        viewModelScope.launch { syncEngine.get().chooseMode(mode) }
    }

    /**
     * v1.27.9 — **texte saisi dans le champ de recherche, en état Compose (snapshot).**
     *
     * `OutlinedTextField(value = …, onValueChange = …)` exige que la valeur remontée par
     * `onValueChange` lui revienne **dans la même recomposition**. Elle transitait ici par un
     * `MutableStateFlow` qui alimentait `UiState.query` **après le `debounce(200 ms)`** : le
     * champ se voyait donc réécrire, 200 ms plus tard, une valeur périmée — **et la position
     * de curseur qui l'accompagne**. Mesuré sur Galaxy S9 (v1.27.8) : « christine » tapé au
     * clavier donnait `hrrrttttc`, et trois « effacer » retiraient des lettres au milieu du
     * mot au lieu de la dernière.
     *
     * Le champ lit désormais [searchInput] directement : la frappe est rendue dans la frame
     * courante. Le `debounce` reste intact — il ne pilote plus que le **filtrage**, ce qui
     * était sa seule raison d'être (audit PERF-06).
     */
    var searchInput by mutableStateOf("")
        private set

    /** Pont état Compose → Flow, en entrée de [debouncedQuery]. */
    private val query = snapshotFlow { searchInput }

    /**
     * Bumped whenever the host screen suspects the OS-side default-SMS state may have changed
     * (e.g. user returns from the role-request dialog, or the screen comes back to foreground).
     * The combine() chain re-evaluates [DefaultSmsAppManager.isDefault] on every emission, so a
     * single bump is enough to refresh the banner.
     */
    private val defaultRefreshTick = MutableStateFlow(0L)

    /**
     * Bumped when contact-photo lookups may newly succeed or return different photos — e.g.
     * after `READ_CONTACTS` is granted ([requestSyncNow] runs right after the permission
     * result), and on every resume ([refreshContactPhotos]). A photo edit touches no
     * conversation row, so without this bump the list would keep the old photo until the
     * process restarts: the keys projection below drops every re-emission whose keys are
     * unchanged, and the tick is what forces the lookup to re-run anyway. Same pattern as
     * `ThreadViewModel.contactPhotoTick`.
     */
    private val contactPhotoTick = MutableStateFlow(0L)

    /**
     * Feedback round 7 — in-memory guard for the reaction reparse: prevents
     * two `Idle` emissions from starting it twice in the same process. The
     * durable gate is `AdvancedSettings.reactionReparseVersion`.
     */
    private var reactionReparseStarted = false

    /**
     * Round 11 — the selected category tab (`null` = All). Folded into
     * the packed combine arm below so the outer combine keeps its 5-arg
     * typed shape.
     *
     * Declared BEFORE the first `init` block (not beside the other
     * `combine` inputs below): the init block launches a coroutine that
     * seeds this flow from the persisted choice, and on a reopen the
     * DataStore flow can emit synchronously — if this were declared after
     * the init block, the coroutine could read it before its initializer
     * ran and crash with an NPE (round-13 test feedback, 2026-11-11).
     */
    private val selectedCategoryFlow = MutableStateFlow<MessageCategory?>(null)

    /**
     * Round 64 — the selected custom category tab (`null` = no custom
     * tab selected). Mutually exclusive with [selectedCategoryFlow]:
     * selecting a custom tab clears the built-in one, and vice versa.
     * Declared beside it for the same NPE reason (the init block
     * below seeds it from the persisted choice).
     */
    private val selectedCustomCategoryFlow = MutableStateFlow<Long?>(null)

    init {
        // Contact-name live refresh — re-resolve every stored
        // display name on list open (a rename or a newly added
        // contact made while the process was dead still lands
        // without a restart; the mirror only writes rows whose
        // name actually changed, so this is cheap when nothing
        // moved). The live path is the `MainApplication`
        // ContentObserver, which runs the same refresh on a
        // provider change while the app is alive.
        viewModelScope.launch { runCatching { mirror.refreshContactNames() } }
        // Contact-name live refresh — a provider change while
        // the list is open re-runs the photo lookups too (a new
        // contact can bring a photo; the Room row update above
        // already re-emits the names). See
        // [observeContactChanges].
        observeContactChanges()
        // Round 13 — restore the category tab the user last selected: the
        // persisted choice seeds the in-memory flow, so the list reopens
        // on that tab instead of defaulting to All. `firstOrNull` (not
        // `first`) so an unreadable store leaves the default All instead
        // of failing the coroutine. The seed lands before the UI
        // subscribes in practice, and re-emits harmlessly if it lands
        // after — the combine below re-reads the flow.
        viewModelScope.launch {
            settings.flow.firstOrNull()?.conversations?.let { conversations ->
                conversations.selectedCategory?.let { selectedCategoryFlow.value = it }
                // Round 64 — the stored custom tab seeds alongside the
                // built-in one; the combine's effective-selection rule
                // drops a stale id (deleted / emptied category).
                conversations.selectedCustomCategoryId?.let {
                    selectedCustomCategoryFlow.value = it
                }
            }
        }
        // v1.13.0 audit SEC-4 — purge la sélection multiple à chaque entrée
        // en PanicDecoy (séparé du combine pour éviter une mutation depuis un
        // flow transform — anti-pattern fragile face à un futur changement de
        // .stateIn → .shareIn). collect distinctUntilChanged-equivalent via
        // StateFlow sémantique : aucune cascade.
        viewModelScope.launch {
            appLock.state.collect { lockState ->
                if (lockState is AppLockManager.LockState.PanicDecoy) {
                    selectedIds.value = emptySet()
                }
            }
        }
    }

    // v1.6.1 (audit QUAL-17) — @Stable : Compose traite la classe comme stable et
    // skip les recompositions de sous-arbres dont les inputs n'ont pas changé.
    @androidx.compose.runtime.Stable
    data class UiState(
        val isLoading: Boolean = true,
        val conversations: List<Conversation> = emptyList(),
        /**
         * Notes — the merged list the LazyColumn renders: conversations
         * and notes together, sorted by [trierListItems] (pinned first,
         * then recency). [conversations] stays as the conversations-only
         * list: the contact-photo flows, the blocked partition and the
         * message-hits gating all read it, and none of those apply to
         * notes.
         */
        val items: List<ConversationListItem> = emptyList(),
        val settings: AppSettings = AppSettings(),
        val isDefaultSmsApp: Boolean = true,
        val archived: Boolean = false,
        /**
         * v1.27.9 — le texte saisi **n'est plus** dans [UiState] : il vit dans
         * [ConversationsViewModel.searchInput] (état Compose), seul moyen de le rendre au
         * champ dans la frame courante. Ne rien remettre ici : une valeur de champ de
         * saisie qui repasse par `StateFlow` + `debounce` casse la saisie au clavier.
         */
        val filtered: Boolean = false,
        /**
         * v1.28.3 (audit global C-03) — noms de contact partagés par au moins deux conversations
         * (même contact, numéro FR et numéro étranger). L'écran n'affiche le numéro sous le nom
         * que pour celles-là. Calculé ICI, sur le dispatcher IO avec le filtre et le tri, et non
         * plus dans un `remember` de l'écran : c'était un parcours de toute la liste sur le fil
         * principal à chaque écriture de la table `conversations`.
         */
        val duplicateDisplayNames: Set<String> = emptySet(),
        val isImporting: Boolean = false,
        /**
         * Return import running (default SMS role regained): the
         * small loader bar over the list, never the full-screen
         * first-run placeholder.
         */
        val isReturnImporting: Boolean = false,
        /** Any telephony sync running (onboarding waits for import/name resolution to settle). */
        val isSyncRunning: Boolean = false,
        val importedCount: Int = 0,
        /**
         * First-run import total for the CURRENT phase, when the
         * system store could be counted up front (null = unknown):
         * MMS rows during the MMS phase, SMS rows during the SMS
         * phase. The bar is determinate when this is known, a
         * spinner when it is not.
         */
        val importTotalCount: Int? = null,
        /**
         * Round 54 — which half of the first-run import is running
         * ([TelephonySyncManager.ImportPhase.MMS] while the MMS table
         * is walked, SMS once the text-message loop starts). Round 55
         * — the MMS phase now reports its own count too, so the
         * screen shows "N of M" for media as well as for texts.
         */
        val importPhase: TelephonySyncManager.ImportPhase =
            TelephonySyncManager.ImportPhase.SMS,
        /**
         * `true` when the session was unlocked via the panic code. The host screen uses this to
         * hide all vault entry points (top-bar icon, deep-link buttons). Combined with the
         * navigation gate in [com.relay.sms.ui.AppRoot] and the data-layer filter in
         * [com.relay.sms.data.repository.ConversationRepositoryImpl.observeVault], it makes
         * the panic decoy a real privacy backstop (audit S-P0-1).
         */
        @Deprecated(
            "v1.26.1 (audit H18) — ne plus lire ce champ pour masquer une entrée sensible : il " +
                "vaut `false` pendant toute la fenêtre de repli du flux agrégé. Utiliser " +
                "`ConversationsViewModel.isPanicDecoy`, dérivé directement de l'état du verrou.",
        )
        val isPanicDecoy: Boolean = false,
        /**
         * v1.14.0 — `true` si l'user a déclenché le mode urgence il y a moins de
         * [I_AM_OK_WINDOW_MS] (30 min) et la session n'est pas en PanicDecoy.
         * Quand `true`, ConversationsScreen affiche un chip flottant
         * "Je vais bien" qui ouvre un dialog de confirmation puis appelle
         * [com.relay.sms.domain.usecase.IAmOkUseCase]. Le flag retombe
         * à `false` automatiquement à l'écoulement de la fenêtre OU dès le
         * reset (via `lastTriggeredAt = 0L`).
         */
        val showIAmOkChip: Boolean = false,
        /**
         * v1.13.0 — sélection multiple de conversations pour action en masse
         * "Déplacer vers le coffre". `selectedIds` non vide ⇒ TopAppBar bascule en
         * mode contextuel (titre = count, action principale = déplacer, navigation
         * icon = X annule). Toujours vide quand `isPanicDecoy=true` (toute entrée
         * en mode décoy vide la sélection par `clearSelection`).
         */
        val selectedIds: Set<Long> = emptySet(),
        /**
         * Round 11 — the category tabs above the list: All (always) plus
         * each category holding at least one conversation, computed from
         * the search-filtered list BEFORE the category filter, so a tab
         * never vanishes because it is selected. Empty when nothing has
         * loaded yet.
         */
        val categoryTabs: List<CategoryTab> = emptyList(),
        /**
         * Round 62 — the conversation ids per category, computed
         * from the same search-filtered list as [categoryTabs]
         * (BEFORE the category filter, so every tab's ids are
         * present whatever is selected). The category sheet's
         * actions (Mark all as read, Delete all messages) run on
         * these ids.
         */
        val categoryConversationIds: Map<MessageCategory, List<Long>> = emptyMap(),
        /**
         * Round 11 — the selected tab (`null` = All). The list shows only
         * this category's conversations while set.
         */
        val selectedCategory: MessageCategory? = null,
        /**
         * Round 64 — the custom category tabs above the list: one per
         * user-created category holding at least one conversation,
         * in the user's order, after the built-in tabs. Empty when
         * nothing has loaded yet, or when no custom category has a
         * conversation.
         */
        val customCategoryTabs: List<CustomCategoryTab> = emptyList(),
        /**
         * Round 64 — the conversation ids per custom category,
         * computed from the same search-filtered list as
         * [customCategoryTabs] (BEFORE the category filter, so every
         * tab's ids are present whatever is selected). The custom
         * sheet's actions (Mark all as read, Delete all messages)
         * run on these ids.
         */
        val customCategoryConversationIds: Map<Long, List<Long>> = emptyMap(),
        /**
         * Round 64 — the selected custom tab (`null` = no custom tab
         * selected). The list shows only this category's assigned
         * conversations while set. Mutually exclusive with
         * [selectedCategory].
         */
        val selectedCustomCategoryId: Long? = null,
        /**
         * Round 64 — every custom category, in the user's order
         * (including empty ones, which get no tab). The assign sheet
         * reads this: a conversation can be assigned to an empty
         * category, which is how the category gains its first
         * conversation and its tab.
         */
        val customCategories: List<CustomCategory> = emptyList(),
        /**
         * Round 67 — the explicit built-in assignments (conversation
         * id → assigned built-ins), for the assign sheet: the
         * sheet's initial checkboxes are the conversation's
         * EFFECTIVE categories, which need these rows (plus the
         * custom assignments above) to tell an explicit assignment
         * from the classifier-derived one.
         */
        val builtinAssignments: Map<Long, Set<MessageCategory>> = emptyMap(),
    ) {
        val selectionMode: Boolean get() = selectedIds.isNotEmpty()
    }

    /**
     * v1.6.1 (audit PERF-06) — `debounce(200ms)` sur la query de recherche pour éviter
     * une recomposition LazyColumn complète à chaque frappe. Une saisie rapide "bonjour"
     * (7 frappes en < 200 ms) déclenchait 7 filterConversations + 7 émissions stateIn.
     * Désormais : un seul filter + une seule émission après stabilisation. La valeur
     * vide est émise immédiatement (cas "effacer la recherche") via `distinctUntilChanged`
     * appliqué sur l'OUTPUT du debounce — pas de perte de réactivité perceptible.
     */
    @OptIn(FlowPreview::class)
    private val debouncedQuery = query
        .debounce { q -> if (q.isEmpty()) 0L else 200L }
        .distinctUntilChanged()

    /**
     * v1.13.0 — IDs des conversations actuellement sélectionnées pour une action
     * en masse. Mutée par [toggleSelection] / [clearSelection] depuis l'UI.
     * Mergée dans le `combine` via le tuple `(defaultRefreshTick, appLock.state)`
     * pour conserver le 5-arg cap typé de kotlinx-coroutines.
     */
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())

    /**
     * Notes — the packed combine arm's value: the lock state, the
     * selection, the selected category, and the notes. A data class
     * (not a `Triple` + something) because the arm now carries four
     * values, and destructuring keeps the transform readable.
     */
    private data class PackedInputs(
        val lockState: AppLockManager.LockState,
        val selectedIds: Set<Long>,
        val category: MessageCategory?,
        val notesAndCategories: NotesAndCategories,
    )

    /**
     * Round 64 — the packed combine arm's second level: the notes plus
     * the custom categories, their assignments and the selected custom
     * tab. The outer packed arm is at the 5-arg typed limit, so this
     * nests one level deeper (the same packing pattern as the outer
     * arm). A null custom-category repo (tests) yields empty lists,
     * so the list behaves exactly as before.
     *
     * Round 67 — [builtinAssignments] joins the arm: the explicit
     * built-in assignments, which the effective-category computation
     * needs on every emission.
     */
    private data class NotesAndCategories(
        val notes: List<Note>,
        val customCategories: List<CustomCategory>,
        val assignments: Map<Long, List<Long>>,
        val selectedCustomCategoryId: Long?,
        val builtinAssignments: Map<Long, Set<MessageCategory>>,
        // Relay Pro — the custom filter rules, in creation order.
        val filterRules: List<CustomFilterRule> = emptyList(),
        // Relay Pro — rules file only while Pro is active; on
        // Free they are kept but disabled (delete-only).
        val isPro: Boolean = false,
        // Relay Official — its summary, for the category tabs.
        val announcementSummary: RelayAnnouncementsSummary? = null,
    )

    val state: StateFlow<UiState> = combine(
        repo.observeAll(includeArchived = archivedFlag),
        settings.flow,
        debouncedQuery,
        // v1.13.0 — Triple : on packe defaultRefreshTick + appLock.state + selectedIds
        // pour rester dans la limite 5-args typée. Tous sont des inputs de
        // recomposition pure ; le packing est sound. Notes — the packed arm
        // now carries a fifth input, `observeAllNotes()` (the typed
        // `combine` stops at 5 args, so this is the last one the arm can
        // take): the merged list needs the notes on every emission.
        // Round 64 — that fifth input is itself a nested combine now:
        // notes + custom categories + their assignments + the selected
        // custom tab (see [NotesAndCategories]).
        combine(
            defaultRefreshTick,
            appLock.state,
            selectedIds,
            selectedCategoryFlow,
            combine(
                noteRepo.observeAllNotes(),
                optionalDeps.customCategoryRepo?.observeAll() ?: flowOf(emptyList()),
                optionalDeps.customCategoryRepo?.observeAllAssignments() ?: flowOf(emptyMap()),
                selectedCustomCategoryFlow,
                // Relay Pro — the filter rules pack with the
                // built-in assignments (the nested combine is at
                // the 5-arg typed limit).
                combine(
                    optionalDeps.customCategoryRepo?.observeAllBuiltinAssignments()
                        ?: flowOf(emptyMap()),
                    optionalDeps.customCategoryRepo?.observeFilterRules()
                        ?: flowOf(emptyList()),
                    ProEntitlement.state.map { it.pro },
                    // Relay Official packs here too (the nested
                    // combine still has room): its summary drives
                    // its category tab, like a note's category.
                    optionalDeps.announcementsRepo?.observeSummary()
                        ?: flowOf(null),
                ) { builtinAssigns, filterRules, isPro, announcementSummary ->
                    NotesAndCategories(
                        notes = emptyList(),
                        customCategories = emptyList(),
                        assignments = emptyMap(),
                        selectedCustomCategoryId = null,
                        builtinAssignments = builtinAssigns,
                        filterRules = filterRules,
                        isPro = isPro,
                        announcementSummary = announcementSummary,
                    )
                },
            ) { notes, cats, assigns, customSel, builtinAndRules ->
                NotesAndCategories(
                    notes,
                    cats,
                    assigns,
                    customSel,
                    builtinAndRules.builtinAssignments,
                    builtinAndRules.filterRules,
                    builtinAndRules.isPro,
                    builtinAndRules.announcementSummary,
                )
            },
        ) { _, lockState, sel, cat, notesAndCategories ->
            PackedInputs(lockState, sel, cat, notesAndCategories)
        },
        syncManager.state,
    ) { rows, s, q, packed, syncState ->
        val (lockState, sel, selected) = packed
        val notesAndCategories = packed.notesAndCategories
        val notes = notesAndCategories.notes
        val customCategories = notesAndCategories.customCategories
        val assignments = notesAndCategories.assignments
        val selectedCustom = notesAndCategories.selectedCustomCategoryId
        // Round 67 — the explicit assignments: the built-in rows plus
        // the conversation ids holding any custom row. Together they
        // decide whether the classifier still applies to a
        // conversation (see [effectiveBuiltinCategories]).
        val builtinAssignments = notesAndCategories.builtinAssignments
        val matched = filterConversations(rows, q)
        // Round 11 — category filter AFTER search, BEFORE sort: the tabs
        // are computed from `matched` (search-filtered, not yet
        // category-filtered) and the list is then sorted as before, so
        // date grouping and unread-first sort operate on the filtered
        // list unchanged. Round 12 — when the user hides categories
        // (Settings → Appearance), no filter applies and no tabs are
        // built, so the row never renders. Round 13 — the stored tab may
        // be stale (its category emptied out, or categories switched off),
        // so the list honours the *effective* selection: All when the
        // stored tab has no conversations left to show.
        // Round 36 — notes live in Personal as well as All: the
        // Personal tab exists (and a stored Personal selection
        // stays effective) while notes exist in this view, even
        // with no Personal conversation.
        // Note category/Vault — vault notes never join the main
        // list (the Vault screen lists them); the rest contribute
        // their effective category to the tabs, so a category
        // holding only notes still gets a tab and a stored
        // selection on it stays effective.
        // A dangling custom-category id (category deleted, or a
        // backup restored from another install) reads as no
        // category, so the note falls back to Personal instead of
        // vanishing from every tab.
        val knownCustomIds = customCategories.mapTo(HashSet()) { it.id }
        // Relay Pro — filter-rule routing merged into the
        // assignment maps every tab / filter / action computation
        // below reads (manual assignment wins, first matching
        // rule beats the classifier; see FilterRuleRouting). The
        // explicit maps stay untouched for the assign sheet.
        val routed = applyFilterRules(
            conversations = rows,
            builtinAssignments = builtinAssignments,
            customAssignments = assignments,
            rules = notesAndCategories.filterRules,
            knownCustomIds = knownCustomIds,
            isPro = notesAndCategories.isPro,
        )
        val listNotes = notes
            .filter { !it.inVault && it.archived == archivedFlag }
            .map { note ->
                if (note.customCategoryId != null &&
                    note.customCategoryId !in knownCustomIds
                ) {
                    note.copy(customCategoryId = null)
                } else {
                    note
                }
            }
        val hasNotes = listNotes.isNotEmpty()
        // Relay Official contributes its one assigned category to
        // the tabs exactly like a note (Personal by default, a
        // built-in or a custom category), so its tab exists even
        // when nothing else lives there. Blocked or empty: no
        // contribution (it is not in the active list); a dangling
        // custom id falls back to Personal, the note rule.
        val announcement = notesAndCategories.announcementSummary
            ?.takeIf { !archivedFlag && !it.blocked && it.hasAnnouncements }
            ?.let {
                if (it.customCategoryId != null &&
                    it.customCategoryId !in knownCustomIds
                ) {
                    it.copy(customCategoryId = null)
                } else {
                    it
                }
            }
        val noteCategories = listNotes
            .mapNotNull { noteEffectiveBuiltinCategory(it) }
            .toSet() + setOfNotNull(announcement?.effectiveBuiltinCategory)
        val noteCustomCategoryIds = listNotes
            .mapNotNull { it.customCategoryId }
            .toSet() + setOfNotNull(announcement?.customCategoryId)
        // Round 64 — the custom selection is effective only while its
        // category still exists and still holds a conversation; a stale
        // id (deleted / emptied category) falls back to All. While a
        // custom tab is effective the built-in selection is All — the
        // two selections are mutually exclusive.
        val effectiveSelectedCustom = effectiveSelectedCustomCategory(
            selectedCustom,
            customCategories,
            routed.customAssignments,
            noteCustomCategoryIds,
        )
        val effectiveSelected = if (effectiveSelectedCustom != null) {
            null
        } else {
            effectiveSelectedCategory(
                rows,
                selected,
                s.conversations.showCategories,
                hasNotes,
                routed.builtinAssignments,
                routed.explicitCustomIds,
                noteCategories,
            )
        }
        // Round 64 — the custom tabs and their per-category ids, from
        // the same pre-filter list as the built-in tabs (BEFORE the
        // category filter, so every tab's ids are present whatever is
        // selected). Hidden with the built-in tabs when categories are
        // switched off.
        // Categories overhaul — excluded chats per category, by
        // storage key in settings; split into the built-in and
        // custom maps the tab builders read.
        val excluded = s.conversations.categoryExcludedConversationIds
        val excludedBuiltins = MessageCategory.entries.associateWith { category ->
            excluded["builtin:${category.name}"].orEmpty()
        }
        val customIds = customCategoryConversationIds(matched, routed.customAssignments)
            .mapValues { (categoryId, ids) ->
                ids.filter { it !in excluded["custom:$categoryId"].orEmpty() }
            }
            .filterValues { it.isNotEmpty() }
        // The assign sheet reads the EXPLICIT assignments only, so
        // saving from it pins a manual assignment instead of
        // baking a rule outcome in.
        val explicitCustomIdsMap = customCategoryConversationIds(matched, assignments)
        val customTabsBase = if (s.conversations.showCategories) {
            buildCustomCategoryTabs(
                customCategories,
                customIds,
                matched,
                s.conversations.mutedCustomCategoryIds,
                noteCustomCategoryIds,
            )
        } else {
            emptyList()
        }
        val (visibleBuiltIn, tabsBase) = applyCategoryFilter(
            matched,
            effectiveSelected,
            s.conversations.mutedCategories,
            s.conversations.showCategories,
            hasNotes,
            routed.builtinAssignments,
            routed.explicitCustomIds,
            orderedBuiltinCategories(s.conversations.categoryOrder),
            s.conversations.builtinCategoryNames,
            noteCategories,
            s.conversations.builtinCategoryColors,
            excludedBuiltins,
        )
        // Relay Official's unread count joins its tabs (All plus
        // its one assigned category), like a normal conversation's.
        val announcementUnread = announcement?.unreadCount ?: 0
        val tabs = if (announcementUnread == 0) {
            tabsBase
        } else {
            tabsBase.map { tab ->
                if (tab.category == null ||
                    tab.category == announcement?.effectiveBuiltinCategory
                ) {
                    tab.copy(unreadCount = tab.unreadCount + announcementUnread)
                } else {
                    tab
                }
            }
        }
        val customTabs = if (announcementUnread == 0) {
            customTabsBase
        } else {
            customTabsBase.map { tab ->
                if (tab.id == announcement?.customCategoryId) {
                    tab.copy(unreadCount = tab.unreadCount + announcementUnread)
                } else {
                    tab
                }
            }
        }
        // Round 64 — a selected custom tab filters by assignment
        // instead of by the built-in classifier category.
        // Categories overhaul — then the selected category's
        // view rules (only unread / include muted) apply.
        val selectedKey = when {
            effectiveSelectedCustom != null -> "custom:$effectiveSelectedCustom"
            effectiveSelected != null -> "builtin:${effectiveSelected.name}"
            else -> null
        }
        val visible = applyCategoryViewRules(
            conversations = if (effectiveSelectedCustom != null) {
                applyCustomCategoryFilter(matched, effectiveSelectedCustom, customIds)
            } else {
                visibleBuiltIn
            },
            onlyUnread = selectedKey != null &&
                selectedKey in s.conversations.categoryOnlyUnreadKeys,
            includeMuted = selectedKey == null ||
                selectedKey !in s.conversations.categoryHideMutedKeys,
        )
        // Round 62 — the per-category ids for the sheet's actions,
        // from the same pre-filter list as the tabs (see
        // [categoryConversationIds]). Round 67 — the EFFECTIVE ids:
        // a conversation explicitly assigned elsewhere is not in its
        // classifier category's action set either.
        val categoryIds = categoryConversationIds(
            matched,
            routed.builtinAssignments,
            routed.explicitCustomIds,
        )
        val sorted = trierConversations(visible, s.conversations.sortMode)
        // Notes — the merged list: notes join when the effective
        // category is All or Personal (round 36 — notes are
        // personal, not spam/OTP/transactions; see
        // [notesVisibleInCategory]), filtered by the archived
        // flag and by the search query (title only — note CONTENT is
        // not searched in phase 1: there is no FTS table for
        // `note_messages`, and adding one is a data-layer follow-up).
        // The merged sort is the same order as the conversation sort,
        // so a note and a conversation interleave by pinned + recency.
        // Round 64 — a selected custom tab hides the notes: they are
        // not assigned to custom categories.
        val noteItems = listNotes
            .filter {
                noteVisibleInSelection(it, effectiveSelected, effectiveSelectedCustom) &&
                    noteMatchesQuery(it, q)
            }
            .map { ConversationListItem.NoteItem(it) }
        val items = trierListItems(
            sorted.map { ConversationListItem.ConversationItem(it) } + noteItems,
            s.conversations.sortMode,
        )
        // A blocked twin must not force the number onto an active row:
        // blocked rows render in their own section at the bottom, via a
        // bare `ConversationRow` with no subtitle — so they can neither
        // be confused with the active row nor show a number of their
        // own. Only conversations whose rows actually render with a
        // subtitle count toward the ambiguity.
        val nomsPartages = sorted
            .filter { !it.blocked }
            .mapNotNull { it.displayName?.takeIf { n -> n.isNotBlank() } }
            .groupingBy { it }
            .eachCount()
            .filterValues { it >= 2 }
            .keys
        // v1.13.0 — sélection effective filtrée :
        //  - PanicDecoy → purge via le collector dans `init {}` (audit SEC-4),
        //    ici on rend juste emptySet par sécurité défensive.
        //  - sinon → intersect avec les conv présentes (filtre les IDs orphelins
        //    si une conv est supprimée pendant la sélection multi).
        val effectiveSelection: Set<Long> = if (lockState is AppLockManager.LockState.PanicDecoy) {
            emptySet()
        } else {
            val present = sorted.mapTo(HashSet(sorted.size)) { it.id }
            sel.intersect(present)
        }
        // v1.14.0 — chip "Je vais bien" visible si l'user a déclenché urgence
        // < 30 min ET non-PanicDecoy. Anti-tampering : décoy masque le chip
        // pour ne pas révéler à l'agresseur qu'un déclenchement a eu lieu.
        val isPanic = lockState is AppLockManager.LockState.PanicDecoy
        val triggeredAt = s.security.emergency.lastTriggeredAt
        val showChip = !isPanic &&
            triggeredAt > 0L &&
            (System.currentTimeMillis() - triggeredAt) < I_AM_OK_WINDOW_MS
        UiState(
            isLoading = false,
            conversations = sorted,
            items = items,
            settings = s,
            isDefaultSmsApp = defaultAppManager.isDefault(),
            archived = archivedFlag,
            filtered = q.isNotBlank(),
            duplicateDisplayNames = nomsPartages,
            // Show the "Importing your SMS…" banner only during the very first sync — after that,
            // delta syncs touch a handful of rows and complete in milliseconds, no banner needed.
            isImporting = syncState is TelephonySyncManager.State.Running && syncState.isFirstRun,
            isReturnImporting = syncState is TelephonySyncManager.State.Running &&
                syncState.showProgress && !syncState.isFirstRun,
            isSyncRunning = syncState is TelephonySyncManager.State.Running,
            importedCount = (syncState as? TelephonySyncManager.State.Running)?.importedSoFar ?: 0,
            // Round 55 — the total follows the phase: MMS rows while
            // the media phase runs, SMS rows once the text loop
            // starts. Either one may be unknown (null → spinner).
            importTotalCount = (syncState as? TelephonySyncManager.State.Running)?.let {
                if (it.phase == TelephonySyncManager.ImportPhase.MMS) it.totalMms else it.totalMessages
            },
            importPhase = (syncState as? TelephonySyncManager.State.Running)?.phase
                ?: TelephonySyncManager.ImportPhase.SMS,
            isPanicDecoy = isPanic,
            showIAmOkChip = showChip,
            selectedIds = effectiveSelection,
            categoryTabs = tabs,
            categoryConversationIds = categoryIds,
            selectedCategory = effectiveSelected,
            customCategoryTabs = customTabs,
            customCategoryConversationIds = explicitCustomIdsMap,
            selectedCustomCategoryId = effectiveSelectedCustom,
            customCategories = customCategories,
            builtinAssignments = builtinAssignments,
        )
    }
        // v1.6.1 (audit QUAL-02) — `defaultAppManager.isDefault()` est un IPC Binder
        // synchrone (RoleManager.isRoleHeld + ContentProvider query) qui peut bloquer
        // ~5-15 ms sur OEM lents. `flowOn(io)` déplace tout le `combine` sur le
        // dispatcher IO ; le dernier émetteur (stateIn) bascule sur Main pour la
        // souscription côté Compose, comme attendu.
        .flowOn(io)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), UiState())

    init {
        // Feedback round 7 — fold old reaction texts into badges once the
        // first post-grant sync has landed the history in Room (see below).
        // NOTE: this lives in its own init block AFTER `state` on purpose —
        // the reparse observer combines `syncManager.state` with `state`,
        // and `viewModelScope` runs on Main.immediate, so calling it from
        // the first init block read `state` before its initializer ran
        // (null) and crashed the app on launch with an NPE in combine().
        observeSyncForReactionReparse()
    }

    /**
     * v1.28.8 (issue #17) — messages dont le TEXTE correspond à la recherche, sous les conversations.
     *
     * Hors coffre, donc aussi en session leurre, qui voit la même liste. Une requête qui échoue ne
     * rend une liste vide que pour ELLE : l'erreur est absorbée dans `flatMapLatest`, pas après,
     * sans quoi la première erreur couperait toutes les recherches suivantes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val messageHits: StateFlow<List<MessageSearchHit>> = debouncedQuery
        .flatMapLatest { q ->
            repo.observeMessageSearch(q, archivedOnly = archivedFlag)
                .catch { t ->
                    Timber.w(t, "ConversationsViewModel: recherche de messages en echec")
                    emit(emptyList())
                }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    /**
     * Round 74 — the peer profiles pushed by other Relay users,
     * keyed by canonical address ([PeerProfileStore.flow]).
     * The list resolves names and avatars from this map (see
     * [peerDisplayNames] / [peerAvatarUris]): a null store
     * (tests) reads as empty.
     */
    val peerProfiles: StateFlow<Map<String, PeerProfileStore.Record>> =
        (optionalDeps.peerProfileStore?.flow ?: flowOf(emptyMap()))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Round 74 — the pushed display name per 1:1 conversation
     * (conversation id → pushed name), for rows whose peer is
     * NOT a contact: the contact name (the row's `displayName`,
     * resolved by the mirror) always wins — this map only
     * fills rows with no contact name, so a pushed name never
     * overrides a contact name. A pushed name with no record
     * leaves no entry (the row falls back to the number, as
     * before).
     */
    private val oneToOnePeerDisplayNames: StateFlow<Map<Long, String>> =
        combine(state, peerProfiles) { ui, profiles ->
            ui.conversations
                .filter {
                    val nameMayWin = it.displayName == null ||
                        !ui.settings.conversations.useAddressBookPhotos
                    !it.isGroup && nameMayWin
                }
                .mapNotNull { conv ->
                    val canonical = conv.firstAddress?.raw?.canonicalPhone() ?: return@mapNotNull null
                    profiles[canonical]?.displayName?.takeIf { it.isNotBlank() }
                        ?.let { conv.id to it }
                }.toMap()
        }.distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * The recomposed title per group conversation (conversation
     * id → joined member names), for groups where at least one
     * member pushed a Relay name: the stored `displayName` is
     * joined from contact names only, so with address-book
     * photos OFF the group photos switched to the Relay
     * avatars while the title kept the contact name (Kristin,
     * 2026-12-10). Each member resolves through
     * [PeerProfileResolver.resolveGroupTitle] — toggle OFF a
     * Relay member shows their pushed name, a member with no
     * pushed profile keeps their contact name. A custom group
     * name keeps the title (no entry), and an entry is emitted
     * only when the recomposed title differs from the stored
     * one. Same shape as [groupMemberPhotos]: keys projection,
     * tick, LRU-cached lookups on IO.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val groupDisplayNames: StateFlow<Map<Long, String>> =
        combine(state, contactPhotoTick, peerProfiles) { ui, tick, profiles ->
            Triple(tick, ui, profiles)
        }
            .map { (tick, ui, profiles) ->
                Triple(
                    tick,
                    ui.conversations
                        .filter { it.isGroup && it.customName.isNullOrBlank() }
                        .map {
                            Triple(
                                it.id,
                                it.addresses.map { addr -> addr.raw },
                                it.displayName,
                            )
                        },
                    profiles to ui.settings.conversations.useAddressBookPhotos,
                )
            }
            .distinctUntilChanged()
            .mapLatest { (_, keys, profileState) ->
                val (profiles, useAddressBookPhotos) = profileState
                withContext(io) {
                    PeerProfileResolver.resolveGroupTitles(
                        useAddressBookPhotos = useAddressBookPhotos,
                        groups = keys.map { (id, phones, storedTitle) ->
                            PeerProfileResolver.GroupTitleInput(
                                key = id,
                                addresses = phones,
                                storedTitle = storedTitle,
                            )
                        },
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

    /**
     * The display-name override per conversation row: the 1:1
     * pushed name ([oneToOnePeerDisplayNames]) and the
     * recomposed group title ([groupDisplayNames]) in one map,
     * so the screen applies both the same way.
     */
    val peerDisplayNames: StateFlow<Map<Long, String>> =
        combine(oneToOnePeerDisplayNames, groupDisplayNames) { oneToOne, groups ->
            oneToOne + groups
        }.distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Round 74 — the pushed avatar thumbnail per 1:1
     * conversation (conversation id → `file://` URI of the
     * stored thumbnail), for rows with no contact photo and no
     * custom avatar: the contact photo (see [contactPhotos])
     * always wins — the screen applies this map only where
     * [contactPhotos] has no entry, so a pushed avatar never
     * overrides a contact photo. A record with no hash, or a
     * missing thumbnail file, leaves no entry.
     */
    val peerAvatarUris: StateFlow<Map<Long, String>> =
        combine(
            state,
            peerProfiles,
            optionalDeps.peerProfileStore?.avatarVersion ?: flowOf(0L),
        ) { ui, profiles, _ ->
            ui.conversations
                .filter { !it.isGroup }
                .mapNotNull { conv ->
                    val canonical = conv.firstAddress?.raw?.canonicalPhone() ?: return@mapNotNull null
                    val record = profiles[canonical] ?: return@mapNotNull null
                    if (record.avatarHashHex == null) return@mapNotNull null
                    val file = optionalDeps.peerProfileStore
                        ?.displayAvatarFile(canonical, record.avatarHashHex)
                    file?.let { conv.id to android.net.Uri.fromFile(it).toString() }
                }.toMap()
        }.distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Contact photos for the list, keyed by conversation id.
     *
     * Root cause of the missing avatars: nothing ever resolved them. The list only ever
     * carried `Conversation.avatarUri` — the custom avatar a user picks per conversation —
     * whose KDoc promises a native-contact fallback that no code implemented: the mirror
     * resolves only the display name from `ContactsReader.lookupByPhone` and drops the
     * photo URI it already fetches (`PHOTO_THUMBNAIL_URI`). Every row therefore fell back
     * to initials. Resolved here, on IO, through the cached `ContactRepository` lookup; a
     * current photo wins over a stored 1:1 custom avatar, groups are skipped (no single contact to show — their
     * member photos come from [groupMemberPhotos]), and a denied `READ_CONTACTS` just
     * yields no photos — initials stay the fallback.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val contactPhotos: StateFlow<Map<Long, String>> =
        combine(state, contactPhotoTick) { ui, tick -> tick to ui.conversations }
            // Feedback round 6 — project the list to its photo-relevant keys
            // BEFORE the lookup: the full lookup used to re-run on every
            // `state` emission (new message, read change, sync tick), even
            // though its result only depends on (conversation id, first
            // address, custom avatar) + the tick. `distinctUntilChanged` on
            // the (tick, keys) pair drops those emissions, so the lookup +
            // map rebuild only run when a conversation appears, an address
            // or custom avatar changes, or the tick bumps (permission
            // granted, resume). The tick rides along in the pair on
            // purpose: the old shape discarded it in the combine lambda,
            // so `distinctUntilChanged` on the keys alone swallowed the
            // bump and the re-trigger never actually re-ran. The lookups
            // themselves are LRU-cached in `ContactsReader`, and the cache
            // IS invalidated in-process on a provider change (the
            // ContentObserver in `MainApplication`, and the photo write) —
            // so a tick-triggered re-run can return a new photo, which is
            // the whole point of the bump.
            .map { (tick, conversations) ->
                tick to conversations
                    .filter { !it.isGroup }
                    .map { it.id to it.firstAddress?.raw }
            }
            .distinctUntilChanged()
            .mapLatest { (_, keys) ->
                withContext(io) {
                    keys
                        .mapNotNull { (id, phone) ->
                            val raw = phone ?: return@mapNotNull null
                            runCatching { contacts.lookupByPhone(raw)?.photoUri }
                                .getOrNull()?.let { id to it }
                        }
                        .toMap()
                }
            }
            // Identical maps are dropped here so a key change that resolves
            // to the same photos (new conversation with no photo, address
            // change to an unknown number) does not re-compose the list.
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Contact photos of the first two members of each group conversation, keyed by
     * conversation id — the two overlapping minis of the group avatar. [contactPhotos]
     * deliberately skips groups (no single contact to show), so group rows showed
     * initials even when the members had photos; this flow fills that gap. A group
     * with a custom avatar ([Conversation.avatarUri]) is skipped — the custom photo
     * wins in the row. An entry is emitted only when at least one of the two members
     * has a photo; a member without one leaves a null slot, so the minis keep their
     * address order. Same shape as [contactPhotos]: the keys projection, the tick
     * (so [refreshContactPhotos] re-runs it) and the LRU-cached lookups, so a photo
     * edited on the phone or set from a linked device shows up on resume.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val groupMemberPhotos: StateFlow<Map<Long, List<String?>>> =
        combine(
            state,
            contactPhotoTick,
            peerProfiles,
            optionalDeps.peerProfileStore?.avatarVersion ?: flowOf(0L),
        ) { ui, tick, profiles, _ ->
            Triple(tick, ui, profiles)
        }
            .map { (tick, ui, profiles) ->
                Triple(
                    tick,
                    ui.conversations
                        .filter { it.isGroup }
                        .map { it.id to it.addresses.take(2).map { addr -> addr.raw } },
                    profiles to ui.settings.conversations.useAddressBookPhotos,
                )
            }
            .distinctUntilChanged()
            .mapLatest { (_, keys, profileState) ->
                val (profiles, useAddressBookPhotos) = profileState
                withContext(io) {
                    keys
                        .mapNotNull { (id, phones) ->
                            val photos = phones.map { raw ->
                                val contactPhoto = runCatching {
                                    contacts.lookupByPhone(raw)?.photoUri
                                }.getOrNull()?.takeIf { it.isNotBlank() }
                                val canonical = raw.canonicalPhone()
                                val record = profiles[canonical]
                                val peerPhoto = record?.avatarHashHex?.let { hash ->
                                    optionalDeps.peerProfileStore
                                        ?.displayAvatarFile(canonical, hash)
                                        ?.let { android.net.Uri.fromFile(it).toString() }
                                }
                                if (useAddressBookPhotos) {
                                    contactPhoto ?: peerPhoto
                                } else {
                                    // Toggle OFF: Relay only, never
                                    // the contact photo fallback.
                                    peerPhoto
                                }
                            }
                            if (photos.any { it != null }) id to photos else null
                        }
                        .toMap()
                }
            }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /** Forces a re-evaluation of [DefaultSmsAppManager.isDefault]. Call from ON_RESUME / role result. */
    fun refreshDefaultStatus() {
        defaultRefreshTick.update { it + 1 }
    }

    /**
     * Re-resolves [contactPhotos]. Call from ON_RESUME, like
     * `ThreadViewModel.refreshContactPhoto`: a contact photo changed while the list was
     * away — edited on the phone, or set from a linked device — otherwise stays stale
     * until the process restarts, because no conversation row changes and the keys
     * projection would drop the re-emission. The tick is carried through that projection
     * so the bump re-runs the lookup even when the keys are unchanged.
     */
    fun refreshContactPhotos() {
        contactPhotoTick.update { it + 1 }
        // No peer ping from the list (2026-12-12): list resume
        // used to re-ask EVERY encrypted 1:1 peer for its
        // profile (and announce ours to recent peers), so merely
        // opening Relay / browsing other threads sent automatic
        // SMS to peers whose Relay was off or not the default
        // app, where they surfaced as raw fragments. Profile
        // self-heal now fires only from the peer's own thread
        // being opened/visible (E2eProbeManager.onThreadOpened /
        // onThreadVisible), like presence.
    }

    /**
     * v1.6.1 (audit QUAL-03) — facade pour la screen, qui n'a plus à tenir une référence
     * directe à [DefaultSmsAppManager] (couche data). Retourne l'`Intent` à lancer pour
     * que l'utilisateur choisisse Relay comme app SMS par défaut, ou `null` si l'OS
     * n'expose pas cette demande (Android < 7 — hors target ici puisque minSdk=26).
     */
    fun buildChangeDefaultIntent(): android.content.Intent? =
        defaultAppManager.buildChangeDefaultIntent()

    /**
     * Triggered by the host screen when SMS permissions are freshly granted, so the sync manager
     * picks up rows it couldn't read before. The manager itself debounces concurrent calls.
     *
     * Client mode — no telephony sync on a linked device: its messages
     * arrive from the hub. The contact-photo refresh below still runs
     * (photos still resolve locally).
     */
    fun requestSyncNow() {
        if (state.value.settings.mode != DeviceMode.CLIENT) {
            syncManager.requestSync(reason = "permission granted")
        }
        // Re-resolve contact photos: the caller just got READ_CONTACTS (or came back from
        // the role dialog), so lookups that previously failed may now succeed.
        contactPhotoTick.update { it + 1 }
    }

    /**
     * Feedback round 7 — retroactive reaction reparse.
     *
     * Old reaction texts (`Reacted ❤️ to «…»`, iOS tapbacks, French readable
     * forms) that arrived before this build — or before Relay became the
     * default app — sit in Room as plain text bubbles. Once the history is in
     * Room, [ConversationMirror.reparseStoredReactions] folds them onto their
     * target messages; the versioned DataStore gate
     * `AdvancedSettings.reactionReparseVersion` makes each version run
     * exactly once (v2 re-runs on installs that already ran v1, to fold our
     * own outgoing tapbacks too).
     *
     * Trigger — a sync completion observed while default:
     *   - fresh install: the first sync after the role grant is the big
     *     first-run import; its `Running → Idle` transition fires this (the
     *     `sawRunning` arm). The cursor is > 0 by then, so the history is
     *     actually in Room.
     *   - existing install (already default, cursor > 0): no first-run sync
     *     will ever come, so the cursor arm fires on the first `Idle`
     *     emission — the history is already there, no sync to wait for.
     *   - not default yet: nothing runs; the next `requestSyncNow()` after
     *     the grant produces the `Running → Idle` transition.
     *
     * The `combine` with [state] re-evaluates on either side: a sync that
     * completes before [UiState.isDefaultSmsApp] flips to `true` is still
     * caught when the UiState emission lands.
     *
     * The version is set only on success — a failed run (DB error) retries on
     * the next sync completion instead of losing the reactions silently.
     */
    private fun observeSyncForReactionReparse() {
        viewModelScope.launch {
            var sawRunning = false
            combine(syncManager.state, state) { syncState, ui ->
                syncState to ui.isDefaultSmsApp
            }.collect { (syncState, isDefault) ->
                if (syncState is TelephonySyncManager.State.Running) {
                    sawRunning = true
                    return@collect
                }
                if (reactionReparseStarted || !isDefault) return@collect
                val advanced = settings.state.value.advanced
                if (advanced.reactionReparseVersion >= AdvancedSettings.REACTION_REPARSE_CURRENT_VERSION) {
                    return@collect
                }
                if (!sawRunning && advanced.lastSyncedSmsId == 0L) return@collect
                reactionReparseStarted = true
                try {
                    val result = mirror.reparseStoredReactions()
                    Timber.i("ConversationsViewModel: reaction reparse done: %s", result)
                    settings.update { s ->
                        s.copy(
                            advanced = s.advanced.copy(
                                reactionReparseVersion = AdvancedSettings.REACTION_REPARSE_CURRENT_VERSION,
                            ),
                        )
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Timber.w(t, "ConversationsViewModel: reaction reparse failed — will retry")
                    reactionReparseStarted = false
                }
            }
        }
    }

    /**
     * v1.8.0 — action utilisateur "Tout marquer comme lu" depuis le menu
     * overflow de la liste. Marque tous les messages INCOMING `read=0`
     * comme lus EN MASSE puis recalcule les `conversations.unread_count`
     * pour repasser tous les badges à 0. Très utile quand l'utilisateur a
     * lu ses messages dans une autre app SMS sans ouvrir Relay : sans
     * cette action, les badges restent indéfiniment car Relay ne re-lit
     * pas le flag `READ` système pour les messages déjà mirror-és.
     *
     * Le dialog de confirmation est géré côté UI ([ConversationsScreen]).
     */
    fun markAllAsRead() {
        // Audit H4 (v1.14.8) — Délégué au [ConversationRepository.markAllRead] qui encapsule
        // les 3 étapes (Room markAllIncomingAsRead + recomputeAllUnreadCounts + propagation
        // content://sms+mms). Le VM ne touche plus aux DAOs ni au TelephonyReader directement.
        viewModelScope.launch { repo.markAllRead() }
    }

    fun setQuery(q: String) { searchInput = q }
    fun clearQuery() { searchInput = "" }

    /** Persists the picked sort mode — observed by the conversations Flow which re-sorts. */
    fun setSortMode(mode: SortMode) = viewModelScope.launch {
        settings.update { it.copy(conversations = it.conversations.copy(sortMode = mode)) }
    }

    /**
     * Round 11 — picks a category tab. Tapping the selected pill again,
     * or All (`null`), clears the filter back to the full list.
     * Round 13 — the choice is persisted (by enum name) so the list
     * reopens on it instead of defaulting to All. The write runs after
     * the in-memory flow already moved, and it is best-effort: a failed
     * write never blocks tab switching.
     */
    fun selectCategory(category: MessageCategory?) {
        selectedCategoryFlow.update { current ->
            if (current == category || category == null) null else category
        }
        // Round 64 — the two selections are mutually exclusive: picking
        // a built-in tab clears the custom one.
        selectedCustomCategoryFlow.value = null
        val next = selectedCategoryFlow.value
        // Round 13 fix — persisted on the application scope, not
        // `viewModelScope`: the ViewModel is cleared when the screen/app
        // closes, and a `viewModelScope` write could be cancelled before
        // the DataStore flush landed, losing the choice on reopen.
        appScope.launch {
            runCatching {
                settings.update {
                    it.copy(
                        conversations = it.conversations.copy(
                            selectedCategory = next,
                            selectedCustomCategoryId = null,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Round 64 — the custom-category selection + assignment actions
     * (picking a tab, muting, assigning, creating-and-assigning, the
     * paid-gate predicate) live in [customCategorySelection]
     * ([CustomCategorySelectionHandler]).
     */

    /**
     * Round 11 — mutes / unmutes a category's notifications, from the tab
     * long-press or the matching Settings toggle: both flip the same
     * `conversations.mutedCategories` entry.
     */
    fun toggleCategoryMute(category: MessageCategory) = viewModelScope.launch {
        settings.update {
            val muted = if (category in it.conversations.mutedCategories) {
                it.conversations.mutedCategories - category
            } else {
                it.conversations.mutedCategories + category
            }
            it.copy(conversations = it.conversations.copy(mutedCategories = muted))
        }
    }

    /**
     * Round 62 — the category sheet's actions live in
     * [CategoryActionsHandler] (Mark all as read, Delete all messages,
     * Auto-delete 24h) so this ViewModel stays under Detekt's
     * TooManyFunctions threshold. The handler launches on
     * [viewModelScope].
     *
     * Item 8 — the ids resolve AUTHORITATIVELY at call time (see
     * [resolveBuiltinCategoryConversationIds]), NOT from [state]:
     * the old `state.value` read assumed the list screen's
     * `WhileSubscribed` combine had emitted, and a delete tapped
     * before it did silently no-op'd with an empty id list — with
     * only a log line to show for it. Every delete outcome is
     * reported as an [Event] so the screen shows a snackbar instead
     * of nothing.
     */
    val categoryActions = CategoryActionsHandler(
        repo = repo,
        settings = settings,
        scope = viewModelScope,
        categoryConversationIds = { category ->
            resolveBuiltinCategoryConversationIds(repo, optionalDeps.customCategoryRepo, archivedFlag, category)
        },
        onDeleteAllOutcome = { outcome -> _events.trySend(deleteAllEvent(outcome)) },
    )

    /**
     * Round 64 — the custom-category selection + assignment actions
     * live in [CustomCategorySelectionHandler] (Detekt
     * TooManyFunctions: this ViewModel sits at the threshold). The
     * handler mutates the two selection flows; the state combine
     * reads them here.
     */
    val customCategorySelection = CustomCategorySelectionHandler(
        repo = optionalDeps.customCategoryRepo,
        settings = settings,
        scope = viewModelScope,
        appScope = appScope,
        selectedCategoryFlow = selectedCategoryFlow,
        selectedCustomCategoryFlow = selectedCustomCategoryFlow,
    )

    /**
     * Round 64 — the custom-category sheet's actions live in
     * [CustomCategoryActionsHandler] (Mark all as read, Delete all
     * messages, Auto-delete 24h) for the same reason as
     * [categoryActions]: this ViewModel stays under Detekt's
     * TooManyFunctions threshold. The handler launches on
     * [viewModelScope].
     *
     * Item 8 — the ids resolve AUTHORITATIVELY at call time (see
     * [resolveCustomCategoryConversationIds]), NOT from [state], for
     * the same reason as [categoryActions]; outcomes become [Event]s
     * the same way.
     */
    val customCategoryActions = CustomCategoryActionsHandler(
        repo = repo,
        settings = settings,
        scope = viewModelScope,
        customCategoryConversationIds = { categoryId ->
            resolveCustomCategoryConversationIds(
                optionalDeps.customCategoryRepo,
                categoryId,
                repo,
                archivedFlag,
            )
        },
        onDeleteAllOutcome = { outcome -> _events.trySend(deleteAllEvent(outcome)) },
    )

    /**
     * Contacts-permission fix — persists the contacts-banner
     * dismissal: the user asked not to be nagged, so the banner
     * stays gone across launches. Written on the application scope,
     * like [selectCategory]: a `viewModelScope` write could be
     * cancelled before the DataStore flush landed. Once dismissed
     * the banner never comes back — a later grant hides it by the
     * permission check instead.
     */
    /** Onboarding: persist one-shot permission/setup flags (never re-ask after denial). */
    fun markOnboardingCoreSmsAsked() = updateAdvanced { it.copy(onboardingCoreSmsAsked = true) }

    fun markNotificationsPermissionAsked() =
        updateAdvanced { it.copy(notificationsPermissionAsked = true) }

    fun markOnboardingImportStarted() =
        updateAdvanced { it.copy(onboardingImportStarted = true) }

    fun completeOnboardingSetup() =
        updateAdvanced { it.copy(onboardingSetupCompleted = true) }

    /** Onboarding step 1 back arrow: show the intro again. */
    fun returnToOnboardingIntro() =
        updateAdvanced { it.copy(splashShown = false) }

    private fun updateAdvanced(
        transform: (com.relay.sms.domain.settings.AdvancedSettings) ->
        com.relay.sms.domain.settings.AdvancedSettings,
    ) {
        appScope.launch {
            runCatching {
                settings.update { it.copy(advanced = transform(it.advanced)) }
            }
        }
    }

    fun dismissContactsPermissionBanner() {
        appScope.launch {
            runCatching {
                settings.update {
                    it.copy(
                        conversations = it.conversations.copy(contactsBannerDismissed = true),
                    )
                }
            }
        }
    }

    /**
     * v1.26.1 (audit H18) — état leurre dérivé DIRECTEMENT du verrou, hors du flux agrégé.
     *
     * Porté par `UiState`, il valait `false` pendant toute la fenêtre de repli : le `combine`
     * amont agrège Room, DataStore et l'état de synchronisation en `flowOn(io)`, donc sa première
     * émission coûte une requête chiffrée et un appel Binder. Et avec `WhileSubscribed(5 s)`, la
     * valeur EN CACHE — calculée avant le verrouillage, donc avec `isPanicDecoy = false` — était
     * resservie au dépilement de l'écran de verrouillage. Résultat : en session leurre, l'icône
     * du Coffre s'affichait le temps que le flux redémarre, alors que tout le mode leurre
     * s'emploie à nier son EXISTENCE.
     *
     * Ici la source est `appLock.state`, déjà chaude et autoritaire, avec un repli `Locked` —
     * donc jamais « session normale » par défaut.
     */
    val isPanicDecoy: StateFlow<Boolean> = appLock.state
        .map { it is AppLockManager.LockState.PanicDecoy }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * v1.28.9 (septième note d'Andrew, point 5) — une conversation conservée se dit. La liste
     * n'affiche pas le coffre, mais un état illisible ou une suppression locale qui échoue laissent
     * aussi la ligne en place : sans message, le geste semblait simplement ignoré.
     */
    fun delete(id: Long) = viewModelScope.launch {
        val copieSysteme = when (toggle.delete(id)) {
            com.relay.sms.domain.repository.ConversationDeleteResult.DELETED -> return@launch
            com.relay.sms.domain.repository.ConversationDeleteResult.KEPT_SYSTEM_COPY -> true
            com.relay.sms.domain.repository.ConversationDeleteResult.KEPT_LOCAL_FAILURE -> false
        }
        _events.trySend(Event.DeleteKept(copieSysteme))
    }

    /**
     * v1.26.1 (audit F1) — épingler / archiver / mettre en sourdine.
     *
     * `setPinned`, `setArchived` et `setMuted` existaient sur les quatre couches — DAO,
     * repository, interface, use case — avec **zéro appelant**. L'interface, elle, montrait déjà
     * les conséquences : le tri « Épinglés d'abord » du menu 3-points était donc rigoureusement
     * identique au tri par date, la sous-page « Archivés » était structurellement toujours vide,
     * et les deux badges de [ConversationRow] ne pouvaient jamais s'allumer. Les six libellés
     * étaient déjà traduits FR et EN, référencés par personne. Il ne manquait que le geste.
     */
    /** v1.28.3 — nommer un groupe depuis l'appui long ; la normalisation est dans le use case. */
    fun rename(conversation: Conversation, raw: String?) = viewModelScope.launch {
        toggle.rename(conversation.id, raw)
    }

    fun togglePinned(conversation: Conversation) = viewModelScope.launch {
        toggle.setPinned(conversation.id, !conversation.pinned)
    }

    fun toggleArchived(conversation: Conversation) = viewModelScope.launch {
        toggle.setArchived(conversation.id, !conversation.archived)
    }

    /**
     * Notes — toggles a note's pinned state (same one-liner shape as
     * [togglePinned], straight to the note repository: notes have no
     * mirror, no sync, no conversation-state use case).
     */
    fun toggleNotePinned(note: Note) = viewModelScope.launch {
        noteRepo.setPinned(note.id, !note.pinned)
    }

    /** Notes — toggles a note's archived state (see [toggleNotePinned]). */
    fun toggleNoteArchived(note: Note) = viewModelScope.launch {
        noteRepo.setArchived(note.id, !note.archived)
    }

    /** Notes — moves a note into / out of the Vault. */
    fun toggleNoteVault(note: Note) = viewModelScope.launch {
        noteRepo.setInVault(note.id, !note.inVault)
    }

    /**
     * Notes — moves a note to a built-in OR custom category (both
     * null = Personal). Assigning is organizing: Pro (Kristin
     * 2026-12-14); the row prompts instead on Free, and this is
     * the backstop so no path assigns for free.
     */
    fun setNoteCategory(
        note: Note,
        category: MessageCategory?,
        customCategoryId: Long?,
    ) = viewModelScope.launch {
        if (!ProEntitlement.isPro) return@launch
        noteRepo.setCategory(note.id, category, customCategoryId)
    }

    /**
     * Notes — deletes a note: the repository cascades the rows and
     * deletes the attachment files. The list re-emits without it.
     */
    fun deleteNote(noteId: Long) = viewModelScope.launch {
        noteRepo.deleteNote(noteId)
    }

    fun toggleMuted(conversation: Conversation) = viewModelScope.launch {
        toggle.setMuted(conversation.id, !conversation.muted)
    }

    /**
     * Long-press "Mark unread / Mark read" (desktop parity): a
     * read conversation (0 unread) becomes unread, an unread one
     * becomes read. Client mode: both marks write back to the
     * hub (`mark_unread` / `mark_read` frames).
     */
    fun toggleUnread(conversation: Conversation) = viewModelScope.launch {
        toggle.setUnread(conversation.id, conversation.unreadCount == 0)
    }

    /**
     * v1.25.3 — débloque toutes les adresses d'une conversation. Le geste réparateur du blocage :
     * la conversation quitte la section « Bloqués » et retrouve sa place, sans qu'aucune donnée
     * n'ait été touchée entre-temps. Chaque adresse est isolée pour qu'un échec sur l'une
     * n'empêche pas les autres.
     */
    fun unblock(conversation: Conversation) = viewModelScope.launch {
        // Client mode C3 — unblock via the hub (one `set_blocked`
        // frame); the per-address telephony block list is hub-only.
        if (state.value.settings.mode == DeviceMode.CLIENT) {
            when (val res = toggle.setBlocked(conversation.id, false)) {
                is Outcome.Success -> Unit
                is Outcome.Failure -> {
                    Timber.w("unblock: client unblock failed: %s", res.error)
                    _events.trySend(Event.BlockFailed)
                }
            }
            return@launch
        }
        if (conversation.groupBlockedAt != null) {
            mirror.clearGroupBlocked(conversation.id)
            return@launch
        }
        for (addr in conversation.addresses) {
            // Round 64 — the [UnblockNumberUseCase] wrapper is gone
            // (see the constructor): the repo call is direct.
            runCatching { optionalDeps.blockedRepo?.unblock(addr.raw) }
                .onFailure { Timber.w(it, "unblock: unblock threw for one address") }
        }
    }

    /**
     * Blocks **every recipient** of a conversation.
     *
     * v1.25.4 — la description d'origine (« puis supprime la conversation, ici comme dans le
     * fournisseur système ») ne vaut plus : la suppression a été retirée en v1.25.3 après qu'elle
     * a réellement détruit des conversations. La conversation reste, marquée `Conversation.blocked`
     * et regroupée en fin de liste ; l'effacement est un geste distinct, explicite et confirmé.
     *
     * Each address is sent individually to the blocked-number repo
     * (round 64: the [BlockNumberUseCase] wrapper was inlined — the
     * call is `optionalDeps.blockedRepo.block` now) so a group-MMS with one already-
     * blocked party still adds the others without partial-failure noise. Idempotent.
     *
     * v1.25.3 (audit H16) — la conversation était supprimée même quand **aucun** blocage n'avait
     * abouti : le `runCatching` n'attrapait que les exceptions, et le repo signale
     * ses échecs par un `Outcome.Failure`, pas en jetant. L'utilisateur perdait donc son
     * historique en croyant avoir bloqué un numéro qui ne l'était pas. On ne supprime plus
     * qu'après au moins un blocage réellement réussi, et l'échec total est remonté à l'écran.
     */
    fun block(conversation: Conversation) = viewModelScope.launch {
        // Client mode C3 — block via the hub (one `set_blocked`
        // frame); the per-address telephony block list is hub-only.
        if (state.value.settings.mode == DeviceMode.CLIENT) {
            when (val res = toggle.setBlocked(conversation.id, true)) {
                is Outcome.Success -> Unit
                is Outcome.Failure -> {
                    Timber.w("block: client block failed: %s", res.error)
                    _events.trySend(Event.BlockFailed)
                }
            }
            return@launch
        }
        val blocked = conversation.addresses.count { addr ->
            // Round 64 — the [BlockNumberUseCase] wrapper is gone
            // (see the constructor): the repo call is direct. A null
            // repo (tests) counts as a failure, like a refused block.
            runCatching { optionalDeps.blockedRepo?.block(addr.raw, conversation.displayName) }
                .onFailure { Timber.w(it, "block: block threw for one address") }
                .getOrNull() is Outcome.Success
        }
        // v1.25.3 — bloquer ne SUPPRIME plus la conversation. Le `delete()` datait de la v1.2.5,
        // quand un blocage laissait le fil visible ; il effaçait les messages de Room ET du
        // fournisseur système, sans que la confirmation le dise. La conversation reste désormais
        // en place, signalée comme bloquée dans la liste ([Conversation.blocked]), et l'utilisateur
        // la retrouve intacte au déblocage.
        when {
            blocked == conversation.addresses.size -> Unit
            blocked > 0 -> _events.trySend(
                Event.BlockPartial(blocked = blocked, total = conversation.addresses.size),
            )
            else -> _events.trySend(Event.BlockFailed)
        }
    }

    /**
     * v1.11.0 — déplace la conversation dans le coffre depuis la liste
     * principale. Délègue à [ToggleConversationStateUseCase.requestMoveToVault]
     * qui check `AppLockState` (refuse PanicDecoy + Locked). Émet un [Event] de
     * résultat pour que l'UI affiche le snackbar de confirmation ou d'erreur.
     *
     * v1.27.2 (audit externe 2026-08-04 #3) — le déplacement n'arme PLUS la
     * session coffre : l'ouverture du Coffre repasse par son second facteur.
     */
    fun moveConversationToVault(conversationId: Long) = viewModelScope.launch {
        val outcome = toggle.requestMoveToVault(conversationId, intoVault = true)
        _events.trySend(
            when (outcome) {
                is Outcome.Success -> Event.MovedToVault(count = 1)
                is Outcome.Failure -> Event.MoveToVaultFailed(count = 1)
            },
        )
    }

    /**
     * v1.13.0 — entre en mode sélection multiple sur un long-press d'item, OU
     * toggle l'appartenance d'un item dans la sélection si on est déjà en mode
     * sélection. Pas d'effet si `id` n'existe plus (la sélection effective est
     * filtrée dans le `combine` à chaque émission).
     */
    fun toggleSelection(id: Long) {
        selectedIds.update { current ->
            if (current.contains(id)) current - id else current + id
        }
    }

    /**
     * v1.13.0 — sort du mode sélection (TopAppBar `navigationIcon = X`,
     * `onBack`, sortie vers `VaultScreen`, etc.). Idempotent.
     */
    fun clearSelection() {
        selectedIds.update { emptySet() }
    }

    /**
     * v1.13.0 — action "Déplacer les N conv sélectionnées vers le coffre".
     * Boucle séquentielle (pas batch transactionnel — Room WAL absorbe et la
     * défense PanicDecoy est ré-évaluée à chaque appel). Émet un seul
     * [Event.MovedToVault] avec le count effectif (`success`) ; si TOUTES les
     * conv échouent (e.g. décoy actif), émet `MoveToVaultFailed`. Mixed
     * outcome rare en pratique mais traité défensivement.
     */
    fun bulkMoveSelectedToVault() = viewModelScope.launch {
        val ids = selectedIds.value.toList()
        if (ids.isEmpty()) return@launch
        // v1.14.8 R8 — Wrap atomique Room transaction. Avant : boucle itérative N appels →
        // process-kill au milieu = état partiel non-récupérable. Maintenant : succès complet
        // ou rollback complet. Cf. [ConversationRepository.bulkMoveToVault].
        val outcome = toggle.requestBulkMoveToVault(ids = ids, intoVault = true)
        // Vide la sélection avant d'émettre — l'UI revient au mode normal pendant
        // que le snackbar s'affiche, plus naturel qu'un retour en mode sélection
        // avec 0 sélectionné (les IDs ont été filtrés par `effectiveSelection`).
        clearSelection()
        _events.trySend(
            when (outcome) {
                is Outcome.Success<Int> -> {
                    if (outcome.value > 0) {
                        Event.MovedToVault(count = outcome.value)
                    } else {
                        Event.MoveToVaultFailed(count = ids.size)
                    }
                }
                is Outcome.Failure -> Event.MoveToVaultFailed(count = ids.size)
            },
        )
    }

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    /**
     * v1.14.0 — Trigger "Je vais bien" : reset cooldown urgence + (optionnel)
     * SMS aux contacts safety. Délègue à [com.relay.sms.domain.usecase.IAmOkUseCase].
     * Émet un [Event] selon outcome. Idempotent : si pas de trigger récent,
     * NothingToReset → pas d'event.
     */
    fun triggerIAmOk() = viewModelScope.launch {
        val result = iAmOk()
        val event = when (result) {
            is com.relay.sms.domain.usecase.IAmOkUseCase.Result.ResetAndSmsSent ->
                Event.IAmOkDoneWithSms(sent = result.sent, failed = result.failed)
            is com.relay.sms.domain.usecase.IAmOkUseCase.Result.ResetWithoutSms ->
                Event.IAmOkDoneNoSms
            is com.relay.sms.domain.usecase.IAmOkUseCase.Result.NothingToReset -> null
            is com.relay.sms.domain.usecase.IAmOkUseCase.Result.PanicSuppressed -> null
        }
        if (event != null) _events.trySend(event)
    }

    /**
     * v1.13.0 — le count permet à l'UI d'afficher le bon snackbar
     * ("N déplacées" au pluriel) sans dupliquer les events. count = 1 pour
     * un mouvement single (long-press → menu), count = N pour la sélection
     * multiple.
     */
    sealed interface Event {
        data class MovedToVault(val count: Int) : Event
        data class MoveToVaultFailed(val count: Int) : Event

        /**
         * v1.28.9 — les échecs qui s'affichent en rouge, sous UNE seule branche de l'écran : sa
         * complexité est au seuil de detekt. Le texte de chacun est choisi hors de l'écran, à partir
         * de chaînes résolues à la composition (audit H16).
         */
        sealed interface Erreur : Event

        /** v1.25.3 (audit H16) — aucun numéro n'a pu être bloqué ; la conversation est conservée. */
        data object BlockFailed : Erreur

        /** v1.25.3 (audit SEC3) — blocage partiel ; la conversation est conservée volontairement. */
        data class BlockPartial(val blocked: Int, val total: Int) : Event

        /**
         * v1.28.9 (septième note d'Andrew, point 5) — la suppression n'a pas eu lieu. [copieSysteme] :
         * la copie d'une conversation du coffre résiste dans la messagerie du téléphone ; sinon, un
         * élément local n'a pas pu être supprimé ou l'état de la conversation n'a pas pu être lu.
         */
        data class DeleteKept(val copieSysteme: Boolean) : Erreur

        /** v1.14.0 — Reset cooldown + SMS "Je vais bien" envoyé. */
        data class IAmOkDoneWithSms(val sent: Int, val failed: Int) : Event

        /** v1.14.0 — Reset cooldown effectué, pas de SMS (opt-in OFF). */
        data object IAmOkDoneNoSms : Event

        /**
         * Item 8 — the category "Delete all messages" outcomes, one
         * snackbar each: the old path only logged, so an empty-ids
         * silent no-op looked exactly like a success (or a failure)
         * to the user. [CategoryDeleteAllDeleted.count] is the
         * number of messages actually erased (see
         * [ConversationRepository.deleteAllMessagesInConversations]).
         * The three share the [CategoryDeleteAll] parent so the
         * screen's event collector covers them in ONE branch:
         * [ConversationsScreen] sits at Detekt's cyclomatic
         * complexity ceiling and three branches would tip it over.
         */
        sealed interface CategoryDeleteAll : Event
        data object CategoryDeleteAllEmpty : CategoryDeleteAll
        data class CategoryDeleteAllDeleted(val count: Int) : CategoryDeleteAll
        data object CategoryDeleteAllFailed : CategoryDeleteAll
    }

    /**
     * Item 8 — the shared mapping from a category delete-all
     * outcome to its snackbar [Event], used by both sheet handlers
     * ([categoryActions] / [customCategoryActions]).
     */
    private fun deleteAllEvent(outcome: CategoryDeleteAllOutcome): Event = when (outcome) {
        CategoryDeleteAllOutcome.Empty -> Event.CategoryDeleteAllEmpty
        is CategoryDeleteAllOutcome.Deleted -> Event.CategoryDeleteAllDeleted(outcome.count)
        CategoryDeleteAllOutcome.Failed -> Event.CategoryDeleteAllFailed
    }

    companion object {
        /**
         * v1.14.0 — Fenêtre d'affichage du chip "Je vais bien" sur
         * [com.relay.sms.ui.screens.conversations.ConversationsScreen].
         * 30 minutes post-trigger : assez long pour que l'user constate
         * que c'était une fausse alerte et envoie une rassurance.
         */
        const val I_AM_OK_WINDOW_MS: Long = 30L * 60L * 1000L

        /**
         * Contact-name live refresh — quiet period after a
         * provider change before the photo lookups re-run. The
         * `MainApplication` observer already debounces the Room
         * refresh; this only coalesces the in-memory re-resolution
         * when several change notifications land together.
         */
        const val CONTACT_CHANGE_DEBOUNCE_MS: Long = 300L
    }

    /**
     * Contact-name live refresh — watches the provider-change
     * version ([ContactRepository.observeContactChanges]) and
     * bumps [contactPhotoTick] on every real change, so the
     * photo flows re-run their (LRU-cached) lookups: a contact
     * added while the list is open can bring a photo, and an
     * edited photo replaces the old one, with no resume and no
     * restart. The initial version is dropped — it is not a
     * change — and the debounce coalesces the burst one edit
     * produces. The names themselves need no bump here: the
     * mirror refresh writes the Room rows, and [state] re-emits
     * from them.
     */
    @OptIn(FlowPreview::class)
    private fun observeContactChanges() {
        viewModelScope.launch {
            contacts.observeContactChanges()
                .drop(1)
                .debounce(CONTACT_CHANGE_DEBOUNCE_MS)
                .collect { contactPhotoTick.update { it + 1 } }
        }
    }
}

/**
 * Round 13 — the selection the list actually honours. The stored tab
 * may be stale: its category can have emptied out (its tab is then
 * hidden) or categories can be switched off. In both cases the list
 * falls back to All instead of filtering onto a tab that is not there.
 * The stored value itself is left alone, so the choice comes back if
 * the category fills up again. Checked against `rows` (the full list),
 * not the search-filtered `matched`: while searching, the tab row is
 * hidden anyway and the filter must keep applying to the query, even
 * when it matches nothing in that category.
 *
 * Round 36 — notes live in Personal: a stored Personal tab stays
 * effective while notes exist ([hasNotes]), even with no Personal
 * conversation left to show.
 */
internal fun effectiveSelectedCategory(
    rows: List<Conversation>,
    selected: MessageCategory?,
    showCategories: Boolean,
    hasNotes: Boolean = false,
    explicitBuiltins: Map<Long, Set<MessageCategory>> = emptyMap(),
    explicitCustomIds: Set<Long> = emptySet(),
    noteCategories: Set<MessageCategory> = emptySet(),
): MessageCategory? {
    if (!showCategories || selected == null) return null
    val hasAny = rows.any { selected in effectiveBuiltinCategories(it, explicitBuiltins, explicitCustomIds) } ||
        (hasNotes && selected == MessageCategory.PERSONAL) ||
        selected in noteCategories
    return if (hasAny) selected else null
}

/**
 * Round 36 — notes live in All and in Personal (notes are personal,
 * not spam/OTP/transactions). Every other tab hides them. The gate
 * for the note merge in the list combine (see
 * [ConversationsViewModel.state]).
 */
internal fun notesVisibleInCategory(selected: MessageCategory?): Boolean =
    selected == null || selected == MessageCategory.PERSONAL

/**
 * Round 62 — the conversation ids per category, from the same
 * search-filtered list the tabs are built from (BEFORE the
 * category filter, so every tab's ids are present whatever is
 * selected). Pure, so the sheet's action targets are
 * unit-testable without a ViewModel harness. Categories with no
 * conversation are absent (an empty category has no action).
 *
 * Round 67 — the ids follow the EFFECTIVE categories (see
 * [effectiveBuiltinCategories]): a conversation explicitly assigned
 * elsewhere counts in its assigned categories, not its classifier
 * one — so "Mark all as read" and "Delete all messages" act on the
 * conversations the tab actually shows.
 */
internal fun categoryConversationIds(
    matched: List<Conversation>,
    explicitBuiltins: Map<Long, Set<MessageCategory>> = emptyMap(),
    explicitCustomIds: Set<Long> = emptySet(),
): Map<MessageCategory, List<Long>> {
    return effectiveBuiltinCategoryMap(matched, explicitBuiltins, explicitCustomIds)
}

/**
 * Round 11 — applies the selected category to the search-filtered list
 * and builds the tab row from the SAME list, before the category filter:
 * every conversation is classified exactly once, the tabs never lose a
 * category because it is selected, and the visible list keeps its
 * relative order (each category keeps its encounter order in `matched`).
 *
 * Round 36 — notes live in Personal: [hasNotes] makes the Personal
 * tab exist even with no Personal conversation (the notes themselves
 * join later, at the list merge — they are not conversations).
 *
 * Round 67 — the grouping follows the EFFECTIVE categories (see
 * [effectiveBuiltinCategories]) and the tabs follow [builtinOrder]
 * (the user's order from the Categories screen; enum order when no
 * order is stored yet).
 *
 * Returns the visible conversations and the tabs (All first, then each
 * non-empty category in the user's order).
 */
internal fun applyCategoryFilter(
    matched: List<Conversation>,
    selected: MessageCategory?,
    muted: Set<MessageCategory>,
    showCategories: Boolean,
    hasNotes: Boolean = false,
    explicitBuiltins: Map<Long, Set<MessageCategory>> = emptyMap(),
    explicitCustomIds: Set<Long> = emptySet(),
    builtinOrder: List<MessageCategory> = MessageCategory.entries,
    displayNames: Map<MessageCategory, String> = emptyMap(),
    noteCategories: Set<MessageCategory> = emptySet(),
    colors: Map<MessageCategory, Int> = emptyMap(),
    excludedByCategory: Map<MessageCategory, Set<Long>> = emptyMap(),
): Pair<List<Conversation>, List<CategoryTab>> {
    // Round 12 — categories hidden: the full list, no tabs, no filter —
    // even if a category was selected before the toggle went off.
    if (!showCategories) return matched to emptyList()
    val byCategory = LinkedHashMap<MessageCategory, MutableList<Conversation>>()
    for (conversation in matched) {
        for (category in effectiveBuiltinCategories(
            conversation,
            explicitBuiltins,
            explicitCustomIds,
        )) {
            // Categories overhaul — an excluded chat is kept out
            // of the category's tab count and view alike.
            if (conversation.id in excludedByCategory[category].orEmpty()) continue
            byCategory.getOrPut(category) { ArrayList() } += conversation
        }
    }
    val tabs = buildCategoryTabs(
        byCategory,
        matched.sumOf { it.unreadCount },
        muted,
        hasNotes,
        builtinOrder,
        displayNames,
        noteCategories,
        colors,
    )
    val visible = if (selected == null) matched else byCategory[selected].orEmpty()
    return visible to tabs
}

/**
 * Round 11 — All (always, with the total unread) plus each category
 * holding at least one conversation. Empty categories get no tab.
 *
 * Round 36 — notes live in Personal: [hasNotes] gives Personal a tab
 * even with no Personal conversation (notes are always read, so they
 * add no unread count).
 *
 * Round 67 — the tabs follow [builtinOrder] (the user's order from
 * the Categories screen; enum order when nothing is stored yet),
 * and a tab carries its renamed display name in [displayNames]
 * when the user renamed the built-in (absent = the default label).
 */
internal fun buildCategoryTabs(
    byCategory: Map<MessageCategory, List<Conversation>>,
    totalUnread: Int,
    muted: Set<MessageCategory>,
    hasNotes: Boolean = false,
    builtinOrder: List<MessageCategory> = MessageCategory.entries,
    displayNames: Map<MessageCategory, String> = emptyMap(),
    noteCategories: Set<MessageCategory> = emptySet(),
    colors: Map<MessageCategory, Int> = emptyMap(),
): List<CategoryTab> {
    val tabs = ArrayList<CategoryTab>(MessageCategory.entries.size + 1)
    tabs += CategoryTab(category = null, unreadCount = totalUnread, muted = false)
    for (category in builtinOrder) {
        val inCategory = byCategory[category].orEmpty()
        val hasNoteItems = (hasNotes && category == MessageCategory.PERSONAL) ||
            category in noteCategories
        if (inCategory.isNotEmpty() || hasNoteItems) {
            tabs += CategoryTab(
                category = category,
                unreadCount = inCategory.sumOf { it.unreadCount },
                muted = category in muted,
                displayName = displayNames[category],
                colorArgb = colors[category],
            )
        }
    }
    return tabs
}

/**
 * List search over conversations and notes, extracted from
 * [ConversationsViewModel] as pure top-level helpers (the class
 * sits past Detekt's function-count cap): case- and
 * accent-insensitive, client-side because the dataset stays modest.
 */
private fun filterConversations(rows: List<Conversation>, q: String): List<Conversation> {
    if (q.isBlank()) return rows
    // Repli insensible casse + accents (« maite » trouve « Maïté ») calculé une fois pour la
    // requête ; le repli par ligne se fait à la volée. `trim()` conservé (parité avec l'ancien
    // `q.trim().lowercase()`) pour qu'un espace en tête/fin ne casse pas le match.
    val needle = q.trim().foldForSearch()
    val needleDigits = q.normalizePhone()
    return rows.filter { c ->
        // `||` court-circuite : le repli (coûteux) du preview n'est effectué que si le nom
        // ne matche pas, et le match numéro que si l'utilisateur a tapé des chiffres.
        c.displayName?.foldForSearch()?.contains(needle) == true ||
            c.lastMessagePreview?.foldForSearch()?.contains(needle) == true ||
            (needleDigits.isNotBlank() && c.addresses.any { it.normalized.contains(needleDigits) })
    }
}

/**
 * Notes — the list search over notes: TITLE only, same
 * case/ accent-insensitive fold as [filterConversations]. Note
 * CONTENT is not searched in phase 1 (no FTS table for
 * `note_messages` — a data-layer follow-up, see the merged-list
 * comment in the ViewModel's `state`).
 */
private fun noteMatchesQuery(note: Note, q: String): Boolean {
    if (q.isBlank()) return true
    val needle = q.trim().foldForSearch()
    return note.title.foldForSearch().contains(needle)
}
