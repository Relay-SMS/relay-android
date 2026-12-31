/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.core.mms.MmsConstants
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.data.mms.CarrierMmsLimit
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.stickers.StickerPackFiles
import com.relay.sms.data.stickers.parseChunkTransfer
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.categories.MessageClassifier
import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.domain.model.Attachment
import com.relay.sms.domain.model.Contact
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.DisappearingTimer
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.domain.model.SendReport
import com.relay.sms.domain.reply.ReplyQuote
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.ContactPhotoWriteResult
import com.relay.sms.domain.repository.ContactRepository
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.repository.CustomCategoryRepository
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.domain.repository.SetReactionResult
import com.relay.sms.domain.repository.StickerPackRepository
import com.relay.sms.domain.sender.DefaultSmsAppChecker
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.MapsProvider
import com.relay.sms.domain.usecase.BlockNumberUseCase
import com.relay.sms.domain.usecase.DeleteScheduledMessageUseCase
import com.relay.sms.domain.usecase.EnvoyerMessageUseCase
import com.relay.sms.domain.usecase.RetrySendUseCase
import com.relay.sms.domain.usecase.ScheduleMessageUseCase
import com.relay.sms.domain.usecase.SendMediaMmsUseCase
import com.relay.sms.domain.usecase.SendReactionUseCase
import com.relay.sms.domain.usecase.UnblockNumberUseCase
import com.relay.sms.e2e.ChunkRecoveryManager
import com.relay.sms.e2e.DisappearingSettingManager
import com.relay.sms.e2e.E2eChunkRequest
import com.relay.sms.e2e.E2eChunkRequestMessage
import com.relay.sms.e2e.E2eChunkRetainedStore
import com.relay.sms.e2e.E2eMediaResolver
import com.relay.sms.e2e.E2eMessageMutationManager
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eThreadEntryPoint
import com.relay.sms.e2e.withMediaKey
import com.relay.sms.stickers.CustomStickerSendFileResult
import com.relay.sms.stickers.customStickerSendFile
import com.relay.sms.sync.ActionResult
import com.relay.sms.sync.AttachmentData
import com.relay.sms.sync.AttachmentOpenResult
import com.relay.sms.sync.AvatarOpenResult
import com.relay.sms.sync.CancelResult
import com.relay.sms.sync.ChatBackgroundEntry
import com.relay.sms.sync.ChunkRecoveryEntryPoint
import com.relay.sms.sync.ContactReadiness
import com.relay.sms.sync.CreateConversationResult
import com.relay.sms.sync.DeletedMessageTombstones
import com.relay.sms.sync.ManagedCategoryEntry
import com.relay.sms.sync.MapsProviderState
import com.relay.sms.sync.MessageMutationEntryPoint
import com.relay.sms.sync.MessageMutationResult
import com.relay.sms.sync.MessageState
import com.relay.sms.sync.Readiness
import com.relay.sms.sync.ScheduleResult
import com.relay.sms.sync.SendAttachmentInput
import com.relay.sms.sync.SendResult
import com.relay.sms.sync.SyncMessageSource
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.SyncedAttachment
import com.relay.sms.sync.SyncedContact
import com.relay.sms.sync.SyncedConversation
import com.relay.sms.sync.SyncedMessage
import com.relay.sms.sync.UploadResult
import com.relay.sms.sync.VaultSyncEntryPoint
import com.relay.sms.sync.VpnAddressProvider
import com.relay.sms.sync.categoryStorageKey
import com.relay.sms.sync.customCategoryStorageKey
import com.relay.sms.sync.defaultEnglishLabel
import com.relay.sms.sync.filterSetAuthors
import com.relay.sms.sync.parseChatColorArgb
import com.relay.sms.sync.parseCustomFilterWires
import com.relay.sms.sync.parseManagedCategories
import com.relay.sms.sync.parseSyncedFilterRules
import com.relay.sms.sync.toChatColorHex
import com.relay.sms.sync.toCustomFilters
import com.relay.sms.sync.toRuleOrNull
import com.relay.sms.sync.toSyncedFilterRule
import com.relay.sms.sync.toWire
import com.relay.sms.system.scheduler.DisappearingMessagePurgeManager
import com.relay.sms.ui.appearance.ChatBackgroundStore
import com.relay.sms.ui.components.stickerSendUri
import com.relay.sms.ui.theme.BubbleGradient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import com.relay.sms.domain.model.MessageState as DomainMessageState

/**
 * Slice 2 glue (SYNC_PROTOCOL.md, glue point 4): the
 * [SyncMessageSource] implementation — the one place that knows both
 * the sync wire DTOs and the app's repositories, so the sync package
 * itself keeps importing no app code.
 *
 * It lives in the app module, not the data module, on purpose: the
 * data module cannot see the app's sync package (module layering
 * runs app → data, never the reverse), and the sync package cannot
 * move into the data module without dragging the transport along.
 * App-module glue, next to the other system seams.
 *
 * Slice 3 adds the send + write-back surface. Sends are serialized
 * by one mutex at this singleton's level (not per session — two
 * linked devices could otherwise race each other) and deduped on
 * the durable client key stamped on the message row, so a retry
 * after a lost ack never sends the same text twice.
 *
 * Slice 4 adds the attachment-byte surface: downloads (open an
 * attachment's bytes behind the same membership guard the
 * write-back actions use; Vault rows are engine-gated per
 * session), upload staging (`cacheDir/sync_uploads/`,
 * one dir per send key, 24 h TTL sweep, size + SHA-256 verified
 * before a part becomes sendable), and the extended send (uploads
 * and stickers mapped to MMS payloads after the dedup check, before
 * the router call — the router, the 300 KB cap, the group paths,
 * and the key-on-one-row rule are all inherited, unchanged).
 *
 * Phase 2 adds the scheduled-send surface: a desktop schedule goes
 * through the phone's own [ScheduleMessageUseCase] (same store, same
 * WorkManager worker, same fire path), with the desktop's key stored
 * on the scheduled row and stamped on the message row at fire time.
 * The dedup is the Slice 3 shape — the scheduled row first, then the
 * sent row for a key that already fired — under the same mutex, so a
 * retry after a lost ack never schedules the same text twice. A
 * desktop cancel goes through the phone's own
 * [DeleteScheduledMessageUseCase] (cancel the scheduled work + delete
 * the row), so the key is free again afterwards — no tombstone.
 *
 * Round 71 adds the scheduled-listing surface: [pendingScheduledMessages]
 * reads the phone's pending schedules through the screen's own
 * vault-masked `observePending` flow (one-shot, throwing — a failed
 * read skips the frame, never an empty snapshot), and
 * [cancelScheduledMessageById] cancels a phone-created schedule by
 * its row id through the same delete path as the key cancel.
 * Vault conversation sync adds the declaration-aware overloads:
 * a declaring session also lists and cancels Vault schedules
 * (the receiver masks them behind its own Vault gate).
 *
 * Slice 5 adds the contact-sync surface: the snapshot maps the
 * provider's rows to wire DTOs (normalized numbers, blank names
 * dropped, photo version only when a photo exists), the avatar
 * opens the thumbnail stream for one number, and the readiness
 * check is separate from [readiness] — contacts failing must never
 * fail message sync.
 *
 * Create conversation adds [createConversation]: the desktop's
 * new-conversation request goes through the phone's own composer
 * path (`findOrCreate`, then `setCustomName` when a name was
 * typed), so the thread exists immediately, with no message
 * needed, and a retry returns the existing conversation instead
 * of a duplicate.
 *
 * Round 3 adds [setContactPhoto]: a photo the desktop picked for a
 * contact goes to the contact's PHOTO row (the same `PhoneLookup`
 * the UI uses, so the photo lands on the contact the phone shows
 * for the number). WRITE_CONTACTS is checked first — a background
 * service cannot show a permission dialog, so a missing grant is
 * an error the desktop shows, and the user grants it from the
 * Linked devices screen.
 *
 * Category mutes add [observeMutedCategories], [mutedCategories]
 * and [setCategoryMuted]: the phone's own AppSettings holds the
 * muted-category set, the glue only maps the domain enum to the
 * lowercase wire strings — explicit `when` mappings, never
 * `name.lowercase()` (locale). An unknown wire category is
 * refused with `invalid_request`, never a crash.
 *
 * Round 67 item 14 adds [observeCustomCategories] and
 * [customCategories]: the phone's custom categories (from
 * [CustomCategoryRepository]) plus the per-conversation EFFECTIVE
 * membership — the explicit built-in rows plus the explicit custom
 * rows, restricted to conversations that exist (Vault rows
 * included; the engine strips their assignments for a
 * non-declaring session). A conversation with no explicit
 * assignment is absent from the payload: the client falls back to
 * its own classifier for it, so the frame carries no classifier
 * input at all. The wire keys are the storage keys
 * (`builtin:<wire>` / `custom:<id>`). The write-back
 * ([setConversationCategories]) takes the same keys as one whole
 * explicit set — the phone picker's own save — validated in full
 * before anything is applied, so a refused set leaves the stored
 * assignment untouched; an applied set re-broadcasts through the
 * [observeCustomCategories] collector like a phone-side change.
 *
 * Round 57 adds [observeMapsProvider], [mapsProvider] and
 * [setMapsProvider]: the phone's own AppSettings holds the maps
 * choice + its write marker, the glue only maps the domain enum
 * to the wire strings — explicit `when` mappings, same rule.
 * Unlike the mutes, the apply is last-write-wins: a write whose
 * marker is not strictly newer than the stored one is refused
 * with `stale`, and a successful apply stamps the RECEIVED
 * marker, never "now".
 *
 * E2E adds the `encrypted` / `decrypt_failed` wire flags (design
 * §9.1): messages carry their stored flags, and a 1:1 conversation
 * is `encrypted` when its peer's state is ENCRYPTED (read from
 * [E2ePeerRepository]). [observeConversations] also watches the
 * encrypted-address set, so a state flip to ENCRYPTED re-emits the
 * list and the engine's whole-DTO diff pushes a
 * `conversation_updated` for the flipped thread — the desktop
 * re-renders the row badge + composer placeholder. The raw
 * ciphertext is never synced: the DTOs carry the flags, not the
 * bytes.
 */
@Singleton
class RepositorySyncMessageSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: ConversationRepository,
    private val defaultSmsAppChecker: DefaultSmsAppChecker,
    private val envoyerMessage: EnvoyerMessageUseCase,
    private val retrySend: RetrySendUseCase,
    private val sendReaction: SendReactionUseCase,
    private val settings: AppSettingsSource,
    private val scheduledMessageRepository: ScheduledMessageRepository,
    private val scheduleMessageUseCase: ScheduleMessageUseCase,
    private val deleteScheduledMessage: DeleteScheduledMessageUseCase,
    private val contactsRepository: ContactRepository,
    private val blockNumber: BlockNumberUseCase,
    private val unblockNumber: UnblockNumberUseCase,
    // The tunnel-address provider, or null in tests (which never
    // need a tunnel address — [tunnelIp] then answers null).
    private val vpnAddressProvider: VpnAddressProvider? = null,
    // The E2E peer state, or null in tests (which never need an
    // encrypted conversation — every conversation then maps
    // `encrypted = false`).
    private val e2ePeerRepository: E2ePeerRepository? = null,
    // Round 48 — the encrypted-media resolver, or null in tests
    // (which never sync encrypted media — pending messages are
    // then never withheld and relay-media parts read as
    // Unreadable, the safe defaults).
    private val mediaResolver: E2eMediaResolver? = null,
    // Round 49 — the blocklist, or null in tests (which never
    // block a member — a group then maps `encrypted` from the
    // group-capable set alone). A group with a blocked member
    // never encrypts (design §13), so the blocked addresses are
    // subtracted from the group-encrypted set.
    private val blockedRepo: BlockedNumberRepository? = null,
    // Round 67 item 14 — the custom-category store, or null in
    // tests (which never sync custom categories — the frame then
    // carries an empty state, never a crash).
    private val customCategoryRepo: CustomCategoryRepository? = null,
    // Sticker Round B — the pack store, or null in tests (which
    // never resolve a desktop pack sticker against the phone's
    // own packs — the uploaded bytes are then the source, and
    // the sticker send plan still applies to them).
    private val stickerPackRepository: StickerPackRepository? = null,
) : SyncMessageSource {

    /** Serializes all send handling — see the class KDoc. */
    private val sendMutex = Mutex()

    /**
     * Round 72 — the on-disk home of per-chat background images
     * ([ChatBackgroundStore]), built from the app context like
     * the thread screen builds it: the hub reads a stored image
     * back for the snapshot and the forwarder, and stores a
     * linked device's image bytes here on apply. Lazy on purpose:
     * [ChatBackgroundStore] reads `context.filesDir` at build
     * time, and an eager read would make every construction pay
     * for it — including unit tests whose mocked Context doesn't
     * stub `filesDir` — even when no background is ever touched.
     */
    private val backgroundStore by lazy { ChatBackgroundStore(context.filesDir) }

    /**
     * E2E edit/delete — the hub's deleted-message tombstone log,
     * recorded on every delete applied through this glue (and by
     * the phone UI's forwarder into the same file) and replayed
     * to a reconnecting device. Lazy like [backgroundStore]: a
     * mocked Context in tests may not stub `filesDir`.
     */
    private val tombstones by lazy { DeletedMessageTombstones(context.filesDir) }

    /**
     * E2E edit/delete — the mutation manager a linked device's
     * `edit_message` / `delete_message` (scope everyone) applies
     * through, resolved via the entry point (the constructor is
     * at the Detekt 20-parameter cap). Null when Hilt cannot
     * serve it (unit tests with a mocked context) — those
     * actions then fail generically, the safe default.
     */
    private val groupLeaveManager: com.relay.sms.e2e.E2eGroupLeaveManager? by lazy {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                MessageMutationEntryPoint::class.java,
            ).groupLeaveManager()
        }.getOrNull()
    }

    private val mutationManager: E2eMessageMutationManager? by lazy {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                MessageMutationEntryPoint::class.java,
            ).mutationManager()
        }.getOrNull()
    }

    /**
     * Desktop Details "Move to vault" — the guarded
     * conversation-state use case a linked device's
     * `set_vault` applies through, resolved via the entry
     * point like [mutationManager] (the constructor is at the
     * Detekt 20-parameter cap). Null when Hilt cannot serve it
     * (unit tests with a mocked context) — the move then fails
     * generically, the safe default.
     */
    private val toggleConversationState:
        com.relay.sms.domain.usecase.ToggleConversationStateUseCase? by lazy {
            runCatching {
                dagger.hilt.android.EntryPointAccessors.fromApplication(
                    context,
                    VaultSyncEntryPoint::class.java,
                ).toggleConversationState()
            }.getOrNull()
        }

    /**
     * Disappearing messages — the setting manager a linked
     * device's `set_disappearing_timer` applies through on an
     * encrypted conversation, resolved via the entry point
     * like [mutationManager] (the constructor is at the Detekt
     * 20-parameter cap). Null when Hilt cannot serve it (unit
     * tests with a mocked context) — an encrypted pick then
     * fails generically, the safe default.
     */
    private val disappearingSettingManager: DisappearingSettingManager? by lazy {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                E2eThreadEntryPoint::class.java,
            ).disappearingSettingManager()
        }.getOrNull()
    }

    /**
     * HD-send recovery — the retained chunk-source store, resolved
     * via the entry point like [mutationManager]. The hub retains
     * every linked-device chunk part as it passes through, so a
     * peer's missing-chunk request can be answered from the hub
     * even when the send was initiated on tablet/desktop.
     */
    private val chunkRetainedStore: E2eChunkRetainedStore? by lazy {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ChunkRecoveryEntryPoint::class.java,
            ).chunkRetainedStore()
        }.getOrNull()
    }

    /** HD-send recovery — the missing-chunk request manager (write-back). */
    private val chunkRecoveryManager: ChunkRecoveryManager? by lazy {
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ChunkRecoveryEntryPoint::class.java,
            ).chunkRecoveryManager()
        }.getOrNull()
    }

    /**
     * Round 48 — (conversationId, messageId) pairs withheld as
     * decrypt-pending: an incoming encrypted-media message whose
     * key has not arrived yet is NOT synced (the desktop must
     * never see a ciphertext part). The pair stays here until the
     * key lands — then the engine's key-arrival collector
     * re-pushes the conversation and [messagesAfter] re-includes
     * the message even when later messages were already pushed
     * past its id. The set is the only memory of a withhold: the
     * message table never changes on a key arrival (except the
     * round-71 caption restore, which only writes a body), so
     * without it a revived message would be missed forever. Synchronized:
     * the engine calls the message queries from several
     * coroutines. Entries leave when the message is delivered,
     * or when it is deleted (the re-inclusion read finds
     * nothing); a message that times out to failed is delivered
     * by the same re-inclusion path (it is no longer pending).
     */
    private val withheldMediaMessages =
        Collections.synchronizedSet(mutableSetOf<Pair<Long, Long>>())

    /**
     * In-flight uploads, keyed by sanitized client key + index (see
     * [uploadKey]). Guarded by [sendMutex]: uploads for one send are
     * sequential anyway, and two devices uploading concurrently must
     * not interleave in one staging dir. A completed upload leaves
     * the map — the send finds its file on disk by name, so a
     * restart between upload and send still sends.
     */
    private val uploads = mutableMapOf<String, UploadSession>()

    /** Last reaction SMS dispatched per message, for the phone's 60 s same-emoji dedup. */
    private val recentReactionDispatches = mutableMapOf<Long, ReactionDispatch>()

    override suspend fun conversations(): List<SyncedConversation> {
        val counts = repository.messageCountsByConversation()
        val encrypted = e2ePeerRepository?.encryptedAddresses().orEmpty()
        val groupEncrypted = groupEncryptedAddresses()
        return allConversations().first()
            .sortedByDescending { it.lastMessageAt }
            .map { it.toSynced(counts[it.id] ?: 0, encrypted, groupEncrypted) }
    }

    override fun observeConversations(): Flow<List<SyncedConversation>> {
        // E2E (§9.2): the list also re-emits when the
        // encrypted-address set changes, so a peer-state flip to
        // ENCRYPTED reaches the engine's whole-DTO diff — which
        // pushes a `conversation_updated` for the flipped thread —
        // without any conversation row changing. Without the peer
        // repository (tests) the set is empty and every conversation
        // maps `encrypted = false`, as before.
        // Round 49 — the same for groups: the group-capable set
        // and the blocklist are combine arms too, so a member flip
        // (or a block/unblock) re-emits the list and the engine
        // pushes a `conversation_updated` for the flipped group.
        val encryptedAddresses = e2ePeerRepository?.observeEncryptedAddresses()
            ?: flowOf(emptySet())
        val groupEncryptedAddresses = e2ePeerRepository?.observeGroupEncryptedAddresses()
            ?: flowOf(emptySet())
        val blockedAddresses = blockedRepo?.observe()?.map { blocked ->
            blocked.map { it.normalizedNumber.canonicalPhone() }.toSet()
        } ?: flowOf(emptySet())
        return combine(
            allConversations(),
            encryptedAddresses,
            groupEncryptedAddresses,
            blockedAddresses,
        ) { list, encrypted, groupEncrypted, blocked ->
            val counts = repository.messageCountsByConversation()
            list.sortedByDescending { it.lastMessageAt }
                .map { it.toSynced(counts[it.id] ?: 0, encrypted, groupEncrypted - blocked) }
        }
    }

    /**
     * Round 49 — the one-shot group-encrypted set for the
     * snapshot paths ([conversations], [createConversation]): the
     * ENCRYPTED + group-capable addresses MINUS the blocked
     * addresses (a group with a blocked member never encrypts,
     * design §13). The blocklist snapshot holds normalized
     * numbers, canonicalized before the subtraction.
     */
    private suspend fun groupEncryptedAddresses(): Set<String> {
        val groupEncrypted = e2ePeerRepository?.groupEncryptedAddresses().orEmpty()
        val blocked = blockedRepo?.blockedNormalizedSnapshot().orEmpty()
            .map { it.canonicalPhone() }.toSet()
        return groupEncrypted - blocked
    }

    /**
     * `observeAll`'s parameter means "archived ONLY", not "include
     * archived" — both halves are needed for the whole list, plus
     * the Vault half ([ConversationRepository.observeVaultForSync],
     * ungated by the phone's Vault session): vault conversation
     * sync streams Vault rows flagged `in_vault`, and the ENGINE
     * filters them out for a session that did not declare
     * `supports_vault_conversations`. The three lists are
     * disjoint by construction (`in_vault` / `archived` in the
     * DAO queries), so no row can appear twice.
     */
    private fun allConversations(): Flow<List<Conversation>> =
        combine(
            repository.observeAll(false),
            repository.observeAll(true),
            repository.observeVaultForSync(),
        ) { active, archived, vault -> active + archived + vault }

    override suspend fun messagesBefore(
        conversationId: Long,
        beforeId: Long,
        limit: Int,
    ): List<SyncedMessage> =
        repository.messagesBefore(conversationId, beforeId, limit)
            .filterSyncable()
            .map { it.toSynced() }

    override suspend fun messagesAfter(conversationId: Long, afterId: Long): List<SyncedMessage> {
        val fresh = repository.messagesAfter(conversationId, afterId)
        // Round 48 — re-include messages withheld earlier in this
        // session whose keys have since arrived: they sit BELOW
        // afterId (later messages were already pushed past them),
        // so the plain `id > afterId` query would never return
        // them. Sorted back into id order before mapping.
        val revived = withheldDecryptable(conversationId)
        return (fresh + revived).sortedBy { it.id }
            .filterSyncable()
            .map { it.toSynced() }
    }

    /**
     * Round 48 — drops decrypt-pending media messages from a page
     * (recording the withhold — see [isPendingMedia]). A suspend
     * loop, not `filterNot`: the pending check reads key rows.
     */
    private suspend fun List<Message>.filterSyncable(): List<Message> {
        val out = ArrayList<Message>(size)
        for (message in this) if (!isPendingMedia(message)) out += message
        return out
    }

    /**
     * Round 48 — whether a message is decrypt-pending: an incoming
     * encrypted MMS with a relay-media part whose key has not
     * arrived yet. Pending messages are withheld from the desktop
     * (it must never see a ciphertext part); the withhold is
     * recorded in [withheldMediaMessages] so the key-arrival
     * re-inclusion can find the message again. A message that is
     * no longer pending clears its entry. Failed messages are NOT
     * pending — they sync with `decryptFailed = true` and the
     * desktop renders the placeholder. Outgoing encrypted media
     * is never pending (the sender keeps the plaintext original,
     * so its parts are never relay-media named).
     */
    private suspend fun isPendingMedia(message: Message): Boolean {
        val resolver = mediaResolver ?: return false
        // Only an incoming encrypted MMS with relay-media parts can
        // be pending; anything else clears its withheld entry (a
        // no-op when none exists) instead of leaving it stale.
        // Round 48 CI fix — the four-way disjunction tripped
        // ComplexCondition (threshold 4); split into two named
        // checks, each a single conjunction.
        val isIncomingMms = message.isIncoming && message.type == Message.Type.MMS
        val isEncryptedOk = message.encrypted && !message.decryptFailed
        val relayParts = if (!isIncomingMms || !isEncryptedOk) {
            emptyList()
        } else {
            message.attachments.filter {
                RelayMediaFilename.isEncryptedPart(it.mimeType, it.fileName)
            }
        }
        val pending = relayParts.any { resolver.keyFor(it) == null }
        val key = message.conversationId to message.id
        if (pending) {
            withheldMediaMessages.add(key)
        } else {
            withheldMediaMessages.remove(key)
        }
        return pending
    }

    /**
     * Round 48 — the withheld messages of one conversation that
     * are decryptable now (their keys arrived, or the prune
     * failed them — failed is deliverable too). Each id is
     * re-read by `messagesBefore(id + 1, 1)`, which returns
     * exactly the row with this id with its attachments
     * (`findMessageByIdForSync` does not load attachments by design);
     * a deleted message leaves the set quietly. Delivered ids
     * leave the set here — the caller maps them this round.
     */
    private suspend fun withheldDecryptable(conversationId: Long): List<Message> {
        val ids = withheldMediaMessages
            .filter { it.first == conversationId }
            .map { it.second }
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<Message>()
        for (id in ids) {
            val msg = repository.messagesBefore(conversationId, id + 1, 1)
                .firstOrNull()
                ?.takeIf { it.id == id }
            if (msg == null) {
                withheldMediaMessages.remove(conversationId to id)
            } else if (!isPendingMedia(msg)) {
                withheldMediaMessages.remove(conversationId to id)
                out += msg
            }
        }
        return out
    }

    /**
     * Round 69 — the decrypted caption for the desktop: the
     * first relay-media part whose key carries an encrypted
     * caption ([E2eMediaResolver.decryptCaption]) — only the
     * first file's key message carries one. Null when no part
     * has one (an old sender, or no caption): the desktop then
     * shows the stored body, which is the plain caption for an
     * old sender and empty for a new sender's caption-less
     * media. Pending messages never reach here (withheld
     * upstream until their keys land).
     */
    private suspend fun Message.decryptedCaption(): String? {
        val resolver = mediaResolver ?: return null
        for (attachment in attachments) {
            if (!RelayMediaFilename.isEncryptedPart(attachment.mimeType, attachment.fileName)) {
                continue
            }
            val caption = resolver.keyFor(attachment)?.let { resolver.decryptCaption(it) }
            if (caption != null) return caption
        }
        return null
    }

    /**
     * Round 48 — domain → wire mapping with media-key metadata:
     * a relay-media attachment WITH a key row maps its ORIGINAL
     * mime/name/size (the desktop renders from these — the
     * stored row describes the ciphertext part). Without a key
     * row the message is withheld upstream, so this mapping
     * never sees a pending part — except a race (the key pruned
     * between the filter and the map), in which case the stored
     * ciphertext metadata maps as-is and the desktop shows a
     * generic file until the failed state reaches it on the next
     * message or reconnect.
     */
    private suspend fun Message.toSynced(): SyncedMessage = SyncedMessage(
        id = id.toString(),
        conversationId = conversationId.toString(),
        address = address,
        // Round 69 — the desktop gets the DECRYPTED caption
        // (the stored body is empty for a new sender: the
        // caption rides the key message, not the MMS text
        // part); an old sender's plain caption is the stored
        // body already.
        body = decryptedCaption() ?: body,
        type = type.name.lowercase(),
        direction = direction.name.lowercase(),
        date = date,
        dateSent = dateSent,
        read = read,
        starred = starred,
        status = status.name.lowercase(),
        errorCode = errorCode,
        replyToMessageId = replyToMessageId?.toString(),
        // Item 7 — the quote snapshot rides the frame like the
        // reply id, so a linked device renders the fallback quote
        // when the target is missing or deleted. Omitted on the
        // wire while null (both fields have defaults).
        replyQuoteSender = replyQuoteSender,
        replyQuoteText = replyQuoteText,
        reaction = reactionEmoji,
        reactionBy = reactionByAddress,
        reactionIsOwn = reactionIsOwn,
        attachments = attachments.map { it.toSyncedWithKey() },
        clientMessageId = clientMessageId,
        // E2E (§9.1): the stored flags, not the bytes — the `ciphertext`
        // column never leaves the hub.
        encrypted = encrypted,
        decryptFailed = decryptFailed,
        // Round 69 — the peer's first-read time, or null while
        // unread (omitted on the wire then); first-read only.
        readAt = readAt,
        // E2E edit/delete — the stable E2E identity and the
        // edited markers, so a linked device offers Edit /
        // Delete for everyone on the user's own encrypted text
        // and renders "Edited". Omitted while at their defaults.
        e2eMessageId = e2eMessageId,
        editedAt = editedAt,
        editRevision = editRevision,
        viaDirect = viaDirect,
    )

    /** Round 48 — one attachment → its wire DTO, substituting key metadata when keyed. */
    private suspend fun Attachment.toSyncedWithKey(): SyncedAttachment {
        val resolver = mediaResolver
        val key = if (resolver != null &&
            RelayMediaFilename.isEncryptedPart(mimeType, fileName)
        ) {
            resolver.keyFor(this)
        } else {
            null
        }
        val mapped = if (key != null) withMediaKey(key) else this
        return mapped.toSynced().copy(
            thumbBase64 = withContext(Dispatchers.IO) {
                syncThumbBase64(context, mapped, key?.let { resolver?.thumbJpeg(it) })
            },
        )
    }

    override suspend fun totalMessageCount(): Long = repository.totalMessageCount()

    override suspend fun messageCountsByConversation(): Map<Long, Int> =
        repository.messageCountsByConversation()

    override suspend fun maxMessageId(): Long = repository.maxMessageId()

    override suspend fun maxMessageId(includeVault: Boolean): Long =
        if (includeVault) {
            repository.maxMessageIdIncludingVault()
        } else {
            repository.maxMessageId()
        }

    override suspend fun isVaultConversation(conversationId: Long): Boolean =
        repository.findById(conversationId)?.inVault == true

    override suspend fun conversationIdForMessage(messageId: Long): Long? =
        repository.findMessageByIdForSync(messageId)?.conversationId

    override fun observeMessageStates(ids: List<Long>): Flow<List<MessageState>> {
        if (ids.isEmpty()) return flowOf(emptyList())
        return repository.observeMessageStates(ids).map { states ->
            states.map { it.toSynced() }
        }
    }

    override suspend fun readiness(): Readiness {
        val smsGranted =
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED
        if (!smsGranted) return Readiness.NoSmsPermission
        if (repository.totalMessageCount() == 0L) return Readiness.MirrorEmpty
        return Readiness.Ready
    }

    override suspend fun isDefaultSmsApp(): Boolean = defaultSmsAppChecker.isDefault()

    override suspend fun tunnelIp(): String? = vpnAddressProvider?.currentTunnelIpv4()

    // -- Slice 5: contact sync ----------------------------------------

    /**
     * Contacts-permission fix — a refused read THROWS [SecurityException]
     * on purpose, it is never swallowed into an empty list: an empty list
     * would read as "this phone has zero contacts" and wipe the desktop's
     * contacts. Both callers handle the throw: [com.relay.sms.sync.SyncEngine]
     * maps it to a `contacts_error` frame (`hub_no_contacts_access`, with
     * Retry on the desktop) and the live-delta path in `SyncServer` skips
     * the delta. Do not catch it here.
     */
    override suspend fun contacts(): List<SyncedContact> {
        return contactsRepository.listAllDetailed().mapNotNull { it.toSynced() }
    }

    override suspend fun openAvatar(address: String): AvatarOpenResult {
        return try {
            val stream = contactsRepository.openPhotoStream(address)
            if (stream == null) AvatarOpenResult.Unknown else AvatarOpenResult.Opened(stream)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The provider read failed (permission revoked mid-flight,
            // provider died) — the photo is unreadable, not a crash,
            // and the engine answers `unknown_attachment` for it.
            // (The log carries no address: contact numbers never
            // reach the log.)
            Timber.w(e, "RepositorySyncMessageSource: avatar open failed")
            AvatarOpenResult.Unknown
        }
    }

    override suspend fun contactsReadiness(): ContactReadiness {
        // NOT `ContextCompat.checkSelfPermission`: core 1.19's
        // version takes a pre-33 branch (for POST_NOTIFICATIONS)
        // that calls `TextUtils.equals` — a Stub! on plain-JVM unit
        // tests, which is exactly why the location permission tests
        // fail locally. The framework `checkSelfPermission` is API
        // 23+ and minSdk is 26, so the direct call is precisely
        // what ContextCompat does on device for READ_CONTACTS (the
        // special case does not apply to it) — and it stays
        // mockable in tests without touching `Process`.
        val granted =
            context.checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) return ContactReadiness.NoContactsPermission
        // Belt and braces: the permission can be revoked between the
        // check and the read, and the provider throws
        // `SecurityException` when it is denied — a throw from the
        // probe is not-ready, never a crash. The probe is a one-row
        // provider query, NOT a full contacts scan: this check runs
        // on every connect and every contact-change delta, and the
        // old full Phone-table scan here (on top of the detailed
        // snapshot read that follows) was pure battery cost. An
        // empty address book probes Ready — zero contacts is a
        // readable answer, never a refusal.
        return try {
            contactsRepository.probeContactsReadable()
            ContactReadiness.Ready
        } catch (e: SecurityException) {
            // The permission was revoked between the check and the
            // read (or the provider refuses despite it) — not-ready,
            // never a crash.
            Timber.d(e, "RepositorySyncMessageSource: contacts probe refused")
            ContactReadiness.NoContactsPermission
        }
    }

    // -- Round 3: contact photo from the desktop -----------------------

    override suspend fun setContactPhoto(address: String, photoBytes: ByteArray): ActionResult {
        // The direct `checkSelfPermission` (not ContextCompat's —
        // see `contactsReadiness`): the framework call stays
        // mockable in tests and is precisely what ContextCompat does
        // on device for WRITE_CONTACTS. A background service cannot
        // show a permission dialog, so a missing grant is an error
        // the desktop shows — the user grants it from the Linked
        // devices screen (or the phone's app settings) and picks
        // again. Never a crash, never a silent drop.
        val granted =
            context.checkSelfPermission(Manifest.permission.WRITE_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) return noContactsWrite()
        return try {
            when (contactsRepository.setContactPhoto(address, photoBytes)) {
                ContactPhotoWriteResult.Ok -> ActionResult(ok = true)
                ContactPhotoWriteResult.NotFound -> ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.UNKNOWN_CONTACT,
                    message = "There's no contact for this number on the phone.",
                )
                ContactPhotoWriteResult.NoPermission -> noContactsWrite()
                ContactPhotoWriteResult.Failed -> ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.INTERNAL,
                    message = "The photo couldn't be saved on the phone.",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            // The permission was revoked between the check and the
            // write — not-granted, never a crash.
            Timber.d(e, "RepositorySyncMessageSource: contact photo write refused")
            noContactsWrite()
        } catch (e: Exception) {
            Timber.w(e, "RepositorySyncMessageSource: set contact photo failed")
            ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The photo couldn't be saved on the phone.",
            )
        }
    }

    // -- Slice 3: send + write-back -----------------------------------

    override suspend fun sendMessage(
        clientMessageId: String,
        conversationId: Long,
        body: String,
        replyToMessageId: Long?,
        attachments: List<SendAttachmentInput>?,
    ): SendResult {
        val hasAttachments = !attachments.isNullOrEmpty()
        val tooLong = body.toByteArray(Charsets.UTF_8).size >
            SyncProtocol.MAX_SEND_BODY_BYTES
        if ((body.isBlank() && !hasAttachments) || tooLong) {
            return SendResult.Failed(
                if (tooLong) {
                    SyncProtocol.MessageFailed.MESSAGE_TOO_LONG
                } else {
                    SyncProtocol.MessageFailed.INTERNAL
                },
                if (tooLong) {
                    "The message is too long to send."
                } else {
                    "The message could not be sent."
                },
            )
        }
        val conversation = resolveActionTarget(conversationId)
            ?: return SendResult.Failed(
                SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                "Conversation not found.",
            )
        // Carrier-safe pauses automatic traffic only: media a
        // linked-device user explicitly sends is never refused
        // here. The sending device stops remaining chunks if a
        // fresh carrier notice arrives mid-dispatch.
        return sendMutex.withLock {
            val existing = repository.findMessageByClientMessageId(clientMessageId)
            if (existing != null) {
                return@withLock storedResult(existing)
            }
            // Dedup first: a seen key never consults the uploads.
            // Only an unseen key maps its attachments — a missing
            // staging file refuses the send as `upload_expired`
            // (the desktop re-uploads, then re-sends, same key),
            // never as a half-built MMS.
            val payloads = if (!attachments.isNullOrEmpty()) {
                when (val mapped = mapAttachments(clientMessageId, conversation, attachments)) {
                    is AttachmentMapping.Ok -> mapped.payloads
                    is AttachmentMapping.Failed ->
                        return@withLock SendResult.Failed(mapped.code, mapped.message)
                }
            } else {
                emptyList()
            }
            // Chunked transfers are encrypted-thread only, and HD
            // media/sticker chunks obey the phone's HD-sending
            // setting — a linked device must not bypass either by
            // naming parts itself. Pack chunks keep the pack-send
            // rule (Relay/encrypted only, no HD toggle).
            val chunkRefs = payloads.mapNotNull { parseChunkTransfer(it.displayName) }
            if (chunkRefs.isNotEmpty()) {
                val hdOff = chunkRefs.any { it.kindKey != "pack" } &&
                    !(settings.hydratedOrNull() ?: AppSettings()).sending.effectiveChunkedHdSending
                if (!isEncryptedConversation(conversation) || hdOff) {
                    return@withLock SendResult.Failed(
                        SyncProtocol.MessageFailed.SEND_FAILED,
                        "HD sending isn't available for this conversation.",
                    )
                }
            }
            // Cancel tombstone (2026-12-15): a chunk payload for
            // a cancelled transfer never dispatches from the hub,
            // even if the linked device keeps sending parts.
            if (chunkRefs.any {
                    com.relay.sms.e2e.HdTransferCancelStore(context)
                        .isCancelled(it.transferId)
                }
            ) {
                return@withLock SendResult.Failed(
                    SyncProtocol.MessageFailed.SEND_FAILED,
                    "That send was cancelled.",
                )
            }
            // Bulk pack chunks wait out a carrier cooldown, like
            // the phone's own pack send: dispatching dozens of
            // MMS into an active block only collects notices.
            // Ordinary linked text/HD is never refused here.
            val packChunk = chunkRefs.firstOrNull { it.kindKey == "pack" }
            if (packChunk != null && packChunk.total > 1 &&
                runCatching {
                    com.relay.sms.system.carrier.CarrierBlockStore(context)
                        .isAutomaticBlocked()
                }.getOrDefault(false)
            ) {
                return@withLock SendResult.Failed(
                    SyncProtocol.MessageFailed.SEND_FAILED,
                    "Pack not sent: your carrier blocked messages " +
                        "recently. Try again after Carrier-safe mode " +
                        "turns off.",
                )
            }
            // Linked-device chunks pace at the hub like phone
            // chunks (pack chunks far slower): this seam had
            // no pacing at all, so a desktop/tablet pack or HD
            // burst left as fast as uploads arrived.
            val chunkPermit = if (chunkRefs.isNotEmpty()) {
                com.relay.sms.system.carrier.CarrierBlockStore.paceChunkSend(
                    if (packChunk != null) {
                        com.relay.sms.system.carrier.CarrierBlockStore
                            .PACK_CHUNK_PACING_MS
                    } else {
                        com.relay.sms.system.carrier.CarrierBlockStore
                            .CHUNK_PACING_MS
                    },
                )
            } else {
                null
            }
            // Recheck the tombstone after the pacing wait: a
            // cancel tapped while this chunk waited for its
            // window slot must stop it at the hub too.
            if (chunkRefs.any {
                    com.relay.sms.e2e.HdTransferCancelStore(context)
                        .isCancelled(it.transferId)
                }
            ) {
                chunkPermit?.release()
                return@withLock SendResult.Failed(
                    SyncProtocol.MessageFailed.SEND_FAILED,
                    "That send was cancelled.",
                )
            }
            // HD-send recovery — retain chunk parts on the hub as
            // they pass through (tablet/desktop-initiated HD): the
            // peer's missing-chunk request lands here, not on the
            // linked device. Best-effort; never fails the send.
            retainChunkParts(payloads, conversation)
            // Non-cancellable: a dropped session mid-send must not
            // strand the message between the mirror write and the
            // radio dispatch. The send completes, the ack is lost,
            // and the desktop's reconnect retry hits the dedup above.
            // Item 7 — the hub resolves the reply snapshot from
            // its own rows: the linked device sends only the
            // target id, and the wire (visible block / encrypted
            // envelope) needs the quoted text. A missing target (or
            // a lookup failure) sends without a snapshot — the
            // reply still goes out with its id.
            val replyQuote = replyToMessageId?.let { targetId ->
                runCatching { repository.findMessageByIdForSync(targetId) }.getOrNull()
                    // Only a target in THIS conversation may be
                    // quoted: naming another thread's message
                    // (a Vault one included) must not pull its
                    // text into this send.
                    ?.takeIf { it.conversationId == conversationId }
                    ?.let {
                        ReplyQuote(senderAddress = it.address, text = it.body)
                    }
            }
            val outcome = withContext(NonCancellable) {
                envoyerMessage(
                    recipients = conversation.addresses,
                    body = body,
                    attachments = payloads,
                    replyToMessageId = replyToMessageId,
                    replyQuote = replyQuote,
                    clientMessageId = clientMessageId,
                )
            }
            when (outcome) {
                is Outcome.Success ->
                    chunkPermit?.bind(outcome.value.dispatched)
                is Outcome.Failure -> chunkPermit?.release()
            }
            mapSendOutcome(outcome)
        }
    }

    /**
     * HD-send recovery — retain any chunk-named payload parts in
     * the hub's retained store (assembled into the source once
     * every part has passed through; individual parts serve
     * resends before that). Non-chunk payloads are ignored.
     */
    private fun retainChunkParts(
        payloads: List<SendMediaMmsUseCase.AttachmentPayload>,
        conversation: Conversation,
    ) {
        val store = chunkRetainedStore ?: return
        val chunkPayloads = payloads.mapNotNull { payload ->
            parseChunkTransfer(payload.displayName)?.let { ref -> payload to ref }
        }
        for ((payload, ref) in chunkPayloads) {
            val (kind, extension) = when {
                ref.kindKey.startsWith("m:") ->
                    E2eChunkRequest.KIND_MEDIA to ref.kindKey.removePrefix("m:")
                ref.kindKey.startsWith("s:") ->
                    E2eChunkRequest.KIND_STICKER to ref.kindKey.removePrefix("s:")
                else -> E2eChunkRequest.KIND_PACK to "zip"
            }
            val bytes = runCatching { payload.file.readBytes() }.getOrNull()
            if (bytes == null) continue
            store.retainPart(
                transferId = ref.transferId,
                kind = kind,
                extension = extension,
                index = ref.index,
                total = ref.total,
                bytes = bytes,
                addresses = conversation.addresses.map { it.raw },
                conversationId = conversation.id,
            )
        }
    }

    /**
     * The dedup answer for a key this phone has already seen. Pending
     * / sent / delivered → the stored result, never a re-send. Failed
     * → re-dispatch the existing row via the phone's own retry path
     * (it opens a numbered attempt, so late receipts from the first
     * try can't corrupt the second).
     */
    private suspend fun storedResult(existing: Message): SendResult {
        if (existing.status != Message.Status.FAILED) {
            return SendResult.Sent(existing.id, existing.status.name.lowercase())
        }
        return when (val retried = retrySend(existing.id)) {
            is Outcome.Success -> SendResult.Sent(existing.id, Message.Status.PENDING.name.lowercase())
            is Outcome.Failure -> when (retried.error) {
                AppError.RecipientBlocked -> SendResult.Failed(
                    SyncProtocol.MessageFailed.BLOCKED_RECIPIENT,
                    "The recipient is blocked.",
                )
                // A group MMS row or a group echo can't be
                // re-dispatched — the phone can't retry those either
                // (tap-to-retry is SMS-only). The message stays
                // failed; the user sends it again from the phone.
                AppError.MmsRetryUnsupported, AppError.GroupEchoRetryUnsupported -> SendResult.Failed(
                    SyncProtocol.MessageFailed.SEND_FAILED,
                    "This message can't be sent again automatically. Send it again from the phone.",
                )
                else -> SendResult.Failed(
                    SyncProtocol.MessageFailed.SEND_FAILED,
                    "The message could not be sent.",
                )
            }
        }
    }

    private suspend fun mapSendOutcome(outcome: Outcome<SendReport>): SendResult {
        if (outcome is Outcome.Failure) {
            return when (outcome.error) {
                AppError.NotDefaultSmsApp -> SendResult.Failed(
                    SyncProtocol.MessageFailed.HUB_NOT_DEFAULT_SMS,
                    "Relay on the phone isn't your default messaging app.",
                )
                AppError.RecipientBlocked -> SendResult.Failed(
                    SyncProtocol.MessageFailed.BLOCKED_RECIPIENT,
                    "The recipient is blocked.",
                )
                else -> SendResult.Failed(
                    SyncProtocol.MessageFailed.SEND_FAILED,
                    "The message could not be sent.",
                )
            }
        }
        val report = (outcome as Outcome.Success).value
        // The row the desktop shows: the group echo for a broadcast
        // group send, else the single dispatched row (a group MMS
        // dispatches exactly one row — the group row).
        val messageId = report.groupEchoId ?: report.dispatched.firstOrNull()
            ?: return SendResult.Failed(
                SyncProtocol.MessageFailed.SEND_FAILED,
                "The message could not be sent.",
            )
        // The ack status is the row's status at ack time: normally
        // PENDING, but a broadcast group echo is frozen SENT (all
        // dispatched) or FAILED (some failed) at write time.
        val status = repository.findMessageByIdForSync(messageId)?.status?.name?.lowercase()
            ?: Message.Status.PENDING.name.lowercase()
        return SendResult.Sent(messageId, status, report.blocked.size)
    }

    // -- Phase 2: scheduled sends --------------------------------------

    override suspend fun scheduleMessage(
        clientMessageId: String,
        conversationId: Long,
        body: String,
        sendAt: Long,
    ): ScheduleResult = scheduleMessage(clientMessageId, conversationId, body, sendAt, null)

    override suspend fun scheduleMessage(
        clientMessageId: String,
        conversationId: Long,
        body: String,
        sendAt: Long,
        recurrence: SyncProtocol.RecurrenceWire?,
    ): ScheduleResult {
        // Relay Pro — a present recurrence must be inside the
        // desktop contract, and Pro must be active on the hub:
        // an out-of-contract object is refused rather than
        // silently scheduled one-time (the sender would believe
        // a series exists), and a valid one without Pro is
        // pro_required. The client key rides as the series key
        // so cancelling by it cancels the whole series even
        // after the first occurrence fired and spawned a keyless
        // next row.
        val rule = recurrence?.toRuleOrNull(
            firstSendAtMs = sendAt,
            zone = java.time.ZoneId.systemDefault(),
            seriesKey = clientMessageId,
        )
        // One validation expression (not three early returns — the
        // Detekt return cap): a blank body (the desktop refuses blank
        // bodies client-side, so this is a client bug — and unlike
        // `sendMessage` there is no photo-only exception, since a
        // scheduled send from the desktop carries no attachments), a
        // body over the wire cap, or a time in the past (the
        // scheduler itself refuses a past time too — this is the
        // clearer message for it).
        val badRecurrence = recurrence != null &&
            (rule == null || rule.untilMs?.let { it < sendAt } == true)
        val validation = when {
            badRecurrence ->
                ScheduleResult.Failed(
                    SyncProtocol.MessageFailed.INVALID_REQUEST,
                    "Unknown repeat rule.",
                )
            rule != null && !ProEntitlement.isPro -> ScheduleResult.Failed(
                SyncProtocol.MessageFailed.PRO_REQUIRED,
                "Recurring scheduled messages are Relay Pro.",
            )
            body.isBlank() -> ScheduleResult.Failed(
                SyncProtocol.MessageFailed.INTERNAL,
                "The message could not be scheduled.",
            )
            body.toByteArray(Charsets.UTF_8).size > SyncProtocol.MAX_SEND_BODY_BYTES ->
                ScheduleResult.Failed(
                    SyncProtocol.MessageFailed.MESSAGE_TOO_LONG,
                    "The message is too long to send.",
                )
            sendAt <= System.currentTimeMillis() -> ScheduleResult.Failed(
                SyncProtocol.MessageFailed.INTERNAL,
                "The scheduled time must be in the future.",
            )
            else -> null
        }
        if (validation != null) return validation
        val conversation = resolveActionTarget(conversationId)
            ?: return ScheduleResult.Failed(
                SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                "Conversation not found.",
            )
        return sendMutex.withLock {
            // Dedup BEFORE creating anything: a scheduled row
            // already carrying this key answers with its id — never
            // a second scheduled message. A key whose message
            // already fired is covered by the Slice 3 row dedup
            // (same key on the sent row): the desktop reconciles it
            // via `message_new` carrying the key, and the ack
            // echoes the requested time (a sent row carries no
            // scheduled time of its own).
            val scheduled = scheduledMessageRepository.findByClientMessageId(clientMessageId)
            if (scheduled != null) {
                return@withLock ScheduleResult.Scheduled(
                    scheduled.id,
                    scheduled.scheduledAt,
                    scheduled.recurrence?.toWire(),
                )
            }
            // A retry after the first occurrence fired: the
            // pending row is the spawned keyless occurrence,
            // found by its series key — never a second series.
            // The echo is the requested rule (the one the hub
            // accepted), not the remaining count.
            val seriesRow = if (rule != null) {
                scheduledMessageRepository.allUnsettled().firstOrNull {
                    it.recurrence?.seriesKey == clientMessageId &&
                        it.state == ScheduledMessage.State.PENDING
                }
            } else {
                null
            }
            if (seriesRow != null) {
                return@withLock ScheduleResult.Scheduled(
                    seriesRow.id,
                    seriesRow.scheduledAt,
                    recurrence,
                )
            }
            val sent = repository.findMessageByClientMessageId(clientMessageId)
            if (sent != null) {
                return@withLock ScheduleResult.Scheduled(sent.id, sendAt)
            }
            // The phone's own scheduler does the work — same store,
            // same WorkManager job, same fire path as a schedule
            // made on the phone. No default-SMS refusal here: the
            // phone's scheduler accepts while another app holds the
            // role and only fails at fire time, so this mirrors it.
            when (
                val outcome = scheduleMessageUseCase(
                    conversationId = conversation.id,
                    addresses = conversation.addresses,
                    body = body,
                    whenEpochMillis = sendAt,
                    subId = null,
                    clientMessageId = clientMessageId,
                    recurrence = rule,
                )
            ) {
                is Outcome.Success -> ScheduleResult.Scheduled(
                    outcome.value,
                    sendAt,
                    rule?.toWire(),
                )
                is Outcome.Failure -> ScheduleResult.Failed(
                    SyncProtocol.MessageFailed.INTERNAL,
                    "The message could not be scheduled.",
                )
            }
        }
    }

    override suspend fun cancelScheduledMessage(clientMessageId: String): CancelResult =
        sendMutex.withLock {
            try {
                // Idempotent: no row carrying this key means the
                // schedule is already gone — cancelled, deleted, or
                // never scheduled — or its message already fired (the
                // key now lives on the sent row, and the desktop
                // reconciled it via `message_new`). Either way the
                // schedule is gone: ack, don't fail.
                // The pending row itself, or — after the first
                // occurrence of a recurring series fired — the
                // spawned keyless occurrence carrying the series
                // key: cancelling by the client key cancels the
                // whole series, never just the first send.
                val scheduled = scheduledMessageRepository.findByClientMessageId(clientMessageId)
                    ?: scheduledMessageRepository.allUnsettled().firstOrNull {
                        it.recurrence?.seriesKey == clientMessageId &&
                            it.state == ScheduledMessage.State.PENDING
                    }
                    ?: return@withLock CancelResult.Cancelled
                // The phone's own delete path: cancel the scheduled
                // work + delete the row (and its attachments — a
                // file a sent message still cites is kept by the
                // citation count, so deleting a fired row's trace
                // never empties a bubble). The row is gone, so the
                // key is free for a later schedule with the same key.
                deleteScheduledMessage(scheduled.id)
                CancelResult.Cancelled
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A genuine internal failure — the lookup or the
                // delete itself threw — is the only cancel that
                // answers `message_failed`.
                Timber.w(e, "RepositorySyncMessageSource: cancel scheduled failed")
                CancelResult.Failed(
                    SyncProtocol.MessageFailed.INTERNAL,
                    "The scheduled message could not be cancelled.",
                )
            }
        }

    // -- Round 71: scheduled listing + cancel by row id -------------

    override suspend fun pendingScheduledMessages(): List<SyncProtocol.ScheduledMessageEntry> =
        pendingScheduledMessages(includeVault = false)

    override suspend fun pendingScheduledMessages(
        includeVault: Boolean,
    ): List<SyncProtocol.ScheduledMessageEntry> =
        // A throwing read (not a fail-soft flow): a database failure
        // propagates, and the engine skips the frame — an empty list
        // from a failed read would wrongly clear the desktop's
        // phone-originated entries. The flow is the screen's own
        // `observePending` (PENDING + the SENDING claim, which
        // projects to PENDING), so vault rows are masked by the same
        // rule, and sent / failed / cancelled / interrupted rows
        // never appear. Only phone-created rows are listed: a row
        // carrying a client key is the desktop's own schedule, which
        // it already tracks — the snapshot is the set it cannot
        // otherwise learn. With `includeVault` the rows come
        // from the unmasked unsettled set instead (see
        // [pendingScheduleRows]).
        pendingScheduleRows(includeVault).mapNotNull { row ->
            val conversationId = row.conversationId
            // A linked-device series' spawned occurrence is also
            // skipped: its originator tracks and advances its own
            // record and cancels by client key, so listing it here
            // would duplicate it on that device.
            val skip = row.state != ScheduledMessage.State.PENDING ||
                row.clientMessageId != null ||
                row.recurrence?.seriesKey != null ||
                conversationId == null
            if (skip) {
                null
            } else {
                SyncProtocol.ScheduledMessageEntry(
                    messageId = row.id.toString(),
                    conversationId = conversationId.toString(),
                    body = row.body,
                    sendAt = row.scheduledAt,
                    state = PENDING_STATE,
                    hasAttachments = row.attachments.isNotEmpty(),
                    recurrence = row.recurrence?.toWire(),
                )
            }
        }

    /**
     * The pending rows behind [pendingScheduledMessages]:
     * masked like the phone's Scheduled screen by default;
     * with [includeVault] the unmasked unsettled set instead
     * (the phone's Vault-session state must not hide a Vault
     * schedule from a declaring session — the receiver masks
     * it behind its own gate), narrowed to the same pending
     * scope and earliest-send order.
     */
    private suspend fun pendingScheduleRows(
        includeVault: Boolean,
    ): List<ScheduledMessage> =
        if (includeVault) {
            scheduledMessageRepository.allUnsettled()
                .filter { it.state == ScheduledMessage.State.PENDING }
                .sortedBy { it.scheduledAt }
        } else {
            scheduledMessageRepository.observePending().first()
        }

    override suspend fun cancelScheduledMessageById(messageId: Long): CancelResult =
        cancelScheduledMessageById(messageId, includeVault = false)

    override suspend fun cancelScheduledMessageById(
        messageId: Long,
        includeVault: Boolean,
    ): CancelResult =
        sendMutex.withLock {
            try {
                // Idempotent, like the cancel by key: no row with
                // this id means the schedule is already gone —
                // cancelled, deleted, or never scheduled — or its
                // message already fired (the SENT trace row is
                // deleted too, like the key path deletes it).
                // Either way the schedule is gone: ack, don't fail.
                val scheduled = scheduledMessageRepository.findById(messageId)
                    ?: return@withLock CancelResult.Cancelled
                // A Vault conversation's schedule is a
                // non-declaring session's to never cancel:
                // ignored, like an unknown id — the ack
                // reveals nothing about the row. A declaring
                // session cancels it for real. A row whose
                // conversation is gone is not Vault, so it
                // cancels normally either way.
                val conversationId = scheduled.conversationId
                if (!includeVault && conversationId != null &&
                    repository.findById(conversationId)?.inVault == true
                ) {
                    return@withLock CancelResult.Cancelled
                }
                // The phone's own delete path: cancel the scheduled
                // work + delete the row (and its attachments).
                deleteScheduledMessage(scheduled.id)
                CancelResult.Cancelled
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A genuine internal failure — the lookup or the
                // delete itself threw — is the only cancel that
                // answers `message_failed`.
                Timber.w(e, "RepositorySyncMessageSource: cancel scheduled by id failed")
                CancelResult.Failed(
                    SyncProtocol.MessageFailed.INTERNAL,
                    "The scheduled message could not be cancelled.",
                )
            }
        }

    // -- Create conversation from the desktop ---------------------------

    override suspend fun createConversation(
        addresses: List<String>,
        customName: String?,
    ): CreateConversationResult {
        // Blank entries carry no number (`PhoneAddress.of` normalizes
        // them to empty) — drop them, and refuse a list with nothing
        // left instead of creating a thread with no recipients.
        val parsed = addresses.map { PhoneAddress.of(it) }
            .filter { it.normalized.isNotEmpty() }
        if (parsed.isEmpty()) {
            return CreateConversationResult.Failed(
                SyncProtocol.MessageFailed.INVALID_REQUEST,
                "Choose at least one contact to start a conversation.",
            )
        }
        // The phone's own composer path: `findOrCreate` creates the
        // thread immediately (no message needed) and returns the
        // existing conversation for the same member set, so a retry
        // after a lost ack never duplicates the thread.
        return when (val outcome = repository.findOrCreate(parsed)) {
            is Outcome.Failure -> CreateConversationResult.Failed(
                SyncProtocol.MessageFailed.INTERNAL,
                "The conversation could not be created.",
            )
            is Outcome.Success -> {
                val created = outcome.value
                val name = customName?.trim()
                if (!name.isNullOrEmpty()) {
                    repository.setCustomName(created.id, name)
                }
                // `setCustomName` writes after `findOrCreate`
                // returned, so the created row's custom name (and
                // its computed title) would be stale — re-read the
                // row so the desktop opens the conversation with
                // its name. Falls back to the created row.
                val fresh = if (!name.isNullOrEmpty()) {
                    repository.findById(created.id) ?: created
                } else {
                    created
                }
                // The real count, from the same read `conversations()`
                // uses — for an already-existing group the count must
                // be real so the desktop opens it with its history.
                // The encrypted set, from the same read too — a
                // created 1:1 with an ENCRYPTED peer opens with its
                // lock, not on the next list emission. Round 49: the
                // group-encrypted set alongside it, same reason.
                val count = repository.messageCountsByConversation()[created.id] ?: 0
                val encrypted = e2ePeerRepository?.encryptedAddresses().orEmpty()
                val groupEncrypted = groupEncryptedAddresses()
                CreateConversationResult.Created(fresh.toSynced(count, encrypted, groupEncrypted))
            }
        }
    }

    // -- Slice 4: attachment bytes --------------------------------------

    override suspend fun openAttachment(
        attachmentId: Long,
        messageId: Long,
    ): AttachmentOpenResult {
        val attachment = resolveDownloadTarget(attachmentId, messageId)
            ?: return AttachmentOpenResult.Unknown
        // Round 48 — an encrypted-media part serves DECRYPTED
        // bytes: the desktop renders from the plaintext, and the
        // device link is already encrypted (keys never leave the
        // hub — design decision 10). The size is the PLAINTEXT
        // size: `streamAttachment` enforces its cap on it. A part
        // without a key — or a decrypt failure — is Unreadable:
        // the message is withheld while pending, so a download
        // request for it should not happen, and a failed
        // message's part is unrecoverable. No resolver (tests)
        // reads as Unreadable, the safe default.
        if (RelayMediaFilename.isEncryptedPart(attachment.mimeType, attachment.fileName)) {
            val resolver = mediaResolver ?: return AttachmentOpenResult.Unreadable
            return when (val decrypted = resolver.decryptToMemory(attachment)) {
                is Outcome.Success -> AttachmentOpenResult.Opened(
                    AttachmentData(
                        decrypted.value.size.toLong(),
                        ByteArrayInputStream(decrypted.value),
                    ),
                )
                is Outcome.Failure -> AttachmentOpenResult.Unreadable
            }
        }
        return withContext(Dispatchers.IO) {
            try {
                // Both read paths the thread UI already handles: a
                // live MMS file under `filesDir/mms_attachments/`, or
                // an imported part at `content://mms/part/{id}`.
                val stream = if (attachment.localUri.startsWith("content://")) {
                    context.contentResolver.openInputStream(Uri.parse(attachment.localUri))
                } else {
                    File(attachment.localUri).inputStream()
                }
                if (stream == null) {
                    AttachmentOpenResult.Unreadable
                } else {
                    AttachmentOpenResult.Opened(AttachmentData(attachment.sizeBytes, stream))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // File gone, part URI won't open, permission revoked —
                // the row exists but the bytes don't.
                Timber.w(e, "RepositorySyncMessageSource: attachment %s unreadable", attachmentId)
                AttachmentOpenResult.Unreadable
            }
        }
    }

    /**
     * Resolves the attachment a download may read: existing, of
     * [messageId], in an existing conversation — or null. Same
     * membership guard as `setReaction` / `setPinnedMessage`;
     * a Vault message is refused by the engine first for a
     * non-declaring session, and every failure here looks the
     * same, so ids can't be probed.
     */
    private suspend fun resolveDownloadTarget(attachmentId: Long, messageId: Long): Attachment? {
        val attachment = repository.findAttachmentById(attachmentId)
            ?.takeIf { it.messageId == messageId }
            ?: return null
        val message = repository.findMessageByIdForSync(messageId) ?: return null
        resolveActionTarget(message.conversationId) ?: return null
        return attachment
    }

    override suspend fun beginUpload(
        clientMessageId: String,
        index: Int,
        mimeType: String,
        fileName: String?,
        sizeBytes: Long,
        sha256: String,
        kind: String?,
    ): UploadResult = sendMutex.withLock {
        // Round 36 phase 2 — note uploads (`kind: "note"`) store
        // originals, so they get the 25 MB note cap; anything else
        // keeps the hub carrier's dynamic MMS budget (280 KiB
        // fallback; a file over it could never be sent as MMS).
        // The hub phone is the sending device, so its carrier
        // config is authoritative for linked-device sends.
        val cap = if (kind == SyncProtocol.UPLOAD_KIND_NOTE) {
            SyncProtocol.MAX_NOTE_ATTACHMENT_UPLOAD_BYTES
        } else {
            maxOf(
                MmsConstants.CARRIER_PAYLOAD_CAP_BYTES,
                CarrierMmsLimit.payloadBudgetBytes(context),
            )
        }
        if (sizeBytes > cap) {
            return UploadResult.Failed(
                SyncProtocol.AttachmentUploadError.UPLOAD_TOO_LARGE,
                "This file is too big to send.",
            )
        }
        if (!isValidUploadStart(index, mimeType, sizeBytes, sha256)) {
            return UploadResult.Failed(
                SyncProtocol.AttachmentUploadError.INTERNAL,
                "This file couldn't be uploaded.",
            )
        }
        withContext(Dispatchers.IO) {
            try {
                sweepStaleUploads(context.cacheDir, uploads)
                val dir = uploadDir(context.cacheDir, clientMessageId).apply { mkdirs() }
                val target = File(dir, stagedFileName(index, fileName, mimeType))
                val part = File(dir, "$index.part")
                // A re-begin (lost `done` ack) restarts the upload
                // from scratch: any previous partial or completed
                // file for this index is discarded, never resumed.
                part.delete()
                target.delete()
                uploads[uploadKey(clientMessageId, index)] =
                    UploadSession(dir, part, target, sizeBytes, sha256)
                UploadResult.Ok
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "RepositorySyncMessageSource: beginUpload failed")
                UploadResult.Failed(
                    SyncProtocol.AttachmentUploadError.INTERNAL,
                    "This file couldn't be uploaded.",
                )
            }
        }
    }

    override suspend fun appendUploadChunk(
        clientMessageId: String,
        index: Int,
        offset: Long,
        bytes: ByteArray,
        final: Boolean,
    ): UploadResult = sendMutex.withLock {
        val key = uploadKey(clientMessageId, index)
        val session = uploads[key]
            ?: return UploadResult.Failed(
                SyncProtocol.AttachmentUploadError.INTERNAL,
                "This file couldn't be uploaded.",
            )
        withContext(Dispatchers.IO) {
            try {
                val staged = if (session.partFile.exists()) session.partFile.length() else 0L
                if (offset != staged) {
                    // A gap means a lost chunk — the upload cannot be
                    // repaired, only restarted from `beginUpload`.
                    return@withContext UploadResult.Failed(
                        SyncProtocol.AttachmentUploadError.INTERNAL,
                        "This file couldn't be uploaded.",
                    )
                }
                FileOutputStream(session.partFile, true).use { it.write(bytes) }
                if (!final) return@withContext UploadResult.Ok
                // Final chunk: the staged bytes must match the size
                // and SHA-256 promised at `beginUpload` before the
                // part becomes the sendable file.
                val verified = session.partFile.length() == session.sizeBytes &&
                    sha256Hex(session.partFile)?.equals(session.sha256, ignoreCase = true) == true
                if (!verified) {
                    session.partFile.delete()
                    uploads.remove(key)
                    return@withContext UploadResult.Failed(
                        SyncProtocol.AttachmentUploadError.UPLOAD_BAD_CHECKSUM,
                        "This file didn't arrive intact. Try again.",
                    )
                }
                if (!session.partFile.renameTo(session.targetFile)) {
                    session.partFile.delete()
                    uploads.remove(key)
                    return@withContext UploadResult.Failed(
                        SyncProtocol.AttachmentUploadError.INTERNAL,
                        "This file couldn't be uploaded.",
                    )
                }
                uploads.remove(key)
                UploadResult.Ok
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "RepositorySyncMessageSource: appendUploadChunk failed")
                UploadResult.Failed(
                    SyncProtocol.AttachmentUploadError.INTERNAL,
                    "This file couldn't be uploaded.",
                )
            }
        }
    }

    /**
     * Maps one media send's entries to MMS payloads, after the dedup
     * check and before the router call. Upload entries read their
     * staged file (missing → `upload_expired`); built-in sticker
     * entries are rendered by the phone and copied to a staging
     * temp file; a pack-sticker entry (upload + pack markers,
     * Sticker Round B) goes through the phone's sticker send
     * plan ([packStickerPayload]). An entry matching none of
     * the three shapes is a client bug.
     */
    private suspend fun mapAttachments(
        clientMessageId: String,
        conversation: Conversation,
        inputs: List<SendAttachmentInput>,
    ): AttachmentMapping {
        val payloads = mutableListOf<SendMediaMmsUseCase.AttachmentPayload>()
        // The thread's encrypted state decides the pack-sticker
        // plan (original vs first frame); read it only when a
        // pack entry actually needs it.
        var encrypted: Boolean? = null
        var failure: AttachmentMapping.Failed? = null
        for ((position, input) in inputs.withIndex()) {
            if (failure != null) break
            when {
                input.uploadIndex != null && input.stickerPackId != null && input.stickerFile != null -> {
                    val isEncrypted = encrypted
                        ?: isEncryptedConversation(conversation).also { encrypted = it }
                    when (
                        val mapped = packStickerPayload(clientMessageId, position, input, isEncrypted)
                    ) {
                        is AttachmentMapping.Ok -> payloads += mapped.payloads
                        is AttachmentMapping.Failed -> failure = mapped
                    }
                }
                input.uploadIndex != null && input.stickerEmoji == null -> {
                    // The staged name is recomputed from the wire
                    // fields, so no in-memory map is needed — a
                    // restart between upload and send still sends.
                    val file = File(
                        uploadDir(context.cacheDir, clientMessageId),
                        stagedFileName(input.uploadIndex, input.fileName, input.mimeType),
                    )
                    if (!file.exists() || file.length() == 0L) {
                        failure = AttachmentMapping.Failed(
                            SyncProtocol.MessageFailed.UPLOAD_EXPIRED,
                            "The photo didn't reach the phone — send it again.",
                        )
                    } else {
                        payloads += SendMediaMmsUseCase.AttachmentPayload(
                            file = file,
                            mimeType = input.mimeType ?: "application/octet-stream",
                            width = input.width,
                            height = input.height,
                            durationMs = input.durationMs,
                            // Item 9 — the wire `file_name` is the
                            // original name: the durable copy keeps it.
                            displayName = input.fileName,
                        )
                    }
                }
                input.stickerEmoji != null && input.uploadIndex == null -> {
                    val payload = stickerPayload(clientMessageId, position, input.stickerEmoji)
                    if (payload == null) {
                        failure = AttachmentMapping.Failed(
                            SyncProtocol.MessageFailed.SEND_FAILED,
                            "That sticker isn't available on the phone.",
                        )
                    } else {
                        payloads += payload
                    }
                }
                else -> {
                    failure = AttachmentMapping.Failed(
                        SyncProtocol.MessageFailed.INTERNAL,
                        "The message could not be sent.",
                    )
                }
            }
        }
        return failure ?: AttachmentMapping.Ok(payloads)
    }

    /**
     * Renders a sticker to a staging temp file: the phone renders the
     * emoji ([stickerSendUri], 512 px PNG) and the glue copies the
     * returned content URI via `ContentResolver` — the send path
     * takes files, not URIs. `null` when the emoji has no bundled
     * asset or the copy fails.
     */
    private suspend fun stickerPayload(
        clientMessageId: String,
        position: Int,
        emoji: String,
    ): SendMediaMmsUseCase.AttachmentPayload? {
        val uri = stickerSendUri(context, emoji) ?: return null
        val file = withContext(Dispatchers.IO) {
            try {
                val dir = uploadDir(context.cacheDir, clientMessageId).apply { mkdirs() }
                val target = File(dir, "sticker-$position.png")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                } ?: return@withContext null
                target.takeIf { it.exists() && it.length() > 0L }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "RepositorySyncMessageSource: sticker copy failed")
                null
            }
        } ?: return null
        return SendMediaMmsUseCase.AttachmentPayload(
            file = file,
            mimeType = "image/png",
            // The render size `stickerSendUri` produces.
            width = STICKER_PX,
            height = STICKER_PX,
            // Item 9 — the staged sticker name is the display name:
            // the durable copy keeps the `sticker-` prefix.
            displayName = "sticker-$position.png",
        )
    }

    /**
     * Sticker Round B — one desktop pack sticker: an upload
     * entry carrying `sticker_emoji` / `sticker_pack_id` /
     * `sticker_file` markers. The phone applies its sticker
     * send plan ([customStickerSendFile]) itself — first frame
     * as PNG on plain MMS (animated WebP, APNG and `.tgs`
     * included), the original file (`image/webp` / `image/png`
     * / `application/x-tgsticker`, `sticker-*.tgs` name kept)
     * on an encrypted thread — instead of treating the upload
     * as a generic file. The desktop already renders a
     * plain-MMS WebP / `.tgs` to PNG, but sends a plain APNG
     * as-is; the plan here makes every shape correct.
     *
     * The source bytes are the phone's own pack file when the
     * markers resolve to a pack this phone holds (the hub is
     * where the desktop's synced packs came from, so the
     * original is here even when the desktop uploaded a
     * first-frame PNG); a desktop-local pack the phone never
     * held falls back to the uploaded bytes. Either way the
     * staged upload must exist first — a missing staging file
     * is `upload_expired`, exactly like a photo, so the
     * desktop's re-upload retry keeps its meaning.
     */
    private suspend fun packStickerPayload(
        clientMessageId: String,
        position: Int,
        input: SendAttachmentInput,
        encrypted: Boolean,
    ): AttachmentMapping {
        val uploadIndex = input.uploadIndex ?: return AttachmentMapping.Failed(
            SyncProtocol.MessageFailed.INTERNAL,
            "The message could not be sent.",
        )
        val staged = File(
            uploadDir(context.cacheDir, clientMessageId),
            stagedFileName(uploadIndex, input.fileName, input.mimeType),
        )
        if (!staged.exists() || staged.length() == 0L) {
            return AttachmentMapping.Failed(
                SyncProtocol.MessageFailed.UPLOAD_EXPIRED,
                "The photo didn't reach the phone — send it again.",
            )
        }
        val packBytes = phonePackStickerBytes(input.stickerPackId, input.stickerFile)
        val sourceBytes = packBytes ?: withContext(Dispatchers.IO) {
            runCatching { staged.readBytes() }.getOrNull()
        } ?: return AttachmentMapping.Failed(
            SyncProtocol.MessageFailed.SEND_FAILED,
            "That sticker isn't available on the phone.",
        )
        val sourceFileName = if (packBytes != null) {
            input.stickerFile.orEmpty()
        } else {
            input.fileName ?: input.stickerFile.orEmpty()
        }
        val targetDir = File(uploadDir(context.cacheDir, clientMessageId), "pack-sticker-$position")
        // Derived downscaled PNGs cache with the phone's own
        // sticker sends, so a desktop re-send of the same large
        // plain-MMS sticker is instant too.
        val downscaleCache = File(context.cacheDir, "mms_outgoing/sticker_downscale")
        return when (
            val result = customStickerSendFile(
                sourceBytes,
                sourceFileName,
                encrypted,
                targetDir,
                downscaleCacheDir = downscaleCache,
                payloadBudgetBytes = CarrierMmsLimit.payloadBudgetBytes(context),
            )
        ) {
            is CustomStickerSendFileResult.Ready -> AttachmentMapping.Ok(
                listOf(
                    SendMediaMmsUseCase.AttachmentPayload(
                        file = result.file,
                        mimeType = result.mimeType,
                        width = input.width,
                        height = input.height,
                        // The staged sticker name is the display
                        // name: the durable copy keeps the
                        // `sticker-` prefix (and the `.tgs`
                        // extension on an encrypted send).
                        displayName = result.file.name,
                    ),
                ),
            )
            CustomStickerSendFileResult.TooLarge -> AttachmentMapping.Failed(
                SyncProtocol.MessageFailed.SEND_FAILED,
                "That sticker is too big to send.",
            )
            CustomStickerSendFileResult.Failed -> AttachmentMapping.Failed(
                SyncProtocol.MessageFailed.SEND_FAILED,
                "That sticker isn't available on the phone.",
            )
        }
    }

    /**
     * The phone's own bytes for a pack sticker, when the
     * markers resolve to a pack this phone holds and the file
     * is one of its stickers; null otherwise (a desktop-local
     * pack, unsafe markers, a missing file — the caller falls
     * back to the uploaded bytes). The safe-component check
     * runs before any path is built from wire names.
     */
    private suspend fun phonePackStickerBytes(packId: String?, file: String?): ByteArray? {
        val repository = stickerPackRepository
        if (repository == null || packId == null || file == null) return null
        if (!SyncProtocol.isSafePackComponent(packId) || !SyncProtocol.isSafePackComponent(file)) {
            return null
        }
        val pack = repository.findById(packId)
            ?.takeIf { candidate -> candidate.items.any { it.file == file } }
            ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                StickerPackFiles.stickerFile(context, pack.id, file)
                    .takeIf { it.isFile && it.length() > 0L }
                    ?.readBytes()
            }.getOrNull()
        }
    }

    /**
     * Whether [conversation] currently sends encrypted — the
     * same computation the conversation snapshot's `encrypted`
     * flag uses ([Conversation.isEncrypted] over the peer
     * repository's sets), so the pack-sticker plan and the
     * desktop's own preparation agree on the thread state.
     */
    private suspend fun isEncryptedConversation(conversation: Conversation): Boolean =
        conversation.isEncrypted(
            e2ePeerRepository?.encryptedAddresses().orEmpty(),
            groupEncryptedAddresses(),
        )

    override suspend fun markRead(conversationId: Long): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        repository.markRead(conversationId)
        return ActionResult(ok = true)
    }

    override suspend fun markUnread(conversationId: Long): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        // The hub repository write (hub mode: no frame back out);
        // the unread-count change reaches every session on the
        // engine's `conversation_updated` collector.
        repository.markUnread(conversationId)
        return ActionResult(ok = true)
    }
    override suspend fun markAllRead(): ActionResult {
        repository.markAllRead()
        return ActionResult(ok = true)
    }

    override suspend fun setPinned(conversationId: Long, pinned: Boolean): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        repository.setPinned(conversationId, pinned)
        return ActionResult(ok = true)
    }

    override suspend fun setArchived(conversationId: Long, archived: Boolean): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        repository.setArchived(conversationId, archived)
        return ActionResult(ok = true)
    }

    override suspend fun setMuted(conversationId: Long, muted: Boolean): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        repository.setMuted(conversationId, muted)
        return ActionResult(ok = true)
    }

    /**
     * Disappearing messages — the `set_disappearing_timer`
     * write-back, run exactly as the phone's Details picker
     * runs it (`ThreadViewModel.setDisappearingDuration`): an
     * encrypted conversation goes through
     * [DisappearingSettingManager] (capability gate, old-peer
     * refusal, group all-capable, dispatch before the local
     * timer moves), a not-encrypted one is written straight
     * to the repository, local-only on the hub — the picking
     * device showed the not-encrypted warning before turning
     * a timer on. Refusals carry the phone dialogs' own
     * wording so the sender can toast it verbatim. The
     * applied timer reaches every session on the
     * `conversation_updated` the row change emits.
     */
    @Suppress("ReturnCount")
    override suspend fun setDisappearingTimer(
        conversationId: Long,
        timerMs: Long,
    ): ActionResult {
        val conversation = resolveActionTarget(conversationId)
            ?: return unknownConversation()
        // Only the offered durations (and 0 = off) are a timer
        // a linked device may pick; anything else is a client
        // bug, refused before any dispatch.
        if (timerMs != 0L && !DisappearingTimer.isValidMs(timerMs)) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "That disappearing-messages timer isn't valid.",
            )
        }
        // An ended group is read-only — the phone hides the
        // row there, and a linked device must not move a timer
        // the group no longer shares.
        if (conversation.groupLeftAt != null || conversation.groupBlockedAt != null) {
            return disappearingFailed()
        }
        val pickedMs = timerMs.takeIf { it != 0L }
        if (!isEncryptedConversation(conversation)) {
            repository.setDisappearingTimer(
                conversationId,
                pickedMs,
                System.currentTimeMillis(),
            )
            runCatching {
                DisappearingMessagePurgeManager(context, repository).refreshSchedule()
            }
            return ActionResult(ok = true)
        }
        val manager = disappearingSettingManager ?: return disappearingFailed()
        return when (
            runCatching { manager.setTimerEncrypted(conversationId, pickedMs) }
                .getOrNull()
        ) {
            DisappearingSettingManager.Result.Applied -> ActionResult(ok = true)
            DisappearingSettingManager.Result.PeerNotCapable -> ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.PEER_NOT_CAPABLE,
                message = "Disappearing messages can't be changed until everyone " +
                    "in this conversation has updated Relay. Nothing was changed.",
            )
            DisappearingSettingManager.Result.NotEncrypted,
            DisappearingSettingManager.Result.SendFailed,
            null,
            -> disappearingFailed()
        }
    }

    override suspend fun setChatColor(
        conversationId: Long,
        color: String?,
        gradient: String?,
    ): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        // A present-but-malformed color is a client bug, not a
        // missing conversation: `invalid_request`, so the desktop
        // reverts its optimistic pick instead of waiting for a
        // `conversation_updated` that never comes. `null` clears.
        val argb = if (color == null) {
            null
        } else {
            color.parseChatColorArgb() ?: return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "That color isn't valid.",
            )
        }
        // Round 71 item 14 — the gradient id is validated the same
        // way: an unknown preset is a client bug (`invalid_request`),
        // `null` clears. Colour and gradient are mutually exclusive
        // on the row: applying one clears the other, so a frame
        // carrying both applies the gradient (a client that wants a
        // gradient sends no colour) — the repository write does the
        // clearing in one UPDATE.
        if (gradient != null && !BubbleGradient.isKnownId(gradient)) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "That gradient isn't valid.",
            )
        }
        val (finalArgb, finalGradient) = if (gradient != null) {
            null to gradient
        } else {
            argb to null
        }
        repository.setChatColor(conversationId, finalArgb, finalGradient)
        return ActionResult(ok = true)
    }

    override suspend fun setChatBackground(
        conversationId: Long,
        imageBytes: ByteArray?,
        colorArgb: Int?,
        brightness: Float?,
    ): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        // The engine already validated the frame, but the source
        // re-checks the bytes it is about to store: a non-JPEG or
        // oversized image is a client bug (`invalid_request`), so
        // the sender reverts instead of waiting for a broadcast
        // that never comes. `null` bytes clear the image half.
        if (imageBytes != null) {
            val path = backgroundStore.saveBytes(conversationId, imageBytes)
                ?: return ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                    message = "That background image isn't valid.",
                )
            repository.setBackground(conversationId, path, null, brightness)
        } else if (colorArgb != null) {
            backgroundStore.delete(conversationId)
            repository.setBackground(conversationId, null, colorArgb, null)
        } else {
            backgroundStore.delete(conversationId)
            repository.setBackground(conversationId, null, null, null)
        }
        return ActionResult(ok = true)
    }

    override suspend fun chatBackgrounds(): List<ChatBackgroundEntry> {
        // Vault conversations included (vault conversation
        // sync — the engine drops their entries for a
        // non-declaring session). A conversation whose image
        // file can no longer be read is skipped, not
        // advertised as an image — the receiver keeps
        // whatever it already has for it.
        return allConversations().first()
            .filter { it.backgroundImagePath != null || it.backgroundColorArgb != null }
            .mapNotNull { conversation ->
                val bytes = conversation.backgroundImagePath?.let { backgroundStore.readBytes(it) }
                if (conversation.backgroundImagePath != null && bytes == null) return@mapNotNull null
                ChatBackgroundEntry(
                    conversationId = conversation.id,
                    imageBytes = bytes,
                    colorArgb = conversation.backgroundColorArgb,
                    brightness = conversation.backgroundBrightness,
                )
            }
    }

    override suspend fun leaveGroup(conversationId: Long): ActionResult {
        resolveActionTarget(conversationId) ?: return unknownConversation()
        val ok = groupLeaveManager?.leaveEncrypted(conversationId) == true
        return if (ok) {
            ActionResult(ok = true)
        } else {
            ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "Couldn't leave the group.",
            )
        }
    }

    override suspend fun leavePlainGroup(conversationId: Long): ActionResult {
        resolveActionTarget(conversationId) ?: return unknownConversation()
        val ok = groupLeaveManager?.leavePlain(conversationId) == true
        return if (ok) {
            ActionResult(ok = true)
        } else {
            ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "Couldn't leave the group.",
            )
        }
    }

    override suspend fun setVault(conversationId: Long, inVault: Boolean): ActionResult {
        val conversation = repository.findById(conversationId)
            ?: return unknownConversation()
        // Already in the requested state: idempotent success,
        // like `set_pin` / `set_note_vault`. (A non-declaring
        // session never reaches this for a Vault row — the
        // engine answers `unknown_conversation` first, so the
        // idempotence cannot be used to probe the Vault.)
        if (conversation.inVault == inVault) return ActionResult(ok = true)
        val useCase = toggleConversationState ?: return vaultMoveFailed(inVault)
        val outcome = if (inVault) {
            useCase.requestMoveToVault(conversationId, intoVault = true)
        } else {
            // Move-out: Pro-free and no phone Vault-session
            // requirement (the linked device's PIN gate is the
            // second factor); app-lock / panic-decoy guards
            // and the group-member move still apply.
            useCase.requestMoveOutOfVaultFromLinkedDevice(conversationId)
        }
        return when (outcome) {
            is Outcome.Success -> ActionResult(ok = true)
            is Outcome.Failure -> when (val error = outcome.error) {
                is AppError.Locked -> ActionResult(
                    ok = false,
                    code = "locked",
                    message = if (inVault) {
                        "Unlock Relay on your phone to move this conversation to the Vault."
                    } else {
                        "Unlock Relay on your phone to move this conversation out of the Vault."
                    },
                )
                is AppError.Validation -> if (error.message == "vault_requires_pro") {
                    ActionResult(
                        ok = false,
                        code = SyncProtocol.MessageFailed.PRO_REQUIRED,
                        message = "Moving conversations to the Vault is a Relay Pro feature.",
                    )
                } else {
                    vaultMoveFailed(inVault)
                }
                is AppError.VaultPurging -> ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.INTERNAL,
                    message = "The Vault is being emptied. Try again in a moment.",
                )
                else -> vaultMoveFailed(inVault)
            }
        }
    }

    @Suppress("ReturnCount")
    override suspend fun setBlocked(conversationId: Long, blocked: Boolean): ActionResult {
        val conversation = resolveActionTarget(conversationId) ?: return unknownConversation()
        // Plain group Leave placeholder: unblock clears only the
        // exact-group block, never the members' 1:1 block state.
        if (!blocked && conversation.groupBlockedAt != null) {
            val ok = groupLeaveManager?.unblockPlain(conversationId) == true
            return ActionResult(ok = ok)
        }
        // Blocking is per number, not a conversation flag: the phone
        // marks a conversation blocked only when ALL its addresses
        // are blocked, so a block/unblock applies to every address,
        // like the list screen's block does. Each address is
        // attempted on its own so one failure doesn't drop the rest;
        // a total failure answers `internal` so the desktop reverts,
        // and the live conversation update converges a partial one.
        if (conversation.addresses.isEmpty()) return ActionResult(ok = true)
        val applied = conversation.addresses.count { addr ->
            runCatching {
                if (blocked) {
                    blockNumber.invoke(addr.raw, conversation.displayName)
                } else {
                    unblockNumber.invoke(addr.raw)
                }
            }.getOrNull() is Outcome.Success
        }
        if (applied == 0) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = if (blocked) {
                    "Couldn't block this conversation."
                } else {
                    "Couldn't unblock this conversation."
                },
            )
        }
        return ActionResult(ok = true)
    }

    // -- Category mutes ----------------------------------------------

    override fun observeMutedCategories(): Flow<Set<String>> =
        settings.flow.map { current ->
            current.conversations.mutedCategories.mapToWire() +
                current.conversations.mutedCustomCategoryIds.map { id -> "custom:$id" }
        }

    override suspend fun mutedCategories(): Set<String>? =
        settings.hydratedOrNull()?.conversations?.let { conversations ->
            conversations.mutedCategories.mapToWire() +
                conversations.mutedCustomCategoryIds.map { id -> "custom:$id" }
        }

    override suspend fun setCategoryMuted(category: String, muted: Boolean): ActionResult {
        val parsed = category.toMessageCategory()
        val customId = category.removePrefix("custom:").toLongOrNull()
            ?.takeIf { category.startsWith("custom:") }
        if (parsed == null && customId == null) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "Unknown category.",
            )
        }
        if (customId != null) {
            val exists = customCategoryRepo?.observeAll()?.first()
                ?.any { it.id == customId } ?: false
            if (!exists) {
                return ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                    message = "Unknown category.",
                )
            }
        }
        settings.update { current ->
            if (parsed != null) {
                val mutedSet = if (muted) {
                    current.conversations.mutedCategories + parsed
                } else {
                    current.conversations.mutedCategories - parsed
                }
                current.copy(conversations = current.conversations.copy(mutedCategories = mutedSet))
            } else {
                val mutedSet = if (muted) {
                    current.conversations.mutedCustomCategoryIds + customId!!
                } else {
                    current.conversations.mutedCustomCategoryIds - customId!!
                }
                current.copy(
                    conversations = current.conversations.copy(mutedCustomCategoryIds = mutedSet),
                )
            }
        }
        return ActionResult(ok = true)
    }

    /** The muted set as lowercase wire strings (the `category_mutes` alphabet). */
    private fun Set<MessageCategory>.mapToWire(): Set<String> = map { it.toWire() }.toSet()

    /**
     * Lowercase wire name for one category — explicit, never
     * `name.lowercase()`: the default-locale lowercase of `PERSONAL`
     * is wrong in Turkish (dotted I), and the wire alphabet is fixed.
     */
    private fun MessageCategory.toWire(): String = when (this) {
        MessageCategory.PERSONAL -> "personal"
        MessageCategory.OTP -> "otp"
        MessageCategory.PROMOTIONAL -> "promotional"
        MessageCategory.TRANSACTIONS -> "transactions"
        MessageCategory.OTHER -> "other"
    }

    /** Parses a wire category; unknown strings are null (refused, never a crash). */
    private fun String.toMessageCategory(): MessageCategory? = when (this) {
        "personal" -> MessageCategory.PERSONAL
        "otp" -> MessageCategory.OTP
        "promotional" -> MessageCategory.PROMOTIONAL
        "transactions" -> MessageCategory.TRANSACTIONS
        "other" -> MessageCategory.OTHER
        else -> null
    }

    // -- Round 67 item 14: custom category sync ---------------------

    override fun observeCustomCategories(): Flow<SyncProtocol.CustomCategories> {
        val repo = customCategoryRepo
            ?: return flowOf(SyncProtocol.CustomCategories(emptyList(), emptyList()))
        return combine(
            repo.observeAll(),
            repo.observeAllAssignments(),
            repo.observeAllBuiltinAssignments(),
            allConversations(),
            // Categories overhaul — the settings carry the
            // unified order, built-in names/colours, view rules
            // and exclusions; the filter rules pack with them
            // (the typed combine stops at five).
            combine(repo.observeFilterRules(), settings.flow) { rules, appSettings ->
                rules to appSettings
            },
        ) { categories, customAssignments, builtinAssignments, conversations, rulesAndSettings ->
            buildCustomCategories(
                categories,
                customAssignments,
                builtinAssignments,
                conversations.map { it.id }.toSet(),
                rulesAndSettings.first,
                rulesAndSettings.second,
            )
        }
    }

    override suspend fun customCategories(): SyncProtocol.CustomCategories {
        val repo = customCategoryRepo
            ?: return SyncProtocol.CustomCategories(emptyList(), emptyList())
        return buildCustomCategories(
            categories = repo.observeAll().first(),
            customAssignments = repo.observeAllAssignments().first(),
            builtinAssignments = repo.observeAllBuiltinAssignments().first(),
            conversationIds = allConversations().first().map { it.id }.toSet(),
            filterRules = repo.observeFilterRules().first(),
            appSettings = settings.hydratedOrNull(),
        )
    }

    /**
     * Categories overhaul — hub ids minted for sender-created
     * categories, by hub id, echoed once as `client_id` in the
     * snapshot so the creator adopts the real id. Transient:
     * after a restart the category is simply a known custom.
     */
    private val createdCategoryClientIds = HashMap<Long, String>()

    override suspend fun setConversationCategories(
        conversationId: Long,
        categories: List<String>,
    ): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        // The whole set is validated before anything is applied:
        // one malformed key, unknown built-in, or unknown custom
        // id refuses the frame and leaves the stored assignment
        // exactly as it was — never a partial apply the client
        // would have to guess at. An empty list is a real set:
        // it clears the explicit assignment (classifier fallback).
        val repo = customCategoryRepo
        val parsed = parseConversationCategoryKeys(categories)
        val knownCustomIds = if (parsed != null && parsed.second.isNotEmpty()) {
            repo?.observeAll()?.first()?.map { it.id }?.toSet().orEmpty()
        } else {
            emptySet()
        }
        return when {
            parsed == null || parsed.second.any { it !in knownCustomIds } -> ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "Unknown category.",
            )
            // No category store (tests): there is nowhere to save
            // even a built-in-only set, so refuse rather than ack
            // a change that never landed. A custom key never
            // reaches here — with no store it is unknown, above.
            repo == null -> ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "Categories are unavailable.",
            )
            else -> {
                repo.setExplicitAssignment(conversationId, parsed.first, parsed.second)
                ActionResult(ok = true)
            }
        }
    }

    /**
     * Round 67 item 14 — builds the `custom_categories` payload
     * from the category tables + the conversation list. The
     * categories ride in the user's order (sort order, then id);
     * the assignments hold only conversations WITH an explicit
     * assignment, each with its effective membership keys —
     * built-ins first in enum order, then customs in the user's
     * order. Rows naming a deleted category or a conversation
     * that no longer exists are dropped, never sent (Vault
     * rows ride along; the engine strips their assignments
     * for a non-declaring session). A conversation with rows in neither table is
     * absent: the client falls back to its own classifier.
     */
    private fun buildCustomCategories(
        categories: List<CustomCategory>,
        customAssignments: Map<Long, List<Long>>,
        builtinAssignments: Map<Long, Set<MessageCategory>>,
        conversationIds: Set<Long>,
        filterRules: List<CustomFilterRule> = emptyList(),
        appSettings: AppSettings? = null,
    ): SyncProtocol.CustomCategories {
        val ordered = categories.sortedWith(compareBy({ it.sortOrder }, { it.id }))
        val byId = ordered.associateBy { it.id }
        val customByConversation = HashMap<Long, MutableList<Long>>()
        for ((categoryId, ids) in customAssignments) {
            if (categoryId !in byId) continue
            for (id in ids) {
                if (id in conversationIds) {
                    customByConversation.getOrPut(id) { ArrayList() } += categoryId
                }
            }
        }
        val explicitIds = (builtinAssignments.keys + customByConversation.keys)
            .filter { it in conversationIds }.toSortedSet()
        val assignments = explicitIds.map { conversationId ->
            val keys = ArrayList<String>()
            val builtins = builtinAssignments[conversationId].orEmpty().sortedBy { it.ordinal }
            for (category in builtins) keys += "builtin:${category.toWire()}"
            val customs = customByConversation[conversationId].orEmpty()
                .sortedWith(compareBy({ byId[it]?.sortOrder ?: Int.MAX_VALUE }, { it }))
            for (categoryId in customs) keys += "custom:$categoryId"
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = conversationId.toString(),
                categories = keys,
            )
        }
        // Categories overhaul — the unified pill order (the
        // persisted storage keys, missing ones appended
        // built-ins-then-customs, like the phone's merge) gives
        // every category its dense sort_order across both kinds.
        val conv = appSettings?.conversations
        val unifiedOrder = ArrayList<String>()
        val seenKeys = HashSet<String>()
        for (key in conv?.categoryOrder.orEmpty()) {
            val customId = key.removePrefix("custom:").toLongOrNull()
            val valid = key.startsWith("builtin:") ||
                (customId != null && customId in byId)
            if (valid && seenKeys.add(key)) unifiedOrder += key
        }
        for (category in MessageCategory.entries) {
            val key = category.categoryStorageKey()
            if (seenKeys.add(key)) unifiedOrder += key
        }
        for (category in ordered) {
            val key = customCategoryStorageKey(category.id)
            if (seenKeys.add(key)) unifiedOrder += key
        }
        val unifiedIndex = unifiedOrder.withIndex().associate { it.value to it.index }
        fun excludedFor(storageKey: String): List<String> =
            conv?.categoryExcludedConversationIds?.get(storageKey).orEmpty()
                .filter { it in conversationIds }
                .sorted()
                .map { it.toString() }
        return SyncProtocol.CustomCategories(
            categories = ordered.map {
                val storageKey = customCategoryStorageKey(it.id)
                SyncProtocol.SyncedCustomCategory(
                    id = it.id.toString(),
                    name = it.name,
                    color = it.colorArgb?.toChatColorHex(),
                    sortOrder = unifiedIndex[storageKey] ?: it.sortOrder,
                    onlyUnread = storageKey in conv?.categoryOnlyUnreadKeys.orEmpty(),
                    includeMuted = storageKey !in conv?.categoryHideMutedKeys.orEmpty(),
                    excludedConversationIds = excludedFor(storageKey),
                    clientId = createdCategoryClientIds[it.id],
                )
            },
            assignments = assignments,
            // Relay Pro — the filter rules ride the same frame,
            // in creation order. A rule whose custom target was
            // deleted still crosses (the management screen shows
            // it for retargeting); apply-time matching skips it.
            filterRules = filterRules.map { it.toSyncedFilterRule() },
            builtins = MessageCategory.entries.map { category ->
                val storageKey = category.categoryStorageKey()
                SyncProtocol.ManagedCategoryWire(
                    key = "builtin:${category.toWire()}",
                    kind = "builtin",
                    builtin = category.toWire(),
                    name = conv?.builtinCategoryNames?.get(category)
                        ?: category.defaultEnglishLabel(),
                    color = conv?.builtinCategoryColors?.get(category)?.toChatColorHex(),
                    sortOrder = unifiedIndex[storageKey] ?: category.ordinal,
                    onlyUnread = storageKey in conv?.categoryOnlyUnreadKeys.orEmpty(),
                    includeMuted = storageKey !in conv?.categoryHideMutedKeys.orEmpty(),
                    muted = category in conv?.mutedCategories.orEmpty(),
                    excludedConversationIds = excludedFor(storageKey),
                )
            },
        )
    }

    /**
     * Relay Pro — applies a linked device's whole filter-rule
     * set. The set is validated entire before anything lands
     * (see [SyncProtocol.SetCustomFilterRules]); without Pro,
     * only a set that changes nothing but deletions applies —
     * the rules are kept but disabled on Free and can only be
     * deleted. The categories
     * collector broadcasts the result to every session.
     */
    override suspend fun setCustomFilterRules(
        rules: List<SyncProtocol.SyncedFilterRule>,
    ): ActionResult {
        val repo = customCategoryRepo ?: return ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "Categories are unavailable.",
        )
        val knownCustomIds = repo.observeAll().first().map { it.id }.toSet()
        val parsed = parseSyncedFilterRules(rules, knownCustomIds)
            ?: return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "Unknown filter rule.",
            )
        if (!ProEntitlement.isPro &&
            filterSetAuthors(repo.observeFilterRules().first(), parsed)
        ) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.PRO_REQUIRED,
                message = "Custom filters are Relay Pro.",
            )
        }
        repo.replaceFilterRules(parsed)
        return ActionResult(ok = true)
    }

    override suspend fun customFilters(): SyncProtocol.CustomFilters =
        customCategoryRepo?.observeFilterRules()?.first()?.toCustomFilters()
            ?: SyncProtocol.CustomFilters(emptyList())

    override fun observeCustomFilters(): Flow<SyncProtocol.CustomFilters> =
        customCategoryRepo?.observeFilterRules()?.map { it.toCustomFilters() }
            ?: flowOf(SyncProtocol.CustomFilters(emptyList()))

    /**
     * Relay Pro — the desktop contract's write-back. Malformed
     * entries drop individually (see [parseCustomFilterWires]);
     * the surviving set replaces the hub's wholesale and files
     * conversations here exactly as a phone-authored set does.
     * Without Pro, only a set that authors nothing (deletions
     * only) applies — the engine still sends the
     * authoritative snapshot after this refusal.
     */
    override suspend fun setCustomFilters(
        rules: List<SyncProtocol.CustomFilterWire>,
    ): ActionResult {
        val repo = customCategoryRepo ?: return ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "Categories are unavailable.",
        )
        val current = repo.observeFilterRules().first()
        val parsed = parseCustomFilterWires(rules, current.map { it.id }.toSet())
            ?: return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "Too many filter rules.",
            )
        if (!ProEntitlement.isPro && filterSetAuthors(current, parsed)) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.PRO_REQUIRED,
                message = "Custom filters are Relay Pro.",
            )
        }
        repo.replaceFilterRules(parsed)
        return ActionResult(ok = true)
    }

    /**
     * Categories overhaul — applies a linked device's whole
     * managed category set (`set_custom_categories`, the
     * desktop contract). The set validates entire before
     * anything lands (see [parseManagedCategories]): a missing
     * built-in, an unknown custom id, or a malformed entry
     * refuses the frame and the hub keeps last-known. A known
     * custom the set omits was deleted on the sender — deleted
     * here too (its conversations are unassigned, never
     * deleted). A sender-created custom (`id: null` +
     * `client_id`) is created and its client id echoed in the
     * snapshot. Included chats pin a manual assignment only
     * where the chat is not already filed there (the desktop's
     * included list is effective membership — pinning every
     * classifier-filed chat would freeze the classifier);
     * excluded chats lose any explicit row for the category
     * and ride the exclusion store. Without Pro, creating or
     * renaming/recolouring a custom category is refused
     * (`pro_required`); reorder, delete, view rules and mutes
     * stay free, like switching a filter rule off.
     */
    override suspend fun setCustomCategories(
        categories: List<SyncProtocol.ManagedCategoryWire>,
    ): ActionResult {
        val repo = customCategoryRepo ?: return ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "Categories are unavailable.",
        )
        val current = repo.observeAll().first()
        val currentById = current.associateBy { it.id }
        val entries = parseManagedCategories(categories, currentById.keys)
            ?: return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "Unknown category set.",
            )
        val customs = entries.filterIsInstance<ManagedCategoryEntry.Custom>()
        val authors = customs.any { entry ->
            val existing = entry.id?.let { currentById[it] }
            existing == null ||
                existing.name != entry.name ||
                existing.colorArgb != entry.colorArgb
        }
        if (!ProEntitlement.isPro && authors) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.PRO_REQUIRED,
                message = "Custom categories are Relay Pro.",
            )
        }
        // Create sender-made categories first so every later
        // step speaks hub ids.
        val resolvedIds = HashMap<String, Long>()
        for (entry in customs) {
            if (entry.id == null && entry.clientId != null) {
                val newId = repo.create(entry.name, entry.colorArgb)
                resolvedIds[entry.clientId] = newId
                createdCategoryClientIds[newId] = entry.clientId
            }
        }
        fun hubId(entry: ManagedCategoryEntry.Custom): Long =
            entry.id ?: resolvedIds.getValue(entry.clientId.orEmpty())
        // Rename / recolour the known customs; delete the omitted.
        for (entry in customs) {
            val existing = entry.id?.let { currentById[it] }
            if (existing != null &&
                (existing.name != entry.name || existing.colorArgb != entry.colorArgb)
            ) {
                repo.rename(existing.id, entry.name, entry.colorArgb)
            }
        }
        val keptIds = customs.map { hubId(it) }.toSet()
        for (existing in current) {
            if (existing.id !in keptIds) {
                repo.delete(existing.id)
                createdCategoryClientIds.remove(existing.id)
            }
        }
        repo.reorder(customs.map { hubId(it) })
        applyManagedAssignments(repo, entries, ::hubId)
        settings.update { appSettings ->
            val conv = appSettings.conversations
            val order = entries.map { entry ->
                when (entry) {
                    is ManagedCategoryEntry.Builtin -> entry.category.categoryStorageKey()
                    is ManagedCategoryEntry.Custom -> customCategoryStorageKey(hubId(entry))
                }
            }
            appSettings.copy(
                conversations = conv.copy(
                    categoryOrder = order,
                    builtinCategoryNames = entries
                        .filterIsInstance<ManagedCategoryEntry.Builtin>()
                        .filter { it.name != it.category.defaultEnglishLabel() }
                        .associate { it.category to it.name },
                    builtinCategoryColors = entries
                        .filterIsInstance<ManagedCategoryEntry.Builtin>()
                        .mapNotNull { entry ->
                            entry.colorArgb?.let { entry.category to it }
                        }
                        .toMap(),
                    categoryOnlyUnreadKeys = entries
                        .filter { it.onlyUnread }
                        .map { managedStorageKey(it, ::hubId) }
                        .toSet(),
                    categoryHideMutedKeys = entries
                        .filter { !it.includeMuted }
                        .map { managedStorageKey(it, ::hubId) }
                        .toSet(),
                    categoryExcludedConversationIds = entries
                        .filter { it.excludedIds.isNotEmpty() }
                        .associate {
                            managedStorageKey(it, ::hubId) to it.excludedIds.toSet()
                        },
                    mutedCategories = entries
                        .filterIsInstance<ManagedCategoryEntry.Builtin>()
                        .filter { it.muted }
                        .map { it.category }
                        .toSet(),
                    mutedCustomCategoryIds = customs
                        .filter { it.muted }
                        .map { hubId(it) }
                        .toSet(),
                    autoDelete24hCustomCategoryIds =
                    conv.autoDelete24hCustomCategoryIds.intersect(keptIds),
                ),
            )
        }
        return ActionResult(ok = true)
    }

    /** One entry's storage key, resolving sender-created customs. */
    private fun managedStorageKey(
        entry: ManagedCategoryEntry,
        hubId: (ManagedCategoryEntry.Custom) -> Long,
    ): String = when (entry) {
        is ManagedCategoryEntry.Builtin -> entry.category.categoryStorageKey()
        is ManagedCategoryEntry.Custom -> customCategoryStorageKey(hubId(entry))
    }

    /**
     * The included/excluded half of [setCustomCategories]: pin
     * a manual assignment for an included chat not already
     * filed in the category, drop the explicit row of an
     * excluded chat, and (customs only) drop explicit rows the
     * set no longer includes — a custom's included list IS its
     * explicit assignment set. Unknown conversations are
     * skipped, never a refusal: the sender's list may be stale.
     */
    private suspend fun applyManagedAssignments(
        repo: CustomCategoryRepository,
        entries: List<ManagedCategoryEntry>,
        hubId: (ManagedCategoryEntry.Custom) -> Long,
    ) {
        val conversations = allConversations().first().associateBy { it.id }
        var builtinAssigns = repo.observeAllBuiltinAssignments().first()
        var customAssigns = repo.observeAllAssignments().first()
        suspend fun save(
            conversationId: Long,
            builtins: Set<MessageCategory>,
            customIds: List<Long>,
        ) {
            repo.setExplicitAssignment(conversationId, builtins, customIds)
            builtinAssigns = repo.observeAllBuiltinAssignments().first()
            customAssigns = repo.observeAllAssignments().first()
        }
        fun explicitCustoms(conversationId: Long): List<Long> =
            customAssigns.filterValues { conversationId in it }.keys.toList()
        for (entry in entries) {
            for (conversationId in entry.includedIds) {
                val conversation = conversations[conversationId] ?: continue
                val builtins = builtinAssigns[conversationId].orEmpty()
                val customIds = explicitCustoms(conversationId)
                val hasExplicit = builtins.isNotEmpty() || customIds.isNotEmpty()
                when (entry) {
                    is ManagedCategoryEntry.Builtin -> {
                        val filed = if (hasExplicit) {
                            entry.category in builtins
                        } else {
                            MessageClassifier.classifyConversation(conversation) ==
                                entry.category
                        }
                        if (!filed) {
                            save(conversationId, builtins + entry.category, customIds)
                        }
                    }
                    is ManagedCategoryEntry.Custom -> {
                        if (hubId(entry) !in customIds) {
                            save(conversationId, builtins, customIds + hubId(entry))
                        }
                    }
                }
            }
            for (conversationId in entry.excludedIds) {
                if (conversationId !in conversations) continue
                val builtins = builtinAssigns[conversationId].orEmpty()
                val customIds = explicitCustoms(conversationId)
                when (entry) {
                    is ManagedCategoryEntry.Builtin -> {
                        if (entry.category in builtins) {
                            save(conversationId, builtins - entry.category, customIds)
                        }
                    }
                    is ManagedCategoryEntry.Custom -> {
                        if (hubId(entry) in customIds) {
                            save(conversationId, builtins, customIds - hubId(entry))
                        }
                    }
                }
            }
            if (entry is ManagedCategoryEntry.Custom && entry.id != null) {
                val assigned = customAssigns[entry.id].orEmpty()
                for (conversationId in assigned) {
                    if (conversationId in entry.includedIds ||
                        conversationId !in conversations
                    ) {
                        continue
                    }
                    save(
                        conversationId,
                        builtinAssigns[conversationId].orEmpty(),
                        explicitCustoms(conversationId) - entry.id,
                    )
                }
            }
        }
    }

    // -- Round 57: maps provider sync ------------------------------

    override fun observeMapsProvider(): Flow<MapsProviderState> =
        settings.flow.map {
            MapsProviderState(
                provider = it.smartActions.mapsProvider.toWire(),
                updatedAt = it.smartActions.mapsProviderUpdatedAt,
            )
        }

    override suspend fun mapsProvider(): MapsProviderState? =
        settings.hydratedOrNull()?.smartActions?.let {
            MapsProviderState(
                provider = it.mapsProvider.toWire(),
                updatedAt = it.mapsProviderUpdatedAt,
            )
        }

    override suspend fun setMapsProvider(provider: String, updatedAt: Long): ActionResult {
        val parsed = provider.toMapsProvider()
            ?: return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "Unknown maps provider.",
            )
        // Strictly newer wins; a tie stays with the phone — the
        // desktop reverts to the last phone-confirmed value. An
        // unhydrated read has no marker (0), so any real write
        // applies.
        val currentMarker = settings.hydratedOrNull()?.smartActions?.mapsProviderUpdatedAt ?: 0L
        if (updatedAt <= currentMarker) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.STALE,
                message = "Your phone already has a newer maps choice.",
            )
        }
        settings.update { current ->
            current.copy(
                smartActions = current.smartActions.copy(
                    mapsProvider = parsed,
                    // The RECEIVED marker, never "now": the marker
                    // is what last-write-wins compares across
                    // devices, and the broadcast carries it back to
                    // the writer.
                    mapsProviderUpdatedAt = updatedAt,
                ),
            )
        }
        return ActionResult(ok = true)
    }

    /** The provider as a wire string (the `maps_provider` alphabet). */
    private fun MapsProvider.toWire(): String = when (this) {
        MapsProvider.SYSTEM_DEFAULT -> SyncProtocol.MapsProviderWire.SYSTEM
        MapsProvider.GOOGLE_MAPS -> SyncProtocol.MapsProviderWire.GOOGLE
        MapsProvider.APPLE_MAPS -> SyncProtocol.MapsProviderWire.APPLE
        MapsProvider.OPENSTREETMAP -> SyncProtocol.MapsProviderWire.OSM
    }

    /** Parses a wire provider; unknown strings are null (refused, never a crash). */
    private fun String.toMapsProvider(): MapsProvider? = when (this) {
        SyncProtocol.MapsProviderWire.SYSTEM -> MapsProvider.SYSTEM_DEFAULT
        SyncProtocol.MapsProviderWire.GOOGLE -> MapsProvider.GOOGLE_MAPS
        SyncProtocol.MapsProviderWire.APPLE -> MapsProvider.APPLE_MAPS
        SyncProtocol.MapsProviderWire.OSM -> MapsProvider.OPENSTREETMAP
        else -> null
    }

    override suspend fun setReaction(conversationId: Long, messageId: Long, emoji: String?): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        // The message must belong to the named conversation: without
        // this, a stale or malicious client could set a reaction on
        // another thread's message (`setReaction` itself has no
        // membership guard — it is a local-state write, not a read).
        val message = repository.findMessageByIdForSync(messageId)
        if (message == null || message.conversationId != conversationId) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                message = "Message not found.",
            )
        }
        val previousEmoji = message.reactionEmoji
        // The phone's order: local state first, then the SMS. If the
        // SMS fails, the local reaction stays set. No dispatch is
        // needed when nothing changed (Noop) or when a removal has no
        // previous emoji to name in the removal SMS.
        val dispatch = when (val result = repository.setReaction(messageId, emoji)) {
            is SetReactionResult.First -> ReactionDispatch(result.messageId, result.emoji, false)
            is SetReactionResult.Changed -> ReactionDispatch(messageId, result.to, false)
            SetReactionResult.Removed ->
                previousEmoji?.let { ReactionDispatch(messageId, it, true) }
            SetReactionResult.Noop -> null
        }
        return dispatch?.let { dispatchReactionSms(it) } ?: ActionResult(ok = true)
    }

    /**
     * The phone's reaction-dispatch rules, in the same order the
     * thread screen applies them: no SMS when the user turned
     * reactions-to-recipient off, no re-send of the same reaction
     * within 60 s, and no removal SMS when a reaction came back
     * between the set and the dispatch. The local reaction is already
     * set in every case — only the SMS is gated. Our own messages
     * send too (the use case resolves the conversation's recipients).
     */
    private suspend fun dispatchReactionSms(dispatch: ReactionDispatch): ActionResult {
        val sending = (settings.hydratedOrNull() ?: AppSettings()).sending
        // The `when` short-circuits in order, so the anti-race re-read
        // only happens when the earlier gates passed.
        val skipSms = when {
            !sending.sendReactionsToRecipient -> true
            isRecentDuplicate(dispatch, recentReactionDispatches) -> true
            dispatch.isRemoval ->
                repository.findMessageByIdForSync(dispatch.messageId)?.reactionEmoji != null
            else -> false
        }
        if (skipSms) return ActionResult(ok = true)
        recentReactionDispatches[dispatch.messageId] =
            dispatch.copy(timestamp = System.currentTimeMillis())
        return when (
            sendReaction(dispatch.messageId, dispatch.emoji, sending.reactionFormat, dispatch.isRemoval)
        ) {
            is Outcome.Success -> ActionResult(ok = true)
            is Outcome.Failure -> ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.SEND_FAILED,
                message = "The reaction was saved on the phone but could not be sent.",
            )
        }
    }

    override suspend fun setPinnedMessage(conversationId: Long, messageId: Long?): ActionResult {
        if (resolveActionTarget(conversationId) == null) return unknownConversation()
        if (messageId != null) {
            // Same membership guard as `setReaction`: only a message
            // of this thread can be pinned in it.
            val message = repository.findMessageByIdForSync(messageId)
            if (message == null || message.conversationId != conversationId) {
                return ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                    message = "Message not found.",
                )
            }
            repository.setPinnedMessage(conversationId, messageId, System.currentTimeMillis())
        } else {
            repository.setPinnedMessage(conversationId, null, null)
        }
        return ActionResult(ok = true)
    }

    /**
     * E2E edit/delete — a linked device's `edit_message`. The
     * message must resolve (an unknown or ineligible id fails
     * the same generic way, so ids can't be probed; a Vault
     * message is engine-gated for a non-declaring session);
     * eligibility itself is the mutation
     * manager's call — it re-validates own / encrypted /
     * identified / SENT-or-DELIVERED text and the peer's current
     * capability before dispatching. On success the applied row
     * is re-read so the broadcast carries the stored body and
     * revision, not the request's claim.
     */
    override suspend fun editMessage(messageId: Long, body: String): MessageMutationResult {
        val message = resolveMutationTarget(messageId)
        if (message == null || body.isBlank()) {
            return mutationFailure(
                "This message couldn't be edited.",
                invalidRequest = message != null,
            )
        }
        if (body.toByteArray(Charsets.UTF_8).size > SyncProtocol.MAX_SEND_BODY_BYTES) {
            return MessageMutationResult(
                ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.MESSAGE_TOO_LONG,
                    message = "This message is too long to edit.",
                ),
                conversationId = message.conversationId,
            )
        }
        val manager = mutationManager
            ?: return mutationFailure("This message couldn't be edited.")
        return when (val outcome = manager.editMessage(messageId, body)) {
            is Outcome.Success -> {
                val applied = repository.findMessageByIdForSync(messageId) ?: message
                MessageMutationResult(
                    result = ActionResult(ok = true),
                    conversationId = applied.conversationId,
                    updated = SyncProtocol.MessageUpdated(
                        messageId = messageId.toString(),
                        conversationId = applied.conversationId.toString(),
                        body = applied.body,
                        editedAt = applied.editedAt,
                        editRevision = applied.editRevision,
                        e2eMessageId = applied.e2eMessageId,
                    ),
                )
            }
            is Outcome.Failure -> mutationFailure(
                "This message couldn't be edited.",
                error = outcome.error,
                conversationId = message.conversationId,
            )
        }
    }

    /**
     * E2E edit/delete — a linked device's `delete_message`.
     * Scope `me` deletes the hub copy through the repository's
     * own delete path (chunked transfers take their whole
     * transfer with them); scope `everyone` applies through the
     * mutation manager, which re-validates eligibility. Either
     * way a tombstone is recorded so offline devices reconcile
     * on reconnect, and the broadcast frame rides the result.
     * Deleting an already-deleted message whose tombstone is
     * still remembered answers success with the same frame — a
     * retry after a lost ack must not strand the client's copy.
     */
    /**
     * HD-send recovery write-back: recompute the transfer from
     * hub rows (sender, present indices, total, last arrival,
     * encryption) and let [ChunkRecoveryManager] apply its
     * stall/backoff/capability gates. The linked device names
     * only conversation + transfer; nothing it claims about the
     * transfer state is trusted.
     */
    override suspend fun requestChunkRecovery(
        conversationId: Long,
        transferId: String,
    ): ActionResult {
        val manager = chunkRecoveryManager ?: return ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "Chunk recovery is unavailable.",
        )
        val tid = transferId.lowercase()
        val messages = repository.messagesAfter(conversationId, 0L)
        val chunkRows = messages.mapNotNull { message ->
            val ref = message.attachments.firstNotNullOfOrNull {
                parseChunkTransfer(it.fileName)
            }?.takeIf { it.transferId == tid } ?: return@mapNotNull null
            message to ref
        }.filter { (message, _) ->
            message.direction == Message.Direction.INCOMING && message.encrypted
        }
        if (chunkRows.isEmpty()) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                message = "Transfer not found.",
            )
        }
        val sender = chunkRows.first().first.address
        val sameSender = chunkRows.filter { it.first.address == sender }
        val ref = sameSender.first().second
        val (kind, extension) = when {
            ref.kindKey.startsWith("m:") ->
                E2eChunkRequestMessage.KIND_MEDIA to ref.kindKey.removePrefix("m:")
            else ->
                E2eChunkRequestMessage.KIND_STICKER to
                    ref.kindKey.removePrefix("s:").ifEmpty { "zip" }
        }
        manager.onTransferRendered(
            sender = sender,
            tid = tid,
            kind = kind,
            ext = extension,
            total = ref.total,
            presentIndices = sameSender.map { it.second.index },
            lastChunkAtMs = sameSender.maxOf { it.first.date },
            encrypted = true,
            subId = sameSender.first().first.subId,
        )
        return ActionResult(ok = true)
    }

    /**
     * Chunked-transfer cancel from a linked device (desktop /
     * tablet `chunked_transfer_cancel` frame): the hub
     * tombstones the transfer first — its own dispatch loops,
     * the re-send responder and recovery all check the
     * tombstone, so remaining chunks stop and later chunks /
     * requests never revive it — then deletes the rows whole
     * (broadcast to every linked device, tombstoned for offline
     * ones), drops the retained source, and tells the peer to
     * stop their side. A transfer the hub does not hold, or a
     * direction that does not match its rows, refuses; a
     * completed transfer is not cancellable.
     */
    override suspend fun cancelChunkedTransfer(
        conversationId: Long,
        transferId: String,
        direction: String,
    ): ActionResult {
        val tid = transferId.lowercase()
        val incoming = direction ==
            SyncProtocol.ChunkedTransferCancel.DIRECTION_INCOMING
        val messages = repository.messagesAfter(conversationId, 0L)
        val chunkRows = messages.mapNotNull { message ->
            val ref = message.attachments.firstNotNullOfOrNull {
                parseChunkTransfer(it.fileName)
            }?.takeIf { it.transferId == tid } ?: return@mapNotNull null
            message to ref
        }.filter { (message, _) ->
            (message.direction == Message.Direction.INCOMING) == incoming
        }
        if (chunkRows.isEmpty()) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                message = "Transfer not found.",
            )
        }
        val ref = chunkRows.first().second
        val present = chunkRows.map { it.second.index }.distinct()
        if (present.size >= ref.total) {
            return ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "Transfer already complete.",
            )
        }
        val entryPoint = runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ChunkRecoveryEntryPoint::class.java,
            )
        }.getOrNull()
        entryPoint?.hdTransferCancelStore()?.cancel(tid)
        chunkRetainedStore?.delete(tid)
        val erased = repository.deleteMessages(
            listOf(chunkRows.first().first.id),
            setOf(tid),
        )
        for (id in erased) runCatching { tombstones.record(id, conversationId) }
        runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                MessageMutationEntryPoint::class.java,
            ).mutationForwarder()
                .onMessagesDeleted(erased.map { it to conversationId })
        }
        // Tell the peer: incoming = the sender; outgoing = every
        // conversation recipient.
        val addresses = if (incoming) {
            listOf(chunkRows.first().first.address)
        } else {
            repository.findById(conversationId)?.addresses
                ?.map { it.raw }.orEmpty()
        }
        val (kind, extension) = when {
            ref.kindKey.startsWith("m:") ->
                E2eChunkRequestMessage.KIND_MEDIA to
                    ref.kindKey.removePrefix("m:")
            ref.kindKey.startsWith("s:") ->
                E2eChunkRequestMessage.KIND_STICKER to
                    ref.kindKey.removePrefix("s:")
            else -> E2eChunkRequestMessage.KIND_STICKER to "zip"
        }
        chunkRecoveryManager?.sendChunkCancel(
            addresses = addresses,
            tid = tid,
            kind = kind,
            ext = extension,
            total = ref.total,
        )
        return ActionResult(ok = true)
    }

    override suspend fun deleteMessage(messageId: Long, scope: String): MessageMutationResult =
        deleteMessages(listOf(messageId), scope)

    /**
     * Batch delete: every named leader expands to its whole
     * chunk transfer and the full set erases in one transaction;
     * the result carries EVERY erased row so the broadcast is a
     * single `messages_deleted` frame. Delete-for-everyone goes
     * through the mutation manager, whose applier forwards the
     * batch itself — the result then carries no frame, so the
     * originator is answered by `action_result` alone and no
     * duplicate per-row frame follows the batch.
     */
    override suspend fun deleteMessages(
        messageIds: List<Long>,
        scope: String,
    ): MessageMutationResult {
        val ids = messageIds.distinct()
        val everyone = scope == SyncProtocol.DeleteMessage.SCOPE_EVERYONE
        val scopeKnown = everyone || scope == SyncProtocol.DeleteMessage.SCOPE_ME
        val manager = if (everyone) mutationManager else null
        val refused = !scopeKnown || ids.isEmpty() || (everyone && manager == null)
        if (refused) {
            return mutationFailure(
                "This message couldn't be deleted.",
                invalidRequest = !scopeKnown,
            )
        }
        val messages = ids.map { resolveMutationTarget(it) }
        return if (messages.any { it == null }) {
            alreadyDeletedResult(ids)
        } else {
            applyDeleteMessages(ids, messages.filterNotNull(), manager)
        }
    }

    /** Applies a validated batch delete, everyone-scope or hub-copy only. */
    private suspend fun applyDeleteMessages(
        ids: List<Long>,
        targets: List<Message>,
        manager: E2eMessageMutationManager?,
    ): MessageMutationResult {
        val conversationId = targets.first().conversationId
        tombstoneIncompleteTransfers(targets)
        if (manager != null) {
            when (val outcome = manager.deleteManyForEveryone(ids)) {
                is Outcome.Success -> Unit
                is Outcome.Failure -> return mutationFailure(
                    "This message couldn't be deleted.",
                    error = outcome.error,
                    conversationId = conversationId,
                )
            }
            for (id in ids) runCatching { tombstones.record(id, conversationId) }
            return MessageMutationResult(
                result = ActionResult(ok = true),
                conversationId = conversationId,
            )
        }
        val erased = repository.deleteMessages(ids)
        for (id in erased) runCatching { tombstones.record(id, conversationId) }
        return MessageMutationResult(
            result = ActionResult(ok = true),
            conversationId = conversationId,
            deletedMessages = erased.map { id ->
                SyncProtocol.MessageDeleted(
                    messageId = id.toString(),
                    conversationId = conversationId.toString(),
                )
            },
        )
    }

    /**
     * A linked device deleting an incomplete chunked transfer
     * mid-send/receive tombstones it on the hub first (Kristin
     * 2026-12-09), like `chunked_transfer_cancel`: otherwise the
     * hub dispatch loop kept sending after the rows erased and
     * remnant chunk rows resynced as a stuck sending tile.
     * Complete transfers are left alone so peer missing-chunk
     * recovery still works after a local delete.
     */
    private suspend fun tombstoneIncompleteTransfers(targets: List<Message>) {
        val conversationId = targets.firstOrNull()?.conversationId ?: return
        val transferIds = targets.flatMap { message ->
            message.attachments.mapNotNull {
                parseChunkTransfer(it.fileName)?.transferId
            }
        }.toSet()
        if (transferIds.isEmpty()) return
        val present = mutableMapOf<String, MutableSet<Int>>()
        val totals = mutableMapOf<String, Int>()
        val refs = repository.messagesAfter(conversationId, 0L)
            .flatMap { it.attachments }
            .mapNotNull { parseChunkTransfer(it.fileName) }
            .filter { it.transferId in transferIds }
        for (ref in refs) {
            present.getOrPut(ref.transferId) { mutableSetOf() } += ref.index
            totals[ref.transferId] = ref.total
        }
        val entryPoint = runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                context,
                ChunkRecoveryEntryPoint::class.java,
            )
        }.getOrNull()
        for (transferId in transferIds) {
            val total = totals[transferId]
            if (total != null && (present[transferId]?.size ?: 0) < total) {
                entryPoint?.hdTransferCancelStore()?.cancel(transferId)
                chunkRetainedStore?.delete(transferId)
            }
        }
    }

    /**
     * A batch naming a row the hub no longer holds: already gone
     * (tombstoned) counts as deleted for every id; anything else
     * refuses the whole batch.
     */
    private fun alreadyDeletedResult(ids: List<Long>): MessageMutationResult {
        val tombstoned = ids.map { id ->
            runCatching { tombstones.conversationIdOf(id) }.getOrNull()
        }
        return if (tombstoned.all { it != null }) {
            MessageMutationResult(
                result = ActionResult(ok = true),
                conversationId = tombstoned.first(),
                deletedMessages = ids.zip(tombstoned).map { (id, conversationId) ->
                    SyncProtocol.MessageDeleted(
                        messageId = id.toString(),
                        conversationId = conversationId.toString(),
                    )
                },
            )
        } else {
            mutationFailure("This message couldn't be deleted.")
        }
    }

    /** E2E edit/delete — the hub tombstones, replayed after a reconnect sync. */
    override suspend fun deletedMessageTombstones(): List<SyncProtocol.MessageDeleted> =
        runCatching { tombstones.frames() }.getOrDefault(emptyList())

    /**
     * The message a mutation may touch: existing, in an
     * existing conversation (Vault included — the engine
     * gates Vault targets per session). Null for an unknown
     * id — the caller answers the generic failure.
     */
    private suspend fun resolveMutationTarget(messageId: Long): Message? {
        val message = repository.findMessageByIdForSync(messageId) ?: return null
        return message.takeIf { resolveActionTarget(it.conversationId) != null }
    }

    /**
     * The conversation an action may touch: existing. Vault
     * rows resolve like any other (vault conversation sync);
     * the ENGINE refuses a Vault target for a session that
     * did not declare `supports_vault_conversations`, before
     * any of these paths run.
     */
    private suspend fun resolveActionTarget(conversationId: Long): Conversation? =
        repository.findById(conversationId)

    companion object {
        /** The render size `stickerSendUri` produces (512 px PNG). */
        private const val STICKER_PX = 512

        /** Round 71 — the only `state` a `scheduled_messages` entry ever carries. */
        private const val PENDING_STATE = "pending"
    }
}

/** One reaction SMS dispatch, as recorded for the 60 s dedup. */
private data class ReactionDispatch(
    val messageId: Long,
    val emoji: String,
    val isRemoval: Boolean,
    val timestamp: Long = 0L,
)

/** Slice 4 — one upload in progress: what `beginUpload` promised, and where its bytes land. */
private data class UploadSession(
    val dir: File,
    val partFile: File,
    val targetFile: File,
    val sizeBytes: Long,
    val sha256: String,
)

/** Slice 4 — one media send's entries, mapped — or the failure that refuses the send. */
private sealed interface AttachmentMapping {
    data class Ok(val payloads: List<SendMediaMmsUseCase.AttachmentPayload>) : AttachmentMapping
    data class Failed(val code: String, val message: String) : AttachmentMapping
}

/**
 * Parses one `set_conversation_categories` key list into the
 * built-in set + custom id list [CustomCategoryRepository
 * .setExplicitAssignment] takes, or null when ANY key is
 * malformed or names an unknown built-in — the caller refuses
 * the whole frame, applying nothing. Whether a custom id exists
 * is the caller's check (it needs the store). Duplicate keys
 * collapse: the frame carries a set, so a repeat is the same
 * membership stated twice, not an error. File scope, like
 * [unknownConversation].
 */
private fun parseConversationCategoryKeys(
    categories: List<String>,
): Pair<Set<MessageCategory>, List<Long>>? {
    if (categories.any { !isConversationCategoryKey(it) }) return null
    val builtins = categories.mapNotNull { key ->
        if (key.startsWith("builtin:")) {
            MessageCategory.fromWireKey(key.removePrefix("builtin:"))
        } else {
            null
        }
    }.toSet()
    val customs = categories.mapNotNull { key ->
        if (key.startsWith("custom:")) key.removePrefix("custom:").toLongOrNull() else null
    }.distinct()
    return builtins to customs
}

/**
 * Whether one category key is well-formed: `builtin:<wire>` with
 * a known wire key, or `custom:<id>` with a decimal id (digits
 * only — no sign, no spaces — that fits a Long). Existence of
 * the custom id is checked separately, against the store.
 */
private fun isConversationCategoryKey(key: String): Boolean = when {
    key.startsWith("builtin:") ->
        MessageCategory.fromWireKey(key.removePrefix("builtin:")) != null
    key.startsWith("custom:") -> key.removePrefix("custom:").let { id ->
        id.isNotEmpty() && id.all { it.isDigit() } && id.toLongOrNull() != null
    }
    else -> false
}

/**
 * The `unknown_conversation` action failure. File scope, not a class
 * member: it touches no class state, and the class is at the Detekt
 * function limit.
 */
private fun unknownConversation(): ActionResult = ActionResult(
    ok = false,
    code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
    message = "Conversation not found.",
)

/** Linked-device Vault move — the generic move refusal. */
private fun vaultMoveFailed(inVault: Boolean = true): ActionResult = ActionResult(
    ok = false,
    code = SyncProtocol.MessageFailed.INTERNAL,
    message = if (inVault) {
        "Couldn't move this conversation to the Vault."
    } else {
        "Couldn't move this conversation out of the Vault."
    },
)

/**
 * Disappearing messages — the generic timer-change refusal,
 * in the phone dialog's own wording
 * (`details_disappearing_failed_body`), so a linked device
 * toasts exactly what the phone would have shown. File
 * scope, like [unknownConversation].
 */
private fun disappearingFailed(): ActionResult = ActionResult(
    ok = false,
    code = SyncProtocol.MessageFailed.SEND_FAILED,
    message = "Couldn't change disappearing messages. Nothing was changed. Try again.",
)

/**
 * E2E edit/delete — one generic mutation failure. The code maps
 * the manager's [AppError] onto the wire set; the message stays
 * generic so a linked device learns nothing about the row
 * (ineligible and unknown read the same). File scope, like
 * [unknownConversation].
 */
private fun mutationFailure(
    message: String,
    error: AppError? = null,
    conversationId: Long? = null,
    invalidRequest: Boolean = false,
): MessageMutationResult {
    val code = when {
        invalidRequest || error is AppError.Validation ->
            SyncProtocol.MessageFailed.INVALID_REQUEST
        error is AppError.RecipientBlocked -> SyncProtocol.MessageFailed.BLOCKED_RECIPIENT
        error == null || error is AppError.NotFound ->
            SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION
        else -> SyncProtocol.MessageFailed.SEND_FAILED
    }
    return MessageMutationResult(
        result = ActionResult(ok = false, code = code, message = message),
        conversationId = conversationId,
    )
}

/**
 * The `hub_no_contacts_write` action failure (round 3, item 9):
 * WRITE_CONTACTS is not granted, so the phone cannot save a photo
 * the desktop picked. File scope, like [unknownConversation].
 */
private fun noContactsWrite(): ActionResult = ActionResult(
    ok = false,
    code = SyncProtocol.MessageFailed.HUB_NO_CONTACTS_WRITE,
    message = "Relay on the phone needs permission to change contacts. " +
        "Allow it in the phone's app settings, then pick the photo again.",
)

/** Same window as the thread screen's reaction burst guard (60 s). */
private const val REACTION_DEDUP_WINDOW_MS = 60_000L

/**
 * The 60 s same-emoji dedup, mirroring the thread screen's burst
 * guard. File scope, not a class member: the dispatch log arrives as
 * a parameter, and the class is at the Detekt function limit.
 */
private fun isRecentDuplicate(
    dispatch: ReactionDispatch,
    recentDispatches: MutableMap<Long, ReactionDispatch>,
): Boolean {
    val now = System.currentTimeMillis()
    recentDispatches.entries.removeAll { now - it.value.timestamp > REACTION_DEDUP_WINDOW_MS }
    val last = recentDispatches[dispatch.messageId]
    return last != null && last.emoji == dispatch.emoji && last.isRemoval == dispatch.isRemoval &&
        now - last.timestamp < REACTION_DEDUP_WINDOW_MS
}

/** Lowercase hex, no separators — the wire's SHA-256 shape. */
private fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val chars = CharArray(size * 2)
    forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xFF
        chars[index * 2] = digits[value shr 4]
        chars[index * 2 + 1] = digits[value and 0x0F]
    }
    return chars.concatToString()
}

// -- Slice 4: upload staging helpers (file scope, not class members:
// the class is at the Detekt function limit, and these need no class
// state beyond what their parameters carry) --------------------------

/** Staging root under `cacheDir`, one subdir per send key. */
private const val UPLOADS_DIR = "sync_uploads"

/** Staging dirs older than this are swept on the next upload (24 h). */
private const val UPLOAD_TTL_MS = 24L * 60 * 60 * 1000

/** Staged file names are capped at this many stem chars (the extension is kept). */
private const val MAX_STAGED_STEM_CHARS = 100

/** An extension longer than this is treated as part of the stem, not an extension. */
private const val MAX_EXTENSION_CHARS = 10

/** A start frame is usable when the index, size, MIME, and digest are all present and sane. */
private fun isValidUploadStart(index: Int, mimeType: String, sizeBytes: Long, sha256: String): Boolean =
    index >= 0 && sizeBytes > 0L && mimeType.isNotBlank() && sha256.isNotBlank()

/** The staging dir for one send key: `cacheDir/sync_uploads/<sanitized key>/`. */
internal fun uploadDir(cacheDir: File, clientMessageId: String): File =
    File(File(cacheDir, UPLOADS_DIR), sanitizeClientKey(clientMessageId))

/** The in-flight upload key: the sanitized client key + the attachment index. */
internal fun uploadKey(clientMessageId: String, index: Int): String =
    "${sanitizeClientKey(clientMessageId)}:$index"

/**
 * The client key is client-controlled: only key-safe chars survive,
 * so it can never escape the staging root (`..` becomes `__`). A
 * UUID passes through unchanged.
 */
internal fun sanitizeClientKey(clientMessageId: String): String =
    clientMessageId
        .map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
        .joinToString("")
        .takeIf { it.isNotBlank() } ?: "upload"

/**
 * The staged file's name: the client-supplied name, reduced to a
 * bare basename (path separators stripped — a malicious client must
 * never pick the path), prefixed with the index so two attachments
 * with the same name in one send can't overwrite each other. A
 * missing or unusable name falls back to `attachment-<index>` plus
 * the MIME extension. The stem is capped (the extension is kept) so
 * over-long names can't break the filesystem limit.
 */
internal fun stagedFileName(index: Int, fileName: String?, mimeType: String?): String {
    val base = fileName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.filter { it.code >= 0x20 }
        ?.trim()
        .orEmpty()
    if (base.isEmpty() || base == "." || base == "..") {
        val ext = extensionForMime(mimeType)?.let { ".$it" }.orEmpty()
        return "attachment-$index$ext"
    }
    val ext = base.substringAfterLast('.', "")
        .takeIf { it.isNotEmpty() && it.length <= MAX_EXTENSION_CHARS }
        ?.let { ".$it" }
        .orEmpty()
    val stem = if (ext.isNotEmpty()) base.dropLast(ext.length) else base
    return "$index-${stem.take(MAX_STAGED_STEM_CHARS)}$ext"
}

/**
 * The extension a staged file gets when the client sent no usable
 * name — a small fixed map, not the framework's `MimeTypeMap`
 * (which needs the Android runtime; this runs on plain-JVM tests
 * too).
 */
private fun extensionForMime(mimeType: String?): String? = when (mimeType?.lowercase()) {
    "image/jpeg" -> "jpg"
    "image/png" -> "png"
    "image/gif" -> "gif"
    "image/webp" -> "webp"
    "image/heic", "image/heif" -> "heic"
    "video/mp4" -> "mp4"
    "video/3gpp" -> "3gp"
    "audio/mpeg" -> "mp3"
    "audio/ogg" -> "ogg"
    "audio/wav", "audio/x-wav" -> "wav"
    "audio/mp4" -> "m4a"
    "audio/3gpp" -> "3gp"
    "audio/amr" -> "amr"
    "application/x-tgsticker" -> "tgs"
    "application/pdf" -> "pdf"
    "text/plain" -> "txt"
    else -> null
}

/**
 * Deletes staging dirs older than 24 h — uploads whose send never
 * came (cancelled, socket died). Runs on every new upload; the
 * in-flight map drops the swept sessions with their dirs.
 */
private fun sweepStaleUploads(
    cacheDir: File,
    uploads: MutableMap<String, UploadSession>,
    now: Long = System.currentTimeMillis(),
) {
    val root = File(cacheDir, UPLOADS_DIR)
    val dirs = root.listFiles()?.filter { it.isDirectory } ?: return
    for (dir in dirs) {
        if (now - dir.lastModified() > UPLOAD_TTL_MS && dir.deleteRecursively()) {
            uploads.entries.removeAll { it.value.dir == dir }
        }
    }
}

/**
 * SHA-256 hex of a staged file, streamed (note uploads run to
 * 25 MB, so the streaming pass matters). `null` when the file
 * can't be read.
 */
private fun sha256Hex(file: File): String? = try {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(SyncProtocol.ATTACHMENT_CHUNK_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    digest.digest().toHex()
} catch (e: Exception) {
    Timber.w(e, "RepositorySyncMessageSource: staged file hash failed")
    null
}

/**
 * Domain → wire mapping. Ids are decimal strings of the Room ids.
 * E2E (§9.1): [encryptedAddresses] is the set of addresses whose
 * peer state is ENCRYPTED — a 1:1 conversation is `encrypted` when
 * its single address is in the set. Round 49 (design §13): a GROUP
 * is `encrypted` when EVERY member is in [groupEncryptedAddresses]
 * (the ENCRYPTED + group-capable set, blocked members already
 * subtracted by the caller).
 *
 * Round 47 — the set holds CANONICAL keys (round 46: the peer
 * repository keys rows by [canonicalPhone], NANP country code
 * stripped), while a conversation's stored number may still carry
 * `+1` — so the address is canonicalized before comparing, or a
 * `+1`-stored thread never matches its ENCRYPTED peer and the
 * desktop shows no lock. The old normalized/raw checks are gone
 * on purpose: the raw check matched legacy pre-round-46 rows
 * (keyed by `normalizePhone` alone, `+1…`), whose sessions round
 * 46 left unreachable — matching one would flag a thread
 * encrypted whose messages go out plain.
 */
/**
 * Whether this conversation currently sends encrypted: a 1:1
 * whose peer is in [encryptedAddresses], or a group whose
 * every member is in [groupEncryptedAddresses]. Shared by the
 * snapshot's `encrypted` flag and the pack-sticker send plan,
 * so both read the same thread state.
 */
private fun Conversation.isEncrypted(
    encryptedAddresses: Set<String>,
    groupEncryptedAddresses: Set<String>,
): Boolean = if (isGroup) {
    // An empty group never flags encrypted — `all` on an empty
    // list is vacuously true, so the non-empty check is
    // load-bearing.
    addresses.isNotEmpty() &&
        addresses.all { it.normalized.canonicalPhone() in groupEncryptedAddresses }
} else {
    val single = addresses.singleOrNull()
    single != null && single.normalized.canonicalPhone() in encryptedAddresses
}

private fun Conversation.toSynced(
    messageCount: Int,
    encryptedAddresses: Set<String> = emptySet(),
    groupEncryptedAddresses: Set<String> = emptySet(),
): SyncedConversation {
    val encrypted = isEncrypted(encryptedAddresses, groupEncryptedAddresses)
    return SyncedConversation(
        id = id.toString(),
        threadId = threadId,
        addresses = addresses.map { it.raw },
        displayName = displayName,
        customName = customName,
        title = title,
        lastMessageAt = lastMessageAt,
        lastMessagePreview = lastMessagePreview,
        unread = unreadCount,
        pinned = pinned,
        archived = archived,
        muted = muted,
        blocked = blocked,
        messageCount = messageCount,
        pinnedMessageId = pinnedMessageId?.toString(),
        pinnedMessageAt = pinnedMessageAt,
        encrypted = encrypted,
        // Round 62 — the per-chat accent rides the row: a color
        // change re-emits the conversation list, so the engine
        // pushes a `conversation_updated` carrying it to every
        // session (desktop and client-mode tablets alike).
        chatColor = bubbleColorArgb?.toChatColorHex(),
        // Round 71 item 14 — the gradient preset id rides the row
        // the same way (null = no gradient; the solid colour is
        // already null then, the two being mutually exclusive).
        chatGradient = bubbleGradientId,
        groupLeftAt = groupLeftAt,
        groupBlockedAt = groupBlockedAt,
        plainGroupLeft = groupBlockedAt != null,
        // Disappearing messages — the timer rides the row the
        // same way (0 = off, omitted on the wire): a change
        // picked on the phone, received from the peer, or
        // applied from a linked device re-emits the list, so
        // the engine pushes a `conversation_updated` carrying
        // the new timer to every session.
        disappearingTimerMs = disappearingTimerMs ?: 0L,
        // Vault conversation sync — the placement rides the
        // row (omitted on the wire while false); the engine
        // withholds Vault rows from a non-declaring session.
        inVault = inVault,
    )
}

private fun Attachment.toSynced(): SyncedAttachment = SyncedAttachment(
    id = id.toString(),
    mimeType = mimeType,
    fileName = fileName,
    sizeBytes = sizeBytes,
    width = width,
    height = height,
    durationMs = durationMs,
)

private fun DomainMessageState.toSynced(): MessageState = MessageState(
    id = id,
    conversationId = conversationId,
    status = status.name.lowercase(),
    reaction = reactionEmoji,
    reactionBy = reactionByAddress,
    reactionIsOwn = reactionIsOwn,
    read = read,
    starred = starred,
    // Round 69 — the states watch carries the first-read time so a
    // receipt landing pushes a `message_updated` with `read_at`.
    readAt = readAt,
    // E2E edit/delete — the states watch carries the edited
    // state so an edit landing on the hub pushes the new body.
    body = body,
    editedAt = editedAt,
    editRevision = editRevision,
    e2eMessageId = e2eMessageId,
    errorCode = errorCode,
    viaDirect = viaDirect,
)

/**
 * Slice 5 — domain → wire mapping. A contact with a blank name is
 * dropped (a contact with no name is not useful to display), and so
 * is one with no usable numbers. Numbers are the `PhoneAddress`
 * normalized forms (the phone's own `normalizePhone`, with the
 * alphanumeric fallback) — the normalized form is the join key on
 * both sides. `photoUpdatedAt` rides only when a photo exists.
 * [SyncedContact.contactId] is the server's internal diff key —
 * `@Transient`, never on the wire.
 */
private fun Contact.toSynced(): SyncedContact? {
    val name = displayName?.takeIf { it.isNotBlank() } ?: return null
    val phones = phones.map { it.normalized }.filter { it.isNotEmpty() }.distinct()
    if (phones.isEmpty()) return null
    val hasPhoto = photoUri != null || photoFullUri != null
    return SyncedContact(
        displayName = name,
        phones = phones,
        emails = emails,
        hasPhoto = hasPhoto,
        photoUpdatedAt = if (hasPhoto) photoUpdatedAt else null,
        contactId = id ?: 0L,
    )
}
