/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/**
 * Slice 2 — a controllable [SyncMessageSource] for engine + handler
 * tests. The conversation flow is a SharedFlow (not a StateFlow) so
 * a test can re-emit an EQUAL list and prove the engine's diff stays
 * silent; a StateFlow would swallow the re-emission.
 */
internal class FakeSyncMessageSource : SyncMessageSource {
    var readiness: Readiness = Readiness.Ready
    var isDefaultSms: Boolean = true
    var snapshot: List<SyncedConversation> = emptyList()
    val conversationsFlow = MutableSharedFlow<List<SyncedConversation>>(replay = 1)

    /** Live muted-category set (wire strings); the engine collects this. */
    val mutedCategoriesFlow = MutableSharedFlow<Set<String>>(replay = 1)

    /** Live maps-provider state (wire provider + marker); the engine collects this. */
    val mapsProviderFlow = MutableSharedFlow<MapsProviderState>(replay = 1)
    val messagesByConversation = mutableMapOf<Long, MutableList<SyncedMessage>>()
    val statesFlow = MutableStateFlow<Map<Long, MessageState>>(emptyMap())
    var maxId: Long = 0L

    /** [maxMessageId] throws this many times before answering. */
    var maxIdFailuresRemaining: Int = 0

    /** When set, [conversations] suspends on this gate until the test completes it. */
    var conversationsGate: CompletableDeferred<Unit>? = null

    init {
        conversationsFlow.tryEmit(emptyList())
        mutedCategoriesFlow.tryEmit(emptySet())
        mapsProviderFlow.tryEmit(MapsProviderState(provider = "system", updatedAt = 0L))
    }

    override suspend fun conversations(): List<SyncedConversation> {
        conversationsGate?.await()
        return snapshot
    }

    override fun observeConversations(): Flow<List<SyncedConversation>> = conversationsFlow

    override suspend fun messagesBefore(
        conversationId: Long,
        beforeId: Long,
        limit: Int,
    ): List<SyncedMessage> {
        val all = messagesByConversation[conversationId].orEmpty()
        return all.filter { beforeId == 0L || it.id.toLong() < beforeId }
            .sortedByDescending { it.id.toLong() }
            .take(limit)
    }

    override suspend fun messagesAfter(conversationId: Long, afterId: Long): List<SyncedMessage> =
        messagesByConversation[conversationId].orEmpty()
            .filter { it.id.toLong() > afterId }
            .sortedBy { it.id.toLong() }

    override suspend fun totalMessageCount(): Long =
        messagesByConversation.values.sumOf { it.size }.toLong()

    override suspend fun messageCountsByConversation(): Map<Long, Int> =
        messagesByConversation.mapValues { it.value.size }

    override suspend fun maxMessageId(): Long {
        if (maxIdFailuresRemaining > 0) {
            maxIdFailuresRemaining--
            error("max id read failed")
        }
        return maxId
    }

    // -- Vault conversation sync -------------------------------------
    // The fake's Vault rows are the snapshot/flow rows flagged
    // `inVault`; the engine's per-session gate reads them through
    // these overrides exactly as it reads the real source.

    /** The rows the gate should judge: the latest live emission, else the snapshot. */
    private fun currentConversations(): List<SyncedConversation> =
        conversationsFlow.replayCache.lastOrNull()?.takeIf { it.isNotEmpty() }
            ?: snapshot

    override suspend fun maxMessageId(includeVault: Boolean): Long {
        if (includeVault) return maxMessageId()
        val vaultIds = currentConversations().filter { it.inVault }
            .mapNotNull { it.id.toLongOrNull() }.toSet()
        return messagesByConversation.entries
            .filter { it.key !in vaultIds }
            .flatMap { it.value }
            .maxOfOrNull { it.id.toLong() } ?: 0L
    }

    override suspend fun isVaultConversation(conversationId: Long): Boolean =
        currentConversations().any {
            it.id.toLongOrNull() == conversationId && it.inVault
        }

    override suspend fun conversationIdForMessage(messageId: Long): Long? =
        messagesByConversation.entries.firstOrNull { (_, messages) ->
            messages.any { it.id.toLongOrNull() == messageId }
        }?.key

    override fun observeMessageStates(ids: List<Long>): Flow<List<MessageState>> =
        statesFlow.map { states -> ids.mapNotNull { states[it] } }

    override suspend fun readiness(): Readiness = readiness

    /** How many times [isDefaultSmsApp] was called — the watchdog-throttle pin. */
    var isDefaultSmsCalls: Int = 0
        private set

    override suspend fun isDefaultSmsApp(): Boolean {
        isDefaultSmsCalls++
        return isDefaultSms
    }

    var tunnelIp: String? = null

    override suspend fun tunnelIp(): String? = tunnelIp

    // -- Slice 3: send + write-back -----------------------------------
    // Each records its call and answers from a configurable result, so
    // engine tests can pin the routing without the real send path.

    val sends = mutableListOf<SendCall>()
    var sendResult: SendResult = SendResult.Sent(messageId = 999, status = "pending")

    /** When set, [sendMessage] throws this instead of answering. */
    var sendError: Throwable? = null

    override suspend fun sendMessage(
        clientMessageId: String,
        conversationId: Long,
        body: String,
        replyToMessageId: Long?,
        attachments: List<SendAttachmentInput>?,
    ): SendResult {
        sendError?.let { throw it }
        sends += SendCall(clientMessageId, conversationId, body, replyToMessageId, attachments)
        return sendResult
    }

    val actions = mutableListOf<ActionCall>()
    var actionResult: ActionResult = ActionResult(ok = true)

    /** When set, every action throws this instead of answering. */
    var actionError: Throwable? = null

    override suspend fun markRead(conversationId: Long): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("mark_read", conversationId)
        return actionResult
    }

    override suspend fun markUnread(conversationId: Long): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("mark_unread", conversationId)
        return actionResult
    }

    override suspend fun markAllRead(): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("mark_all_read")
        return actionResult
    }

    override suspend fun setPinned(conversationId: Long, pinned: Boolean): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_pin", conversationId, value = pinned)
        return actionResult
    }

    override suspend fun setArchived(conversationId: Long, archived: Boolean): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_archived", conversationId, value = archived)
        return actionResult
    }

    override suspend fun setMuted(conversationId: Long, muted: Boolean): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_muted", conversationId, value = muted)
        return actionResult
    }

    override suspend fun setDisappearingTimer(
        conversationId: Long,
        timerMs: Long,
    ): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_disappearing_timer", conversationId, timerMs = timerMs)
        return actionResult
    }

    override suspend fun setBlocked(conversationId: Long, blocked: Boolean): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_blocked", conversationId, value = blocked)
        return actionResult
    }

    override suspend fun setVault(conversationId: Long, inVault: Boolean): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_vault", conversationId, value = inVault)
        return actionResult
    }

    override suspend fun setChatColor(
        conversationId: Long,
        color: String?,
        gradient: String?,
    ): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_chat_color", conversationId, color = color, gradient = gradient)
        return actionResult
    }

    // -- Round 72: chat backgrounds -----------------------------------
    // Same shape as the contact-photo surface: each apply records
    // its call (bytes copied, so a later mutation cannot rewrite
    // the record) and answers from a configurable result, and the
    // snapshot entries are independently configurable.

    /** What [setChatBackground] recorded, in call order. */
    val backgroundSets = mutableListOf<BackgroundSetCall>()

    /** What [setChatBackground] answers; `ok: true` by default. */
    var backgroundSetResult: ActionResult = ActionResult(ok = true)

    /** What [chatBackgrounds] answers. */
    var chatBackgroundEntries: List<ChatBackgroundEntry> = emptyList()

    /** When set, [chatBackgrounds] throws this instead of answering. */
    var chatBackgroundsError: Throwable? = null

    override suspend fun setChatBackground(
        conversationId: Long,
        imageBytes: ByteArray?,
        colorArgb: Int?,
        brightness: Float?,
    ): ActionResult {
        actionError?.let { throw it }
        backgroundSets += BackgroundSetCall(
            conversationId,
            imageBytes?.copyOf(),
            colorArgb,
            brightness,
        )
        return backgroundSetResult
    }

    override suspend fun chatBackgrounds(): List<ChatBackgroundEntry> {
        chatBackgroundsError?.let { throw it }
        return chatBackgroundEntries
    }

    override suspend fun setReaction(conversationId: Long, messageId: Long, emoji: String?): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_reaction", conversationId, messageId = messageId, emoji = emoji)
        return actionResult
    }

    override suspend fun setPinnedMessage(conversationId: Long, messageId: Long?): ActionResult {
        actionError?.let { throw it }
        actions += ActionCall("set_pinned_message", conversationId, messageId = messageId)
        return actionResult
    }

    // -- E2E edit/delete ---------------------------------------------
    // Records its call and answers from a configurable result, like
    // the write-back actions above.

    val edits = mutableListOf<Pair<Long, String>>()
    var editResult: MessageMutationResult = MessageMutationResult(ActionResult(ok = true))

    override suspend fun editMessage(messageId: Long, body: String): MessageMutationResult {
        actionError?.let { throw it }
        edits += messageId to body
        return editResult
    }

    val deletes = mutableListOf<Pair<Long, String>>()
    var deleteResult: MessageMutationResult = MessageMutationResult(ActionResult(ok = true))

    override suspend fun deleteMessage(messageId: Long, scope: String): MessageMutationResult {
        actionError?.let { throw it }
        deletes += messageId to scope
        return deleteResult
    }

    var tombstones: List<SyncProtocol.MessageDeleted> = emptyList()

    override suspend fun deletedMessageTombstones(): List<SyncProtocol.MessageDeleted> = tombstones

    // -- Slice 4: attachment bytes --------------------------------------
    // Same shape as the send surface: each records its call and
    // answers from a configurable result.

    val attachmentRequests = mutableListOf<Pair<Long, Long>>()
    var openAttachmentResult: AttachmentOpenResult = AttachmentOpenResult.Unknown

    /** When set, [openAttachment] throws this instead of answering. */
    var openAttachmentError: Throwable? = null

    override suspend fun openAttachment(
        attachmentId: Long,
        messageId: Long,
    ): AttachmentOpenResult {
        openAttachmentError?.let { throw it }
        attachmentRequests += attachmentId to messageId
        return openAttachmentResult
    }

    val uploadStarts = mutableListOf<UploadStartCall>()
    var uploadStartResult: UploadResult = UploadResult.Ok

    /** When set, [beginUpload] throws this instead of answering. */
    var uploadStartError: Throwable? = null

    override suspend fun beginUpload(
        clientMessageId: String,
        index: Int,
        mimeType: String,
        fileName: String?,
        sizeBytes: Long,
        sha256: String,
        kind: String?,
    ): UploadResult {
        uploadStartError?.let { throw it }
        uploadStarts += UploadStartCall(clientMessageId, index, mimeType, fileName, sizeBytes, sha256, kind)
        return uploadStartResult
    }

    val uploadChunks = mutableListOf<UploadChunkCall>()
    var uploadChunkResult: UploadResult = UploadResult.Ok

    /** When set, [appendUploadChunk] throws this instead of answering. */
    var uploadChunkError: Throwable? = null

    override suspend fun appendUploadChunk(
        clientMessageId: String,
        index: Int,
        offset: Long,
        bytes: ByteArray,
        final: Boolean,
    ): UploadResult {
        uploadChunkError?.let { throw it }
        uploadChunks += UploadChunkCall(clientMessageId, index, offset, bytes.copyOf(), final)
        return uploadChunkResult
    }

    // -- Phase 2: scheduled sends --------------------------------------
    // Same shape as the send surface: records its call and answers
    // from a configurable result.

    val schedules = mutableListOf<ScheduleCall>()
    var scheduleResult: ScheduleResult = ScheduleResult.Scheduled(messageId = 4242, sendAt = 1_800_000_000_000L)

    /** When set, [scheduleMessage] throws this instead of answering. */
    var scheduleError: Throwable? = null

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
        scheduleError?.let { throw it }
        schedules += ScheduleCall(clientMessageId, conversationId, body, sendAt, recurrence)
        val result = scheduleResult
        // Echo the asked recurrence like the real hub, unless the
        // test configured an explicit result recurrence.
        return if (result is ScheduleResult.Scheduled && result.recurrence == null) {
            result.copy(recurrence = recurrence)
        } else {
            result
        }
    }

    val cancels = mutableListOf<String>()
    var cancelResult: CancelResult = CancelResult.Cancelled

    /** When set, [cancelScheduledMessage] throws this instead of answering. */
    var cancelError: Throwable? = null

    override suspend fun cancelScheduledMessage(clientMessageId: String): CancelResult {
        cancelError?.let { throw it }
        cancels += clientMessageId
        return cancelResult
    }

    // -- Round 71: scheduled listing + cancel by row id --------------
    // Same shape as the cancel surface: the snapshot is a
    // configurable list, the cancel records its call and answers
    // from a configurable result.

    var pendingScheduled: List<SyncProtocol.ScheduledMessageEntry> = emptyList()

    /** When set, [pendingScheduledMessages] throws this instead of answering. */
    var pendingScheduledError: Throwable? = null

    override suspend fun pendingScheduledMessages(): List<SyncProtocol.ScheduledMessageEntry> =
        pendingScheduledMessages(includeVault = false)

    override suspend fun pendingScheduledMessages(
        includeVault: Boolean,
    ): List<SyncProtocol.ScheduledMessageEntry> {
        pendingScheduledError?.let { throw it }
        if (includeVault) return pendingScheduled
        // The masked snapshot: Vault conversations' schedules
        // are withheld, like the real source's screen mask.
        return pendingScheduled.filter { entry ->
            entry.conversationId.toLongOrNull()
                ?.let { !isVaultConversation(it) } ?: true
        }
    }

    val cancelByIds = mutableListOf<Long>()

    /** The `includeVault` flag each cancel-by-id carried, in call order. */
    val cancelByIdIncludeVault = mutableListOf<Boolean>()
    var cancelByIdResult: CancelResult = CancelResult.Cancelled

    /** When set, [cancelScheduledMessageById] throws this instead of answering. */
    var cancelByIdError: Throwable? = null

    override suspend fun cancelScheduledMessageById(messageId: Long): CancelResult =
        cancelScheduledMessageById(messageId, includeVault = false)

    override suspend fun cancelScheduledMessageById(
        messageId: Long,
        includeVault: Boolean,
    ): CancelResult {
        cancelByIdError?.let { throw it }
        cancelByIds += messageId
        cancelByIdIncludeVault += includeVault
        return cancelByIdResult
    }

    // -- Create conversation from the desktop ---------------------------
    // Same shape as the send surface: records its call and answers
    // from a configurable result.

    val creates = mutableListOf<CreateCall>()
    var createResult: CreateConversationResult = CreateConversationResult.Created(
        sampleConversation(id = 123, title = "Family"),
    )

    /** When set, [createConversation] throws this instead of answering. */
    var createError: Throwable? = null

    override suspend fun createConversation(
        addresses: List<String>,
        customName: String?,
    ): CreateConversationResult {
        createError?.let { throw it }
        creates += CreateCall(addresses, customName)
        return createResult
    }

    // -- Slice 5: contact sync ----------------------------------------
    // Same shape as the send surface: the snapshot is a configurable
    // list, the avatar answers from a configurable result.

    var contactsSnapshot: List<SyncedContact> = emptyList()
    var contactsReadiness: ContactReadiness = ContactReadiness.Ready

    /** When set, [contacts] throws this instead of answering. */
    var contactsError: Throwable? = null

    /** How many times [contacts] was called — the no-double-read pin. */
    var contactsCalls: Int = 0
        private set

    override suspend fun contacts(): List<SyncedContact> {
        contactsError?.let { throw it }
        contactsCalls++
        return contactsSnapshot
    }

    val avatarRequests = mutableListOf<String>()
    var openAvatarResult: AvatarOpenResult = AvatarOpenResult.Unknown

    /** When set, [openAvatar] throws this instead of answering. */
    var openAvatarError: Throwable? = null

    override suspend fun openAvatar(address: String): AvatarOpenResult {
        openAvatarError?.let { throw it }
        avatarRequests += address
        return openAvatarResult
    }

    /** How many times [contactsReadiness] was called — the no-periodic-scan pin. */
    var contactsReadinessCalls: Int = 0
        private set

    override suspend fun contactsReadiness(): ContactReadiness {
        contactsReadinessCalls++
        return contactsReadiness
    }

    // -- Round 3: contact photo ---------------------------------------
    // Same shape as the send surface: records its call and answers
    // from a configurable result.

    val photoSets = mutableListOf<PhotoSetCall>()
    var photoSetResult: ActionResult = ActionResult(ok = true)

    /** When set, [setContactPhoto] throws this instead of answering. */
    var photoSetError: Throwable? = null

    override suspend fun setContactPhoto(
        address: String,
        photoBytes: ByteArray,
    ): ActionResult {
        photoSetError?.let { throw it }
        photoSets += PhotoSetCall(address, photoBytes.copyOf())
        return photoSetResult
    }

    // -- Category mutes -----------------------------------------------
    // Same shape as the send surface: the flow is the live settings
    // feed (a SharedFlow, like the conversations flow, so a test can
    // re-emit an EQUAL set and prove the engine dedupes it), the
    // one-shot is independently configurable (null = unreadable
    // settings), and a successful apply updates the flow — mirroring
    // the real glue, so an engine test can watch the broadcast a
    // `set_category_muted` triggers.

    /** What [mutedCategories] answers; null simulates unreadable settings. */
    var mutedCategoriesSnapshot: Set<String>? = emptySet()

    override fun observeMutedCategories(): Flow<Set<String>> = mutedCategoriesFlow

    override suspend fun mutedCategories(): Set<String>? = mutedCategoriesSnapshot

    val categoryMuteSets = mutableListOf<CategoryMuteCall>()
    var categoryMuteResult: ActionResult = ActionResult(ok = true)

    override suspend fun setCategoryMuted(category: String, muted: Boolean): ActionResult {
        categoryMuteSets += CategoryMuteCall(category, muted)
        if (categoryMuteResult.ok) {
            val current = mutedCategoriesFlow.replayCache.firstOrNull().orEmpty()
            mutedCategoriesFlow.tryEmit(if (muted) current + category else current - category)
        }
        return categoryMuteResult
    }

    // -- Round 67 item 14: custom category sync --------------------
    // Same shape as the category-mute surface: the flow is the live
    // feed (a SharedFlow, so a test can re-emit an EQUAL state and
    // prove the engine dedupes it), the one-shot is the same state
    // (never null — an empty state is a real state, so the engine
    // always sends the frame after the snapshot), and a successful
    // `set_conversation_categories` apply updates the state —
    // mirroring the real glue, so an engine test can watch the
    // `custom_categories` broadcast a write-back triggers.

    /** Live custom-category state; the engine collects this. */
    val customCategoriesFlow =
        MutableSharedFlow<SyncProtocol.CustomCategories>(replay = 1)

    /** What [customCategories] answers. */
    var customCategoriesSnapshot: SyncProtocol.CustomCategories =
        SyncProtocol.CustomCategories(emptyList(), emptyList())

    init {
        customCategoriesFlow.tryEmit(customCategoriesSnapshot)
    }

    override fun observeCustomCategories(): Flow<SyncProtocol.CustomCategories> =
        customCategoriesFlow

    override suspend fun customCategories(): SyncProtocol.CustomCategories =
        customCategoriesSnapshot

    /** The `custom_filters` snapshot the fake answers / broadcasts. */
    var customFiltersSnapshot: SyncProtocol.CustomFilters =
        SyncProtocol.CustomFilters(emptyList())
    val customFiltersFlow =
        MutableSharedFlow<SyncProtocol.CustomFilters>(replay = 1).apply {
            tryEmit(customFiltersSnapshot)
        }

    /** Recorded `setCustomFilters` calls; the result to answer. */
    val setCustomFiltersCalls = mutableListOf<List<SyncProtocol.CustomFilterWire>>()
    var setCustomFiltersResult: ActionResult = ActionResult(ok = true)

    override suspend fun customFilters(): SyncProtocol.CustomFilters =
        customFiltersSnapshot

    override fun observeCustomFilters(): Flow<SyncProtocol.CustomFilters> =
        customFiltersFlow

    override suspend fun setCustomFilters(
        rules: List<SyncProtocol.CustomFilterWire>,
    ): ActionResult {
        setCustomFiltersCalls += rules
        if (setCustomFiltersResult.ok) {
            customFiltersSnapshot = SyncProtocol.CustomFilters(rules)
            customFiltersFlow.tryEmit(customFiltersSnapshot)
        }
        return setCustomFiltersResult
    }

    val conversationCategorySets = mutableListOf<ConversationCategorySetCall>()
    var conversationCategoryResult: ActionResult = ActionResult(ok = true)

    override suspend fun setConversationCategories(
        conversationId: Long,
        categories: List<String>,
    ): ActionResult {
        actionError?.let { throw it }
        conversationCategorySets += ConversationCategorySetCall(conversationId, categories)
        if (conversationCategoryResult.ok) {
            val assignments = customCategoriesSnapshot.assignments
                .filter { it.conversationId != conversationId.toString() } +
                if (categories.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        SyncProtocol.SyncedCategoryAssignment(
                            conversationId = conversationId.toString(),
                            categories = categories,
                        ),
                    )
                }
            customCategoriesSnapshot = customCategoriesSnapshot.copy(assignments = assignments)
            customCategoriesFlow.tryEmit(customCategoriesSnapshot)
        }
        return conversationCategoryResult
    }

    // -- Round 57: maps provider sync --------------------------------
    // Same shape as the category-mute surface: the flow is the live
    // settings feed (a SharedFlow, so a test can re-emit an EQUAL
    // state and prove the engine dedupes it), the one-shot is
    // independently configurable (null = unreadable settings), and
    // a successful apply updates the flow — mirroring the real glue,
    // including its last-write-wins rule, so an engine test can
    // watch the broadcast a `set_maps_provider` triggers.

    /** What [mapsProvider] answers; null simulates unreadable settings. */
    var mapsProviderSnapshot: MapsProviderState? = MapsProviderState(provider = "system", updatedAt = 0L)

    override fun observeMapsProvider(): Flow<MapsProviderState> = mapsProviderFlow

    override suspend fun mapsProvider(): MapsProviderState? = mapsProviderSnapshot

    val mapsProviderSets = mutableListOf<MapsProviderSetCall>()
    var mapsProviderResult: ActionResult = ActionResult(ok = true)

    override suspend fun setMapsProvider(provider: String, updatedAt: Long): ActionResult {
        mapsProviderSets += MapsProviderSetCall(provider, updatedAt)
        if (mapsProviderResult.ok) {
            val current = mapsProviderFlow.replayCache.firstOrNull()
                ?: MapsProviderState(provider = "system", updatedAt = 0L)
            if (updatedAt > current.updatedAt) {
                mapsProviderFlow.tryEmit(MapsProviderState(provider, updatedAt))
            }
        }
        return mapsProviderResult
    }

    /** Adds [message] to its conversation's store and advances the max id. */
    fun store(message: SyncedMessage) {
        val list = messagesByConversation.getOrPut(message.conversationId.toLong()) { mutableListOf() }
        list += message
        maxId = maxOf(maxId, message.id.toLong())
    }
}

/** One recorded `sendMessage` call on the fake. */
internal data class SendCall(
    val clientMessageId: String,
    val conversationId: Long,
    val body: String,
    val replyToMessageId: Long?,
    val attachments: List<SendAttachmentInput>? = null,
)

/** One recorded `scheduleMessage` call on the fake. */
internal data class ScheduleCall(
    val clientMessageId: String,
    val conversationId: Long,
    val body: String,
    val sendAt: Long,
    val recurrence: SyncProtocol.RecurrenceWire? = null,
)

/** One recorded `createConversation` call on the fake. */
internal data class CreateCall(
    val addresses: List<String>,
    val customName: String?,
)

/**
 * One recorded `setContactPhoto` call on the fake. The bytes are a
 * copy (the caller keeps its own array); compare them with Truth's
 * byte-array subject, which compares by content.
 */
internal data class PhotoSetCall(
    val address: String,
    val photoBytes: ByteArray,
)

/**
 * One recorded `setChatBackground` call on the fake. The bytes are
 * a copy (the caller keeps its own array); compare them with
 * Truth's byte-array subject, which compares by content.
 */
internal data class BackgroundSetCall(
    val conversationId: Long,
    val imageBytes: ByteArray?,
    val colorArgb: Int?,
    val brightness: Float?,
)

/** One recorded `beginUpload` call on the fake. */
internal data class UploadStartCall(
    val clientMessageId: String,
    val index: Int,
    val mimeType: String,
    val fileName: String?,
    val sizeBytes: Long,
    val sha256: String,
    /** Round 36 phase 2 — the upload `kind` (`"note"` for a note attachment, else null). */
    val kind: String? = null,
)

/** One recorded `appendUploadChunk` call on the fake. */
internal data class UploadChunkCall(
    val clientMessageId: String,
    val index: Int,
    val offset: Long,
    val bytes: ByteArray,
    val final: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UploadChunkCall) return false
        return clientMessageId == other.clientMessageId &&
            index == other.index &&
            offset == other.offset &&
            bytes.contentEquals(other.bytes) &&
            final == other.final
    }

    override fun hashCode(): Int {
        var result = clientMessageId.hashCode()
        result = 31 * result + index
        result = 31 * result + offset.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + final.hashCode()
        return result
    }
}

/** One recorded `setConversationCategories` call on the fake. */
internal data class ConversationCategorySetCall(
    val conversationId: Long,
    val categories: List<String>,
)

/** One recorded `setCategoryMuted` call on the fake. */
internal data class CategoryMuteCall(
    val category: String,
    val muted: Boolean,
)

/** One recorded `setMapsProvider` call on the fake. */
internal data class MapsProviderSetCall(
    val provider: String,
    val updatedAt: Long,
)

/** One recorded action call on the fake. */
internal data class ActionCall(
    val action: String,
    val conversationId: Long? = null,
    val messageId: Long? = null,
    val value: Boolean? = null,
    val emoji: String? = null,
    val color: String? = null,
    /** Round 71 item 14 — the gradient preset id on a `set_chat_color` call, when one was sent. */
    val gradient: String? = null,
    /** Disappearing messages — the picked timer on a `set_disappearing_timer` call. */
    val timerMs: Long? = null,
)

/** A minimal conversation for tests; override what the test cares about. */
internal fun sampleConversation(
    id: Long,
    lastMessageAt: Long = 1_700_000_000_000L,
    lastMessagePreview: String? = "hello",
    unread: Int = 0,
    messageCount: Int = 0,
    title: String = "Marie",
    inVault: Boolean = false,
): SyncedConversation = SyncedConversation(
    id = id.toString(),
    threadId = null,
    addresses = listOf("+15551234567"),
    displayName = title,
    customName = null,
    title = title,
    lastMessageAt = lastMessageAt,
    lastMessagePreview = lastMessagePreview,
    unread = unread,
    pinned = false,
    archived = false,
    muted = false,
    blocked = false,
    messageCount = messageCount,
    pinnedMessageId = null,
    pinnedMessageAt = null,
    inVault = inVault,
)

/** A minimal message for tests. */
internal fun sampleMessage(
    id: Long,
    conversationId: Long,
    body: String = "msg $id",
    date: Long = 1_700_000_000_000L + id,
    status: String = "received",
    clientMessageId: String? = null,
): SyncedMessage = SyncedMessage(
    id = id.toString(),
    conversationId = conversationId.toString(),
    address = "+15551234567",
    body = body,
    type = "sms",
    direction = "incoming",
    date = date,
    dateSent = null,
    read = false,
    starred = false,
    status = status,
    errorCode = null,
    replyToMessageId = null,
    reaction = null,
    attachments = emptyList(),
    clientMessageId = clientMessageId,
)

/** A minimal contact for tests; override what the test cares about. */
internal fun sampleContact(
    id: Long,
    displayName: String = "Marie",
    phones: List<String> = listOf("+15551234567"),
    hasPhoto: Boolean = false,
    photoUpdatedAt: Long? = null,
): SyncedContact = SyncedContact(
    displayName = displayName,
    phones = phones,
    hasPhoto = hasPhoto,
    photoUpdatedAt = photoUpdatedAt,
    contactId = id,
)
