/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Shared fake for the SyncEngine E2E tests: a controllable [E2eSyncSource]
 * mirroring [FakeSyncMessageSource], plus the peer/notice factories and the
 * [runEngineWithE2e] harness. Split out of [SyncEngineE2eTest] by the round 73
 * CI fix so no single test class trips Detekt's LargeClass.
 */

/** A controllable [E2eSyncSource] for engine tests, mirroring [FakeSyncMessageSource]. */
internal class FakeE2eSyncSource : E2eSyncSource {
    val peersFlow = MutableSharedFlow<List<SyncedE2ePeer>>(replay = 1)
    val noticesFlow = MutableSharedFlow<List<SyncedE2eNotice>>(replay = 1)

    /** What [safetyNumbers] answers. */
    var peersSnapshot: List<SyncedE2ePeer> = emptyList()

    /** What [notices] answers. */
    var noticesSnapshot: List<SyncedE2eNotice> = emptyList()

    /** When set, [safetyNumbers] throws this instead of answering. */
    var safetyNumbersError: Throwable? = null

    /** When set, [notices] throws this instead of answering. */
    var noticesError: Throwable? = null

    init {
        peersFlow.tryEmit(emptyList())
        noticesFlow.tryEmit(emptyList())
    }

    override suspend fun safetyNumbers(): List<SyncedE2ePeer> {
        safetyNumbersError?.let { throw it }
        return peersSnapshot
    }

    override fun observeSafetyNumbers(): Flow<List<SyncedE2ePeer>> = peersFlow

    override suspend fun notices(): List<SyncedE2eNotice> {
        noticesError?.let { throw it }
        return noticesSnapshot
    }

    override fun observeNotices(): Flow<List<SyncedE2eNotice>> = noticesFlow

    // Round 71 — the presence snapshot: the engine sends it
    // after every sync, next to the E2E sets.
    /** What [presenceSnapshot] answers. */
    var presenceEntries: List<SyncedPresenceEntry> = emptyList()

    /** When set, [presenceSnapshot] throws this instead of answering. */
    var presenceSnapshotError: Throwable? = null

    override suspend fun presenceSnapshot(): List<SyncedPresenceEntry> {
        presenceSnapshotError?.let { throw it }
        return presenceEntries
    }

    val verifiedSets = mutableListOf<Pair<String, Boolean>>()
    var verifiedResult: ActionResult = ActionResult(ok = true)

    override suspend fun setVerified(address: String, verified: Boolean): ActionResult {
        verifiedSets += address to verified
        if (verifiedResult.ok) {
            val current = peersFlow.replayCache.firstOrNull().orEmpty()
            val updated = current.map {
                if (it.address == address) it.copy(verified = verified) else it
            }
            // A verified-set for an unknown peer creates the
            // row (like the real glue) — the flow gains a peer.
            val next = if (current.any { it.address == address }) {
                updated
            } else {
                updated + SyncedE2ePeer(address, "unknown", null, verified)
            }
            peersFlow.tryEmit(next)
        }
        return verifiedResult
    }

    val probeRetries = mutableListOf<Pair<String, String?>>()
    var probeResult: ActionResult = ActionResult(ok = true)

    override suspend fun retryProbe(address: String, method: String?): ActionResult {
        probeRetries += address to method
        return probeResult
    }

    // Round 69 — the desktop's read receipt: the engine
    // forwards `send_read_receipt` here, and answers nothing.
    val readReceipts = mutableListOf<Pair<Long, Long>>()
    var readReceiptResult: Boolean = true

    override suspend fun sendReadReceipt(conversationId: Long, readUpToMs: Long): Boolean {
        readReceipts += conversationId to readUpToMs
        return readReceiptResult
    }

    // Round 73 — a linked device's group read receipt: the
    // engine forwards `send_group_read_receipt` here, and
    // answers nothing.
    val groupReadReceipts = mutableListOf<Pair<Long, Long>>()
    var groupReadReceiptResult: Boolean = true

    override suspend fun sendGroupReadReceipt(conversationId: Long, readUpToMs: Long): Boolean {
        groupReadReceipts += conversationId to readUpToMs
        return groupReadReceiptResult
    }

    // Round 70 — the desktop's typing state: the engine
    // forwards `send_typing` here, and answers nothing.
    val typings = mutableListOf<Pair<Long, Boolean>>()
    var typingResult: Boolean = true

    override suspend fun sendTyping(conversationId: Long, typing: Boolean): Boolean {
        typings += conversationId to typing
        return typingResult
    }

    // Round 71 — a linked device's group rename: the engine
    // forwards `rename_conversation` here, and answers nothing.
    val renames = mutableListOf<Pair<Long, String?>>()
    var renameResult: Boolean = true

    override suspend fun renameGroup(conversationId: Long, name: String?): Boolean {
        renames += conversationId to name
        return renameResult
    }

    // Round 72 — the tablet's viewing state: the engine
    // forwards `send_presence` here, and answers nothing.
    val presences = mutableListOf<Pair<Long, Boolean>>()
    var presenceResult: Boolean = true

    override suspend fun sendPresence(conversationId: Long, viewing: Boolean): Boolean {
        presences += conversationId to viewing
        return presenceResult
    }

    // Round 73 — the Encryption settings: the engine sends
    // them after every sync, pushes them live on change, and
    // applies `set_encryption_setting` through here.
    val encryptionSettingsFlow =
        MutableSharedFlow<SyncProtocol.EncryptionSettings>(replay = 1)

    /** What [encryptionSettings] answers (null = unreadable, the frame is skipped). */
    var encryptionSettingsSnapshot: SyncProtocol.EncryptionSettings? =
        SyncProtocol.EncryptionSettings(
            autoDiscover = false,
            typingIndicators = true,
            presenceIndicators = true,
            readReceipts = true,
        )

    init {
        encryptionSettingsFlow.tryEmit(
            SyncProtocol.EncryptionSettings(
                autoDiscover = false,
                typingIndicators = true,
                presenceIndicators = true,
                readReceipts = true,
            ),
        )
    }

    override suspend fun encryptionSettings(): SyncProtocol.EncryptionSettings? =
        encryptionSettingsSnapshot

    override fun observeEncryptionSettings(): Flow<SyncProtocol.EncryptionSettings> =
        encryptionSettingsFlow

    val encryptionSettingSets = mutableListOf<Pair<String, Boolean>>()
    var encryptionSettingResult: ActionResult = ActionResult(ok = true)

    override suspend fun setEncryptionSetting(setting: String, value: Boolean): ActionResult {
        encryptionSettingSets += setting to value
        if (encryptionSettingResult.ok) {
            val current = encryptionSettingsSnapshot ?: SyncProtocol.EncryptionSettings(
                autoDiscover = false,
                typingIndicators = true,
                presenceIndicators = true,
                readReceipts = true,
            )
            encryptionSettingsFlow.tryEmit(
                when (setting) {
                    "auto_discover_relay_contacts" -> current.copy(autoDiscover = value)
                    "typing_indicators" -> current.copy(typingIndicators = value)
                    "presence_indicators" -> current.copy(presenceIndicators = value)
                    "read_receipts" -> current.copy(readReceipts = value)
                    else -> current
                },
            )
        }
        return encryptionSettingResult
    }

    // Messaging diagnostics — the hub counts: the engine
    // sends them after every sync and applies the reset
    // write-backs through here.
    var messagingDiagnosticsSnapshot: SyncProtocol.MessagingDiagnostics? = null
    val diagnosticsResetDays = mutableListOf<Int>()
    var diagnosticsResets = 0

    override suspend fun messagingDiagnostics():
        SyncProtocol.MessagingDiagnostics? = messagingDiagnosticsSnapshot

    override suspend fun setDiagnosticsResetDay(
        resetDay: Int,
    ): SyncProtocol.MessagingDiagnostics? {
        diagnosticsResetDays += resetDay
        messagingDiagnosticsSnapshot =
            messagingDiagnosticsSnapshot?.copy(resetDay = resetDay)
        return messagingDiagnosticsSnapshot
    }

    override suspend fun resetMessagingDiagnostics():
        SyncProtocol.MessagingDiagnostics? {
        diagnosticsResets += 1
        messagingDiagnosticsSnapshot = messagingDiagnosticsSnapshot?.copy(
            userMessageSegments = 0,
            internalSegments = 0,
            mediaKeySegments = 0,
            mmsDispatched = 0,
            encryptedMessagesSent = 0,
        )
        return messagingDiagnosticsSnapshot
    }

    // Display-settings sync — the display settings: the engine
    // sends them after every sync, pushes them live on change,
    // and applies `set_display_setting` through here.
    val displaySettingsFlow =
        MutableSharedFlow<SyncProtocol.DisplaySettings>(replay = 1)

    /** What [displaySettings] answers (null = unreadable, the frame is skipped). */
    var displaySettingsSnapshot: SyncProtocol.DisplaySettings? =
        SyncProtocol.DisplaySettings(
            showAvatars = true,
            showCategories = true,
            previewLines = 2,
        )

    init {
        displaySettingsFlow.tryEmit(
            SyncProtocol.DisplaySettings(
                showAvatars = true,
                showCategories = true,
                previewLines = 2,
            ),
        )
    }

    override suspend fun displaySettings(): SyncProtocol.DisplaySettings? =
        displaySettingsSnapshot

    override fun observeDisplaySettings(): Flow<SyncProtocol.DisplaySettings> =
        displaySettingsFlow

    val displaySettingSets = mutableListOf<Pair<String, JsonElement>>()
    var displaySettingResult: ActionResult = ActionResult(ok = true)

    override suspend fun setDisplaySetting(setting: String, value: JsonElement): ActionResult {
        displaySettingSets += setting to value
        if (displaySettingResult.ok) {
            val current = displaySettingsSnapshot ?: SyncProtocol.DisplaySettings(
                showAvatars = true,
                showCategories = true,
                previewLines = 2,
            )
            displaySettingsFlow.tryEmit(
                when (setting) {
                    "show_avatars" -> current.copy(
                        showAvatars = (value as? JsonPrimitive)?.booleanOrNull
                            ?: current.showAvatars,
                    )
                    "show_categories" -> current.copy(
                        showCategories = (value as? JsonPrimitive)?.booleanOrNull
                            ?: current.showCategories,
                    )
                    "preview_lines" -> current.copy(
                        previewLines = (value as? JsonPrimitive)?.intOrNull
                            ?: current.previewLines,
                    )
                    else -> current
                },
            )
        }
        return displaySettingResult
    }

    // Vault-PIN sync — the vault PIN gate state: the engine
    // sends it after every sync and pushes it live on change.
    // No write-back.
    val vaultPinFlow =
        MutableSharedFlow<SyncProtocol.VaultPin>(replay = 1)

    /** What [vaultPin] answers (null = unreadable, the frame is skipped). */
    var vaultPinSnapshot: SyncProtocol.VaultPin? =
        SyncProtocol.VaultPin(enabled = false, verifier = null)

    init {
        vaultPinFlow.tryEmit(
            SyncProtocol.VaultPin(enabled = false, verifier = null),
        )
    }

    override suspend fun vaultPin(): SyncProtocol.VaultPin? =
        vaultPinSnapshot

    override fun observeVaultPin(): Flow<SyncProtocol.VaultPin> =
        vaultPinFlow

    // Round 74 — profile sync: the own profile, the peer
    // profiles, and the set_profile write-back. The engine
    // sends own_profile + peer_profiles after every sync,
    // pushes them live on change, and applies set_profile
    // through here.
    val ownProfileFlow =
        MutableSharedFlow<SyncProtocol.OwnProfile>(replay = 1)

    /** What [ownProfile] answers (null = unreadable, the frame is skipped). */
    var ownProfileSnapshot: SyncProtocol.OwnProfile? =
        SyncProtocol.OwnProfile(
            displayName = null,
            phoneNumber = null,
            avatarBase64 = null,
            avatarHashHex = null,
            updatedAtMs = 0L,
        )

    init {
        ownProfileFlow.tryEmit(
            SyncProtocol.OwnProfile(
                displayName = null,
                phoneNumber = null,
                avatarBase64 = null,
                avatarHashHex = null,
                updatedAtMs = 0L,
            ),
        )
    }

    override suspend fun ownProfile(): SyncProtocol.OwnProfile? =
        ownProfileSnapshot

    override fun observeOwnProfile(): Flow<SyncProtocol.OwnProfile> =
        ownProfileFlow

    val peerProfilesFlow =
        MutableSharedFlow<SyncProtocol.PeerProfiles>(replay = 1)

    /** What [peerProfiles] answers. */
    var peerProfilesSnapshot: SyncProtocol.PeerProfiles =
        SyncProtocol.PeerProfiles(emptyList())

    init {
        peerProfilesFlow.tryEmit(SyncProtocol.PeerProfiles(emptyList()))
    }

    override suspend fun peerProfiles(): SyncProtocol.PeerProfiles =
        peerProfilesSnapshot

    override fun observePeerProfiles(): Flow<SyncProtocol.PeerProfiles> =
        peerProfilesFlow

    val profileSets = mutableListOf<SyncProtocol.SetProfile>()
    var profileResult: ActionResult = ActionResult(ok = true)

    override suspend fun setProfile(value: SyncProtocol.SetProfile): ActionResult {
        profileSets += value
        return profileResult
    }

    // Round 48 — media-key arrivals: the engine re-pushes
    // the owning conversation when a key lands.
    val mediaKeyArrivals = MutableSharedFlow<String>(replay = 1)

    /** What [conversationForMediaKey] answers per file id (null = no part yet). */
    val mediaKeyConversations = mutableMapOf<String, Long?>()

    override fun observeMediaKeyArrivals(): Flow<String> = mediaKeyArrivals

    override suspend fun conversationForMediaKey(fileId: String): Long? =
        mediaKeyConversations[fileId]
}

internal const val ALICE = "+33612345678"
internal const val NUMBER = "12345 67890 12345 67890 12345 67890 " +
    "12345 67890 12345 67890 12345 67890"

internal fun peer(
    address: String = ALICE,
    state: String = "encrypted",
    safetyNumber: String? = NUMBER,
    verified: Boolean = false,
) = SyncedE2ePeer(address, state, safetyNumber, verified)

internal fun notice(
    id: String = "12",
    conversationId: String = "123",
    kind: String = "activated",
    date: Long = 1_793_000_000_000L,
) = SyncedE2eNotice(id, conversationId, kind, date)

internal suspend fun TestScope.runEngineWithE2e(
    source: FakeSyncMessageSource,
    e2e: E2eSyncSource?,
    block: suspend TestScope.(SyncEngine, MutableList<String>) -> Unit,
) {
    val sent = mutableListOf<String>()
    val engine = SyncEngine(
        source,
        this,
        send = { sent += it },
        wakelock = NoOpSyncWakelock,
        e2eSource = e2e,
    )
    try {
        block(engine, sent)
    } finally {
        engine.stop()
        advanceUntilIdle()
    }
}
