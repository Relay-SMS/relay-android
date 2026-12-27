/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.thread

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.content.FileProvider
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.PermissionStatus
import com.google.accompanist.permissions.rememberPermissionState
import com.relay.sms.R
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.ext.formatPhoneNumberForDisplay
import com.relay.sms.core.result.AppError
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.stickers.SignalPackMessage
import com.relay.sms.data.stickers.TelegramPackMessage
import com.relay.sms.data.stickers.hideSignalPackLink
import com.relay.sms.data.stickers.parseSignalPackMessage
import com.relay.sms.data.stickers.parseTelegramPackMessage
import com.relay.sms.data.voice.VoicePlaybackController
import com.relay.sms.diagnostics.FrameGapStats
import com.relay.sms.diagnostics.ThreadOpenTrace
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.SendErrorCode
import com.relay.sms.domain.settings.MapsProvider
import com.relay.sms.domain.smartactions.SmartAction
import com.relay.sms.e2e.E2eNoticesForItem
import com.relay.sms.e2e.E2eThreadNotices
import com.relay.sms.e2e.GroupEncryptionState
import com.relay.sms.e2e.PeerProfileResolver
import com.relay.sms.smartactions.SmartActionIntents
import com.relay.sms.stickers.SignalStickerPackBubble
import com.relay.sms.stickers.StickerPackBubble
import com.relay.sms.stickers.StickerPackOfferHost
import com.relay.sms.stickers.StickerPackPickerHost
import com.relay.sms.stickers.StickerPackTransferUi
import com.relay.sms.stickers.TelegramStickerPackBubble
import com.relay.sms.stickers.chunkedDisplayFile
import com.relay.sms.stickers.rememberStickerPackTransferState
import com.relay.sms.sync.client.ClientCallState
import com.relay.sms.ui.appearance.ChatBackgroundStore
import com.relay.sms.ui.components.AttachmentKind
import com.relay.sms.ui.components.AttachmentPickerSheet
import com.relay.sms.ui.components.AudioMessageBubble
import com.relay.sms.ui.components.BubbleMenuToggles
import com.relay.sms.ui.components.BurstPosition
import com.relay.sms.ui.components.CarrierCooldownBanner
import com.relay.sms.ui.components.ComposerReplyChip
import com.relay.sms.ui.components.ContactIntents
import com.relay.sms.ui.components.DisappearingMessagesDialog
import com.relay.sms.ui.components.E2eDecryptFailedRow
import com.relay.sms.ui.components.E2eNoticeRow
import com.relay.sms.ui.components.E2eVerificationSheet
import com.relay.sms.ui.components.EmojiPickerButton
import com.relay.sms.ui.components.EmojiPickerTab
import com.relay.sms.ui.components.EmojiPickerTabStore
import com.relay.sms.ui.components.GlassBarBackground
import com.relay.sms.ui.components.GlassBarEdge
import com.relay.sms.ui.components.GroupMessageAvatar
import com.relay.sms.ui.components.ImageGroupStackBubble
import com.relay.sms.ui.components.LocalJumpHighlightAlpha
import com.relay.sms.ui.components.MapOpenRequest
import com.relay.sms.ui.components.MapProviderSheet
import com.relay.sms.ui.components.MessageBubble
import com.relay.sms.ui.components.MessageSelectionBar
import com.relay.sms.ui.components.RelayAvatar
import com.relay.sms.ui.components.RelayDialog
import com.relay.sms.ui.components.RelayPillButton
import com.relay.sms.ui.components.RelaySnackbarHost
import com.relay.sms.ui.components.RelaySnackbarVisuals
import com.relay.sms.ui.components.RelayTextButton
import com.relay.sms.ui.components.RelayTextField
import com.relay.sms.ui.components.ReplyQuotePreview
import com.relay.sms.ui.components.RescueFailedBanner
import com.relay.sms.ui.components.ScheduleMenuActions
import com.relay.sms.ui.components.SchedulePresetMenu
import com.relay.sms.ui.components.SearchHighlight
import com.relay.sms.ui.components.ThreadBackground
import com.relay.sms.ui.components.disappearingWarningNeeded
import com.relay.sms.ui.components.groupSenderAvatar
import com.relay.sms.ui.components.imageGroupReveal
import com.relay.sms.ui.components.messageOrLeaderMatchesTarget
import com.relay.sms.ui.components.preloadImageGroupAttachments
import com.relay.sms.ui.components.replyQuoteSenderLabel
import com.relay.sms.ui.components.resolveGroupTypingAvatars
import com.relay.sms.ui.components.resolveQuoteTap
import com.relay.sms.ui.components.selectionCopyText
import com.relay.sms.ui.components.shouldShowMapProviderSheet
import com.relay.sms.ui.components.showError
import com.relay.sms.ui.components.toPlaybackUri
import com.relay.sms.ui.components.toggleReaction
import com.relay.sms.ui.components.toggledSelection
import com.relay.sms.ui.screens.clientcall.ClientCallStatusRow
import com.relay.sms.ui.screens.clientcall.ClientCallViewModel
import com.relay.sms.ui.screens.license.ProPill
import com.relay.sms.ui.screens.license.rememberIsPro
import com.relay.sms.ui.screens.vault.shouldLeaveForVaultGate
import com.relay.sms.ui.security.copyToClipboardSensitive
import com.relay.sms.ui.theme.BrandDanger
import com.relay.sms.ui.theme.BubbleGradient
import com.relay.sms.ui.theme.ConversationBackground
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.MessageTextSize
import com.relay.sms.ui.theme.RelayMotion
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.brandBluePressed
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolveComposerButtonColors
import com.relay.sms.ui.util.daySeparatorLabel
import com.relay.sms.ui.util.rememberChatFormatters
import com.relay.sms.ui.util.rememberSimLabeler
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import java.util.Date
import kotlin.math.max

// v1.2.3 audit U21: BrandDanger is defined once in `com.relay.sms.ui.theme.Color`.
// References below resolve via the file-level import.

// v1.28.12 — `formatFileSize` retirée : plus aucun appelant, et son KDoc affirmait encore
// « Used by the attachment dialog ». Elle écrivait ses unités en dur en ANGLAIS, tandis que
// son jumeau de `MediaAttachmentBubble` les écrivait en dur en FRANÇAIS — deux langues et
// deux conventions décimales pour la même taille, sur deux écrans voisins. Les deux passent
// désormais par le formateur de la plateforme, qui suit la langue de l'application.

@Suppress("LongMethod", "CyclomaticComplexMethod")
@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun ThreadScreen(
    conversationId: Long,
    onBack: () -> Unit,
    /**
     * v1.3.11 (F5) — navigation hook fired when the user picks an existing target
     * conversation in the forward sheet. The caller (`AppRoot`) typically does
     * `popBackStack(); navigate(Thread(id))` so the user returns to the conversation list
     * after the forwarded message is sent rather than stacking thread on top of thread.
     */
    onForwardToConversation: (Long) -> Unit = {},
    /**
     * v1.3.11 (F5) — navigation hook fired when the user picks "Nouveau destinataire"
     * in the forward sheet. The caller routes to [com.relay.sms.ui.screens.compose
     * .ComposeScreen] which then funnels back into a thread once a contact is picked.
     */
    onForwardToNewContact: () -> Unit = {},
    /**
     * Details Add — start a new group with this thread's
     * participant(s) preselected. The caller (`AppRoot`) routes
     * to the compose screen in group mode above this thread, so
     * Back returns here.
     */
    onAddToGroup: (List<String>) -> Unit = {},
    /**
     * Vault relock while this thread was open (external viewer,
     * app switch): route through the Vault gate and reopen this
     * thread after unlock, instead of popping through to Messages.
     */
    onVaultLocked: () -> Unit = onBack,
    viewModel: ThreadViewModel = hiltViewModel(),
) {
    // Client mode — tablet calls: the dial + call-state ViewModel,
    // resolved in the body (not a parameter — the signature is
    // Detekt-baselined). A separate owner from the AppRoot popup's
    // instance; both read the same engine flow, so they never
    // disagree.
    val clientCallViewModel: ClientCallViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    // Client mode — tablet calls: the live call, for the outgoing
    // dial state below the header (null in hub mode).
    val clientCall by clientCallViewModel.call.collectAsStateWithLifecycle()
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    // Round 12 — recent reaction emojis for the quick-reaction bar on a
    // bubble tap (most recent first; empty until the first reaction).
    val recentReactions by viewModel.recentReactions.collectAsStateWithLifecycle()
    // Playback progress ticks at 5 Hz while a voice clip plays, and every tick recomposes
    // this screen. Passing `{ playbackState }` inline to each message item would create a
    // fresh lambda on every one of those recompositions, so no item could ever skip — the
    // whole visible list would re-compose 5 times a second (and on every draft keystroke,
    // which also recomposes the screen). This provider is one stable instance that always
    // reads the latest tick through `rememberUpdatedState`: items can skip, and the one
    // playing audio bubble still re-reads it through its own `derivedStateOf`.
    val latestPlaybackState = rememberUpdatedState(playbackState)
    val playbackProvider = remember { { latestPlaybackState.value } }

    // v1.26.1 (audit H1, suite de revue) — le Coffre s'est refermé alors qu'on est dans un de
    // ses fils : on ressort, au lieu de laisser un fil VIDE dont le bouton « Envoyer » ne fait
    // plus rien en silence (tous les chemins d'envoi retournent sur `conversation == null`).
    // Le cas est fréquent : `lockVaultOnLeave` vaut `true` par défaut et le Coffre se referme
    // dès que l'application passe en arrière-plan — bascule d'app, écran éteint, sélecteur de
    // photos, appel entrant.
    //
    // ⚠️ On attend que la destination soit RESUMED. La fermeture du Coffre survient justement
    // pendant `onStop`, donc l'effet se déclenche alors que l'écran n'est PAS au premier plan :
    // dépiler à ce moment-là viserait l'écran voisin, exactement le dépilement parasite corrigé
    // en v1.25.4. `withResumed` diffère la sortie au retour de l'utilisateur.
    val vaultHidden by viewModel.vaultHidden.collectAsStateWithLifecycle()
    val threadNavOwner = LocalLifecycleOwner.current
    LaunchedEffect(vaultHidden) {
        if (vaultHidden) {
            threadNavOwner.lifecycle.withResumed { }
            // Fresh read at resume: a retained `true` replayed
            // after an external-viewer trip must not pop this
            // thread to the Vault list while the session is
            // still open. Only an actual relock leaves, and only
            // while still resumed after the re-read.
            if (
                shouldLeaveForVaultGate(viewModel.isVaultStillHidden()) &&
                threadNavOwner.lifecycle.currentState.isAtLeast(
                    androidx.lifecycle.Lifecycle.State.RESUMED,
                )
            ) {
                onVaultLocked()
            }
        }
    }
    // v1.29.1 (issue #60) — « active » pour les notifications seulement quand l'écran est visible :
    // écran éteint, autre application ou autre écran de l'app passent par ON_STOP.
    // RESUME, not START (2026-12-16, idle +12 automatic/min in
    // Settings): in the NavHost a covered destination's
    // lifecycle is capped at STARTED, never STOPPED, so with
    // LifecycleStartEffect navigating thread → list/Settings
    // never fired the stop — threadVisible stayed true and
    // the presence heartbeat (and typing/read-receipt
    // triggers) kept running behind Settings/Diagnostics
    // until the app backgrounded or the entry popped, one
    // heartbeat stream per thread entry left in the back
    // stack. ON_PAUSE fires when another destination covers
    // this one, so visibility now follows what is actually
    // on top; a return inside the presence flap grace
    // resumes the same episode (see ThreadViewModel).
    LifecycleResumeEffect(viewModel) {
        viewModel.onVisibilityChanged(true)
        onPauseOrDispose { viewModel.onVisibilityChanged(false) }
    }
    // Feedback round 7 — re-resolve the header contact photo when the screen
    // comes back to foreground: covers a READ_CONTACTS grant made outside
    // the thread (same pattern as the main list's contactPhotoTick).
    DisposableEffect(threadNavOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                viewModel.refreshContactPhoto()
            }
        }
        threadNavOwner.lifecycle.addObserver(observer)
        onDispose { threadNavOwner.lifecycle.removeObserver(observer) }
    }
    val snackbarHost = remember { SnackbarHostState() }
    val context = LocalContext.current
    // Round 71 (item 15) — the conversation's custom background:
    // the resolved model (`null` = the default theme background),
    // its stored image file, and the group-avatar ring colour that
    // goes with it (theme background by default, the solid colour,
    // transparent over an image — see
    // [ConversationBackground.avatarRingColor]).
    val threadBackground = ConversationBackground.from(state.conversation)
    val backgroundStore = remember { ChatBackgroundStore(context.filesDir) }
    val backgroundImageFile = remember(threadBackground?.imagePath) {
        threadBackground?.imagePath?.let { backgroundStore.resolveFile(it) }
    }
    val avatarRingColor = threadBackground?.avatarRingColor(
        MaterialTheme.colorScheme.background,
    ) ?: MaterialTheme.colorScheme.background
    val listState = rememberLazyListState()
    // Thread-open diagnostics (toggle-only, default off): frame
    // marks for the first seconds of the open — first frame
    // after the window lands, then a frame-gap summary. Null
    // trace (off) means this effect returns at once.
    LaunchedEffect(conversationId) {
        val trace = ThreadOpenTrace.current(conversationId) ?: return@LaunchedEffect
        trace.mark("screen")
        val stats = FrameGapStats()
        try {
            while (trace.elapsedMs() < 5_000L) {
                withFrameNanos { frameTime ->
                    stats.onFrame(frameTime)
                    if (!viewModel.state.value.isLoading) {
                        trace.markFirstFrame(
                            "visible=" +
                                listState.layoutInfo.visibleItemsInfo.size,
                        )
                    }
                }
            }
        } finally {
            if (trace.elapsedMs() > 500L) {
                trace.mark("frames", stats.summary(trace.elapsedMs()))
            }
        }
    }
    val formatters = rememberChatFormatters()
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    // v1.3.11 (F1) — retract the soft keyboard + drop IME focus after every send so the
    // sender can read the just-sent message at the bottom of the thread without manually
    // collapsing the keyboard (Apple Messages / Google Messages convention).
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    // v1.3.11 (F3) — single Clipboard channel for all bubble copy actions.
    // v1.27.0 (N4) — passe par [copyToClipboardSensitive] et non plus par `LocalClipboardManager` :
    // ce dernier n'expose pas `ClipDescription.EXTRA_IS_SENSITIVE`, donc Android 13+ affichait en
    // surimpression une vignette du texte copié — y compris pour un message issu du COFFRE, hors
    // de tout ce que le coffre protège. Cf. `THREAT-MODEL.md` I7 / N4.
    val copyMessageBody: (Message) -> Unit = { m ->
        val body = m.body.trim()
        if (body.isNotEmpty()) {
            context.copyToClipboardSensitive(label = "message", text = body)
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            val label = context.getString(R.string.toast_copied)
            scope.launch { snackbarHost.showSnackbar(label) }
        }
    }

    // v1.7.1 — Translation feature delegated to the system. After ML Kit was
    // removed in v1.7.0 (FLOSS compliance for F-Droid — MR !38458), we don't
    // ship an in-app translator anymore : the user picks their preferred
    // translation app via ACTION_PROCESS_TEXT (Google Translate, DeepL,
    // Aves Translate, LibreTranslate…). The system shows its standard chooser,
    // so the user stays in control of which app gets the message body.
    //
    // Security : we pass `EXTRA_PROCESS_TEXT_READONLY = true` so the receiving
    // app cannot modify the original text. Empty / blank bodies are filtered
    // out — no point opening a chooser with nothing to translate.
    //
    // No `resolveActivity` check any more: it needed a `<queries>` for
    // PROCESS_TEXT, and that declaration also put every app declaring a text
    // action into the selection toolbar of every field (see the manifest). The
    // chooser runs in the system, sees every app, and says itself when none
    // can take the text.
    val translateMessageExternal: (Message) -> Unit = { m ->
        val body = m.body.trim()
        if (body.isNotEmpty()) {
            val intent = Intent(Intent.ACTION_PROCESS_TEXT)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_PROCESS_TEXT, body)
                .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            context.startActivity(Intent.createChooser(intent, null))
        }
    }

    // v1.3.11 (F4) — phone number tapped inside any bubble body / caption opens the
    // [PhoneActionsDialog] hosted below. Single state owned by ThreadScreen so we don't
    // multiply dialog instances across hundreds of bubbles in a busy thread.
    var pickingPhoneNumber by remember { mutableStateOf<String?>(null) }
    val onPhoneClick: (String) -> Unit = { pickingPhoneNumber = it }
    // Round 53 — smart action tapped inside any bubble body / caption:
    // perform it with the current maps provider. The provider is read
    // through `rememberUpdatedState` so this lambda stays stable (it
    // rides the `itemActions` bundle, rebuilt only when the view model
    // or the client mode changes) while the provider value stays fresh.
    // When no app can take the intent, a snackbar says so instead of
    // failing silently.
    //
    // Round 55 — the first-map-tap gate, declared before the handler so
    // the handler can call it: a map tap (an address pill or span) shows
    // the "Set your map provider" sheet once, while no explicit provider
    // choice exists. The pending request waits until the user chooses
    // (save + open with the chosen provider) or dismisses (mark asked +
    // open with the current provider). The asked flag rides
    // `rememberUpdatedState` like the provider, so the stable lambdas
    // stay fresh.
    val mapsProviderState = rememberUpdatedState(state.mapsProvider)
    val mapsProviderAskedState = rememberUpdatedState(state.mapsProviderAsked)
    var pendingMapOpen by remember { mutableStateOf<MapOpenRequest?>(null) }
    fun executeMapOpen(request: MapOpenRequest, provider: MapsProvider): Boolean =
        when (request) {
            is MapOpenRequest.OpenDirections ->
                SmartActionIntents.performDirections(context, request.address, provider)
        }
    val onMapOpen: (MapOpenRequest) -> Boolean = { request ->
        if (
            shouldShowMapProviderSheet(
                mapsProviderState.value,
                mapsProviderAskedState.value,
            )
        ) {
            pendingMapOpen = request
            true
        } else {
            executeMapOpen(request, mapsProviderState.value)
        }
    }
    val onSmartAction: (SmartAction) -> Unit = { action ->
        if (action is SmartAction.Address) {
            // Round 55 — an address tap is a map tap: the first one
            // shows the provider sheet instead of opening directly.
            val opened = onMapOpen(MapOpenRequest.OpenDirections(action.text))
            if (!opened) {
                val label = context.getString(R.string.smart_action_no_app)
                scope.launch { snackbarHost.showSnackbar(label) }
            }
        } else {
            val performed = SmartActionIntents.perform(context, action, mapsProviderState.value)
            if (!performed) {
                val label = context.getString(R.string.smart_action_no_app)
                scope.launch { snackbarHost.showSnackbar(label) }
            }
        }
    }
    // v1.3.11 (F5) — message being forwarded. Non-null = open the picker sheet. The
    // selected destination conversation (or new-recipient flow) consumes the staged
    // payload via [IncomingShareHolder] which the dest [ThreadViewModel] picks up at
    // open through `consumeIncomingShareIfAny`.
    var forwardingMessages by remember { mutableStateOf<List<Message>?>(null) }

    // Multi-select (Kristin 2026-12-26): null = off; otherwise
    // the selected visible-bubble ids (a collapsed photo stack
    // or sticker transfer counts as its one visible bubble and
    // expands to its members only when an action runs).
    var selectedMessageIds by remember(conversationId) {
        mutableStateOf<Set<Long>?>(null)
    }

    var detailsPanelOpen by remember { mutableStateOf(false) }
    // Details → Invite stages text in the composer, then focuses
    // it so the user can edit before deciding to send.
    val composerFocusRequester = remember { FocusRequester() }
    // E2E — the safety-number verification sheet, opened from the
    // details-panel encryption row, a key-change notice, or an
    // encrypted group member's label in the Details Members rows.
    // The target is (address, display name): the 1:1 peer, or the
    // tapped group member. On a linked device the sheet shows the
    // hub-mirrored number (see E2eVerificationViewModel).
    var e2eVerificationTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    val e2ePeerAddress = state.conversation?.takeIf { !it.isGroup }?.firstAddress?.normalized
    // E2E — this thread encrypts: the composer placeholder, the send
    // icon, the composer button colours (round 48) and the timestamp
    // locks all key off this one flag. Round 49: a group in the
    // Encrypted state encrypts too (design §13).
    val isThreadEncrypted = state.e2ePeerState == E2ePeerState.ENCRYPTED ||
        state.e2eGroupState == GroupEncryptionState.Encrypted
    val groupEnded = state.conversation?.groupLeftAt != null ||
        state.conversation?.groupBlockedAt != null
    // Disappearing messages — this conversation encrypts as a
    // whole: a 1:1 peer ENCRYPTED, or a group in the Encrypted
    // state. Only then does a timer change apply to both sides;
    // anything else is local-only and warns before turning on.
    val disappearingEncrypted = if (state.conversation?.isGroup == true) {
        state.e2eGroupState == GroupEncryptionState.Encrypted
    } else {
        state.e2ePeerState == E2ePeerState.ENCRYPTED
    }
    // Disappearing messages dialogs: the duration picker (from
    // the Details row), the not-encrypted warning waiting on a
    // picked duration, and the two refusal dialogs the ViewModel
    // asks for by event when an encrypted change cannot apply.
    var disappearingPickerOpen by remember { mutableStateOf(false) }
    var pendingDisappearingWarningMs by remember { mutableStateOf<Long?>(null) }
    var disappearingUpdateNeededOpen by remember { mutableStateOf(false) }
    var disappearingFailedOpen by remember { mutableStateOf(false) }
    // Vault expiry policy (Kristin, 2026-12-12): a free user can see
    // this Vault conversation and move it out, but cannot message
    // inside it — the composer is replaced by a notice + PRO pill.
    val vaultMessageBlocked = state.conversation?.inVault == true && !rememberIsPro()
    // v1.11.0 — Sujet 5 apparence : dialog ouvert depuis le panneau latéral de détails.
    var appearanceOpen by remember { mutableStateOf(false) }
    // v1.28.3 — nommer le groupe (panneau latéral de détails).
    var renameOpen by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Message?>(null) }
    // Chunked HD/sticker delete: the transfer ids the UI classified,
    // carried into the delete so every chunk goes even when the
    // leader's media-key row no longer resolves (remnant fix).
    var pendingDeleteTransferIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Whole collapsed HD group delete: member leader ids + transfer ids.
    var pendingDeleteGroup by remember {
        mutableStateOf<List<Pair<Long, Set<String>>>>(emptyList())
    }
    // Round 17 — unpin confirmation: non-null = the "Remove the pin?"
    // dialog is open for this message (menu Unpin + banner X both land
    // here, so a stray tap can never drop the pin).
    var pendingUnpin by remember { mutableStateOf<Message?>(null) }
    var askBlock by remember { mutableStateOf(false) }
    var askLeave by remember { mutableStateOf(false) }
    // v1.3.0 — état du picker de réaction emoji : `pickingReactionFor`
    // non-null = le bottom-sheet de réaction est affiché pour ce message.
    // Round 24 — the old "Plus" custom-emoji dialog is gone with the old
    // quick-pick sheet (the full grid + search covers every emoji now).
    var pickingReactionFor by remember { mutableStateOf<Long?>(null) }
    // v1.3.1 — premier envoi de réaction par SMS : on stocke (messageId, emoji) tant que
    // l'utilisateur n'a pas validé le dialog de confirmation. `null` = pas de dialog ouvert.
    // Le messageId est porté pour permettre au ViewModel de re-vérifier l'état au moment du
    // confirm (anti-race F4 : l'user a pu changer/retirer la réaction entre temps).
    var askDelete by remember { mutableStateOf(false) }
    var attachmentSheetOpen by remember { mutableStateOf(false) }
    // Round 13 — emoji/GIF/sticker picker panel. It replaces the composer in the
    // bottom bar while open (the list shrinks above it, like a keyboard); the
    // keyboard is hidden on open and stays hidden until the panel closes.
    // The last-used tab survives restarts via [EmojiPickerTabStore] — UI state,
    // not a setting, so no Settings screen row.
    val pickerTabStore = remember(context) { EmojiPickerTabStore(context) }
    val lastPickerTab by pickerTabStore.tab.collectAsStateWithLifecycle(
        initialValue = EmojiPickerTab.EMOJI,
    )
    var emojiPickerOpen by remember { mutableStateOf(false) }
    var emojiPickerTab by remember { mutableStateOf(EmojiPickerTab.EMOJI) }
    // Round 14 — height (px) of everything stacked above the picker (reply chip,
    // attachments bar, composer), measured live: the panel takes its resting
    // heights from the space below it.
    var abovePanelHeightPx by remember { mutableStateOf(0) }
    // Round 17 — height (px) of the top header, measured live: the panel's
    // full height stops at its bottom edge instead of overlapping it.
    var topBarHeightPx by remember { mutableStateOf(0) }
    // Round 73 — height (px) of the whole bottom bar (composer + reply
    // chip + attachments + delayed-send bar + picker + IME padding),
    // measured live: the floating bottom bar overlays the list, so the
    // list's bottom content padding is this height — no message hides
    // under it, and the padding adapts when the keyboard opens, the
    // picker appears, or a chip appears above the composer. The top
    // bar's twin is [topBarHeightPx] above.
    var bottomBarHeightPx by remember { mutableStateOf(0) }
    val onPickerTabSelected: (EmojiPickerTab) -> Unit = { tab ->
        emojiPickerTab = tab
        scope.launch { pickerTabStore.setTab(tab) }
    }
    val openEmojiPicker: () -> Unit = {
        emojiPickerTab = lastPickerTab
        keyboardController?.hide()
        focusManager.clearFocus()
        emojiPickerOpen = true
    }
    // Round 14 — the composer icon toggles the panel now that the composer stays
    // visible above it: a second tap closes it again (no shrink animation on
    // this path, same as the sticker/GIF close — only the back arrow animates).
    val toggleEmojiPicker: () -> Unit = {
        if (emojiPickerOpen) emojiPickerOpen = false else openEmojiPicker()
    }
    // Round 4 — the camera icon opens the camera DIRECTLY instead of the attachment
    // sheet. The capture file lives in `cacheDir/mms_outgoing/`, one of the
    // FileProvider cache-paths declared in `file_provider_paths.xml`, so the
    // system camera app can write to it via the content URI. On success the
    // photo reuses the picker's staging path: `onAttachmentPicked` copies it
    // into `media_outgoing/` and stages it in the composer. No CAMERA permission
    // is needed — the external camera app does the capture. If creating the file
    // or the URI fails, fall back to the attachment sheet so the user can still
    // attach a photo.
    var pendingCameraPhotoUri by remember { mutableStateOf<Uri?>(null) }
    val takePictureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { success ->
        if (success) {
            pendingCameraPhotoUri?.let { viewModel.onAttachmentPicked(it, AttachmentKind.PHOTO) }
        }
        pendingCameraPhotoUri = null
    }
    val onCameraClick: () -> Unit = {
        runCatching {
            val dir = File(context.cacheDir, "mms_outgoing").apply { mkdirs() }
            val file = File(dir, "camera-${System.currentTimeMillis()}.jpg")
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.onSuccess { uri ->
            pendingCameraPhotoUri = uri
            takePictureLauncher.launch(uri)
        }.onFailure {
            attachmentSheetOpen = true
        }
    }
    // Audit R3 (v1.14.8) — Retry d'un message FAILED avec errorCode WATCHDOG_TIMEOUT
    // peut produire un doublon (le radio a peut-être livré, on n'a juste pas reçu le
    // broadcast de confirmation). On confirme via dialog avant retry. SYNCHRONOUS reste
    // un retry direct sans dialog (le radio a rejeté l'envoi, pas de risque doublon).
    var pendingRetryWatchdog by remember { mutableStateOf<Message?>(null) }
    // v1.15.1 — Flow Programmer un SMS : 2 étapes (DatePicker puis TimePicker).
    // `scheduleStep` null = aucun picker ouvert ; "date" = DatePicker actif ;
    // "time" = TimePicker actif (date déjà choisie, stockée dans scheduledEpochMidnight).
    // Round 32 — "message" = le dialogue de saisie du texte, en premier quand
    // le brouillon est vide (depuis le panneau latéral) ; le texte saisi part
    // dans `scheduledBodyOverride` et ne touche jamais au brouillon.
    // Round 33 — "presets" = la liste radio des heures rapides (comme le
    // popup du bureau) ; un preset programme aussitôt, "Pick a date and
    // time" mène aux pickers "date" puis "time".
    var scheduleStep by remember { mutableStateOf<String?>(null) }
    var scheduledBodyOverride by remember { mutableStateOf<String?>(null) }
    // Relay Pro — the repeat picked in the preset step (custom
    // interval / weekdays / end included), carried through the
    // date/time pickers and cleared on every exit of the flow,
    // like scheduledBodyOverride.
    var scheduledRecurrence by remember {
        mutableStateOf<com.relay.sms.domain.scheduler.RecurrenceSelection?>(null)
    }
    var scheduledEpochMidnight by remember { androidx.compose.runtime.mutableLongStateOf(0L) }

    // Feedback round 5 — search inside this conversation. The query searches
    // the FULL history (see [mapThreadSearchMatches]): the repository returns
    // every matching message id in the thread, and a jump to a match outside
    // the loaded window loads the window around it. Matches stay in place
    // with highlighting — nothing is hidden — and the up/down controls jump
    // between matching messages. `threadSearchIndex` is the position inside
    // [threadSearchMatches] (-1 = no matches); the count ("2 of 5") counts
    // matching messages in the whole thread.
    var threadSearchOpen by remember { mutableStateOf(false) }
    var threadSearchQuery by remember { mutableStateOf("") }
    var threadSearchIndex by remember { mutableStateOf(0) }
    // Feedback round 5 — set when a jump loaded a window away from the tail,
    // so closing the search knows to come back to the bottom.
    var searchJumpedOutOfWindow by remember { mutableStateOf(false) }
    var pendingJumpToBottom by remember { mutableStateOf(false) }
    val threadSearchFocusRequester = remember { FocusRequester() }
    val searchResults by viewModel.threadSearchResults.collectAsStateWithLifecycle()
    val threadSearchMatches = remember(state.messages, searchResults) {
        mapThreadSearchMatches(searchResults.messageIds, state.messages, searchResults.query)
    }
    val threadSearchCurrentIndex = if (threadSearchMatches.isEmpty()) {
        -1
    } else {
        threadSearchIndex.coerceIn(0, threadSearchMatches.lastIndex)
    }
    val threadSearchCurrentMatch = threadSearchMatches.getOrNull(threadSearchCurrentIndex)
    // Per-message highlight, keyed by message id so each bubble only
    // re-composes when its own highlight changes.
    val threadSearchHighlightById = remember(threadSearchMatches, threadSearchCurrentMatch) {
        threadSearchMatches.associate { match ->
            match.messageId to SearchHighlight(
                ranges = match.ranges,
                current = match.messageId == threadSearchCurrentMatch?.messageId,
            )
        }
    }
    val closeThreadSearch: () -> Unit = {
        threadSearchOpen = false
        threadSearchQuery = ""
        threadSearchIndex = 0
        viewModel.setThreadSearchQuery("")
        if (searchJumpedOutOfWindow) {
            searchJumpedOutOfWindow = false
            viewModel.clearWindowAnchor()
            pendingJumpToBottom = true
        }
        focusManager.clearFocus()
    }
    // Back closes the search pill before it leaves the screen — same pattern
    // as the conversations list search.
    androidx.activity.compose.BackHandler(enabled = threadSearchOpen) { closeThreadSearch() }
    // Round A — back closes the picker before it leaves the screen.
    // There was NO BackHandler on the picker before this: back popped
    // the screen with the panel open. The close button, the keyboard
    // button and drag-to-close are the other routes.
    androidx.activity.compose.BackHandler(enabled = emojiPickerOpen) { emojiPickerOpen = false }
    // E2E edit/delete — back cancels the edit session before it
    // leaves the screen (the picker/search handlers above win
    // while they are open); starting an edit closes the picker
    // so the edit text and its Save/Cancel are what the user sees.
    androidx.activity.compose.BackHandler(
        enabled = state.editingMessage != null && !emojiPickerOpen && !threadSearchOpen,
    ) { viewModel.cancelEditMessage() }
    // Multi-select: back leaves selection mode before the thread.
    androidx.activity.compose.BackHandler(enabled = selectedMessageIds != null) {
        selectedMessageIds = null
    }
    LaunchedEffect(state.editingMessage?.messageId) {
        if (state.editingMessage != null) emojiPickerOpen = false
    }
    LaunchedEffect(threadSearchOpen) {
        if (threadSearchOpen) {
            // Feedback round 5 — same retry as the conversations list search:
            // a request landing before the field's focus node is attached is
            // silently lost, leaving the field unfocused with no cursor and no
            // keyboard. Retry once after the pill slides in.
            val focused = runCatching { threadSearchFocusRequester.requestFocus() }
                .getOrDefault(false)
            if (!focused) {
                kotlinx.coroutines.delay(THREAD_SEARCH_FOCUS_RETRY_MS)
                runCatching { threadSearchFocusRequester.requestFocus() }
            }
        }
    }

    // Round 43 — the list is reversed (reverseLayout, see the
    // LazyColumn below): it starts at the bottom by layout, so there
    // is no first-paint jump to hide and no `initialScrollDone` /
    // `listSettled` to track. A new message lands at index 0 and
    // appears on its own when the user is at the bottom; when scrolled
    // up, the list re-anchors by key and the reading position holds.
    // E2E — the in-thread notices, placed among the loaded messages
    // by date (above the first message dated at or after each notice;
    // newer than everything → after the last message). A notice older
    // than the loaded window stays unplaced while older pages exist
    // — piling them above the first loaded message put the whole
    // encryption history at the bottom on open. The LazyColumn still
    // holds messages only (the notices ride inside the message
    // items, plus one trailing item when a notice is newer than the
    // last message). Notices arrive on their own flow and can land
    // before the first message window: until it loads (`isLoading`
    // flips in the same state update as messages + hasMore), the
    // empty list means "unknown", not an empty thread — placing
    // then flashed the whole notice history at the bottom.
    val e2eNoticePlacement = remember(
        state.messages,
        state.e2eNotices,
        state.hasMoreMessages,
        state.isLoading,
    ) {
        E2eThreadNotices.place(
            state.messages,
            state.e2eNotices,
            hasOlderMessages = state.hasMoreMessages,
            windowLoaded = !state.isLoading,
        )
    }
    // Photo stacking: 2+ consecutive photos from one sender
    // collapse into one stack bubble (see [computeImageGroups]
    // for the exact rule; an E2E notice above a message breaks
    // the stack so the notice is never hidden inside it).
    // Expansion is view state only — remembered per conversation,
    // never persisted — so leaving the thread (or switching
    // conversation in the tablet two-pane, which reuses this
    // composition) regroups every stack.
    // Sticker-pack transfers: a custom pack sent to/from this
    // thread travels as numbered chunk messages; they collapse
    // into ONE pack bubble (the leader renders it, the rest
    // render nothing) titled with the pack's own name, with an
    // "Add Stickers" install button on the receiving side — see
    // [rememberStickerPackTransfers]. Detection resolves the
    // encrypted parts' original names through the media keys, so
    // a received encrypted pack is recognised too.
    val stickerPackTransferState =
        rememberStickerPackTransferState(state.messages)
    val stickerPackTransfers = stickerPackTransferState.transfers
    val imageGroups = remember(state.messages, e2eNoticePlacement, stickerPackTransfers) {
        // Chunked HD images group like gallery photos on send
        // and receive (Kristin): the leader's effective form
        // carries the cache photo (sender preview / reassembled)
        // whether or not the transfer finished; the collapsed
        // stack shows aggregate progress and tap expands to the
        // individual cards.
        val hiddenIds = stickerPackTransfers
            .filterValues { !it.isAnchor }
            .keys
        // Anchor lookup by id, not a window scan per transfer
        // (the window carries every chunk row — see
        // nextAfterImageGroupByKey below).
        val messagesById = if (stickerPackTransfers.isEmpty()) {
            emptyMap()
        } else {
            state.messages.associateBy { it.id }
        }
        val effective = stickerPackTransfers.values
            .filter { it.isAnchor }
            .mapNotNull { ui ->
                val ext = ui.transfer.mediaExtension ?: return@mapNotNull null
                if (ext !in com.relay.sms.data.stickers.PHOTO_EXTENSIONS) {
                    return@mapNotNull null
                }
                val anchor = messagesById[ui.transfer.anchorMessageId]
                    ?: return@mapNotNull null
                val mime = when (ext) {
                    "jpg", "jpeg" -> "image/jpeg"
                    "png" -> "image/png"
                    "webp" -> "image/webp"
                    "gif" -> "image/gif"
                    "heic" -> "image/heic"
                    "heif" -> "image/heif"
                    else -> return@mapNotNull null
                }
                val reassembled = java.io.File(
                    context.cacheDir,
                    "chunked_media/${ui.transfer.transferId}.$ext",
                )
                // Complete but still reassembling in the
                // background — or reassembled to a file this
                // phone cannot decode: show the thumbnail
                // itself, never a grey placeholder tile over
                // the stack front (Kristin 2026-12-04 grey
                // front; again 2026-12-06).
                val file = chunkedDisplayFile(
                    reassembled,
                    java.io.File(
                        context.cacheDir,
                        "chunked_media/${ui.transfer.transferId}.thumb.jpg",
                    ),
                    ext,
                ) ?: reassembled
                anchor.id to anchor.copy(
                    // Caption/reaction ride the leader chunk;
                    // position and pill time ride the first
                    // chunk (original received date — a late
                    // completion must not re-date to Today).
                    body = ui.leaderMessage.body,
                    reactionEmoji = ui.leaderMessage.reactionEmoji,
                    reactionByAddress = ui.leaderMessage.reactionByAddress,
                    reactionIsOwn = ui.leaderMessage.reactionIsOwn,
                    date = ui.leaderMessage.date,
                    status = ui.lastMessage.status,
                    read = ui.lastMessage.read,
                    readAt = ui.lastMessage.readAt,
                    attachments = listOf(
                        com.relay.sms.domain.model.Attachment(
                            id = ui.chunkAttachments.firstOrNull()?.id ?: anchor.id,
                            messageId = anchor.id,
                            mimeType = mime,
                            fileName = file.name,
                            sizeBytes = file.length(),
                            localUri = file.absolutePath,
                            width = null,
                            height = null,
                            durationMs = null,
                        ),
                    ),
                )
            }
            .toMap()
        // Still sending/receiving chunked photos: a lone one
        // stays out of a finished stack until it finishes,
        // while a multi-photo batch stacks together with its
        // count + aggregate bar (Kristin 2026-12-26). A failed
        // chunk keeps its photo in flight so the retry is
        // never hidden inside a finished stack; the last
        // chunk still PENDING means the send is not done even
        // though every chunk row exists.
        val inFlightIds = stickerPackTransfers.values
            .filter { ui ->
                ui.isAnchor &&
                    ui.transfer.anchorMessageId in effective &&
                    (
                        !ui.transfer.complete ||
                            ui.failedChunkCount > 0 ||
                            ui.lastMessage.status == Message.Status.PENDING
                        )
            }
            .map { it.transfer.anchorMessageId }
            .toSet()
        computeImageGroups(
            state.messages,
            breakBeforeIndices = e2eNoticePlacement.before
                .mapIndexedNotNull { index, notices -> index.takeIf { notices.isNotEmpty() } }
                .toSet(),
            hiddenIds = hiddenIds,
            effectiveMessages = effective,
            inFlightIds = inFlightIds,
        )
    }
    // Aggregate chunk progress per collapsed stack that still
    // has an incomplete chunked member: key -> (parts, total,
    // incoming, front preview file).
    val chunkedGroupProgress = remember(imageGroups, stickerPackTransfers) {
        imageGroups.values.distinctBy { it.key }.mapNotNull { group ->
            val memberUis = group.members.mapNotNull { member ->
                stickerPackTransfers[member.id]?.takeIf { it.isAnchor }
            }
            val transfers = memberUis.map { it.transfer }
                .filter { it.mediaExtension != null }
            if (transfers.isEmpty()) return@mapNotNull null
            val front = transfers.firstOrNull()
            val back = transfers.lastOrNull()
            val incomplete = transfers.filter { !it.complete }
            group.key to ChunkedGroupProgress(
                parts = transfers.sumOf { it.parts.size },
                total = transfers.sumOf { it.total },
                transferBytes = com.relay.sms.stickers.HdTransferBytes(
                    transferredBytes = memberUis.sumOf {
                        it.transferBytes.transferredBytes
                    },
                    totalBytes = memberUis.sumOf { it.transferBytes.totalBytes },
                ),
                incoming = transfers.any { it.incoming },
                frontPreview = front?.let {
                    java.io.File(
                        context.cacheDir,
                        "chunked_media/${it.transferId}.${it.mediaExtension}",
                    )
                },
                frontThumb = front?.let {
                    java.io.File(
                        context.cacheDir,
                        "chunked_media/${it.transferId}.thumb.jpg",
                    )
                },
                backPreview = back?.let {
                    java.io.File(
                        context.cacheDir,
                        "chunked_media/${it.transferId}.${it.mediaExtension}",
                    )
                },
                backThumb = back?.let {
                    java.io.File(
                        context.cacheDir,
                        "chunked_media/${it.transferId}.thumb.jpg",
                    )
                },
                complete = incomplete.isEmpty(),
                expired = incomplete.isNotEmpty() && incomplete.all { transfer ->
                    transfer.incoming &&
                        System.currentTimeMillis() -
                        memberUis.first { it.transfer == transfer }.lastMessage.date >
                        CHUNKED_RECEIVING_EXPIRY_MS
                },
                members = memberUis.map { ui ->
                    ui.transfer.leaderMessageId to setOf(ui.transfer.transferId)
                },
                cancelRequests = memberUis
                    .filter { ui ->
                        ui.transfer.mediaExtension != null &&
                            (!ui.transfer.complete || ui.failedChunkCount > 0)
                    }
                    .map { ui ->
                        com.relay.sms.stickers.chunkedCancelRequest(
                            ui,
                            ui.transfer.mediaExtension ?: "jpg",
                            false,
                        )
                    },
                lastMessage = memberUis.last().lastMessage,
            )
        }.toMap()
    }
    // First visible message after each image group, by group
    // key — precomputed once per window. The item scope used
    // to find it per group item with an indexOfFirst scan plus
    // a drop() copy of the whole window; with the window now
    // counting visible units, an HD thread's window carries
    // every chunk row, so that per-item scan ran over
    // hundreds of rows on every recomposition during the
    // open/close slide (Kristin 2026-12-06, laggy open).
    val nextAfterImageGroupByKey = remember(
        state.messages,
        imageGroups,
        stickerPackTransfers,
    ) {
        if (imageGroups.isEmpty()) {
            emptyMap()
        } else {
            val indexById = state.messages.withIndex()
                .associate { (index, message) -> message.id to index }
            imageGroups.values.distinctBy { it.key }.associate { group ->
                val lastIndex = indexById[group.last.id]
                group.key to lastIndex?.let { start ->
                    var candidate: Message? = null
                    for (index in start + 1 until state.messages.size) {
                        val message = state.messages[index]
                        if (
                            stickerPackTransfers[message.id]?.isAnchor != false &&
                            imageGroups[message.id]?.key != group.key
                        ) {
                            candidate = message
                            break
                        }
                    }
                    candidate
                }
            }
        }
    }
    var expandedImageGroups by remember(conversationId) {
        mutableStateOf<Set<Long>>(emptySet())
    }
    // Multi-select: the selected bubbles expanded to the
    // messages an action acts on (stack members, sticker
    // leader), chronological. Empty while selection is off.
    val selectedMessages = remember(
        selectedMessageIds,
        state.messages,
        imageGroups,
        expandedImageGroups,
        stickerPackTransfers,
    ) {
        resolveSelectedMessages(
            selectedIds = selectedMessageIds ?: emptySet(),
            messages = state.messages,
            imageGroups = imageGroups,
            expandedImageGroups = expandedImageGroups,
            stickerPackTransfers = stickerPackTransfers,
        )
    }
    // The group currently revealing from a tap, and its
    // progress (0 → 1). The member items read the progress
    // and grow/slide out of the deck staggered (see
    // [imageGroupReveal] and [imageGroupMemberExpandFraction]),
    // height-animated with a per-frame leader anchor.
    // Round 3's final-height transform-only expansion threw
    // large groups to their bottom and opened E2E groups
    // upward (Kristin 2026-12-06); the prior height motion
    // was almost perfect, so it is restored with the flash
    // fixes kept: phase 1 skipped when already at the top,
    // leader slot height interpolated, departing captions
    // shrinking while the leader caption grows into place.
    //
    // Expansion sequence (Kristin 2026-12-02, reaffirmed
    // 2026-12-04): tapping a stack first scrolls it smoothly
    // to the top of the screen (one animateScrollToItem, in
    // expandImageGroup below; skipped when already there),
    // THEN the rest reveal below it, pushing the thread
    // down — she ends at the top photo and scrolls down
    // through the rest.
    var expandingImageGroupKey by remember(conversationId) {
        mutableStateOf<Long?>(null)
    }
    var expandingImageGroupProgress by remember(conversationId) {
        mutableStateOf<Animatable<Float, AnimationVector1D>?>(null)
    }
    // Round 43 — the trailing E2E notice item (notices newer than
    // every message) renders BELOW the newest message, so it leads
    // the reversed list at index 0 when present and the messages
    // shift by one. Round 67 — the typing row leads too, below the
    // notices when both show: it is the first item (index 0) while
    // someone types. Round 71 item 21 — the inline scheduled
    // bubbles lead as well, between the typing row and the notices
    // (latest fire time lowest, closest to the bottom): they are
    // future-dated, so they sit below the newest message with the
    // notices, and the typing row — live activity — stays the
    // bottom-most item. [leadingItemCount] is the combined shift —
    // the newest message's LazyColumn index — and
    // [ThreadListIndexing] maps between chronological message
    // indices and LazyColumn indices through it, so the search/pin
    // jumps, the sticky date pill, the gradient and the at-bottom
    // check all keep working with the extra items in place.
    val trailingNoticeCount = if (e2eNoticePlacement.trailing.isNotEmpty()) 1 else 0
    val typingItemCount =
        if (state.isPeerTyping || state.typingSenderNames.isNotEmpty()) 1 else 0
    val scheduledItems = remember(state.pendingScheduled) {
        ScheduledInline.scheduledFeedOrder(state.pendingScheduled)
    }
    val scheduledItemCount = scheduledItems.size
    // An oversized video compressing for HD sending leads too:
    // its tile sits below the newest message (above the typing
    // row, which stays bottom-most) until the HD card takes over.
    val compressingItemCount = if (state.compressingVideo != null) 1 else 0
    // Instant bubbles lead too (Kristin 2026-12-09): one tile per
    // media / sticker send whose real row has not landed. The
    // compressing-video tile covers its own send while it shows,
    // so that send's instant tile hides behind it.
    val visibleOptimisticSends = state.optimisticSends.filterNot { send ->
        send.previewFile != null &&
            send.previewFile == state.compressingVideo?.file
    }
    val leadingItemCount = trailingNoticeCount + typingItemCount +
        scheduledItemCount + compressingItemCount +
        visibleOptimisticSends.size
    val messageCount = state.messages.size
    val expansionDensity = LocalDensity.current
    fun expandImageGroup(key: Long) {
        if (key in expandedImageGroups) return
        val chronoIndex = state.messages.indexOfFirst { it.id == key }
        if (chronoIndex < 0) return
        // Warm every member's thumbnail into the shared image
        // cache during the scroll-to-top phase below, so the
        // reveal shows decoded photos instead of dark fallback
        // tiles flashing inside the expansion (Kristin
        // 2026-12-05). The group's effective attachments are
        // the reassembled cache photos for an HD group, the
        // stored parts for a plain MMS group — either way the
        // exact files the expanded members render.
        imageGroups[key]?.let { group ->
            preloadImageGroupAttachments(context, group.attachments)
        }
        val lazyIndex = ThreadListIndexing.lazyIndexForMessage(
            chronoIndex,
            messageCount,
            leadingItemCount,
        )
        val leaderInfo = listState.layoutInfo.visibleItemsInfo
            .firstOrNull {
                it.key == key ||
                    it.key == state.landedOptimisticKeys[key]
                        ?.let { tileId -> "optimistic-send-$tileId" }
            }
        val leaderSize = leaderInfo?.size ?: 0
        val bottomContentPaddingPx = bottomBarHeightPx +
            with(expansionDensity) { 24.dp.roundToPx() }
        val viewportHeightPx = listState.layoutInfo.viewportSize.height
        // Where the leader item's top should sit when the group
        // opens: under the header when the stack starts below
        // it (phase 1 slides it up), or exactly where it
        // already is when the photo is already at the top —
        // scrolling then only excursions the bubble above into
        // view and back (Kristin 2026-12-06: the green message
        // above flashed during expansion). Only the furniture
        // ACTUALLY above this leader's photo (day separator,
        // E2E notices, group sender label, row padding) may
        // sit above the header: the old blanket 112dp floor
        // let the photo itself start behind the header when
        // only a separator preceded it (Kristin 2026-12-07).
        // Heights are slight underestimates, so the photo
        // lands at or below the header, never behind it.
        val leaderMessage = state.messages[chronoIndex]
        val previousMessage = state.messages.getOrNull(chronoIndex - 1)
        val noticeCount = e2eNoticePlacement.before.getOrNull(chronoIndex)?.size ?: 0
        val prePhotoDp = 3.dp +
            if (previousMessage == null ||
                !sameDay(previousMessage.date, leaderMessage.date)
            ) {
                58.dp
            } else {
                0.dp
            } +
            42.dp * noticeCount +
            if (state.conversation?.isGroup == true &&
                isFirstOfSenderRun(previousMessage, leaderMessage)
            ) {
                20.dp
            } else {
                0.dp
            }
        val leaderTopPx = leaderInfo?.offset
        val desiredLeaderTopPx = expansionDesiredLeaderTopPx(
            leaderTopPx = leaderTopPx,
            topBarHeightPx = topBarHeightPx,
            prePhotoHeightPx = with(expansionDensity) {
                prePhotoDp.roundToPx()
            },
        )
        // Collapsed leader height, measured: the stack tile
        // plus label/captions. Only a fallback estimate when
        // the leader is somehow not laid out.
        val collapsedLeaderSize = if (leaderSize > 0) {
            leaderSize
        } else {
            val labelDp = if (
                state.conversation?.isGroup == true &&
                state.messages[chronoIndex].isIncoming
            ) {
                22.dp
            } else {
                0.dp
            }
            with(expansionDensity) { (331.dp + labelDp).roundToPx() }
        }
        scope.launch {
            // Phase 1 (Kristin 2026-12-04): the collapsed stack
            // slides smoothly up to the top of the screen first
            // — skipped when it is already there, so the bubble
            // above never excursions into view and back.
            if (leaderTopPx == null || leaderTopPx != desiredLeaderTopPx) {
                runCatching {
                    listState.animateScrollToItem(
                        lazyIndex,
                        expansionScrollOffsetPx(
                            topBarHeightPx = topBarHeightPx,
                            bottomContentPaddingPx = bottomContentPaddingPx,
                            leaderSizePx = collapsedLeaderSize,
                            viewportHeightPx = viewportHeightPx,
                        ) + (desiredLeaderTopPx - topBarHeightPx),
                    )
                }
                delay(EXPAND_PHASE_ONE_MS)
            }
            // Phase 2: the height-animated spill (restored
            // 2026-12-06). Round 3's final-height expansion
            // with an instant pin threw the view to the
            // bottom of the 16-photo SMS group and opened
            // E2E groups upward/backward — the pin's large
            // negative offset cannot be represented by
            // scrollToItem, so the landing was wrong however
            // exact the math. Kristin: the prior motion was
            // almost perfect, only the flashing was wrong.
            // So: members grow/slide out of the deck
            // staggered below the first photo, pushing the
            // thread down; the leader slot interpolates from
            // the stack tile height; departing captions
            // shrink under the leader while the leader
            // caption grows into place by the complementary
            // share (height transfer, no caption pop at
            // settle); and the anchor below re-pins the leader
            // top every frame of the spill, which is what
            // keeps the texts above from dropping beside the
            // first photo.
            val progress = Animatable(0f)
            expandingImageGroupKey = key
            expandingImageGroupProgress = progress
            expandedImageGroups = expandedImageGroups + key
            // Closed-loop anchor: re-pin whenever the leader's
            // measured top drifts from where phase 1 put it,
            // not only when the progress ticks. The old
            // progress-only anchor was cancelled the moment
            // the spill finished, so the last growth below
            // the leader pushed the whole group up
            // uncompensated in the reversed list (Kristin
            // 2026-12-07: group SMS groups jumped up once
            // fully expanded; E2E 1:1 was already perfect).
            // Watching the offset itself absorbs drift as it
            // lands; pinning to the same desired top is a
            // no-op when nothing moved. The caption height
            // itself now transfers during the spill (the
            // leader caption grows as the departing captions
            // shrink), so the frame the progress clears
            // grows nothing and needs no correction.
            val anchorJob = scope.launch {
                snapshotFlow {
                    val leader = listState.layoutInfo.visibleItemsInfo
                        .firstOrNull { item ->
                            item.key == key ||
                                item.key == state.landedOptimisticKeys[key]
                                    ?.let { tileId -> "optimistic-send-$tileId" }
                        }
                    Triple(progress.value, leader?.offset, leader?.size)
                }.collect { (_, leaderOffset, leaderSize) ->
                    if (
                        expansionAnchorNeedsPin(
                            leaderOffsetPx = leaderOffset,
                            desiredLeaderTopPx = desiredLeaderTopPx,
                        )
                    ) {
                        runCatching {
                            listState.scrollToItem(
                                lazyIndex,
                                expansionScrollOffsetPx(
                                    topBarHeightPx = topBarHeightPx,
                                    bottomContentPaddingPx = bottomContentPaddingPx,
                                    leaderSizePx = leaderSize ?: collapsedLeaderSize,
                                    viewportHeightPx = viewportHeightPx,
                                ) + (desiredLeaderTopPx - topBarHeightPx),
                            )
                        }
                    }
                }
            }
            progress.animateTo(
                targetValue = 1f,
                animationSpec = RelayMotion.slowSpatial(),
            )
            if (expandingImageGroupKey == key) {
                expandingImageGroupKey = null
                expandingImageGroupProgress = null
            }
            // Keep the anchor alive through the settle: the
            // reveal modifiers dropping land a frame or two
            // after the progress clears, and the anchor must
            // still be there to absorb any drift.
            repeat(EXPAND_SETTLE_FRAMES) { withFrameNanos { } }
            anchorJob.cancel()
        }
    }
    // The LazyColumn feed, newest first: `asReversed` is a view, not
    // a copy. `itemsIndexed` below maps each position back to its
    // chronological index for separators, notices and neighbours.
    val reversedMessages = remember(state.messages) { state.messages.asReversed() }
    // Media placement animation (stack joins) arms only after
    // the initial window settles: on entry the window loads
    // async and media heights settle over the first frames, so
    // an always-on animateItem springs every visible sticker /
    // photo up into place (Kristin 2026-12-26). Live joins
    // after entry still animate; initial placement is instant.
    var mediaPlacementArmed by remember(conversationId) { mutableStateOf(false) }
    LaunchedEffect(conversationId, state.messages.isNotEmpty()) {
        if (state.messages.isNotEmpty() && !mediaPlacementArmed) {
            delay(MEDIA_PLACEMENT_ARM_DELAY_MS)
            mediaPlacementArmed = true
        }
    }
    // Round 71 item 14 — the viewport-anchored gradient: each
    // visible OUTGOING bubble's colour is interpolated between the
    // gradient's top and bottom colours by its position among the
    // visible outgoing bubbles (topmost visible = top colour,
    // bottommost visible = bottom colour). `derivedStateOf` on the
    // layout info re-applies the gradient as the user scrolls, and
    // on `state.messages` when messages land; with no gradient (or
    // no visible outgoing bubble) the map is empty and every bubble
    // falls back to the solid colour or the default. The list is
    // REVERSED (index 0 = newest = bottom of the screen), so the
    // TOP of the screen is the HIGHEST LazyColumn index — the
    // visible outgoing ids sort by lazy index descending before
    // the interpolation. Incoming bubbles never enter the map
    // (their colour is untouched, as today). The per-bubble ARGB
    // rides the existing `customBubbleColorArgb` parameter — the
    // bubbles need no new parameter (they sit at the Detekt
    // 20-parameter limit) and `resolveBubbleColors` needs no change.
    val gradientColorsByMessageId by remember(leadingItemCount) {
        derivedStateOf {
            val preset = BubbleGradient.byId(state.conversation?.bubbleGradientId)
                ?: return@derivedStateOf emptyMap<Long, Int>()
            val messages = state.messages
            if (messages.isEmpty()) return@derivedStateOf emptyMap<Long, Int>()
            val visibleOutgoingTopToBottom = listState.layoutInfo.visibleItemsInfo
                .mapNotNull { info ->
                    val chronoIndex = ThreadListIndexing.chronoIndexForLazy(
                        info.index,
                        messages.size,
                        leadingItemCount,
                    ) ?: return@mapNotNull null
                    val msg = messages.getOrNull(chronoIndex) ?: return@mapNotNull null
                    if (!msg.isOutgoing) return@mapNotNull null
                    info.index to msg.id
                }
                .sortedByDescending { (lazyIndex, _) -> lazyIndex }
                .map { (_, id) -> id }
            BubbleGradient.colorsForVisibleOutgoing(preset, visibleOutgoingTopToBottom)
        }
    }
    // Feedback round 5 — jump to the current search match. Plain scroll, not
    // animated: a jump can span hundreds of messages, and animateScrollToItem
    // over that distance is visibly choppy (same reason as the first-paint
    // scroll below). A match outside the loaded window loads the window
    // around it first; when that window lands the match gains an index and
    // this effect re-runs to scroll to it.
    LaunchedEffect(threadSearchCurrentMatch) {
        val match = threadSearchCurrentMatch ?: return@LaunchedEffect
        if (match.messageIndex >= 0) {
            // Round 43 — `messageIndex` is chronological; the reversed
            // list needs its LazyColumn index.
            listState.scrollToItem(
                ThreadListIndexing.lazyIndexForMessage(
                    match.messageIndex,
                    messageCount,
                    leadingItemCount,
                ),
            )
        } else {
            searchJumpedOutOfWindow = true
            viewModel.jumpToSearchMatch(match.messageId)
        }
    }
    // Feedback round 5 — jump to the pinned message from the banner. Same
    // shape as the search jump above: when the message is already in the
    // loaded window, scroll to it right away and ring it; when the jump loaded a window
    // around it, this re-runs once the window lands (state.messages is a
    // key) and scrolls then. Plain scroll, not animated — same reason.
    // Tap-to-jump highlight (desktop mirror): the id of the
    // message the last jump landed on. Pin jumps and quote jumps
    // share it (desktop rings the bubble for both), so the state
    // lives above both effects. The bubble ring fades out when
    // the effect below clears it, 1500ms after landing (the
    // desktop timer).
    var jumpHighlightId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(jumpHighlightId) {
        if (jumpHighlightId == null) return@LaunchedEffect
        delay(1500)
        jumpHighlightId = null
    }
    // A jump (pin banner, reply quote) or a search match landing
    // inside a collapsed photo stack opens the stack instantly —
    // no unfold animation, no scroll compensation, the jump's own
    // scroll owns the landing — so the target photo is actually
    // on screen instead of hidden behind the stack.
    LaunchedEffect(jumpHighlightId, imageGroups) {
        val group = jumpHighlightId?.let { imageGroups[it] } ?: return@LaunchedEffect
        if (group.key !in expandedImageGroups) {
            expandedImageGroups = expandedImageGroups + group.key
        }
    }
    LaunchedEffect(threadSearchCurrentMatch?.messageId, imageGroups) {
        val group = threadSearchCurrentMatch?.messageId?.let { imageGroups[it] }
            ?: return@LaunchedEffect
        if (group.key !in expandedImageGroups) {
            expandedImageGroups = expandedImageGroups + group.key
        }
    }
    val pinJumpTarget by viewModel.pinJumpTarget.collectAsStateWithLifecycle()
    LaunchedEffect(pinJumpTarget, state.messages) {
        val target = pinJumpTarget ?: return@LaunchedEffect
        val index = state.messages.indexOfFirst { it.id == target }
        if (index >= 0) {
            // Round 43 — `index` is chronological; the reversed list
            // needs its LazyColumn index.
            listState.scrollToItem(
                ThreadListIndexing.lazyIndexForMessage(
                    index,
                    messageCount,
                    leadingItemCount,
                ),
            )
            jumpHighlightId = target
            viewModel.clearPinJumpTarget()
        }
    }
    // Round 72 — tap-to-jump for reply quotes. Same shape as the
    // pin jump above: when the quoted message is already in the
    // loaded window, scroll to it right away and ring it; when
    // the jump loaded a window around it, this re-runs once the
    // window lands (state.messages is a key) and scrolls then.
    // Plain scroll, not animated — a jump can span hundreds of
    // messages. The ring is the desktop tap-to-jump flash (a 3px
    // brand border around the bubble, [jumpHighlightId]), cleared
    // 1500ms after it lands by the effect above; the target
    // itself is cleared here once scrolled to. A target that never
    // lands (deleted after the tap) simply never scrolls — the
    // ViewModel only sets targets it resolved, so there is nothing
    // to time out here.
    val quoteJumpTarget by viewModel.quoteJumpTarget.collectAsStateWithLifecycle()
    LaunchedEffect(quoteJumpTarget, state.messages) {
        val target = quoteJumpTarget ?: return@LaunchedEffect
        val index = state.messages.indexOfFirst { it.id == target }
        if (index >= 0) {
            listState.scrollToItem(
                ThreadListIndexing.lazyIndexForMessage(
                    index,
                    messageCount,
                    leadingItemCount,
                ),
            )
            jumpHighlightId = target
            viewModel.clearQuoteJumpTarget()
        }
    }
    // Feedback round 5 — after closing a search that jumped away from the
    // tail, come back to the bottom once the tail window is back (not before:
    // scrolling while still anchored would land on the anchor).
    val isWindowAnchored by viewModel.isWindowAnchored.collectAsStateWithLifecycle()
    LaunchedEffect(isWindowAnchored, state.messages, pendingJumpToBottom) {
        if (!pendingJumpToBottom || isWindowAnchored || state.messages.isEmpty()) return@LaunchedEffect
        // Round 43 — the bottom of the reversed list is index 0.
        listState.scrollToItem(0)
        pendingJumpToBottom = false
    }
    // Round 43 — reversed: the bottom of the thread is LazyColumn
    // index 0, and the newest message sits at `leadingItemCount`
    // (0, 1 with a trailing E2E notice item, 1 with the typing
    // row, 2 with both). At the bottom when the lowest visible
    // index is at or below it — the notice item is small, so seeing
    // it means the newest message is visible too. The remember key
    // matters: without it the derived state would capture the first
    // leading count and go stale when a notice appears or
    // disappears, or when typing starts or stops.
    val isAtBottom by remember(leadingItemCount) {
        androidx.compose.runtime.derivedStateOf {
            val first = listState.layoutInfo.visibleItemsInfo.firstOrNull()
            first == null || first.index <= leadingItemCount
        }
    }
    // Round 44 — pre-insertion snapshot of `isAtBottom` for the
    // new-message auto-scroll below: after a new message lands at
    // index 0 the anchor shifts (old index 0 → index 1) and the live
    // derived state already reads false, so the effect must read the
    // value from BEFORE the insertion. Updated whenever the user
    // scrolls (the derived state flips); starts true — the first
    // paint sits at the bottom by layout.
    var wasAtBottom by remember { mutableStateOf(true) }
    LaunchedEffect(isAtBottom) {
        wasAtBottom = isAtBottom
    }
    // Round 43 — the picker-open re-scroll (round 13) is gone: the
    // reversed list is bottom-anchored by layout, so the tail stays
    // visible on its own as the panel grows and the viewport shrinks
    // — the same mechanism that now handles the keyboard.
    // Round 43 — the IME scroll compensation is gone: the frame-locked
    // delta tracker (round 41), the 350ms settle snap and the drag
    // latch (round 42) all existed because the list was top-anchored
    // and every keyboard resize had to be compensated by scroll code.
    // The reversed list is bottom-anchored by layout — the keyboard
    // resize moves the content with it, frame by frame, with no scroll
    // code to drop a delta or fire late. Removing the two snapshotFlow
    // collectors (this one and the pin's) also removes the round-41
    // ANR mechanism for good.
    // The IME inset is still read, but ONLY for the emoji picker's
    // bottom reserve below (`reservedBottomPx`): the panel must not
    // overlap the keyboard. No collector, no timer, no scroll code
    // reads it anymore. (The inset object is stable per window — only
    // its values change — and `WindowInsets.ime` is a @Composable
    // accessor, so it is captured here, once.)
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeBottomPx = imeInsets.getBottom(density)
    // Audit R4 (v1.14.8) — Compteur de messages non-vus apparus pendant que l'user était
    // scrollé vers le haut. Affiche un chip "↓ N nouveau(x)" cliquable en bas-droite.
    // Sans ça, un message arrivait silencieusement et restait invisible.
    //
    // v1.24.0 (finding A) — le suivi se fait par **id**, plus par index. Avec la fenêtre
    // glissante, charger des messages plus anciens les insère EN TÊTE et décale tous les index :
    // une soustraction d'index compterait alors comme "non vus" des messages que l'utilisateur a
    // déjà lus, voire afficherait un nombre absurde. L'id du dernier message vu est stable quoi
    // qu'il arrive à la fenêtre.
    var lastSeenMessageId by remember(conversationId) {
        androidx.compose.runtime.mutableLongStateOf(-1L)
    }
    // Transfers already complete when the reader last sat at the
    // bottom, so a duplicate chunk re-sent later cannot recount
    // a finished image (see unseenMessageCount).
    var seenCompletedTransferKeys by remember(conversationId) {
        mutableStateOf<Set<String>>(emptySet())
    }
    val completedTransferKeys = remember(stickerPackTransfers) {
        completedUnseenTransferKeys(stickerPackTransfers)
    }
    // Chunk rows are not messages: an HD/sticker-pack transfer
    // counts nothing while downloading and one when complete —
    // the raw row difference read "20 new messages" for one HD
    // video (Kristin 2026-12-06).
    val unseenCount = remember(
        state.messages,
        lastSeenMessageId,
        stickerPackTransfers,
        stickerPackTransferState.pendingEncryptedMediaIds,
        seenCompletedTransferKeys,
    ) {
        unseenMessageCount(
            messages = state.messages,
            lastSeenMessageId = lastSeenMessageId,
            transfers = stickerPackTransfers,
            pendingEncryptedMediaIds =
            stickerPackTransferState.pendingEncryptedMediaIds,
            seenCompletedTransferKeys = seenCompletedTransferKeys,
        )
    }
    val newestMessageId = state.messages.lastOrNull()?.id
    LaunchedEffect(isAtBottom, newestMessageId, completedTransferKeys) {
        if (isAtBottom) {
            if (newestMessageId != null) lastSeenMessageId = newestMessageId
            seenCompletedTransferKeys = completedTransferKeys
        }
    }
    // Round 44 — the new-message auto-scroll is BACK. Round 43 deleted
    // it, assuming a new message at index 0 would appear on its own —
    // it does not: LazyColumn preserves the scroll position by ITEM KEY
    // across insertions, so when a new message lands at index 0 the
    // previously-visible bottom item shifts to index 1 and stays put on
    // screen, pushing the new message BELOW the viewport, cut off
    // (device-tested round 43: a just-sent message showed only its top
    // until the user scrolled down). Plain scroll, not animated — same
    // reason as the search/pin jumps. The at-bottom check reads the
    // `wasAtBottom` SNAPSHOT (never the live derived state — see
    // above), and the arrival guard skips deletions: when the newest
    // message is deleted the id changes too, but there is nothing new
    // to reveal, and scrolling then would yank a scrolled-up reader to
    // the bottom. No IME effect here: once the list is at index 0 the
    // reversed list's bottom anchor handles the keyboard-close resize
    // on its own (the IME scroll code round 43 deleted stays deleted).
    var previousNewestId by remember { androidx.compose.runtime.mutableLongStateOf(-1L) }
    // A non-leader chunk arrival updates the leader card's
    // progress in place — scrolling to the zero-height chunk
    // row per part is the thread jumping up/down with each
    // chunk (Kristin 2026-12-03). The leader's own arrival
    // still scrolls, revealing the card once. Classification
    // is an effect key so a chunk classified a frame after
    // arrival still suppresses; the handled id keeps the
    // re-run from scrolling twice.
    val newestIsNonAnchorChunk = newestMessageId?.let { id ->
        stickerPackTransfers[id]?.let { !it.isAnchor }
    } ?: false
    var handledAutoScrollId by remember {
        androidx.compose.runtime.mutableLongStateOf(-1L)
    }
    val latestTransfers = rememberUpdatedState(stickerPackTransfers)
    LaunchedEffect(newestMessageId, newestIsNonAnchorChunk) {
        val newest = state.messages.lastOrNull()
        // Arrived (vs the newest being deleted): the previous newest
        // is still in the list, or there was none yet (first load).
        val arrived = previousNewestId < 0L ||
            state.messages.any { it.id == previousNewestId }
        previousNewestId = newest?.id ?: -1L
        if (!arrived) return@LaunchedEffect
        if (newest == null) return@LaunchedEffect
        if (handledAutoScrollId == newest.id) return@LaunchedEffect
        handledAutoScrollId = newest.id
        if (newestIsNonAnchorChunk) return@LaunchedEffect
        // An incoming encrypted part may be a chunk whose key
        // name has not resolved yet: give classification a
        // beat, then re-check before scrolling. A normal
        // encrypted photo scrolls after the same short beat.
        val soleAttachment = newest.attachments.singleOrNull()
        val maybeChunk = newest.isIncoming && newest.encrypted && soleAttachment != null
        if (
            maybeChunk &&
            com.relay.sms.data.mms.RelayMediaFilename.parse(soleAttachment?.fileName) != null
        ) {
            delay(300)
            val transfer = latestTransfers.value[newest.id]
            if (transfer != null && !transfer.isAnchor) return@LaunchedEffect
        }
        if (
            ThreadListIndexing.shouldAutoScrollToBottom(
                wasAtBottom,
                newest.isOutgoing,
                windowAnchored = isWindowAnchored,
            )
        ) {
            listState.scrollToItem(0)
        }
    }
    // Round 69 — the typing-row auto-scroll. The typing row is a
    // LEADING item (index 0 in the reversed list): when typing starts
    // it appears below the newest message, and LazyColumn preserves
    // the scroll position by item key — so the 3 dots land BELOW the
    // viewport, the same cut-off the round-44 new-message effect
    // fixed, except that effect is keyed on newestMessageId and
    // never fires for typing. Keyed on typingItemCount so it runs
    // only on the 0→1 / 1→0 transitions; the guard scrolls only
    // when typing STARTS, and only when the user was already at the
    // bottom — the `wasAtBottom` SNAPSHOT, same as the new-message
    // effect, never the live derived state. A scrolled-up reader is
    // never yanked down.
    LaunchedEffect(typingItemCount) {
        if (typingItemCount > 0 && wasAtBottom && !isWindowAnchored) {
            listState.scrollToItem(0)
        }
    }
    // The compressing tile is a leading item like the typing
    // row: scroll it into view when compression starts. It is
    // the user's own send, so it always comes into view (the
    // outgoing rule in [ThreadListIndexing.shouldAutoScrollToBottom]).
    LaunchedEffect(compressingItemCount) {
        if (compressingItemCount > 0) {
            listState.scrollToItem(0)
        }
    }
    // Instant media/sticker tiles lead the same way: a just-sent
    // video (or photo/sticker) must come into view on send, not
    // land below the viewport. Growth always scrolls (the user's
    // own send). A tile RETIRING re-pins only when the reader is
    // at the bottom: the tile was the bottom anchor item, and
    // LazyColumn preserves scroll by item key, so its removal
    // can restore the pre-send position for a frame or two —
    // the whole-screen flash on sticker tap-send (Kristin
    // 2026-12-10) — before the real row's auto-scroll lands.
    // The `wasAtBottom` SNAPSHOT guards it, so a reader who
    // scrolled up during the send is never yanked down.
    var previousOptimisticCount by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(visibleOptimisticSends.size) {
        val grew = visibleOptimisticSends.size > previousOptimisticCount
        val shrank = visibleOptimisticSends.size < previousOptimisticCount
        previousOptimisticCount = visibleOptimisticSends.size
        if (grew || (shrank && wasAtBottom)) {
            listState.scrollToItem(0)
        }
    }
    // Round 71 item 21 — the scheduled-bubble auto-scroll: a
    // schedule created while the user is at the bottom (from this
    // thread's schedule dialog, or arriving from a linked device)
    // appears below the newest message, and LazyColumn preserves
    // the scroll position by item key — so without this it would
    // land BELOW the viewport, the same cut-off the round-44
    // new-message effect fixed. Keyed on the count, but only a
    // GROWTH scrolls: a cancel shrinks the count and must not yank
    // the reader down. Same `wasAtBottom` SNAPSHOT guard as the
    // typing effect — a scrolled-up reader is never yanked down.
    var previousScheduledCount by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(scheduledItemCount) {
        val grew = scheduledItemCount > previousScheduledCount
        previousScheduledCount = scheduledItemCount
        if (grew && wasAtBottom && !isWindowAnchored) {
            listState.scrollToItem(0)
        }
    }
    // Round 43 — the tail pin is gone: in the reversed list the tail
    // is anchored to the bottom by layout, so a bubble growing (a link
    // preview or image loading in) pushes OLDER content up, never the
    // newest message down — the cut-off tail the pin recovered from
    // cannot happen. Removing its snapshotFlow collector also removes
    // the last half of the round-41 ANR mechanism.

    // Round 43 — the explicit re-anchor is gone: loading older
    // messages APPENDS to the reversed feed (older = higher
    // LazyColumn indices), so existing items never shift and the
    // view stays put on its own — no anchor to capture or restore.

    // Feedback round 5 — auto-load older messages on scroll-up (replaces the
    // "Load older messages" button). Round 43 — reversed: the topmost
    // visible item has the HIGHEST LazyColumn index, so "near the top"
    // is the last visible item within [AUTO_LOAD_TOP_THRESHOLD] of the
    // last item (the oldest loaded message). Loading older APPENDS to
    // the reversed feed, so no anchor is captured or restored — the
    // view stays put on its own.
    //
    // Guards: [ThreadViewModel.loadOlder] is a no-op while a load is in flight
    // or when fully loaded, so a fast fling cannot stack loads. The first
    // paint sits at the bottom (index 0) by layout, so it never fires a
    // spurious load that would defeat the 50-message first window. Once a
    // load lands, the user sits ~200 items from the top, so the trigger
    // goes quiet until they scroll up again.
    val nearTop by remember {
        androidx.compose.runtime.derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            last != null && last.index >= info.totalItemsCount - 1 - AUTO_LOAD_TOP_THRESHOLD
        }
    }
    // Only a genuine user scroll paginates: `nearTop` alone can
    // become true on a live update (an incoming HD chunk, sticker
    // or group part re-laying out a short/grouped feed) with no
    // gesture at all, which used to fire a page load — and flash
    // the "Loading messages" pill — on every chunk arrival.
    val isScrollInProgress = listState.isScrollInProgress
    LaunchedEffect(nearTop, state.hasMoreMessages, state.isLoadingOlder, isScrollInProgress) {
        // The guard lives in a plain `val`, not in the `if` condition,
        // so the condition itself stays simple (Detekt ComplexCondition).
        val canLoad = shouldAutoLoadOlder(
            nearTop = nearTop,
            hasMore = state.hasMoreMessages,
            isLoadingOlder = state.isLoadingOlder,
            isScrollInProgress = isScrollInProgress,
        )
        if (!canLoad) {
            return@LaunchedEffect
        }
        viewModel.loadOlder()
    }
    // Anchored jump window (search/pin/quote landing): page NEWER
    // messages in as the user scrolls DOWN below the match for
    // context. Reversed list: the newest loaded row is the lowest
    // LazyColumn index, so "near the bottom" is the first visible
    // item within the threshold of index 0. The widened rows land
    // below the reading position; existing items keep their keys,
    // so the view (and the flash) stays put. Same genuine-scroll
    // rule as older paging — merely landing on the match, whose
    // below-context already fills the screen bottom, must not page.
    val nearBottom by remember {
        androidx.compose.runtime.derivedStateOf {
            val first = listState.layoutInfo.visibleItemsInfo.firstOrNull()
            first != null && first.index <= AUTO_LOAD_TOP_THRESHOLD
        }
    }
    LaunchedEffect(
        nearBottom,
        state.hasMoreNewerMessages,
        state.isLoadingNewer,
        isScrollInProgress,
    ) {
        val canLoad = shouldAutoLoadNewer(
            nearBottom = nearBottom,
            hasMoreNewer = state.hasMoreNewerMessages,
            isLoadingNewer = state.isLoadingNewer,
            isScrollInProgress = isScrollInProgress,
        )
        if (!canLoad) {
            return@LaunchedEffect
        }
        viewModel.loadNewer()
    }
    // The pill itself is delayed: a genuine page load that lands
    // quickly never flashes it; only a load still running after
    // the delay shows it. Phone and tablet share this screen.
    var showLoadingOlderPill by remember { mutableStateOf(false) }
    LaunchedEffect(state.isLoadingOlder) {
        if (state.isLoadingOlder) {
            kotlinx.coroutines.delay(LOADING_OLDER_PILL_DELAY_MS)
            showLoadingOlderPill = true
        } else {
            showLoadingOlderPill = false
        }
    }

    // v1.28.3 (F21) — gabarits resolus au niveau COMPOSABLE, et non via `LocalContext` dans le
    // collecteur : un `Context` capture dans une lambda non composable ne suit pas les changements
    // de configuration. Meme parti pris que `ScheduledMessagesScreen`, ou le commentaire d'origine
    // de cette regle est ecrit.
    val partialFmt = stringResource(R.string.send_partial)
    val partialBlockedFmt = stringResource(R.string.send_partial_blocked)
    // Round 55 CI lint fix — the send-error labels, hoisted like the
    // partial-send templates above: a `context.getString` in the
    // event collector below fails the build (LocalContextGetResourceValueCall).
    val sendErrorRecipientBlocked = stringResource(R.string.error_send_recipient_blocked)
    val sendErrorOwnNumberMissing = stringResource(R.string.error_send_own_number_missing)
    val sendErrorClientOffline = stringResource(R.string.error_send_client_offline)
    val sendErrorClientMedia = stringResource(R.string.error_send_client_media)
    val sendErrorClientMmsCapReached = stringResource(R.string.snack_thread_attach_cap_reached)
    val sendErrorClientPhotoPrepare = stringResource(R.string.error_send_client_photo_prepare)
    val sendErrorMmsRetryUnsupported = stringResource(R.string.error_retry_mms_unsupported)
    val sendErrorGroupEchoRetryUnsupported = stringResource(R.string.error_retry_group_echo)
    val sendErrorFailed = stringResource(R.string.error_send_failed)
    // Round 55 CI lint fix #2 — the same rule, second round: the
    // provider-sheet lambdas below are passed directly to a composable,
    // so a `context.getString` inside them fails the build too
    // (LocalContextGetResourceValueCall). The val-assigned `onSmartAction`
    // lambda above is NOT flagged — only direct-argument lambdas are.
    val noAppLabel = stringResource(R.string.smart_action_no_app)
    val detailsShareLabel = stringResource(R.string.details_action_share)
    val detailsShareFailedLabel = stringResource(R.string.details_share_failed)
    val groupLeaveFailedLabel = stringResource(R.string.group_leave_failed)
    // Round 74 CI lint fix — the custom-sticker failure labels, hoisted like the
    // send-error labels above: the picker lambdas below are passed directly to a
    // composable, so a `context.getString` inside them fails the build
    // (LocalContextGetResourceValueCall).
    val stickerTooLarge = stringResource(R.string.sticker_too_large)
    val stickerOverPartsCap = stringResource(R.string.sticker_over_parts_cap)
    val stickerInviteAction = stringResource(R.string.sticker_invite_action)
    val stickerSendFailed = stringResource(R.string.sticker_send_failed)

    // Round 57 — WRITE_CONTACTS for a locally picked avatar: the
    // ViewModel asks via Event.RequestContactsWritePhoto (the
    // Relay-local avatar is already saved); a grant retries the
    // write-back, a denial keeps Relay-local and says so. Asked
    // here, at pick time — never at launch.
    val contactsWritePermission = rememberPermissionState(Manifest.permission.WRITE_CONTACTS) { granted ->
        if (granted) viewModel.retryPendingPhotoWriteBack() else viewModel.onContactsWriteDenied()
    }

    LaunchedEffect(Unit) {
        viewModel.onConversationOpened()
        viewModel.events.collect { e ->
            when (e) {
                // v1.3.7 — branche le `isError` du Event vers le `SnackbarVisuals` custom
                // pour que le `SnackbarHost` ci-dessous puisse colorer rouge vs slate-blue.
                is ThreadViewModel.Event.ShowSnackbar -> snackbarHost.showSnackbar(
                    RelaySnackbarVisuals(message = e.message, isError = e.isError),
                )
                is ThreadViewModel.Event.RequestContactsWritePhoto ->
                    contactsWritePermission.launchPermissionRequest()
                is ThreadViewModel.Event.PdfReady -> {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_STREAM, e.uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching { context.startActivity(Intent.createChooser(shareIntent, "PDF")) }
                    snackbarHost.showSnackbar(context.getString(R.string.thread_export_success, e.pages))
                }
                // v1.3.7 — un échec d'envoi est par définition une erreur → rouge.
                //
                // v1.28.3 (F21) — le refus pour cause de blocage se dit à part. « Échec de
                // l'envoi » laisserait croire à une panne passagère, alors que rien ne repartira
                // tant que l'utilisateur n'aura pas débloqué le numéro qu'il a lui-même bloqué.
                is ThreadViewModel.Event.SendError -> snackbarHost.showError(
                    when (e.error) {
                        is AppError.RecipientBlocked -> sendErrorRecipientBlocked
                        // Group-send own-number fix — the fail-fast for a group send with
                        // no number on file: the user must set it in Settings → Sending,
                        // and a generic "Failed to send" would send them retrying a send
                        // that cannot succeed until they do.
                        is AppError.OwnNumberMissing -> sendErrorOwnNumberMissing
                        // Client mode C3/C5 — the linked phone could
                        // not be reached (offline), or the send was
                        // a scheduled media send (still unsupported
                        // — the schedule frame has no attachments
                        // field): both say so, instead of a generic
                        // "Failed to send". A media send that
                        // exceeded the phone's MMS budget says so
                        // with the phone's own words, and a photo
                        // that could not be prepared says so too.
                        is AppError.ClientOffline -> sendErrorClientOffline
                        is AppError.ClientMediaUnsupported -> sendErrorClientMedia
                        is AppError.ClientMmsCapReached -> sendErrorClientMmsCapReached
                        is AppError.ClientPhotoPrepareFailed -> sendErrorClientPhotoPrepare
                        // Round 63 — le renvoi MMS 1-à-1 existe désormais ; ce refus ne
                        // couvre plus que les MMS non reconstructibles (pièce jointe
                        // disparue, chiffré non re-chiffrable). Le dire vaut mieux qu'un
                        // « Échec » qui fait recommencer.
                        is AppError.MmsRetryUnsupported -> sendErrorMmsRetryUnsupported
                        is AppError.GroupEchoRetryUnsupported -> sendErrorGroupEchoRetryUnsupported
                        else -> sendErrorFailed
                    },
                )
                // v1.28.3 (F21) — envoi partiel. Rouge aussi : quelque chose n'est pas arrivé,
                // et le message est d'autant plus nécessaire que le brouillon, lui, a bien été
                // effacé. Le motif « bloqué » est dit à part, parce qu'il n'appelle pas la même
                // action — attendre le réseau ne débloquera personne.
                is ThreadViewModel.Event.PartialSend -> snackbarHost.showError(
                    if (e.blocked > 0 && e.failed == 0) {
                        partialBlockedFmt.format(e.sent, e.blocked)
                    } else {
                        partialFmt.format(e.sent, e.failed + e.blocked)
                    },
                )
                is ThreadViewModel.Event.OpenAddContact -> {
                    val intent = Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
                        type = ContactsContract.Contacts.CONTENT_ITEM_TYPE
                        putExtra(ContactsContract.Intents.Insert.PHONE, e.rawNumber)
                    }
                    runCatching { context.startActivity(intent) }
                }
                is ThreadViewModel.Event.OpenEditContact -> {
                    // Round 42 — ACTION_EDIT + the contact URI: the
                    // editor opens on THAT person's card, not the
                    // contacts list (see ContactIntents.editContact).
                    ContactIntents.editContact(context, e.contactId)
                }
                is ThreadViewModel.Event.OpenCreateContact -> {
                    // Fiche vierge pré-remplie (ACTION_INSERT) — évite le sélecteur système
                    // et le défilement jusqu'à "créer un nouveau contact".
                    ContactIntents.createContact(context, e.rawNumber)
                }
                is ThreadViewModel.Event.OpenDialer -> {
                    val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(e.rawNumber)}"))
                    runCatching { context.startActivity(intent) }
                }
                // Disappearing messages — an encrypted timer
                // change was refused and nothing changed locally:
                // say why in a dialog, not a passing snackbar.
                is ThreadViewModel.Event.DisappearingUpdateNeeded ->
                    disappearingUpdateNeededOpen = true
                is ThreadViewModel.Event.DisappearingFailed ->
                    disappearingFailedOpen = true
            }
        }
    }

    // Client mode — tablet calls: a dial that did not go through
    // explains itself in the thread's snackbar (the phone's
    // permission case says so — a generic failure would send the
    // user retrying a dial that cannot succeed until it is fixed).
    // A dial that went through needs no snackbar: the status row
    // below the header shows it instead.
    // Hoisted (not `context.getString` in the effect): `LocalContext.current`
    // reads are not configuration-aware, and lint fails the build on them
    // inside a `LaunchedEffect` (LocalContextGetResourceValueCall).
    val dialOfflineLabel = stringResource(R.string.client_call_dial_offline)
    val dialNoPermissionLabel = stringResource(R.string.client_call_dial_no_permission)
    val dialFailedLabel = stringResource(R.string.client_call_dial_failed)
    LaunchedEffect(clientCallViewModel) {
        clientCallViewModel.events.collect { event ->
            val failed = event as? ClientCallViewModel.Event.DialFailed ?: return@collect
            snackbarHost.showSnackbar(
                when (failed.reason) {
                    ClientCallViewModel.DialFailure.Offline -> dialOfflineLabel

                    ClientCallViewModel.DialFailure.NoPermission -> dialNoPermissionLabel

                    ClientCallViewModel.DialFailure.Failed -> dialFailedLabel
                },
            )
        }
    }

    // v1.28.3 — la règle de titre vit sur le modèle (nom choisi > nom résolu > numéros).
    // Feedback round 10 — the header title is the phone number itself for a
    // 1-to-1 non-contact, so it is formatted for display (`(xxx) xxx-xxxx`).
    // Names and group titles pass through unchanged; the stored number is
    // never modified.
    // Round 74 — the pushed display name fills a 1:1 thread
    // whose peer is not a contact (`displayName` null): the
    // contact name, when present, is already the title and is
    // never overridden here. The pushed name rides the same
    // `formatPhoneNumberForDisplay` call (a name passes through
    // it unchanged — only number-like text is reformatted).
    // The ViewModel already applied the address-book toggle:
    // peerDisplayName is set only when the pushed name may win.
    val peerName = state.peerDisplayName?.takeIf {
        state.conversation?.isGroup != true
    }
    // A group's recomposed title (member names under the
    // address-book toggle) replaces the stored contact-joined
    // name — unless the group has a custom name, which is the
    // title either way and keeps the recomposed names for the
    // members line below.
    val groupName = state.groupDisplayName?.takeIf {
        state.conversation?.isGroup == true &&
            state.conversation?.customName.isNullOrBlank()
    }
    val title = (peerName ?: groupName ?: state.conversation?.title.orEmpty())
        .formatPhoneNumberForDisplay()
    // Round 71 — the members line under a NAMED group's title ("Mark,
    // Michelle, (467) 46..."): the same joined names/numbers the
    // header shows when the group has no name (see
    // [namedGroupMembersLine]). Null everywhere else — the header
    // shows the number (1:1) or nothing (unnamed group) as today.
    val groupMembersLine = remember(state.conversation, state.groupDisplayName) {
        namedGroupMembersLine(state.conversation, state.groupDisplayName)
    }
    // v1.23.x — numéro en sous-titre de l'en-tête pour une conversation 1-to-1 QUI A un nom de
    // contact (sinon le titre EST déjà le numéro, inutile de le répéter). Permet de voir tout de
    // suite quel numéro on a ouvert (ex. distinguer un numéro FR d'un numéro étranger).
    val headerSubtitleNumber = state.conversation
        ?.takeIf { it.displayName != null && it.addresses.size == 1 }
        ?.addresses?.firstOrNull()?.raw?.formatPhoneNumberForDisplay()
    // Round 67 — last active / presence: the header status for a
    // Relay-to-Relay (1:1 ENCRYPTED) conversation — "Active now"
    // or "Last seen …" — which replaces the number below the name.
    // Null everywhere else, and the number shows as today.
    // Round 72 — group presence: the per-member status ("Alice
    // is active" / "Alice · Last seen 5 mins ago") replaces the
    // members line on an encrypted group thread. Both resolvers
    // run unconditionally (a conditional composable call would
    // shift the slot table); the 1:1 status wins when set, and
    // the group one is null outside groups.
    val peerPresenceStatus = rememberPresenceStatus(state.peerPresence)
    val groupPresenceStatus = rememberGroupPresenceStatus(state.groupPresence)
    // Direct extras marker (measurement slice; Kristin designs
    // the final network indicator): "Active now · Direct"
    // while the 1:1 data channel is live. Messages/media are
    // still SMS/MMS — only typing/presence/read ride direct.
    val directLabel = stringResource(R.string.direct_extras_indicator)
    val presenceStatus = (peerPresenceStatus ?: groupPresenceStatus)?.let { status ->
        if (state.directExtrasConnected) {
            status.copy(text = "${status.text} · $directLabel")
        } else {
            status
        }
    }
    val canCall = state.conversation?.addresses?.size == 1
    // The one call path, shared by the header button and the
    // Details action row: tablet dials through the hub, hub
    // mode opens the system dialer.
    val callCurrentContact: () -> Unit = {
        if (state.isClientMode) {
            state.conversation?.addresses?.firstOrNull()?.raw?.let {
                clientCallViewModel.dial(it)
            }
        } else {
            viewModel.requestCall()
        }
    }

    // Client mode — tablet calls: the outgoing call for THIS
    // thread (matched on the normalized number), for the status row
    // floating over the list. An incoming call never renders here —
    // the AppRoot dropdown owns it. The last value is remembered so
    // the row's exit animation has something to draw (the pinned
    // banner's `lastPinned` pattern).
    val outgoingCall = clientCall?.takeIf { call ->
        !call.incoming && state.conversation?.addresses?.any {
            it.normalized == PhoneAddress.of(call.number).normalized
        } == true
    }
    var lastOutgoingCall by remember { mutableStateOf<ClientCallState?>(null) }
    if (outgoingCall != null) lastOutgoingCall = outgoingCall

    // #8 contextual reply — index messages by id so each bubble can resolve its quoted target
    // in O(1) during recomposition. `remember(state.messages)` cap rebuilds to the actual list
    // identity changes (the Flow emits a fresh list when Room invalidates, but pure UI ticks
    // — playback ticker, draft typing — do not re-run this).
    val youLabel = stringResource(R.string.chat_you)
    val deletedLabel = stringResource(R.string.thread_reply_deleted)
    // Hoisted (not `context.getString` in the `onMicPermissionDenied` lambda):
    // `LocalContext.current` reads are not configuration-aware, and lint fails
    // the build on them inside a lambda passed to a composable.
    val voicePermissionDenied = stringResource(R.string.voice_permission_denied)
    val messageById = remember(state.messages) {
        state.messages.associateBy { it.id }
    }

    // Round 71 item 18 — the quote names its ACTUAL sender
    // ([replyQuoteSenderLabel]): in a group the per-sender name
    // from [state.memberNames], never the conversation name (the
    // old code used the conversation's display name, so every
    // group quote was labelled with the group name); outgoing
    // targets are always "You".
    fun previewOf(tgt: Message): ReplyQuotePreview = ReplyQuotePreview(
        senderLabel = replyQuoteSenderLabel(
            isOutgoing = tgt.isOutgoing,
            isGroup = state.conversation?.isGroup == true,
            targetAddress = tgt.address,
            memberNames = state.memberNames,
            conversationDisplayName = state.conversation?.displayName,
            youLabel = youLabel,
        ),
        body = hideSignalPackLink(tgt.body).take(140),
        isFromSelf = tgt.isOutgoing,
    )
    // v1.24.0 (finding A) — avec la fenêtre glissante, la cible d'une citation peut être hors
    // de la tranche chargée. Sans ce repli, la bulle afficherait « message supprimé » alors que
    // le message existe toujours. Les cibles manquantes sont résolues une fois, à la demande.
    val missingQuoteIds = remember(state.messages, state.quotedOutsideWindow) {
        state.messages.mapNotNull { it.replyToMessageId }
            .filterTo(mutableSetOf()) { it !in messageById && it !in state.quotedOutsideWindow }
    }
    LaunchedEffect(missingQuoteIds) {
        if (missingQuoteIds.isNotEmpty()) viewModel.ensureQuotedResolved(missingQuoteIds)
    }
    // Item 7 — a reply whose target is missing (never arrived in
    // this thread, or deleted after resolving) still shows its
    // quote from the stored snapshot instead of "message deleted".
    // The snapshot has no tap-to-jump target — the jump needs the
    // id, and that is the second step, not built here — so the
    // quote renders non-tappable (the `quoteTap` below keys on
    // the id). The sender label resolves from the snapshot sender
    // when known (outgoing when the sender is none of the
    // conversation's addresses — our own number never appears in
    // them); unknown falls back to the conversation name (the
    // pre-round-71 behaviour) — the quote text is what matters on
    // this path.
    fun snapshotPreview(msg: Message): ReplyQuotePreview? {
        val text = msg.replyQuoteText ?: return null
        val sender = msg.replyQuoteSender
        val senderNormalized = sender?.let { PhoneAddress.of(it).normalized }
        val isOutgoing = senderNormalized != null &&
            state.conversation?.addresses?.none { it.normalized == senderNormalized } == true
        val label = if (sender != null) {
            replyQuoteSenderLabel(
                isOutgoing = isOutgoing,
                isGroup = state.conversation?.isGroup == true,
                targetAddress = sender,
                memberNames = state.memberNames,
                conversationDisplayName = state.conversation?.displayName,
                youLabel = youLabel,
            )
        } else {
            state.conversation?.displayName ?: "—"
        }
        return ReplyQuotePreview(
            senderLabel = label,
            body = hideSignalPackLink(text),
            isFromSelf = isOutgoing,
        )
    }
    fun previewFor(msg: Message): ReplyQuotePreview? {
        val tgtId = msg.replyToMessageId
        if (tgtId != null) {
            val tgt = messageById[tgtId] ?: state.quotedOutsideWindow[tgtId]
            if (tgt != null) return previewOf(tgt)
            return snapshotPreview(msg)
                ?: ReplyQuotePreview(senderLabel = "—", body = deletedLabel, isFromSelf = false)
        }
        return snapshotPreview(msg)
    }

    // Round 72 — floating composer + glass fade: the custom
    // background covers the WHOLE thread (header and composer
    // included), not just the message list, so the bars float
    // over it instead of cutting it off. The bars draw their own
    // glass over the
    // background (see [GlassBarBackground]). The base colour is
    // the theme background, so a thread with no custom
    // background looks exactly as before.
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
        )
        ThreadBackground(
            background = threadBackground,
            imageFile = backgroundImageFile,
            modifier = Modifier.fillMaxSize(),
        )

        // Round 73 — the list fills the whole screen (see the
        // contentPadding below) and the header + composer overlay
        // it as floating glass bars, so messages scroll UNDER the
        // bars. The bars are plain overlay Boxes at the end of this
        // root Box (see the dead-touches note there — a Scaffold
        // over the list blocks its touches).
        // Audit P-Q8 (v1.2.0): `formatters` is already declared at function scope (above
        // this Box). Re-declaring it here forced a fresh allocation on every body
        // recomposition — wasted work given the formatters are stateless cached singletons.
        val todayLabel = stringResource(R.string.date_today)
        val yesterdayLabel = stringResource(R.string.date_yesterday)
        // v1.6.1 (audit PERF-04) — pré-calcul des séparateurs de jour HORS du lambda
        // `itemsIndexed`. Avant : `sameDay` + `daySeparatorLabel` allouaient 3 Calendar
        // par message visible (≈ 600 allocations sur thread de 200 msgs au premier rendu)
        // ET re-couraient à chaque recomposition partielle (mise à jour `read` d'un
        // message). Désormais : un seul `remember(state.messages, todayLabel,
        // yesterdayLabel)` recalcule la liste de labels (`null` = pas de séparateur, sinon
        // le label localisé prêt à afficher). Le bloc se reconstruit uniquement quand la
        // liste change OU si la langue change (todayLabel/yesterdayLabel sont keys).
        val daySeparatorLabels: List<String?> = remember(
            state.messages,
            stickerPackTransfers,
            todayLabel,
            yesterdayLabel,
        ) {
            // Separators follow VISIBLE bubbles only: a hidden
            // chunk landing days after its transfer's first
            // chunk must not emit a "Today" pill with no bubble
            // under it (the bubble sits at its first chunk).
            val hiddenChunkIds = stickerPackTransfers.entries
                .filter { (_, ui) ->
                    !ui.isAnchor ||
                        (
                            ui.transfer.incoming && !ui.transfer.complete &&
                                System.currentTimeMillis() - ui.lastMessage.date >
                                24L * 60 * 60 * 1000
                            )
                }
                .map { it.key }
                .toSet()
            computeDaySeparatorLabels(
                state.messages,
                hiddenIds = hiddenChunkIds,
            ) { timestampMillis ->
                formatters.daySeparatorLabel(
                    timestampMillis = timestampMillis,
                    todayLabel = todayLabel,
                    yesterdayLabel = yesterdayLabel,
                )
            }
        }
        // Feedback round 7 — sticky date header: the date of
        // the topmost visible message, floating at the top of the list while
        // scrolling. The label changes the moment the visible messages cross
        // into another day; while many messages share one day the pill stays
        // up for the whole stretch, so the user always knows what date they
        // are viewing. `derivedStateOf` only re-emits when the label changes,
        // so the overlay re-composes once per day boundary, not per frame.
        // Round 43 — reversed: the topmost visible item has the HIGHEST
        // LazyColumn index, and the day boundary for it is its own
        // separator or the nearest OLDER message's (higher LazyColumn
        // index = older). The inline separator lives at the top of the
        // boundary item: the floating pill hides only while the whole
        // boundary item is on screen (its top — the separator — visible).
        // The fully-visible check is the same under either offset
        // convention, so it does not depend on how LazyColumn measures
        // offsets in a reversed list.
        val stickyDateLabel by remember(daySeparatorLabels, leadingItemCount) {
            derivedStateOf {
                val info = listState.layoutInfo
                val visible = info.visibleItemsInfo
                val topIndex = visible.lastOrNull()?.index ?: return@derivedStateOf null
                val lastIndex = info.totalItemsCount - 1
                val boundaryChronoIndex = (topIndex..lastIndex).firstNotNullOfOrNull { lazy ->
                    val chrono = ThreadListIndexing.chronoIndexForLazy(
                        lazy,
                        messageCount,
                        leadingItemCount,
                    )
                    chrono?.takeIf { daySeparatorLabels.getOrNull(it) != null }
                } ?: return@derivedStateOf null
                val label = daySeparatorLabels[boundaryChronoIndex]
                    ?: return@derivedStateOf null
                val boundaryLazyIndex = ThreadListIndexing.lazyIndexForMessage(
                    boundaryChronoIndex,
                    messageCount,
                    leadingItemCount,
                )
                val boundaryItem = visible.firstOrNull { it.index == boundaryLazyIndex }
                val fullyVisible = boundaryItem != null &&
                    boundaryItem.offset >= info.viewportStartOffset &&
                    boundaryItem.offset + boundaryItem.size <= info.viewportEndOffset
                if (fullyVisible) null else label
            }
        }
        // Feedback round 8 — the sticky date pill floats only TEMPORARILY:
        // it appears while the list is scrolling and slides up out of view
        // shortly after scrolling stops, so it never sits on the thread
        // while the user is reading. `isScrollInProgress` covers drag and
        // fling in both directions; the hide is a 1 s idle delay, and the
        // LaunchedEffect restarts (cancelling the delay) if scrolling
        // resumes before it fires.
        var showStickyDate by remember { mutableStateOf(false) }
        val isScrolling = listState.isScrollInProgress
        LaunchedEffect(isScrolling) {
            if (isScrolling) {
                showStickyDate = true
            } else {
                kotlinx.coroutines.delay(STICKY_DATE_HIDE_DELAY_MS)
                showStickyDate = false
            }
        }
        // v1.18.0 — Bundle de callbacks stable réutilisé par chaque item. Capture les setters
        // `var by remember` (pendingDelete, pendingUnpin, pickingReactionFor,
        // forwardingMessage, pendingRetryWatchdog) + les références ViewModel + les lambdas
        // locales. Recréé
        // uniquement si viewModel change (singleton scope ViewModel — donc 1 fois par
        // composition de ThreadScreen). Référence stable → Compose peut skipper la
        // recomposition des items dont le `msg` n'a pas changé.
        // Client mode C2 — `state.isClientMode` is a key too: the retry
        // gate below must rebuild when the mode flips, or a mode
        // switch mid-thread would keep the old behaviour.
        val itemActions = remember(viewModel, state.isClientMode) {
            ThreadMessageItemActions(
                onTogglePlayback = { audio -> viewModel.togglePlayback(audio.localUri, audio.toPlaybackUri()) },
                onSeekPlayback = viewModel::seekPlaybackTo,
                onTogglePlaybackAt = viewModel::togglePlayback,
                onTapFailed = { msg ->
                    // Client mode C3 — retry is wired on a linked
                    // device (same-key resend via the hub); the
                    // watchdog confirmation still applies.
                    // Audit R3 (v1.14.8) — WATCHDOG_TIMEOUT → confirmation dialog (risque doublon).
                    // SYNCHRONOUS = rejeté radio, retry direct sans risque.
                    if (SendErrorCode.mayHaveReachedRecipient(msg.errorCode)) {
                        pendingRetryWatchdog = msg
                    } else {
                        viewModel.retry(msg.id)
                    }
                },
                onDelete = { msg ->
                    pendingDeleteTransferIds = emptySet()
                    pendingDeleteGroup = emptyList()
                    pendingDelete = msg
                },
                onDeleteChunked = { msg, transferIds ->
                    pendingDeleteTransferIds = transferIds
                    pendingDeleteGroup = emptyList()
                    pendingDelete = msg
                },
                onDeleteChunkedGroup = { msg, members ->
                    pendingDeleteTransferIds = emptySet()
                    pendingDeleteGroup = members
                    pendingDelete = msg
                },
                // E2E edit/delete — Edit opens the composer edit
                // session (the item only wires it on an eligible
                // message; the ViewModel re-checks).
                onEdit = { msg -> viewModel.startEditMessage(msg) },
                onReply = { msg -> viewModel.startReply(msg) },
                onReact = { msgId -> pickingReactionFor = msgId },
                // Round 12 — quick-reaction bar: sends the emoji immediately
                // (same path as the picker); recording the recent happens in
                // the ViewModel's setReaction. Round 21 — `null` removes the
                // reaction (the bar toggles the applied emoji off).
                onQuickReact = { msgId, emoji -> viewModel.setReaction(msgId, emoji) },
                onForward = { msg -> forwardingMessages = listOf(msg) },
                onTranslate = { msg -> translateMessageExternal(msg) },
                onCopy = { msg -> copyMessageBody(msg) },
                // Feedback round 5 — épingler / désépingler (la VM compare à
                // l'épingle courante du fil). Round 17 — unpinning asks
                // first (a stray tap on "Unpin" drops the pin); pinning
                // goes straight through.
                onTogglePin = { msg ->
                    if (msg.id == state.conversation?.pinnedMessageId) {
                        pendingUnpin = msg
                    } else {
                        viewModel.togglePin(msg.id)
                    }
                },
                onPhoneClick = onPhoneClick,
                onSmartAction = onSmartAction,
                // E2E — a key-change notice tap opens the safety-number
                // sheet for this thread's peer.
                onE2eNoticeVerify = {
                    e2ePeerAddress?.let { e2eVerificationTarget = it to title }
                },
                onRetryChunkedTransfer = { transferId, ext, isSticker ->
                    viewModel.retryChunkedTransfer(transferId, ext, isSticker)
                },
                onCancelChunkedTransfers = { requests ->
                    viewModel.cancelChunkedTransfers(requests)
                },
                onStartSelection = { messageId ->
                    emojiPickerOpen = false
                    keyboardController?.hide()
                    focusManager.clearFocus()
                    selectedMessageIds = setOf(messageId)
                },
                onToggleSelection = { messageId ->
                    selectedMessageIds = selectedMessageIds?.let {
                        toggledSelection(it, messageId)
                    }
                },
            )
        }
        // v1.22.0 (double SIM) — résolveur SIM (subId → libellé) calculé une fois pour tout le
        // fil. Retourne `null` en mono-SIM / permission absente / subId inconnu, donc aucun tag
        // n'apparaît dans ces cas. Lambda stable (mémoïsée) : passable aux items sans casser le
        // scoping de recomposition de [ThreadMessageItem].
        val simLabeler = rememberSimLabeler()
        // Feedback round 5 — pinned-message banner: the live copy from the
        // loaded window wins when the message is loaded (so the banner
        // follows text edits); the resolved outside-window copy is the
        // fallback for an old pinned message. Hidden while searching — the
        // search pill replaces the header, and the banner belongs to it.
        val pinnedMessageId = state.conversation?.pinnedMessageId
        val pinnedMessage = remember(state.messages, state.pinnedOutsideWindow, pinnedMessageId) {
            pinnedMessageId?.let { id ->
                state.messages.find { it.id == id } ?: state.pinnedOutsideWindow
            }
        }
        val pinnedAt = state.conversation?.pinnedMessageAt
        // Feedback round 9 — the last pinned message is remembered so the
        // banner can animate OUT when it is unpinned: unpinning clears
        // `pinnedMessage` immediately, so without this the exit animation
        // would have nothing to draw.
        var lastPinned by remember { mutableStateOf<Pair<Message, Long>?>(null) }
        if (pinnedMessage != null && pinnedAt != null) {
            lastPinned = pinnedMessage to pinnedAt
        }
        // Feedback round 7 — measured height of the floating pinned banner
        // (px): the sticky date pill sits just below it, and the banner's
        // height varies (32dp X box present or not), so it is measured
        // rather than guessed.
        var pinnedBannerHeightPx by remember { mutableStateOf(0) }
        // Round 73 — the floating bars overlay the list, so the list
        // reserves their heights as content padding: the first message
        // starts below the header and the last sits above the composer
        // (plus the 24dp reaction-badge room below it). Both heights
        // are measured live ([topBarHeightPx], [bottomBarHeightPx]),
        // so the padding adapts when the picker, a reply chip or the
        // keyboard changes the bottom bar's height. Before the first
        // measure both are 0 and the padding is just the 24dp — the
        // bars land on their measured heights within a frame.
        val topBarHeightDp = with(LocalDensity.current) { topBarHeightPx.toDp() }
        val bottomBarHeightDp = with(LocalDensity.current) { bottomBarHeightPx.toDp() }
        // The scroll-down arrow and the sticky date pill render
        // AFTER the floating bars in this root Box (see below the
        // bottom bar), so the bars' gradient feather — which
        // reaches 100dp below the header and 20dp above the
        // composer — never veils them. Their gating state is
        // therefore hoisted here, above the list Box: the
        // pin-anchored flag (also read by the chips inside the
        // list Box) and the scrolled-up-a-screen estimate.
        val isPinAnchored by viewModel.isPinAnchored.collectAsStateWithLifecycle()
        // Round 63 — the arrow waits until the user has scrolled
        // up at least one full screen (viewport height) from the
        // bottom. The distance estimate: the first visible item's
        // bottom edge sits at first.offset + first.size, and every
        // item below it (indices < first.index) is fully below
        // the viewport; those heights are not in layoutInfo, so
        // they are estimated from the visible items' average
        // height — the estimate only gates an affordance, and it
        // is exact while the first visible item is index 0.
        // `isAtBottom` short-circuits it (a tall first item can
        // push the estimate over the line while the newest
        // message is still visible).
        // Kristin 2026-12-15 — the arrow disappeared at the
        // same spot every scroll-up, then came back: the
        // estimate below uses the VISIBLE items' average
        // height, which is huge around tall grouped media and
        // collapses among short texts, so it fell back under
        // the 55% hysteresis line while still many screens up.
        // The latch ([scrollArrowLatched]) now releases only
        // at the bottom by INDEX, which cannot wobble.
        val scrolledUpEstimate by remember {
            androidx.compose.runtime.derivedStateOf {
                val info = listState.layoutInfo
                val viewportHeight = info.viewportSize.height
                val visible = info.visibleItemsInfo
                if (viewportHeight <= 0 || visible.isEmpty()) {
                    return@derivedStateOf Triple(0f, 0, 0)
                }
                val first = visible.first()
                val avgHeight = visible.sumOf { it.size }.toFloat() / visible.size
                val belowHeight = first.index * avgHeight
                val scrolledPx = (first.offset + first.size - viewportHeight) + belowHeight
                Triple(scrolledPx, viewportHeight, first.index)
            }
        }
        var scrolledUpAtLeastOneScreen by remember { mutableStateOf(false) }
        // Toggle-only diagnostics (Settings → Advanced → Thread
        // diagnostics): arrow latch transitions with their
        // inputs, counts only — no content, names, or numbers.
        val arrowDiagnostics = remember(context) {
            com.relay.sms.diagnostics.ThreadOpenDiagnostics(context)
        }
        LaunchedEffect(scrolledUpEstimate, isAtBottom, leadingItemCount) {
            val (scrolledPx, viewportHeight, firstIndex) = scrolledUpEstimate
            val next = scrollArrowLatched(
                previous = scrolledUpAtLeastOneScreen,
                isAtBottom = isAtBottom,
                firstVisibleIndex = firstIndex,
                leadingItemCount = leadingItemCount,
                scrolledPx = scrolledPx,
                viewportHeightPx = viewportHeight,
            )
            if (next != scrolledUpAtLeastOneScreen) {
                val visible = listState.layoutInfo.visibleItemsInfo
                val avgHeight = if (visible.isEmpty()) {
                    0
                } else {
                    visible.sumOf { it.size } / visible.size
                }
                arrowDiagnostics.append(
                    "scroll-arrow ${if (next) "on" else "off"} " +
                        "firstIndex=$firstIndex leading=$leadingItemCount " +
                        "visible=${visible.size} avgItemPx=$avgHeight " +
                        "scrolledPx=${scrolledPx.toInt()} viewportPx=$viewportHeight " +
                        "atBottom=$isAtBottom unseen=$unseenCount pin=$isPinAnchored",
                )
                scrolledUpAtLeastOneScreen = next
            }
        }
        // Presence bottom/scrolled: report the distance from
        // the bottom (same estimate as the scroll arrow). The
        // ViewModel applies the two-screen leeway and the
        // transition debounce; this effect only forwards
        // changes, and the ViewModel ignores repeats.
        LaunchedEffect(scrolledUpEstimate, isAtBottom) {
            val (scrolledPx, viewportHeight, _) = scrolledUpEstimate
            viewModel.onBottomDistanceChanged(
                isAtBottom = isAtBottom,
                scrolledPx = scrolledPx,
                viewportHeightPx = viewportHeight,
            )
        }
        Box(modifier = Modifier.fillMaxSize()) {
            // Round 72 — the background lives behind the
            // whole thread now (see above), so the list
            // no longer draws its own copy here.
            LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        // Round 43 — REVERSED: the list is bottom-anchored by
        // layout (index 0 = newest = bottom), so the keyboard
        // resize, the picker, content growth and new messages all
        // move the content with them — no scroll compensation.
        // The feed is newest-first ([reversedMessages]); the
        // chronological index for each item is recovered inside.
        reverseLayout = true,
        // Feedback round 5 — room below the last message for a reaction
        // badge hanging off its bottom edge (see [BubbleReactionOverlay]):
        // without it the badge on the last message is clipped by the list
        // viewport, where the composer starts. Round 73 — the list is
        // full-screen under the floating bars now, so the padding also
        // reserves the header above and the composer below (see the
        // measured heights above); without them the first/last messages
        // would hide under the glass. PaddingValues top/bottom
        // stay screen-absolute under reverseLayout: foundation
        // resolves beforeContentPadding (before item 0, the
        // newest, at the screen bottom) from `bottom`, and the
        // after padding (screen top) from `top`. An earlier
        // swap put the composer/keyboard reserve at the screen
        // top, so the keyboard overlaid the newest messages
        // instead of pushing them up (Kristin, 2026-12-02).
        contentPadding = PaddingValues(
            top = topBarHeightDp,
            bottom = bottomBarHeightDp + 24.dp,
        ),
    ) {
        // Round 67 — the typing row: the FIRST item of the
        // reversed list (index 0, below the newest message),
        // so it scrolls away with the thread instead of staying
        // pinned above the composer. It leads even the trailing
        // notices when both show. [leadingItemCount] is the
        // shift both items add to every message's LazyColumn
        // index. The item only exists while someone types, so
        // it never shifts the message indices otherwise.
        if (typingItemCount > 0) {
            item(key = "typing-indicator", contentType = "typing-indicator") {
                // Round 71 — the group typing row shows the typers'
                // avatars (photo, else initials) beside the dots
                // bubble, resolved from the typing addresses +
                // names + member photos; the 1:1 row ignores them.
                val typingAvatars = remember(
                    state.typingSenderAddresses,
                    state.typingSenderNames,
                    state.memberPhotos,
                ) {
                    resolveGroupTypingAvatars(
                        state.typingSenderAddresses,
                        state.typingSenderNames,
                        state.memberPhotos,
                        ringColor = avatarRingColor,
                    )
                }
                ThreadTypingRow(
                    isPeerTyping = state.isPeerTyping,
                    typingAvatars = typingAvatars,
                )
            }
        }
        // Instant bubbles (Kristin 2026-12-09): media / sticker
        // sends whose real row has not landed yet, newest first
        // in this reversed feed so the latest tap sits lowest,
        // above the typing row. Each leaves when its real row
        // lands; the real bubble / HD card takes over with its
        // progress and cancel.
        items(
            visibleOptimisticSends.asReversed(),
            key = { "optimistic-send-${it.id}" },
            // Same bucket as the real media row it swaps
            // with, so the item composition is reused in
            // place at the swap instead of recycled.
            contentType = { "media" },
        ) { send ->
            OptimisticSendTile(
                send = send,
                videoImageLoader =
                    com.relay.sms.stickers.rememberVideoImageLoader(),
                // Standard-motion placement: when this tile's
                // photo joins the stack above, the collapse
                // slides instead of flashing (Kristin
                // 2026-12-26).
                modifier = Modifier.animateItem(
                    fadeInSpec = RelayMotion.defaultEffects(),
                    placementSpec = RelayMotion.defaultSpatial(),
                    fadeOutSpec = RelayMotion.defaultEffects(),
                ),
            )
        }
        // Oversized-video compression: the tile with the
        // transfer loader + "Compressing" pill, below the
        // newest message and above the typing row in screen
        // order (after it in this reversed feed). It leaves
        // when the HD sending card's first chunk row lands.
        state.compressingVideo?.let { compressing ->
            item(
                key = "compressing-video",
                contentType = "compressing-video",
            ) {
                com.relay.sms.stickers.CompressingVideoTile(
                    file = compressing.file,
                    videoImageLoader =
                        com.relay.sms.stickers.rememberVideoImageLoader(),
                    onCancel = compressing.transferId?.let { id ->
                        {
                            viewModel.cancelCompressingVideo(id)
                        }
                    },
                )
            }
        }
        // Round 71 item 21 — the inline scheduled bubbles: one
        // item per pending schedule for this conversation, below
        // the newest message (after the typing row, before the
        // trailing notices in the reversed feed — see
        // [leadingItemCount] above: future-dated, so they sit
        // lowest). Each is the outgoing bubble at 50% opacity
        // with its Cancel pill; tapping Cancel cancels the row
        // and the bubble leaves with it (the flow re-emits).
        // Keyed by scheduled id, so a cancel / fire never
        // disturbs the scroll anchor or the message indices —
        // the same key stability the messages rely on.
        items(
            scheduledItems,
            key = { "scheduled-${it.id}" },
            contentType = { "scheduled-inline" },
        ) { scheduled ->
            ScheduledInlineItem(
                scheduled = scheduled,
                isThreadEncrypted = isThreadEncrypted,
                customBubbleColorArgb = state.conversation?.bubbleColorArgb,
                onCancel = { id -> viewModel.cancelScheduledMessage(id) },
            )
        }
        // E2E — notices newer than the last message (usually the
        // activation notice, recorded before the first encrypted
        // reply). They render BELOW the newest message, at the
        // very bottom of the thread — so in the reversed list
        // they lead the messages (index 0, or 1 when the typing
        // row shows). [leadingItemCount] is the shift they add
        // to every message's LazyColumn index.
        if (e2eNoticePlacement.trailing.isNotEmpty()) {
            item(key = "e2e-trailing-notices", contentType = "e2e-notices") {
            Column(modifier = Modifier.fillMaxWidth()) {
                    for (notice in e2eNoticePlacement.trailing) {
                        E2eNoticeRow(
                            notice = notice,
                            contactName = title,
                            onVerify = {
                                e2ePeerAddress?.let { e2eVerificationTarget = it to title }
                            },
                                    memberNames = state.memberNames,
                        )
                    }
                }
            }
        }
        // v1.24.0 (finding A) — `key` stable pour que l'insertion des
        // messages plus anciens ne détruise pas la position de scroll.
        // Feedback round 5 — the "Load older messages" button is gone:
        // older messages load automatically on scroll-up (see the
        // auto-load effect above); they APPEND to this reversed feed,
        // so existing items never shift. Round 43 — `index` here is
        // the position in the reversed feed (0 = newest); the
        // chronological index is `lastIndex - index` (see below).
        itemsIndexed(
            reversedMessages,
            // A just-landed media row keeps its optimistic
            // tile's item key: same key + same height at the
            // swap keeps the LazyColumn anchor, instead of
            // removing the anchor item and flashing the
            // pre-send scroll position for a frame (Kristin
            // 2026-12-22).
            key = { _, m ->
                state.landedOptimisticKeys[m.id]
                    ?.let { "optimistic-send-$it" } ?: m.id
            },
            // Audit PERF-M1 (v1.14.8) — `contentType` indique au recycleur Compose que
            // les bulles audio / media / texte sont 3 layouts distincts. Sans ce hint
            // Compose tente de réutiliser des compositions incompatibles → allocations
            // forcées + jank sur scroll. 3 buckets stables = recyclage propre.
            contentType = { _, m ->
                when {
                    m.audioAttachment != null -> "audio"
                    m.attachments.any { !it.isAudio } -> "media"
                    else -> "text"
                }
            },
        ) { index, msg ->
            // Round 43 — `index` is the position in the reversed
            // feed (0 = newest); neighbours, separators and
            // notices are all chronological, so they use the
            // chronological index.
            val chronoIndex = state.messages.lastIndex - index
            // v1.18.0 — Dispatcher extrait vers [ThreadMessageItem]. Avant : ~140 lignes
            // inline (audio / media / text bubble). Maintenant : 1 appel. Les valeurs
            // dérivées (showTimestamp, burstPosition, senderLabel) sont calculées DANS
            // l'item Composable, plus dans le scope LazyColumn. Recompositions
            // mieux scopées : un item ne re-compose que sur changement de SON msg / prev /
            // next, pas sur changement du state global du parent.
            // Feedback round 5 — search highlight for this message, if any.
            val searchHighlight = threadSearchHighlightById[msg.id] ?: SearchHighlight()
            // Round 70 — live Read from presence (Kristin's read-receipt redesign,
            // part (a)): while the peer is viewing this thread, our outgoing encrypted
            // delivered messages show "Read" in real time. The bubbles render `readAt`
            // through BubbleTimestamp, so the call site hands the item a DISPLAY copy
            // with the live read time — the stored message (and the database) is
            // untouched: no `readAt` is written for the live derivation, the leave
            // receipt is what persists it. The time is `now`, the same convention the
            // receipt watermark uses. A message with a durable `readAt` keeps its own
            // time ([ReadReceiptPolicy.liveReadApplies]); any group member
            // at the bottom qualifies too. The copy differs from the stored message only
            // in `readAt`, so the item's `when` conditions read it unchanged.
            val displayMsg = if (
                com.relay.sms.e2e.ReadReceiptPolicy.liveReadApplies(
                    msg,
                    state.peerViewingLiveRead,
                )
            ) {
                msg.copy(readAt = System.currentTimeMillis())
            } else {
                msg
            }
            // Photo stacking: this message's stack (if any) and
            // whether it is open. A collapsed stack's avatar rides
            // its FIRST item (the stack itself) when the group's
            // LAST photo ends the sender run — the avatar marks
            // the run's end, and the last photo is hidden inside
            // the stack. Expanded, the normal per-bubble rule
            // below applies unchanged.
            val imageGroup = imageGroups[msg.id]
            val imageGroupExpanded = imageGroup != null &&
                imageGroup.key in expandedImageGroups
            val collapsedStackFirst = imageGroup != null && !imageGroupExpanded &&
                msg.id == imageGroup.key
            // First VISIBLE message after the whole group. HD
            // members are transfer leaders with hidden chunk
            // messages between them, so chronoIndex + members.size
            // landed on a hidden chunk inside the group — the run
            // never ended and a sent stack lost its timestamp /
            // Delivered pill (Kristin 2026-12-04).
            val nextAfterImageGroup = imageGroup?.let { group ->
                nextAfterImageGroupByKey[group.key]
            }
            val groupIncoming = state.conversation?.isGroup == true && msg.isIncoming
            val stackAvatar = if (collapsedStackFirst && groupIncoming &&
                isLastOfGroupSenderRun(
                    imageGroup.last,
                    nextAfterImageGroup,
                )
            ) {
                groupSenderAvatar(
                    imageGroup.last.address,
                    state.memberNames,
                    state.memberPhotos,
                    ringColor = avatarRingColor,
                )
            } else {
                null
            }
            // Sticker-pack transfer: the pack bubble's avatar
            // rides its leader when the transfer's LAST chunk ends
            // the sender run (the other chunks render nothing, so
            // the normal per-bubble rule would lose the avatar).
            val stickerPack = stickerPackTransfers[msg.id]
            val packAvatar = if (stickerPack?.isAnchor == true && groupIncoming &&
                stickerPack.showSenderAvatar
            ) {
                groupSenderAvatar(
                    msg.address,
                    state.memberNames,
                    state.memberPhotos,
                    ringColor = avatarRingColor,
                )
            } else {
                null
            }
            ThreadMessageItem(
                // Media items animate placement (standard
                // motion, slow spatial — at default speed the
                // join read as a snap, Kristin 2026-12-26): a
                // photo joining the stack above collapses this
                // row's height, and the stack slides up into
                // place instead of the screen flashing. Text
                // items keep instant placement, and nothing
                // animates until the initial window has settled
                // ([mediaPlacementArmed]) — entry placement is
                // instant, only live joins slide.
                modifier = if (mediaPlacementArmed && msg.attachments.any { !it.isAudio }) {
                    Modifier.animateItem(
                        fadeInSpec = RelayMotion.defaultEffects(),
                        placementSpec = RelayMotion.slowSpatial(),
                        fadeOutSpec = RelayMotion.defaultEffects(),
                    )
                } else {
                    Modifier
                },
                msg = displayMsg,
                prev = state.messages.getOrNull(chronoIndex - 1),
                next = state.messages.getOrNull(chronoIndex + 1),
                daySeparatorLabel = daySeparatorLabels.getOrNull(chronoIndex),
                // v1.28.4 — dans un groupe, la bulle nomme son expéditeur, pas le groupe.
                conversationDisplayName = if (state.conversation?.isGroup == true) {
                    state.memberNames[msg.address] ?: msg.address
                } else {
                    state.conversation?.displayName
                },
                // Relay — l'étiquette d'expéditeur ne s'affiche QUE dans les
                // groupes ; en 1:1, aucune étiquette au-dessus des bulles.
                isGroup = state.conversation?.isGroup == true,
                // Round 71 — the sender's avatar on an INCOMING group
                // bubble (photo, else initials, from the member maps):
                // groups only — 1:1 threads and outgoing bubbles
                // never get one.
                // Round 73 — only on the LAST bubble of a consecutive
                // run from the same sender ([isLastOfGroupSenderRun]):
                // repeating it on every bubble overlapped the text
                // (Kristin's round-72 screenshot: 4 "AR" bubbles, an
                // avatar on each). The row keeps its 21dp group start
                // on every bubble of the run (see [ThreadMessageItem]),
                // so the run stays aligned and only the avatar
                // appears/disappears.
                senderAvatar = stackAvatar ?: packAvatar ?: if (
                    groupIncoming && stickerPack == null &&
                    isLastOfGroupSenderRun(msg, state.messages.getOrNull(chronoIndex + 1))
                ) {
                    groupSenderAvatar(
                        msg.address,
                        state.memberNames,
                        state.memberPhotos,
                        ringColor = avatarRingColor,
                    )
                } else {
                    null
                },
                // Round 71 item 14 — the gradient's interpolated
                // colour for this bubble when it is visible and
                // outgoing, else the conversation's solid colour
                // (or null = default). Incoming bubbles never
                // carry a gradient colour (the map holds outgoing
                // ids only), so their rendering is untouched.
                bubbleColorArgb = gradientColorsByMessageId[msg.id]
                    ?: state.conversation?.bubbleColorArgb,
                smishingReasons = state.smishingVerdicts[msg.id] ?: emptyList(),
                playbackProvider = playbackProvider,
                repliedToPreview = previewFor(msg),
                // v1.22.0 (double SIM) — tag SIM sur les messages REÇUS uniquement (la bulle
                // du contact, cf. demande). Les sortants portent aussi un `sub_id` (SIM
                // d'envoi par défaut) mais afficher "Vous · SIM 2" sur chaque burst sortant
                // serait du bruit non sollicité.
                simLabel = if (msg.isIncoming) simLabeler(msg.subId) else null,
                searchHighlight = searchHighlight.takeIf {
                    it.ranges.isNotEmpty() || it.current
                } ?: stickerPack?.leaderMessage?.id?.let {
                    threadSearchHighlightById[it]
                } ?: searchHighlight,
                // Feedback round 5 — ce message est-il l'épinglé du fil ?
                // Le menu bulle affiche alors « Désépingler » au lieu d'« Épingler ».
                isPinnedMessage = messageOrLeaderMatchesTarget(
                    messageId = msg.id,
                    leaderMessageId = stickerPack?.leaderMessage?.id,
                    targetId = state.conversation?.pinnedMessageId,
                ),
                recentReactions = recentReactions,
                actions = itemActions,
                // E2E — the notices dated at or before this
                // message, rendered above its bubble (the
                // contact name is the conversation title: the
                // name or formatted number the header shows).
                // Round 49: the group member names travel too,
                // so a group notice can name its subject.
                e2eNotices = E2eNoticesForItem(
                    notices = e2eNoticePlacement.before.getOrNull(chronoIndex) ?: emptyList(),
                    contactName = title,
                    memberNames = state.memberNames,
                ),
                // Client mode C2 — the thread is read-only: the
                // bubble menus hide their write actions.
                isClientMode = state.isClientMode,
                // Client mode C5 — the download states for this
                // thread's bubbles (empty in hub mode).
                downloadStates = state.attachmentDownloads,
                onRequestDownload = { id -> viewModel.requestAttachmentDownload(id) },
                // Round 72 — tap-to-jump: the quote is its own
                // tappable region; tapping it jumps to the
                // quoted message. The ring marks the landing
                // bubble while [jumpHighlightId] names it.
                onQuoteClick = { quotedId -> viewModel.jumpToQuotedMessage(quotedId) },
                isJumpHighlighted = messageOrLeaderMatchesTarget(
                    messageId = msg.id,
                    leaderMessageId = stickerPack?.leaderMessage?.id,
                    targetId = jumpHighlightId,
                ),
                // Photo stacking (see [computeImageGroups]): the
                // stack this message belongs to, whether it is
                // open, and the unfold plumbing — while this
                // stack is the one unfolding from a tap, its
                // member items read the shared spring progress
                // and report height changes for scroll
                // compensation; otherwise null (collapsed,
                // settled, or opened instantly by a jump).
                imageGroup = imageGroup,
                imageGroupExpanded = imageGroupExpanded,
                nextAfterImageGroup = nextAfterImageGroup,
                imageGroupExpandProgress = if (
                    imageGroup != null && imageGroup.key == expandingImageGroupKey
                ) {
                    expandingImageGroupProgress?.asState()
                } else {
                    null
                },
                onExpandImageGroup = ::expandImageGroup,
                // Sticker-pack transfer (see
                // [rememberStickerPackTransfers]): the leader
                // renders the one pack bubble, members nothing.
                stickerPack = stickerPack,
                chunkedGroupProgress = imageGroup?.let { chunkedGroupProgress[it.key] },
                classificationPending =
                stickerPackTransferState.classificationPending,
                selectionMode = selectedMessageIds != null,
                isSelected = msg.id in (selectedMessageIds ?: emptySet()),
                onToggleSelection = { itemActions.onToggleSelection(msg.id) },
            )
        }
            }
            // Audit R4 (v1.14.8) — Chip flottant "↓ N nouveau(x) message(s)" affiché en
            // bas-droite quand l'user est scrollé vers le haut ET que de nouveaux messages
            // sont arrivés. Tap → scroll animé + reset du compteur via le LaunchedEffect.
            // Feedback round 5 — auto-load indicator: while older messages are
            // loading above, a small chip (spinner + text) floats at the top of
            // the list. It is an overlay, not a list item, so it never shifts
            // the message indices or the scroll anchor. It only ever shows
            // during a top load — never when fully loaded.
            // Feedback round 6 — the pinned banner floats over the top of the
            // list (no background band around it), fixed under the header with
            // a slight gap — like the Figma design, where the first message
            // peeks out from behind it. It draws under the loading chip above,
            // so the transient spinner stays visible while older messages load.
            // Hidden while searching — the search pill replaces the header, and
            // the banner belongs to it. Feedback round 9 — the banner animates:
            // it slides UP into its top spot when a message is pinned, and
            // flies UP out through the top when it is closed/unpinned. The
            // Column wrapper is load-bearing: `AnimatedVisibility` has a
            // `ColumnScope` overload, and this spot sits in a `Box` (whose
            // scope cannot call it) inside a `Column` — the compiler picked
            // the `ColumnScope` overload and failed. Wrapping in a `Column`
            // gives it the scope it needs.
            // Round 73 — the list Box is full-screen under the floating
            // header now, so the banner sits below it (topBarHeightDp)
            // instead of at the very top of the screen, where the glass
            // header would cover it.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = topBarHeightDp),
            ) {
                // Client mode — tablet calls: the outgoing dial state
                // floats over the top of the list, above the pinned
                // banner — "Calling…" while the dial is in flight, "On
                // call" once the phone reports it off-hook. The list
                // stays usable underneath: the call is on the phone.
                AnimatedVisibility(
                    visible = outgoingCall != null,
                    enter = slideInVertically(RelayMotion.defaultSpatial()) { -it } +
                        fadeIn(RelayMotion.defaultEffects()),
                    exit = slideOutVertically(RelayMotion.defaultSpatial()) { -it } +
                        fadeOut(RelayMotion.defaultEffects()),
                ) {
                    lastOutgoingCall?.let { ClientCallStatusRow(phase = it.phase) }
                }
                AnimatedVisibility(
                    visible = pinnedMessage != null && pinnedAt != null && !threadSearchOpen,
                    enter = slideInVertically(RelayMotion.defaultSpatial()) { it } +
                        fadeIn(RelayMotion.defaultEffects()),
                    exit = slideOutVertically(RelayMotion.defaultSpatial()) { -it } +
                        fadeOut(RelayMotion.defaultEffects()),
                ) {
                val pinned = lastPinned ?: return@AnimatedVisibility
                PinnedMessageBanner(
                    message = pinned.first,
                    pinnedAt = pinned.second,
                    isGroup = state.conversation?.isGroup == true,
                    title = title,
                    memberNames = state.memberNames,
                    formatters = formatters,
                    // Client mode C2 — unpin is a hub-side write in C2,
                    // so the banner shows without its unpin action.
                    canUnpin = !state.isPanicDecoy,
                    onJump = { viewModel.jumpToPinnedMessage(pinned.first.id) },
                    // Round 17 — the banner X asks first too (same dialog as
                    // the menu Unpin).
                    onUnpin = { pendingUnpin = pinned.first },
                    // Feedback round 7 — measured so the sticky date pill can
                    // sit just below the banner (see [pinnedBannerHeightPx]).
                    modifier = Modifier.onSizeChanged { pinnedBannerHeightPx = it.height },
                )
                }
            }
            // The sticky date pill renders after the floating bars
            // in the root Box (below the bottom bar), on top of the
            // header feather — not here, where the header Box, a
            // later root sibling, would veil it. The loading chip
            // below owns the same top-centre spot while older
            // messages load, and the pill hides then (see there).
            if (showLoadingOlderPill) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        // Round 73 — below the floating header, as the
                        // sticky pill above: the list Box is full-screen.
                        .padding(top = topBarHeightDp + 8.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text = stringResource(R.string.thread_loading_older),
                        style = RelayText.BubbleMeta,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // Feedback round 5 — after a jump to the pinned message the window
            // is anchored on it, so the newest messages are not loaded. This
            // button (same spot and style as the unseen-messages chip) takes the
            // user back to the latest window; the return-to-bottom effect above
            // scrolls once the tail window lands. It takes precedence over the
            // unseen chip while anchored — both would stack on the same corner.
            // ([isPinAnchored] is hoisted above the list Box.)
            if (isPinAnchored && state.messages.isNotEmpty()) {
                FilledTonalButton(
                    shape = RoundedCornerShape(50),
                    onClick = {
                        viewModel.clearWindowAnchor()
                        pendingJumpToBottom = true
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        // Round 73 — above the floating composer: the
                        // list Box is full-screen, so 16dp alone would
                        // put the button over the composer's glass.
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            top = 16.dp,
                            bottom = bottomBarHeightDp + 16.dp,
                        ),
                ) {
                    Icon(
                        Icons.Outlined.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(text = stringResource(R.string.thread_pinned_latest))
                }
            }
            // Feedback round 5 — the four-way guard lives in a plain val, not
            // in the `if` condition (Detekt ComplexCondition, same fix as the
            // auto-load guard in batch 2).
            val showUnseenChip = !isAtBottom && unseenCount > 0 &&
                state.messages.isNotEmpty() && !isPinAnchored
            if (showUnseenChip) {
                FilledTonalButton(
                    shape = RoundedCornerShape(50),
                    onClick = {
                        scope.launch {
                            // Round 43 — the bottom of the reversed list is index 0.
                            listState.animateScrollToItem(0)
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        // Round 73 — above the floating composer (see
                        // the pinned-latest button above).
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            top = 16.dp,
                            bottom = bottomBarHeightDp + 16.dp,
                        ),
                ) {
                    Text(
                        text = androidx.compose.ui.res.pluralStringResource(
                            id = R.plurals.thread_unseen_messages,
                            count = unseenCount,
                            unseenCount,
                        ),
                    )
                }
            }
            // The scroll-down arrow renders after the floating
            // bars in the root Box (below the bottom bar), on top
            // of the footer feather — not here, where the bottom
            // bar, a later root sibling, would veil it.
        }
        // Dead-touches fix (2026-12-02) — the bars are plain overlay
        // Boxes in this root Box, NOT a Scaffold: Material3 Scaffold
        // wraps its slots in a full-screen Surface that blocks touch
        // propagation behind it, so with the list as a sibling under
        // the Scaffold every scroll / long-press / tap on a message
        // died on that Surface (only the bars, its children, worked).
        // The overlay Boxes are only as tall as the bars themselves,
        // so touches between them reach the list underneath.
        // Feedback round 5 — the top bar swaps between the thread header
        // and the search pill, like the conversations list search (round 4):
        // the pill slides in from the right over the header and slides back
        // out when it closes; the header just fades.
        // Round 17 — measured so the picker panel can stop at its bottom.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .onSizeChanged { topBarHeightPx = it.height },
        ) {
            AnimatedVisibility(
                visible = !threadSearchOpen,
                enter = fadeIn(RelayMotion.fastEffects()),
                exit = fadeOut(RelayMotion.fastEffects()),
            ) {
        ThreadHeader(
            title = title,
            subtitleNumber = headerSubtitleNumber,
            // Round 71 — the members line under a named group's
            // title (null everywhere else — see [groupMembersLine]).
            groupMembersLine = groupMembersLine,
            // Round 67 — presence replaces the number under the
            // name on a Relay-to-Relay conversation (null
            // elsewhere). The whole name/number/status area
            // stays tappable for the Details panel (item 7).
            presenceStatus = presenceStatus,
            isGroup = state.conversation?.isGroup == true,
            // The current contact / Relay photo resolved in
            // [ThreadViewModel] wins over a stored 1:1 custom
            // avatar; the custom image is only the fallback.
            // A group's custom photo still wins.
            avatarUri = PeerProfileResolver.resolveConversationPhoto(
                isGroup = state.conversation?.isGroup == true,
                customPhotoUri = state.conversation?.avatarUri,
                resolvedPhotoUri = state.contactPhotoUri,
            ),
            avatarFallbackUri = if (state.conversation?.isGroup == true) {
                state.contactPhotoUri
            } else {
                state.conversation?.avatarUri
            },
            // Feedback round 10 — grey person avatar for a non-contact.
            // Round 74 — a peer with a pushed display name
            // is not "unknown" even without a contact entry.
            isUnknownContact = state.conversation?.let {
                !it.isGroup && it.displayName == null && state.peerDisplayName == null
            } == true,
            canCall = canCall,
            onBack = onBack,
            // Client mode — tablet calls: the header call button
            // dials through the hub (the phone places the call,
            // the audio stays there) instead of opening this
            // device's dialer, which has no SIM to call with.
            // Hub mode keeps the system dialer.
            onCall = callCurrentContact,
            // The ⋮ opens the details side panel directly (no
            // overflow menu any more) — same as tapping the name.
            onDetails = { detailsPanelOpen = true },
            // Round 71 — item 12: in a group thread, tapping
            // the NAME renames the group (the avatar still
            // opens Details, like the ⋮). Round 72 — linked
            // devices too: the rename rides the
            // `rename_conversation` frame to the hub now.
            onTitleClick = if (state.conversation?.isGroup == true) {
                { renameOpen = true }
            } else {
                null
            },
            onSearchClick = { threadSearchOpen = true },
            onMoreClick = { detailsPanelOpen = true },
            // Live per-thread SMS segment pill (debug aid):
            // this conversation's segments this cycle, top
            // right before the header icons. Hub mode polls
            // the local counter; client mode the hub frame.
            smsSegmentPill = {
                ThreadSmsSegmentPill(
                    addresses = state.conversation?.addresses
                        ?.map { it.raw } ?: emptyList(),
                    isClientMode = state.isClientMode,
                )
            },
            // Round 72 — the header floats: it draws its
            // glass over this background (see
            // [GlassBarBackground]), no solid surface.
            background = threadBackground,
        )
            }
            AnimatedVisibility(
                visible = threadSearchOpen,
                enter = slideInHorizontally(RelayMotion.defaultSpatial()) { it } +
                    fadeIn(RelayMotion.defaultEffects()),
                exit = slideOutHorizontally(RelayMotion.defaultSpatial()) { it } +
                    fadeOut(RelayMotion.defaultEffects()),
            ) {
                ThreadSearchHeader(
                    query = threadSearchQuery,
                    onQueryChange = {
                        threadSearchQuery = it
                        threadSearchIndex = 0
                        viewModel.setThreadSearchQuery(it)
                    },
                    matchLabel = when {
                        threadSearchQuery.isBlank() -> null
                        threadSearchMatches.isEmpty() ->
                            stringResource(R.string.thread_search_no_results)
                        else -> stringResource(
                            R.string.thread_search_match_count,
                            threadSearchCurrentIndex + 1,
                            threadSearchMatches.size,
                        )
                    },
                    canNavigate = threadSearchMatches.isNotEmpty(),
                    onPrevious = {
                        threadSearchIndex = previousThreadSearchIndex(
                            threadSearchCurrentIndex,
                            threadSearchMatches.size,
                        )
                    },
                    onNext = {
                        threadSearchIndex = nextThreadSearchIndex(
                            threadSearchCurrentIndex,
                            threadSearchMatches.size,
                        )
                    },
                    onClose = closeThreadSearch,
                    focusRequester = threadSearchFocusRequester,
                    // Round 72 — the search header floats
                    // like the thread header (same glass).
                    background = threadBackground,
                        )
            }
        }
        // Client mode C3 — the composer is live on a linked
        // device: sends go via the hub phone (the router's wire
        // branch). Media sends fail cleanly there until C5.
        // Round 20 — the keyboard padding lives on the WHOLE bottom bar
        // (composer + picker), not on the composer alone: with it on the
        // composer, tapping the picker search field shoved the composer
        // to the top of the screen, left a keyboard-sized dead gap, and
        // pushed the panel down behind the keyboard. As one unit, the
        // composer stays glued above the picker and the picker above the
        // keyboard. The window does not resize for the IME (edge-to-edge),
        // so this padding is what lifts the bar at all — load-bearing.
        // Round 73 — measured live (see [bottomBarHeightPx]):
        // the floating bottom bar overlays the list, so the
        // list's bottom content padding is this height. The
        // measurement is the whole Column — content + IME
        // padding + picker — so the padding adapts when the
        // keyboard opens or the picker appears above the
        // composer, and no message hides under either.
        // The modifier ORDER is load-bearing: `onSizeChanged`
        // must sit OUTSIDE (before) `imePadding`, or it reports
        // the Column's size WITHOUT the IME padding — the
        // composer still lifted above the keyboard, but the
        // list's reserve never grew, so the keyboard overlaid
        // the newest messages instead of pushing them up
        // (Kristin, 2026-12-02). NoteThreadScreen measures an
        // outer Box around its `imePadding` Column the same way.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { bottomBarHeightPx = it.height }
                .imePadding(),
        ) {
            // Round 14 — the composer stays visible ABOVE the picker
            // (Kristin's screenshot): picked emojis land in the draft box
            // the user can see, instead of a hidden draft. The reply chip,
            // attachments bar and composer are measured together — the
            // panel takes its resting heights from the space below them.
            // Round 72 — floating composer: no solid panel
            // behind the reply chip / attachments / composer —
            // the gradient feather sits behind
            // them, over the thread's full-screen background.
            // The pill and the send/mic circle keep their own
            // solid backgrounds. The picker panel below keeps
            // its own surface (it is not part of the bar).
            Box {
                GlassBarBackground(
                    background = threadBackground,
                    edge = GlassBarEdge.BOTTOM,
                    modifier = Modifier.matchParentSize(),
                )
                Column(
                    modifier = Modifier.onSizeChanged { abovePanelHeightPx = it.height },
                ) {
                    // #8 contextual reply chip — renders above the composer when a reply is armed.
                    // Cancelling drops the target without sending; sending the message clears it
                    // automatically through `ThreadViewModel.doSend`.
                    // E2E edit/delete — while editing, the reply
                    // chip and attachments bar hide (their state
                    // is preserved underneath and restored when
                    // the session ends); the editing banner takes
                    // their place with an explicit Cancel.
                    if (state.editingMessage != null) {
                        EditingMessageBanner(onCancel = viewModel::cancelEditMessage)
                    }
                    if (state.editingMessage == null && selectedMessageIds == null) {
                        state.replyingTo?.let { target ->
                            ComposerReplyChip(
                                preview = previewOf(target),
                                onCancel = viewModel::cancelReply,
                            )
                        }
                    }
                    // v1.3.4 — bande staging des pièces jointes empilées (image / vidéo /
                    // fichier). Affichée si non vide. Chaque chip a un X pour retirer la
                    // PJ + supprimer son fichier cache. Tap sur Envoyer dans le composer
                    // ci-dessous = 1 MMS multipart (texte + toutes les PJ).
                    if (state.editingMessage == null && selectedMessageIds == null &&
                        state.pendingAttachments.isNotEmpty()
                    ) {
                        com.relay.sms.ui.components.PendingAttachmentsBar(
                            pending = state.pendingAttachments.map { p ->
                                com.relay.sms.ui.components.PendingAttachmentChipData(
                                    id = p.file.absolutePath, // String stable (M4)
                                    file = p.file,
                                    mimeType = p.mimeType,
                                    displayName = p.displayName,
                                )
                            },
                            onRemove = { id -> viewModel.removePendingAttachment(id) },
                        )
                    }
                    // Round 62 — delayed sending: while a send waits out
                    // its delay window, the banner above the composer
                    // counts it down and offers Cancel (which restores
                    // the text to the composer).
                    // Carrier cooldown: synced notice subject is
                    // "hdUntil|automaticUntil" (hub + tablet show
                    // the same state; older notices carry one
                    // value). Only automatic signals pause —
                    // texts and HD media stay enabled; tap
                    // explains. Peer is never notified.
                    run {
                        val subject = state.e2eNotices
                            .lastOrNull {
                                it.kind ==
                                    com.relay.sms.data.local.db.entity
                                        .E2eNoticeKind.CARRIER_BLOCKED
                            }
                            ?.subject
                        val hdUntil = subject?.substringBefore('|')
                            ?.toLongOrNull() ?: 0L
                        val automaticUntil = subject
                            ?.substringAfter('|', "")
                            ?.toLongOrNull() ?: 0L
                        val blockedUntil = maxOf(hdUntil, automaticUntil)
                        var nowMs by remember(blockedUntil) {
                            mutableStateOf(System.currentTimeMillis())
                        }
                        LaunchedEffect(blockedUntil) {
                            val wait = blockedUntil - System.currentTimeMillis()
                            if (wait > 0) {
                                kotlinx.coroutines.delay(wait)
                                nowMs = System.currentTimeMillis()
                            }
                        }
                        if (blockedUntil > nowMs) {
                            var showCooldown by remember { mutableStateOf(false) }
                            CarrierCooldownBanner(
                                onDetails = { showCooldown = true },
                            )
                            if (showCooldown) {
                                com.relay.sms.ui.components
                                    .CarrierCooldownDialog(
                                        contactName = title,
                                        onDismiss = { showCooldown = false },
                                    )
                            }
                        }
                    }
                    // 2026-12-17 (Kristin) — one automatic rescue,
                    // then silence: if a fresh message is still
                    // undecryptable after the rescue grace, say so
                    // once and point at Retry encryption in
                    // Details. Keyed to the persisted rescue
                    // incident, never to a placeholder alone: an
                    // old undecryptable row in a healthy thread
                    // (switch-back) must not raise this.
                    run {
                        val newestFailed = state.messages
                            .filter { it.decryptFailed }
                            .maxByOrNull { it.date }
                        val incidentAt = state.e2eRescueIncidentAtMs
                        val newestReadableEncrypted = state.messages
                            .filter {
                                it.isIncoming && it.encrypted &&
                                    !it.decryptFailed
                            }
                            .maxByOrNull { it.date }
                        var nowMs by remember(incidentAt) {
                            mutableStateOf(System.currentTimeMillis())
                        }
                        LaunchedEffect(incidentAt) {
                            val at = incidentAt ?: return@LaunchedEffect
                            val wait = at +
                                com.relay.sms.e2e.DecryptFailureRecoveryPolicy
                                    .RESCUE_BANNER_GRACE_MS -
                                System.currentTimeMillis()
                            if (wait > 0) {
                                kotlinx.coroutines.delay(wait)
                                nowMs = System.currentTimeMillis()
                            }
                        }
                        if (!state.e2eRescueBannerDismissed &&
                            com.relay.sms.e2e.DecryptFailureRecoveryPolicy
                                .showsRescueBanner(
                                    newestPlaceholderAtMs = newestFailed?.date,
                                    rescueIncidentAtMs = incidentAt,
                                    newestReadableEncryptedAtMs =
                                        newestReadableEncrypted?.date,
                                    nowMs = nowMs,
                                )
                        ) {
                            RescueFailedBanner(
                                onOpenDetails = {
                                    viewModel.dismissRescueBanner()
                                    detailsPanelOpen = true
                                },
                                onDismiss = viewModel::dismissRescueBanner,
                            )
                        }
                    }
                    state.delayedSend?.let { delayed ->
                        DelayedSendBanner(
                            delayed = delayed,
                            onCancel = { viewModel.cancelDelayedSend() },
                        )
                    }
                    // Round 67 — the typing row moved INTO the list
                    // (the first LazyColumn item, below the newest
                    // message — see [ThreadTypingRow]): it scrolls
                    // away with the thread instead of staying
                    // pinned above the composer. Nothing renders
                    // here any more.
                    if (selectedMessageIds != null) {
                        // Multi-select bottom menu: replaces the
                        // composer while circles show.
                        MessageSelectionBar(
                            selectedCount = selectedMessages.size,
                            copyEnabled = selectionCopyText(selectedMessages) != null,
                            onClose = { selectedMessageIds = null },
                            onCopy = {
                                selectionCopyText(selectedMessages)?.let { text ->
                                    context.copyToClipboardSensitive(
                                        label = "message",
                                        text = text,
                                    )
                                    haptic.performHapticFeedback(
                                        HapticFeedbackType.LongPress,
                                    )
                                    val label = context.getString(R.string.toast_copied)
                                    scope.launch { snackbarHost.showSnackbar(label) }
                                    selectedMessageIds = null
                                }
                            },
                            onForward = {
                                if (selectedMessages.isNotEmpty()) {
                                    forwardingMessages = selectedMessages
                                }
                            },
                            onDelete = {
                                if (selectedMessages.isNotEmpty()) {
                                    pendingDeleteTransferIds = emptySet()
                                    pendingDeleteGroup = resolveSelectedDeletePairs(
                                        selectedIds = selectedMessageIds ?: emptySet(),
                                        messages = state.messages,
                                        imageGroups = imageGroups,
                                        expandedImageGroups = expandedImageGroups,
                                        stickerPackTransfers = stickerPackTransfers,
                                    )
                                    pendingDelete = selectedMessages.first()
                                }
                            },
                        )
                    } else if (groupEnded) {
                        Text(
                            text = stringResource(R.string.group_ended),
                            modifier = Modifier.padding(16.dp),
                        )
                    } else if (vaultMessageBlocked) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.vault_free_message_blocked),
                                modifier = Modifier.weight(1f),
                            )
                            ProPill(modifier = Modifier.padding(start = 8.dp))
                        }
                    } else {
                        ComposerBar(
                        focusRequester = composerFocusRequester,
                        voice = state.voice,
                        playback = playbackState,
                        // E2E edit/delete — the composer shows the
                        // edit text while editing; the draft waits
                        // underneath, untouched.
                        draft = state.editingMessage?.text ?: state.draft,
                        editMode = state.editingMessage != null,
                        isSendingVoice = state.isSendingVoice,
                        isSending = state.isSending ||
                            state.editingMessage?.isSaving == true,
                        hasPendingAttachments = state.editingMessage == null &&
                            state.pendingAttachments.isNotEmpty(),
                        // E2E — an encrypted 1:1 thread: "Relay message"
                        // placeholder + the encrypted-send glyph.
                        isEncrypted = isThreadEncrypted,
                        onDraftChanged = viewModel::updateDraft,
                        onSendText = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            // E2E edit/delete — in edit mode the
                            // circle is Save: it applies the edit
                            // (or cancels an unchanged text) and
                            // the composer stays up with the
                            // restored draft.
                            if (state.editingMessage != null) {
                                viewModel.saveEditMessage()
                            } else {
                                viewModel.send()
                                // v1.3.11 (F1) — drop focus + hide IME so the freshly-sent
                                // message becomes visible at the bottom of the thread.
                                keyboardController?.hide()
                                focusManager.clearFocus()
                            }
                        },
                        // Round 13 — long-press the send button to schedule: the
                        // preset time goes through the existing `scheduleSend` path,
                        // "Pick date and time" opens the DatePicker → TimePicker flow.
                        scheduleMenuActions = ScheduleMenuActions(
                            onPresetSelected = { epoch -> viewModel.scheduleSend(epoch) },
                            onPickDateTime = { scheduleStep = "date" },
                            // Long-press repeat entry: the preset dialog
                            // (times + repeat picker) for the composer
                            // draft — no body override, the draft is
                            // scheduled and cleared like a preset tap.
                            onScheduleWithRepeat = {
                                scheduledBodyOverride = null
                                scheduleStep = "presets"
                            },
                        ),
                        onStartRecording = viewModel::startVoiceRecording,
                        onStopRecording = viewModel::stopVoiceRecording,
                        onCancelRecording = viewModel::discardVoiceDraft,
                        onTogglePreview = viewModel::togglePreviewPlayback,
                        onSeekPreview = viewModel::seekPreviewTo,
                        onDiscardDraft = viewModel::discardVoiceDraft,
                        onSendVoice = {
                            viewModel.sendVoiceMms()
                            // v1.3.11 (F1) — symmetrical retract for voice MMS dispatch.
                            keyboardController?.hide()
                            focusManager.clearFocus()
                        },
                        attachmentActions = ComposerAttachmentActions(
                            onAttachClick = { attachmentSheetOpen = true },
                            onCameraClick = onCameraClick,
                        ),
                        // Round 13 — the composer icon shows the last-used picker tab
                        // and opens the panel to it. Round 14 — it toggles now that
                        // the composer stays visible above the panel.
                        emojiPickerButton = EmojiPickerButton(
                            iconRes = when (lastPickerTab) {
                                EmojiPickerTab.EMOJI -> R.drawable.ic_emoji_happy_outline
                                EmojiPickerTab.GIF -> R.drawable.ic_gif
                                EmojiPickerTab.STICKER -> R.drawable.ic_sticker
                            },
                            onClick = toggleEmojiPicker,
                        ),
                        // Round 14 — the panel is below the composer now: tapping
                        // the text field (keyboard coming up) closes it, and the
                        // composer drops its own navigation-bar padding while the
                        // panel is open — the panel carries it.
                        pickerOpen = emojiPickerOpen,
                        onTextFieldFocused = { if (emojiPickerOpen) emojiPickerOpen = false },
                        onMicPermissionDenied = {
                            // v1.3.7 — refus de permission = erreur utilisateur visible → rouge.
                            scope.launch {
                                snackbarHost.showError(voicePermissionDenied)
                            }
                        },
                        onPasteImages = { uris ->
                            // E2E edit/delete — no staging while
                            // editing (the staged set is preserved
                            // as it was).
                            if (state.editingMessage == null) {
                                uris.forEach { uri ->
                                    viewModel.onAttachmentPicked(uri, AttachmentKind.PHOTO)
                                }
                            }
                        },
                    )
                        }
                }
            }
            // Round 13 — emoji/GIF/sticker picker: it sits BELOW the composer
            // while open, so the message list shrinks above it instead of
            // being covered. An emoji tap appends to the draft (visible in
            // the box above — the draft is a plain String, no cursor is
            // tracked, so insert-at-cursor is not available) and leaves the
            // panel open for more picks. A sticker tap sends immediately
            // (`sendStickerNow`, Kristin 2026-12-04 — chunked stickers
            // already did); a GIF tap stages through `onAttachmentPicked`
            // and closes the panel — the staged chip sits in the composer
            // bar above, and Send dispatches it as one MMS. The sticker URI comes from `stickerSendUri`, not
            // `stickerAssetUri`: the latter is a `file:///android_asset/`
            // URI the send path cannot read, while the former copies the PNG
            // into the outgoing-MMS cache and returns a FileProvider
            // `content://` URI (correct `image/png` MIME, too).
            if (emojiPickerOpen && !vaultMessageBlocked && selectedMessageIds == null) {
                StickerPackPickerHost(
                    selectedTab = emojiPickerTab,
                    onTabSelected = onPickerTabSelected,
                    onClose = { emojiPickerOpen = false },
                    onEmojiSelected = { emoji ->
                        onPickerTabSelected(EmojiPickerTab.EMOJI)
                        // E2E edit/delete — an emoji picked while
                        // editing lands in the edit text, not the
                        // preserved draft.
                        viewModel.updateDraft(
                            (state.editingMessage?.text ?: state.draft) + emoji,
                        )
                    },
                    onGifSelected = { uri ->
                        if (state.editingMessage != null) {
                            emojiPickerOpen = false
                            return@StickerPackPickerHost
                        }
                        onPickerTabSelected(EmojiPickerTab.GIF)
                        viewModel.onAttachmentPicked(Uri.parse(uri), AttachmentKind.PHOTO)
                        emojiPickerOpen = false
                    },
                    // A custom-pack sticker tap sends immediately
                    // (Kristin 2026-12-04), like the chunked one;
                    // the host already resolved the send URI
                    // (plain: WebP → PNG, E2E: the original).
                    onCustomStickerReady = { uri ->
                        if (state.editingMessage != null) {
                            emojiPickerOpen = false
                            return@StickerPackPickerHost
                        }
                        onPickerTabSelected(EmojiPickerTab.STICKER)
                        viewModel.sendStickerNow(uri)
                    },
                    onCustomStickerTooLarge = { overPartsCap ->
                        scope.launch {
                            val result = snackbarHost.showSnackbar(
                                RelaySnackbarVisuals(
                                    message = if (overPartsCap) {
                                        stickerOverPartsCap
                                    } else {
                                        stickerTooLarge
                                    },
                                    isError = true,
                                    actionLabel = if (overPartsCap) null else stickerInviteAction,
                                ),
                            )
                            if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                                viewModel.sendRelayInvite()
                            }
                        }
                    },
                    onChunkedSticker = { pack, item ->
                        viewModel.sendChunkedSticker(pack.id, item.file)
                    },
                    onCustomStickerFailed = {
                        scope.launch {
                            snackbarHost.showError(stickerSendFailed)
                        }
                    },
                    isE2eEncrypted = isThreadEncrypted,
                    keepOversizeGif = isThreadEncrypted &&
                        viewModel.chunkedHdSendingEnabled,
                    reservedTopPx = abovePanelHeightPx.toFloat(),
                    reservedHeaderPx = topBarHeightPx.toFloat(),
                    reservedBottomPx = imeBottomPx.toFloat(),
                )
            }
        }
        // Feedback round 7 — sticky date header, floating at the
        // top of the list under the pinned banner (if any). `null`
        // while the group's own inline separator is on screen, or
        // when the list is empty. Hidden while older messages
        // load: the "loading older" chip owns the same top-centre
        // spot, and the list is mid-shift then anyway. Feedback
        // round 8 — the pill floats only temporarily (see
        // [showStickyDate]): it slides in while scrolling and
        // slides up out of view shortly after scrolling stops.
        // It renders HERE, after the floating bars in the root
        // Box (with an explicit zIndex), so it sits ON TOP of the
        // header's gradient feather — the feather reaches 100dp
        // below the header, over the pill's spot, and inside the
        // list Box the header (a later root sibling) veiled it.
        // Same component on phone and tablet, so both get this.
        if (!showLoadingOlderPill) {
            val bannerHeightPx = if (pinnedMessage != null && pinnedAt != null && !threadSearchOpen) {
                pinnedBannerHeightPx
            } else {
                0
            }
            StickyDatePill(
                label = stickyDateLabel,
                visible = stickyDateLabel != null && showStickyDate,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(1f)
                    .padding(
                        // Round 73 — below the floating header first,
                        // then below the banner, as before.
                        top = topBarHeightDp +
                            with(LocalDensity.current) { bannerHeightPx.toDp() } + 8.dp,
                    ),
            )
        }
        // Round 62 — scroll-down arrow: a floating button that
        // appears when scrolled up in a thread and scrolls to the
        // newest message (the bottom of the reversed list, index
        // 0). Same spot as the unseen-messages chip and the
        // pinned-latest button (BottomEnd, 16dp) — it only shows
        // when neither of them does, so the three never stack on
        // the same corner: the unseen chip wins while there are
        // unseen messages, the pinned-latest button while the
        // window is anchored on a pinned message. Round 63 — the
        // button is a ROUNDED SQUARE (12dp), not the pill it was,
        // and it waits for a full screen of scroll-up (see
        // [scrolledUpAtLeastOneScreen], hoisted above the list
        // Box). Round 67 — the arrow FADES in and out (no pop),
        // and it is SQUARE: the button's 40dp minimum height is
        // kept and the width matches it, the default content
        // padding zeroed, the 18dp icon centred in the square.
        // It renders HERE, after the floating bars in the root
        // Box (with an explicit zIndex), so it sits ON TOP of the
        // footer's gradient feather — the feather reaches 20dp
        // above the composer, over the arrow's lower edge, and
        // inside the list Box the bottom bar (a later root
        // sibling) veiled it. Same component on phone and tablet.
        val showScrollDownArrow = scrolledUpAtLeastOneScreen && unseenCount == 0 &&
            state.messages.isNotEmpty() && !isPinAnchored
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .zIndex(1f)
                // Round 73 — above the floating composer (see the
                // pinned-latest button in the list Box).
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    top = 16.dp,
                    bottom = bottomBarHeightDp + 16.dp,
                ),
        ) {
            AnimatedVisibility(
                visible = showScrollDownArrow,
                enter = fadeIn(RelayMotion.fastEffects()),
                exit = fadeOut(RelayMotion.fastEffects()),
            ) {
                FilledTonalButton(
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(0.dp),
                    onClick = {
                        scope.launch {
                            // Round 43 — the bottom of the reversed list is index 0.
                            listState.animateScrollToItem(0)
                        }
                    },
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        Icons.Outlined.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.thread_scroll_to_bottom),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        // The snackbar floats above the composer (where the Scaffold
        // used to place it): bottom-aligned, lifted by the measured
        // bottom-bar height (composer + picker + IME padding).
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                // Above the date pill / scroll arrow's zIndex(1f):
                // the snackbar stays the topmost overlay.
                .zIndex(2f)
                .padding(bottom = bottomBarHeightDp),
        ) {
            // v1.3.7 — branchement bi-couleur cohérent avec le système de marque :
            //   - confirmations positives (`isError = false`, défaut) → fond slate-blue
            //     `inverseSurface` (override de marque, cf. `Color.kt:SnackbarBg = BrandBlue`).
            //   - notifications d'échec (`isError = true`, posé par les call sites
            //     d'erreur via `showError` ou `Event.ShowSnackbar(isError = true)`) →
            //     fond [BrandDanger] (`#C62828`), le rouge fort utilisé partout dans
            //     l'app pour les destructives. Volontairement PAS `errorContainer`
            //     Material 3 qui est pâle en light mode. v1.9.0 — extrait dans
            //     `ui.components.RelaySnackbarHost` pour partage cross-écrans.
            RelaySnackbarHost(snackbarHost)
        }
    }

    // Pack sending, receiving side: a Signal pack link in this
    // thread offers the install dialog. A custom pack file offers
    // its install in the pack bubble itself (see StickerPackBubble).
    StickerPackOfferHost(messages = state.messages)

    // Audit R3 (v1.14.8) — Dialog confirmation retry WATCHDOG_TIMEOUT (risque doublon).
    pendingRetryWatchdog?.let { msg ->
        RelayDialog(
            onDismissRequest = { pendingRetryWatchdog = null },
            title = stringResource(R.string.thread_retry_watchdog_title),
            content = { Text(stringResource(R.string.thread_retry_watchdog_body)) },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.thread_retry_watchdog_confirm),
                    onClick = {
                    val id = msg.id
                    pendingRetryWatchdog = null
                    viewModel.retry(id)
                },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.thread_retry_watchdog_cancel),
                    onClick = { pendingRetryWatchdog = null },
                )
            },
        )
    }

    // v1.15.1 — DatePicker pour programmer un message. Date d'aujourd'hui min, pas de cap max.
    // Round 32 — message step: the panel's Schedule row lands here when the
    // composer draft is empty, so scheduling never needs a draft. The typed
    // text becomes the body override for `scheduleSend`; dismissing clears
    // it, like every other exit of this flow.
    if (scheduleStep == "message") {
        com.relay.sms.ui.components.ScheduleMessageDialog(
            allowEmpty = state.pendingAttachments.isNotEmpty(),
            onDismiss = {
                scheduleStep = null
                scheduledBodyOverride = null
                scheduledRecurrence = null
            },
            onConfirm = { text ->
                scheduledBodyOverride = text
                scheduleStep = "presets"
            },
        )
    }
    // Round 33 — preset step (the desktop popup's radio list): four
    // quick times, or "Pick a date and time" for the pickers below. A
    // preset schedules straight away through the existing `scheduleSend`
    // path, with the message step's body override when there is one.
    if (scheduleStep == "presets") {
        com.relay.sms.ui.components.SchedulePresetDialog(
            onPresetSelected = { epoch, recurrence ->
                scheduleStep = null
                viewModel.scheduleSend(epoch, scheduledBodyOverride, recurrence)
                scheduledBodyOverride = null
                scheduledRecurrence = null
            },
            onPickCustom = { recurrence ->
                scheduledRecurrence = recurrence
                scheduleStep = "date"
            },
            onDismiss = {
                scheduleStep = null
                scheduledBodyOverride = null
                scheduledRecurrence = null
            },
        )
    }
    if (scheduleStep == "date") {
        val datePickerState = androidx.compose.material3.rememberDatePickerState(
            initialSelectedDateMillis = System.currentTimeMillis(),
        )
        androidx.compose.material3.DatePickerDialog(
            onDismissRequest = {
                scheduleStep = null
                scheduledBodyOverride = null
                scheduledRecurrence = null
            },
            confirmButton = {
                RelayPillButton(text = stringResource(R.string.action_continue), onClick = {
                    val selected = datePickerState.selectedDateMillis
                    if (selected != null) {
                        scheduledEpochMidnight = selected
                        scheduleStep = "time"
                    } else {
                        scheduleStep = null
                        scheduledBodyOverride = null
                        scheduledRecurrence = null
                    }
                })
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = {
                    scheduleStep = null
                    scheduledBodyOverride = null
                    scheduledRecurrence = null
                },
                )
            },
            shape = RoundedCornerShape(28.dp),
            tonalElevation = 0.dp,
            colors = androidx.compose.material3.DatePickerDefaults.colors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            androidx.compose.material3.DatePicker(
                state = datePickerState,
                colors = androidx.compose.material3.DatePickerDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    selectedDayContainerColor = brandBlue(),
                    selectedDayContentColor = androidx.compose.ui.graphics.Color.White,
                    todayDateBorderColor = brandBlue(),
                    todayContentColor = brandBlue(),
                    selectedYearContainerColor = brandBlue(),
                    selectedYearContentColor = androidx.compose.ui.graphics.Color.White,
                ),
                title = {
                    Text(
                        stringResource(R.string.thread_schedule_date_title),
                        modifier = Modifier.padding(start = 24.dp, top = 16.dp),
                    )
                },
            )
        }
    }
    // v1.15.1 — TimePicker (étape 2) : compose la date choisie + l'heure pour obtenir l'epoch.
    // Round 33 — 12-hour with the AM/PM selector, not 24-hour: the
    // schedule flow must offer AM/PM, like the desktop popup.
    if (scheduleStep == "time") {
        val timePickerState = androidx.compose.material3.rememberTimePickerState(
            initialHour = 9,
            initialMinute = 0,
            is24Hour = false,
        )
        RelayDialog(
            onDismissRequest = {
                scheduleStep = null
                scheduledBodyOverride = null
                scheduledRecurrence = null
            },
            title = stringResource(R.string.thread_schedule_time_title),
            content = {
                androidx.compose.material3.TimePicker(
                    state = timePickerState,
                    colors = androidx.compose.material3.TimePickerDefaults.colors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        selectorColor = brandBlue(),
                        clockDialSelectedContentColor = androidx.compose.ui.graphics.Color.White,
                        periodSelectorSelectedContainerColor = brandBlue(),
                        periodSelectorSelectedContentColor = androidx.compose.ui.graphics.Color.White,
                    ),
                )
            },
            confirmButton = {
                RelayTextButton(text = stringResource(R.string.action_schedule), onClick = {
                    // Combine date (millis at midnight UTC selon DatePicker) + heure/minute locales.
                    // DatePicker retourne l'epoch UTC à 00:00 — on rajoute le décalage local pour
                    // que l'heure choisie soit interprétée dans le fuseau de l'user.
                    val cal = java.util.Calendar.getInstance()
                    cal.timeInMillis = scheduledEpochMidnight
                    cal.timeZone = java.util.TimeZone.getTimeZone("UTC")
                    val year = cal.get(java.util.Calendar.YEAR)
                    val month = cal.get(java.util.Calendar.MONTH)
                    val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
                    val localCal = java.util.Calendar.getInstance().apply {
                        clear()
                        set(year, month, day, timePickerState.hour, timePickerState.minute, 0)
                        set(java.util.Calendar.MILLISECOND, 0)
                    }
                    val epochMs = localCal.timeInMillis
                    scheduleStep = null
                    // Round 32 — the override is consumed here (null on
                    // the composer path, where the draft is scheduled)
                    // and cleared, so a later flow never reuses it.
                    viewModel.scheduleSend(epochMs, scheduledBodyOverride, scheduledRecurrence)
                    scheduledBodyOverride = null
                    scheduledRecurrence = null
                    // v1.25.3 (audit L10) — « Programmer » et non « Continuer » : c'est l'étape
                    // finale du sélecteur, elle valide l'envoi différé. `action_schedule`
                    // existait déjà en FR et EN, simplement jamais référencée.
                })
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = {
                    scheduleStep = null
                    scheduledBodyOverride = null
                    scheduledRecurrence = null
                },
                )
            },
        )
    }

    // v1.3.11 (F4) — phone number actions dialog. Triggered from any bubble's
    // [MessageTextWithLinks] (text body or attachment caption) through the
    // [onPhoneClick] lambda built above.
    pickingPhoneNumber?.let { number ->
        com.relay.sms.ui.components.PhoneActionsDialog(
            number = number,
            onDismiss = { pickingPhoneNumber = null },
            onSnack = { msg -> scope.launch { snackbarHost.showSnackbar(msg) } },
        )
    }

    // v1.3.11 (F5) — forward bottom-sheet. The order of operations matters:
    //   1. stageForward() posts the payload to IncomingShareHolder FIRST so it is in
    //      place by the time the destination ThreadViewModel hydrates.
    //   2. forwardingMessage is cleared BEFORE navigation so the sheet dismisses
    //      cleanly even if the user backs out of the dest screen.
    //   3. The caller's onForwardToConversation does pop+navigate so we don't stack a
    //      new thread on top of the source thread (cleaner back behaviour).
    forwardingMessages?.let { msgs ->
        com.relay.sms.ui.components.ForwardMessageSheet(
            currentConversationId = conversationId,
            onDismiss = { forwardingMessages = null },
            onPickConversation = { destId ->
                // stageForward is suspend (HD reassembly / decrypt):
                // await it BEFORE navigating so the destination
                // thread consumes the real media, not an empty holder.
                scope.launch {
                    viewModel.stageForward(msgs)
                    forwardingMessages = null
                    selectedMessageIds = null
                    onForwardToConversation(destId)
                }
            },
            onPickNewContact = {
                scope.launch {
                    viewModel.stageForward(msgs)
                    forwardingMessages = null
                    selectedMessageIds = null
                    onForwardToNewContact()
                }
            },
        )
    }

    // Round 24 — the "+" reaction picker: the full emoji grid (all 484
    // emojis, titled sections, search at the top) instead of the old
    // 24-emoji quick-pick sheet with its "Other emoji" button and
    // validate step. Tap reacts immediately; tapping the applied emoji
    // again removes the reaction (the sheet applies [toggleReaction]
    // and passes `null` for a removal — same toggle as the
    // quick-reaction row and the desktop picker). Round 54 — only
    // when the reaction is ours: tapping someone else's emoji is a
    // no-op, and the sheet's header names the reactor.
    pickingReactionFor?.let { msgId ->
        val pickedMessage = state.messages.firstOrNull { it.id == msgId }
        val existingReaction = pickedMessage?.reactionEmoji
        // Round 54 — who reacted, for the sheet's header line: our own
        // reaction reads "you"; a peer's reads their contact name when
        // known (memberNames, else the 1:1 thread's display name), else
        // the number. Unknown owner → no header line.
        val reactedByLabel = pickedMessage?.reactionEmoji?.let { emoji ->
            val name = when {
                pickedMessage.reactionIsOwn -> stringResource(R.string.chat_you)
                pickedMessage.reactionByAddress != null ->
                    state.memberNames[pickedMessage.reactionByAddress]
                        ?: if (state.conversation?.isGroup == false) {
                            state.conversation?.displayName
                        } else {
                            null
                        }
                        ?: pickedMessage.reactionByAddress
                else -> null
            }
            name?.let { stringResource(R.string.reaction_picker_reacted_by, emoji, it) }
        }
        com.relay.sms.ui.components.ReactionEmojiPickerSheet(
            currentReaction = existingReaction,
            isOwnReaction = pickedMessage?.reactionIsOwn == true,
            reactedByLabel = reactedByLabel,
            onPicked = { emoji ->
                viewModel.setReaction(msgId, emoji)
                pickingReactionFor = null
            },
            onDismiss = { pickingReactionFor = null },
        )
    }
    pendingDelete?.let { msg ->
        // E2E edit/delete — Delete opens the scope choice:
        // Delete for me always, Delete for everyone only on an
        // eligible message (never a disabled teaser). The dialog
        // is the confirmation, as the old confirm dialog was.
        MessageDeleteDialog(
            canDeleteForEveryone = if (pendingDeleteGroup.isEmpty()) {
                msg.isE2eDeleteForEveryoneEligible()
            } else {
                // Grouped HD: every member transfer must be
                // eligible, or the group keeps Delete for me.
                pendingDeleteGroup.all { (memberId, _) ->
                    state.messages.firstOrNull { it.id == memberId }
                        ?.isE2eDeleteForEveryoneEligible() == true
                }
            },
            onDeleteForMe = {
                if (pendingDeleteGroup.isNotEmpty()) {
                    viewModel.deleteChunkedGroup(pendingDeleteGroup)
                } else {
                    viewModel.deleteMessage(msg.id, pendingDeleteTransferIds)
                }
                pendingDelete = null
                pendingDeleteTransferIds = emptySet()
                pendingDeleteGroup = emptyList()
                selectedMessageIds = null
            },
            onDeleteForEveryone = {
                if (pendingDeleteGroup.isNotEmpty()) {
                    viewModel.deleteChunkedGroupForEveryone(
                        pendingDeleteGroup.map { it.first },
                        pendingDeleteGroup.flatMap { it.second }.toSet(),
                    )
                } else {
                    viewModel.deleteMessageForEveryone(msg.id, pendingDeleteTransferIds)
                }
                pendingDelete = null
                pendingDeleteTransferIds = emptySet()
                pendingDeleteGroup = emptyList()
                selectedMessageIds = null
            },
            onDismiss = {
                pendingDelete = null
                pendingDeleteTransferIds = emptySet()
                pendingDeleteGroup = emptyList()
            },
        )
    }
    // Round 17 — unpin confirmation (menu Unpin + banner X): a stray tap
    // must not drop the pin. Orange, not red — unpinning undoes with one
    // tap (re-pin), like blocking.
    pendingUnpin?.let { msg ->
        DestructiveConfirmDialog(
            title = stringResource(R.string.action_unpin),
            message = stringResource(R.string.thread_confirm_unpin_message),
            confirmLabel = stringResource(R.string.action_unpin),
            confirmColor = com.relay.sms.ui.theme.BrandBlocked,
            onConfirm = {
                viewModel.togglePin(msg.id)
                pendingUnpin = null
            },
            onDismiss = { pendingUnpin = null },
        )
    }

    if (attachmentSheetOpen) {
        AttachmentPickerSheet(
            onDismiss = { attachmentSheetOpen = false },
            onAttachmentPicked = { uri, kind ->
                viewModel.onAttachmentPicked(uri, kind)
            },
            onPhotosPicked = { uris -> viewModel.onAttachmentsPicked(uris) },
        )
    }

    // Attachment confirmation dialog — v1.2.1 UX fix. The picker drops the file into the
    // staging slot, and the user explicitly validates here before any MMS dispatch. Cancel
    // deletes the cached copy.
    // v1.3.4 — le dialog modal `pendingAttachment` (v1.2.1) est SUPPRIMÉ au profit
    // d'une bande staging dans le composer (cf. `PendingAttachmentsBar` ci-dessous,
    // affichée dans `bottomBar` au-dessus du champ texte). L'utilisateur empile autant
    // de PJ qu'il veut, écrit éventuellement du texte, et tape Envoyer une seule fois
    // pour tout dispatcher en 1 MMS multipart.

    // Details side panel (replaces the old stats dialog): big avatar,
    // action rows, group members, and the Photos / Videos / Files tabs.
    // The panel keeps its own media ViewModel; everything else here is
    // the same flows the old overflow menu wired.
    if (detailsPanelOpen) {
        val detailsConversation = state.conversation
        if (detailsConversation != null) {
            com.relay.sms.ui.screens.details.ConversationDetailsPanel(
                conversation = detailsConversation,
                title = title,
                subtitleNumber = headerSubtitleNumber,
                // Round 43 — the panel's 96dp header avatar gets the
                // best available photo (full-size when the contact
                // has one — the thumbnail pixelates at that size).
                contactPhotoUri = state.contactPhotoLargeUri,
                // E2E — the encryption row: 1:1 threads only
                // (groups have no single peer). Gap 7 — the state
                // is the hub-synced one from the mirrored peer
                // store, so a linked device shows it too: the
                // tablet never probes or holds identity keys
                // (display-only). Null = no row. Round 49: the
                // GROUP encryption row rides the actions bundle
                // below (the panel is at the 20-parameter cap).
                e2ePeerState = state.e2ePeerState.takeIf {
                    !detailsConversation.isGroup
                },
                e2eVerified = state.e2eVerified,
                onOpenE2eVerification = {
                    e2ePeerAddress?.let { e2eVerificationTarget = it to title }
                },
                // Round 41 — manual probe retry from the Details
                // panel: one probe now, bypassing the budget.
                onRetryE2eProbe = { viewModel.retryE2eProbe() },
                isUnknownContact = !detailsConversation.isGroup &&
                    detailsConversation.displayName == null &&
                    state.peerDisplayName == null,
                memberNames = state.memberNames,
                memberPhotos = state.memberPhotos,
                showAddToContacts = !detailsConversation.isGroup &&
                    !state.hasContact && !state.isClientMode,
                showEditContact = !detailsConversation.isGroup &&
                    state.hasContact && !state.isClientMode,
                // Round 32 — Schedule is always available from the
                // panel: with an empty draft the flow opens its
                // message step first, so there is never "nothing to
                // schedule". (The composer's own button keeps its
                // draft-or-attachment gate — it has no message step.)
                canSchedule = true,
                canExport = state.messages.isNotEmpty(),
                isExporting = state.isExporting,
                actions = com.relay.sms.ui.screens.details.ConversationDetailsActions(
                    onSchedule = {
                        // Draft non-blank: straight to the preset
                        // times. Blank: type the message first, then
                        // the presets (a preset schedules it, "Pick a
                        // date and time" opens the pickers).
                        scheduleStep = if (state.draft.isNotBlank()) "presets" else "message"
                    },
                    onExportPdf = { viewModel.exportToPdf() },
                    onChatColors = { appearanceOpen = true },
                    onToggleMute = { viewModel.toggleMute() },
                    onBlock = {
                        if (state.conversation?.groupBlockedAt != null) {
                            detailsPanelOpen = false
                            viewModel.unblockPlainGroup()
                        } else {
                            askBlock = true
                        }
                    },
                    // Client mode C3 — Schedule and Block are wired
                    // on a linked device (wire frames); Delete stays
                    // hidden (no delete frame at all). Round 72 —
                    // Rename is wired too now (the
                    // `rename_conversation` frame).
                    onDelete = if (state.isClientMode) {
                        null
                    } else {
                        { askDelete = true }
                    },
                    onRename = { renameOpen = true },
                    onCreateContact = { viewModel.requestCreateContact() },
                    onAddContact = { viewModel.requestAddContact() },
                    onEditContact = { viewModel.requestEditContact() },
                    onMemberClick = { addr -> viewModel.openMemberContact(addr) },
                    // v1.12.0 — vault row, hidden in PanicDecoy.
                    onMoveVault = if (state.isPanicDecoy) {
                        null
                    } else {
                        {
                            viewModel.moveCurrentConversationToVault(
                                intoVault = state.conversation?.inVault != true,
                            )
                        }
                    },
                    // The panel only changes the avatar — the bubble
                    // colour AND gradient pass through untouched.
                    onSetAvatar = { uri ->
                        viewModel.setAppearance(
                            state.conversation?.bubbleColorArgb,
                            uri,
                            state.conversation?.bubbleGradientId,
                        )
                    },
                    // Round 45 — the regular-SMS handshake retry,
                    // in the encryption box's expanded area.
                    onRetryE2eProbeViaSms = { viewModel.retryE2eProbeViaSms() },
                    hasDecryptFailed = state.messages.any { it.decryptFailed },
                    // Round 49 — the group encryption row (design
                    // §13): group threads only (1:1 threads use
                    // the peer-state row above). Gap 7 — the state
                    // is the hub-synced one from the mirrored group
                    // store, so a linked device shows it too: the
                    // tablet never probes or holds identity keys
                    // (display-only). Null = no row.
                    e2eGroupState = state.e2eGroupState.takeIf {
                        detailsConversation.isGroup
                    },
                    // E2E groups — the per-member labels + safety
                    // tap for the Members rows (hub peer rows, or
                    // the hub mirror on a linked device).
                    memberE2eLabels = state.e2eMemberLabels,
                    onMemberSafetyClick = { addr ->
                        e2eVerificationTarget = addr to (
                            state.memberNames[addr]
                                ?: addr.formatPhoneNumberForDisplay()
                            )
                    },
                    // Details action row: Email only with an
                    // address; Call reuses the header path;
                    // Share hands over the vCard; Add starts a
                    // new group with this thread's participant(s)
                    // preselected (SMS cannot add to a thread).
                    contactEmail = state.contactEmails.firstOrNull(),
                    onCall = callCurrentContact,
                    onEmail = {
                        val email = state.contactEmails.firstOrNull()
                        val opened = email != null && runCatching {
                            context.startActivity(SmartActionIntents.emailIntent(email))
                            true
                        }.getOrDefault(false)
                        if (!opened) {
                            scope.launch { snackbarHost.showSnackbar(noAppLabel) }
                        }
                    },
                    onShareContact = {
                        val number = state.conversation?.addresses
                            ?.firstOrNull()?.raw.orEmpty()
                        scope.launch {
                            val shared = com.relay.sms.ui.screens.details.shareContact(
                                context = context,
                                displayName = state.contactName ?: title,
                                number = number,
                                emails = state.contactEmails,
                                contactId = state.contactId
                                    .takeIf { !state.isClientMode },
                                chooserTitle = detailsShareLabel,
                            )
                            if (!shared) {
                                snackbarHost.showSnackbar(detailsShareFailedLabel)
                            }
                        }
                    },
                    onAddToGroup = {
                        val participants = state.conversation?.addresses
                            ?.map { it.raw }?.distinct().orEmpty()
                        if (participants.isNotEmpty()) {
                            detailsPanelOpen = false
                            onAddToGroup(participants)
                        }
                    },
                    onInviteGroup = {
                        detailsPanelOpen = false
                        viewModel.stageGroupInviteInComposer()
                        scope.launch {
                            delay(250)
                            runCatching { composerFocusRequester.requestFocus() }
                        }
                    },
                    onLeaveGroup = {
                        detailsPanelOpen = false
                        askLeave = true
                    },
                    // Disappearing messages — the row above
                    // Schedule, subtitle = the current timer.
                    // Shown on a linked device too (the subtitle
                    // is the hub's synced timer and the picker
                    // sends the pick to the hub); hidden only
                    // in an ended group (read-only).
                    disappearingDurationMs = detailsConversation.disappearingTimerMs,
                    onDisappearingMessages = if (groupEnded) {
                        null
                    } else {
                        { disappearingPickerOpen = true }
                    },
                ),
                onDismiss = { detailsPanelOpen = false },
            )
        }
    }
    // E2E — the safety-number verification sheet: opened from the
    // details-panel encryption row, a key-change notice, or an
    // encrypted group member's label. The target carries whose
    // number it is (the 1:1 peer or that member).
    e2eVerificationTarget?.let { (e2eAddress, e2eName) ->
        E2eVerificationSheet(
            address = e2eAddress,
            contactName = e2eName,
            onDismissRequest = { e2eVerificationTarget = null },
        )
    }
    // Round 55 — the first-map-tap sheet: choosing a provider saves it
    // and opens the pending map with it; dismissing opens the pending
    // map with the current provider and never re-prompts.
    val pendingMapRequest = pendingMapOpen
    if (pendingMapRequest != null) {
        MapProviderSheet(
            current = state.mapsProvider,
            onSelect = { provider ->
                viewModel.setMapsProvider(provider)
                pendingMapOpen = null
                if (!executeMapOpen(pendingMapRequest, provider)) {
                    scope.launch { snackbarHost.showSnackbar(noAppLabel) }
                }
            },
            onDismiss = {
                viewModel.markMapsProviderAsked()
                pendingMapOpen = null
                if (!executeMapOpen(pendingMapRequest, state.mapsProvider)) {
                    scope.launch { snackbarHost.showSnackbar(noAppLabel) }
                }
            },
        )
    }
    // Disappearing messages — the duration picker from the
    // Details row. Off applies at once; a duration applies at
    // once in an encrypted conversation (both sides move
    // together), and warns first in a not-encrypted one (local
    // deletion only — the warning below). On a linked device
    // the same picker and warning run here, and the confirmed
    // pick goes to the hub instead of applying locally.
    if (disappearingPickerOpen) {
        DisappearingMessagesDialog(
            currentTimerMs = state.conversation?.disappearingTimerMs,
            onPick = { pickedMs ->
                disappearingPickerOpen = false
                if (disappearingWarningNeeded(pickedMs, disappearingEncrypted)) {
                    pendingDisappearingWarningMs = pickedMs
                } else {
                    viewModel.setDisappearingDuration(pickedMs, disappearingEncrypted)
                }
            },
            onDismiss = { disappearingPickerOpen = false },
        )
    }
    // Disappearing messages — the not-encrypted warning: turning
    // a timer on here only deletes on this device, their copies
    // stay. Confirm applies it locally (on a linked device the
    // confirmed pick goes to the hub, which applies it
    // local-only there); cancel keeps the old timer untouched.
    pendingDisappearingWarningMs?.let { pickedMs ->
        RelayDialog(
            onDismissRequest = { pendingDisappearingWarningMs = null },
            title = stringResource(R.string.details_disappearing_warning_title),
            content = {
                Text(
                    stringResource(
                        if (state.conversation?.isGroup == true) {
                            R.string.details_disappearing_warning_group_body
                        } else {
                            R.string.details_disappearing_warning_body
                        },
                    ),
                )
            },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.details_disappearing_turn_on),
                    onClick = {
                        pendingDisappearingWarningMs = null
                        viewModel.setDisappearingDuration(pickedMs, encrypted = false)
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { pendingDisappearingWarningMs = null },
                )
            },
        )
    }
    // Disappearing messages — the encrypted change was refused
    // because the peer (or a member) has not updated yet. Nothing
    // changed locally; the dialog says so.
    if (disappearingUpdateNeededOpen) {
        RelayDialog(
            onDismissRequest = { disappearingUpdateNeededOpen = false },
            title = stringResource(R.string.details_disappearing_update_needed_title),
            content = {
                Text(stringResource(R.string.details_disappearing_update_needed_body))
            },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.action_close),
                    onClick = { disappearingUpdateNeededOpen = false },
                )
            },
        )
    }
    // Disappearing messages — the encrypted change could not be
    // sent. Nothing changed locally; the dialog says so.
    if (disappearingFailedOpen) {
        RelayDialog(
            onDismissRequest = { disappearingFailedOpen = false },
            title = stringResource(R.string.details_disappearing_messages),
            content = {
                Text(stringResource(R.string.details_disappearing_failed_body))
            },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.action_close),
                    onClick = { disappearingFailedOpen = false },
                )
            },
        )
    }
    // v1.11.0 — Sujet 5 apparence : dialog couleur bulle (Chat colors and background).
    if (appearanceOpen) {
        com.relay.sms.ui.components.AppearanceDialog(
            currentBubbleColorArgb = state.conversation?.bubbleColorArgb,
            onDismiss = { appearanceOpen = false },
            onConfirm = { color, gradient ->
                // The dialog only changes the colour / gradient —
                // the avatar passes through untouched.
                viewModel.setAppearance(color, state.conversation?.avatarUri, gradient)
                appearanceOpen = false
            },
            currentBubbleGradientId = state.conversation?.bubbleGradientId,
            // Round 71 (item 15) — the Background section: the
            // choice applies through the ViewModel (image file +
            // Room write, local-only) and closes the picker.
            currentBackground = threadBackground,
            currentBackgroundImageFile = backgroundImageFile,
            onBackgroundConfirm = { choice ->
                viewModel.applyBackgroundChoice(choice)
                appearanceOpen = false
            },
        )
    }
    // v1.28.3 — nommer le groupe.
    if (renameOpen) {
        com.relay.sms.ui.components.RenameGroupDialog(
            current = state.conversation?.customName,
            onDismiss = { renameOpen = false },
            onConfirm = { nom ->
                viewModel.renameGroup(nom)
                renameOpen = false
            },
        )
    }
    if (askBlock) {
        // v1.25.3 (audit M18) — le corps du dialogue reprenait le titre de la conversation (un
        // nom ou un numéro) en guise d'explication : l'utilisateur confirmait un geste
        // irréversible sans jamais lire ce qu'il allait déclencher. Les ressources explicatives
        // existaient déjà et n'étaient utilisées nulle part.
        DestructiveConfirmDialog(
            title = stringResource(R.string.conversation_block_confirm_title),
            message = stringResource(R.string.conversation_block_confirm_body),
            confirmLabel = stringResource(R.string.action_block),
            confirmColor = com.relay.sms.ui.theme.BrandBlocked,
            onConfirm = {
                askBlock = false
                // v1.2.5: block-from-detail now also removes the conversation so the user is
                // not left staring at the very thread they just blocked. List-level Block
                // (bottom sheet) keeps the block-only behaviour for users wanting to keep
                // the history.
                viewModel.blockSenders { onBack() }
            },
            onDismiss = { askBlock = false },
        )
    }
    if (askDelete) {
        DestructiveConfirmDialog(
            title = stringResource(R.string.conversations_delete_confirm_title),
            message = stringResource(R.string.conversations_delete_confirm_body),
            confirmLabel = stringResource(R.string.action_delete),
            onConfirm = {
                askDelete = false
                viewModel.deleteThisConversation { onBack() }
            },
            onDismiss = { askDelete = false },
        )
    }
    // v1.2.1: the "Confirm before broadcast" setting (Réglages → Envoi) drives every
    // outgoing path — SMS text, MMS voice, and MMS attachments. Toggle OFF → instant send
    // everywhere. Toggle ON → this dialog (for text), the voice confirm below, and the
    // attachment confirm below it. Three dialogs, one setting, consistent.
    //
    // ⚠️ v1.28.3 (F30) — ce commentaire a ÉTÉ FAUX de la v1.3.4 à la v1.28.2. Il renvoyait à un
    // « attachment confirm at the bottom of the file » qui n'existait plus : la v1.3.4 avait
    // retiré le dialogue de confirmation des pièces jointes au profit de la bande de staging du
    // composeur. Le remplacement était juste pour ce que faisait ce dialogue-là — valider un
    // fichier au moment du choix — mais il a emporté avec lui la confirmation d'ENVOI, sans que
    // personne le remarque, ce commentaire continuant d'affirmer le contraire. Le chemin média
    // est de nouveau couvert, par le dialogue ajouté plus bas.
    if (askLeave) {
        RelayDialog(
            onDismissRequest = { askLeave = false },
            title = stringResource(R.string.group_leave_confirm_title),
            content = {
                Text(
                    stringResource(
                        if (isThreadEncrypted) {
                            R.string.group_leave_confirm_body
                        } else {
                            R.string.plain_group_leave_confirm_body
                        },
                    ),
                )
            },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.details_action_leave),
                    onClick = {
                        askLeave = false
                        viewModel.leaveGroup { ok ->
                            if (!ok) {
                                scope.launch {
                                    snackbarHost.showSnackbar(groupLeaveFailedLabel)
                                }
                            }
                        }
                    },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { askLeave = false },
                )
            },
        )
    }

    state.pendingSend?.let { body ->
        // v1.2.3 audit U10: Send is the positive primary action — autofocus + Button (heavier
        // weight) instead of two ambiguous TextButtons. Material 3 confirm-flow guideline.
        val sendFocus = remember { androidx.compose.ui.focus.FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            runCatching { sendFocus.requestFocus() }
        }
        RelayDialog(
            onDismissRequest = { viewModel.cancelPendingSend() },
            title = stringResource(R.string.settings_confirm_send_title),
            content = { Text(body) },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.action_send),
                    modifier = Modifier.focusRequester(sendFocus),
                    onClick = { viewModel.confirmPendingSend() },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { viewModel.cancelPendingSend() },
                )
            },
        )
    }

    if (state.pendingVoiceConfirm) {
        val sendFocus = remember { androidx.compose.ui.focus.FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            runCatching { sendFocus.requestFocus() }
        }
        RelayDialog(
            onDismissRequest = { viewModel.cancelPendingVoice() },
            title = stringResource(R.string.voice_confirm_title),
            content = { Text(stringResource(R.string.voice_confirm_body)) },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.action_send),
                    modifier = Modifier.focusRequester(sendFocus),
                    onClick = { viewModel.confirmPendingVoice() },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { viewModel.cancelPendingVoice() },
                )
            },
        )
    }

    // v1.28.3 (F30) — troisième dialogue, celui que le commentaire du haut promettait déjà.
    // Annuler ne supprime AUCUN fichier : les pièces jointes restent dans la bande de staging,
    // exactement comme après un échec d'envoi, pour que refuser ne coûte pas de les rechoisir.
    // Kristin 2026-12-08 — a picked file over 64 MB warns
    // instead of refusing: Cancel drops it, Proceed stages it
    // and the usual compression/transcode fits it to the caps.
    if (state.pendingLargeAttachmentSize != null) {
        RelayDialog(
            onDismissRequest = { viewModel.cancelLargeAttachment() },
            title = stringResource(R.string.large_file_warning_title),
            content = { Text(stringResource(R.string.large_file_warning_body)) },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.large_file_proceed),
                    onClick = { viewModel.confirmLargeAttachment() },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { viewModel.cancelLargeAttachment() },
                )
            },
        )
    }

    if (state.pendingAttachmentSend) {
        val sendFocus = remember { androidx.compose.ui.focus.FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            runCatching { sendFocus.requestFocus() }
        }
        RelayDialog(
            onDismissRequest = { viewModel.cancelPendingAttachmentSend() },
            title = stringResource(R.string.settings_confirm_send_title),
            content = {
                // A tapped sticker held for confirmation is not in
                // pendingAttachments — counting that list read
                // "0 attachments…" (Kristin, 2026-12-14).
                if (state.pendingStickerSend) {
                    Text(stringResource(R.string.thread_confirm_sticker_body))
                } else {
                    Text(
                        pluralStringResource(
                            R.plurals.thread_confirm_attachments_body,
                            state.pendingAttachments.size,
                            state.pendingAttachments.size,
                        ),
                    )
                }
            },
            confirmButton = {
                RelayPillButton(
                    text = stringResource(R.string.action_send),
                    modifier = Modifier.focusRequester(sendFocus),
                    onClick = { viewModel.confirmPendingAttachmentSend() },
                )
            },
            dismissButton = {
                RelayTextButton(
                    text = stringResource(R.string.action_cancel),
                    onClick = { viewModel.cancelPendingAttachmentSend() },
                )
            },
        )
    }
}

/**
 * Feedback round 5 — pinned-message banner, measured off
 * `02___Thread_Pinned.png` (390x844, 1x): a solid brand-blue card
 * (16dp radius, 12dp side margins, 4dp under the header, ~63dp tall)
 * with the sender on the first line ("You" for your own messages) and an
 * X at the top-right, then the message text (one line, truncated) and the
 * "Pinned · date at time" line (pin date, white at 70%) sharing the second
 * line, bottom-aligned. Tapping the card jumps to the message (loading the
 * window around it first when it is outside the loaded window); the X
 * removes the pin.
 *
 * Feedback round 6 — the card FLOATS over the top of the message list
 * (an overlay inside the list's Box, not a row above it), so there is no
 * background band around it — the first message peeks out from behind it,
 * like the design. The sender is 13sp (smaller than the 15sp preview,
 * measured from the design), the date has no year ("11/8"), and the X's
 * right edge aligns with the vertical plane where the "M" in "PM" ends.
 */
@Composable
private fun PinnedMessageBanner(
    message: Message,
    pinnedAt: Long,
    isGroup: Boolean,
    title: String,
    memberNames: Map<String, String>,
    formatters: com.relay.sms.ui.util.ChatFormatters,
    canUnpin: Boolean,
    onJump: () -> Unit,
    onUnpin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Round 20 — the banner is a [brandBlue] surface with [onBrandBlue]
    // content: fixed brand blue + white, or the wallpaper pair when
    // dynamic colours are on.
    val bannerContent = onBrandBlue()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(brandBlue())
            .clickable(onClick = onJump)
            .semantics { role = Role.Button }
            // Feedback round 7 — more air below the message text and date:
            // the sender row's 32dp X box made the top read roomier than
            // the bottom (~16dp vs ~11.5dp of visible blue). 12dp below
            // evens them out.
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = pinnedSenderLabel(
                        message = message,
                        isGroup = isGroup,
                        title = title,
                        memberNames = memberNames,
                        youLabel = stringResource(R.string.chat_you),
                    ),
                    // Feedback round 6 — sender 15sp -> 13sp, smaller than
                    // the 15sp preview (measured from the Figma design).
                    style = RelayText.MessageBody.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = bannerContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (canUnpin) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onUnpin)
                            .semantics { role = Role.Button },
                        // Feedback round 6 — the glyph hugs the box's right
                        // edge, so its right side aligns with the vertical
                        // plane where the "M" in "PM" ends on the line below.
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close_circle_outline),
                            contentDescription = stringResource(R.string.action_unpin),
                            tint = bannerContent,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = pinnedPreviewText(
                        message = message,
                        photoLabel = stringResource(R.string.attach_photo),
                        videoLabel = stringResource(R.string.attach_video),
                        voiceLabel = stringResource(R.string.thread_pinned_voice),
                        fileLabel = stringResource(R.string.thread_pinned_attachment),
                    ),
                    style = RelayText.MessageBody.copy(fontSize = 15.sp),
                    color = bannerContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                // Feedback round 7 — FixedTypeSize, like the bubble
                // timestamps: without it the date followed the system font
                // scale and rendered larger than the 12sp bubble times.
                FixedTypeSize {
                    Text(
                        text = stringResource(
                            R.string.thread_pinned_label,
                            // Feedback round 6 — no year: "11/8" instead of
                            // "11/8/26" (see ChatFormatters.shortDateNoYear).
                            formatters.shortDateNoYear.format(Date(pinnedAt)),
                            formatters.time.format(Date(pinnedAt)),
                        ),
                        style = RelayText.BubbleMeta,
                        color = bannerContent.copy(alpha = 0.7f),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Relay UI refresh — thread header: 64dp, floating over the thread
 * background (no solid surface — the glass behind it is
 * [GlassBarBackground]). Back chevron (24dp,
 * on-surface) + 37dp avatar + name; the search, call and ⋮ glyphs are 24dp
 * on-surface-variant, and the ⋮ uses `ic_more_vert_tall` so its DRAWN height
 * (19.4dp) matches the search and call glyphs. The 36dp hit areas leave the
 * ⋮ centre 27dp from the edge, like the home screen. Tapping the avatar,
 * the name, the number, or the active status (round 67 presence) opens
 * the details side panel — the whole middle area is one click target —
 * as does the ⋮. The back arrow, search and call stay separate actions.
 */
@Composable
private fun ThreadHeader(
    title: String,
    subtitleNumber: String?,
    /**
     * Round 67 — last active / presence: the peer's activity
     * status ("Active now" / "Last seen …"), shown INSTEAD of the
     * phone number on a Relay-to-Relay conversation. Null
     * everywhere else — the number shows as today. The status
     * sits inside the same tappable name area, so tapping it
     * opens the Details panel like tapping the name or number.
     */
    presenceStatus: PresenceStatus? = null,
    /**
     * Round 71 — the members line under a NAMED group's title
     * ("Mark, Michelle, (467) 46..."): shown INSTEAD of the number
     * (groups have none) when the group has a chosen name. Null
     * everywhere else — the header renders as today.
     */
    groupMembersLine: String? = null,
    isGroup: Boolean,
    avatarUri: String?,
    /** Shown when a custom [avatarUri] fails to load. */
    avatarFallbackUri: String? = null,
    /** Feedback round 10 — 1-to-1 thread with a non-contact: grey person avatar. */
    isUnknownContact: Boolean = false,
    canCall: Boolean,
    onBack: () -> Unit,
    onCall: () -> Unit,
    onDetails: () -> Unit,
    /**
     * Round 71 — item 12: in a group thread, tapping the NAME
     * renames the group. Null everywhere else (1:1 threads) —
     * the name area then stays part of the Details tap, as today.
     */
    onTitleClick: (() -> Unit)? = null,
    /** Feedback round 5 — opens the in-conversation search pill. */
    onSearchClick: () -> Unit,
    /** The ⋮ opens the details side panel directly (no overflow menu). */
    onMoreClick: () -> Unit,
    /**
     * Live per-thread SMS segment pill (debug aid), shown
     * top right before the search/call/⋮ icons. Empty by
     * default; the pill itself renders nothing when it has
     * no count (a note, or an old hub in client mode).
     */
    smsSegmentPill: @Composable () -> Unit = {},
    /**
     * Round 72 — the gradient behind the header: the thread's
     * custom background (null = the default theme background),
     * for the floating header's gradient feather (see
     * [GlassBarBackground] — the same treatment whether or not
     * a background image is set). The header itself paints no
     * surface any more — it floats over the background.
     */
    background: ConversationBackground? = null,
) {
    val cs = MaterialTheme.colorScheme
    // Round 72 — floating header: no solid surface — the
    // gradient feather sits behind the row, over the thread's
    // full-screen background.
    Box {
        GlassBarBackground(
            background = background,
            edge = GlassBarEdge.TOP,
            modifier = Modifier.matchParentSize(),
        )
        Column(modifier = Modifier.statusBarsPadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // Round 4 — 56dp -> 64dp: the header was still cramped after round 3
                    // (44dp -> 56dp). Same elements and order; the extra height is pure
                    // breathing room.
                    // Feedback round 6 — end padding 4dp -> 9dp, so the ⋮ sits 27dp
                    // from the edge like the home screen's (see ConversationsScreen).
                    .height(64.dp)
                    .padding(start = 4.dp, end = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onBack)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    // Feedback round 7 — on-surface, 24dp, like the Settings
                    // back arrow (was brand blue, 22dp).
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = cs.onSurface,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onDetails)
                        .semantics { role = Role.Button },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RelayAvatar(
                        label = title,
                        // Feedback round 6 — 32dp -> 37dp: 5px taller, as measured
                        // in Figma. The initials keep their fixed size, so the
                        // bigger circle gives them the same breathing room the
                        // 48dp home avatars already have.
                        size = 37.dp,
                        customUri = avatarUri,
                        fallbackUri = avatarFallbackUri,
                        isGroup = isGroup,
                        isUnknownContact = isUnknownContact,
                    )
                    // Feedback round 5 — avatar-to-text gap 8dp -> 16dp, matching
                    // the pinned-thread screenshot (measured 17dp; 16dp is the
                    // standard step, within 1px).
                    Spacer(Modifier.width(16.dp))
                    // Round 71 — item 12: in a group thread the NAME
                    // itself renames the group (the avatar keeps
                    // opening Details, like the ⋮) — [onTitleClick]
                    // is null everywhere else, and the Column stays
                    // plain text then, inside the Details tap.
                    Column(
                        modifier = Modifier.weight(1f).then(
                            if (onTitleClick != null) {
                                Modifier.clickable(onClick = onTitleClick)
                                    .semantics { role = Role.Button }
                            } else {
                                Modifier
                            },
                        ),
                    ) {
                        Text(
                            text = title,
                            style = RelayText.ThreadTitle,
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // Round 67 — presence replaces the number under
                        // the name on a Relay-to-Relay conversation (the
                        // dot + "Active now" / "Last seen …", same 12sp
                        // as the number); the number shows otherwise.
                        if (presenceStatus != null) {
                            PresenceSubtitle(status = presenceStatus)
                        } else if (groupMembersLine != null) {
                            // Round 71 — a named group shows its members
                            // under the name, same 12sp as the number,
                            // truncated with an ellipsis like the title.
                            Text(
                                text = groupMembersLine,
                                style = RelayText.Timestamp.copy(fontSize = 12.sp),
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (subtitleNumber != null) {
                            Text(
                                text = subtitleNumber,
                                // Feedback round 5 — 13sp -> 12sp, matching the
                                // pinned-thread screenshot (number band ~7px tall).
                                style = RelayText.Timestamp.copy(fontSize = 12.sp),
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                // Feedback round 5 — header icon order matches the Figma thread:
                // search (magnifier), call, ⋮. The magnifier opens the
                // in-conversation search pill. Same icon and tint as the
                // conversations list search (`ic_search`, on-surface-variant like
                // the ⋮ next to it — feedback round 7: the thread used on-surface,
                // darker than the home header).
                Spacer(Modifier.width(8.dp))
                smsSegmentPill()
                Box(
                    modifier = Modifier
                        // Feedback round 5 — 44dp -> 36dp, matching the
                        // pinned-thread screenshot (icon centres ~33-36dp apart).
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onSearchClick)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_search),
                        contentDescription = stringResource(R.string.thread_search_hint),
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
                if (canCall) {
                    // Feedback round 6 — 5dp between the search and the call
                    // icon, so the magnifier sits a touch further left.
                    Spacer(Modifier.width(5.dp))
                    // The outlined call icon (`ic_call_outline`, outline
                    // handset), like the desktop thread header. Tinted
                    // on-surface-variant at the call site, like the search
                    // magnifier and the ⋮ next to it. The call action
                    // itself is unchanged. The 22dp size is kept: the
                    // outline glyph fills its 19x19 viewBox, so it
                    // renders at the same ~50px as the search and ⋮
                    // glyphs. The 36dp touch box is unchanged.
                    Box(
                        modifier = Modifier
                            // Feedback round 5 — 44dp -> 36dp, as the search box.
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onCall)
                            .semantics { role = Role.Button },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_call_outline),
                            contentDescription = stringResource(R.string.action_call),
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        // Feedback round 5 — 44dp -> 36dp, as the search box.
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onMoreClick)
                        .semantics { role = Role.Button },
                    contentAlignment = Alignment.Center,
                ) {
                    // Feedback round 7 — `ic_more_vert_tall` instead of Material
                    // MoreVert: the drawn glyph is 19.4dp tall, matching the
                    // search and call glyphs (MoreVert drew at 16dp). Tinted
                    // on-surface-variant like the home header's ⋮.
                    Icon(
                        painter = painterResource(R.drawable.ic_more_vert_tall),
                        contentDescription = stringResource(R.string.action_more),
                        tint = cs.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}

/**
 * Feedback round 5 — the in-conversation search pill that replaces the
 * thread header while searching, matching the conversations list search
 * pill (round 4): a full-width pill (48dp high, fully rounded), "Search in
 * this conversation" placeholder, no magnifier inside, and Kristin's
 * close-circle icon at the right end — tapping it closes the pill. The
 * match count ("2 of 5", or "No results") and the up/down jump controls sit
 * to the right of the pill; the keyboard's search key jumps to the next
 * match. Matches stay in place in the thread with highlighting — nothing is
 * hidden — so the user keeps the conversation context around a match.
 */
@Composable
private fun ThreadSearchHeader(
    query: String,
    onQueryChange: (String) -> Unit,
    /** "2 of 5", "No results", or null while the query is still blank. */
    matchLabel: String?,
    canNavigate: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    focusRequester: FocusRequester,
    /**
     * Round 72 — the gradient behind the search header, like
     * the thread header's (see [ThreadHeader]): the thread's
     * custom background, or null for the default theme
     * background.
     */
    background: ConversationBackground? = null,
) {
    val cs = MaterialTheme.colorScheme
    // Hoisted: stringResource is @Composable and cannot run inside .semantics {}.
    val closeLabel = stringResource(R.string.action_close)
    // Round 72 — floating header: no solid surface — the
    // gradient feather sits behind the row, over the thread's
    // full-screen background.
    Box {
        GlassBarBackground(
            background = background,
            edge = GlassBarEdge.TOP,
            modifier = Modifier.matchParentSize(),
        )
        Column(modifier = Modifier.statusBarsPadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RelayTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier.weight(1f).height(48.dp),
                    placeholder = stringResource(R.string.thread_search_hint),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                        onSearch = { onNext() },
                    ),
                    cornerRadius = 24.dp,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                    focusRequester = focusRequester,
                    trailingIcon = {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onClose)
                                .semantics {
                                    contentDescription = closeLabel
                                    role = Role.Button
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close_circle_outline),
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    },
                )
                matchLabel?.let { label ->
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
                IconButton(onClick = onPrevious, enabled = canNavigate) {
                    Icon(
                        Icons.Outlined.KeyboardArrowUp,
                        contentDescription = stringResource(R.string.thread_search_previous),
                        tint = cs.onSurface,
                        modifier = Modifier.size(24.dp),
                    )
                }
                IconButton(onClick = onNext, enabled = canNavigate) {
                    Icon(
                        Icons.Outlined.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.thread_search_next),
                        tint = cs.onSurface,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun DestructiveConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    /**
     * v1.25.3 — teinte du bouton de confirmation. Rouge par défaut (suppression, geste sans
     * retour) ; l'appelant passe [com.relay.sms.ui.theme.BrandBlocked] pour un blocage, qui
     * se défait d'un tap et ne mérite donc pas le même signal.
     */
    confirmColor: Color = BrandDanger,
) {
    // v1.2.5: revert to the solid BrandDanger fill — the Material 3 `errorContainer` token
    // resolves to a pastel pink in the light scheme, which the user explicitly didn't want
    // for a destructive confirm. Strong red + white text matches the brand identity used by
    // the delete button on conversation rows and the snackbar background.
    val cancelFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        runCatching { cancelFocus.requestFocus() }
    }
    RelayDialog(
        onDismissRequest = onDismiss,
        title = title,
        content = { Text(message) },
        confirmButton = {
            FilledTonalButton(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = 40.dp),
                // 🔴 v1.27.4 — LE LIBELLÉ SUIT LA TEINTE, il n'est plus blanc par principe.
                //
                // Ce bouton sert DEUX teintes : le rouge [BrandDanger] par défaut, et l'orange
                // [com.relay.sms.ui.theme.BrandBlocked] pour un blocage. Blanc convenait au
                // rouge (**4,96:1**) et pas à l'orange (**3,79:1**, sous le seuil AA de 4,5:1) —
                // mais forcer le noir aurait fait tomber le rouge à **4,23:1**. Un seul premier plan
                // écrit en dur ne pouvait pas être juste pour les deux : c'est le jumeau
                // asymétrique, et il était ici invisible parce que les deux appelants partagent
                // cette ligne. Voir [com.relay.sms.ui.theme.onBrandContainer].
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = confirmColor,
                    contentColor = com.relay.sms.ui.theme.onBrandContainer(confirmColor),
                ),
                shape = RoundedCornerShape(50),
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            RelayTextButton(
                text = stringResource(R.string.action_cancel),
                onClick = onDismiss,
                modifier = Modifier.focusRequester(cancelFocus),
            )
        },
    )
}

// ─────────────────────────────────────────────────────────────────────────────
//  Composer bar — three modes
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Round 62 — delayed sending: the banner above the composer while a
 * send waits out its delay window. Counts down once a second from
 * the fire instant (the ViewModel clears the state at fire time, so
 * the banner disappearing on its own is only the fallback) and
 * offers Cancel, which restores the text to the composer. Keyed on
 * the scheduled id: a second delayed send restarts the countdown
 * from its own window.
 */
@Composable
private fun DelayedSendBanner(
    delayed: ThreadViewModel.DelayedSend,
    onCancel: () -> Unit,
) {
    var remainingSeconds by remember(delayed.id) {
        mutableStateOf(
            ((delayed.fireAtMillis - System.currentTimeMillis()) / 1000L)
                .coerceAtLeast(0L).toInt(),
        )
    }
    LaunchedEffect(delayed.id) {
        while (true) {
            val remaining = ((delayed.fireAtMillis - System.currentTimeMillis()) / 1000L)
                .coerceAtLeast(0L).toInt()
            remainingSeconds = remaining
            if (remaining <= 0) break
            kotlinx.coroutines.delay(1000L)
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Icon(
            Icons.Outlined.Timer,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.thread_delayed_send_countdown, remainingSeconds),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        RelayTextButton(
            text = stringResource(R.string.action_cancel),
            onClick = onCancel,
        )
    }
}

/**
 * Round 13 — the composer's attachment actions, bundled like [ScheduleMenuActions]
 * so [ComposerBar] stays within the parameter-count limit: the + opens the
 * attachment sheet, the camera captures directly (TakePicture).
 */
private data class ComposerAttachmentActions(
    val onAttachClick: () -> Unit,
    val onCameraClick: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Suppress("LongParameterList")
@Composable
private fun ComposerBar(
    focusRequester: FocusRequester,
    voice: ThreadViewModel.VoiceState,
    playback: VoicePlaybackController.PlaybackState,
    draft: String,
    /** E2E edit/delete — the composer is editing a sent message:
     * [draft] carries the edit text, the circle is Save, and the
     * mic/attach/camera/schedule affordances step aside. */
    editMode: Boolean = false,
    isSendingVoice: Boolean,
    /** v1.26.1 (audit H7) — envoi texte/media en cours : desactive le bouton Envoyer. */
    isSending: Boolean,
    /** v1.3.4 M1 audit fix — flag pour basculer mic → send button quand des PJ sont stagées. */
    hasPendingAttachments: Boolean,
    /** E2E — this 1:1 thread encrypts: the placeholder reads "Relay
     * message", the send button shows the encrypted-send glyph, and
     * the composer buttons are blue (round 48 — green when plain). */
    isEncrypted: Boolean = false,
    onDraftChanged: (String) -> Unit,
    onSendText: () -> Unit,
    /** Round 13 — long-press the send button to schedule (see [ComposingRow]). */
    scheduleMenuActions: ScheduleMenuActions,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onTogglePreview: () -> Unit,
    onSeekPreview: (Int) -> Unit,
    onDiscardDraft: () -> Unit,
    onSendVoice: () -> Unit,
    /** Round 13 — attachment actions, bundled (see [ComposerAttachmentActions]). */
    attachmentActions: ComposerAttachmentActions,
    /** Round 13 — picker: the composer button (last-used tab icon + tap). */
    emojiPickerButton: EmojiPickerButton,
    /** Round 14 — the picker is open below the composer: the composer drops its own
     * navigation-bar padding (the panel carries it) and the text field closing the
     * panel on focus is wired through [onTextFieldFocused]. */
    pickerOpen: Boolean,
    onTextFieldFocused: () -> Unit,
    onMicPermissionDenied: () -> Unit,
    /** Pasted clipboard images stage as attachments (tablet/phone parity with desktop paste). */
    onPasteImages: (List<Uri>) -> Unit,
) {
    val haptic = LocalHapticFeedback.current

    val micPermission = rememberPermissionState(Manifest.permission.RECORD_AUDIO) { granted ->
        if (!granted) onMicPermissionDenied()
        // Note: we do NOT auto-start recording here. The user must press-and-hold again — this
        // avoids surprising them with a recording that begins the moment they tap "Allow".
    }
    val permissionGranted = micPermission.status == PermissionStatus.Granted

    // Round 20 — no `imePadding` here: it lives on the bottom-bar Column
    // in `ThreadScreen` so the keyboard lifts composer + picker as one
    // unit (on the composer alone it shoved the composer to the top of the
    // screen and pushed the panel behind the keyboard).
    Column(
        modifier = Modifier.fillMaxWidth()
            .then(if (pickerOpen) Modifier else Modifier.navigationBarsPadding()),
    ) {
        when (voice) {
            // Idle and Recording share the same row layout — switching between them must NOT
            // remove the mic button from the composition tree, otherwise its pointer-input
            // would be cancelled mid-gesture and the push-to-talk release event would be lost.
            ThreadViewModel.VoiceState.Idle,
            is ThreadViewModel.VoiceState.Recording -> ComposingRow(
                focusRequester = focusRequester,
                isRecording = voice is ThreadViewModel.VoiceState.Recording,
                elapsedMs = (voice as? ThreadViewModel.VoiceState.Recording)?.elapsedMs ?: 0L,
                amplitude = (voice as? ThreadViewModel.VoiceState.Recording)?.amplitude ?: 0,
                draft = draft,
                editMode = editMode,
                permissionGranted = permissionGranted,
                hasPendingAttachments = hasPendingAttachments,
                isSending = isSending,
                isEncrypted = isEncrypted,
                onDraftChanged = onDraftChanged,
                onSendText = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onSendText()
                },
                scheduleMenuActions = scheduleMenuActions,
                onRequestPermission = { micPermission.launchPermissionRequest() },
                onPressStart = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onStartRecording()
                },
                onReleaseStop = onStopRecording,
                onReleaseCancel = onCancelRecording,
                onCancelHintCrossed = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) },
                onAttachClick = attachmentActions.onAttachClick,
                onCameraClick = attachmentActions.onCameraClick,
                emojiButtonIconRes = emojiPickerButton.iconRes,
                onEmojiButtonClick = emojiPickerButton.onClick,
                pickerOpen = pickerOpen,
                onTextFieldFocused = onTextFieldFocused,
                onPasteImages = onPasteImages,
            )

            is ThreadViewModel.VoiceState.Reviewing -> ReviewingMode(
                durationMs = voice.durationMs,
                playback = playback,
                isSending = isSendingVoice,
                isEncrypted = isEncrypted,
                onTogglePlay = onTogglePreview,
                onSeek = onSeekPreview,
                onDiscard = onDiscardDraft,
                onSend = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onSendVoice()
                },
            )
        }
    }
}

/**
 * Idle/Recording row. Push-to-talk gesture lives on the mic button: press-down starts the
 * recording, release stops it, dragging left past [CANCEL_THRESHOLD_DP] discards instead. The
 * mic stays in the composition tree across the Idle↔Recording transition so the in-flight
 * pointer gesture is never interrupted.
 *
 * Relay UI refresh: the composer is a filled pill (`surfaceVariant`, 24dp radius, min
 * 48dp, grows to 5 lines) with Kristin's smiley leading and her camera + add-circle
 * inside trailing; the send affordance is a 48dp circle with a white paper-airplane
 * send icon, shown only when there is text (or staged attachments), and a mic glyph when the
 * composer is empty. Round 48 — the circles are the theme blue when the thread encrypts,
 * the plain green (`#3BA803`) when it does not. The mic circle is the same 48dp height as the pill, so the row
 * reads as one aligned unit. Round 4: the camera opens the camera directly
 * ([onCameraClick]), only the + opens the attachment sheet ([onAttachClick]).
 * Feedback round 6 — reverted to the 48dp pill: the 36dp version read cramped
 * and the mic did not match the pill height.
 */

/** U+FE0F — variation selector 16, trailing a base emoji (❤️). */
private const val BACKSPACE_VARIATION_SELECTOR = 0xFE0F

/** U+200D — zero-width joiner, the glue in ZWJ sequences. */
private const val BACKSPACE_ZERO_WIDTH_JOINER = 0x200D

/** U+20E3 — combining enclosing keycap (1️⃣). */
private const val BACKSPACE_KEYCAP = 0x20E3

/** Skin-tone modifiers U+1F3FB–U+1F3FF. */
private val BACKSPACE_SKIN_TONES = 0x1F3FB..0x1F3FF

/** Regional indicators U+1F1E6–U+1F1FF — flags are pairs of these. */
private val BACKSPACE_REGIONAL_INDICATORS = 0x1F1E6..0x1F1FF

/**
 * Round 15 — [text] with its last grapheme cluster removed: one VISIBLE
 * character, so a backspace tap deletes a whole emoji instead of leaving
 * half of it behind. Hand-rolled on purpose: `BreakIterator` splits ZWJ
 * sequences and skin tones on the JDK (verified: 👩‍❤️‍👨 lost only its
 * last man), and its behaviour varies by device ICU version, so the
 * cluster is walked back by hand — trailing VS16 / tone modifiers, then
 * the ZWJ chain (each component may carry its own modifiers), then a
 * flag pair or keycap base. Empty text stays empty.
 */
private fun dropLastGrapheme(text: String): String {
    if (text.isEmpty()) return text
    var start = text.offsetByCodePoints(text.length, -1)
    var codePoint = text.codePointAt(start)
    // Keycap first: U+20E3 sits after its base (and VS16), so step back
    // onto the VS16 and let the modifier loop below consume it.
    if (codePoint == BACKSPACE_KEYCAP && start > 0) {
        start = text.offsetByCodePoints(start, -1)
        codePoint = text.codePointAt(start)
    }
    // Trailing VS16 / tone modifiers belong to the char before them.
    while (codePoint == BACKSPACE_VARIATION_SELECTOR || codePoint in BACKSPACE_SKIN_TONES) {
        if (start == 0) return ""
        start = text.offsetByCodePoints(start, -1)
        codePoint = text.codePointAt(start)
    }
    // ZWJ chain: while a joiner precedes the cluster, extend back over the
    // joiner and the component before it (which may carry modifiers too).
    while (start > 0 && text.codePointBefore(start) == BACKSPACE_ZERO_WIDTH_JOINER) {
        start = text.offsetByCodePoints(start, -1)
        if (start == 0) break
        start = text.offsetByCodePoints(start, -1)
        codePoint = text.codePointAt(start)
        while (codePoint == BACKSPACE_VARIATION_SELECTOR || codePoint in BACKSPACE_SKIN_TONES) {
            if (start == 0) break
            start = text.offsetByCodePoints(start, -1)
            codePoint = text.codePointAt(start)
        }
    }
    // Regional-indicator flag pair: a lone RI takes the one before it.
    if (codePoint in BACKSPACE_REGIONAL_INDICATORS &&
        start > 0 && text.codePointBefore(start) in BACKSPACE_REGIONAL_INDICATORS
    ) {
        start = text.offsetByCodePoints(start, -1)
    }
    return text.substring(0, start)
}

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongParameterList")
@Composable
private fun ComposingRow(
    focusRequester: FocusRequester,
    isRecording: Boolean,
    elapsedMs: Long,
    amplitude: Int,
    draft: String,
    /** E2E edit/delete — see [ComposerBar]. */
    editMode: Boolean = false,
    permissionGranted: Boolean,
    /** v1.3.4 M1 — quand `true`, force l'affichage du bouton Send au lieu du mic même
     *  si `draft.isBlank()` (l'user a juste empilé des PJ et veut les envoyer sans texte). */
    hasPendingAttachments: Boolean,
    /** v1.26.1 (audit H7) — envoi en cours : le bouton Envoyer est désactivé le temps du vol. */
    isSending: Boolean,
    /** E2E — this 1:1 thread encrypts: the placeholder reads "Relay
     * message", the send button shows the encrypted-send glyph, and
     * the composer buttons are blue (round 48 — green when plain). */
    isEncrypted: Boolean = false,
    onDraftChanged: (String) -> Unit,
    onSendText: () -> Unit,
    /** Round 13 — long-press the send button to schedule (see below). */
    scheduleMenuActions: ScheduleMenuActions,
    onRequestPermission: () -> Unit,
    onPressStart: () -> Unit,
    onReleaseStop: () -> Unit,
    onReleaseCancel: () -> Unit,
    onCancelHintCrossed: () -> Unit,
    onAttachClick: () -> Unit,
    /** Round 4 — camera icon: direct capture (TakePicture), not the sheet. */
    onCameraClick: () -> Unit,
    /** Round 13 — picker: the composer icon shows the last-used tab. */
    emojiButtonIconRes: Int,
    /** Round 13 — picker: tapping the composer icon opens the panel. */
    onEmojiButtonClick: () -> Unit,
    /** Round 15 — the picker is open below the composer: tapping the composer
     * icon closes it AND focuses the text field, so the keyboard pops up and
     * the user can type or delete straight away. */
    pickerOpen: Boolean,
    /** Round 14 — the text field gained focus (keyboard coming up): the caller
     * closes the picker so the two never stack. */
    onTextFieldFocused: () -> Unit,
    onPasteImages: (List<Uri>) -> Unit,
) {
    // v1.3.4 M1 — afficher le Mic seulement si pas de PJ stagées ; sinon l'utilisateur
    // doit pouvoir envoyer les PJ via le bouton Send même sans texte.
    // E2E edit/delete — no mic while editing, even on a blank
    // edit text: the circle stays Save (disabled by the blank
    // guard in the ViewModel's save).
    val showMic = !editMode && (isRecording || (draft.isBlank() && !hasPendingAttachments))
    // Round 13 — long-press schedule menu on the send button. Opens only when
    // there is something to schedule (draft non-blank or attachments pending —
    // the same gate as the header's Schedule action); a tap still sends immediately.
    val canSchedule = !editMode && (draft.isNotBlank() || hasPendingAttachments)
    var scheduleMenuOpen by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current

    // Round 13 — the leading icon shows the last-used picker tab (smile, GIF or
    // sticker) and opens the picker panel to that tab. It used to put the focus on
    // the field and open the keyboard (the system keyboard's own emoji key); the
    // panel replaces that now.
    val composerFocus = focusRequester

    // Live cancel hint: true once the finger has dragged past the cancel threshold while pressing.
    var cancelHinted by remember { mutableStateOf(false) }
    // Reset the hint when leaving Recording (release/cancel finished).
    LaunchedEffect(isRecording) { if (!isRecording) cancelHinted = false }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (isRecording) {
                    RecordingStrip(
                        elapsedMs = elapsedMs,
                        amplitude = amplitude,
                        cancelHinted = cancelHinted,
                    )
                } else {
                    // Le texte saisi suit la taille du texte des messages, comme les bulles.
                    MessageTextSize {
                        RelayTextField(
                            value = draft,
                            onValueChange = onDraftChanged,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .onFocusChanged { if (it.hasFocus) onTextFieldFocused() },
                            // E2E — an encrypted 1:1 thread reads "Relay
                            // message"; every other thread reads "Message".
                            placeholder = stringResource(
                                if (isEncrypted) {
                                    R.string.thread_compose_placeholder_encrypted
                                } else {
                                    R.string.thread_compose_placeholder
                                },
                            ),
                            maxLines = 5,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                imeAction = ImeAction.Default,
                            ),
                            cornerRadius = 24.dp,
                            // Feedback round 7 — vertical padding 8dp -> 6dp:
                            // the decoration row is 36dp tall (the in-field
                            // icon boxes), so at 8dp the pill rendered 52dp
                            // while the 48dp mic/send circles bottom-aligned
                            // against it sat 2dp low. At 6dp the pill is
                            // genuinely 48dp (6+36+6) and the circles centre
                            // on it. The icon boxes stay 36dp — the icons
                            // themselves must not get any smaller.
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            textStyle = MaterialTheme.typography.bodyLarge,
                            // Feedback round 5 — the requester belongs on the inner
                            // text field, not on the outer modifier: attached to the
                            // outer Box it pointed at a non-focusable node, so
                            // `composerFocus.requestFocus()` (smiley tap) was a silent
                            // no-op — no focus, no keyboard, no cursor.
                            focusRequester = composerFocus,
                            onPasteImages = onPasteImages,
                            leadingIcon = {
                                // Round 13 — opens the emoji/GIF/sticker picker panel
                                // to the last-used tab. Round 15 — when the panel is
                                // open, the same tap closes it AND focuses the text
                                // field, so the keyboard pops up and the user can
                                // type or delete straight away. (Opening the panel
                                // never focuses — the keyboard stays hidden there.)
                                ComposerIconButton(
                                    painter = painterResource(emojiButtonIconRes),
                                    contentDescription = stringResource(R.string.thread_compose_emoji),
                                    onClick = {
                                        onEmojiButtonClick()
                                        if (pickerOpen) {
                                            runCatching { composerFocus.requestFocus() }
                                        }
                                    },
                                )
                            },
                            trailingIcon = {
                                // Dans l'ordre des captures de Kristin : caméra puis +.
                                // La caméra ouvre l'appareil photo directement (capture
                                // TakePicture) ; seul le + ouvre la feuille de pièces jointes.
                                // Round 4 — la caméra s'efface dès qu'on tape : elle glisse
                                // vers la droite en fondu, et le champ gagne la place libérée.
                                // Piloté par `showMic`, le même état qui fait muter mic ->
                                // envoyer, pour que les deux restent synchronisés. Le
                                // `shrink/expandHorizontally` referme le créneau lui-même :
                                // sans lui, le champ ne se ré-élargirait qu'une fois
                                // l'animation terminée, en laissant un trou entre-temps.
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    AnimatedVisibility(
                                        visible = showMic,
                                        enter = slideInHorizontally(RelayMotion.fastSpatial()) { it } +
                                            fadeIn(RelayMotion.fastEffects()) +
                                            expandHorizontally(
                                                RelayMotion.fastSpatial(),
                                                expandFrom = Alignment.End,
                                            ),
                                        exit = slideOutHorizontally(RelayMotion.fastSpatial()) { it } +
                                            fadeOut(RelayMotion.fastEffects()) +
                                            shrinkHorizontally(
                                                RelayMotion.fastSpatial(),
                                                shrinkTowards = Alignment.End,
                                            ),
                                    ) {
                                        ComposerIconButton(
                                            painter = painterResource(R.drawable.ic_camera_outline),
                                            contentDescription = stringResource(R.string.attach_photo),
                                            onClick = onCameraClick,
                                        )
                                    }
                                    // Round 15 — while the picker drawer is open,
                                    // the + becomes a backspace key: tapping it
                                    // deletes the last character of the draft (a
                                    // whole emoji), so a changed mind doesn't mean
                                    // swapping back to the keyboard and back to
                                    // the drawer. The + returns when it closes.
                                    if (pickerOpen) {
                                        ComposerIconButton(
                                            painter = painterResource(R.drawable.ic_backspace),
                                            contentDescription = stringResource(R.string.action_backspace),
                                            onClick = { onDraftChanged(dropLastGrapheme(draft)) },
                                        )
                                    } else if (!editMode) {
                                        // E2E edit/delete — no attach
                                        // while editing (camera hides
                                        // with the mic above).
                                        ComposerIconButton(
                                            painter = painterResource(R.drawable.ic_add_circle_outline),
                                            contentDescription = stringResource(R.string.action_attach),
                                            onClick = onAttachClick,
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }
            if (showMic) {
                MicButton(
                    isRecording = isRecording,
                    cancelHinted = cancelHinted,
                    permissionGranted = permissionGranted,
                    isEncrypted = isEncrypted,
                    onRequestPermission = onRequestPermission,
                    onPressStart = onPressStart,
                    onReleaseStop = onReleaseStop,
                    onReleaseCancel = onReleaseCancel,
                    onCancelHintChanged = { hinted ->
                        if (hinted && !cancelHinted) onCancelHintCrossed()
                        cancelHinted = hinted
                    },
                )
            } else {
                // Round 13 — long-press the send button to schedule. The menu is
                // anchored to this Box so it floats near the button; a tap still
                // sends immediately. It only opens when there is something to
                // schedule (draft or attachments) — otherwise a long-press does
                // nothing. v1.26.1 (audit H7) — désactivé pendant l'envoi, comme
                // le bouton vocal l'est déjà.
                Box {
                    SendCircleButton(
                        // E2E edit/delete — Save disables on a
                        // blank edit text (an edit cannot empty
                        // the message; delete is the way).
                        enabled = !isSending && (!editMode || draft.isNotBlank()),
                        isEncrypted = isEncrypted,
                        saveMode = editMode,
                        onClick = onSendText,
                        onLongClick = if (canSchedule) {
                            {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                scheduleMenuOpen = true
                            }
                        } else {
                            null
                        },
                    )
                    SchedulePresetMenu(
                        expanded = scheduleMenuOpen,
                        onDismissRequest = { scheduleMenuOpen = false },
                        onPresetSelected = { epoch ->
                            scheduleMenuOpen = false
                            scheduleMenuActions.onPresetSelected(epoch)
                        },
                        onPickDateTime = {
                            scheduleMenuOpen = false
                            scheduleMenuActions.onPickDateTime()
                        },
                        onScheduleWithRepeat = {
                            scheduleMenuOpen = false
                            scheduleMenuActions.onScheduleWithRepeat()
                        },
                    )
                }
            }
        }
    }
}

/**
 * Small round hit area (36dp) for a glyph living inside the composer pill — Kristin's
 * smiley leading, camera and + trailing. The glyph itself is 24dp in the secondary
 * colour (round 4 — 22dp still read small next to the 48dp mic/send tile); the vector
 * drawables are Kristin's own icons, tinted here from the theme.
 *
 * Feedback round 7 — the boxes stay 36dp (the icons must not get any smaller): the
 * pill is brought to 48dp by trimming the field's vertical content padding instead
 * (8dp -> 6dp at the call site: 6+36+6 = 48), so the 48dp mic/send circles centre
 * on it. The camera glyph itself was also re-centred in its vector (its artwork
 * sat 1.5dp high — see `ic_camera_outline.xml`).
 */
@Composable
private fun ComposerIconButton(
    painter: Painter,
    contentDescription: String?,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            tint = cs.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
    }
}

/**
 * Relay UI refresh — send affordance: a 48dp circle with a white paper-airplane
 * send icon, the same height as the composer pill. It slides up with a spring each
 * time it appears and scales to 0.90 while pressed; the haptic tick is fired by the
 * caller's [onClick] (see [ComposerBar]).
 *
 * Round 48 — the circle is the theme blue when this thread encrypts, the plain
 * green (`#3BA803`) when it does not ([resolveComposerButtonColors], the same
 * signal as the outgoing bubbles). The glyph switch (lock vs plain plane) is
 * unchanged; only the colour moves. The long-press schedule entry rides this
 * same button, so it inherits the colour — there is no separate schedule
 * button in the composer.
 *
 * Round 13 — [onLongClick] opens the schedule menu (long-press to schedule); it is
 * null when there is nothing to schedule, so a long-press then does nothing. The
 * press-scale animation and the tap path are unchanged: [combinedClickable] reads
 * the same [interactionSource] the scale does.
 */
@Composable
private fun SendCircleButton(
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    /**
     * E2E — the thread encrypts: the send glyph gains its lock
     * (Kristin's send-encrypted vector, 21×24dp to keep its 20:23
     * ratio against the plain 24dp paper plane).
     */
    isEncrypted: Boolean = false,
    /** E2E edit/delete — the circle is Save: check glyph, Save label. */
    saveMode: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.90f else 1f,
        animationSpec = RelayMotion.fastSpatial(),
        label = "sendPressScale",
    )
    // The button (re)enters composition when the composer gains text: animate the
    // slide-up once per appearance, from 4dp below at 0.9 alpha.
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val slideOffset by animateDpAsState(
        targetValue = if (entered) 0.dp else 4.dp,
        animationSpec = RelayMotion.fastSpatial(),
        label = "sendSlideUp",
    )
    val slideAlpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0.9f,
        animationSpec = RelayMotion.fastEffects(),
        label = "sendSlideAlpha",
    )
    // Round 48 — blue when this thread encrypts, the plain green
    // when it does not (the same signal as the outgoing bubbles).
    // Resolved here, at the leaf, so the colour follows the same
    // `isEncrypted` recomposition as the placeholder and the glyph.
    val buttonColors = resolveComposerButtonColors(
        encrypted = isEncrypted,
        defaultBlue = brandBlue(),
        defaultBluePressed = brandBluePressed(),
        onDefaultBlue = onBrandBlue(),
    )
    Box(
        modifier = Modifier
            .size(48.dp)
            .offset(y = slideOffset)
            .alpha(slideAlpha)
            .alpha(if (enabled) 1f else 0.38f)
            .scale(pressScale)
            .clip(CircleShape)
            .background(if (pressed) buttonColors.pressedBackground else buttonColors.background)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClickLabel = stringResource(
                    if (saveMode) R.string.action_save else R.string.action_send,
                ),
                onLongClickLabel = if (onLongClick != null) {
                    stringResource(R.string.thread_schedule_action)
                } else {
                    null
                },
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .semantics { role = Role.Button },
        contentAlignment = Alignment.Center,
    ) {
        // E2E edit/delete — Save wears the check glyph.
        if (saveMode) {
            Icon(
                painter = painterResource(R.drawable.ic_checkmark),
                contentDescription = stringResource(R.string.action_save),
                tint = buttonColors.content,
                modifier = Modifier.size(24.dp),
            )
        } else if (isEncrypted) {
            // E2E — an encrypted thread sends with the lock glyph.
            Icon(
                painter = painterResource(R.drawable.ic_send_encrypted),
                contentDescription = stringResource(R.string.action_send),
                tint = buttonColors.content,
                modifier = Modifier.size(width = 21.dp, height = 24.dp),
            )
        } else {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.Send,
                contentDescription = stringResource(R.string.action_send),
                tint = buttonColors.content,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/** Live recording strip: pulse, timer, waveform, and a slide-to-cancel hint. */
@Composable
private fun RecordingStrip(
    elapsedMs: Long,
    amplitude: Int,
    cancelHinted: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val danger = BrandDanger

    val infinite = rememberInfiniteTransition(label = "rec-pulse")
    val pulse by infinite.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "rec-pulse-alpha",
    )

    val history = remember { mutableStateListOf<Int>() }
    LaunchedEffect(elapsedMs, amplitude) {
        history.add(amplitude)
        if (history.size > WAVE_BARS) history.removeAt(0)
    }

    // v1.2.4 audit U15: animate the cancel-hint background so the swipe-towards-cancel
    // gesture has a continuous color cue instead of the previous abrupt flip.
    val cancelBg by androidx.compose.animation.animateColorAsState(
        targetValue = if (cancelHinted) danger.copy(alpha = 0.12f) else cs.surfaceVariant,
        animationSpec = RelayMotion.fastEffects(),
        label = "rec-cancel-bg",
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cancelBg)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(danger.copy(alpha = pulse)),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = formatDuration(elapsedMs),
                style = MaterialTheme.typography.labelLarge,
                color = cs.onSurface,
            )
            Spacer(Modifier.width(12.dp))
            if (cancelHinted) {
                Text(
                    text = stringResource(R.string.voice_action_cancel),
                    style = MaterialTheme.typography.labelMedium,
                    color = danger,
                    modifier = Modifier.weight(1f),
                )
            } else {
                WaveformLive(
                    history = history,
                    color = cs.primary,
                    modifier = Modifier.weight(1f).height(28.dp),
                )
            }
        }
    }
}

/**
 * Push-to-talk mic button. Driven by a single pointer gesture:
 *
 *  - DOWN  → [onPressStart] (or [onRequestPermission] if RECORD_AUDIO isn't granted yet)
 *  - DRAG  → emits [onCancelHintChanged] when the finger crosses the cancel threshold
 *  - UP    → [onReleaseCancel] if the user was in the cancel zone, [onReleaseStop] otherwise
 *
 * The button visually grows + reddens while recording so the user can see the active state.
 */
@Composable
private fun MicButton(
    isRecording: Boolean,
    cancelHinted: Boolean,
    permissionGranted: Boolean,
    /**
     * Round 48 — this 1:1 thread encrypts: the idle mic circle is
     * the theme blue; in a plain thread it is the plain green
     * (`#3BA803`), like the send circle. Recording/cancel stay red.
     */
    isEncrypted: Boolean = false,
    onRequestPermission: () -> Unit,
    onPressStart: () -> Unit,
    onReleaseStop: () -> Unit,
    onReleaseCancel: () -> Unit,
    onCancelHintChanged: (Boolean) -> Unit,
) {
    val density = LocalDensity.current
    val cancelThresholdPx = with(density) { CANCEL_THRESHOLD_DP.toPx() }
    val danger = BrandDanger

    // Round 20 — the idle tile is [brandBlue] (fixed brand blue, or the
    // wallpaper `primary` when dynamic colours are on) with [onBrandBlue]
    // content; the recording/cancel states stay the danger red with white.
    // Round 48 — in a plain thread the idle tile is the plain green
    // instead (the same signal as the send circle and the outgoing
    // bubbles); recording/cancel are untouched.
    val buttonColors = resolveComposerButtonColors(
        encrypted = isEncrypted,
        defaultBlue = brandBlue(),
        defaultBluePressed = brandBluePressed(),
        onDefaultBlue = onBrandBlue(),
    )
    val containerColor = when {
        cancelHinted -> danger
        isRecording -> danger
        else -> buttonColors.background
    }
    val contentColor = if (cancelHinted || isRecording) Color.White else buttonColors.content

    val pushToTalk = Modifier.pointerInput(permissionGranted) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!permissionGranted) {
                onRequestPermission()
                down.consume()
                return@awaitEachGesture
            }
            onPressStart()
            down.consume()
            var inCancelZone = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull() ?: continue
                if (!change.pressed) {
                    if (inCancelZone) onReleaseCancel() else onReleaseStop()
                    return@awaitEachGesture
                }
                val dragX = change.position.x - down.position.x
                val newInCancelZone = dragX < -cancelThresholdPx
                if (newInCancelZone != inCancelZone) {
                    inCancelZone = newInCancelZone
                    onCancelHintChanged(inCancelZone)
                }
                change.consume()
            }
            @Suppress("UNREACHABLE_CODE") Unit
        }
    }

    // Relay UI refresh: a 48dp circle with Kristin's white mic — the same height
    // as the composer pill, matching the send circle (round 48 — blue when this
    // thread encrypts, the plain green when it does not). While recording it
    // grows to 56dp and turns red, as before.
    // Phase 8 — TalkBack : le geste press-and-hold (`pointerInput`) n'expose aucune
    // action d'accessibilité — un utilisateur TalkBack entendait « Enregistrer un
    // message vocal » sans pouvoir le déclencher. La sémantique ci-dessous donne au
    // bouton un rôle + une description + un `onClick` (tap = démarrer / arrêter,
    // l'équivalent accessibilité du maintien) ; l'activation tactile ne change pas.
    val micDescription = stringResource(
        if (isRecording) R.string.voice_action_stop else R.string.voice_action_record,
    )
    Box(
        modifier = Modifier
            .size(if (isRecording) 56.dp else 48.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = micDescription
                role = Role.Button
                onClick {
                    if (!permissionGranted) {
                        onRequestPermission()
                    } else if (isRecording) {
                        onReleaseStop()
                    } else {
                        onPressStart()
                    }
                    true
                }
            }
            .then(pushToTalk),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(if (isRecording) 56.dp else 48.dp)
                .clip(CircleShape)
                .background(containerColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_mic_outline),
                contentDescription = null,
                tint = contentColor,
                // Round 4 — 24dp in both states (was 20dp idle): the mic glyph now
                // matches the other composer icons and the send arrow at 24dp, so
                // the whole row reads at one visual weight. The tile stays 48dp.
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

private val CANCEL_THRESHOLD_DP = 96.dp

/** Preview strip: play/pause, scrubber + duration, discard + send. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReviewingMode(
    durationMs: Long,
    playback: VoicePlaybackController.PlaybackState,
    isSending: Boolean,
    /**
     * Round 48 — this 1:1 thread encrypts: the send tile is the
     * theme blue; in a plain thread it is the plain green
     * (`#3BA803`), like the composer send circle — the clip goes
     * out plain there too.
     */
    isEncrypted: Boolean = false,
    onTogglePlay: () -> Unit,
    onSeek: (Int) -> Unit,
    onDiscard: () -> Unit,
    onSend: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    // Trust the controller's duration when available (the encoded clip's actual duration may
    // differ slightly from the wall-clock recording time we captured in the ViewModel).
    val totalMs = playback.durationMs.takeIf { it > 0 } ?: durationMs.toInt()
    val positionMs = playback.positionMs.coerceAtMost(totalMs)
    val sliderValue by remember(positionMs, totalMs) {
        derivedStateOf { if (totalMs <= 0) 0f else positionMs.toFloat() / totalMs }
    }
    // Round 13 — the play disc and the filled progress share the bright
    // `onSurface` tone (white in dark mode, black in light mode), matching the
    // reference screenshot; the unfilled track is the muted
    // `secondaryContainer` (#3D4758 in dark mode, as measured in the shot).
    val controlColor = cs.onSurface
    // Round 13 — tap/drag-to-seek on the thumbless bar: the same gesture shape
    // as the voice bubbles' waveform (`awaitEachGesture` + `awaitFirstDown`,
    // then a drag loop until the finger lifts).
    val canSeek = !isSending && totalMs > 0
    val seekGesture = Modifier.pointerInput(canSeek, totalMs) {
        if (!canSeek) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            onSeek(((down.position.x / size.width).coerceIn(0f, 1f) * totalMs).toInt())
            down.consume()
            var dragging = true
            while (dragging) {
                val event = awaitPointerEvent()
                val move = event.changes.firstOrNull()
                if (move == null || !move.pressed) {
                    dragging = false
                } else {
                    onSeek(((move.position.x / size.width).coerceIn(0f, 1f) * totalMs).toInt())
                    move.consume()
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Round 13 — bright X (was the muted `onSurfaceVariant`).
        IconButton(onClick = onDiscard, enabled = !isSending) {
            Icon(
                Icons.Outlined.Close,
                contentDescription = stringResource(R.string.voice_action_discard),
                tint = cs.onSurface,
            )
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(cs.surfaceVariant)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Round 13 — Kristin's voice-message play disc (`ic_play_circle`),
            // the same disc the sent voice bubbles use, sized to the reference
            // screenshot: the disc is about two thirds of the 48dp pill height
            // (~32dp, the same proportion as in the voice bubbles), so it sits
            // with breathing room instead of flush. 48dp touch target, 32dp
            // visible disc in both states so the button never grows when
            // playback starts. Playing uses the AudioMessageBubble treatment: a
            // solid disc carrying two pause bars in the pill colour.
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(enabled = !isSending, onClick = onTogglePlay)
                    .semantics { role = Role.Button },
                contentAlignment = Alignment.Center,
            ) {
                if (playback.isPlaying) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(controlColor),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Pause,
                            contentDescription = stringResource(R.string.voice_action_pause),
                            tint = cs.surfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_play_circle),
                        contentDescription = stringResource(R.string.voice_action_play),
                        tint = controlColor,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            // Round 13 — thumbless progress bar: a fully-rounded track, bright
            // filled portion + muted `secondaryContainer` remainder. The track
            // clips the filled portion, so the filled/unfilled boundary stays a
            // clean vertical line and the outer ends stay rounded. Tap/drag
            // seeks (same gesture as the voice bubbles' waveform).
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(12.dp)
                    .clip(RoundedCornerShape(50))
                    .background(cs.secondaryContainer)
                    .then(seekGesture)
                    .semantics {
                        progressBarRangeInfo = ProgressBarRangeInfo(
                            sliderValue.coerceIn(0f, 1f),
                            0f..1f,
                        )
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(sliderValue.coerceIn(0f, 1f))
                        .height(12.dp)
                        .background(controlColor),
                )
            }
            Spacer(Modifier.width(12.dp))
            // Round 18 — the timer matches the bubble timestamps: the same
            // 12sp [RelayText.BubbleMeta] in the same muted tone, fixed
            // against the message-text scale and the system font scale
            // (see [BubbleTimestamp]). It was `labelLarge` (14sp) in
            // bright `onSurface`, which read bigger and bolder than any
            // other timestamp in the thread.
            FixedTypeSize {
                Text(
                    text = formatDuration(
                        if (positionMs > 0) positionMs.toLong() else totalMs.toLong(),
                    ),
                    style = RelayText.BubbleMeta,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        if (isSending) {
            Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
            }
        } else {
            // Round 18 — fixed brand blue, like the composer send button
            // ([SendCircleButton]): `cs.primary` is the LIGHTENED `#7AA0F5`
            // in the dark scheme, so the tile rendered pale blue with a
            // dark-navy arrow instead of the brand blue with a white arrow
            // Kristin asked for. Round 20 — [brandBlue] / [onBrandBlue] keep
            // that fixed pair when dynamic colours are off, and follow the
            // wallpaper pair when they are on. Round 48 — in a plain
            // thread the tile is the plain green instead, like the
            // composer send circle.
            val buttonColors = resolveComposerButtonColors(
                encrypted = isEncrypted,
                defaultBlue = brandBlue(),
                defaultBluePressed = brandBluePressed(),
                onDefaultBlue = onBrandBlue(),
            )
            FilledIconButton(
                onClick = onSend,
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = buttonColors.background,
                    contentColor = buttonColors.content,
                ),
            ) {
                Icon(
                    Icons.AutoMirrored.Outlined.Send,
                    contentDescription = stringResource(R.string.voice_action_send),
                )
            }
        }
    }
}

/**
 * Live waveform: draws [WAVE_BARS] vertical bars whose heights are derived from the rolling
 * amplitude history. Older samples scroll out on the left, newest on the right.
 */
@Composable
private fun WaveformLive(
    history: List<Int>,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (history.isEmpty()) return@Canvas
        drawBars(history, color)
    }
}

private fun DrawScope.drawBars(history: List<Int>, color: Color) {
    val n = WAVE_BARS
    val gap = 2f
    val barWidth = (size.width - gap * (n - 1)) / n
    val maxAmp = 32_767f
    // Pad the front so brand-new recordings start aligned to the right.
    val padding = (n - history.size).coerceAtLeast(0)
    for (i in 0 until n) {
        val sample = if (i < padding) 0 else history[i - padding]
        val norm = (sample.toFloat() / maxAmp).coerceIn(0f, 1f)
        val h = max(4f, norm * size.height)
        val x = i * (barWidth + gap)
        val top = (size.height - h) / 2f
        drawRoundRect(
            color = color,
            topLeft = Offset(x, top),
            size = Size(barWidth, h),
            cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
        )
    }
}

/** Formats a duration in ms as `m:ss`. */
private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

private const val WAVE_BARS: Int = 28

// ============================================================================================
//  Thread layout helpers — burst grouping + date dividers
// ============================================================================================

/** Max gap (ms) between two messages of the same sender to count as one burst. */
private const val BURST_GAP_MS: Long = 60_000L

/** Delay before retrying the thread search focus request (see `ThreadScreen`). */
private const val THREAD_SEARCH_FOCUS_RETRY_MS: Long = 100L

/**
 * Feedback round 8 — idle delay before the floating sticky date pill slides
 * away after scrolling stops: the pill floats only while the list is
 * scrolling, then hides a split second after the last scroll movement, so
 * it never sits on the thread while the user is reading.
 */
private const val STICKY_DATE_HIDE_DELAY_MS: Long = 1_000L

/**
 * Feedback round 5 — auto-load older messages when the first visible message
 * is within this many items of the top of the loaded window. 5 gives a
 * 200 ms Room load time to land before the user reaches the top, without
 * firing loads the user never scrolls near.
 */
private const val AUTO_LOAD_TOP_THRESHOLD: Int = 5

/** How long a genuine older-page load runs before its pill shows. */
private const val LOADING_OLDER_PILL_DELAY_MS: Long = 250L

/**
 * Settle time after the first window lands before media
 * placement animation arms (stack joins). Entry placement is
 * instant; without this the async window load springs visible
 * stickers/photos up into place (Kristin 2026-12-26).
 */
private const val MEDIA_PLACEMENT_ARM_DELAY_MS: Long = 800L

/**
 * Phase 1 of a stack expansion: the scroll that slides the
 * top photo under the header, before the members spill out
 * below it (Kristin 2026-12-03 — both at once flashed).
 */
private const val EXPAND_PHASE_ONE_MS: Long = 450L

/**
 * Frames the expansion anchor stays alive after the spill
 * settles, absorbing the reveal modifiers dropping
 * (Kristin 2026-12-07 group jump-up).
 */
private const val EXPAND_SETTLE_FRAMES: Int = 3

/** True when [a] and [b] fall on the same calendar day. */
private fun sameDay(a: Long, b: Long): Boolean {
    val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
    val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
    return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) &&
        ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
}

/**
 * Round 54 — day-separator labels, one per message (`null` = no separator):
 * the label for a day is attached to the FIRST message of that day (the
 * oldest message whose calendar day differs from its predecessor's), and the
 * label text is computed from THAT message's own date — never the previous
 * message's, which would have labelled a morning message "Yesterday".
 *
 * Pure Kotlin (no Android APIs beyond [java.util.Calendar], which the plain
 * JVM provides): the label text itself comes from [labelFor] so the
 * function stays testable on the plain JVM — [com.relay.sms.ui.util.ChatFormatters]
 * cannot be constructed there (its init touches `android.text.format.DateFormat`).
 * See [ThreadDaySeparatorTest]: 7:17 PM day N, 6:33 AM day N+1 → a separator
 * on the 6:33 AM message, labelled from its own date.
 *
 * The placement of the pill relative to its bubble is NOT covered here — it
 * is a layout property of [ThreadMessageItem] (round 54: its roots must sit
 * in a [Column], see there), which no plain-JVM test can observe.
 */
internal fun computeDaySeparatorLabels(
    messages: List<Message>,
    hiddenIds: Set<Long> = emptySet(),
    labelFor: (timestampMillis: Long) -> String,
): List<String?> {
    var prevVisible: Message? = null
    return messages.map { msg ->
        if (msg.id in hiddenIds) {
            null
        } else {
            val label = if (prevVisible == null ||
                !sameDay(prevVisible.date, msg.date)
            ) {
                labelFor(msg.date)
            } else {
                null
            }
            prevVisible = msg
            label
        }
    }
}

/**
 * Feedback round 4 — one timestamp per same-sender run, on its LAST message.
 *
 * The time shows on message M when M is the last message of its same-sender
 * run: the next message in the thread is from a different sender, or M is the
 * last message in the thread. A run of length 1 (senders alternating) shows the
 * time on every message.
 *
 * A run breaks on direction change, sender change, day change, AND a wait
 * longer than [BURST_GAP_MS] — the same join rule as the shape burst
 * ([computeBurstPosition]) and the sender-run start ([isFirstOfSenderRun]):
 * `M` ends its run exactly when `next` starts a new one, so this is the
 * one-line form `next == null || isFirstOfSenderRun(msg, next)`. The
 * round-4 "waits do NOT split a run" decision is gone for timestamps:
 * Kristin's evening of outgoing messages 8 hours apart showed a time
 * only on the last one, because the whole evening was one run under
 * the old rule. A burst typed inside a minute still shows one
 * timestamp, on its last message — the gap split only bites past 60s.
 *
 * Sender here is the direction ([Message.isOutgoing]) AND the canonical
 * address: in a 1:1 thread direction IS the sender, so the address clause
 * changes nothing there. In a group thread, consecutive incoming messages
 * from two different people end each other's run (round 73: Kristin
 * reported incoming group messages showing no timestamp at all — the
 * direction-only rule merged the whole incoming stretch into one run),
 * so each sender's last bubble carries its time — the same run rule the
 * group avatar ([isLastOfGroupSenderRun]) uses. The same number in +1 /
 * no-+1 form is one sender ([String.canonicalPhone]). The bubble shape
 * ([computeBurstPosition]) deliberately stays direction-based, and the
 * avatar rule ([isLastOfGroupSenderRun]) deliberately has NO gap split.
 */
internal fun isLastOfSenderRun(
    msg: com.relay.sms.domain.model.Message,
    next: com.relay.sms.domain.model.Message?,
): Boolean = next == null || isFirstOfSenderRun(msg, next)

/**
 * Round 73 — is this message the LAST bubble of its sender's run
 * in a group (for the sender avatar)? The avatar marks the run's
 * end: it shows when the next message is from a different sender
 * (canonical address — the same number in +1 / no-+1 form is one
 * sender, as in [isFirstOfSenderRun]), or this is the last message
 * in the thread. Unlike [isFirstOfSenderRun] there is no burst-gap
 * or day split — a gap alone never inserts another sender's bubble,
 * so the earlier bubble is still mid-run. A direction change DOES
 * end the run, as in [isLastOfSenderRun]: an own reply is not the
 * same sender, whatever address its row carries — an imported
 * outgoing group MMS stores the first TO recipient as its address,
 * so when that recipient is the sender above, the address alone
 * reads as one run and her last bubble lost its avatar.
 */
internal fun isLastOfGroupSenderRun(
    msg: com.relay.sms.domain.model.Message,
    next: com.relay.sms.domain.model.Message?,
): Boolean = next == null ||
    next.isOutgoing != msg.isOutgoing ||
    next.address.canonicalPhone() != msg.address.canonicalPhone()

/**
 * Feedback round 4 — the delivery status ("Sent" / "Delivered" / …) is shown
 * independently of the timestamp rule: it belongs on the last outgoing message
 * of a run, so a delivered message can say "Delivered" even when its timestamp
 * is suppressed. (Before, the status label only rendered where the timestamp
 * did, so a burst hid every "Delivered" except on the timestamped message —
 * and the timestamped message is usually the newest, whose delivery report
 * hasn't landed yet, so the thread showed "Sent" and never "Delivered".)
 */
internal fun isLastOutgoingOfRun(
    msg: com.relay.sms.domain.model.Message,
    next: com.relay.sms.domain.model.Message?,
): Boolean = msg.isOutgoing && (next == null || !next.isOutgoing)

/**
 * The `animateScrollToItem` offset that lands a stack leader's
 * top just under the header in the REVERSED thread list.
 * Offsets measure from the padded start edge (the screen
 * bottom, inset by [bottomContentPaddingPx] — the composer
 * reserve): at offset 0 the item's bottom sits that padding
 * above the viewport bottom. Wanting the item's top at
 * [topBarHeightPx] from the viewport top puts its bottom
 * `viewportHeightPx - topBarHeightPx - leaderSizePx` above
 * the bottom, hence the offset below. Omitting the padding
 * term landed the photo behind the header by the composer
 * reserve (Kristin 2026-12-03).
 */
internal fun expansionScrollOffsetPx(
    topBarHeightPx: Int,
    bottomContentPaddingPx: Int,
    leaderSizePx: Int,
    viewportHeightPx: Int,
): Int = bottomContentPaddingPx + topBarHeightPx + leaderSizePx -
    viewportHeightPx

/**
 * Decides where a message sits inside its burst (a run of consecutive messages from the same
 * sender, within [BURST_GAP_MS] of one another, not crossing a calendar day).
 *
 *  - Solo: stands alone
 *  - First: joined by the next message
 *  - Middle: joined on both sides
 *  - Last: joined by the previous message only
 *
 * The bubble shape function in [MessageBubble] keys off this so a series of bubbles flattens
 * into a single stack visually.
 */
private fun computeBurstPosition(
    prev: com.relay.sms.domain.model.Message?,
    current: com.relay.sms.domain.model.Message,
    next: com.relay.sms.domain.model.Message?,
): BurstPosition {
    val joinsBefore = prev != null &&
        prev.isOutgoing == current.isOutgoing &&
        sameDay(prev.date, current.date) &&
        current.date - prev.date <= BURST_GAP_MS
    val joinsAfter = next != null &&
        next.isOutgoing == current.isOutgoing &&
        sameDay(current.date, next.date) &&
        next.date - current.date <= BURST_GAP_MS
    return when {
        !joinsBefore && !joinsAfter -> BurstPosition.Solo
        !joinsBefore && joinsAfter -> BurstPosition.First
        joinsBefore && joinsAfter -> BurstPosition.Middle
        else -> BurstPosition.Last
    }
}

/**
 * Round 61 — does this message start a new SENDER run (for the group sender
 * label only)? [computeBurstPosition] groups by direction, so consecutive
 * incoming messages from two different people are one burst and only its
 * first bubble gets a label — on a receiving phone the thread then reads as
 * if one person wrote everything (round-60 device test: "Right" looked like
 * Kristin's, "Yay!" had no name). A message starts a sender run when the
 * previous message is from a different sender (canonical address — the same
 * number in +1 / no-+1 form is one sender), a different direction, another
 * day, or outside [BURST_GAP_MS]: the same join rule as the shape burst,
 * plus the address. Outgoing messages all carry the same (own) address, so
 * the user's own runs behave exactly as before. This gates the LABEL only —
 * and the timestamp rule ([isLastOfSenderRun]) is this same join rule in
 * forward form (`next == null || isFirstOfSenderRun(msg, next)`), so a
 * label start and a timestamp end agree. The bubble shape
 * ([computeBurstPosition]) deliberately stays direction-based, and the
 * group avatar rule ([isLastOfGroupSenderRun]) deliberately has no gap
 * or day split.
 */
internal fun isFirstOfSenderRun(
    prev: com.relay.sms.domain.model.Message?,
    current: com.relay.sms.domain.model.Message,
): Boolean {
    if (prev == null) return true
    return prev.address.canonicalPhone() != current.address.canonicalPhone() ||
        prev.isOutgoing != current.isOutgoing ||
        !sameDay(prev.date, current.date) ||
        current.date - prev.date > BURST_GAP_MS
}

/**
 * Centered day pill between bursts on the very first message and on every day boundary.
 * Relay UI refresh: a quiet pill on the surface fill, 13sp secondary text, generous
 * vertical air — no dividers above or below.
 */
@Composable
private fun DateSeparator(label: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DatePill(label = label)
    }
}

/**
 * Feedback round 8 — the floating sticky date pill, extracted so
 * [AnimatedVisibility] resolves to its plain overload: called inline from
 * the thread's `Column` it would resolve to the `ColumnScope` overload
 * (which cannot run inside the overlay `Box`) and fail to compile. The
 * pill slides in from the top while scrolling and slides back up out of
 * view shortly after scrolling stops (see [showStickyDate]).
 */
@Composable
private fun StickyDatePill(
    label: String?,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(RelayMotion.fastSpatial()) { -it } +
            fadeIn(RelayMotion.fastEffects()),
        exit = slideOutVertically(RelayMotion.fastSpatial()) { -it } +
            fadeOut(RelayMotion.fastEffects()),
        modifier = modifier,
    ) {
        label?.let { DatePill(label = it) }
    }
}

/**
 * Feedback round 7 — the day pill itself, shared by the inline [DateSeparator]
 * and the floating sticky date header: one styling, so the two can never drift
 * apart. Quiet pill on the surface fill, 13sp secondary text.
 */
@Composable
private fun DatePill(
    label: String,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(cs.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        // Phase 8 — le libellé est du méta-texte de mise en page, fixe (voir
        // [FixedTypeSize]), comme l'heure des bulles.
        FixedTypeSize {
            Text(
                text = label,
                style = RelayText.SystemNote,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
//  Snackbar variant — extracted to shared `ui.components.RelaySnackbar` in
//  v1.9.0 for re-use by all screens (Settings, Backup, SafetyCallSetup…).
//  Local copies removed ; this file now imports from there.
// ─────────────────────────────────────────────────────────────────────────────

// ============================================================================
// v1.18.0 — Refactor ThreadScreen : extraction du dispatcher LazyColumn item en
// `ThreadMessageItem` private @Composable. Avant : 140 lignes inline avec ~15
// captures locales (state setters + lambdas + VM refs), fonction principale
// `ThreadScreen` atteignait ~850 lignes. Bénéfice : lisibilité + recompositions
// Compose mieux scopées (chaque item ne re-compose que sur changement de SON
// state, pas sur recomposition globale du parent).
// ============================================================================

/**
 * Bundle des callbacks transmis à [ThreadMessageItem]. Annoté `@Stable` : Compose peut
 * skipper la recomposition de l'item quand la référence d'instance ne change pas. Le parent
 * (`ThreadScreen`) crée l'instance UNE SEULE FOIS via `remember(viewModel, snackbarHost, ...)`
 * — donc référence stable sur toute la vie de la composition. Les setters de state Compose
 * (`pendingDelete = msg`, `pickingReactionFor = msg.id`, …) sont capturés au moment de la
 * création des lambdas et restent fonctionnels via le delegate `var by remember`.
 *
 * Pas de `data class` (ByteArray-equivalent : les lambdas n'ont pas d'`equals` content-based,
 * data class générerait un `equals` par référence — fragile). Class simple suffisante.
 */
@androidx.compose.runtime.Stable
/** Receiving-card expiry, mirroring StickerPackBubble's. */
private const val CHUNKED_RECEIVING_EXPIRY_MS = 24L * 60 * 60 * 1000

/** Aggregate chunk progress for a collapsed HD image stack. */
internal data class ChunkedGroupProgress(
    val parts: Int,
    val total: Int,
    val transferBytes: com.relay.sms.stickers.HdTransferBytes,
    val incoming: Boolean,
    val frontPreview: java.io.File?,
    val frontThumb: java.io.File? = null,
    /** Newest member's preview/thumb: the peek card. */
    val backPreview: java.io.File? = null,
    val backThumb: java.io.File? = null,
    /** Every member transfer complete (stack renders, no loader). */
    val complete: Boolean,
    /**
     * Every incomplete member is an expired receiving card (>24 h
     * without a new chunk): the collapsed group hides like the
     * individual cards do, instead of showing a loader forever.
     */
    val expired: Boolean,
    /** Member leader message ids + transfer ids, for whole-group delete. */
    val members: List<Pair<Long, Set<String>>>,
    /** Cancel requests for the incomplete members only. */
    val cancelRequests:
    List<com.relay.sms.stickers.ChunkedTransferCancelRequest> = emptyList(),
    /** Last member transfer's last chunk: the card's time/status. */
    val lastMessage: Message,
)

@Suppress("LongParameterList")
private class ThreadMessageItemActions(
    val onTogglePlayback: (com.relay.sms.domain.model.Attachment) -> Unit,
    // Position en millisecondes ; aligné sur la signature [ThreadViewModel.seekPlaybackTo].
    val onSeekPlayback: (Int) -> Unit,
    /**
     * Round 48 — the two-arg playback toggle (`key`, `uri`) for
     * encrypted voice notes: the key is the attachment's
     * `localUri` (the ciphertext path — the stable identity),
     * the URI is the decrypted playback file. The one-arg
     * toggle couples key + URI from a single attachment and
     * cannot express that split.
     */
    val onTogglePlaybackAt: (String, android.net.Uri) -> Unit,
    /** Tap sur bulle FAILED — l'action interne distingue WATCHDOG_TIMEOUT vs SYNCHRONOUS. */
    val onTapFailed: (Message) -> Unit,
    val onDelete: (Message) -> Unit,
    /** Delete a chunked HD/sticker leader with its UI-known transfer ids. */
    val onDeleteChunked: (Message, Set<String>) -> Unit = { msg, _ -> onDelete(msg) },
    /** Delete a whole collapsed HD group (member leaders + transfer ids). */
    val onDeleteChunkedGroup: (Message, List<Pair<Long, Set<String>>>) -> Unit =
        { msg, _ -> onDelete(msg) },
    /** E2E edit/delete — open the composer edit session for this message. */
    val onEdit: (Message) -> Unit = {},
    val onReply: (Message) -> Unit,
    val onReact: (Long) -> Unit,
    /** Round 12 — quick-reaction bar: sends [String] emoji for [Long] message id at once. */
    val onQuickReact: (Long, String?) -> Unit,
    val onForward: (Message) -> Unit,
    val onTranslate: (Message) -> Unit,
    val onCopy: (Message) -> Unit,
    /** Feedback round 5 — bascule « épingler » (un seul message épinglé par fil). */
    val onTogglePin: (Message) -> Unit,
    val onPhoneClick: (String) -> Unit,
    /** Round 53 — smart-action tap (email, address, date/time, tracking). */
    val onSmartAction: (SmartAction) -> Unit,
    /**
     * E2E — a key-change notice tap: opens the safety-number
     * verification sheet for this thread's peer.
     */
    val onE2eNoticeVerify: () -> Unit,
    /** Re-send a stalled chunked HD/sticker transfer from its preview copy. */
    val onRetryChunkedTransfer: (String, String, Boolean) -> Unit = { _, _, _ -> },
    /** Cancel in-flight chunked transfers (one card or a whole stack). */
    val onCancelChunkedTransfers:
    (List<com.relay.sms.stickers.ChunkedTransferCancelRequest>) -> Unit = {},
    /** Multi-select: menu Select on this visible bubble id. */
    val onStartSelection: (Long) -> Unit = {},
    /** Multi-select: tap toggles this visible bubble id. */
    val onToggleSelection: (Long) -> Unit = {},
)

/**
 * Item renderer de la LazyColumn thread. Dispatch sur 3 sous-Composables selon le type :
 * audio → [AudioMessageBubble], image/video/file → [MediaAttachmentBubble], sinon
 * [MessageBubble] texte. Calcule les valeurs dérivées (showTimestamp, burstPosition,
 * senderLabel) localement pour minimiser la surface d'API.
 *
 * **Compose recomposition** : grâce à `@Stable ThreadMessageItemActions`, l'item ne recompose
 * que si :
 *   - le `msg` change (nouvelle instance Message via Room Flow)
 *   - les voisins `prev`/`next` changent (insert/delete devant)
 *   - `playbackProvider` re-évalué (mais c'est une `() -> PlaybackState` lambda stable,
 *     délibérément lambda et pas value pour qu'AudioMessageBubble re-lise via derivedStateOf
 *     uniquement quand SA propre bulle joue — pas toutes les bulles à chaque tick 5 Hz)
 *   - le `daySeparatorLabel` change (rare, dépend du jour de la date du message)
 *
 * Reads localisés à l'instance : `conversationDisplayName`, `bubbleColorArgb`,
 * `smishingReasons`, `simLabel` sont passés comme valeurs ; pas de capture du `state` global au
 * parent. `simLabel` (String `@Stable`) est dérivé de `msg.subId` côté parent — déjà couvert par
 * le trigger `msg`.
 *
 * Round 71 — the 20th parameter ([senderAvatar]) trips the Detekt
 * long-parameter-list threshold, suppressed like the bubbles.
 */

/** Collapsed photo stack branches (chunked card / stack bubble / expired). */
@Suppress("LongParameterList")
@Composable
private fun CollapsedImageGroupBranch(
    msg: Message,
    imageGroup: ImageGroup,
    chunkedGroupProgress: ChunkedGroupProgress?,
    nextAfterImageGroup: Message?,
    senderLabel: String?,
    senderAvatar: GroupMessageAvatar?,
    isIncomingGroup: Boolean,
    bubbleColorArgb: Int?,
    actions: ThreadMessageItemActions,
    gatedOnDelete: (() -> Unit)?,
    gatedOnReply: (() -> Unit)?,
    gatedOnReact: (() -> Unit)?,
    gatedQuickReactions: com.relay.sms.ui.components.QuickReactionConfig?,
    gatedOnForward: (() -> Unit)?,
    gatedToggles: BubbleMenuToggles?,
    onExpandImageGroup: (Long) -> Unit,
    stackArrivalKey: Int,
) {
    when {
        chunkedGroupProgress != null &&
            !chunkedGroupProgress.complete &&
            chunkedGroupProgress.expired -> Unit
        chunkedGroupProgress != null &&
            !chunkedGroupProgress.complete -> {
            com.relay.sms.stickers.ChunkedGroupCard(
                parts = chunkedGroupProgress.parts,
                total = chunkedGroupProgress.total,
                incoming = chunkedGroupProgress.incoming,
                imageCount = imageGroup.imageCount,
                frontPreview = chunkedGroupProgress.frontPreview,
                frontThumb = chunkedGroupProgress.frontThumb,
                backPreview = chunkedGroupProgress.backPreview,
                backThumb = chunkedGroupProgress.backThumb,
                arrivalKey = stackArrivalKey,
                isIncomingGroup = isIncomingGroup,
                transferBytes = chunkedGroupProgress.transferBytes,
                onExpand = { onExpandImageGroup(imageGroup.key) },
                reactionEmoji = imageGroup.first.reactionEmoji,
                reactionIsOwn = imageGroup.first.reactionIsOwn,
                senderAvatar = senderAvatar,
                onReply = gatedOnReply,
                onReact = gatedOnReact,
                quickReactions = gatedQuickReactions,
                onForward = gatedOnForward,
                toggles = gatedToggles,
                // E2E edit/delete — group delete is wired on a
                // linked device too (each leader deletes on the
                // hub; its broadcasts remove the rows here).
                onDeleteGroup = {
                    actions.onDeleteChunkedGroup(
                        msg,
                        chunkedGroupProgress.members,
                    )
                },
                onCancelGroup = if (
                    chunkedGroupProgress.cancelRequests.isEmpty()
                ) {
                    null
                } else {
                    {
                        actions.onCancelChunkedTransfers(
                            chunkedGroupProgress.cancelRequests,
                        )
                    }
                },
            )
        }
        else -> {
            ImageGroupStackBubble(
                // The display copy rides along so a
                // live Read on the first member shows
                // on the stack like on its bubble.
                members = imageGroup.members.map { member ->
                    // Live fields from msg, but keep the
                    // member's EFFECTIVE attachment: for
                    // an HD group that is the reassembled
                    // cache photo, while msg's own row is
                    // a raw chunk part Coil cannot decode
                    // (front card grey/invisible, Kristin
                    // 2026-12-04).
                    if (member.id == msg.id) {
                        msg.copy(attachments = member.attachments)
                    } else {
                        member
                    }
                },
                imageCount = imageGroup.imageCount,
                showTimestamp = imageGroupShowTimestamp(
                    imageGroup,
                    nextAfterImageGroup,
                ),
                showStatus = imageGroupShowStatus(
                    imageGroup,
                    nextAfterImageGroup,
                ),
                senderLabel = senderLabel,
                senderAvatar = senderAvatar,
                isIncomingGroup = isIncomingGroup,
                customBubbleColorArgb = bubbleColorArgb,
                onExpand = { onExpandImageGroup(imageGroup.key) },
                onDelete = if (
                    chunkedGroupProgress?.members?.isNotEmpty() == true
                ) {
                    {
                        actions.onDeleteChunkedGroup(
                            msg,
                            chunkedGroupProgress.members,
                        )
                    }
                } else {
                    gatedOnDelete
                },
                onReply = gatedOnReply,
                onReact = gatedOnReact,
                quickReactions = gatedQuickReactions,
                onForward = gatedOnForward,
                toggles = gatedToggles,
                onPhoneClick = actions.onPhoneClick,
                arrivalKey = stackArrivalKey,
            )
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun ThreadMessageItem(
    modifier: Modifier = Modifier,
    msg: Message,
    prev: Message?,
    next: Message?,
    daySeparatorLabel: String?,
    conversationDisplayName: String?,
    /** Relay — `true` si le fil est un groupe : seul ce cas montre l'étiquette. */
    isGroup: Boolean = false,
    linkPreviewsEnabled: Boolean = true,
    /**
     * Round 71 — the sender's avatar for this message in a GROUP
     * (see [GroupMessageAvatar]): the bubbles draw it at the
     * bottom-start corner. `null` in 1:1 threads and on outgoing
     * messages — the caller resolves it from the member maps.
     */
    senderAvatar: GroupMessageAvatar? = null,
    bubbleColorArgb: Int?,
    smishingReasons: List<com.relay.sms.domain.smishing.SmishingReason>,
    playbackProvider: () -> com.relay.sms.data.voice.VoicePlaybackController.PlaybackState,
    repliedToPreview: ReplyQuotePreview?,
    /**
     * Round 72 — tap-to-jump for reply quotes: the quote is
     * its own tappable region; tapping it jumps to the quoted
     * message. The callback receives the QUOTED message id
     * ([Message.replyToMessageId]); null = the quote is not
     * tappable (the pre-round-72 behaviour). The jump itself
     * is a graceful no-op when the target is gone.
     */
    onQuoteClick: ((Long) -> Unit)? = null,
    /**
     * v1.22.0 (double SIM) — libellé court de la SIM d'arrivée de ce message (ex. "SIM 2",
     * "POST", nom donné par l'user). `null` sur mono-SIM / permission absente / message sans
     * `sub_id` : aucun tag n'est alors ajouté. Résolu par le parent via [rememberSimLabeler].
     */
    simLabel: String? = null,
    /**
     * Feedback round 5 — thread search highlight for this message's body /
     * caption: every occurrence of the query, and whether the search is
     * currently sitting on this message. Empty by default: no search, no
     * highlight.
     */
    searchHighlight: SearchHighlight = SearchHighlight(),
    /** Feedback round 5 — ce message est l'épinglé du fil (menu « Désépingler »). */
    isPinnedMessage: Boolean = false,
    /**
     * Round 72 — tap-to-jump flash: true while this message is
     * the quote-jump (or pin-jump) landing spot. The bubble
     * itself rings with the desktop-style fading brand border
     * (see [jumpHighlightRing]); the item only carries the
     * flag down to the bubbles through
     * [LocalJumpHighlightAlpha].
     */
    isJumpHighlighted: Boolean = false,
    /** Round 12 — recent reaction emojis for the quick-reaction bar. */
    recentReactions: List<String> = emptyList(),
    actions: ThreadMessageItemActions,
    /**
     * Client mode C2 — the thread is read-only: reply / react /
     * forward / pin / delete are hub-side in C2, so the bubbles get
     * `null` for those actions (null = no menu item, no quick bar)
     * while Copy, Translate, playback and phone-click stay wired.
     */
    isClientMode: Boolean = false,
    /**
     * Client mode C5 — the attachment download states for this
     * thread's bubbles, keyed by local attachment id. Empty in hub
     * mode; the bubbles render as before.
     */
    downloadStates: Map<Long, com.relay.sms.sync.client.ClientDownloadState> = emptyMap(),
    /**
     * Client mode C5 — asks the downloader for an attachment's bytes
     * (tap-to-download / tap-to-retry). The item gates it on
     * [isClientMode]: null in hub mode, so the bubbles never ask.
     */
    onRequestDownload: ((Long) -> Unit)? = null,
    /**
     * E2E — the notices dated at or before this message, rendered
     * above its bubble like the day separator, with the contact
     * name their wording needs. Null (or empty) for plain threads.
     */
    e2eNotices: E2eNoticesForItem? = null,
    /**
     * Photo stacking: the stack this message belongs to (see
     * [computeImageGroups]), or null when it renders on its own.
     * Collapsed, the first member renders the stack and the rest
     * render nothing; expanded, every member renders its normal
     * bubble.
     */
    imageGroup: ImageGroup? = null,
    imageGroupExpanded: Boolean = false,
    /**
     * The first message after this message's whole photo group
     * (null when the group ends the loaded window): the collapsed
     * stack's timestamp/status run rule is judged from the
     * group's last photo against this message, not from the
     * first photo against its immediate neighbour.
     */
    nextAfterImageGroup: Message? = null,
    /**
     * The unfolding spring's progress while this message's
     * stack is unfolding from a tap; null otherwise (collapsed,
     * settled, or opened instantly by a jump). Only member
     * items of the unfolding stack read it, so the per-frame
     * updates recompose those items alone.
     */
    imageGroupExpandProgress: State<Float>? = null,
    onExpandImageGroup: (Long) -> Unit = {},
    /**
     * Sticker-pack transfer: this message is one chunk of a pack
     * file (see [rememberStickerPackTransfers]). The leader
     * renders the one pack bubble; every other chunk renders
     * nothing. Null for ordinary messages.
     */
    stickerPack: StickerPackTransferUi? = null,
    chunkedGroupProgress: ChunkedGroupProgress? = null,
    /**
     * Transfer classification has not made its first
     * key-names read yet: an unclassified encrypted part
     * renders nothing for that split second instead of
     * flashing a grey receiving card on thread open
     * (Kristin 2026-12-07).
     */
    classificationPending: Boolean = false,
    /** Multi-select: circles show and taps toggle instead of opening. */
    selectionMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelection: () -> Unit = {},
) {
    // Taille du texte des messages : tout l'élément (séparateur, bulle, citation, horodatage).
    MessageTextSize {
        // Tap-to-jump highlight (desktop mirror): the landing
        // bubble rings with a fading brand border instead of
        // the old row tint — the ring is drawn by the bubble
        // bodies themselves ([jumpHighlightRing]), so this item
        // only carries the 0/1 target down to them.
        // Round 54 — the Column wrapper is load-bearing: this item emits the
        // day separator, the E2E notices and the bubble as sibling roots, and
        // in this reversed list those roots stack bottom-up, so without this
        // Column the separator rendered BELOW its bubble (the "Today" pill sat
        // under the first message of the day instead of above it). A plain
        // Column stacks its children top-to-bottom whatever the list's
        // direction, so the separator stays above the bubble it belongs to.
        // Same pattern as NoteMessageItem.
        // Photo-stack reveal (see [imageGroupReveal]): this
        // member's staggered share of the spring, or null when
        // no unfold is running (the first member — the stack
        // itself — never folds).
        val expandFraction = imageGroupItemExpandFraction(imageGroupExpandProgress, imageGroup, msg)
        val attachmentExpandFractions =
            imageGroupAttachmentExpandFractions(imageGroupExpandProgress, imageGroup, msg)
        val stackArrivalKey = rememberStackArrivalKey(msg, imageGroup, imageGroupExpanded)
        Column(
            modifier = modifier
                .fillMaxWidth()
                .imageGroupReveal(
                    fraction = expandFraction,
                    outgoing = msg.isOutgoing,
                ),
        ) {
            ThreadMessageItemHeader(daySeparatorLabel, e2eNotices, actions)

            // One timestamp per same-sender run, on its last message
            // ([isLastOfSenderRun]); delivery status likewise rides the
            // last outgoing message, even if its timestamp is suppressed.
            val showTimestamp = isLastOfSenderRun(msg, next)
            val showStatus = isLastOutgoingOfRun(msg, next)
            val burstPosition = computeBurstPosition(prev, msg, next)
            val audio = msg.audioAttachment
            // Per-message callbacks, remembered (keyed on `msg`) so the
            // bubbles can skip when the parent recomposes; unconditional
            // so every branch reuses the same instances.
            val onTogglePlay = remember(msg, actions) {
                {
                    // `audio` is non-null wherever this callback is invoked (the
                    // audio branch), but it is nullable at this hoisted spot —
                    // the `when` smart-cast does not reach here.
                    if (audio != null) actions.onTogglePlayback(audio)
                }
            }
            // Chunked transfer: the bubble renders at the anchor
            // chunk, but caption/reaction/delete identity rides
            // the leader — menu actions target the leader.
            val actionMsg = stickerPack?.leaderMessage ?: msg
            val onDelete = remember(actionMsg, actions, stickerPack) {
                {
                    val transferId = stickerPack?.transfer?.transferId
                    if (transferId != null) {
                        actions.onDeleteChunked(actionMsg, setOf(transferId))
                    } else {
                        actions.onDelete(actionMsg)
                    }
                }
            }
            val onReply = remember(actionMsg, actions) { { actions.onReply(actionMsg) } }
            val onReact = remember(actionMsg, actions) {
                {
                    actions.onReact(actionMsg.id)
                }
            }
            // Round 12 — quick-reaction bar on tap: recents + the send path,
            // bundled in one parameter for [MessageBubble] (Detekt parameter
            // limit). Round 23 — EVERY message, incoming or outgoing: the old
            // `msg.isIncoming` gate is what made reactions vanish on the
            // user's own messages — the "React" menu item AND the tap bar
            // both disappeared, so it read as intermittent (it depended on
            // which message was tapped). The local reaction is always
            // allowed: the SMS dispatch to the recipient stays gated to
            // incoming messages in the ViewModel (`setReaction` refuses
            // outgoing targets, and `SendReactionUseCase` refuses them too),
            // so reacting to your own message sets the local badge and sends
            // nothing. Round 21 — tapping the emoji already applied removes
            // the reaction (toggle): see [toggleReaction]. Round 54 — only
            // when the reaction is ours: tapping someone else's (or
            // unknown-owner) emoji is a no-op there.
            val quickReactions = remember(actionMsg, actions, recentReactions) {
                com.relay.sms.ui.components.QuickReactionConfig(
                    recentEmojis = recentReactions,
                    onSelect = { emoji ->
                        actions.onQuickReact(
                            actionMsg.id,
                            toggleReaction(
                                actionMsg.reactionEmoji,
                                emoji,
                                actionMsg.reactionIsOwn,
                            ),
                        )
                    },
                )
            }
            val onForward = remember(actionMsg, actions) {
                {
                    actions.onForward(actionMsg)
                }
            }
            val onCopy = remember(actionMsg, actions) {
                {
                    actions.onCopy(actionMsg)
                }
            }
            val onTranslate = remember(actionMsg, actions) {
                {
                    actions.onTranslate(actionMsg)
                }
            }
            val onTapFailed = remember(msg, actions) {
                {
                    if (msg.status == Message.Status.FAILED) actions.onTapFailed(msg)
                }
            }
            // Feedback round 5 — menu toggles for this message, built once for
            // the three bubble types below (one bundle parameter instead of
            // two — the text bubble is at the Detekt 20-parameter limit).
            // Round 23 — pin only: the star toggle is gone with the menu's
            // "Star" entry.
            val menuToggles = remember(msg, actionMsg, actions, isPinnedMessage) {
                BubbleMenuToggles(
                    isPinned = isPinnedMessage,
                    onTogglePin = { actions.onTogglePin(actionMsg) },
                    // Round 52 emoji fix — badge tap opens the reaction picker
                    // (same as the bubble menu's React entry). A badge can sit
                    // on an outgoing message too (the other side's Tapback, or
                    // your own reaction), and tapping it must never clear it.
                    // Removing your own reaction stays on the picker / quick
                    // bar toggle ([toggleReaction]) — round 54, which only
                    // clears your own.
                    onReactionBadgeTap = { actions.onReact(actionMsg.id) },
                    // Round 53 — smart-action tap, same bundle (the text
                    // bubble is at the parameter limit). Not gated in
                    // client mode: it never writes, like the phone tap.
                    onSmartAction = actions.onSmartAction,
                    // Round 62 — the "Retry sending" pill on the media and
                    // audio bubbles rides the bundle (the text bubble
                    // already has its own [onTapFailed] slot): the pill tap
                    // retries exactly like a tap on a failed text bubble,
                    // watchdog confirmation included.
                    onRetryFailed = onTapFailed,
                    // Multi-select: Select on the visible bubble
                    // (stack / sticker anchor id, expanded later).
                    onSelect = { actions.onStartSelection(msg.id) },
                )
            }
            // Client mode C3 — the gated actions, one decision for the
            // three bubble types below: `null` hides the menu item (or
            // the quick bar). Reply, React, Forward and the
            // pin/reaction-badge toggles are wired on a linked device.
            // Copy, Translate, playback and phone-click are not gated
            // — they never write. E2E edit/delete — Delete is wired
            // on a linked device too now: it asks the hub over the
            // link (`delete_message`) and the hub's broadcast removes
            // the row here.
            val gatedOnDelete = onDelete
            // v1.3.3 bug #2 — pour les pièces jointes NON-audio (image/video/file), on délègue à
            // MediaAttachmentBubble qui ajoute le tap-to-view (ACTION_VIEW via FileProvider).
            // v1.28.3 (audit global, X-04 — mesuré sur le S9) — TOUTES, pas la première : F16 gardait
            // toutes les parties d'un MMS, l'écran n'en montrait qu'une.
            val derived =
                rememberThreadItemDerived(
                    msg = msg,
                    prev = prev,
                    isGroup = isGroup,
                    conversationDisplayName = conversationDisplayName,
                    simLabel = simLabel,
                    onQuoteClick = onQuoteClick,
                )
            val mediaAttachment = derived.mediaAttachments.firstOrNull()

            // Multi-select: circle at the start edge, bubble
            // shifted over; hidden rows stay untouched.
            val selectable = isThreadItemSelectable(
                msg = msg,
                stickerPack = stickerPack,
                imageGroup = imageGroup,
                imageGroupExpanded = imageGroupExpanded,
                chunkedGroupProgress = chunkedGroupProgress,
                classificationPending = classificationPending,
            )
            com.relay.sms.ui.components.MessageSelectionRow(
                selectionMode = selectionMode,
                selectable = selectable,
                selected = isSelected,
                onToggle = onToggleSelection,
            ) {
                CompositionLocalProvider(LocalJumpHighlightAlpha provides if (isJumpHighlighted) 1f else 0f) {
                    when {
                        // Sticker-pack transfer, non-leader chunk: the
                        // leader's pack bubble represents the whole
                        // transfer — this chunk renders nothing (its
                        // day separator / notices above still render).
                        stickerPack != null && !stickerPack.isAnchor -> Unit
                        // Photo stacking, collapsed: the first member
                        // renders the stack; the rest render nothing
                        // (their items are zero-height until the tap
                        // unfolds them below the stack). The stack's
                        // menu acts on the first member, like its
                        // long-press always did.
                        imageGroup != null && !imageGroupExpanded &&
                            msg.id != imageGroup.key -> Unit
                        imageGroup != null && !imageGroupExpanded -> {
                            CollapsedImageGroupBranch(
                                msg = msg,
                                imageGroup = imageGroup,
                                chunkedGroupProgress = chunkedGroupProgress,
                                nextAfterImageGroup = nextAfterImageGroup,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                bubbleColorArgb = bubbleColorArgb,
                                actions = actions,
                                gatedOnDelete = gatedOnDelete,
                                gatedOnReply = onReply,
                                gatedOnReact = onReact,
                                gatedQuickReactions = quickReactions,
                                gatedOnForward = onForward,
                                gatedToggles = menuToggles,
                                onExpandImageGroup = onExpandImageGroup,
                                stackArrivalKey = stackArrivalKey,
                            )
                        }
                        // E2E — the undecryptable-message placeholder: a
                        // notice-style row, not a bubble — no lock, no menu,
                        // and tapping it does nothing in v1.
                        msg.decryptFailed -> {
                            E2eDecryptFailedRow()
                        }
                        // Sticker-pack transfer leader: the one pack
                        // bubble (title from the pack manifest, "Add
                        // Stickers" install button when received) —
                        // before the encrypted-media branch, whose
                        // effective-name file row is what a received
                        // pack used to render as, chunk by chunk.
                        stickerPack != null -> {
                            StickerPackBubble(
                                message = msg,
                                ui = stickerPack,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                customBubbleColorArgb = bubbleColorArgb,
                                downloadStates = downloadStates,
                                onRequestDownload = if (isClientMode) {
                                    onRequestDownload
                                } else {
                                    null
                                },
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                onReact = onReact,
                                quickReactions = quickReactions,
                                onForward = onForward,
                                toggles = menuToggles,
                                onRetryChunkedTransfer = if (isClientMode) {
                                    null
                                } else {
                                    actions.onRetryChunkedTransfer
                                },
                                // Cancel is wired on a linked device
                                // too: it routes to the hub, which
                                // stops the transfer there.
                                onCancelChunkedTransfer = { request ->
                                    actions.onCancelChunkedTransfers(
                                        listOf(request),
                                    )
                                },
                            )
                        }
                        derived.signalPack != null -> {
                            SignalStickerPackBubble(
                                message = msg,
                                pack = derived.signalPack,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                customBubbleColorArgb = bubbleColorArgb,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                onReact = onReact,
                                quickReactions = quickReactions,
                                onForward = onForward,
                                toggles = menuToggles,
                            )
                        }
                        derived.telegramPack != null -> {
                            TelegramStickerPackBubble(
                                message = msg,
                                pack = derived.telegramPack,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                customBubbleColorArgb = bubbleColorArgb,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                onReact = onReact,
                                quickReactions = quickReactions,
                                onForward = onForward,
                                toggles = menuToggles,
                            )
                        }
                        // Classification still making its first
                        // key-names read: render nothing for this
                        // split second rather than a grey receiving
                        // card per chunk on thread open (Kristin
                        // 2026-12-07). A genuinely keyless part
                        // shows its card once the read lands.
                        classificationPending && stickerPack == null &&
                            msg.isIncoming && msg.encrypted &&
                            msg.attachments.any {
                                com.relay.sms.data.mms.RelayMediaFilename
                                    .isEncryptedPart(it.mimeType, it.fileName)
                            } -> Unit
                        // Round 48 — an incoming encrypted-media MMS: the
                        // wrapper renders the pending row while any part's
                        // key is missing, else the decrypted bubble. BEFORE
                        // the audio/media branches: the stored MIME is
                        // `application/octet-stream`, so the media branch
                        // would otherwise claim it as a generic file. INCOMING
                        // only — our own outgoing encrypted media renders
                        // from the plaintext original the sender kept.
                        msg.isIncoming && msg.type == Message.Type.MMS && msg.encrypted &&
                            msg.attachments.any {
                                com.relay.sms.data.mms.RelayMediaFilename.isEncryptedPart(it.mimeType, it.fileName)
                            } -> {
                            EncryptedMediaBubble(
                                message = msg,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                playbackProvider = playbackProvider,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                searchHighlight = searchHighlight,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                onReact = onReact,
                                quickReactions = quickReactions,
                                onForward = onForward,
                                toggles = menuToggles,
                                onCopy = if (msg.body.isNotBlank()) onCopy else null,
                                onPhoneClick = actions.onPhoneClick,
                                onSeekPlayback = actions.onSeekPlayback,
                                onTogglePlaybackAt = actions.onTogglePlaybackAt,
                            )
                        }
                        audio != null -> {
                            AudioMessageBubble(
                                message = msg,
                                audio = audio,
                                playbackProvider = playbackProvider,
                                onTogglePlay = onTogglePlay,
                                onSeekTo = actions.onSeekPlayback,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                // Round 23 — "Réagir" on EVERY message: the v1.3.1
                                // incoming-only gate is gone (it made reactions vanish
                                // on outgoing messages — see [quickReactions] above).
                                // The picker's "+" and the menu row both use it.
                                onReact = onReact,
                                // Round 23 — the menu's top row IS the quick-reaction
                                // row (same bundle as the text bubble).
                                quickReactions = quickReactions,
                                onForward = onForward,
                                // Feedback round 5 — bascule « épingler » sur les
                                // trois types de bulle. Round 23 — pin only: the star
                                // toggle is gone with the menu's "Star" entry.
                                toggles = menuToggles,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                // Round 69 — the per-chat colour on the voice
                                // bubble too (outgoing only, like the text
                                // bubble: resolveBubbleColors ignores it
                                // incoming).
                                customBubbleColorArgb = bubbleColorArgb,
                                // Feedback round 5 — voice messages carry no searchable text
                                // body, so there is nothing to highlight on an audio bubble.
                                // Client mode C5 — the bubble auto-requests its bytes
                                // when they are missing (null in hub mode).
                                onRequestDownload = if (isClientMode) {
                                    { onRequestDownload?.invoke(audio.id) }
                                } else {
                                    null
                                },
                            )
                        }
                        mediaAttachment != null -> {
                            // While this stack spills, the leader
                            // caption grows into place with the
                            // progress as the departing captions
                            // shrink under it (height transfer — no
                            // caption pop when the spill settles).
                            // A consecutive duplicate caption
                            // (carrier-split MMS) never shows twice.
                            val bubbleMsg = imageGroupBubbleMessage(msg, imageGroup)
                            com.relay.sms.ui.components.MediaAttachmentBubble(
                                message = bubbleMsg,
                                attachment = mediaAttachment,
                                autres = derived.mediaAttachments.drop(1),
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                onDelete = gatedOnDelete,
                                onReply = onReply,
                                // Round 23 — "Réagir" on EVERY message: the v1.3.1
                                // incoming-only gate is gone (see [quickReactions]
                                // above). The menu row's "+" uses it.
                                onReact = onReact,
                                // Round 23 — the menu's top row IS the quick-reaction
                                // row: long-press opens the menu, tap still opens the
                                // viewer. The round-22 long-press quick bar is gone,
                                // replaced by the menu row.
                                quickReactions = quickReactions,
                                // v1.3.11 (F3) — copy exposed only when the bubble carries a user-typed caption.
                                onCopy = if (msg.body.isNotBlank()) onCopy else null,
                                onForward = onForward,
                                // Feedback round 5 — bascule « épingler » sur les
                                // trois types de bulle. Round 23 — pin only: the star
                                // toggle is gone with the menu's "Star" entry.
                                toggles = menuToggles,
                                onPhoneClick = actions.onPhoneClick,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                searchHighlight = searchHighlight,
                                // Round 71 item 14 — the media bubble takes
                                // the same per-bubble colour as the text and
                                // voice bubbles (solid or gradient-resolved):
                                // the call site used to omit it, so a photo
                                // or file bubble never took the chat colour
                                // while the text bubbles did.
                                customBubbleColorArgb = bubbleColorArgb,
                                // Client mode C5 — the download states + the
                                // tap-to-download callback (null in hub mode, so
                                // the bubbles never ask).
                                downloadStates = downloadStates,
                                onRequestDownload = if (isClientMode) onRequestDownload else null,
                                // Expanded gallery member: actual
                                // aspect; the collapsed stack
                                // cover-crops to the uniform tile.
                                naturalImageAspect = imageGroupExpanded,
                                groupExpandFractions = attachmentExpandFractions,
                                groupExpandIsLeader = imageGroup != null &&
                                    msg.id == imageGroup.key,
                                groupExpandCaptionFraction = imageGroupCaptionExpandFraction(
                                    imageGroupExpandProgress,
                                    imageGroup,
                                    msg,
                                ),
                            )
                        }
                        else -> {
                            MessageBubble(
                                message = msg,
                                showTimestamp = showTimestamp,
                                showStatus = showStatus,
                                burstPosition = burstPosition,
                                onTap = onTapFailed,
                                onDelete = gatedOnDelete,
                                // E2E edit/delete — Edit only on eligible own E2E text.
                                onEdit = if (msg.isE2eEditEligible()) ({ actions.onEdit(msg) }) else null,
                                onReply = onReply,
                                // v1.7.1 — Translate via ACTION_PROCESS_TEXT system intent. Only wired when
                                // the body is non-blank (nothing to translate on attachment-only messages).
                                onTranslate = if (msg.body.isNotBlank()) onTranslate else null,
                                // Round 23 — "Réagir" on EVERY message: the v1.3.1
                                // incoming-only gate is gone (see [quickReactions]
                                // above). The tap bar's "+" and the menu row's "+"
                                // both use it.
                                onReact = onReact,
                                // Round 12 — quick-reaction bar on tap (round 23:
                                // every message, not just incoming).
                                quickReactions = quickReactions,
                                onCopy = if (msg.body.isNotBlank()) onCopy else null,
                                onForward = onForward,
                                // Feedback round 5 — bascule « épingler » sur les
                                // trois types de bulle. Round 23 — pin only: the star
                                // toggle is gone with the menu's "Star" entry.
                                toggles = menuToggles,
                                onPhoneClick = actions.onPhoneClick,
                                repliedToPreview = repliedToPreview,
                                onQuoteClick = derived.quoteTap,
                                senderLabel = derived.senderLabel,
                                senderAvatar = senderAvatar,
                                isIncomingGroup = derived.isIncomingGroup,
                                customBubbleColorArgb = bubbleColorArgb,
                                smishingReasons = smishingReasons,
                                linkPreviewsEnabled = linkPreviewsEnabled,
                                searchHighlight = searchHighlight,
                            )
                        }
                    }
                }
                DepartingCaptionsSlot(
                    msg = msg,
                    imageGroup = imageGroup,
                    imageGroupExpanded = imageGroupExpanded,
                    imageGroupExpandProgress = imageGroupExpandProgress,
                    isIncomingGroup = derived.isIncomingGroup,
                    bubbleColorArgb = bubbleColorArgb,
                    onPhoneClick = actions.onPhoneClick,
                )
            }
        }
    }
}

/** Per-item derived values for [ThreadMessageItem] (see [rememberThreadItemDerived]). */
private data class ThreadItemDerived(
    val mediaAttachments: List<Attachment>,
    val signalPack: SignalPackMessage?,
    val telegramPack: TelegramPackMessage?,
    val senderLabel: String?,
    val isIncomingGroup: Boolean,
    val quoteTap: (() -> Unit)?,
)

/**
 * The derived half of [ThreadMessageItem], extracted so the item
 * stays under Detekt's long-method threshold: the non-audio media
 * list (remembered — the filter ran on every composition before,
 * allocating a new list per bubble), the Signal / Telegram
 * pack offer (a card, never a linkified URL bubble or a
 * link-preview fetch),
 * the group sender label with its SIM suffix, the incoming-group
 * row flag (the 21dp group start holds on every incoming group
 * bubble, avatar or not), and the reply-quote tap.
 */
@Composable
private fun rememberThreadItemDerived(
    msg: Message,
    prev: Message?,
    isGroup: Boolean,
    conversationDisplayName: String?,
    simLabel: String?,
    onQuoteClick: ((Long) -> Unit)?,
): ThreadItemDerived {
    val mediaAttachments = remember(msg.attachments) { msg.attachments.filter { !it.isAudio } }
    val signalPack = remember(msg.body, msg.attachments) {
        if (msg.attachments.isEmpty()) parseSignalPackMessage(msg.body) else null
    }
    val telegramPack = remember(msg.body, msg.attachments) {
        if (msg.attachments.isEmpty()) parseTelegramPackMessage(msg.body) else null
    }
    val baseSenderLabel: String? = resolveBaseSenderLabel(
        isGroup = isGroup,
        prev = prev,
        msg = msg,
        conversationDisplayName = conversationDisplayName,
        selfLabel = stringResource(R.string.bubble_sender_self),
    )
    return ThreadItemDerived(
        mediaAttachments = mediaAttachments,
        signalPack = signalPack,
        telegramPack = telegramPack,
        senderLabel = resolveSenderLabel(baseSenderLabel, simLabel),
        isIncomingGroup = isGroup && msg.isIncoming,
        quoteTap = resolveQuoteTap(msg.replyToMessageId, onQuoteClick),
    )
}

// Header rows for [ThreadMessageItem], extracted so the item
// stays under Detekt's long-method and cyclomatic-complexity
// thresholds.
@Composable
private fun ThreadMessageItemHeader(
    daySeparatorLabel: String?,
    e2eNotices: E2eNoticesForItem?,
    actions: ThreadMessageItemActions,
) {
    // Date separator (calendar day boundary) — affiché au-dessus du 1er msg du jour.
    daySeparatorLabel?.let { label ->
        DateSeparator(label = label)
    }

    // E2E — the notices dated at or before this message
    // (activation / key change), above the bubble like the day
    // separator above them.
    e2eNotices?.let { e2e ->
        for (notice in e2e.notices) {
            E2eNoticeRow(
                notice = notice,
                contactName = e2e.contactName,
                onVerify = actions.onE2eNoticeVerify,
                memberNames = e2e.memberNames,
            )
        }
    }
}

// Sender-label decisions for [ThreadMessageItem], extracted so the
// item stays under Detekt's cyclomatic-complexity threshold. The
// self label is resolved by the caller (a composable read).
private fun resolveBaseSenderLabel(
    isGroup: Boolean,
    prev: Message?,
    msg: Message,
    conversationDisplayName: String?,
    selfLabel: String,
): String? = if (isGroup && isFirstOfSenderRun(prev, msg)) {
    if (msg.isOutgoing) {
        selfLabel
    } else {
        conversationDisplayName?.takeIf { it.isNotBlank() } ?: msg.address
    }
} else {
    null
}

private fun resolveSenderLabel(baseSenderLabel: String?, simLabel: String?): String? = when {
    baseSenderLabel == null -> null
    simLabel.isNullOrBlank() -> baseSenderLabel
    else -> "$baseSenderLabel · $simLabel"
}
