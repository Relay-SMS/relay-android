package com.relay.sms.domain.vault

import com.relay.sms.core.result.Outcome

/**
 * Port domaine : déplacement de conversations dans / hors du coffre chiffré.
 *
 * [com.relay.sms.domain.usecase.ToggleConversationStateUseCase] ne dépend que de ces quatre
 * opérations. L'implémentation [com.relay.sms.security.VaultManager] porte toute la politique
 * de sécurité (garde session déverrouillée, refus `PanicDecoy` / `Locked`, re-check anti-race) et
 * conserve par ailleurs sa surface complète (verrou de session, clé Keystore) consommée directement
 * par l'UI et la couche security — hors de ce port (ségrégation d'interface).
 */
interface VaultMover {

    /** Déplace [conversationId] dans le coffre. Exige une session déverrouillée. */
    suspend fun moveToVault(conversationId: Long): Outcome<Unit>

    /** Sort [conversationId] du coffre. Exige une session déverrouillée. */
    suspend fun moveOutOfVault(conversationId: Long): Outcome<Unit>

    /**
     * Déplacement « depuis l'extérieur » du coffre : vérifie l'état de verrouillage (refus
     * `PanicDecoy`, et tout état non ouvert pour l'UI — `Locked` comme `LockedOut`).
     *
     * v1.27.2 — n'auto-déverrouille **plus** la session du coffre : cet auto-déverrouillage
     * datait d'avant l'existence du code du coffre et contournait donc son second facteur.
     * **Y entrer** reste permis session fermée (cacher est sûr) ; **en sortir** révèle du contenu
     * protégé et exige désormais une session ouverte, comme [moveOutOfVault].
     */
    suspend fun requestMoveToVault(conversationId: Long, intoVault: Boolean): Outcome<Unit>

    /** Déplacement de masse atomique, mêmes gardes que [requestMoveToVault]. Renvoie le nombre de lignes déplacées. */
    suspend fun requestBulkMoveToVault(ids: List<Long>, intoVault: Boolean): Outcome<Int>

    /**
     * Vault conversation sync — move-out asked by a linked
     * device that declared `supports_vault_conversations`.
     * Same app-lock / panic-decoy guards as
     * [requestMoveToVault] and the same group-member move,
     * and moving out stays free (no Pro check, like the
     * phone), but the phone's Vault-session unlock is NOT
     * required: the linked device's own Vault PIN gate is
     * the second factor, exactly as for Vault notes — and
     * the hub already streams the Vault content to that
     * device, so requiring the phone session would only
     * strand the move. The default refuses (test fakes);
     * the real implementation overrides it.
     */
    suspend fun requestMoveOutOfVaultFromLinkedDevice(
        conversationId: Long,
    ): Outcome<Unit> = Outcome.Failure(
        com.relay.sms.core.result.AppError.Locked(),
    )
}
