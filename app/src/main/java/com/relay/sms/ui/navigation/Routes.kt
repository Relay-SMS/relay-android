/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.navigation

import kotlinx.serialization.Serializable

@Serializable sealed interface Route

@Serializable data class Conversations(val archived: Boolean = false) : Route

/**
 * Vault tab. [reopenConversationId] is set only when a Vault thread
 * was hidden by the background relock (e.g. returning from an
 * external Photos viewer): the gate runs first, then that same
 * thread reopens instead of the user landing on Messages.
 */
@Serializable data class Vault(val reopenConversationId: Long? = null) : Route
@Serializable data object Blocked : Route
@Serializable data object Settings : Route
@Serializable data object Backup : Route
@Serializable data object Migration : Route
@Serializable data object About : Route

// Feedback round 5 — Help screen, reached from Settings (above About).
@Serializable data object Help : Route

// Feedback round 8 — License / copyright notice screen, reached from the
// License link on About. Shows Relay's proprietary-components notice and
// the upstream attribution (see THIRD_PARTY_NOTICES.md).
@Serializable data object License : Route

// Feedback round 6 — Advanced screen, reached from Settings (between App
// Language and Help). Was the "Advanced" section of the Settings list.
@Serializable data object Advanced : Route

// Error log screen, reached from Advanced. Lists the locally saved
// crash reports (see `crashlog`); nothing here leaves the device
// unless the user shares one.
@Serializable data object ErrorLog : Route

// v1.23.2 — route `Onboarding` retirée : injoignable depuis v1.2.0 (aucun
// `navigate(Onboarding)`, pas de startDestination), l'accueil passe par Splash.
// L'écran et ses 9 strings FR/EN sont récupérables via `git show 9b553d3`.
@Serializable data object Splash : Route
@Serializable data object Lock : Route
@Serializable data object SafetyCallSetup : Route
@Serializable data object Emergency : Route
@Serializable data object EmergencySetup : Route

// Lost phone (Pro) setup — secret phrase + location permission.
@Serializable data object LostPhoneSetup : Route
@Serializable data class Thread(
    val conversationId: Long,
    /** List-search hit to open at + flash (0 = bottom). */
    val focusMessageId: Long = 0L,
) : Route

/** Notes — one note's thread. The name contains "Thread" on purpose: AppRoot's
 * `route.contains("Thread")` checks (slide-back mirror, share/nav guards) treat
 * a note thread like a conversation thread. */
@Serializable data class NoteThread(val noteId: Long) : Route

/** Relay Official — the built-in, view-only announcement conversation.
 * "Thread" in the name for the same AppRoot slide-back reason as
 * [NoteThread]. No argument: there is exactly one such conversation. */
@Serializable data object AnnouncementsThread : Route

/**
 * Issue #59 — les photos et vidéos d'une conversation. Pas de « Thread » dans le nom : `AppRoot` repère
 * l'écran de fil par `route.contains("Thread")`.
 */
@Serializable data class MediaGallery(val conversationId: Long) : Route

/** v1.28.3 — `groupe` : le composeur s'ouvre en mode groupe, toucher un contact ajoute une puce. */
@Serializable data class Compose(
    val initialAddress: String? = null,
    val groupe: Boolean = false,
    /**
     * Details Add — the current thread's participant(s) to
     * preselect in group mode, newline-joined (addresses never
     * contain a newline; a list argument has no default NavType).
     */
    val initialAddresses: String? = null,
    /** Morning bundle — open straight on the "Name your note" step (3-dot menu "New note"). */
    val note: Boolean = false,
) : Route

// v1.15.1 — Écran liste des messages programmés (accessible depuis Settings).
@Serializable data object ScheduledMessages : Route

// Round 64 — categories management screen (create / rename / reorder /
// delete), reached from the tab row's "Manage" pill and from Settings →
// Appearance.
@Serializable data object CustomCategories : Route

// Slice 1 — Linked devices screen (LAN server toggle, linked devices,
// QR pairing), reached from Settings.
@Serializable data object LinkedDevices : Route

// Barebones licensing — Relay Pro license screen, reached from Settings
// (above Linked devices) and from every Pro gate's explain dialog. Not
// the copyright `License` route above.
@Serializable data object ProLicense : Route

// E2E — Encryption screen, reached from Settings → Security & Privacy.
// Status, own fingerprint, verified contacts (design §7.1).
@Serializable data object Encryption : Route
