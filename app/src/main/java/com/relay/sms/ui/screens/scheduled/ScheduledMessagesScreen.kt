/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.scheduled

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.relay.sms.R
import com.relay.sms.core.ext.asEvents
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.ext.oneShotEvents
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.licensing.ProFeature
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.domain.usecase.CancelScheduledMessageUseCase
import com.relay.sms.domain.usecase.DeleteScheduledMessageUseCase
import com.relay.sms.domain.usecase.RetryScheduledMessageUseCase
import com.relay.sms.e2e.PeerProfileResolver
import com.relay.sms.ui.components.BottomMenuDestination
import com.relay.sms.ui.components.MainOverflowMenuButton
import com.relay.sms.ui.components.RelayBottomMenu
import com.relay.sms.ui.components.RelayDestructiveButton
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayEmptyState
import com.relay.sms.ui.components.RelaySnackbarHost
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.TopSearchPill
import com.relay.sms.ui.components.bottomMenuSelectAction
import com.relay.sms.ui.components.bottomMenuVisible
import com.relay.sms.ui.screens.conversations.CategoryPill
import com.relay.sms.ui.screens.conversations.MainMenuViewModel
import com.relay.sms.ui.screens.license.ProExplainDialog
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.proDim
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.util.rememberChatFormatters
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * v1.15.1 — Liste des messages programmés en attente d'envoi.
 *
 * Avant cette version, l'infrastructure (ScheduleMessageUseCase + ScheduledMessageWorker + DAO)
 * existait mais sans UI exposée — un user ayant programmé un message via un chemin théorique
 * n'avait aucun moyen de le voir ou de l'annuler. Cet écran ferme ce cycle.
 *
 * Source : route accessible depuis Settings → "Messages programmés". Affiche les messages
 * `PENDING` triés par scheduledAt ASC. Tap sur une ligne → dialog confirmation annulation.
 *
 * v1.25.3 (audit H6) — seconde section « Échecs ». L'écran ne montrait que `PENDING` : dès
 * qu'un envoi était abandonné il quittait la liste sans laisser de trace, et l'utilisateur
 * n'avait ni l'information, ni le moyen de relancer. Les échecs sont désormais visibles, avec
 * relance et retrait explicites.
 *
 * Round 71 item 22 — the rows themselves live in [ScheduledMessagesContent]:
 * each entry renders as a thread row (avatar left, thread-style bubble at
 * full opacity, Cancel / Retry / Delete pill underneath), grouped under
 * the day headers. This file keeps the ViewModel, the scaffold, the empty
 * state and the confirm dialogs.
 */
@HiltViewModel
class ScheduledMessagesViewModel @Inject constructor(
    repo: ScheduledMessageRepository,
    private val cancel: CancelScheduledMessageUseCase,
    private val retry: RetryScheduledMessageUseCase,
    private val delete: DeleteScheduledMessageUseCase,
    // Client mode C3 — the mode filter. A keyless row is a hub-mode
    // leftover with no wire schedule: it must not be offered for
    // cancel here — cancelling it would only cancel the local
    // record. Round 72 — the phone's schedules DO arrive now (the
    // `scheduled_messages` snapshot + the live
    // `scheduled_message_new` / `scheduled_message_cancelled`
    // frames, mirrored into this table under `hub:<phone row id>`
    // keys), and they cancel on the hub by row id — so a mirrored
    // row, whose key is non-null, passes this filter like a
    // client-created schedule, and only keyless leftovers stay
    // hidden.
    private val settings: SettingsRepository,
    // Scheduled avatars — the cached contacts lookup, the same
    // mechanism as the conversation list's contact photos.
    private val contacts: ContactRepository,
    @IoDispatcher private val io: CoroutineDispatcher,
    /**
     * Avatar fallback (2026-12-05) — the pushed Relay profiles,
     * so a recipient whose contact entry has no photo still
     * shows their Relay avatar (and Relay name when it wins).
     * Nullable with a null default so existing tests keep
     * compiling; Hilt provides the real store.
     */
    private val peerProfileStore: PeerProfileStore? = null,
) : ViewModel() {

    private val isClientMode: StateFlow<Boolean> = settings.flow
        .map { it.mode == DeviceMode.CLIENT }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    val pending: StateFlow<List<ScheduledMessage>> = combine(
        repo.observePending(),
        isClientMode,
    ) { list, client ->
        if (client) list.filter { it.clientMessageId != null } else list
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val failed: StateFlow<List<ScheduledMessage>> = combine(
        repo.observeFailed(),
        isClientMode,
    ) { list, client ->
        if (client) list.filter { it.clientMessageId != null } else list
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    /**
     * Bumped when contact lookups may newly succeed or return different
     * results — on every resume ([refreshContactPhotos]). Same pattern
     * as the conversation list's `contactPhotoTick`: a photo or name
     * edited while the screen was away touches no scheduled row, so
     * without the bump the rows would keep stale avatars until the
     * process restarts.
     */
    private val contactPhotoTick = MutableStateFlow(0L)

    /**
     * Resolved recipients for every listed schedule, keyed by scheduled
     * message id — the label (contact name or raw number), the unknown
     * flag and the photo URI per address, in address order. Both
     * sections (pending + failed) resolve through the same flow, so one
     * lookup pass covers the whole screen. Same shape as the
     * conversation list's `contactPhotos`: the keys projection +
     * `distinctUntilChanged` keeps a re-emission with unchanged
     * addresses from re-running the lookups, the tick forces a re-run
     * on resume, and a denied `READ_CONTACTS` just yields unknown
     * recipients — the rows fall back to the grey glyph, never crash.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val recipients: StateFlow<Map<Long, List<ScheduledRecipient>>> =
        combine(
            pending,
            failed,
            contactPhotoTick,
            combine(
                peerProfileStore?.flow ?: flowOf(emptyMap()),
                peerProfileStore?.avatarVersion ?: flowOf(0L),
                settings.flow
                    .map { it.conversations.useAddressBookPhotos }
                    .distinctUntilChanged(),
            ) { profiles, _, useAddressBook -> profiles to useAddressBook },
        ) { p, f, tick, profileState ->
            Triple(tick, p + f, profileState)
        }
            .map { (tick, messages, profileState) ->
                Triple(
                    tick,
                    messages.map { it.id to it.addresses.map { addr -> addr.raw } },
                    profileState,
                )
            }
            .distinctUntilChanged()
            .mapLatest { (_, keys, profileState) ->
                val (profiles, useAddressBook) = profileState
                withContext(io) {
                    keys.associate { (id, raws) ->
                        id to raws.map { raw ->
                            val contact = runCatching {
                                contacts.lookupByPhone(raw)
                            }.getOrNull()
                            val peerPhoto = PeerProfileResolver.peerAvatarFile(
                                peerProfileStore,
                                profiles,
                                raw,
                            )?.let { android.net.Uri.fromFile(it).toString() }
                            scheduledRecipient(
                                raw = raw,
                                contact = contact,
                                peerName = profiles[raw.canonicalPhone()]?.displayName,
                                peerPhotoUri = peerPhoto,
                                useAddressBookPhotos = useAddressBook,
                            )
                        }
                    }
                }
            }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    /**
     * Re-resolves [recipients]. Call from ON_RESUME, like the
     * conversation list's refresh: a contact photo or name changed
     * while the screen was away otherwise stays stale until the
     * process restarts.
     */
    fun refreshContactPhotos() {
        contactPhotoTick.update { it + 1 }
    }

    /**
     * v1.28.3 (F20) — émet `false` quand l'annulation n'a PAS pu prendre.
     *
     * L'envoi était alors déjà revendiqué par le worker : le message part, et rien ne l'arrête
     * plus. L'écran affichait pourtant le même bouton et la même boîte de confirmation, puis ne
     * disait rien.
     *
     * v1.28.3 (audit du 2026-09-09) — passé de `Channel` à [oneShotEvents], le patron du projet
     * pour un événement d'interface qui ne doit pas se rejouer à la rotation. Ma première version
     * introduisait une SECONDE façon de faire la même chose que `ThreadViewModel` et
     * `SettingsViewModel` — la duplication que ce chantier passe son temps à défaire. Le `Channel`
     * offrait certes une capacité de 64 contre 16 ici, mais soixante-quatre refus d'annulation
     * consécutifs sans personne pour les lire ne décrivent aucune situation réelle.
     */
    private val _cancelRefused = oneShotEvents<Unit>()
    val cancelRefused = _cancelRefused.asEvents()

    fun cancelMessage(id: Long) {
        viewModelScope.launch {
            val outcome = cancel(id)
            val pris = (outcome as? com.relay.sms.core.result.Outcome.Success)?.value == true
            if (!pris) _cancelRefused.tryEmit(Unit)
        }
    }

    fun retryMessage(id: Long) {
        viewModelScope.launch { retry(id) }
    }

    fun deleteMessage(id: Long) {
        viewModelScope.launch { delete(id) }
    }
}

/**
 * Round 72 — whether a scheduled message matches the top search
 * pill's query: the message body, any recipient label (contact name
 * or raw number, as resolved for the row), or any raw/normalized
 * address, case-insensitive. A blank query matches everything.
 * Pure (no Compose) so the filter is unit-testable without a
 * Compose host.
 */
internal fun scheduledQueryMatches(
    message: ScheduledMessage,
    recipients: List<ScheduledRecipient>,
    query: String,
): Boolean {
    val needle = query.trim()
    if (needle.isEmpty()) return true
    if (message.body.contains(needle, ignoreCase = true)) return true
    if (recipients.any { it.label.contains(needle, ignoreCase = true) }) return true
    return message.addresses.any {
        it.raw.contains(needle, ignoreCase = true) ||
            it.normalized.contains(needle, ignoreCase = true)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduledMessagesScreen(
    // Round 72 — no `onBack`: a top-level tab has no back button,
    // and the system back pops through the NavController on its own
    // (back from a tab lands on the Messages list — see
    // AppRoot.navigateToTopLevel).
    // Round 72 — Scheduled is a top-level tab now, a peer of the
    // conversation list: the bottom menu switches tabs (see the
    // bottomBar below), it no longer pops back to the list.
    // `isPanicDecoy` hides the menu in a decoy session (a Vault
    // item would reveal the feature exists) — AppRoot passes the
    // lock state, like the conversation list reads it from its
    // ViewModel.
    onOpenMessages: () -> Unit,
    onOpenVault: () -> Unit,
    // Morning bundle — the search pill's 3-dot menu (same menu as
    // the main screen): navigation callbacks for its items.
    onComposeGroup: () -> Unit = {},
    onNewNote: () -> Unit = {},
    onOpenArchived: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    isPanicDecoy: Boolean = false,
    viewModel: ScheduledMessagesViewModel = hiltViewModel(),
    mainMenuViewModel: MainMenuViewModel = hiltViewModel(),
) {
    val pending by viewModel.pending.collectAsStateWithLifecycle()
    // Opt-in bottom tabs (off by default): the selected
    // Scheduled tab always renders here as the way back — see
    // bottomMenuDestinations.
    val showVaultTab by mainMenuViewModel.showVaultTab.collectAsStateWithLifecycle()
    val showScheduledTab by mainMenuViewModel.showScheduledTab.collectAsStateWithLifecycle()
    val failed by viewModel.failed.collectAsStateWithLifecycle()
    val recipients by viewModel.recipients.collectAsStateWithLifecycle()
    var confirmCancelFor by remember { mutableStateOf<ScheduledMessage?>(null) }
    var confirmDeleteFor by remember { mutableStateOf<ScheduledMessage?>(null) }
    val snackbarHost = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Day-group labels (Today / Tomorrow / weekday / short date) reuse the
    // chat formatters, like the conversations list.
    val formatters = rememberChatFormatters()
    // Resolved here and passed down to [ScheduledMessagesContent]:
    // the day headers need them, and resolving them once here keeps
    // the content a pure function of its inputs (see its test).
    val todayLabel = stringResource(R.string.date_today)
    val tomorrowLabel = stringResource(R.string.date_tomorrow)

    // Résolue au niveau composable et non via `LocalContext.getString` dans le clic : le
    // `Context` capturé dans une lambda non-composable ne suit pas les changements de
    // configuration (`LocalContextGetResourceValueCall`).
    val retriedMessage = stringResource(R.string.scheduled_retried)

    // v1.28.3 (F20) — l'annulation refusée se dit. Voir `ScheduledMessagesViewModel.cancelMessage`.
    val cancelRefusedMessage = stringResource(R.string.scheduled_cancel_too_late)
    androidx.compose.runtime.LaunchedEffect(viewModel) {
        viewModel.cancelRefused.collect { snackbarHost.showSnackbar(cancelRefusedMessage) }
    }

    // Re-resolve the recipient avatars on resume: a contact photo or
    // name changed while the screen was away touches no scheduled row,
    // so without this the rows keep stale avatars until the process
    // restarts. Same as the conversation list.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                viewModel.refreshContactPhotos()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Round 72 — the top search pill filters both sections (message
    // body, recipient name or number — see
    // [scheduledQueryMatches]). The query is per-screen state: it
    // survives tab switches with the saved back-stack entry, so
    // returning here keeps the filter the user typed. The filtering
    // happens here, in front of [ScheduledMessagesContent], so the
    // content file itself is untouched.
    var scheduledQuery by rememberSaveable { mutableStateOf("") }
    // Kristin 2026-12-23 — All | One-Time | Recurring pills below
    // the search, in the category buttons' exact style, shown at
    // all times so people see the feature. Recurring stays Pro
    // (one-time free — boundary unchanged): on Free its pill is
    // dimmed with the PRO tag and tapping explains instead of
    // filtering, and a filter left on Recurring when Pro lapses
    // falls back to All so existing schedules stay visible there.
    var scheduledFilterName by rememberSaveable {
        mutableStateOf(ScheduledFilter.ALL.name)
    }
    val isPro = rememberIsPro()
    val scheduledFilter = ScheduledFilter.entries
        .firstOrNull { it.name == scheduledFilterName }
        ?.takeIf { isPro || it != ScheduledFilter.RECURRING }
        ?: ScheduledFilter.ALL
    val visiblePending = remember(scheduledQuery, scheduledFilter, pending, recipients) {
        pending.filter {
            scheduledFilterMatches(it, scheduledFilter) &&
                scheduledQueryMatches(it, recipients[it.id].orEmpty(), scheduledQuery)
        }
    }
    val visibleFailed = remember(scheduledQuery, scheduledFilter, failed, recipients) {
        failed.filter {
            scheduledFilterMatches(it, scheduledFilter) &&
                scheduledQueryMatches(it, recipients[it.id].orEmpty(), scheduledQuery)
        }
    }

    Scaffold(
        topBar = {
            Column {
                // Round 72 — no title bar and no back button on a
                // top-level tab: the top is the search pill, like the
                // conversation list's.
                TopSearchPill(
                    query = scheduledQuery,
                    onQueryChange = { scheduledQuery = it },
                    trailingMenu = {
                        val sortMode by mainMenuViewModel.sortMode.collectAsStateWithLifecycle()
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
                ScheduledFilterRow(
                    selected = scheduledFilter,
                    isPro = isPro,
                    onSelect = { scheduledFilterName = it.name },
                )
            }
        },
        // Round 17 — the shared host: rounded bar + red for errors, like
        // every other screen (the plain host rendered square and blue).
        snackbarHost = { RelaySnackbarHost(snackbarHost) },
        bottomBar = {
            // Round 72 — the bottom menu (Messages / Vault /
            // Scheduled), like the conversation list's. Vault and
            // Scheduled are opt-in tabs now (off by default), but
            // the selected Scheduled tab always renders here as
            // the way back. The old pushed-screen shape had
            // no menu at all here — tapping Scheduled hid it
            // entirely. Scheduled is selected; tapping Messages or
            // Vault switches tabs. Hidden in a panic-decoy session,
            // like the list's menu (see [bottomMenuVisible]).
            if (bottomMenuVisible(archived = false, isPanicDecoy = isPanicDecoy)) {
                RelayBottomMenu(
                    selected = BottomMenuDestination.SCHEDULED,
                    showVaultTab = showVaultTab,
                    showScheduledTab = showScheduledTab,
                    onSelect = { destination ->
                        bottomMenuSelectAction(
                            destination,
                            onOpenMessages = onOpenMessages,
                            onOpenVault = onOpenVault,
                            onOpenScheduledMessages = {},
                        )
                    },
                )
            }
        },
    ) { padding ->
        if (visiblePending.isEmpty() && visibleFailed.isEmpty()) {
            // v1.15.1 — Empty state enrichi : icône + titre + mode d'emploi détaillé.
            // L'user qui ouvre cette page sans message programmé doit comprendre comment
            // en créer un — sinon il referme et la feature reste invisible.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (
                    scheduledQuery.isBlank() &&
                    scheduledFilter == ScheduledFilter.RECURRING
                ) {
                    // Kristin 2026-12-23 — the Recurring tab's empty
                    // state sells the idea with examples.
                    RelayEmptyState(
                        iconRes = R.drawable.ic_empty_scheduled,
                        headline = stringResource(R.string.scheduled_recurring_empty),
                        body = stringResource(
                            R.string.scheduled_recurring_empty_explainer,
                        ),
                        iconSize = 67.dp,
                    )
                } else if (
                    scheduledQuery.isNotBlank() ||
                    scheduledFilter != ScheduledFilter.ALL
                ) {
                    // Round 72 — a query with no matches says so,
                    // instead of the "no scheduled messages"
                    // explainer (schedules exist — the filter just
                    // matches nothing).
                    Text(
                        text = stringResource(R.string.thread_search_no_results),
                        style = RelayText.Preview,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    )
                } else {
                    // Round 17 — Kristin's own clock icon for the empty state.
                    RelayEmptyState(
                        iconRes = R.drawable.ic_empty_scheduled,
                        headline = stringResource(R.string.scheduled_empty),
                        body = stringResource(R.string.scheduled_empty_explainer),
                        // Round 18 — Kristin's icon at its designed size (67dp),
                        // like her mockup, not the shared 48dp default.
                        iconSize = 67.dp,
                    )
                }
            }
        } else {
            // Round 71 item 22 — the list itself (thread-like rows under
            // the day headers) lives in [ScheduledMessagesContent], so
            // the instrumented test can mount it without Hilt. The
            // retry still toasts here: the snackbar host is this
            // screen's, not the content's.
            ScheduledMessagesContent(
                pending = visiblePending,
                failed = visibleFailed,
                recipients = recipients,
                formatters = formatters,
                todayLabel = todayLabel,
                tomorrowLabel = tomorrowLabel,
                onCancelRequest = { confirmCancelFor = it },
                onRetry = { msg ->
                    viewModel.retryMessage(msg.id)
                    scope.launch { snackbarHost.showSnackbar(retriedMessage) }
                },
                onDeleteRequest = { confirmDeleteFor = it },
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        }
    }

    confirmCancelFor?.let { msg ->
        RelayDialog(
            onDismissRequest = { confirmCancelFor = null },
            title = stringResource(R.string.scheduled_cancel_confirm_title),
            content = {
                Text(
                    text = stringResource(R.string.scheduled_cancel_confirm_body),
                    style = RelayText.Preview,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                RelayTextButton(
                    text = stringResource(R.string.scheduled_cancel_confirm_action),
                    onClick = {
                        val id = msg.id
                        confirmCancelFor = null
                        viewModel.cancelMessage(id)
                    },
                    confirm = true,
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_back),
                    onClick = { confirmCancelFor = null },
                )
            },
        )
    }

    // Retrait définitif : même exigence de confirmation que l'annulation ci-dessus — un tap
    // sur une icône ne doit jamais suffire à effacer un message que l'utilisateur a écrit.
    confirmDeleteFor?.let { msg ->
        RelayDialog(
            onDismissRequest = { confirmDeleteFor = null },
            title = stringResource(R.string.scheduled_delete_confirm_title),
            content = {
                Text(
                    text = stringResource(R.string.scheduled_delete_confirm_body),
                    style = RelayText.Preview,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                RelayDestructiveButton(
                    text = stringResource(R.string.action_delete),
                    onClick = {
                        val id = msg.id
                        confirmDeleteFor = null
                        viewModel.deleteMessage(id)
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { confirmDeleteFor = null },
                )
            },
        )
    }
}

/**
 * Kristin 2026-12-23 — All | One-Time | Recurring below the
 * search pill, always shown, reusing the conversation list's
 * [CategoryPill] itself (48dp row, 16dp side padding, 8dp gaps,
 * grey unselected / brand-blue selected) so the buttons match
 * the category buttons exactly, not approximately. On Free the
 * Recurring pill follows the existing Pro pattern: dimmed to
 * 50%, PRO tag badging its corner, tap opens the explain dialog
 * instead of filtering.
 */
@Composable
private fun ScheduledFilterRow(
    selected: ScheduledFilter,
    isPro: Boolean,
    onSelect: (ScheduledFilter) -> Unit,
) {
    var explainOpen by remember { mutableStateOf(false) }
    val labels = listOf(
        ScheduledFilter.ALL to stringResource(R.string.category_all),
        ScheduledFilter.ONE_TIME to stringResource(R.string.scheduled_filter_one_time),
        ScheduledFilter.RECURRING to stringResource(R.string.scheduled_filter_recurring),
    )
    LazyRow(
        modifier = Modifier.height(48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(labels, key = { it.first.name }) { (filter, label) ->
            val gated = filter == ScheduledFilter.RECURRING && !isPro
            Box(contentAlignment = Alignment.Center) {
                Box(modifier = Modifier.proDim(!gated)) {
                    CategoryPill(
                        label = label,
                        unreadCount = 0,
                        muted = false,
                        selected = filter == selected,
                        onSelect = {
                            if (gated) explainOpen = true else onSelect(filter)
                        },
                        onLongPress = {},
                    )
                }
                if (gated) {
                    ProPill(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 6.dp),
                    )
                }
            }
        }
    }
    if (explainOpen) {
        ProExplainDialog(
            feature = ProFeature.RECURRING_SCHEDULED,
            onDismiss = { explainOpen = false },
        )
    }
}
