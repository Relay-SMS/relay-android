/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.model

import com.relay.sms.core.ext.formatPhoneNumberForDisplay
import com.relay.sms.domain.categories.MessageCategory

data class Conversation(
    val id: Long,
    /**
     * `thread_id` du fournisseur système AOSP, ou `null` tant qu'aucun n'est connu — une
     * conversation créée depuis le composeur ou à la réception n'en a pas avant la resynchro.
     *
     * v1.28.3 — était `Long` avec la sentinelle `0L`. Cf. `ConversationEntity.threadId` : sous
     * l'index UNIQUE de la colonne, cette sentinelle partagée faisait s'entre-détruire les
     * conversations sans fil système.
     */
    val threadId: Long?,
    val addresses: List<PhoneAddress>,
    val displayName: String?,
    val lastMessageAt: Long,
    val lastMessagePreview: String?,
    val unreadCount: Int,
    val pinned: Boolean,
    val archived: Boolean,
    val muted: Boolean,
    val inVault: Boolean,
    val draft: String?,
    /** v1.11.0 — couleur ARGB de la bulle sortante. `null` = bleu marque par défaut. */
    val bubbleColorArgb: Int? = null,
    /**
     * Round 71 (item 15) — custom background per chat, local-only.
     * [backgroundImagePath] is the `filesDir`-relative image file
     * (or null), [backgroundColorArgb] the solid-colour background
     * (or null) — exactly one is set at a time — and
     * [backgroundBrightness] the wallpaper brightness 0.0–1.0 (or
     * null = per-theme default). All null = default theme background.
     */
    val backgroundImagePath: String? = null,
    val backgroundColorArgb: Int? = null,
    val backgroundBrightness: Float? = null,
    /**
     * Round 71 item 14 — id du preset de dégradé de la bulle
     * sortante (`BubbleGradient.Preset.id`), ou `null` pour pas de
     * dégradé. S'exclut avec [bubbleColorArgb] : le picker efface
     * l'autre au choix, et le dégradé gagne au rendu si les deux
     * sont posés.
     */
    val bubbleGradientId: String? = null,
    /** v1.11.0 — URI `content://` d'un avatar custom choisi par l'user. `null` = fallback contact natif. */
    val avatarUri: String? = null,
    /**
     * v1.25.3 — vrai quand **toutes** les adresses du fil sont dans la liste noire.
     *
     * Calculé à la volée par `ConversationRepositoryImpl.observeAll`, jamais persisté : la liste
     * noire est la seule source de vérité, et une conversation redevient normale au déblocage.
     */
    val blocked: Boolean = false,
    /**
     * v1.28.3 — nom choisi par l'utilisateur pour un groupe.
     * Round 71 — synchronisé entre les membres Relay du groupe
     * (paquet de nom `0x0B`) ; cf. [GroupName].
     */
    val customName: String? = null,
    /**
     * Feedback round 5 — message épinglé du fil (un seul par conversation)
     * et date de l'épinglage (epoch ms, affichée par la bannière).
     * `null` = rien d'épinglé.
     */
    val pinnedMessageId: Long? = null,
    val pinnedMessageAt: Long? = null,
    /**
     * Round 35 (schema v20) — the category the latest incoming message
     * earned at receive time, computed from its FULL body and stored so a
     * plain follow-up cannot re-file the conversation (`null` = no stored
     * category; contacts and groups never store one). [com.relay.sms
     * .domain.categories.MessageClassifier.classifyConversation] returns
     * it for a stranger 1:1 instead of live-classifying the truncated
     * preview. Cleared when the user replies in the thread.
     */
    val stickyCategory: MessageCategory? = null,
    /**
     * E2E — `true` when the conversation's latest visible message is an
     * undecryptable placeholder (`decrypt_failed = 1`). Computed at read
     * time by `ConversationRepositoryImpl` from the messages table, never
     * persisted: the placeholder's stored body is empty, so the list
     * preview would otherwise read as blank (or fall back to the
     * attachment label) — the row renders "This message couldn't be
     * decrypted." instead. Like [blocked], only the list streams set
     * it; one-shot reads keep the default `false`.
     */
    val lastMessageDecryptFailed: Boolean = false,
    /** E2E group Leave: epoch ms this group ended for us (read-only/archived), else null. */
    val groupLeftAt: Long? = null,
    /** Plain group Leave: epoch ms exact group was blocked/deleted locally, else null. */
    val groupBlockedAt: Long? = null,
    /**
     * Disappearing messages (schema v55) — the conversation's
     * current timer in milliseconds, or `null` when off. One of
     * [DisappearingTimer.OPTIONS_MS] when Relay set it; a peer on
     * another version may have set an unlisted positive value,
     * which is stored as-is and labelled with the closest
     * offered duration. Only messages dated at or after
     * [disappearingChangedAt] snapshot it — see [DisappearingTimer].
     */
    val disappearingTimerMs: Long? = null,
    /**
     * Disappearing messages (schema v55) — epoch ms the timer
     * last changed (set, changed, or turned off), or `null` when
     * it never has. The boundary that keeps a timer change from
     * reaching back over messages exchanged before it.
     */
    val disappearingChangedAt: Long? = null,
) {
    val isGroup: Boolean get() = addresses.size > 1

    /**
     * v1.28.3 — **la** règle de titre : nom choisi, sinon nom résolu, sinon les numéros. Six
     * sites la recalculaient chacun de leur côté ; un nom choisi aurait dû être ajouté six fois.
     *
     * Round 11 — les numéros sont affichés formatés, comme dans l'en-tête de fil
     * (`formatPhoneNumberForDisplay`) : `(xxx) xxx-xxxx`, `1 (xxx) xxx-xxxx`,
     * `+1 (xxx) xxx-xxxx`. Le nom choisi par l'utilisateur n'est pas touché ; un nom de
     * contact passe tel quel (le formateur laisse les noms inchangés). Le nom affiché
     * d'un groupe est une liste séparée par ", " : chaque partie est formatée à part.
     */
    val title: String
        get() = customName?.takeIf { it.isNotBlank() }
            ?: displayName?.takeIf { it.isNotBlank() }?.let { display ->
                display.split(", ").joinToString(", ") { it.formatPhoneNumberForDisplay() }
            }
            ?: addresses.joinToString { it.raw.formatPhoneNumberForDisplay() }
    val firstAddress: PhoneAddress? get() = addresses.firstOrNull()
}
