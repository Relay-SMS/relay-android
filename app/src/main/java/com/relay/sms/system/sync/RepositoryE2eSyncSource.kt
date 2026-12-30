/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.sync

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.LastViewedStore
import com.relay.sms.data.local.datastore.PresenceLastSeenStore
import com.relay.sms.data.local.datastore.SecurityStore
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.entity.E2eNoticeEntity
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.mms.RelayMediaFilename
import com.relay.sms.data.sms.PhoneIdentity
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.ConversationSettings
import com.relay.sms.domain.settings.EncryptionSettings
import com.relay.sms.domain.usecase.ToggleConversationStateUseCase
import com.relay.sms.e2e.E2eAccountManager
import com.relay.sms.e2e.E2eGroupStateProvider
import com.relay.sms.e2e.E2eMediaKeyStore
import com.relay.sms.e2e.E2eNoticeStore
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eProbeManager
import com.relay.sms.e2e.E2eSafetyNumber
import com.relay.sms.e2e.GroupEncryptionState
import com.relay.sms.e2e.HandshakeChannel
import com.relay.sms.e2e.IdentityKeys
import com.relay.sms.e2e.PresenceSender
import com.relay.sms.e2e.PresenceSignal
import com.relay.sms.e2e.ProbeGate
import com.relay.sms.e2e.ProbeResult
import com.relay.sms.e2e.ReadReceiptSender
import com.relay.sms.e2e.TypingIndicatorSender
import com.relay.sms.sync.ActionResult
import com.relay.sms.sync.E2eSyncSource
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.SyncedE2eNotice
import com.relay.sms.sync.SyncedE2ePeer
import com.relay.sms.sync.SyncedPresenceEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 42 — the [E2eSyncSource] backed by the real E2E store:
 * [E2ePeerRepository] for the peer rows (state + keys + verified
 * flag), [E2eAccountManager] for OUR identity keys (the other half
 * of the safety number), [E2eNoticeStore] for the in-thread
 * notices, and [E2eProbeManager] for the manual probe retry.
 *
 * One derivation, one string: the safety numbers are derived here
 * with [E2eSafetyNumber.deriveForPeer] — the same function the
 * phone's verification sheet uses — and cross the link as the
 * FORMATTED string. The desktop stores and displays it verbatim,
 * never re-deriving, so the number it shows is byte-identical to
 * the phone's.
 *
 * Sync never creates an identity: our keys are only loaded when at
 * least one peer holds keys AND an account row already exists
 * (see [loadOurKeysIfNeeded]). A user who never uses E2E pays
 * nothing, and a Keystore failure degrades to null numbers — the
 * peers still sync with their state + verified flag — instead of
 * failing the sync.
 */
// The DI constructor: one parameter per injected collaborator.
@Suppress("LongParameterList")
@Singleton
class RepositoryE2eSyncSource @Inject constructor(
    private val peerRepository: E2ePeerRepository,
    private val accountManager: E2eAccountManager,
    private val noticeStore: E2eNoticeStore,
    private val probeManager: E2eProbeManager,
    private val conversationDao: ConversationDao,
    private val phoneIdentity: PhoneIdentity,
    // Round 48 — the media-key arrival signal + the part lookup
    // for the pending → decryptable push (see
    // [observeMediaKeyArrivals] / [conversationForMediaKey]).
    private val mediaKeys: E2eMediaKeyStore,
    private val attachmentDao: AttachmentDao,
    private val messageDao: MessageDao,
    // Round 69 — the read-receipt gate + send for
    // `send_read_receipt`: the phone's own toggle and default
    // subscription ([settings]), and the 0x07 sender
    // ([readReceiptSender] — the same one the thread ViewModel
    // uses for the phone's own receipts).
    private val settings: AppSettingsSource,
    private val readReceiptSender: ReadReceiptSender,
    // Round 70 — the typing gate + send for `send_typing`:
    // the 0x04 / 0x05 sender ([typingSender] — the same one the
    // thread ViewModel uses for the phone's own typing) and the
    // group encryption state ([groupStateProvider] — the same
    // one the thread ViewModel's `canSendTyping` reads).
    private val typingSender: TypingIndicatorSender,
    private val groupStateProvider: E2eGroupStateProvider,
    // Round 72 — the presence gate + send for `send_presence`:
    // the 0x06 sender ([presenceSender] — the same one the
    // thread ViewModel uses for the phone's own viewing).
    private val presenceSender: PresenceSender,
    // Round 73 — the "last viewed this thread" timestamps for
    // `send_presence`: a linked device's viewing is OUR user's
    // viewing too, so the hub records it here — the hub is the
    // one that answers boot requests, and the tablet never does.
    // Required (no default): the round-67 Hilt trap — only ONE
    // parameter of an @Inject constructor may carry a default
    // (see [presenceManager] below) — and the hand-constructed
    // sources in tests pass it explicitly.
    private val lastViewedStore: LastViewedStore,
    // Round 71 — the persisted last-seen timestamps for
    // `presence_snapshot`: the same store the presence manager
    // writes (see [com.relay.sms.e2e.PresenceManager]) — the
    // phone is authoritative, and the store already caps the
    // map at 200 conversations.
    private val lastSeenStore: PresenceLastSeenStore,
    // Round 72 — the group half of `presence_snapshot`: the
    // presence manager's per-member map, merged with its
    // persisted group store (see
    // [com.relay.sms.e2e.PresenceManager.groupLastSeenSnapshot])
    // — the 1:1 store above is keyed by conversation id alone,
    // so it cannot hold a per-member timestamp. Nullable
    // with a null default so the existing hand-constructed
    // sources in tests keep compiling (they pass no manager
    // and send 1:1-only snapshots); Hilt always provides the
    // real manager in production. Only this parameter has a
    // default — the others do not — so no second parameterless
    // @Inject constructor is generated (the round-67 Hilt trap).
    private val presenceManager: com.relay.sms.e2e.PresenceManager? = null,
    // Round 71 — the group rename for
    // `rename_conversation`: the same use case the thread and
    // list ViewModels rename through (normalize + store +
    // broadcast), so a linked device's rename takes the exact
    // path the phone's own rename takes.
    private val toggleConvState: ToggleConversationStateUseCase,
    // Round 74 — the own profile + peer profiles for
    // `own_profile` / `peer_profiles` / `set_profile`: the
    // repository the Settings screen writes, the store the
    // handshake handler fills, and the sender that pushes a
    // changed profile to ENCRYPTED peers — grouped in
    // [com.relay.sms.profile.ProfileSyncDeps] so this
    // constructor stays under Detekt's LongParameterList
    // threshold. Required (no defaults): the hand-constructed
    // sources in tests pass a deps with nulls explicitly (see
    // [RepositoryE2eSyncSourceHarness]); Hilt provides the
    // real ones in production. A null repository / store
    // reads as "no profile" and drops the write-back — the
    // engine skips the frames, like a null E2E source.
    private val profileDeps: com.relay.sms.profile.ProfileSyncDeps,
    // Vault-PIN sync — the store holding the phone's vault
    // verifier (salt / hash / iterations) for `vault_pin`: the
    // same store [com.relay.sms.security.VaultPinManager]
    // writes. Nullable, no default (only [presenceManager]
    // carries one — the round-67 Hilt trap): Hilt provides the
    // real store in production; a hand-constructed source in a
    // test passes null and the frame is skipped, like a null
    // E2E source. The raw PIN is never read here — it is not
    // stored anywhere; only the salted verifier crosses.
    private val securityStore: SecurityStore?,
    // Carrier episode store: turning Carrier-safe off from a
    // linked device clears the hub's automatic-traffic pause,
    // same as the phone's own toggle. Nullable, no default
    // (round-67 Hilt trap); tests pass null explicitly.
    private val carrierBlockStore:
    com.relay.sms.system.carrier.CarrierBlockStore?,
    // Blocked-peer gate for linked-device signals (SMS-cap
    // audit, 2026-12-15): the hub forwards desktop/tablet
    // presence, typing and read receipts, so it must apply
    // the same blocked/Vault/left gate the phone's thread
    // ViewModel applies — otherwise viewing a blocked or
    // Vault thread on desktop heartbeats presence to that
    // peer through the hub. Nullable, no default (round-67
    // Hilt trap); tests pass null explicitly.
    private val blockedRepo: com.relay.sms.domain.repository.BlockedNumberRepository?,
    // Messaging diagnostics — the hub's encrypted-SMS
    // counter for `messaging_diagnostics` and its reset
    // write-backs: the same counter the phone's Diagnostics
    // screen reads. Nullable, no default (round-67 Hilt
    // trap); Hilt provides the real counter in production,
    // tests pass null and the frame is skipped.
    private val diagnosticsCounter:
    com.relay.sms.data.carrier.EncryptedSmsCounter?,
) : E2eSyncSource,
    com.relay.sms.sync.MessagingDiagnosticsSyncSource by
    RepositoryMessagingDiagnostics(diagnosticsCounter) {

    /**
     * True when linked-device signals for [conversation] must
     * not leave the hub: Vault, left/blocked group, or any
     * member address blocked. A blocked-read error fails
     * closed, like [com.relay.sms.e2e.ProfileSender].
     */
    private suspend fun signalsClosed(
        conversation: com.relay.sms.data.local.db.entity.ConversationEntity,
        addresses: List<String>,
    ): Boolean {
        if (conversation.inVault ||
            conversation.groupLeftAt != null ||
            conversation.groupBlockedAt != null
        ) {
            return true
        }
        val repo = blockedRepo ?: return false
        return addresses.any { address ->
            runCatching { repo.isBlocked(address) }.getOrDefault(true)
        }
    }

    override suspend fun safetyNumbers(): List<SyncedE2ePeer> =
        deriveAll(peerRepository.allPeers())

    override fun observeSafetyNumbers(): Flow<List<SyncedE2ePeer>> =
        peerRepository.observeAllPeers().map { peers -> deriveAll(peers) }

    override suspend fun notices(): List<SyncedE2eNotice> =
        withContext(Dispatchers.IO) {
            noticeStore.allNotices().map { it.toSynced() }
        }

    override fun observeNotices(): Flow<List<SyncedE2eNotice>> =
        noticeStore.observeAllNotices().map { list -> list.map { it.toSynced() } }

    /**
     * Round 71 — the `presence_snapshot` source: the persisted
     * last-seen map, most-recently-seen first, ids as decimal
     * strings. The store's throwing [snapshot] read is used
     * (NOT the fail-soft flow): a read failure throws here, so
     * the caller skips the frame instead of sending an empty
     * snapshot that would wrongly clear the receiver's map. A
     * genuinely empty store sends an empty snapshot — the
     * receiver clears its map, a real state. The store already
     * caps the map at 200 conversations, so no second cap is
     * applied here.
     *
     * Round 72 — the group half: the presence manager's
     * per-member map joins the entries, each with its sender
     * ([SyncedPresenceEntry.sender]). The manager merges its
     * persisted group store into that map
     * ([com.relay.sms.e2e.PresenceManager
     * .groupLastSeenSnapshot]), so restored entries ride a
     * snapshot requested before hydration finished, and a
     * group-store read failure throws here too — the caller
     * skips the whole frame, like the 1:1 half. The two halves
     * merge into one most-recent-first list, so the receiver
     * sees one ordering. A null manager (a hand-constructed
     * source in a test) sends the 1:1 half only.
     */
    override suspend fun presenceSnapshot(): List<SyncedPresenceEntry> {
        // In-memory stamps merge over the persisted store (the
        // group half's rule): a stamp whose fail-soft write
        // failed still reaches linked devices. The source's own
        // store stays in the merge — delegating the persisted
        // read to the manager alone would drop it whenever the
        // manager was hand-constructed without a store.
        val oneToOneSnapshot = lastSeenStore.snapshot() +
            (presenceManager?.lastSeenSnapshot() ?: emptyMap())
        val oneToOne = oneToOneSnapshot.entries.map { (conversationId, seenAtMs) ->
            SyncedPresenceEntry(
                conversationId.toString(),
                seenAtMs,
                state = presenceManager?.activeStateFor(conversationId)?.wireName,
            )
        }
        val groups = presenceManager?.groupLastSeenSnapshot()
            ?.entries
            ?.map { (key, seenAtMs) ->
                SyncedPresenceEntry(
                    key.first.toString(),
                    seenAtMs,
                    sender = key.second,
                    state = presenceManager
                        .activeGroupStateFor(key.first, key.second)?.wireName,
                )
            } ?: emptyList()
        return (oneToOne + groups).sortedByDescending { it.lastSeen }
    }

    override fun observeMediaKeyArrivals(): Flow<String> = mediaKeys.keyArrivals

    override suspend fun conversationForMediaKey(fileId: String): Long? =
        withContext(Dispatchers.IO) {
            val attachment = attachmentDao.findByFileName(RelayMediaFilename.fileNameFor(fileId))
                ?: return@withContext null
            messageDao.findById(attachment.messageId)?.conversationId
        }

    override suspend fun setVerified(address: String, verified: Boolean): ActionResult {
        peerRepository.setVerified(address, verified)
        return ActionResult(ok = true)
    }

    override suspend fun retryProbe(address: String, method: String?): ActionResult =
        withContext(Dispatchers.IO) {
            val conversationId = conversationIdForAddress(address)
            if (conversationId == null) {
                ActionResult(
                    ok = false,
                    code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
                    message = "Conversation not found.",
                )
            } else {
                // Desktop encryption-box update — the detailed
                // manual retry (shared with the phone's own
                // buttons): the method picks the transport, and
                // every outcome maps to its own code + the
                // user-facing message the desktop shows verbatim.
                // The recording of failed manual retries
                // (`e2e-manual-retry`) happens inside
                // `retryProbeDetailed`, so the desktop retry is
                // traced like a tap on the phone.
                val channel =
                    if (method == SyncProtocol.RetryE2eProbe.METHOD_ALTERNATE) {
                        HandshakeChannel.TEXT_SMS
                    } else {
                        HandshakeChannel.DATA_SMS
                    }
                probeManager.retryProbeDetailed(conversationId, channel).toActionResult()
            }
        }

    /**
     * Round 69 — `send_read_receipt`: the desktop's read becomes
     * our 0x07 data SMS, through the same sender the thread
     * ViewModel uses for the phone's own receipts. Gated, in
     * this order (the settings read last, like the probe gates):
     * the conversation must exist, be 1:1 (a group receipt rides
     * the group frame, never this one), and its peer must hold a
     * live ENCRYPTED session; the phone's own read-receipts
     * toggle must be on. The receipt leaves on the same
     * subscription the thread's sends use (design §11.1): the
     * default SMS subscription from settings, `null` (system
     * default) when unreadable. `false` on any gate — or when
     * the radio refuses — the caller answers nothing either way
     * (a gated frame is dropped silently).
     */
    override suspend fun sendReadReceipt(conversationId: Long, readUpToMs: Long): Boolean =
        withContext(Dispatchers.IO) {
            val conversation = conversationDao.findById(conversationId)
                ?: return@withContext false
            val addresses = PhoneAddress.list(conversation.addressesCsv).map { it.raw }
            if (addresses.size != 1) return@withContext false
            if (signalsClosed(conversation, addresses)) return@withContext false
            val address = addresses.first()
            if (peerRepository.state(address) != E2ePeerState.ENCRYPTED) {
                return@withContext false
            }
            val current = settings.hydratedOrNull() ?: AppSettings()
            if (!current.encryption.readReceipts || current.sending.carrierSafeMode) return@withContext false
            readReceiptSender.sendReadReceipt(
                address,
                current.sending.defaultSubId,
                readUpToMs,
                e2eMessageId = runCatching {
                    messageDao.newestReadableIncomingUpTo(conversationId, readUpToMs)
                        ?.e2eMessageId
                }.getOrNull(),
            )
        }

    /**
     * Round 73 — `send_group_read_receipt`: the linked device's
     * group read becomes our 0x08 group frame, through the same
     * sender the thread ViewModel uses for the phone's own group
     * receipts. Gated, in this order (the settings read last,
     * like the probe gates and [sendReadReceipt]): the
     * conversation must exist, be a group (a 1:1 receipt rides
     * [sendReadReceipt], never this one), and the group must be
     * [GroupEncryptionState.Encrypted] (every member ENCRYPTED +
     * group-capable — the same bar the thread ViewModel's
     * `canSendReadReceipt` applies); the phone's own
     * read-receipts toggle must be on. The receipt leaves on
     * the same subscription the thread's sends use (design
     * §11.1): the default SMS subscription from settings, `null`
     * (system default) when unreadable. `false` on any gate — or
     * when the radio refuses — the caller answers nothing either
     * way (a gated frame is dropped silently).
     */
    override suspend fun sendGroupReadReceipt(conversationId: Long, readUpToMs: Long): Boolean =
        withContext(Dispatchers.IO) {
            val conversation = conversationDao.findById(conversationId)
                ?: return@withContext false
            val addresses = PhoneAddress.list(conversation.addressesCsv).map { it.raw }
            if (addresses.size < 2) return@withContext false
            if (signalsClosed(conversation, addresses)) return@withContext false
            if (groupStateProvider.groupState(addresses) != GroupEncryptionState.Encrypted) {
                return@withContext false
            }
            val current = settings.hydratedOrNull() ?: AppSettings()
            if (!current.encryption.readReceipts || current.sending.carrierSafeMode) return@withContext false
            readReceiptSender.sendGroupReadReceipt(
                addresses,
                current.sending.defaultSubId,
                readUpToMs,
                e2eMessageId = runCatching {
                    messageDao.newestReadableIncomingUpTo(conversationId, readUpToMs)
                        ?.e2eMessageId
                }.getOrNull(),
            )
        }

    /**
     * Round 70 — `send_typing`: the desktop's typing becomes
     * our 0x04 data SMS (1:1) or 0x05 group frame, through the
     * same sender the thread ViewModel uses for the phone's own
     * typing. Gated, in this order (the settings read last, like
     * the probe gates and [sendReadReceipt]): the conversation
     * must exist; a 1:1 peer must hold a live ENCRYPTED session,
     * a group must be [GroupEncryptionState.Encrypted] (every
     * member ENCRYPTED + group-capable — the same bar the thread
     * ViewModel's `canSendTyping` applies); the phone's own
     * typing-indicators toggle must be on. No debouncing here:
     * the desktop debounces (START once, STOP on stop / send /
     * leave / clear) and every received frame is forwarded as
     * its own packet — the receiver's 10 s expiry is the safety
     * net for a lost STOP, as for the phone's own typing. The
     * packet leaves on the same subscription the thread's sends
     * use (design §11.1): the default SMS subscription from
     * settings, `null` (system default) when unreadable.
     * `false` on any gate — or when the radio refuses — the
     * caller answers nothing either way (a gated frame is
     * dropped silently).
     */
    override suspend fun sendTyping(conversationId: Long, typing: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val conversation = conversationDao.findById(conversationId)
                ?: return@withContext false
            val addresses = PhoneAddress.list(conversation.addressesCsv).map { it.raw }
            if (addresses.isEmpty()) return@withContext false
            if (signalsClosed(conversation, addresses)) return@withContext false
            if (addresses.size == 1) {
                if (peerRepository.state(addresses.first()) != E2ePeerState.ENCRYPTED) {
                    return@withContext false
                }
            } else {
                if (groupStateProvider.groupState(addresses) != GroupEncryptionState.Encrypted) {
                    return@withContext false
                }
            }
            val current = settings.hydratedOrNull() ?: AppSettings()
            if (!current.encryption.typingIndicators || current.sending.carrierSafeMode) return@withContext false
            typingSender.allowSignalsAfterExplicitOverride()
            val subId = current.sending.defaultSubId
            if (addresses.size == 1) {
                typingSender.sendTyping(addresses.first(), subId, typing)
            } else {
                typingSender.sendGroupTyping(addresses, subId, typing)
            }
        }

    /**
     * Round 72 — `send_presence`: the tablet's viewing becomes
     * our 0x06 data SMS, through the same sender the thread
     * ViewModel uses for the phone's own viewing. Gated, in
     * this order (the settings read last, like the probe gates
     * and [sendTyping]): the conversation must exist; a 1:1 peer
     * must hold a live ENCRYPTED session, a group must be
     * [GroupEncryptionState.Encrypted] (every member ENCRYPTED +
     * group-capable — the same bar the thread ViewModel's
     * `canSendPresence` applies). Round 73 — groups ride the
     * 0x0C group frame ([PresenceSender.sendGroupPresence]); the
     * round-72 "1:1 only, no group presence packet exists yet"
     * claim is stale (the packet exists since round 72). The
     * phone's own presence-indicators toggle must be on. No
     * debouncing here: the tablet debounces (VIEWING once,
     * heartbeat every 20 s, STOP on leave) and every received
     * frame is forwarded as its own packet — the receiver's 45 s
     * expiry is the safety net for a lost STOP, as for the
     * phone's own presence. The packet leaves on the same
     * subscription the thread's sends use (design §11.1): the
     * default SMS subscription from settings, `null` (system
     * default) when unreadable. `false` on any gate — or when
     * the radio refuses — the caller answers nothing either way
     * (a gated frame is dropped silently).
     *
     * Linked-origin coalescing (2026-12-16): the send is
     * marked linked, so its VIEWING drops while any VIEWING
     * to the same peer/group-member was accepted inside
     * [com.relay.sms.e2e.PresencePolicy.LINKED_VIEWING_COALESCE_MS]
     * — phone, desktop and tablet viewing together collapse
     * into one heartbeat stream instead of one segment per
     * device per beat. STOPs always forward and clear.
     */
    override suspend fun sendPresence(
        conversationId: Long,
        signal: PresenceSignal,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val viewing = signal.viewing
            val conversation = conversationDao.findById(conversationId)
                ?: return@withContext false
            val addresses = PhoneAddress.list(conversation.addressesCsv).map { it.raw }
            if (addresses.isEmpty()) return@withContext false
            if (signalsClosed(conversation, addresses)) return@withContext false
            if (addresses.size == 1) {
                if (peerRepository.state(addresses.first()) != E2ePeerState.ENCRYPTED) {
                    return@withContext false
                }
            } else {
                if (groupStateProvider.groupState(addresses) != GroupEncryptionState.Encrypted) {
                    return@withContext false
                }
            }
            val current = settings.hydratedOrNull() ?: AppSettings()
            if (!current.encryption.presenceIndicators || current.sending.carrierSafeMode) return@withContext false
            // Read toggle off: presence still forwards, but
            // with no read claim (no auto-read for the peer).
            val effectiveSignal = if (current.encryption.readReceipts) {
                signal
            } else {
                signal.copy(readUpToMs = 0L, e2eMessageId = null)
            }
            presenceSender.allowSignalsAfterExplicitOverride()
            val subId = current.sending.defaultSubId
            // Linked STOPs ride the flap grace (2026-12-18):
            // desktop focus/idle flapping sent STOP at once and
            // the return VIEWING paid again, seconds apart in
            // Kristin's log. Held here, a return inside the
            // grace cancels it (+0); no return, one STOP. The
            // sender also suppresses it while the phone views.
            val sent = if (addresses.size == 1) {
                presenceSender.sendPresence(
                    addresses.first(),
                    subId,
                    effectiveSignal,
                    linkedOrigin = true,
                    stopGrace = !viewing,
                )
            } else if (viewing) {
                presenceSender.sendGroupPresence(
                    addresses,
                    subId,
                    effectiveSignal,
                    linkedOrigin = true,
                )
            } else {
                presenceSender.scheduleLinkedGroupPresenceStop(
                    addresses,
                    subId,
                    effectiveSignal,
                )
            }
            // Round 73 — a linked device's viewing is OUR user's
            // viewing: record it when it went out, so the boot
            // answer can report the real last-viewed time even
            // when the thread was opened on the tablet or the
            // desktop. Best-effort: a failed write only loses
            // the cross-restart copy.
            if (viewing && sent) {
                runCatching {
                    lastViewedStore.record(conversationId, System.currentTimeMillis())
                }
            }
            sent
        }

    /**
     * Round 73 — `encryption_settings`: the phone's Encryption
     * toggles, read from the same settings the mobile Encryption
     * screen writes. Null when unreadable ([settings
     * .hydratedOrNull]): the engine skips the frame instead of
     * sending the defaults, which would wrongly overwrite a
     * linked device's newer state.
     */
    override suspend fun encryptionSettings(): SyncProtocol.EncryptionSettings? =
        settings.hydratedOrNull()?.toSynced()

    /**
     * Round 73 — the live version of [encryptionSettings]: the
     * settings flow mapped to the wire DTO. `distinctUntilChanged`
     * is the collector's job (the flow re-emits on every settings
     * write, encryption-related or not).
     */
    override fun observeEncryptionSettings(): Flow<SyncProtocol.EncryptionSettings> =
        settings.flow.map { it.toSynced() }

    /**
     * Round 73 — `set_encryption_setting`: one Encryption toggle
     * becomes the phone's own setting, through the same DataStore
     * write the mobile Encryption screen uses ([AppSettingsSource
     * .update]). An unknown key answers `ok: false` with code
     * `unknown_setting` and applies nothing — the sender reverts
     * its optimistic toggle. A write failure throws (the
     * engine's `runAction` answers `internal` for it).
     */
    override suspend fun setEncryptionSetting(setting: String, value: Boolean): ActionResult {
        val update: ((AppSettings) -> AppSettings)? = when (setting) {
            SyncProtocol.SetEncryptionSetting.SETTING_AUTO_DISCOVER ->
                { current ->
                    current.copy(
                        encryption = current.encryption.copy(autoDiscoverRelayContacts = value),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_TYPING_INDICATORS ->
                { current ->
                    current.copy(
                        encryption = current.encryption.copy(typingIndicators = value),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_PRESENCE_INDICATORS ->
                { current ->
                    current.copy(
                        encryption = current.encryption.copy(presenceIndicators = value),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_READ_RECEIPTS ->
                { current ->
                    current.copy(
                        encryption = current.encryption.copy(readReceipts = value),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_AVATAR_SMS_FALLBACK ->
                { current ->
                    current.copy(
                        encryption = current.encryption.copy(avatarSmsFallback = value),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_CARRIER_SAFE_MODE ->
                { current ->
                    current.copy(
                        sending = current.sending.copy(carrierSafeMode = value),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_HD_PHOTOS_VIDEOS ->
                { current ->
                    current.copy(
                        sending = current.sending.copy(chunkedHdSending = value),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_DIRECT_EXTRAS ->
                { current ->
                    current.copy(
                        encryption = current.encryption.copy(directExtras = value),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_SMS_FALLBACK_EXTRAS ->
                { current ->
                    current.copy(
                        encryption = current.encryption.copy(
                            smsFallbackExtras = value,
                        ),
                    )
                }
            SyncProtocol.SetEncryptionSetting.SETTING_PLAINTEXT_SYSTEM_STORAGE ->
                { current ->
                    current.copy(
                        encryption = current.encryption.copy(
                            plaintextSystemStorage = value,
                        ),
                    )
                }
            else -> null
        }
        val fn = update ?: return ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_SETTING,
            message = "Unknown encryption setting.",
        )
        settings.update(fn)
        if (setting ==
            SyncProtocol.SetEncryptionSetting.SETTING_CARRIER_SAFE_MODE &&
            !value
        ) {
            // Manual off from a linked device ends the episode
            // on the hub: pause AND banner/pill notices (the
            // notice deletion syncs back to every device).
            carrierBlockStore?.let { store ->
                runCatching {
                    com.relay.sms.system.carrier.CarrierSafeRecovery(
                        settings,
                        store,
                        noticeStore,
                    ).clearEpisode()
                }
            }
        }
        return ActionResult(ok = true)
    }

    /**
     * Display-settings sync — `display_settings`: the phone's
     * Appearance display values, read from the same settings
     * the mobile Appearance screen writes. Null when unreadable
     * ([settings.hydratedOrNull]): the engine skips the frame
     * instead of sending the defaults, which would wrongly
     * overwrite a linked device's newer state.
     */
    override suspend fun displaySettings(): SyncProtocol.DisplaySettings? =
        settings.hydratedOrNull()?.conversations?.toSynced()

    /**
     * Display-settings sync — the live version of
     * [displaySettings]: the settings flow mapped to the wire
     * DTO. `distinctUntilChanged` is the collector's job (the
     * flow re-emits on every settings write, display-related or
     * not).
     */
    override fun observeDisplaySettings(): Flow<SyncProtocol.DisplaySettings> =
        settings.flow.map { it.conversations.toSynced() }

    /**
     * Display-settings sync — `set_display_setting`: one display
     * value becomes the phone's own setting, through the same
     * DataStore write the mobile Appearance screen uses
     * ([AppSettingsSource.update]). An unknown key — or a known
     * key with a value of the wrong shape (unreachable from the
     * wire: the parse already checked it) — answers `ok: false`
     * with code `unknown_setting` and applies nothing — the
     * sender reverts its optimistic change. A write failure
     * throws (the engine's `runAction` answers `internal` for
     * it). `preview_lines` accepts 1 or 2 only.
     */
    override suspend fun setDisplaySetting(setting: String, value: JsonElement): ActionResult {
        val fn = displayUpdate(setting, value) ?: return ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_SETTING,
            message = "Unknown display setting.",
        )
        settings.update(fn)
        return ActionResult(ok = true)
    }

    /**
     * Vault-PIN sync — `vault_pin`: the phone's Vault PIN gate
     * state. Enabled only when BOTH the settings flag is on and
     * a verifier is stored — the same "gate really active" rule
     * [com.relay.sms.security.VaultPinManager] applies (flag ON
     * with no hash is the documented incoherence and gates
     * nothing; a hash with the flag OFF is an orphan and its
     * verifier is NOT sent). Null when the settings are
     * unreadable or there is no store (tests): the engine skips
     * the frame instead of sending "disabled", which would
     * wrongly clear a linked device's gate.
     */
    override suspend fun vaultPin(): SyncProtocol.VaultPin? {
        val store = securityStore ?: return null
        val flag = settings.hydratedOrNull()?.security?.vaultPinEnabled ?: return null
        return vaultPinFrame(flag, store.vaultPinSnapshot())
    }

    /**
     * Vault-PIN sync — the live version of [vaultPin]: the
     * settings flag combined with the verifier flow, so setting,
     * changing, or disabling the PIN on the phone re-sends the
     * full frame. An empty flow when there is no store (tests).
     * `distinctUntilChanged` is the collector's job.
     */
    override fun observeVaultPin(): Flow<SyncProtocol.VaultPin> {
        val store = securityStore ?: return kotlinx.coroutines.flow.emptyFlow()
        return kotlinx.coroutines.flow.combine(
            settings.flow,
            store.vaultPinFlow,
        ) { appSettings, snapshot ->
            vaultPinFrame(appSettings.security.vaultPinEnabled, snapshot)
        }
    }

    /** One `vault_pin` frame from the flag + stored verifier (see [vaultPin]). */
    private fun vaultPinFrame(
        flagEnabled: Boolean,
        snapshot: SecurityStore.PinSnapshot?,
    ): SyncProtocol.VaultPin =
        if (flagEnabled && snapshot != null) {
            SyncProtocol.VaultPin(
                enabled = true,
                verifier = SyncProtocol.VaultPinVerifier(
                    algorithm = SyncProtocol.VaultPinVerifier.ALGORITHM_PBKDF2_HMAC_SHA512,
                    saltBase64 = java.util.Base64.getEncoder().encodeToString(snapshot.salt),
                    hashBase64 = java.util.Base64.getEncoder().encodeToString(snapshot.hash),
                    iterations = snapshot.iterations,
                ),
            )
        } else {
            SyncProtocol.VaultPin(enabled = false, verifier = null)
        }

    /**
     * Round 74 — profile sync: the phone's OWN profile as a
     * wire DTO. The number is the saved "My number"
     * ([AppSettings.sending.userMsisdn]) — the SIM fallback
     * needs a Context the sync source does not have, so a
     * phone with no saved number sends null here (the mobile
     * Settings section shows the SIM number; the frame
     * carries only what the settings hold). The avatar rides
     * as standard base64 (the 96 px thumbnail). Null when
     * there is no repository (tests) — the engine skips the
     * frame then.
     */
    override suspend fun ownProfile(): SyncProtocol.OwnProfile? {
        val repository = profileDeps.ownProfileRepository ?: return null
        val snapshot = runCatching { repository.snapshot() }.getOrNull() ?: return null
        val number = settings.hydratedOrNull()?.sending?.userMsisdn
        return SyncProtocol.OwnProfile(
            displayName = snapshot.displayName,
            phoneNumber = number,
            avatarBase64 = snapshot.thumbnailBytes?.let {
                java.util.Base64.getEncoder().encodeToString(it)
            },
            avatarHashHex = snapshot.avatarHashHex,
            updatedAtMs = snapshot.updatedAtMs,
        )
    }

    /**
     * Round 74 — profile sync: the live version of
     * [ownProfile] — the profile flow combined with the
     * settings flow (the number rides the settings), so a
     * phone-side profile edit re-sends the full frame. An
     * empty flow when there is no repository (tests).
     */
    override fun observeOwnProfile(): Flow<SyncProtocol.OwnProfile> {
        val repository = profileDeps.ownProfileRepository ?: return kotlinx.coroutines.flow.emptyFlow()
        return kotlinx.coroutines.flow.combine(repository.profile, settings.flow) { profile, appSettings ->
            SyncProtocol.OwnProfile(
                displayName = profile.displayName,
                phoneNumber = appSettings.sending.userMsisdn,
                avatarBase64 = repository.thumbnailFile()?.readBytes()?.let {
                    java.util.Base64.getEncoder().encodeToString(it)
                },
                avatarHashHex = profile.avatarHashHex,
                updatedAtMs = profile.updatedAtMs,
            )
        }
    }

    /**
     * Round 74 — profile sync: every peer profile the phone
     * holds, as wire DTOs. Avatar thumbnails ride as standard
     * base64 (read from the store's files — at most 8 KB
     * each). A null store (tests) reads as an empty set.
     */
    override suspend fun peerProfiles(): SyncProtocol.PeerProfiles {
        val store = profileDeps.peerProfileStore ?: return SyncProtocol.PeerProfiles(emptyList())
        val map = store.flow.first()
        return SyncProtocol.PeerProfiles(
            profiles = map.entries.map { (address, record) ->
                val thumbBytes = runCatching {
                    store.avatarFile(address, record.avatarHashHex)?.readBytes()
                }.getOrNull()
                SyncProtocol.PeerProfile(
                    address = address,
                    displayName = record.displayName?.take(50),
                    avatarBase64 = thumbBytes?.let {
                        java.util.Base64.getEncoder().encodeToString(it)
                    },
                    avatarHashHex = record.avatarHashHex,
                    updatedAtMs = record.updatedAtMs,
                )
            },
        )
    }

    /**
     * Round 74 — profile sync: the live version of
     * [peerProfiles]. An empty flow when there is no store
     * (tests). The thumbnail bytes are read per emission —
     * they are at most 8 KB each, and the map is capped at
     * 200 peers.
     */
    override fun observePeerProfiles(): Flow<SyncProtocol.PeerProfiles> {
        val store = profileDeps.peerProfileStore ?: return kotlinx.coroutines.flow.emptyFlow()
        return kotlinx.coroutines.flow.combine(
            store.flow,
            store.avatarVersion,
        ) { map, _ ->
            SyncProtocol.PeerProfiles(
                profiles = map.entries.map { (address, record) ->
                    val thumbBytes = runCatching {
                        store.avatarFile(address, record.avatarHashHex)?.readBytes()
                    }.getOrNull()
                    SyncProtocol.PeerProfile(
                        address = address,
                        displayName = record.displayName?.take(50),
                        avatarBase64 = thumbBytes?.let {
                            java.util.Base64.getEncoder().encodeToString(it)
                        },
                        avatarHashHex = record.avatarHashHex,
                        updatedAtMs = record.updatedAtMs,
                    )
                },
            )
        }
    }

    /**
     * Round 74 — profile sync: `set_profile` — a linked
     * device's edit of the phone's OWN profile, through the
     * same repository the mobile Settings screen writes. An
     * undecodable avatar is skipped (the name still applies);
     * `clear_avatar` removes the avatar instead (the linked
     * device's Remove); the answer is `ok: true` whenever the
     * name applied (see [E2eSyncSource.setProfile]). After
     * applying, the hub pushes the new profile to every
     * ENCRYPTED peer — the same push a phone-side edit makes,
     * a cleared avatar riding it as no thumbnail / no hash —
     * so the peers learn the desktop-made name / avatar (or
     * its removal) without waiting for the next phone-side
     * change. The `own_profile` collector likewise re-sends
     * the cleared profile to every linked device. A null
     * repository (tests) answers `internal`.
     */
    override suspend fun setProfile(value: SyncProtocol.SetProfile): ActionResult {
        val repository = profileDeps.ownProfileRepository ?: return ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "Profile sync isn't available on this phone.",
        )
        val avatarBytes = value.avatarBase64?.let { b64 ->
            runCatching { java.util.Base64.getDecoder().decode(b64) }.getOrNull()
        }
        // The return says whether the AVATAR applied, not the
        // name: a bad avatar never vetoes a good name (see the
        // repository), so the answer is `ok: true` whenever the
        // name applied — the next `own_profile` frame carries
        // the authoritative avatar back to the sender.
        repository.applyFromLinkedDevice(value.displayName, avatarBytes, value.clearAvatar)
        val sender = profileDeps.profileSender
        if (sender != null) {
            val snapshot = runCatching { repository.snapshot() }.getOrNull()
            val subId = settings.hydratedOrNull()?.sending?.defaultSubId
            if (snapshot != null) {
                runCatching { sender.sendToAllEncrypted(subId, snapshot) }
            }
        }
        return ActionResult(ok = true)
    }

    /**
     * Display-settings sync — one display value as a DataStore
     * update, or null for an unknown key or a value of the wrong
     * shape. The parse already checked the shape, so a null
     * here means a key the phone does not know.
     */
    private fun displayUpdate(
        setting: String,
        value: JsonElement,
    ): ((AppSettings) -> AppSettings)? {
        val primitive = value as? JsonPrimitive ?: return null
        return when (setting) {
            SyncProtocol.SetDisplaySetting.SETTING_SHOW_AVATARS ->
                primitive.booleanOrNull?.let { v ->
                    {
                            current ->
                        current.copy(conversations = current.conversations.copy(showAvatars = v))
                    }
                }
            SyncProtocol.SetDisplaySetting.SETTING_SHOW_CATEGORIES ->
                primitive.booleanOrNull?.let { v ->
                    {
                            current ->
                        current.copy(conversations = current.conversations.copy(showCategories = v))
                    }
                }
            SyncProtocol.SetDisplaySetting.SETTING_USE_ADDRESS_BOOK_PHOTOS ->
                primitive.booleanOrNull?.let { v ->
                    {
                            current ->
                        current.copy(
                            conversations = current.conversations.copy(
                                useAddressBookPhotos = v,
                            ),
                        )
                    }
                }
            SyncProtocol.SetDisplaySetting.SETTING_LINK_PREVIEWS_ENABLED ->
                primitive.booleanOrNull?.let { v ->
                    {
                            current ->
                        current.copy(
                            conversations = current.conversations.copy(
                                linkPreviewsEnabled = v,
                            ),
                        )
                    }
                }
            SyncProtocol.SetDisplaySetting.SETTING_PREVIEW_LINES ->
                primitive.intOrNull?.takeIf { it in 1..2 }?.let { n ->
                    {
                            current ->
                        current.copy(conversations = current.conversations.copy(previewLines = n))
                    }
                }
            SyncProtocol.SetDisplaySetting.SETTING_SHOW_VAULT_SCHEDULED_WHEN_EMPTY,
            SyncProtocol.SetDisplaySetting.SETTING_SHOW_VAULT_TAB,
            SyncProtocol.SetDisplaySetting.SETTING_SHOW_SCHEDULED_TAB,
            ->
                primitive.booleanOrNull?.let { v ->
                    {
                            current ->
                        current.copy(
                            conversations = current.conversations.copy(
                                showVaultScheduledWhenEmpty = v,
                            ),
                        )
                    }
                }
            else -> null
        }
    }

    /**
     * Round 71 — `rename_conversation`: a linked device's
     * rename becomes the phone's own rename — the same use case
     * the thread and list ViewModels rename through
     * ([ToggleConversationStateUseCase.rename]: normalize,
     * store, broadcast the 0x0B group-name packet to the
     * group's Relay members). Group-only: a 1:1 conversation
     * id is refused (the rename UI is group-only, and a 1:1
     * name has no group id to address). `false` when the
     * conversation does not exist, is not a group, or the
     * rename threw — the caller answers nothing either way.
     */
    override suspend fun renameGroup(conversationId: Long, name: String?): Boolean =
        withContext(Dispatchers.IO) {
            val conversation = conversationDao.findById(conversationId)
                ?: return@withContext false
            val addresses = PhoneAddress.list(conversation.addressesCsv).map { it.raw }
            if (addresses.size < 2) return@withContext false
            runCatching { toggleConvState.rename(conversationId, name) }.isSuccess
        }

    /**
     * Derives the full safety-number set for [peers]. Our keys are
     * loaded at most once per pass (and only when needed — see
     * [loadOurKeysIfNeeded]); a peer without keys, or with keys
     * that do not decode, carries a null number.
     *
     * Round 48 — the rows are deduplicated by canonical address
     * first (see [dedupeByCanonicalAddress]): pre-round-46 rows
     * can sit under the +1 form while the live row sits under the
     * canonical national form, and sending both lets the desktop
     * resolve the keyless legacy row first. The sent address is
     * the canonical form.
     */
    private suspend fun deriveAll(peers: List<E2ePeerEntity>): List<SyncedE2ePeer> =
        withContext(Dispatchers.IO) {
            val deduped = dedupeByCanonicalAddress(peers)
            val ours = loadOurKeysIfNeeded(deduped)
            deduped.map { peer ->
                SyncedE2ePeer(
                    address = peer.address.canonicalPhone(),
                    state = peer.state.name.lowercase(),
                    safetyNumber = ours?.let {
                        E2eSafetyNumber.deriveForPeer(it, peer.theirCurveKey, peer.theirEdKey)
                    },
                    verified = peer.verified,
                )
            }
        }

    /**
     * Round 48 — one canonical address, one synced peer. Legacy
     * pre-round-46 rows can sit under the +1 form while the live
     * row sits under the canonical national form ([canonicalPhone]
     * strips the NANP country code); the DAO's `ORDER BY address
     * ASC` puts "+1…" first, so without this the desktop's
     * first-match fallback resolves the keyless legacy row and
     * shows "No safety number yet" for an encrypted peer
     * (device-proven 2026-11-23).
     *
     * Within a canonical group the row holding identity keys
     * wins; the tie-break is most recently updated. The legacy
     * rows stay in the DB — the dedup is at the sync boundary
     * only. Distinct canonical addresses keep their input order.
     */
    private fun dedupeByCanonicalAddress(peers: List<E2ePeerEntity>): List<E2ePeerEntity> =
        peers.groupBy { it.address.canonicalPhone() }.values.map { group ->
            group.sortedWith(
                compareByDescending<E2ePeerEntity> {
                    it.theirCurveKey != null && it.theirEdKey != null
                }.thenByDescending { it.updatedAt },
            ).first()
        }

    /**
     * Our identity keys for a derivation pass — or null when no
     * derivation is possible. Null has three causes, all safe: no
     * peer holds keys yet, no account row exists, or the keys
     * could not be read (a Keystore failure degrades to null
     * numbers, never a failed sync).
     *
     * The two gates are the point: [E2eAccountManager.identityKeys]
     * CREATES an account when none exists, and sync must never do
     * that. The key-presence gate skips the account read entirely
     * for a user who never exchanged keys; the `hasAccount()` gate
     * makes the guarantee airtight even for an inconsistent store
     * (a peer row with keys but no account row).
     */
    private suspend fun loadOurKeysIfNeeded(peers: List<E2ePeerEntity>): IdentityKeys? {
        if (peers.none { it.theirCurveKey != null && it.theirEdKey != null }) return null
        return try {
            if (!accountManager.hasAccount()) null else accountManager.identityKeys()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "E2E sync: our identity keys unreadable — syncing peers without numbers")
            null
        }
    }

    /**
     * The 1:1 conversation for an address, for the probe retry.
     * Exact CSV match first, then the identity fallback for
     * representation drift (`+33` vs `06`) — the same two-step
     * lookup the handshake handler uses for in-thread notices.
     * Null when no conversation exists (yet): the desktop only
     * offers a retry for peers it knows through a conversation.
     */
    private suspend fun conversationIdForAddress(address: String): Long? {
        conversationDao.findByAddressesCsv(address)?.let { return it.id }
        val ident = phoneIdentity.snapshot()
        return conversationDao.snapshotOneToOneConversations().firstOrNull { conv ->
            val raw = PhoneAddress.list(conv.addressesCsv).firstOrNull()?.raw
            raw != null && ident.matches(raw, address)
        }?.id
    }
}

/** One notice row → its wire DTO: ids as decimal strings, kind as its lowercase wire string. */
private fun E2eNoticeEntity.toSynced(): SyncedE2eNotice = SyncedE2eNotice(
    id = id.toString(),
    conversationId = conversationId.toString(),
    kind = kind.name.lowercase(),
    date = date,
    subject = subject,
)

/** Round 73 — the phone's Encryption toggles → their wire DTO. */
private fun AppSettings.toSynced(): SyncProtocol.EncryptionSettings =
    SyncProtocol.EncryptionSettings(
        autoDiscover = encryption.autoDiscoverRelayContacts,
        typingIndicators = encryption.typingIndicators,
        presenceIndicators = encryption.presenceIndicators,
        readReceipts = encryption.readReceipts,
        carrierSafeMode = sending.carrierSafeMode,
        avatarSmsFallback = encryption.avatarSmsFallback,
        hdPhotosVideos = sending.chunkedHdSending,
        directExtras = encryption.directExtras,
        smsFallbackExtras = encryption.smsFallbackExtras,
        plaintextSystemStorage = encryption.plaintextSystemStorage,
    )

/** Display-settings sync — the phone's display values → their wire DTO. */
private fun ConversationSettings.toSynced(): SyncProtocol.DisplaySettings =
    SyncProtocol.DisplaySettings(
        showAvatars = showAvatars,
        showCategories = showCategories,
        previewLines = previewLines,
        useAddressBookPhotos = useAddressBookPhotos,
        linkPreviewsEnabled = linkPreviewsEnabled,
        showVaultScheduledWhenEmpty = showVaultScheduledWhenEmpty,
        showVaultTab = showVaultScheduledWhenEmpty,
        showScheduledTab = showVaultScheduledWhenEmpty,
    )

/**
 * Desktop encryption-box update — one manual probe outcome → its
 * `action_result`. Every gate gets its own code, and the message
 * is user-facing: the desktop shows it verbatim in its dialog.
 * `rate_limited` / `discovery_off` are UNREACHABLE from a manual
 * retry (the budget and the discovery toggle are lifted there —
 * see `E2eProbeManager.gateFor`), but the mapping is total, so
 * the codes exist with their messages anyway. A sent probe
 * carries the budget flag when the send consumed the last
 * probe-budget slot.
 */
private fun ProbeResult.toActionResult(): ActionResult = when (this) {
    is ProbeResult.Sent -> ActionResult(ok = true, budgetExhausted = budgetExhausted)
    is ProbeResult.Gated -> when (reason) {
        ProbeGate.NoConversation -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
            message = "Conversation not found.",
        )
        ProbeGate.NotOneToOne -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.NOT_ONE_TO_ONE,
            message = "Encryption can only be retried in a one-to-one conversation.",
        )
        ProbeGate.InvalidAddress -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INVALID_ADDRESS,
            message = "That number can't receive an encryption probe.",
        )
        ProbeGate.Blocked -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.BLOCKED,
            message = "This contact is blocked. Unblock them to retry encryption.",
        )
        ProbeGate.AlreadyEncrypted -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.ALREADY_ENCRYPTED,
            message = "This conversation is already encrypted.",
        )
        // Unreachable from a manual retry (see the KDoc above).
        ProbeGate.BudgetExhausted -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.RATE_LIMITED,
            message = "Too many encryption attempts for this contact. " +
                "Reset the timing in Settings → Advanced on your phone.",
        )
        // Round 59 — the too-soon refusal shares the rate-limited
        // code (its own message names the 24-hour spacing).
        // Unreachable from a manual retry (see the KDoc above).
        ProbeGate.ProbeTooSoon -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.RATE_LIMITED,
            message = "The last encryption check for this contact was less than 24 hours ago.",
        )
        // Unreachable from a manual retry (see the KDoc above).
        ProbeGate.DiscoveryOff -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.DISCOVERY_OFF,
            message = "Encryption discovery is turned off on your phone.",
        )
        // Carrier blocking (2026-12-11): also lifted for a
        // manual retry — defensive only, shares the
        // rate-limited code.
        ProbeGate.CarrierBlocked -> ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.RATE_LIMITED,
            message = "Your carrier is blocking messages to this contact " +
                "right now — automatic checks are paused for 24 hours.",
        )
    }
    ProbeResult.SendFailed -> ActionResult(
        ok = false,
        code = SyncProtocol.MessageFailed.SEND_FAILED,
        message = "Encryption couldn't be retried right now.",
    )
}
