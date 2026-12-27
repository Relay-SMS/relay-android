/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.usecase

import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.clientmode.ClientAction
import com.relay.sms.domain.clientmode.ClientActionGateway
import com.relay.sms.domain.clientmode.NoOpClientActionGateway
import com.relay.sms.domain.e2e.GroupNameSyncGateway
import com.relay.sms.domain.e2e.NoOpGroupNameSyncGateway
import com.relay.sms.domain.notification.ConversationShortcutRemover
import com.relay.sms.domain.notification.NoOpConversationShortcutRemover
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.ConversationDeleteResult
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.sync.ChatBackgroundSyncSink
import com.relay.sms.domain.sync.NoOpChatBackgroundSyncSink
import com.relay.sms.domain.sync.PreviousChatBackground
import com.relay.sms.domain.vault.VaultMover
import javax.inject.Inject

class ToggleConversationStateUseCase @Inject constructor(
    private val repo: ConversationRepository,
    private val vault: VaultMover,
    /**
     * Client mode C3 — the local block list (the optimistic change).
     * Hub mode keeps its own block path ([BlockNumberUseCase] in the
     * ViewModels); this use case never blocks in hub mode.
     */
    private val blockedRepo: BlockedNumberRepository,
    /**
     * Client mode C3 — the write-back gateway. Default NoOp keeps the
     * hub tests compiling untouched; Hilt always provides the real one.
     */
    private val clientActions: ClientActionGateway = NoOpClientActionGateway,
    /**
     * Round 71 — group name sync: the broadcast gateway. Default
     * NoOp keeps the hub tests compiling untouched; Hilt always
     * provides the real one. Same precedent as [clientActions].
     */
    private val groupNameSync: GroupNameSyncGateway = NoOpGroupNameSyncGateway,
    /**
     * Round 72 — the chat-background sync sink. Default NoOp
     * keeps the hub tests compiling untouched; Hilt always
     * provides the real one. A background pick is broadcast to
     * linked devices as `set_chat_background` as soon as it
     * lands, so they learn it without waiting for the next
     * (re)connect — and a linked device's pick goes to the hub
     * the same way.
     */
    private val backgroundSink: ChatBackgroundSyncSink = NoOpChatBackgroundSyncSink,
    /**
     * Conversation-notification shortcuts: entering the vault (or
     * deletion) removes the system-visible shortcut at once.
     * Default NoOp keeps tests compiling; Hilt provides the real
     * one. Same precedent as [clientActions].
     */
    private val shortcutRemover: ConversationShortcutRemover =
        NoOpConversationShortcutRemover,
) {
    suspend fun setPinned(id: Long, pinned: Boolean) = repo.setPinned(id, pinned)
    suspend fun setArchived(id: Long, archived: Boolean) = repo.setArchived(id, archived)
    suspend fun setMuted(id: Long, muted: Boolean) = repo.setMuted(id, muted)

    /**
     * Disappearing messages on a linked device — the pick goes
     * to the hub (`set_disappearing_timer`, [timerMs] `0` = off)
     * and the hub runs the phone UI's own path; nothing is
     * applied locally first, and the hub's
     * `conversation_updated` carries the new timer back. The
     * outcome is the hub's verdict, so the thread can show the
     * same refusal dialogs the phone shows. Hub mode never
     * calls this (the phone applies through its E2E setting
     * manager / repository instead).
     */
    suspend fun setDisappearingTimerClient(id: Long, timerMs: Long): Outcome<Unit> =
        clientActions.setDisappearingTimer(id, timerMs)

    /**
     * Long-press "Mark unread / Mark read" (desktop parity).
     * `unread = true` re-opens the latest incoming message
     * ([ConversationRepository.markUnread]); `false` is the
     * plain mark-read. Client mode: both marks write back to
     * the hub (`mark_unread` / `mark_read` frames).
     */
    suspend fun setUnread(id: Long, unread: Boolean) =
        if (unread) repo.markUnread(id) else repo.markRead(id)

    /**
     * Client mode C3 — blocks (or unblocks) every address of a
     * conversation from a linked device: the local block list is
     * updated optimistically, then the `set_blocked` frame goes to
     * the hub phone, which blocks the numbers for real. The sender
     * runs the revert (un-blocks the addresses that actually changed)
     * when the frame cannot go out or the hub answers `ok:false`.
     *
     * Hub mode keeps its own block path ([BlockNumberUseCase], called
     * directly by the ViewModels) — this method refuses there, so the
     * two paths can never be mixed up.
     */
    suspend fun setBlocked(id: Long, blocked: Boolean): Outcome<Unit> {
        if (!clientActions.isClientMode()) {
            return Outcome.Failure(AppError.Validation("setBlocked is only available on a linked device"))
        }
        val conv = repo.findById(id) ?: return Outcome.Failure(AppError.NotFound("conversation"))
        // Only the addresses that actually change are tracked: an
        // address already in the target state must not be reverted
        // into the opposite state by a refused frame.
        val changed = mutableListOf<String>()
        for (address in conv.addresses) {
            if (blockedRepo.isBlocked(address.raw) == blocked) continue
            val outcome = if (blocked) {
                blockedRepo.block(address.raw, conv.displayName)
            } else {
                blockedRepo.unblock(address.raw)
            }
            if (outcome is Outcome.Success) changed += address.raw
        }
        val sent = clientActions.sendAction(ClientAction.SetBlocked(id, blocked)) {
            for (raw in changed) {
                if (blocked) blockedRepo.unblock(raw) else blockedRepo.block(raw)
            }
        }
        return if (sent) Outcome.Success(Unit) else Outcome.Failure(AppError.ClientOffline)
    }

    /**
     * v1.28.3 — nommer un groupe ; la saisie brute est normalisée ici, une fois pour les deux
     * entrées. Round 71 — le nom se synchronise : après l'écriture locale, le nouveau nom part
     * vers les autres membres ([groupNameSync]) — en best-effort, sans jamais faire échouer le
     * renommage local (un envoi refusé perd seulement la synchronisation ; le prochain
     * renommage la retente). En mode client : sur un appareil lié, l'écriture locale est
     * l'optimisme seulement — le renommage part vers le hub par la trame
     * `rename_conversation` (voir le ViewModel du fil, round 72), et le hub reste la source
     * des renommages (le nom normalisé revient par `conversation_updated`).
     */
    suspend fun rename(id: Long, raw: String?) {
        val name = com.relay.sms.domain.model.GroupName.normalize(raw)
        repo.setCustomName(id, name)
        if (runCatching { clientActions.isClientMode() }.getOrDefault(false)) return
        runCatching { groupNameSync.broadcast(id, name, System.currentTimeMillis()) }
    }

    /**
     * v1.11.0 — Sujet 5 apparence : couleur bulle sortante + avatar custom.
     * `null` sur un argument = reset au défaut (bleu marque / avatar contact).
     */
    suspend fun setAppearance(
        id: Long,
        bubbleColorArgb: Int?,
        avatarUri: String?,
        bubbleGradientId: String? = null,
    ) =
        repo.setAppearance(id, bubbleColorArgb, avatarUri, bubbleGradientId)

    /**
     * Round 71 (item 15) — writes the per-chat custom background
     * (image path, solid colour, brightness). Round 72 — the
     * write syncs: the previous background is captured first
     * (the linked-device revert needs it), the row is written,
     * and the sink carries the new background to the other
     * devices. Best-effort: the local write already landed, so
     * a failed send never fails the pick. See [com.relay.sms
     * .domain.repository.ConversationRepository.setBackground].
     */
    suspend fun setBackground(id: Long, imagePath: String?, colorArgb: Int?, brightness: Float?) {
        val previous = runCatching { repo.findById(id) }.getOrNull()?.let {
            PreviousChatBackground(it.backgroundImagePath, it.backgroundColorArgb, it.backgroundBrightness)
        }
        repo.setBackground(id, imagePath, colorArgb, brightness)
        runCatching { backgroundSink.onBackgroundChanged(id, previous) }
    }

    /**
     * Audit P0-1 (v1.2.0): vault toggling **must** go through [VaultMover] (impl
     * [com.relay.sms.security.VaultManager]), which gates the
     * operation against the panic-decoy session. Earlier versions called `repo.moveToVault`
     * directly here, which short-circuited the guard — a coerced decoy session could hide
     * (or unhide) any conversation, defeating the whole point of the vault.
     *
     * Cette signature historique reste utilisée par [com.relay.sms.ui.screens.vault.VaultScreen]
     * une fois sa session armée. Pour un appel "from outside" (long-press liste,
     * overflow ThreadScreen), utiliser [requestMoveToVault] qui check AppLockState
     * et auto-arme sessionUnlocked.
     */
    /**
     * v1.26.1 (audit F11) — RETIRÉE de l'API publique du use case.
     *
     * Recensement fait : zéro appelant. Les trois ViewModels passent tous par
     * [requestMoveToVault], qui refuse en session leurre. Cette variante-ci, elle, ne vérifie
     * rien : la laisser exposée à côté de sa jumelle gardée était un piège — le premier futur
     * appelant aurait contourné en silence la politique anti-leurre, c'est-à-dire rouvert le
     * trou que le CHANGELOG décrit comme « P0-1 Vault bypass closed ».
     *
     * Conservée en `private` plutôt que supprimée : c'est elle qui porte l'aiguillage
     * entrée/sortie, réutilisé par [requestMoveToVault].
     */
    private suspend fun moveToVault(id: Long, inVault: Boolean): Outcome<Unit> =
        if (inVault) vault.moveToVault(id) else vault.moveOutOfVault(id)

    /**
     * v1.11.0 — wrapper pour appels depuis l'extérieur de VaultScreen. Voir
     * [com.relay.sms.security.VaultManager.requestMoveToVault] pour la politique de sécurité
     * (refus PanicDecoy + Locked ; v1.27.2 : plus d'auto-unlock de la session coffre, et la
     * SORTIE du coffre exige une session coffre déjà déverrouillée).
     */
    suspend fun requestMoveToVault(id: Long, intoVault: Boolean): Outcome<Unit> {
        // Vault conversation sync — client mode: the local
        // guarded move is the optimistic half (this device's
        // app-lock / decoy / Vault-session / Pro guards, the
        // PIN gate the user just passed here), then the
        // `set_vault` frame tells the hub, which applies its
        // own guards and is authoritative: a refusal reverts
        // the local move (group members included), exactly
        // like `set_note_vault`. The hub's
        // `conversation_updated` then confirms the flag.
        if (runCatching { clientActions.isClientMode() }.getOrDefault(false)) {
            return requestMoveToVaultClient(id, intoVault)
        }
        val outcome = vault.requestMoveToVault(id, intoVault)
        if (intoVault && outcome is Outcome.Success) {
            runCatching { shortcutRemover.removeConversationShortcut(id) }
        }
        return outcome
    }

    /**
     * Hub mode, linked-device origin: a declaring linked
     * device asked to move [id] OUT of the Vault. Applies
     * [VaultMover.requestMoveOutOfVaultFromLinkedDevice]
     * (app-lock / decoy guards, no Pro, no phone
     * Vault-session requirement — see there).
     */
    suspend fun requestMoveOutOfVaultFromLinkedDevice(id: Long): Outcome<Unit> =
        vault.requestMoveOutOfVaultFromLinkedDevice(id)

    /** The client-mode half of [requestMoveToVault] — see there. */
    private suspend fun requestMoveToVaultClient(
        id: Long,
        intoVault: Boolean,
    ): Outcome<Unit> {
        // Capture the pre-move placement of the conversation
        // and, for a group, its members' 1:1 conversations —
        // the guarded move takes them along, so the revert
        // must put every one back where it was, not just the
        // named row. `findOrCreate` mirrors the mover's own
        // member resolution (a member with no 1:1 yet gets
        // one, in the Vault with the group).
        val previous = vaultPlacements(id)
        val outcome = vault.requestMoveToVault(id, intoVault)
        if (outcome !is Outcome.Success) return outcome
        if (intoVault) {
            runCatching { shortcutRemover.removeConversationShortcut(id) }
        }
        val sent = clientActions.sendAction(ClientAction.SetVault(id, intoVault)) {
            restoreVaultPlacements(previous)
        }
        return if (sent) {
            Outcome.Success(Unit)
        } else {
            Outcome.Failure(AppError.ClientOffline)
        }
    }

    /** Pre-move `inVault` of [id] and its group members' 1:1 rows, by local id. */
    private suspend fun vaultPlacements(id: Long): Map<Long, Boolean> {
        val conversation = repo.findById(id) ?: return emptyMap()
        val placements = mutableMapOf(id to conversation.inVault)
        if (conversation.isGroup) {
            for (address in conversation.addresses) {
                val member = repo.findOrCreate(listOf(address))
                if (member is Outcome.Success) {
                    placements[member.value.id] = member.value.inVault
                }
            }
        }
        return placements
    }

    /** Puts every captured row back to its pre-move placement (the refusal revert). */
    private suspend fun restoreVaultPlacements(previous: Map<Long, Boolean>) {
        val intoVault = previous.filterValues { it }.keys.toList()
        val outOfVault = previous.filterValues { !it }.keys.toList()
        if (intoVault.isNotEmpty()) repo.bulkMoveToVault(intoVault, inVault = true)
        if (outOfVault.isNotEmpty()) repo.bulkMoveToVault(outOfVault, inVault = false)
    }

    /**
     * v1.14.8 R8 — Bulk move atomique. Wrap [com.relay.sms.security.VaultManager.requestBulkMoveToVault] qui
     * délègue à [ConversationRepository.bulkMoveToVault] (transaction Room).
     */
    suspend fun requestBulkMoveToVault(ids: List<Long>, intoVault: Boolean): Outcome<Int> {
        // Client mode: one `set_vault` per conversation (the
        // wire has no bulk frame), each optimistic + reverting
        // on its own refusal — the count is how many moves
        // were accepted locally and sent.
        if (runCatching { clientActions.isClientMode() }.getOrDefault(false)) {
            var moved = 0
            for (id in ids) {
                if (requestMoveToVaultClient(id, intoVault) is Outcome.Success) moved++
            }
            return Outcome.Success(moved)
        }
        val outcome = vault.requestBulkMoveToVault(ids, intoVault)
        if (intoVault && outcome is Outcome.Success) {
            ids.forEach { id ->
                runCatching { shortcutRemover.removeConversationShortcut(id) }
            }
        }
        return outcome
    }

    suspend fun delete(id: Long): ConversationDeleteResult {
        val result = repo.delete(id)
        runCatching { shortcutRemover.removeConversationShortcut(id) }
        return result
    }
}
