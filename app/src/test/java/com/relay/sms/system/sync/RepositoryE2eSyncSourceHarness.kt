/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.relay.sms.data.local.datastore.LastViewedStore
import com.relay.sms.data.local.datastore.PresenceLastSeenStore
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import com.relay.sms.domain.settings.SendingSettings
import com.relay.sms.domain.usecase.ToggleConversationStateUseCase
import com.relay.sms.e2e.E2eAccountManager
import com.relay.sms.e2e.E2eGroupStateProvider
import com.relay.sms.e2e.E2eMediaKeyStore
import com.relay.sms.e2e.E2eNoticeStore
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eProbeManager
import com.relay.sms.e2e.GroupEncryptionState
import com.relay.sms.e2e.IdentityKeys
import com.relay.sms.e2e.PresenceSender
import com.relay.sms.e2e.ReadReceiptSender
import com.relay.sms.e2e.TypingIndicatorSender
import com.relay.sms.profile.ProfileSyncDeps
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import java.util.Base64

/**
 * Round 70 — shared harness for the RepositoryE2eSyncSource tests.
 * Extracted when the test class passed Detekt's LargeClass limit:
 * the strict-MockK collaborators, the fixed identity vectors and
 * the send-path helpers live here so both test classes share them.
 */
internal const val ALICE = "+33612345678"
internal const val BOB = "+33687654321"
internal const val NOW = 1_800_000_000_000L
internal const val CONVERSATION_ID = 11L

internal class RepositoryE2eSyncSourceHarness(
    // Round 72 — the group half of `presence_snapshot`: the
    // presence manager's in-memory per-member map. Null by
    // default (the existing tests send 1:1-only snapshots).
    private val presenceManager: com.relay.sms.e2e.PresenceManager? = null,
    // Vault-PIN sync — the vault verifier store. Null by
    // default (the existing tests skip the `vault_pin` frame).
    private val securityStore: com.relay.sms.data.local.datastore.SecurityStore? = null,
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore? = null,
) {
    val peers = mockk<E2ePeerRepository>()
    val accounts = mockk<E2eAccountManager>()
    val notices = mockk<E2eNoticeStore>()
    val probes = mockk<E2eProbeManager>()
    val conversations = mockk<ConversationDao>()
    val phoneIdentity = mockk<PhoneIdentity>()

    // Round 48 — the media-key arrival signal + the part
    // lookup for the pending → decryptable push.
    val mediaKeys = mockk<E2eMediaKeyStore>()
    val attachmentDao = mockk<AttachmentDao>()
    val messageDao = mockk<MessageDao>()

    // Round 69 — the read-receipt gate + send for
    // `send_read_receipt`.
    val settings = mockk<AppSettingsSource>()
    val receipts = mockk<ReadReceiptSender>()

    // Round 70 — the typing gate + send for `send_typing`.
    val typing = mockk<TypingIndicatorSender>()
    val groupStates = mockk<E2eGroupStateProvider>()

    // Round 72 — the presence gate + send for `send_presence`.
    val presence = mockk<PresenceSender>()

    init {
        // Carrier-safe recovery: sendTyping/sendPresence resume
        // signals after an explicit override before sending.
        every { typing.allowSignalsAfterExplicitOverride() } just Runs
        every { presence.allowSignalsAfterExplicitOverride() } just Runs
    }

    // Round 71 — the persisted last-seen timestamps for
    // `presence_snapshot`.
    val lastSeen = mockk<PresenceLastSeenStore>()

    // Round 73 — the "last viewed this thread" timestamps for
    // `send_presence`: a relaxed mock (the send tests assert
    // the data SMS, not the record).
    val lastViewed = mockk<LastViewedStore>(relaxed = true)

    // Round 71 — the group rename for `rename_conversation`.
    val toggleConvState = mockk<ToggleConversationStateUseCase>()

    val source = RepositoryE2eSyncSource(
        peerRepository = peers,
        accountManager = accounts,
        noticeStore = notices,
        probeManager = probes,
        conversationDao = conversations,
        phoneIdentity = phoneIdentity,
        mediaKeys = mediaKeys,
        attachmentDao = attachmentDao,
        messageDao = messageDao,
        settings = settings,
        readReceiptSender = receipts,
        typingSender = typing,
        groupStateProvider = groupStates,
        presenceSender = presence,
        lastSeenStore = lastSeen,
        lastViewedStore = lastViewed,
        presenceManager = presenceManager,
        toggleConvState = toggleConvState,
        // Round 74 — profile sync: no repository / store /
        // sender in this harness (the profile tests build
        // their own fakes) — the source reads "no profile".
        profileDeps = ProfileSyncDeps(
            ownProfileRepository = null,
            peerProfileStore = null,
            profileSender = null,
        ),
        securityStore = securityStore,
        carrierBlockStore = carrierBlockStore,
        blockedRepo = null,
        diagnosticsCounter = null,
    )
}

/** Our identity keys, fixed vectors — the other half of every derivation. */
internal fun ourKeys() = IdentityKeys(
    curve25519 = ByteArray(32) { it.toByte() },
    ed25519 = ByteArray(32) { (it + 64).toByte() },
)

internal fun peer(
    address: String = ALICE,
    state: E2ePeerState = E2ePeerState.ENCRYPTED,
    curveKey: String? = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 32).toByte() }),
    edKey: String? = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 96).toByte() }),
    verified: Boolean = false,
    updatedAt: Long = NOW,
) = E2ePeerEntity(
    address = address,
    state = state,
    theirCurveKey = curveKey,
    theirEdKey = edKey,
    verified = verified,
    updatedAt = updatedAt,
)

internal fun conversation(id: Long, addressesCsv: String): ConversationEntity {
    val conv = mockk<ConversationEntity>()
    every { conv.id } returns id
    every { conv.addressesCsv } returns addressesCsv
    // Hub signal gate (2026-12-16): linked-device presence /
    // typing / read-receipt frames check Vault / left / blocked
    // before forwarding — the default fixture is an open thread.
    every { conv.inVault } returns false
    every { conv.groupLeftAt } returns null
    every { conv.groupBlockedAt } returns null
    return conv
}

internal fun settingsWith(readReceipts: Boolean, defaultSubId: Int? = null): AppSettings =
    AppSettings(
        encryption = EncryptionSettings(readReceipts = readReceipts),
        sending = SendingSettings(defaultSubId = defaultSubId),
    )

internal fun oneToOneEncrypted(harness: RepositoryE2eSyncSourceHarness, state: E2ePeerState = E2ePeerState.ENCRYPTED) {
    coEvery { harness.conversations.findById(CONVERSATION_ID) } returns
        conversation(CONVERSATION_ID, ALICE)
    coEvery { harness.peers.state(ALICE) } returns state
}

internal fun settingsWithTyping(
    typingIndicators: Boolean,
    defaultSubId: Int? = null,
): AppSettings =
    AppSettings(
        encryption = EncryptionSettings(typingIndicators = typingIndicators),
        sending = SendingSettings(defaultSubId = defaultSubId),
    )

internal fun settingsWithPresence(
    presenceIndicators: Boolean,
    defaultSubId: Int? = null,
): AppSettings =
    AppSettings(
        encryption = EncryptionSettings(presenceIndicators = presenceIndicators),
        sending = SendingSettings(defaultSubId = defaultSubId),
    )

internal fun groupEncrypted(harness: RepositoryE2eSyncSourceHarness) {
    coEvery { harness.conversations.findById(CONVERSATION_ID) } returns
        conversation(CONVERSATION_ID, "$ALICE,$BOB")
    coEvery { harness.groupStates.groupState(listOf(ALICE, BOB)) } returns
        GroupEncryptionState.Encrypted
}
