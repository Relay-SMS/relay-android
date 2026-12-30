/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.domain.licensing.ProEntitlement
import com.relay.sms.licensing.LicenseSync
import com.relay.sms.sync.calls.CallDialer
import com.relay.sms.sync.calls.CallEvent
import com.relay.sms.sync.calls.CallStateObserver
import com.relay.sms.sync.calls.encodeCallEventFrames
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The phone's LAN server (SYNC_PROTOCOL.md): Ktor on the Netty engine,
 * TLS only, one WebSocket route (`/sync`). There is deliberately no
 * plain-text connector — `embeddedServer` here takes an environment
 * and a `configure` block, so the only connector is the `sslConnector`
 * below. No unencrypted fallback exists anywhere in this file.
 *
 * Netty, not CIO: Ktor 3.x's CIO server engine has no HTTPS support —
 * it throws UnsupportedOperationException on any `sslConnector`, in
 * the engine's own start job, so the throw escapes every `runCatching`
 * around `start()` and crashes the app (observed on device 2026-11-13,
 * the moment the server started). Netty is the engine with TLS +
 * WebSocket support. `SyncEngineTlsTest` pins this: it boots the same
 * wiring and probes the port, so a future engine swap that drops TLS
 * fails the test instead of the app.
 *
 * HTTP/2 is off (`enableHttp2 = false` in [configureEngine]): Ktor
 * enables it by default, which turns on ALPN negotiation ("h2",
 * "http/1.1") — and Netty's ALPN engine kills the handshake at the
 * finish line when the client offers no ALPN extension, which our
 * desktop client doesn't (AssertionError in JdkAlpnSslEngine, seen
 * on device 2026-11-14: the crypto all succeeded, then the channel
 * died). The sync protocol is one WebSocket over HTTP/1.1, so H2
 * buys nothing.
 *
 * Lifecycle is owned by [SyncService] (start/stop follow the server
 * toggle); this class only runs the engine. The auth state machine
 * lives in [SyncSessionHandler] — this file is the Ktor wiring around
 * it, nothing more. Each session gets its own [SyncEngine], fed by
 * the injected [SyncMessageSource]; the engine is cancelled when the
 * session ends. Every session's engine shares the one injected
 * [SyncWakelock], held only while a sync stream runs.
 *
 * Slice 5 — the server also owns the live contact delta: it holds
 * the last-broadcast contact snapshot (keyed by CONTACT_ID, internal
 * only), seeds it once at start, re-checks it ONLY on a debounced
 * provider-change notification ([notifyContactsChanged], called from
 * the ContentObserver in `MainApplication`), and broadcasts
 * `contact_updated` / `contact_deleted` to every authenticated
 * session. The watchdog deliberately never re-reads contacts: a
 * full provider scan every 30 s for as long as a desktop stayed
 * connected was a steady battery drain, and the observer already
 * covers every provider change. A session that has not synced
 * contacts yet harmlessly upserts the delta rows; its
 * `sync_request` snapshot + prune reconciles everything anyway.
 *
 * Own [CoroutineScope] (SupervisorJob + IO) instead of the app's
 * application scope: the sync package imports no app code, so it
 * cannot use the app's DI qualifiers (see the glue-points section at
 * the end of SYNC_PROTOCOL.md).
 *
 * Live calls — the server also owns the call-state observer: ONE
 * observer for the whole server (a single system listener), started
 * in [start] and stopped in [stop], whose events broadcast
 * `incoming_call` / `call_state` to every authenticated session
 * ([broadcastCallEvent]). The observer lives here, not in the
 * per-session engines: a call is a phone-wide event, not a
 * session event, and one listener must not be registered per
 * socket. The dial side is per-session instead — each engine gets
 * the shared [CallDialer] and answers its own session's
 * `dial_request` with `dial_result` and its `end_call_request`
 * with `end_call_result`.
 *
 * Tunnel — the server also owns the tunnel advertisement: when a
 * VPN tunnel is the phone's active network, the phone's tunnel
 * IPv4 address rides the mDNS TXT `tip` record and the
 * `hub_status` / `sync_started` tunnel fields, so a linked device
 * can dial through the tunnel (SYNC_PROTOCOL.md, "VPN / tunnel").
 * [refreshTunnelAdvertisement] re-reads the address and, on
 * change, re-advertises mDNS and pushes the new value; the
 * instant trigger is the VPN network callback in [SyncService]
 * and a throttled (5-minute) watchdog safety check is the net,
 * mirroring the default-SMS re-check. The 30 s watchdog tick
 * itself only drops silent clients.
 *
 * @param vpnAddressProvider the tunnel-address reader, or null
 * when the server has none (tests): the tunnel advertisement is
 * then simply never refreshed.
 * @param callStateObserver the phone's call-state observer, or
 * null when the server has none (tests): call events are then
 * simply never broadcast.
 * @param callDialer the dial executor handed to each session's
 * engine, or null when the server has none (tests): a dial then
 * answers `dial_result` `failed`.
 * @param noteSource the note store seam handed to each session's
 * engine, or null when the server has none (tests): the notes
 * phase is then skipped and note frames are ignored.
 * @param e2eSource the E2E store seam handed to each session's
 * engine, or null when the server has none (tests): no E2E frame
 * is then sent and the E2E commands answer `ok: false`.
 * @param stickerPackSource the sticker-pack store seam handed
 * to each session's engine, or null when the server has none
 * (tests): no `sticker_packs` frame is then sent and a
 * pack-file request answers `unknown_sticker_file`.
 */
@Singleton
class SyncServer @Inject constructor(
    private val store: LinkedDeviceStore,
    private val tlsProvider: TlsCertificateProvider,
    private val mdnsAdvertiser: MdnsAdvertiser,
    private val messageSource: SyncMessageSource,
    private val syncWakelock: SyncWakelock,
    private val vpnAddressProvider: VpnAddressProvider? = null,
    private val callStateObserver: CallStateObserver? = null,
    private val callDialer: CallDialer? = null,
    private val noteSource: NoteSyncSource? = null,
    private val e2eSource: E2eSyncSource? = null,
    private val stickerPackSource: StickerPackSyncSource? = null,
    private val directStateSource: DirectStateSyncSource? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startStopMutex = Mutex()

    private var engine: EmbeddedServer<*, *>? = null
    private var watchdogJob: Job? = null

    /** Live calls — the collector that broadcasts the observer's events. */
    private var callEventsJob: Job? = null

    /** Live sessions, keyed by their state machine (which owns the socket's close). */
    private val sessions = ConcurrentHashMap<SyncSessionHandler, Unit>()

    private val _running = MutableStateFlow(false)

    /** True once the engine is listening (and mDNS is advertising). */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _connectedDeviceIds = MutableStateFlow<Set<String>>(emptySet())

    /** Device ids with a live authenticated socket — the "Connected now" state. */
    val connectedDeviceIds: StateFlow<Set<String>> = _connectedDeviceIds.asStateFlow()

    /** Last default-SMS status broadcast (null = never checked). */
    private var lastHubStatus: Boolean? = null

    /** The hub id, cached at [start] for the mDNS re-advertisement in [refreshTunnelAdvertisement]. */
    private var hubId: String? = null

    /**
     * Last-advertised tunnel IPv4 address (null = no tunnel path
     * when last checked — or never checked). The comparison in
     * [refreshTunnelAdvertisement] is against this, so a first
     * check with no tunnel up is correctly "no change".
     */
    private var lastTunnelIp: String? = null

    /**
     * Slice 5 — last-broadcast contact snapshot, keyed by CONTACT_ID
     * (internal only — ids never cross the wire). Null until the
     * seed at server start (or the first authenticated connect,
     * when the start seed could not read) lands. Writes are guarded
     * by [contactsMutex]: the seed and the debounced notify can race.
     * Volatile so the connect path can cheaply test "still unseeded"
     * without taking the mutex.
     */
    @Volatile
    private var lastContacts: Map<Long, SyncedContact>? = null

    /** Slice 5 — serializes the contact seed + re-checks. */
    private val contactsMutex = Mutex()

    /** Slice 5 — the pending debounced re-check, replaced on every new notification. */
    private var contactsDebounceJob: Job? = null

    /** Slice 5 — the in-flight one-time snapshot seed, cancelled on stop. */
    private var contactsSeedJob: Job? = null

    /**
     * Starts the server: TLS identity, engine, mDNS, silence watchdog.
     * Idempotent — a second call while running is a no-op. Throws if
     * the identity cannot be built or the port cannot be bound; the
     * caller treats that as "the server cannot start" and stops the
     * service rather than pretending to listen.
     */
    suspend fun start() {
        startStopMutex.withLock {
            if (engine != null) return
            // The start-failure diagnostic (§6 of the release
            // investigation): the release build logs nothing, so a
            // start failure would otherwise be silent. The step is
            // recorded with the exception and shown on the Linked
            // devices screen; a successful start clears it.
            var step = STEP_IDENTITY
            try {
                // Netty logs through its own factory, which on Android goes
                // nowhere — route it to Timber first, so a TLS handshake
                // failure is visible in logcat instead of vanishing silently.
                installNettyTimberLogging()
                val hubId = store.hubId()
                this.hubId = hubId
                val hubName = store.hubName()
                val identity = tlsProvider.ensureIdentity(hubId)
                step = STEP_ENGINE
                val server = embeddedServer(
                    Netty,
                    applicationEnvironment { },
                    configure = { configureEngine(this, identity) },
                ) {
                    install(WebSockets)
                    routing {
                        webSocket("/sync") {
                            handleSession(this, hubId, hubName)
                        }
                    }
                }
                server.start(wait = false)
                engine = server
                step = STEP_MDNS
                // The tunnel address rides the first advertisement
                // too — a desktop scanning right after the server
                // starts must see it, not wait for a change. The
                // read never throws (the provider is fail-soft),
                // but a throw here would fail the whole start, so
                // it is guarded anyway.
                val tunnelIp = runCatching { vpnAddressProvider?.currentTunnelIpv4() }.getOrNull()
                lastTunnelIp = tunnelIp
                mdnsAdvertiser.start(hubId, hubName, tunnelIp)
                startWatchdog()
                _running.value = true
                // Seed the contact-delta snapshot once, off the
                // start path: the first provider change after start
                // must DIFF against this, not merely seed (which
                // would swallow that change for a desktop that is
                // already connected). Fail-soft — a denied
                // permission leaves it unseeded and the first
                // connect / provider change retries (see
                // [recheckContacts]).
                seedContactsSnapshot()
                startCallObserver()
                store.clearStartError()
                Timber.i("SyncServer: listening on port %d (TLS only)", SyncProtocol.PORT)
            } catch (t: Throwable) {
                // recordStartError is itself runCatching, so a
                // persistence failure never masks the original throw —
                // and the rethrow preserves the service's stopSelf()
                // behavior in SyncService.
                store.recordStartError(step, t)
                throw t
            }
        }
    }

    /** Stops the engine, the watchdog and mDNS. Idempotent. */
    suspend fun stop() {
        startStopMutex.withLock {
            // Downgrade (Kristin, 2026-12-22): when this stop is
            // because Pro ended, push the free entitlement frame
            // BEFORE closing sessions, so desktop/tablet clear
            // their synced grant instead of keeping stale Pro
            // until expiry or reconnect. A manual toggle-off
            // while Pro sends nothing extra.
            if (!ProEntitlement.isPro) {
                runCatching {
                    broadcast(
                        LicenseSync.currentFrame(),
                    )
                }
            }
            // Not-running first: an in-flight contact re-check
            // re-tests this after its provider read and must not
            // seed or broadcast into a stopped (or restarted)
            // server.
            _running.value = false
            watchdogJob?.cancel()
            watchdogJob = null
            callEventsJob?.cancel()
            callEventsJob = null
            runCatching { callStateObserver?.stop() }
            contactsDebounceJob?.cancel()
            contactsDebounceJob = null
            contactsSeedJob?.cancel()
            contactsSeedJob = null
            lastContacts = null
            hubId = null
            lastTunnelIp = null
            mdnsAdvertiser.stop()
            engine?.stopSuspend(GRACE_PERIOD_MS, TIMEOUT_MS)
            engine = null
            sessions.clear()
            _connectedDeviceIds.value = emptySet()
            Timber.i("SyncServer: stopped")
        }
    }

    /**
     * Revokes a device's live socket, if it has one: the handler sends
     * `revoked` first, then closes. The stored key is deleted by the
     * caller ([LinkedDeviceStore.removeDevice]) — this only handles the
     * live connection.
     */
    suspend fun revoke(deviceId: String) {
        for (handler in sessions.keys) {
            if (handler.deviceId == deviceId) {
                runCatching { handler.revoke() }
            }
        }
    }

    /**
     * Tells every authenticated session whether this app is the
     * phone's default SMS app — the desktop shows (or clears) its
     * live-sync warning from this. Called from [refreshHubStatus]
     * when the role changes; a dead socket just skips. [tunnelIp]
     * rides along when the tunnel address changed too (see
     * [refreshTunnelAdvertisement]); absent (null) means the push
     * carries no tunnel news, and the desktop keeps any tunnel
     * address it stored earlier.
     */
    suspend fun broadcastHubStatus(isDefaultSms: Boolean, tunnelIp: String? = null) {
        broadcast(SyncProtocol.encodeHubStatus(SyncProtocol.HubStatus(isDefaultSms, tunnelIp)))
    }

    /**
     * Round 66 — broadcasts one peer-typing state to every
     * authenticated session (see [TypingSyncForwarder]). A no-op
     * when the server is not running; a dead socket just skips
     * (the [broadcast] rule). Best-effort: the caller never
     * depends on the delivery — a linked device that misses a
     * START simply shows nothing until the next heartbeat, and
     * a missed STOP expires on its own 10 s clock.
     */
    suspend fun broadcastTyping(value: SyncProtocol.Typing) {
        if (!_running.value) return
        broadcast(SyncProtocol.encodeTyping(value))
    }

    /**
     * Round 69 — broadcasts one peer-presence state to every
     * authenticated session (see [PresenceSyncForwarder]). The
     * mirror of [broadcastTyping]: a no-op when the server is
     * not running; a dead socket just skips (the [broadcast]
     * rule). Best-effort: the caller never depends on the
     * delivery — a linked device that misses a VIEWING simply
     * shows nothing until the next heartbeat, and a missed STOP
     * expires on its own 45 s clock.
     */
    suspend fun broadcastPresence(value: SyncProtocol.Presence) {
        if (!_running.value) return
        broadcast(SyncProtocol.encodePresence(value))
    }

    /**
     * Round 72 — broadcasts one phone-created schedule to every
     * authenticated session (see [ScheduledSyncForwarder]). The
     * mirror of [broadcastPresence]: a no-op when the server is
     * not running; a dead socket just skips (the [broadcast]
     * rule). Best-effort: the caller never depends on the
     * delivery — a linked device that misses a NEW learns it from
     * the next `scheduled_messages` snapshot, and the snapshot is
     * the reconciler either way.
     */
    suspend fun broadcastScheduledMessageNew(value: SyncProtocol.ScheduledMessageNew) {
        if (!_running.value) return
        broadcast(SyncProtocol.encodeScheduledMessageNew(value))
    }

    /**
     * Round 72 — broadcasts one applied chat background to every
     * authenticated session (see [ChatBackgroundSyncForwarder]
     * for a hub-local pick, and the engine's
     * `set_chat_background` relay for a linked device's pick).
     * The mirror of [broadcastScheduledMessageNew]: a no-op when
     * the server is not running; a dead socket just skips (the
     * [broadcast] rule). Best-effort: the caller never depends
     * on the delivery — a linked device that misses a frame
     * learns the current backgrounds from the next snapshot's
     * `set_chat_background` frames, and the snapshot is the
     * reconciler either way. The broadcast goes to every
     * session, including the one whose pick it carries — the
     * receiver re-applies the same background idempotently.
     */
    suspend fun broadcastChatBackground(value: SyncProtocol.SetChatBackground) {
        if (!_running.value) return
        broadcast(SyncProtocol.encodeSetChatBackground(value))
    }

    /**
     * Round 72 — broadcasts one schedule removal to every
     * authenticated session (see [ScheduledSyncForwarder]). The
     * mirror of [broadcastScheduledMessageNew]: a no-op when the
     * server is not running; a dead socket just skips (the
     * [broadcast] rule). Best-effort: the caller never depends on
     * the delivery — a linked device that misses a CANCELLED keeps
     * a stale entry until the next `scheduled_messages` snapshot
     * prunes it, and the snapshot is the reconciler either way.
     */
    suspend fun broadcastScheduledMessageCancelled(value: SyncProtocol.ScheduledMessageCancelled) {
        if (!_running.value) return
        broadcast(SyncProtocol.encodeScheduledMessageCancelled(value))
    }

    /**
     * E2E edit/delete — broadcasts one applied message edit to
     * every authenticated session (see
     * [MessageMutationSyncForwarder] for a hub-local edit; a
     * linked device's edit is broadcast by its session engine).
     * The mirror of [broadcastChatBackground]: a no-op when the
     * server is not running; best-effort, because a device that
     * misses the frame reconciles from the edited-state backfill
     * on its next sync.
     */
    suspend fun broadcastMessageUpdated(value: SyncProtocol.MessageUpdated) {
        if (!_running.value) return
        broadcast(SyncProtocol.encodeMessageUpdated(value))
    }

    /**
     * E2E edit/delete — broadcasts one applied message deletion
     * to every authenticated session (see
     * [MessageMutationSyncForwarder]). Best-effort like
     * [broadcastMessageUpdated]: a device that misses the frame
     * reconciles from the hub's tombstone replay on its next
     * sync.
     */
    suspend fun broadcastMessageDeleted(value: SyncProtocol.MessageDeleted) {
        if (!_running.value) return
        broadcast(SyncProtocol.encodeMessageDeleted(value))
    }

    /**
     * Broadcasts one batch deletion (every chunk/member row of a
     * media delete) as a single `messages_deleted` frame, so
     * linked devices remove the whole transfer in one update
     * instead of rendering it half-deleted between per-row
     * frames.
     */
    suspend fun broadcastMessagesDeleted(value: SyncProtocol.MessagesDeleted) {
        if (!_running.value) return
        broadcast(SyncProtocol.encodeMessagesDeleted(value))
    }

    /**
     * Live calls — starts the call-state observer and the
     * collector that broadcasts its events to every authenticated
     * session. The collector launches BEFORE the observer starts:
     * the event flow has no replay, so a call that begins
     * between the two would otherwise be missed — and the
     * listener's callbacks are delivered asynchronously on the
     * telephony thread, so the collector is subscribed long
     * before the first event can arrive. A no-op without an
     * observer (tests). Fail-soft: the observer never throws, so
     * a listening failure degrades to "no call events" instead
     * of failing the server start.
     */
    private fun startCallObserver() {
        val observer = callStateObserver ?: return
        callEventsJob = scope.launch {
            observer.events.collect { event ->
                runCatching { broadcastCallEvent(event) }
            }
        }
        runCatching { observer.start() }
    }

    /**
     * Live calls — broadcasts one call event to every
     * authenticated session: a ringing phone sends both
     * `incoming_call` and `call_state` `ringing`; every other
     * transition sends only its `call_state` (see
     * [encodeCallEventFrames]). A dead socket just skips.
     */
    private suspend fun broadcastCallEvent(event: CallEvent) {
        for (frame in encodeCallEventFrames(event)) {
            broadcast(frame)
        }
    }

    /**
     * Slice 5 — the contacts provider changed (called from the
     * ContentObserver in `MainApplication`, only when the server
     * toggle is on). A no-op when the server is not running.
     * Provider changes fire in bursts during an account sync/import,
     * so the re-check runs 2 s after the last tick, not per
     * notification. Not suspending: the observer calls it from the
     * main thread, and the re-check runs in the server scope.
     */
    fun notifyContactsChanged(): Job? {
        if (!_running.value) return null
        contactsDebounceJob?.cancel()
        val job = scope.launch {
            delay(CONTACTS_DEBOUNCE_MS)
            recheckContacts(seedOnly = false)
        }
        contactsDebounceJob = job
        return job
    }

    /**
     * Slice 5 — launches the one-time snapshot seed (server start,
     * and the first authenticated connect when the start seed could
     * not read — e.g. the permission was granted only later). A
     * no-op scan-wise once seeded: [recheckContacts] re-tests under
     * the mutex, so a seed racing the debounced notify can never
     * double-read or clobber the notify's fresher snapshot.
     */
    private fun seedContactsSnapshot() {
        if (lastContacts != null) return
        contactsSeedJob?.cancel()
        contactsSeedJob = scope.launch { recheckContacts(seedOnly = true) }
    }

    /**
     * Sends one frame to every authenticated session that may
     * see it; a dead socket just skips.
     *
     * Vault conversation sync — a frame naming a Vault
     * conversation (typing, presence, a scheduled body, a
     * chat background, a message edit/delete, a batch
     * deletion) goes ONLY to sessions that declared
     * `supports_vault_conversations`. Before Vault sync these
     * broadcasts could carry Vault content to every session;
     * the filter closes that for non-declaring sessions while
     * declaring sessions keep the live frames. A frame with
     * no conversation id (hub status, contacts, a scheduled
     * cancellation by row id alone) broadcasts as before. A
     * lookup failure fails closed: the frame is withheld
     * from non-declaring sessions rather than risked.
     */
    private suspend fun broadcast(frame: String) {
        val conversationIds = broadcastConversationIds(frame)
        val vaultOnly = conversationIds.isNotEmpty() && conversationIds.any { id ->
            runCatching { messageSource.isVaultConversation(id) }.getOrDefault(true)
        }
        for (handler in sessions.keys) {
            val maySee = handler.isAuthenticated &&
                !(vaultOnly && !handler.supportsVaultConversations)
            if (maySee) {
                runCatching { handler.sendText(frame) }
            }
        }
    }

    /**
     * The conversation ids a broadcast [frame] names: the
     * top-level `conversation_id`, plus every row of a batch
     * frame's `messages` array. Empty for a frame that names
     * none (or does not parse — such a frame is not one of
     * ours and broadcasts as before).
     */
    private fun broadcastConversationIds(frame: String): Set<Long> {
        val root = runCatching {
            SyncProtocol.json.parseToJsonElement(frame) as? JsonObject
        }.getOrNull() ?: return emptySet()
        val ids = mutableSetOf<Long>()
        (root["conversation_id"] as? JsonPrimitive)?.contentOrNull
            ?.toLongOrNull()?.let { ids += it }
        (root["messages"] as? JsonArray)?.forEach { row ->
            ((row as? JsonObject)?.get("conversation_id") as? JsonPrimitive)
                ?.contentOrNull?.toLongOrNull()?.let { ids += it }
        }
        return ids
    }

    /**
     * Slice 5 — re-reads the contact snapshot, diffs it against the
     * last-broadcast one, and pushes `contact_updated` /
     * `contact_deleted` to every authenticated session. Returns the
     * frames pushed (empty when nothing was) so tests can pin the
     * delta without a live socket.
     *
     * [seedOnly] is the start/connect seed: it only fills an empty
     * snapshot and never broadcasts (each session's own
     * `sync_request` snapshot covers what it holds), and it does
     * not even read once seeded. The notify path ([seedOnly] false)
     * always diffs — and when it finds NO seed (the start seed
     * could not read: permission denied then, granted since), it
     * broadcasts the whole fresh set as `contact_updated` instead
     * of seeding silently, so the change that woke it is never
     * swallowed for an already-connected desktop. Deletions are
     * unknowable without a previous snapshot; the next connect's
     * snapshot + prune reconciles those.
     *
     * A missing permission or a failed read leaves the snapshot
     * alone — the next notify/connect retries, and the next connect
     * re-syncs fully. There is deliberately NO periodic caller:
     * the ContentObserver is the trigger (see the class KDoc).
     * Logging is counts only — contact names and numbers never
     * reach the log.
     */
    internal suspend fun recheckContacts(seedOnly: Boolean): List<String> {
        return contactsMutex.withLock {
            if (!_running.value) return@withLock emptyList()
            if (seedOnly && lastContacts != null) return@withLock emptyList()
            val readiness = runCatching { messageSource.contactsReadiness() }.getOrNull()
            if (readiness != ContactReadiness.Ready) return@withLock emptyList()
            val fresh = runCatching { messageSource.contacts() }.getOrNull()
                ?: return@withLock emptyList()
            // Stopped (or stopped and restarted) while the provider
            // read ran: this snapshot belongs to the old run.
            if (!_running.value) return@withLock emptyList()
            // Contacts without an id (never from the reader — it
            // always sets one) can't be diffed by id; they still
            // ride the snapshot stream, just not the live delta.
            val snapshot = fresh.filter { it.contactId != 0L }.associateBy { it.contactId }
            val previous = lastContacts
            lastContacts = snapshot
            when {
                seedOnly -> emptyList()
                previous != null -> broadcastContactDiff(previous, snapshot)
                else -> broadcastContactDiff(emptyMap(), snapshot)
            }
        }
    }

    /**
     * Slice 5 — pushes one diff and returns its frames: a deleted
     * id becomes `contact_deleted` carrying the contact's
     * last-known phones; a new or changed id becomes
     * `contact_updated`, with `removed_phones` listing any numbers
     * the contact dropped, so the desktop deletes those rows
     * instead of letting them linger until the next full snapshot.
     */
    private suspend fun broadcastContactDiff(
        previous: Map<Long, SyncedContact>,
        snapshot: Map<Long, SyncedContact>,
    ): List<String> {
        val deleted = previous.keys - snapshot.keys
        val updated = snapshot.filter { (id, contact) -> previous[id] != contact }
        if (deleted.isEmpty() && updated.isEmpty()) return emptyList()
        Timber.d(
            "SyncServer: contacts changed (%d updated, %d deleted)",
            updated.size,
            deleted.size,
        )
        val frames = mutableListOf<String>()
        for (id in deleted) {
            frames += SyncProtocol.encodeContactDeleted(
                SyncProtocol.ContactDeleted(phones = previous.getValue(id).phones),
            )
        }
        for ((id, contact) in updated) {
            val removed = previous[id]?.phones.orEmpty().filter { it !in contact.phones }
            frames += SyncProtocol.encodeContactUpdated(
                SyncProtocol.ContactUpdated(
                    contact = contact,
                    removedPhones = removed.takeIf { it.isNotEmpty() },
                ),
            )
        }
        for (frame in frames) broadcast(frame)
        return frames
    }

    private fun startWatchdog() {
        watchdogJob = scope.launch {
            var tick = 0L
            while (isActive) {
                delay(SyncProtocol.SILENCE_CHECK_MS)
                tick++
                watchdogTick(tick)
            }
        }
    }

    /**
     * One 30 s watchdog tick ([tick] counts from 1). The silence
     * drop runs every tick — it is what enforces the 90 s limit.
     * The hub-role and tunnel safety re-checks run only every
     * [SAFETY_CHECK_EVERY_TICKS] ticks (5 minutes): both have
     * instant triggers (the default-SMS broadcast and the VPN
     * network callback in [SyncService]), so the tick is only a
     * net for a missed callback, and a 30 s cadence just kept the
     * radio/CPU waking for a connected desktop. Contacts are NEVER
     * re-read here — the ContentObserver owns that (see the class
     * KDoc); a periodic full provider scan while a desktop stayed
     * connected was the battery drain this shape removes.
     * Internal so tests can drive ticks without waiting.
     */
    internal suspend fun watchdogTick(tick: Long) {
        val now = System.currentTimeMillis()
        for (handler in sessions.keys) {
            if (handler.isAuthenticated &&
                now - handler.lastReceivedAtMs > SyncProtocol.SILENCE_LIMIT_MS
            ) {
                Timber.i(
                    "SyncServer: dropping silent client %s",
                    handler.deviceId,
                )
                runCatching { handler.drop("silent too long") }
            }
        }
        if (tick % SAFETY_CHECK_EVERY_TICKS != 0L) return
        // Each step is guarded on its own: an exception in one
        // must never kill the watchdog loop, or every later
        // role/tunnel change stays stale on linked devices until
        // a reconnect.
        runCatching { refreshHubStatus() }
        runCatching { refreshTunnelAdvertisement() }
    }

    /**
     * Re-checks the default-SMS role and pushes `hub_status` when it
     * changed, so the desktop's warning clears — or appears — as soon
     * as the user switches the default app in Settings. The instant
     * path is the system's `ACTION_DEFAULT_SMS_PACKAGE_CHANGED`
     * broadcast, which [SyncService] listens for while it runs and
     * answers by calling this; the watchdog's throttled safety
     * check calls it too, as a net in case the broadcast is missed
     * on some device. A re-check, not a listener on the role itself:
     * `RoleManager`'s role-change listener is a system API, absent
     * from the public SDK (verified against the API 36 stubs), so
     * there is nothing to subscribe to — and the check itself is one
     * cheap synchronous call. The first check also broadcasts
     * (lastHubStatus starts null), which establishes the status for
     * sessions that connected before any sync ran.
     */
    suspend fun refreshHubStatus(force: Boolean = false) {
        val current = runCatching { messageSource.isDefaultSmsApp() }.getOrNull() ?: return
        if (force || current != lastHubStatus) {
            lastHubStatus = current
            runCatching { broadcastHubStatus(current) }
        }
    }

    /**
     * Re-reads the phone's tunnel address and, only on change,
     * re-advertises mDNS with the new TXT `tip` and pushes
     * `hub_status` with the new value to every authenticated
     * session, so a linked device learns the tunnel address (or
     * its disappearance) without a re-scan. No change → no work
     * (the check itself is cheap: one network lookup). The
     * instant path is the VPN network callback in [SyncService];
     * the watchdog's throttled safety check calls this too, as a
     * net in case the callback is ever missed on some device. A no-op
     * when the server is not running, or has no tunnel provider
     * (tests). The address itself never reaches the log — only
     * whether one is present.
     */
    suspend fun refreshTunnelAdvertisement() {
        val provider = vpnAddressProvider ?: return
        if (!_running.value) return
        val hub = hubId ?: return
        val current = runCatching { provider.currentTunnelIpv4() }.getOrNull()
        if (current == lastTunnelIp) return
        lastTunnelIp = current
        Timber.i("SyncServer: tunnel address %s", if (current == null) "gone" else "present")
        runCatching { mdnsAdvertiser.restart(hub, current) }
        val isDefault = lastHubStatus
            ?: runCatching { messageSource.isDefaultSmsApp() }.getOrNull()
        if (isDefault != null) {
            runCatching { broadcastHubStatus(isDefault, current) }
        }
    }

    /**
     * One socket's lifetime: a fresh state machine, a fresh sync
     * engine, a 10 s auth watchdog, then the frame loop. Binary frames
     * are ignored — the protocol is JSON text. Any socket error just
     * ends the session; Ktor logs its own detail.
     */
    private suspend fun handleSession(
        session: WebSocketServerSession,
        hubId: String,
        hubName: String,
    ) {
        val engine = SyncEngine(
            source = messageSource,
            parentScope = session,
            send = { text -> session.send(Frame.Text(text)) },
            wakelock = syncWakelock,
            callDialer = callDialer,
            noteSource = noteSource,
            e2eSource = e2eSource,
            // Round 72 — a `set_chat_background` the engine
            // applies is forwarded to every authenticated session
            // through the server's broadcast (the originator hears
            // its own frame back as an echo); without it a linked
            // device's pick would land on the hub only.
            broadcastFrame = { frame -> broadcast(frame) },
            stickerPackSource = stickerPackSource,
            directStateSource = directStateSource,
        )
        val handler = SyncSessionHandler(
            lookup = store,
            hubId = hubId,
            hubName = hubName,
            send = { text -> session.send(Frame.Text(text)) },
            close = { reason -> session.close(CloseReason(CloseReason.Codes.NORMAL, reason)) },
            engine = engine,
        )
        sessions[handler] = Unit
        val authTimeout = session.launch {
            delay(SyncProtocol.AUTH_TIMEOUT_MS)
            runCatching { handler.onAuthTimeout() }
        }
        try {
            for (frame in session.incoming) {
                if (frame is Frame.Text) {
                    val wasAuthenticated = handler.isAuthenticated
                    runCatching { handler.onText(frame.readText()) }
                        .onFailure { t ->
                            Timber.w(t, "SyncServer: session handler failed, closing")
                            runCatching { handler.drop("handler error") }
                        }
                    if (!wasAuthenticated && handler.isAuthenticated) {
                        authTimeout.cancel()
                        refreshConnected()
                        // A session that connects after the role
                        // changed missed the change push, and its
                        // sync may fail before `sync_started` (losing
                        // the role can also lose READ_SMS) — force the
                        // current status out so its warning is right
                        // from connect, not only after a clean sync.
                        refreshHubStatus(force = true)
                        // The start seed could not read (permission
                        // denied then): seed now that a session is
                        // live, so its first contact change diffs
                        // instead of seeding silently. No-op once
                        // seeded.
                        seedContactsSnapshot()
                    }
                }
            }
        } catch (t: Throwable) {
            Timber.d(t, "SyncServer: session ended")
        } finally {
            authTimeout.cancel()
            engine.stop()
            sessions.remove(handler)
            refreshConnected()
        }
    }

    private fun refreshConnected() {
        _connectedDeviceIds.value = sessions.keys.mapNotNull { it.deviceId }.toSet()
    }

    companion object {
        /** Start-failure diagnostic steps (§6 of the release investigation). */
        private const val STEP_IDENTITY = "identity"
        private const val STEP_ENGINE = "engine"
        private const val STEP_MDNS = "mdns"

        /** Grace period / hard timeout for the engine's stop. */
        private const val GRACE_PERIOD_MS = 500L
        private const val TIMEOUT_MS = 2_000L

        /** Slice 5 — the contact-change debounce: the re-check runs this long after the last tick. */
        private const val CONTACTS_DEBOUNCE_MS = 2_000L

        /**
         * Watchdog ticks between hub-role/tunnel safety re-checks:
         * 10 × 30 s = 5 minutes. The silence drop still runs every
         * tick; contacts never run on the watchdog at all.
         */
        private const val SAFETY_CHECK_EVERY_TICKS = 10L

        /**
         * The engine's configuration, shared by [SyncServer.start] and
         * [SyncEngineTlsTest] so the test boots the exact wiring the
         * app runs. TLS only: there is deliberately no plain-text
         * connector anywhere.
         *
         * HTTP/2 is off: Ktor enables it by default, which turns on
         * ALPN negotiation ("h2", "http/1.1") — and Netty's ALPN
         * engine kills the handshake at the finish line when the
         * client offers no ALPN extension, which our desktop client
         * doesn't (AssertionError in JdkAlpnSslEngine, seen on device
         * 2026-11-14). The sync protocol is one WebSocket over
         * HTTP/1.1, so H2 buys nothing.
         */
        internal fun configureEngine(
            config: NettyApplicationEngine.Configuration,
            identity: TlsIdentity,
            host: String = "0.0.0.0",
            port: Int = SyncProtocol.PORT,
        ) {
            config.enableHttp2 = false
            with(config) {
                sslConnector(
                    identity.keyStore,
                    identity.keyAlias,
                    { identity.keyPassword },
                    { identity.storePassword },
                ) {
                    this.host = host
                    this.port = port
                    enabledProtocols = SyncProtocol.TLS_PROTOCOLS
                }
            }
        }
    }
}
