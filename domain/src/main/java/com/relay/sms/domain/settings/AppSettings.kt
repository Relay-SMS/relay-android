/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.settings

import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.model.ReactionFormat

/** User-facing immutable snapshot of all preferences. */
// v1.28.12 — `locale: LocaleSettings` retiré. Ses deux champs, `languageTag` et
// `firstDayOfWeek`, étaient écrits, persistés et relus, et JAMAIS consultés par une
// seule ligne de code de production ni exposés par un écran : un réglage fantôme, qui
// promettait un contrôle inexistant. Même motif que `retryFailedAutomatically` (F26,
// v1.28.3) et `blockShortCodes` (v1.3.5).
//
// Ils ne manquent à rien. La langue de l'application passe par le mécanisme Android par
// application (`system/locale/LangueDeLApplication.kt`), pas par un champ à nous —
// `languageTag` était un vestige d'une approche non retenue. Et le premier jour de la
// semaine suit désormais UNE seule locale, celle de la configuration, au lieu de deux qui
// divergeaient. Vérifié avant retrait : aucun lecteur, et la sauvegarde ne les sérialise
// pas, donc aucun fichier `.smsbk` existant n'en dépend.
data class AppSettings(
    /**
     * Client mode — whether this device is a hub phone (it sends and
     * receives SMS/MMS itself) or a linked device (it shows a hub
     * phone's messages over the LAN). An explicit choice in Settings
     * → Linked devices, never automatic; default [DeviceMode.HUB], so
     * every existing install stays a phone. Persisted by enum NAME
     * (`app.mode`); an unknown name reads back as [DeviceMode.HUB].
     */
    val mode: DeviceMode = DeviceMode.HUB,
    val appearance: Appearance = Appearance(),
    val conversations: ConversationSettings = ConversationSettings(),
    val sending: SendingSettings = SendingSettings(),
    val notifications: NotificationSettings = NotificationSettings(),
    val security: SecuritySettings = SecuritySettings(),
    val encryption: EncryptionSettings = EncryptionSettings(),
    val blocking: BlockingSettings = BlockingSettings(),
    val backup: BackupSettings = BackupSettings(),
    val advanced: AdvancedSettings = AdvancedSettings(),
    val smartActions: SmartActionSettings = SmartActionSettings(),
)

/**
 * Client mode — the two roles a device can play. [HUB] is the phone
 * that owns the SIM and the message store; [CLIENT] is a tablet or
 * SIM-less phone linked to a hub over the LAN, showing the hub's
 * messages and sending through it.
 *
 * ⚠️ Persisted BY NAME (`app.mode`): add a mode, never rename or
 * remove one. An unknown name — an older version reading a newer
 * value — falls back to [HUB] (`SettingsRepository.enumOr`).
 */
enum class DeviceMode { HUB, CLIENT }

data class Appearance(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    // Round 19 — OFF by default: dynamic colours re-derive the palette from
    // the wallpaper, so they only apply when the user turns them on. (The old
    // default was `true`, from when the toggle was a no-op; the stored key
    // changed with it — see `SettingsRepository.K.dynamicColors`.)
    val dynamicColors: Boolean = false,
    val customAccentArgb: Int? = null,
    val textScale: TextScale = TextScale.MEDIUM,
    val density: ListDensity = ListDensity.STANDARD,
    val amoledTrueBlack: Boolean = false,
    /**
     * Glass bars — the gradient-feathered header/composer bars
     * over the thread background. ON by default; OFF paints the
     * bars solid with no feather. Local-only: like
     * the theme and AMOLED choices it is never synced to a
     * linked device (each device keeps its own look). Set in
     * Settings → Appearance. Persisted
     * (`appearance.glassBars`).
     */
    val glassBars: Boolean = true,
    /**
     * Message effects — the keyword celebration overlays in a
     * conversation (fireworks, birthday, valentine, good
     * morning/night, Easter). ON by default; OFF never plays
     * them. Local-only like [glassBars]: never synced to a
     * linked device. Set in Settings → Appearance. Persisted
     * (`appearance.messageEffects`). The system reduce-motion
     * switch still suppresses them when this is on.
     */
    val messageEffects: Boolean = true,
)

/**
 * Feedback round 4 (2026-11-07) — `DARK_TECH` is removed: Settings offers System,
 * Light and Dark only. A stored `DARK_TECH` value falls back to [SYSTEM] at read
 * time (`SettingsRepository.enumOr` returns the default for an unknown name), which
 * is the same dark-or-light behaviour it produced — DarkTech always resolved onto
 * the Dark scheme (see `RelayTheme`).
 */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * Taille du texte des messages (Réglages → Apparence). Le coefficient de chaque cran vit côté
 * interface (`ui/theme/MessageTextSize.kt`), qui seul sait ce qu'il agrandit.
 *
 * ⚠️ Persisté PAR SON NOM (`appearance.textScale`) : on ajoute un cran, on n'en renomme ni n'en
 * retire aucun. Un nom inconnu — une version plus ancienne qui lit `XXL` — retombe sur [MEDIUM]
 * (`SettingsRepository.enumOr`), sans planter.
 *
 * 2026-10-29 — `XXL` ajouté pour une demande d'utilisateur malvoyant : le cran le plus haut
 * restait trop proche du texte normal. Jusque-là ce réglage était FANTÔME (persisté, restauré,
 * jamais affiché ni appliqué — relevé par l'audit du 2026-08-03).
 */
enum class TextScale { XS, S, MEDIUM, L, XL, XXL }
enum class ListDensity { COMFORT, STANDARD, COMPACT }

data class ConversationSettings(
    val sortMode: SortMode = SortMode.DATE,
    // Two preview lines (was 1): the list shows more of each message.
    val previewLines: Int = 2,
    val showAvatars: Boolean = true,
    /**
     * Whether address-book contact photos/names override a
     * peer's pushed Relay profile photo/name. ON (default)
     * preserves the historical precedence; OFF lets the Relay
     * profile win where available, with the address book as
     * fallback. Synced as a display setting.
     */
    val useAddressBookPhotos: Boolean = true,
    /**
     * Whether link preview cards may fetch page metadata/images
     * for URLs in messages. ON preserves the historical behaviour;
     * OFF hides cards and stops preview network fetches. Synced
     * with the other linked-device settings; shown under Security
     * & privacy because fetching contacts the linked site.
     */
    val linkPreviewsEnabled: Boolean = true,
    /**
     * Round 12 — whether the category tab row shows on the main screen.
     * Toggled in Settings → Appearance. When OFF the list shows every
     * conversation unfiltered and no tab row is rendered.
     */
    val showCategories: Boolean = true,
    /**
     * One toggle for both extra tabs (Kristin 2026-12-13):
     * whether Vault and Scheduled show even while empty. OFF
     * by default. Non-empty tabs auto-show regardless — for
     * Pro each on its own content; on Free either one having
     * content shows both (the Vault tab is the upgrade push).
     * Synced as a display setting, like [showCategories], so
     * phone, tablet and desktop agree.
     */
    val showVaultScheduledWhenEmpty: Boolean = false,
    val signature: String? = null,
    /**
     * Round 11 — categories whose messages do not trigger a notification.
     * Toggled from a tab's long-press or from Settings → Notifications.
     * Persisted by enum NAME (`conv.mutedCategories`); unknown names are
     * dropped at read time, like every other stored enum.
     */
    val mutedCategories: Set<MessageCategory> = emptySet(),
    /**
     * Round 62 — categories whose messages are auto-deleted 24
     * hours after arrival (the tab long-press sheet's toggle).
     * Toggled per category; persisted by enum NAME
     * (`conv.autoDelete24hCategories`); unknown names are dropped
     * at read time, like every other stored enum. The purge itself
     * lives in [com.relay.sms.system.scheduler.TelephonySyncWorker]
     * and reuses the auto-delete recipe ([ConversationEraser
     * .purgeHistoryInConversations]): starred messages stay exempt
     * and the vault stays excluded, like the global retention.
     */
    val autoDelete24hCategories: Set<MessageCategory> = emptySet(),
    /**
     * Round 13 — the category tab the user last selected (`null` = All).
     * Persisted by enum NAME (`conv.selectedCategory`); an unknown name
     * reads back as `null` (All), like every other stored enum. UI state
     * only — there is no Settings row for it.
     */
    val selectedCategory: MessageCategory? = null,
    /**
     * Round 64 — the custom category tab the user last selected
     * (`null` = no custom tab selected). Persisted by id
     * (`conv.selectedCustomCategoryId`); an id whose category no
     * longer exists reads back as no selection (All). Mutually
     * exclusive with [selectedCategory]: selecting a custom tab
     * clears the built-in one, and vice versa. UI state only — no
     * Settings row.
     */
    val selectedCustomCategoryId: Long? = null,
    /**
     * Round 64 — the custom categories whose messages do not trigger
     * a notification, by custom category id. The twin of
     * [mutedCategories] for user-created categories (the enum set
     * cannot hold them). Persisted by id
     * (`conv.mutedCustomCategoryIds`).
     */
    val mutedCustomCategoryIds: Set<Long> = emptySet(),
    /**
     * Round 64 — the custom categories whose messages are auto-deleted
     * 24 hours after arrival, by custom category id. The twin of
     * [autoDelete24hCategories] for user-created categories. Persisted
     * by id (`conv.autoDelete24hCustomCategoryIds`); the purge itself
     * lives in [com.relay.sms.system.scheduler.TelephonySyncWorker].
     */
    val autoDelete24hCustomCategoryIds: Set<Long> = emptySet(),
    /**
     * Round 67 — the user-chosen display names for the built-in
     * filter categories ([MessageCategory]), by enum. A rename
     * changes ONLY the display name: the classifier still files
     * the conversation under the enum, so renaming OTP to
     * "Codes" never changes which conversations land there.
     * Persisted by enum name (`conv.builtinCategoryNames`,
     * entries `NAME=display`); unknown names are dropped at read
     * time, like every other stored enum. Absent = the default
     * label from the strings.
     */
    val builtinCategoryNames: Map<MessageCategory, String> = emptyMap(),
    /**
     * Round 67 — the user's category order for the Categories
     * management screen, as storage keys (`builtin:NAME` for a
     * built-in filter category, `custom:<id>` for a user-created
     * one). The list covers BOTH kinds, so built-ins sort
     * alongside customs; the tab row keeps its two groups
     * (built-ins first, then customs) but each group follows this
     * order. Keys for deleted custom categories are dropped at
     * merge time, and categories missing from the list (built-ins
     * on first run, a newly created custom) append at the end in
     * enum / creation order — so the existing custom order is
     * preserved. Persisted comma-joined (`conv.categoryOrder`).
     */
    val categoryOrder: List<String> = emptyList(),
    /**
     * Categories overhaul — the user-chosen colours for the
     * built-in categories, by enum (the custom categories carry
     * theirs on their row). ARGB, like a custom category's
     * `colorArgb`; absent = the theme colours. Persisted by enum
     * name (`conv.builtinCategoryColors`, entries `NAME=argb`).
     */
    val builtinCategoryColors: Map<MessageCategory, Int> = emptyMap(),
    /**
     * Categories overhaul — category storage keys
     * (`builtin:NAME` / `custom:<id>`, the [categoryOrder]
     * alphabet) whose view shows ONLY unread conversations.
     * Persisted as a string set (`conv.categoryOnlyUnread`).
     */
    val categoryOnlyUnreadKeys: Set<String> = emptySet(),
    /**
     * Categories overhaul — category storage keys whose view
     * HIDES muted conversations (the details editor's "Include
     * muted" switched off; absent = muted chats show, the
     * historical behaviour). Persisted as a string set
     * (`conv.categoryHideMuted`).
     */
    val categoryHideMutedKeys: Set<String> = emptySet(),
    /**
     * Categories overhaul — conversations explicitly EXCLUDED
     * from a category, by category storage key: kept out of that
     * category's view even when the classifier or a filter rule
     * files them there (an empty explicit assignment cannot say
     * that — it falls back to the classifier). Persisted as
     * `key=id,id` entries (`conv.categoryExcluded`).
     */
    val categoryExcludedConversationIds: Map<String, Set<Long>> = emptyMap(),
    /**
     * Contacts-permission fix — the user dismissed the "names and
     * photos need the contact permission" banner on the conversation
     * list. Persisted (`conv.contactsBannerDismissed`) so the banner
     * never nags again across launches. A later grant hides the
     * banner by the permission check instead; a later revoke after a
     * dismissal stays dismissed (the compose screen still shows its
     * own refused-contacts row). UI state only — no Settings row.
     */
    val contactsBannerDismissed: Boolean = false,
    /**
     * The number under a conversation's name when two conversations
     * share a contact name (the v1.23.x disambiguation). OFF by
     * default — most people never have two threads with the same
     * name, and the number under one row reads as a glitch.
     * Toggled in Settings → Appearance.
     */
    val showDuplicateNameNumber: Boolean = false,
)

/**
 * v1.28.8 (issue #17) — `PINNED_FIRST` est retiré : les conversations épinglées sont désormais en
 * tête dans TOUS les tris. Une valeur `PINNED_FIRST` encore enregistrée retombe sur [DATE] à la
 * lecture (`SettingsRepository.enumOr`), ce qui donne exactement l'ordre qu'elle produisait.
 */
enum class SortMode { DATE, UNREAD_FIRST }

/**
 * Round 64 — how long a verification-code message lives before it is
 * auto-deleted (Settings → Sending). The retention is a per-message
 * clock on the stored `date`: a code is deleted once it is older than
 * the chosen duration. `KEEP` never deletes. Persisted by name
 * (`send.verificationCodeRetention`); an unknown name reads back as
 * KEEP — a retention must never be invented by a bad read.
 */
enum class VerificationCodeRetention(val durationMs: Long?) {
    KEEP(null),
    MIN_15(15L * 60L * 1_000L),
    HOUR_1(60L * 60L * 1_000L),
    HOURS_24(24L * 60L * 60L * 1_000L),
}

data class SendingSettings(
    val confirmBeforeBroadcast: Boolean = false,
    val convertToMmsAfterSegments: Int = 3,
    val mmsImageQuality: MmsImageQuality = MmsImageQuality.BALANCED,
    val deliveryReports: Boolean = true,
    /**
     * Chunked HD sending: an oversize sticker/photo/video to a Relay
     * (encrypted) peer splits across multiple MMS and reassembles
     * on arrival. Default ON; users on limited SMS/MMS plans can
     * turn it off, restoring compress/refuse. Settings → Sending.
     */
    val chunkedHdSending: Boolean = true,
    /**
     * Carrier-safe mode: auto-enabled by a fresh carrier
     * message-blocking notice. While on, only Relay's
     * automatic traffic pauses (presence, typing, read
     * receipts, probes, profile/avatar and similar machine
     * packets). It never turns off HD photos/videos or other
     * media the user explicitly sends. It turns itself off
     * when texting demonstrably works again or the cooldown
     * expires; the user can also turn it off manually.
     */
    val carrierSafeMode: Boolean = false,
    /**
     * Round 62 — delayed sending: seconds to hold a composer send
     * before it fires (0 = off, the send goes out immediately as
     * before). The hold reuses the scheduled-message path
     * (ScheduleMessageUseCase + WorkManager), so the message is
     * persisted and still fires if the app is killed inside the
     * window; the thread shows a "Sending in Xs" banner with Cancel
     * while it waits. Choices are 3 / 5 / 10 seconds, like the
     * reference app's delay window. Set in Settings → Sending.
     */
    val sendDelaySeconds: Int = 0,
    /**
     * Round 64 — verification-code retention: how long a message
     * containing a detected verification code lives before it is
     * auto-deleted ([VerificationCodeRetention.KEEP] = never delete,
     * the safe default — the user opts into deletion). The deletion
     * removes the message from Relay AND from the system SMS store
     * (via [com.relay.sms.data.repository.ConversationEraser]), so no
     * other SMS app can still show the code; starred codes stay
     * exempt and the Vault stays excluded. Set in Settings → Sending.
     */
    val verificationCodeRetention: VerificationCodeRetention = VerificationCodeRetention.KEEP,
    /**
     * Round 71 — voice message compatibility: when `true` the
     * recorder uses AMR-NB (8 kHz, 12.2 kbps) — the universally
     * accepted MMS voice codec — instead of the default AMR-WB
     * wideband (16 kHz, 12.65 kbps). For users whose carrier
     * rejects the wideband clips. Default `false` (better sound).
     * Set in Settings → Sending. Persisted
     * (`send.voiceCompatibleFormat`).
     */
    val voiceCompatibleFormat: Boolean = false,
    /**
     * Round 71 — voice message length limit: when `true` the
     * recorder stops automatically at 120 s / 280 KB, the old
     * hard caps. Default `false` (no limit — record until you
     * stop); a clip that grows past the carrier's 280 KB MMS cap
     * is refused at send time with a visible error instead of
     * being dropped silently. Set in Settings → Sending.
     * Persisted (`send.limitVoiceLength`).
     */
    val limitVoiceLength: Boolean = false,
    // v1.28.3 (F26) — `retryFailedAutomatically` RETIRE. C'etait un champ fantome, comme
    // `blockShortCodes` avant lui (v1.3.5) : affiche, persiste, restitue — et jamais lu par le
    // moindre code de production. `RetrySendUseCase` ne consulte aucun reglage, et son unique
    // appelant est un appui MANUEL sur une bulle en echec ; aucun worker de relance n'existe.
    //
    // Retire plutot que cable : le cabler reviendrait a ecrire une fonctionnalite d'envoi
    // automatique, avec ses risques propres — doublons factures, message reparti sans que
    // l'utilisateur le veuille. C'est une decision produit, pas une correction de defaut. Un
    // interrupteur qui ne fait rien est un mensonge ; le retirer coute moins que de le laisser.
    val defaultSubId: Int? = null,
    /**
     * v1.28.4 — **MMS de groupe** : un seul MMS adressé à tous les membres, et chaque réponse
     * revient au groupe (ce que font Google et Samsung Messages). Désactivé par défaut, décision
     * de Patrice du 2026-09-10 : le comportement historique — un message par destinataire —
     * reste celui de tous les utilisateurs existants, et un MMS a un coût selon le forfait.
     *
     * Activé, tout envoi depuis un groupe part en MMS, texte seul compris ; et un MMS reçu dont
     * l'en-tête porte plusieurs destinataires ouvre (ou retrouve) la conversation de groupe —
     * à condition que [userMsisdn] soit renseigné, faute de quoi on ne sait pas se retirer de
     * la liste. Cf. `GroupMmsMembers`.
     */
    val groupMms: Boolean = true,
    /**
     * v1.2.6 audit F4 — MSISDN saisi par l'utilisateur quand la détection automatique via
     * `SubscriptionManager.getActiveSubscriptionInfoForSubscriptionId(subId).number` retourne
     * `null` (Free Mobile FR, MVNO, certaines configs Samsung One UI). Utilisé par
     * `MmsSentReceiver.finalizeFromAddress` pour remplacer le placeholder `"insert-address-token"`
     * de la row FROM dans `content://mms` après dispatch réussi.
     *
     * `null` = pas configuré ; on tente la détection auto puis on laisse le placeholder.
     */
    val userMsisdn: String? = null,
    /**
     * v1.3.1 — quand `true` (défaut), poser une réaction emoji sur un message reçu envoie
     * automatiquement un SMS au correspondant afin qu'il sache que vous avez réagi
     * (forme textuelle Apple `Liked "…"` par défaut). Quand `false`, la réaction
     * reste strictement locale (badge visible uniquement dans Relay).
     *
     * Le **changement** d'une réaction (A → B) envoie le nouvel emoji et le
     * **retrait** envoie `Removed a like from "…"` : le correspondant voit
     * l'état final, sans quoi il garderait une réaction retirée.
     */
    val sendReactionsToRecipient: Boolean = true,
    /**
     * v1.3.6 (legacy) — flag boolean conservé pour rétro-compat DataStore. Supplanté
     * en v1.8.0 par [reactionFormat] qui propose 3 options. Migration côté
     * [com.relay.sms.data.local.datastore.SettingsRepository] : pour un user
     * existant, `reactionEmojiOnly=true` → `reactionFormat=EMOJI_ONLY`, `false` →
     * `reactionFormat=TAPBACK_EN` (l'ancien défaut). Pour les nouveaux users, le
     * défaut est désormais `READABLE_FR`. La valeur reste écrite à chaque persist
     * pour ne pas perdre la rétro-compat si un downgrade vers v1.7.x se produit.
     */
    val reactionEmojiOnly: Boolean = false,
    /**
     * v1.8.0 (bug 5 fix) — format du SMS envoyé au correspondant lors d'une réaction
     * emoji. Quatre options exposées dans Settings → Envoi → "Format des réactions" :
     *
     *   - [ReactionFormat.IOS_TAPBACK] (défaut) : `Liked "aperçu"`. Forme
     *     textuelle Apple, lisible par tout destinataire et affichée comme
     *     badge natif par iPhone (texte), Google Messages et Relay.
     *     Guillemets droits ASCII : contrairement aux `«»` de
     *     [ReactionFormat.EMOJI_WITH_QUOTE], ils survivent aux transcodages
     *     opérateur (les `«»` arrivaient en `<<>>` côté correspondant).
     *   - [ReactionFormat.EMOJI_WITH_QUOTE] : `"❤️ «aperçu»"`.
     *     Compact + contexte préservé. Le destinataire voit l'emoji ET le
     *     bout de message d'origine. Pas de phrase parasite. Pattern proche
     *     de l'expérience Tapback mais plus court et indépendant de la langue.
     *   - [ReactionFormat.READABLE_FR] : `"J'ai réagi par ❤️ à : «aperçu»"`.
     *     Format français lisible que tout destinataire Android francophone
     *     comprend immédiatement. Décodé par Relay (regex FR) pour afficher
     *     la bulle de réaction native. Default v1.8.0–v1.14.3.
     *   - [ReactionFormat.TAPBACK_EN] : `"Reacted ❤️ to «aperçu»"`. Format
     *     Apple/Google Tapback détecté nativement par iMessage (iPhone) et
     *     Google Messages récent qui l'affichent comme une bulle réaction
     *     visuelle attachée au message d'origine. Conserve la compat iPhone.
     *   - [ReactionFormat.EMOJI_ONLY] : `"❤️"` seul. Plus propre sur apps SMS
     *     legacy mais le destinataire perd tout contexte du message d'origine.
     *
     * v1.14.4 — défaut changé `READABLE_FR` → `EMOJI_WITH_QUOTE` (demande user).
     * Défaut changé `EMOJI_WITH_QUOTE` → `IOS_TAPBACK` : les `«»` du format
     * précédent étaient déformés en `<<>>` par les opérateurs, le destinataire
     * voyait `👍<<Hi>>` au lieu d'une réaction. Les users existants sur
     * `EMOJI_WITH_QUOTE` sont migrés une fois (voir
     * [AdvancedSettings.reactionFormatMigreIosTapback]) ; les autres choix
     * explicites sont conservés.
     * Les users existants conservent leur choix (DataStore persiste). Seuls les
     * NOUVEAUX installs voient le nouveau défaut.
     */
    val reactionFormat: ReactionFormat = ReactionFormat.IOS_TAPBACK,
    /**
     * v1.8.1 — nom personnel à inclure dans les SMS de réaction sortants
     * (format `"<Nom> a réagi par ❤️ à votre message : «…»"`). Pour aider
     * le destinataire à identifier l'auteur de la réaction de manière
     * explicite, en plus du nom de contact que son app SMS affiche déjà.
     *
     *  - `null` ou chaîne vide → résolution automatique via
     *    `ContactsContract.Profile` (le "moi" Android, si l'utilisateur a
     *    renseigné son profil dans Contacts). Si Profile est absent / vide,
     *    fallback au format anonyme `"Réagi par ❤️ à votre message : «…»"`.
     *  - chaîne non-vide → override explicite, utilisé tel quel (priorité
     *    sur Profile).
     *
     *  Saisissable depuis Settings → Envoi → "Mon nom dans les réactions".
     *  Cappé à 40 caractères au save pour rester dans 1 segment UCS-2 même
     *  avec un emoji multi-codepoint et un preview de message d'origine.
     */
    val senderDisplayName: String? = null,
    /**
     * v1.21.0 — indicatif pays par défaut (ISO 3166-1 alpha-2, ex. `"FR"`, `"LU"`) utilisé
     * pour convertir les numéros **nationaux** (`06…`) au format international E.164 **avant
     * l'envoi**, via [com.relay.sms.data.sms.PhoneNumberWireFormatter].
     *
     *  - `null` / vide = **Auto** : on utilise le pays de la SIM (comportement par défaut).
     *  - valeur explicite = **override** : indispensable quand la SIM est étrangère mais que
     *    les contacts sont enregistrés en national d'un autre pays. Ex. amie avec une SIM 🇱🇺
     *    qui écrit à des contacts français `06…` : régler `FR` fait envoyer `+33…` et les SMS
     *    arrivent enfin. Sans override, `06…` sur SIM 🇱🇺 est ininterprétable → non routable.
     *
     * N'affecte QUE l'adresse sur le fil ; le stockage, le fil de discussion et l'affichage
     * gardent la forme brute saisie par l'utilisateur.
     */
    val defaultRegionIso: String? = null,
) {
    /**
     * HD actually available (Kristin 2026-12-29, reversing
     * 2026-12-15): Carrier-safe pauses HD sends along with
     * Relay extras during a carrier cooldown. Normal SMS/MMS
     * texts are untouched — only the chunked-HD path gates.
     */
    val effectiveChunkedHdSending: Boolean
        get() = chunkedHdSending && !carrierSafeMode
}

enum class MmsImageQuality { HIGH, BALANCED, ECONOMY }

/**
 * v1.28.3 (audit global D-01, D-03) — cinq champs retirés : `vibrate`, `vibratePattern`,
 * `defaultSoundUri`, `ledColorArgb`, `bubbles`. Aucun code ne les lisait : sur Android 8+, le
 * son, la vibration et la LED appartiennent au CANAL, figés à sa création, et l'utilisateur les
 * règle dans les paramètres système. Le toggle « Vibrer » était le plus grave des cinq — exposé
 * dans les Réglages, accepté, persisté, sans le moindre effet (le motif de F26). Les quatre
 * autres n'avaient même pas d'écran. `ConversationSettings.groupArchived` et
 * `AdvancedSettings.mmsRoamingAutoDownload` sont partis pour la même raison.
 */
data class NotificationSettings(
    val enabled: Boolean = true,
    val style: NotificationStyle = NotificationStyle.HEADS_UP,
    val previewMode: PreviewMode = PreviewMode.ALWAYS,
    val inlineReply: Boolean = true,
)

enum class NotificationStyle { BANNER, HEADS_UP, SILENT }
enum class PreviewMode { ALWAYS, WHEN_UNLOCKED, NEVER }

data class SecuritySettings(
    val lockMode: LockMode = LockMode.OFF,
    val autoLockDelay: AutoLockDelay = AutoLockDelay.ONE_MINUTE,
    val flagSecure: Boolean = false,
    // Feedback round 4 (2026-11-07) — FLAG_SECURE ("Hide preview in Recents") is
    // OFF by default at Kristin's request, so fresh installs can take screenshots
    // out of the box. The toggle stays in Settings for anyone who wants it on.
    // Existing installs keep their stored value; only the default changed.
    val lockVaultOnLeave: Boolean = true,
    val panicCodeEnabled: Boolean = false,
    /**
     * v1.9.0 — config du Safety call (opt-in, désactivé par défaut).
     * Voir [com.relay.sms.domain.safetycall.SafetyCallConfig] pour le
     * détail des champs et de la sémantique. Stocké dans DataStore via 5
     * clés indépendantes (cf. K.safetyCall*) plutôt qu'un blob JSON sérialisé,
     * pour rester lisible/debugable et permettre des migrations partielles
     * sans schéma. La liste [SafetyCallContact] est stockée en format
     * pipe-separated via `SafetyCallContactCodec` (dans `:data`) (seule structure complexe).
     */
    val safetyCall: com.relay.sms.domain.safetycall.SafetyCallConfig =
        com.relay.sms.domain.safetycall.SafetyCallConfig(),
    /**
     * v1.10.0 — config du Mode urgence (opt-in, désactivé par défaut).
     * Voir [com.relay.sms.domain.emergency.EmergencyConfig]. Réutilise
     * les contacts de [safetyCall] (pas de liste séparée). Stocké dans
     * DataStore via 4 clés flat (cf. K.emergency*).
     */
    val emergency: com.relay.sms.domain.emergency.EmergencyConfig =
        com.relay.sms.domain.emergency.EmergencyConfig(),
    /**
     * v1.12.0 — Raccourci urgence en notification persistante. Quand `true`,
     * Relay pose une notif `IMPORTANCE_LOW` (silencieuse, persistante)
     * visible sur l'écran verrouillé avec 2 actions :
     *  - "URGENCE" → déclenche [TriggerEmergencyUseCase] directement
     *  - "112" → ouvre le composeur téléphone pré-rempli (ACTION_DIAL)
     *
     * Désactivé par défaut. Opt-in via Settings → Mode urgence. Nécessite
     * `emergency.enabled = true` pour avoir un sens (sinon le bouton URGENCE
     * tape dans le vide). Le canal `CHANNEL_EMERGENCY_SHORTCUT` est posé
     * avec `VISIBILITY_PUBLIC` pour l'affichage lock-screen.
     */
    val emergencyShortcutEnabled: Boolean = false,
    /**
     * v1.12.0 — action "police" dans la notification raccourci lock-screen.
     * Désactivée par défaut : le 112 couvre déjà police + secours + pompiers
     * dans toute l'UE, et une action de plus sur l'écran verrouillé se paie.
     * v1.28.12 — le numéro n'est plus le 17 français mais celui du pays où le
     * téléphone est enregistré ([EmergencyNumbers]), et ce réglage ne gouverne
     * PLUS la tuile police de l'écran Urgence, qui suit le pays quoi qu'il arrive.
     */
    val emergencyCallPoliceEnabled: Boolean = false,
    /**
     * v1.13.0 — PIN distinct pour le coffre (second-factor). Quand ON, l'entrée
     * dans `VaultScreen` est gated derrière la saisie d'un PIN dédié (hash
     * séparé du PIN d'app), même si l'app principale est déjà déverrouillée.
     * Pratique pour ceux qui partagent leur PIN d'app à un proche mais veulent
     * garder le coffre privé.
     *
     * Default `false` : opt-in pour ne pas changer la UX existante. Le hash
     * vit dans [com.relay.sms.data.local.datastore.SecurityStore], cette
     * clé n'est que le flag déclaratif "feature active oui/non".
     */
    val vaultPinEnabled: Boolean = false,
    /**
     * v1.14.0 — comportement des boutons 112 / 17 (EmergencyScreen + notif
     * lock-screen raccourci). Deux niveaux :
     *   - [EmergencyCallBehavior.DIALER_ONLY] (DEFAULT) : ACTION_DIAL ouvre le
     *     composeur pré-rempli, l'user confirme l'appel manuellement.
     *     Aucune permission, zéro risque de pocket-dial.
     *   - [EmergencyCallBehavior.HOLD_3S_DIRECT_CALL] : maintenir le bouton
     *     3 secondes déclenche un appel direct via CALL_PHONE permission.
     *     Pour situations vraiment critiques où chaque seconde compte.
     *     Anneau de progression visible (anti-déclenchement accidentel).
     *
     * Niveau 2 (tap unique → call direct) volontairement non implémenté
     * v1.14.0 : risque pocket-dial trop élevé pour gain marginal.
     */
    val emergencyCallBehavior: EmergencyCallBehavior = EmergencyCallBehavior.DIALER_ONLY,
    /**
     * v1.14.0 — opt-in du SMS "Je vais bien" envoyé aux contacts SafetyCall
     * quand l'user appuie sur le bouton kill-switch. Default `true` (assume
     * que l'user veut rassurer ses contacts), désactivable.
     */
    val sendIAmOkSmsOnReset: Boolean = true,
    /**
     * v1.11.0 — Sujet 3 anti-smishing : active la détection locale d'arnaque
     * (URL raccourcies, mots d'urgence, numéros premium, typosquatting) et
     * l'affichage d'un bandeau rouge "⚠️ Possiblement frauduleux" sous les
     * messages reçus suspects. Opt-in par défaut (valeur ajoutée significative
     * face à la vague de smishing FR 2024-2025), désactivable dans Settings →
     * Sécurité si l'user trouve les faux positifs gênants.
     */
    val smishingDetectionEnabled: Boolean = true,
    /**
     * Profondeur de l'auto-nettoyage : NULL ou 0 = désactivé, sinon nombre de jours
     * au-delà duquel les messages sont effacés. L'auto-nettoyage tourne au plus une fois
     * par mois (voir [lastAutoPurgeAt]) ; le bouton "Effacer maintenant" du dialog
     * applique la même profondeur sans toucher au cycle auto.
     */
    val autoDeleteOlderThanDays: Int? = null,
    /**
     * Timestamp epoch ms du dernier passage de l'auto-nettoyage (manuel ou auto). NULL =
     * jamais. Le worker compare `now - lastAutoPurgeAt >= AUTO_PURGE_INTERVAL_MS`
     * (30 jours) avant de re-purger, pour éviter le spam toutes les 12 h.
     */
    val lastAutoPurgeAt: Long? = null,
    /**
     * v1.28.2 — une purge du coffre lancée par la porte « PIN oublié » a déjà échoué.
     *
     * # Pourquoi cet état existe, et pourquoi il est PERSISTANT
     *
     * Depuis la v1.28.1, le PIN n'est retiré que sur un coffre démontrablement vide, et la
     * conversation dont la copie système a résisté est CONSERVÉE. C'est la bonne règle tant que
     * l'échec est passager. Il ne l'est pas toujours : une sauvegarde restaurée d'avant la
     * v1.27.10 recopiait les `telephony_uri` du téléphone SOURCE, si bien qu'un message peut
     * porter durablement une liaison qui désigne, ici, un AUTRE message. Le garde d'identité
     * refuse alors d'y toucher — correctement — et chaque nouvel essai reproduit le même refus.
     * L'utilisateur qui a oublié son PIN n'a plus aucune issue : une porte de sortie qui ne
     * s'ouvre jamais n'en est pas une.
     *
     * Ce drapeau ouvre, **au second échec seulement**, une sortie assumée : vider quand même et
     * retirer le PIN, en disant ce qui subsistera. Le premier échec ne la propose pas, pour ne
     * pas offrir l'option dégradée sur une panne passagère — rôle SMS momentanément perdu, par
     * exemple — qu'un simple nouvel essai suffirait à lever.
     *
     * Il est **en base et non en mémoire** : sans cela, fermer l'application entre deux essais
     * ramènerait l'impasse, exactement comme la v1.28.1 a montré qu'un compteur en mémoire ne
     * survit pas à ce qu'on lui demande de survivre.
     */
    val vaultPurgeFailedOnce: Boolean = false,
    /**
     * Lost phone (Pro, Kristin 2026-12-28) — when ON, an incoming
     * plain SMS whose body exactly matches the secret phrase replies
     * to the sender with this phone's location. Only the flag lives
     * here; the phrase verifier (salted PBKDF2 hash, never plaintext)
     * and the last-trigger record live in `SecurityStore`, are never
     * synced to a linked device, and never leave the phone. Default
     * false (strict opt-in). A Pro lapse disables triggering even
     * while this stays true — see `LostPhonePolicy.decide`.
     */
    val lostPhoneEnabled: Boolean = false,
)

/**
 * Round 40 — end-to-end encryption discovery (Relay-to-Relay).
 */
data class EncryptionSettings(
    /**
     * Automatic Relay discovery (outbound probing only), OFF by
     * default (round 63 — opt-in). When ON, opening a 1:1 thread
     * or sending a 1:1 message sends a probe — a short data SMS
     * carrying our identity keys — so the session is usually live
     * before the user hits send. When OFF, this phone stops
     * SENDING probes; inbound handshakes stay fully active
     * (answering probes, receiving bundles, decrypting), so
     * encryption still starts when the other side initiates.
     * The default is OFF because the probe is NOT invisible: on
     * an iPhone a data SMS shows up as a garbled text, so
     * automatic probing is only for users who opt in — typically
     * users with no internet, for whom SMS discovery is the only
     * path. Toggled on the Encryption settings screen; read by
     * [com.relay.sms.e2e.E2eProbeManager].
     */
    val autoDiscoverRelayContacts: Boolean = false,
    /**
     * Round 62 — typing indicators (Relay-to-Relay, data SMS),
     * ON by default. A SENDING-ONLY toggle (round 72): when OFF
     * this phone does not send its own typing state — but it
     * still SHOWS incoming typing, like read receipts: turning
     * this off is about not broadcasting your own typing, not
     * about refusing to see theirs. Toggled on the Encryption
     * settings screen, next to automatic discovery; read by the
     * thread ViewModel's typing send gate (and by the typing
     * sender, via the thread ViewModel).
     */
    val typingIndicators: Boolean = true,
    /**
     * Round 67 — presence / last-active (Relay-to-Relay, data
     * SMS), ON by default. A SENDING-ONLY toggle (round 72),
     * like [typingIndicators]: when OFF this phone does not
     * broadcast its own activity — but it still SHOWS the
     * other person's presence and last-seen time. Toggled on
     * the Encryption settings screen, right below typing
     * indicators; read by the thread ViewModel's presence send
     * gate.
     *
     * Round 68 — read receipts are deliberately NOT covered by
     * this toggle: they have their own ([readReceipts]), per
     * Kristin's call for a separate toggle.
     */
    val presenceIndicators: Boolean = true,
    /**
     * Round 68 — read receipts (Relay-to-Relay, data SMS), ON by
     * default. A SEPARATE toggle from [presenceIndicators]:
     * when OFF this phone does not send read receipts — the
     * other side keeps showing "Delivered" for our reads. The
     * receive side is NOT gated here: a peer's receipt still
     * marks our outgoing messages read (turning this off is
     * about not reporting your own reads, not about refusing
     * to see theirs). Toggled on the Encryption settings
     * screen, right below presence; read by the thread
     * ViewModel's read-receipt gate.
     */
    val readReceipts: Boolean = true,
    /**
     * Avatar SMS fallback (Kristin, 2026-12-15), OFF by default:
     * when the avatar MMS fast path is unavailable or fails, the
     * thumbnail otherwise travels as ~27 SMS chunk segments per
     * peer (up to ~71) — heavy against carrier SMS caps. OFF
     * means no avatar SMS chunks or SMS repair parts are sent;
     * the name/profile packet and the avatar MMS still go out,
     * and receiving avatars is unchanged. ON restores the SMS
     * chunk fallback. Toggled on the Encryption settings screen.
     */
    val avatarSmsFallback: Boolean = false,
    /**
     * Direct extras (WebRTC measurement slice, 2026-12-26), ON
     * by default: typing, presence and read receipts may travel
     * over a direct phone-to-phone internet connection instead
     * of SMS when both phones support it. The connection is
     * direct, so the contact can see the IP address it comes
     * from — with a VPN, the VPN's exit address. OFF means
     * never connect directly. Toggled in Settings
     * → Sending → Relay only, next to typing/presence/read.
     * A 1:1 encrypted text may also ride an already-open
     * connection (Slice 1, ack or encrypted-SMS fallback);
     * media and group messages are unaffected either way.
     */
    val directExtras: Boolean = true,
    /**
     * SMS fallback for extras (2026-12-26), OFF by default:
     * when no direct connection is available (or
     * [directExtras] is off), typing/presence/read extras are
     * skipped instead of spending carrier SMS segments. ON
     * restores the historical behaviour — extras go by SMS
     * and each one consumes text segments. Toggled in
     * Settings → Sending → Relay only, below [directExtras].
     * User messages are never skipped either way: a 1:1
     * text that cannot travel directly always falls back to
     * encrypted SMS, whatever this toggle says.
     */
    val smsFallbackExtras: Boolean = false,
    /**
     * Plaintext system storage (Kristin, 2026-12-29), ON by
     * default: encrypted texts also leave a readable copy in
     * Android's SMS storage, so switching to another SMS app
     * keeps the conversation readable instead of encoded
     * fragments. The text still travels encrypted; the copy
     * on the phone is readable by the default SMS app. OFF
     * keeps only the encoded fragments in system storage.
     * Vault conversations never get a readable copy either
     * way: move-in scrubs them, move-out restores them only
     * when this is ON. Toggled in Settings → Encryption
     * (moved from Sending → Relay only, 2026-12-30).
     */
    val plaintextSystemStorage: Boolean = true,
)

enum class LockMode { OFF, PIN, PATTERN, BIOMETRIC }
enum class AutoLockDelay { IMMEDIATE, FIFTEEN_SECONDS, ONE_MINUTE, FIVE_MINUTES, NEXT_LAUNCH }

/**
 * v1.14.0 — comportement des boutons 112 / 17 dans EmergencyScreen.
 * Voir [SecuritySettings.emergencyCallBehavior] pour le KDoc.
 */
enum class EmergencyCallBehavior { DIALER_ONLY, HOLD_3S_DIRECT_CALL }

data class BlockingSettings(
    val blockUnknown: Boolean = false,
    // v1.3.5 G6 audit fix — `blockShortCodes` retiré (champ fantôme : aucun caller
    // ne le lisait pour filtrer les short codes côté SmsDeliverReceiver, et l'UI
    // ne l'exposait pas. Si la feature est re-demandée plus tard, ré-implémenter
    // proprement via une colonne `BlockedNumberEntity.scope` plutôt qu'un boolean
    // global. La clé DataStore reste lue pour migration (sera supprimée v1.3.6+).
)

/**
 * v1.26.1 (audit F5) — la sauvegarde AUTOMATIQUE a été retirée, sur décision explicite.
 *
 * Elle était morte à trois niveaux indépendants : `BackupWorker` n'était jamais mis en file,
 * aucun écran ne réglait la fréquence ni le dossier de destination, et `runScheduledBackup`
 * refusait de toute façon le format `.smsbk` — le format par défaut — faute de phrase secrète
 * disponible pour un travail de fond. La rendre réelle aurait exigé de persister un secret de
 * chiffrement sur l'appareil ; l'alternative, sauvegarder en XML non chiffré, aurait été une
 * régression de confidentialité. La fonctionnalité part donc entièrement, plutôt que de rester
 * une promesse latente.
 *
 * Sont supprimés avec elle : `autoBackup` + l'enum `AutoBackupFrequency`, `destinationUri`,
 * `keepLast`, `format` + l'enum `BackupFormat` (dont l'unique consommateur était le chemin
 * planifié), `runScheduledBackup`, `writeXmlCompat` et `BackupWorker`.
 *
 * **La sauvegarde MANUELLE, elle, est intacte** : `writeSmsbk` / `readSmsbk` depuis l'écran
 * Sauvegarde, restauration comprise.
 */
data class BackupSettings(
    val encrypt: Boolean = true,
)

data class AdvancedSettings(
    // v1.28.12 (audit B2) — `isDefaultSmsApp` a été SUPPRIMÉ. Il était écrit et relu par
    // `SettingsRepository`, et par personne d'autre : RIEN ne l'a jamais mis à jour, il valait
    // donc `false` à vie, y compris sur un téléphone où l'application TIENT le rôle. Le rôle se
    // demande au système, au moment où la question se pose — `DefaultSmsAppManager.isDefault()`,
    // qui est ce que l'écran des conversations utilise déjà.
    /**
     * Highest `Telephony.Sms._ID` we have already mirrored into our Room DB. Maintained by the
     * [com.relay.sms.data.sync.TelephonySyncManager] — it queries `content://sms` with
     * `_ID > lastSyncedSmsId` to read only new rows, which keeps every open instant (no full
     * scan after the first run). `0L` means "never synced yet", so the first sync after a
     * fresh install copies everything.
     */
    val lastSyncedSmsId: Long = 0L,
    /**
     * v1.27.2 (audit Codex du 2026-08-05, P-10) — `true` une fois qu'un import MMS a été mené
     * **jusqu'à sa dernière page**.
     *
     * # Le défaut que ce marqueur ferme
     *
     * L'import MMS se déclenchait sur `isFirstRun || !hasAnyMms`, c'est-à-dire sur une preuve
     * indirecte : « la base contient au moins un MMS ». Or il écrit **page par page**. Une
     * exception après la première page laissait donc :
     *  - `hasAnyMms = true` — grâce à cette seule page ;
     *  - `isFirstRun = false` dès que le curseur SMS avançait, ce qui suit immédiatement.
     *
     * `needsMmsImport` devenait faux et **les pages restantes n'étaient jamais relues**.
     * L'historique MMS restait durablement amputé : les messages sont toujours dans le
     * fournisseur Android, mais l'application ne les réimportait plus sans remise à zéro externe.
     *
     * Le marqueur est posé **après** la dernière page, jamais avant. Une interruption — annulation
     * comprise — le laisse à `false`, et la passe suivante rejoue l'import en entier. C'est sans
     * risque : l'insertion est idempotente (`telephony_uri` UNIQUE + `IGNORE`).
     *
     * ⚠️ Les installations existantes n'ont pas ce marqueur : elles rejouent donc **une** passe
     * complète de validation au prochain démarrage. C'est exactement le rattrapage voulu pour
     * celles dont l'import s'était interrompu sans que rien ne le signale.
     */
    val mmsImportCompleted: Boolean = false,
    /**
     * Last observed default-SMS role state (`null` = never observed).
     * A `false -> true` transition means the user switched back to
     * Relay from another SMS app: messages that landed in the system
     * store while Relay was away must be imported (incremental
     * SMS+MMS pass from the away watermarks below, deduped by
     * telephony URI), because the SMS cursor may already sit
     * past rows that were skipped while away.
     */
    val lastKnownDefaultSmsApp: Boolean? = null,
    /**
     * Highest `content://mms` `_id` covered by a completed MMS
     * import pass. The MMS counterpart of [lastSyncedSmsId]: a
     * return import (default role regained) reads only MMS rows
     * past this watermark instead of re-walking the whole MMS
     * table. `0L` on installs that predate the watermark — the
     * sync manager then derives it from the highest mirrored MMS
     * URI once [mmsImportCompleted] is set.
     */
    val lastSyncedMmsId: Long = 0L,
    /**
     * Provider high-water marks snapshotted when Relay was
     * observed LOSING the default-SMS role (`null` = no away
     * period in progress). A return import re-reads from
     * `min(cursor, watermark)`: rows that landed while another
     * app held the role are caught even if a sync that ran while
     * away already advanced the cursor past them (blocked-filter
     * skips included), and dedupe by telephony URI makes the
     * small overlap harmless. Cleared after a completed return
     * import.
     */
    val awaySmsWatermark: Long? = null,
    val awayMmsWatermark: Long? = null,
    /**
     * v1.3.7 — `true` une fois que le splash de présentation a été vu (à la première
     * ouverture après install). Tant que `false`, l'ouverture de l'app passe par
     * [com.relay.sms.ui.screens.splash.SplashScreen] (logo scale+fade + tagline,
     * 3 s ou tap-to-skip), puis le flag est persisté et l'utilisateur n'est plus jamais
     * redirigé vers ce splash, y compris après une mise à jour. `Effacer données` depuis
     * les paramètres système ré-affiche le splash (comportement attendu : nouvelle "1ère
     * ouverture" du point de vue de l'utilisateur).
     */
    val splashShown: Boolean = false,
    /**
     * Onboarding permissions — the first-start setup sequence
     * (default SMS, import behind setup, explained contacts,
     * names/photos resolution, notifications) has resolved and
     * the conversation list may be revealed. Absent on an install
     * that already saw the splash reads as true (existing users
     * are never gated); a fresh install's splash dismissal writes
     * false explicitly so the gate survives process death.
     */
    val onboardingSetupCompleted: Boolean = false,
    /** The user tapped Import on onboarding step 2 (resume lands on progress, not the prompt). */
    val onboardingImportStarted: Boolean = false,
    /** The core SMS permission bundle was already requested once during setup. */
    val onboardingCoreSmsAsked: Boolean = false,
    /** POST_NOTIFICATIONS was already requested once (never re-asked after denial). */
    val notificationsPermissionAsked: Boolean = false,
    /**
     * v1.8.0 (post-audit fix unread badges) — migration one-shot pour purger
     * l'état legacy v1.7.1 : au 1er cold-start v1.8.0, on RESET tous les
     * `conversations.unread_count` à 0 ET on marque tous les `messages.read`
     * INCOMING à 1 (pour aligner Room sur la réalité — le user a très
     * probablement déjà lu ces messages dans une autre app ou les considère
     * comme lus). Sans cette purge, les badges hérités de v1.7.1 (compteurs
     * inflated + flag `read=0` désynchronisé du système) persistent
     * indéfiniment et ne se cleanent jamais — le simple recompute SQL ne
     * suffit pas car il s'appuie sur `messages.read` qui est lui-même
     * désynchronisé.
     *
     * `true` une fois la migration faite. Les futurs SMS live arrivent
     * ensuite via `SmsDeliverReceiver` avec `read=false` + `unread_count++`
     * normalement — comportement préservé pour la vraie nouveauté.
     */
    val unreadResetV180: Boolean = false,
    /**
     * v1.22.x — flag de complétion de la dédup des conversations du même numéro
     * ([com.relay.sms.data.repository.ConversationMirror.dedupeSameNumberConversations]).
     * Posé à `true` une fois la base propre (aucun doublon restant) pour ne plus re-scanner à
     * chaque cold-start. Même pattern que `unreadResetV180`.
     */
    val dedupSameNumberV1230: Boolean = false,
    /**
     * v1.14.7 — flag de migration one-shot pour rapatrier les attachments MMS reçus
     * de `cacheDir/mms_incoming/` (volatile, peut être purgé par Android Storage
     * Manager ou par "Effacer le cache" Réglages → Apps) vers
     * `filesDir/mms_attachments/` (persistant, ne disparaît qu'avec un wipe app).
     * Avant ce fix, les MMS audio/image/vidéo reçus disparaissaient silencieusement
     * quand Android nettoyait le cache, laissant des `AttachmentEntity.localUri`
     * Room pointant vers des fichiers absents → bulle audio cassée affichant le
     * nom de fichier en fallback. Migration cold-start idempotente.
     */
    val attachmentsMovedToFilesDirV147: Boolean = false,
    /**
     * v1.24.0 — court-circuit global des migrations one-shot qui ouvrent la base
     * ([com.relay.sms.system.startup.StartupMigrations]).
     *
     * Chaque migration garde son propre flag comme **source de vérité** ([unreadResetV180],
     * [attachmentsMovedToFilesDirV147], [dedupSameNumberV1230]). Ce flag n'est qu'une optimisation :
     * il est posé UNIQUEMENT lorsque les trois sont déjà à `true`, et il permet alors au cold-start
     * suivant de sortir sans ouvrir SQLCipher du tout — le vrai gain, puisqu'une install à jour ne
     * fait plus aucun travail de migration. Sûr par construction : il ne peut jamais sauter une
     * migration dont le flag individuel n'est pas encore posé.
     */
    val startupDbMigrationsDone: Boolean = false,
    /**
     * Feedback round 7 — version of the retroactive reaction reparse
     * ([com.relay.sms.data.repository.ConversationMirror
     * .reparseStoredReactions]) this install has run, so it never re-scans
     * on later cold starts. A versioned gate rather than a boolean: when a
     * later version folds a new shape (v2 added our OWN outgoing tapbacks,
     * imported from the sent box), installs that already ran v1 run once
     * more instead of keeping the old rows as text forever. Compare
     * against [REACTION_REPARSE_CURRENT_VERSION]; the stored value is
     * migrated from the legacy `advanced.reactionReparseDone` boolean
     * (`true` → 1) by `SettingsRepository`.
     */
    val reactionReparseVersion: Int = 0,
    /**
     * v1.24.0 — réparation one-shot des aperçus de conversation périmés par des suppressions de
     * message sous les versions ≤ 1.23.4 (qui ne recalculaient pas la ligne `conversations`).
     * `true` une fois la passe [com.relay.sms.data.local.db.dao.MessageDao.repairStaleConversationPreviews]
     * exécutée. Indépendant de [startupDbMigrationsDone] : doit tourner même sur une install déjà
     * migrée qui passe à 1.24.0.
     */
    val staleConversationPreviewsRepairedV1240: Boolean = false,
    /**
     * v1.28.12 — le format de réaction du PARC EXISTANT a été ramené une fois au défaut
     * déclaré par la v1.14.4.
     *
     * `SettingsRepository` écrit `send.reactionFormat` à CHAQUE enregistrement de réglages,
     * sans condition. Toute installation ayant modifié un réglage — n'importe lequel — entre
     * la v1.8.0 et la v1.14.4 a donc gravé `READABLE_FR`, et la valeur stockée l'emporte sur
     * le défaut déclaré. Ces installations envoyaient encore leurs réactions en français, y
     * compris à des correspondants allemands, italiens, espagnols ou anglais.
     *
     * ⚠️ Rien ne distingue « a choisi la forme française » de « en a hérité » : la migration
     * écrase donc un choix délibéré s'il existe. Arbitré par Patrice le 2026-09-17, en
     * connaissance de ce coût — le réglage se remet en deux tapes, et le changelog le dit.
     * Indépendant de [startupDbMigrationsDone] : le parc visé l'a déjà à `true`.
     */
    val reactionFormatMigreV12812: Boolean = false,
    /**
     * One-shot : ramène UNE FOIS le format `EMOJI_WITH_QUOTE` au défaut
     * [ReactionFormat.IOS_TAPBACK]. Les `«»` de l'ancien format arrivaient
     * déformés en `<<>>` côté correspondant (`👍<<Hi>>`) : le format ne
     * remplissait plus sa promesse d'être compris hors Relay. Seul
     * `EMOJI_WITH_QUOTE` est migré — les choix explicites (`READABLE_FR`,
     * `TAPBACK_EN`, `EMOJI_ONLY`) sont conservés, comme pour la migration
     * v1.28.12. Voir [com.relay.sms.data.local.datastore.SettingsRepository
     * .migrerFormatVersIosTapback].
     */
    val reactionFormatMigreIosTapback: Boolean = false,
    /**
     * 🔴 v1.27.2 (audit Codex du 2026-08-05, LP-05) — REJOUE la deduplication avec l identite
     * region-aware corrigee.
     *
     * `dedupSameNumberV1230` ne peut pas servir : une installation VICTIME du defaut l a
     * precisement deja a `true` — c est meme la signature du probleme. Elle avait fusionne (ou
     * refuse de fusionner) sous une region fausse, declare la base propre, et pose le drapeau. Le
     * correctif d identite ne rejouait donc jamais sur les bases qu il cherche a reparer.
     *
     * Nouveau drapeau, nouvelle version : c est la seule facon de rattraper un parc deja marque.
     * Pose UNIQUEMENT quand la passe rend `false`, c est-a-dire quand la base est reellement
     * propre — tant qu elle fusionne encore, on rejoue au demarrage suivant.
     */
    val identityDedupRepairedV1272: Boolean = false,
    /**
     * 🔴 v1.27.2 (audit Codex du 2026-08-05, LP-07) — retire les conversations **coquilles** deja
     * creees avant le correctif.
     *
     * Le nettoyage introduit le meme soir ne s applique qu aux conversations dont un message vient
     * d etre supprime. Une coquille deja vide n a plus de message, donc n est jamais candidate :
     * elle restait affichee indefiniment, datee du 1er janvier 1970.
     */
    val emptyConversationsPurgedV1272: Boolean = false,
    /**
     * Round 35 (schema v20) — the one-shot sticky-category backfill has
     * run: every 1:1 stranger conversation was filed from the full bodies
     * of its recent incoming messages, so conversations the spammers
     * already reached move to their tab without waiting for another
     * message. Independent of [startupDbMigrationsDone]: the fleet it
     * targets already has that flag set.
     */
    val stickyCategoryBackfilledV20: Boolean = false,
    /**
     * Spam follow-up (schema v22) — the second one-shot sticky-category
     * backfill has run. The classifier gained new signals after the
     * round-35 pass, so conversations the first pass filed as all-plain
     * (or that a plain follow-up later filed Personal) are re-examined
     * once, so already-received spam moves to its tab without waiting
     * for another message. Same placement and semantics as
     * [stickyCategoryBackfilledV20]: independent of
     * [startupDbMigrationsDone], set only after a complete pass.
     */
    val stickyCategoryBackfilledV22: Boolean = false,
    /**
     * Autopay follow-up (2026-12-05) — the third one-shot
     * sticky-category backfill has run. The classifier gained
     * completed-autopay transaction signals (the Mint "plan has been
     * successfully autopaid" sample filed Promotional on its sender
     * alone), and the backfill now re-examines threads stored
     * PROMOTIONAL, upgrading one to Transactions/OTP when its latest
     * incoming message earns it under the new rules — never
     * downgrading a Promotional thread. Same placement and semantics
     * as [stickyCategoryBackfilledV20]: independent of
     * [startupDbMigrationsDone], set only after a complete pass.
     */
    val stickyCategoryBackfilledAutopay: Boolean = false,
    /**
     * Temp-PIN follow-up (2026-12-05) — the fourth one-shot
     * sticky-category backfill has run. The OTP detector learned
     * temp/temporary/one-time PINs with validity or current-call
     * wording (the Verizon temp-PIN sample filed Promotional on its
     * sender alone), and the backfill re-examines threads stored
     * PROMOTIONAL, upgrading one to OTP when its latest incoming
     * message earns it under the new rules — never downgrading a
     * Promotional thread. Same placement and semantics as
     * [stickyCategoryBackfilledV20]: independent of
     * [startupDbMigrationsDone], set only after a complete pass.
     */
    val stickyCategoryBackfilledTempPin: Boolean = false,
    /**
     * Home-warranty follow-up (2026-12-28) — the fifth one-shot
     * sticky-category backfill has run. The classifier gained the
     * home-warranty pitch pair (eligibility/coverage phrase + sales
     * next step; Kristin's American Home Warranty sample filed
     * Personal), so already-received threads stored PERSONAL are
     * re-examined once and move to Promotional without waiting for
     * another message. Same placement and semantics as
     * [stickyCategoryBackfilledV20]: independent of
     * [startupDbMigrationsDone], set only after a complete pass.
     */
    val stickyCategoryBackfilledHomeWarranty: Boolean = false,
    /**
     * Round 50 — the post-import sticky-category backfill has run.
     * The startup backfills above run at cold start, BEFORE the
     * MigrationScreen import on a fresh install, so they file nothing
     * there and never run again — imported spam stayed unfiled. This
     * pass runs once from `TelephonySyncManager` AFTER a sync in which
     * both imports are complete (SMS cursor advanced + MMS marker set),
     * so it files conversations the bulk import just mirrored, on a
     * fresh install and on an existing one alike. Set only after a
     * complete pass; independent of [startupDbMigrationsDone].
     */
    val stickyCategoryBackfilledPostImport: Boolean = false,
    /**
     * Round 50 — the one-shot group-conversation repair has run: 1:1
     * conversations whose system thread actually carries several
     * recipients (filed 1:1 by the pre-round-50 MMS import, which only
     * kept the first message's sender) were re-filed as groups from
     * the provider's thread recipient set, or merged into the group
     * conversation that already existed for those members. Set only
     * after a complete pass (a provider read failure leaves it unset
     * so the pass retries at the next cold start). Independent of
     * [startupDbMigrationsDone]: the installs it targets already have
     * that flag set.
     *
     * Round 52 — V25: the V24 pass ran with a broken provider lookup
     * (it queried the thread's MESSAGES URI, not the thread row, so
     * it "completed" without repairing anything) — and on a fresh
     * install the pass ran before the import, on an empty database.
     *
     * Member-ID fix — V26: the V25 pass ran with a broken
     * `canonical-addresses` read (it took column 0, which AOSP
     * fills with the recipient `_id`, so groups came back with
     * ids as members). The V26 flag makes every install re-run
     * the pass once with the fixed lookup, plus the new
     * CorrectMembers arm that heals the id-member groups.
     */
    val groupConversationsRepairedV26: Boolean = false,
    /**
     * Round 60 — the missing-MMS repair ([MissingMmsRepair]) ran
     * once to completion: MMS the import dropped for having no
     * parts yet, re-imported from the provider. Set only on a
     * complete pass; a failed read leaves it unset so the pass
     * retries at the next cold start. Only runs once the import
     * itself has run (`mmsImportCompleted`) — on a fresh install
     * the database is empty and the pass would "complete" having
     * repaired nothing.
     */
    val missingMmsRepairedV60: Boolean = false,
    /**
     * Round 62 — the missed-encrypted repair ([MissedEncryptedRepair])
     * ran to completion for the current away period: ciphertext
     * fragments that arrived while another app was the default SMS
     * app, re-fed through the live decrypt path. Set only on a
     * complete pass; a failed read leaves it unset so the pass
     * retries at the next cold start. Losing the default-SMS role
     * clears it again (2026-12-15): the one-shot form stranded
     * every later away period — an MMS imported on return without
     * its media-key fragments ever being fed sat on the grey
     * loading card until the 24-hour prune failed it. Only runs
     * once the import itself has run (`mmsImportCompleted`) — on
     * a fresh install there are no sessions, so every old fragment
     * would decrypt-fail into a placeholder — and only while
     * Relay is the default SMS app in hub mode (both gated by the
     * caller, not the flag). Exactly one pass per observed away
     * period (2026-12-17): ordinary resumes never re-run it.
     */
    val missedEncryptedRepairedV62: Boolean = false,
    /**
     * Round 63 — the one-shot purge of the decrypt-failed text
     * placeholders ([com.relay.sms.system.startup
     * .StartupMigrations]) has run: the placeholders the round-62
     * missed-encrypted repair wrote on fresh installs — old
     * fragments whose keys were wiped by a reinstall, so they can
     * never decrypt — are deleted from Room. Set only after a
     * complete pass; a failed read leaves it unset so the pass
     * retries at the next cold start. Independent of
     * [missedEncryptedRepairedV62]: the installs it targets
     * already have that flag set (the round-62 pass ran and
     * wrote the placeholders), which is the signature of the
     * problem, not its absence.
     */
    val decryptFailedPlaceholdersPurgedV63: Boolean = false,
    /**
     * Round 68 — the one-shot pass that marks the decrypt-failed
     * placeholders still on the phone read ([com.relay.sms.system
     * .startup.StartupMigrations]) has run: the round-63 purge
     * could not clear them (its predicate missed conflict-marked
     * fragment rows, media failures, and placeholders written
     * after it ran), so their unread rows kept badging. Set only
     * after a complete pass; a failed read leaves it unset so
     * the pass retries at the next cold start. New placeholders
     * no longer need it — they insert read since round 68.
     */
    val decryptFailedPlaceholdersReadV68: Boolean = false,
    /**
     * 2026-12-07 — one-shot purge of blank incoming SMS rows
     * (binary protocol packets stripped to an empty body became
     * bubbles + notifications). Set only after a complete pass.
     */
    val blankIncomingSmsPurged20261207: Boolean = false,
    /**
     * v1.3.10 — **opt-in** : démarre [com.relay.sms.system.service.KeepAliveService]
     * qui maintient le processus Relay vivant via une notification persistante
     * discrète (canal `IMPORTANCE_MIN`, ne fait ni son ni vibration). Indispensable pour
     * que Relay reçoive correctement les SMS / MMS / notifications sur :
     *
     *   - **Xiaomi MIUI / HyperOS 2024+** (Redmi 9A Android 10 Go, Poco F5 HyperOS,
     *     Redmi Note 14 Pro 5G `2410FPCC5G`…)
     *   - **Huawei EMUI / HarmonyOS** (sans Google Mobile Services)
     *   - **Honor MagicOS** (descendant EMUI)
     *   - Certains **OnePlus** anciens (OxygenOS < 12) et **realme realmeUI**
     *
     * Ces ROMs whitelistent uniquement les apps SMS du constructeur ; toute app SMS
     * tierce (Relay, QKSMS, Silence, etc.) est silencieusement killée en
     * background, ce qui empêche la réception MMS et l'affichage des notifications.
     *
     * Sur ROMs non-agressives (Pixel Android stock, Samsung One UI, Sony Xperia,
     * Fairphone, Nothing OS, OnePlus récent OxygenOS, Motorola), ce mode est INUTILE
     * — la notification persistante encombre le shade pour rien. Laisser `false` par
     * défaut respecte les utilisateurs sur des ROMs propres.
     *
     * **Trade-off** : ~5-10 Mo RAM permanents (processus gardé en heap), batterie
     * négligeable (service idle). La notif persistante est masquable depuis les
     * réglages OS si l'utilisateur la trouve gênante.
     */
    val keepAliveService: Boolean = false,
    // Round 18 fix (2026-11-12) — the temporary Klipy API key field
    // (`klipyApiKey`, pasted in Settings → Advanced) was removed: CI builds
    // now bake the key in from the repository secret, so no device-side key
    // entry is needed. A value stored on an existing install under
    // `advanced.klipyApiKey` is simply never read again.
) {
    companion object {
        /**
         * Current reparse version (see [reactionReparseVersion]): 1 folded
         * incoming reaction texts; 2 also folds our own outgoing tapbacks;
         * 3 also normalizes stored multi-emoji reactions (a legacy
         * multi-react value like "👍😂😅") down to their first emoji;
         * 4 also folds emoji-form tapbacks (`👍 to "…"` / `👍 "…"`) and
         * Google-framed reactions, which the v3 gate and candidate query
         * never matched — installs that already ran v3 re-run once so
         * already-imported rows of those shapes fold retroactively.
         * 5 also folds the curly-quote emoji form (`👍 to “…”`), which
         * the v4 gate, decoder and candidate query never matched.
         * 6 also folds the Apple media form (`Liked an image`) onto
         * the most recent attachment message.
         * Bump when the reparse learns a new shape, so existing installs
         * re-run it exactly once.
         */
        const val REACTION_REPARSE_CURRENT_VERSION = 6
    }
}
