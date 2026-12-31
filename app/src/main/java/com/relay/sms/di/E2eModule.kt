/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.di

import com.relay.sms.data.local.datastore.DataStoreGroupNameStore
import com.relay.sms.data.local.datastore.DataStoreGroupPresenceLastSeenStore
import com.relay.sms.data.local.datastore.DataStoreGroupReadReceiptStore
import com.relay.sms.data.local.datastore.DataStoreLastViewedStore
import com.relay.sms.data.local.datastore.DataStoreOwnProfileStore
import com.relay.sms.data.local.datastore.DataStorePeerProfileStore
import com.relay.sms.data.local.datastore.DataStorePresenceLastSeenStore
import com.relay.sms.data.local.datastore.GroupNameStore
import com.relay.sms.data.local.datastore.GroupPresenceLastSeenStore
import com.relay.sms.data.local.datastore.GroupReadReceiptStore
import com.relay.sms.data.local.datastore.LastViewedStore
import com.relay.sms.data.local.datastore.OwnProfileStore
import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.data.local.datastore.PresenceLastSeenStore
import com.relay.sms.direct.DirectMediaGateImpl
import com.relay.sms.domain.e2e.DirectMediaGate
import com.relay.sms.domain.e2e.E2eGroupSendGate
import com.relay.sms.domain.e2e.E2eMediaGate
import com.relay.sms.domain.e2e.E2eSendGate
import com.relay.sms.domain.e2e.GroupNameSyncGateway
import com.relay.sms.domain.e2e.RelayEvidenceSink
import com.relay.sms.e2e.E2eChunkRequestHandler
import com.relay.sms.e2e.E2eChunkResender
import com.relay.sms.e2e.E2eCrypto
import com.relay.sms.e2e.E2eDataSmsSender
import com.relay.sms.e2e.E2eDataSmsSenderImpl
import com.relay.sms.e2e.E2eFailureRecorder
import com.relay.sms.e2e.E2eGroupSessionManager
import com.relay.sms.e2e.E2eMediaGateImpl
import com.relay.sms.e2e.E2eSendManager
import com.relay.sms.e2e.GroupNameSyncGatewayImpl
import com.relay.sms.e2e.ImportedRelayEvidenceConnector
import com.relay.sms.e2e.PresenceSyncSink
import com.relay.sms.e2e.UnavailableE2eCrypto
import com.relay.sms.e2e.VodozemacCrypto
import com.relay.sms.sync.PresenceSyncForwarder
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import timber.log.Timber
import javax.inject.Singleton

/**
 * Hilt bindings for end-to-end encryption (design §4).
 *
 * The [E2eCrypto] provider returns a wrapper around a FRESH Account —
 * always [VodozemacCrypto.createNew], never `fromPickle`, even when a
 * stored pickle exists. The stored Account is loaded by
 * [com.relay.sms.e2e.E2eAccountManager.ensureAccount] (the single
 * place that unpickles it), which every E2E entry point calls before
 * any session work. Loading in the provider instead would unpickle
 * twice (once here, once in the manager — whose unpickle also closes
 * every live session), and would do blocking DAO + Keystore I/O at
 * provision time. The fresh-instance contract the manager relies on is
 * exactly this: `pickleAccount()` works on a never-unpickled wrapper,
 * so first E2E use persists the fresh identity with no separate
 * "create" call.
 *
 * The provider itself does no I/O and constructs nothing expensive —
 * but [E2eCrypto] still must only be resolved off the main thread
 * (every manager takes it as a `dagger.Lazy`): the first native call
 * loads `libvodozemac.so`, and the Account load that follows does
 * Keystore + database I/O.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class E2eModule {

    @Binds
    @Singleton
    abstract fun bindE2eSendGate(impl: E2eSendManager): E2eSendGate

    @Binds
    @Singleton
    abstract fun bindE2eDataSmsSender(impl: E2eDataSmsSenderImpl): E2eDataSmsSender

    /** Round 48 — the media-encryption gate for the MMS use cases. */
    @Binds
    @Singleton
    abstract fun bindE2eMediaGate(impl: E2eMediaGateImpl): E2eMediaGate

    /** Direct media (flags3 bit 2) for the 1:1 media use cases. */
    @Binds
    @Singleton
    abstract fun bindDirectMediaGate(impl: DirectMediaGateImpl): DirectMediaGate

    /** Round 49 — the encrypted-group gate for the group send path. */
    @Binds
    @Singleton
    abstract fun bindE2eGroupSendGate(impl: E2eGroupSessionManager): E2eGroupSendGate

    /**
     * Chunk recovery — the missing-chunk responder: the receive
     * path depends on the [E2eChunkRequestHandler] seam only
     * (as a `dagger.Lazy`, so the resender's send-path graph is
     * never resolved on the fragment path), and this binds it
     * to the retained-transfer resender.
     */
    @Binds
    @Singleton
    abstract fun bindE2eChunkRequestHandler(impl: E2eChunkResender): E2eChunkRequestHandler

    /**
     * Round 69 — the persisted last-seen timestamps: the presence
     * manager's store, bound to the small DataStore file so the
     * timestamps survive restarts and install-overs. It lives
     * here, not in `RepositoryModule` — that module is at
     * Detekt's `TooManyFunctions` ceiling (35), and one more
     * binding trips it.
     */
    @Binds
    @Singleton
    abstract fun bindPresenceLastSeenStore(impl: DataStorePresenceLastSeenStore): PresenceLastSeenStore

    /**
     * The per-member group last-seen timestamps: the presence
     * manager's group store, bound to the small DataStore file
     * so each member's "Last seen …" survives restarts and
     * install-overs, like the 1:1 timestamps above. Lives
     * here, next to the last-seen binding (same reason:
     * `RepositoryModule` is at Detekt's `TooManyFunctions`
     * ceiling).
     */
    @Binds
    @Singleton
    abstract fun bindGroupPresenceLastSeenStore(
        impl: DataStoreGroupPresenceLastSeenStore,
    ): GroupPresenceLastSeenStore

    /**
     * Round 73 — the "last viewed this thread" timestamps: the
     * thread ViewModel's store (recorded when VIEWING goes
     * out) and the boot responder's store (reported in the
     * boot answer), bound to the small DataStore file so the
     * timestamps survive restarts and install-overs. Lives
     * here, next to the last-seen binding (same reason:
     * `RepositoryModule` is at Detekt's `TooManyFunctions`
     * ceiling).
     */
    @Binds
    @Singleton
    abstract fun bindLastViewedStore(impl: DataStoreLastViewedStore): LastViewedStore

    /**
     * Round 69 — the per-member group read state: the handshake
     * handler's store, bound to the small DataStore file so each
     * member's "read up to" watermark survives restarts and
     * install-overs. Lives here, next to the last-seen binding
     * (same reason: `RepositoryModule` is at Detekt's
     * `TooManyFunctions` ceiling).
     */
    @Binds
    @Singleton
    abstract fun bindGroupReadReceiptStore(impl: DataStoreGroupReadReceiptStore): GroupReadReceiptStore

    /**
     * Round 71 — the group-name last-writer-wins state: the
     * handshake handler's and the group-name sender's store,
     * bound to the small DataStore file so each group's winning
     * rename survives restarts and install-overs. Lives here,
     * next to the last-seen and group-read-receipt bindings
     * (same reason: `RepositoryModule` is at Detekt's
     * `TooManyFunctions` ceiling).
     */
    @Binds
    @Singleton
    abstract fun bindGroupNameStore(impl: DataStoreGroupNameStore): GroupNameStore

    /**
     * Round 74 — the own profile (Settings → Profile / My
     * Avatar): the display name + avatar hash, bound to the
     * small DataStore file so the profile survives restarts
     * and install-overs. Lives here, next to the group-name
     * binding (same reason: `RepositoryModule` is at Detekt's
     * `TooManyFunctions` ceiling).
     */
    @Binds
    @Singleton
    abstract fun bindOwnProfileStore(impl: DataStoreOwnProfileStore): OwnProfileStore

    /**
     * Round 74 — the peer profiles pushed by other Relay
     * users: the per-peer last-writer-wins state, bound to
     * the small DataStore file so each peer's winning profile
     * survives restarts and install-overs. Lives here, next
     * to the own-profile binding.
     */
    @Binds
    @Singleton
    abstract fun bindPeerProfileStore(impl: DataStorePeerProfileStore): PeerProfileStore

    /**
     * Round 71 — the group-name broadcast gateway: the rename
     * use case's seam, bound to the sender-backed
     * implementation. Lives here, next to the store bindings.
     */
    @Binds
    @Singleton
    abstract fun bindGroupNameSyncGateway(impl: GroupNameSyncGatewayImpl): GroupNameSyncGateway

    /**
     * Round 69 — the hub's peer-presence forward to linked devices
     * (SYNC_PROTOCOL.md, `presence`): the mirror of the typing
     * binding — the E2E receive path depends on the
     * [PresenceSyncSink] seam only, and this binds it to the
     * server-backed forwarder, with the same no-cycle shape.
     * Lives here, next to the last-seen and group-read-receipt
     * bindings (same reason: `RepositoryModule` is at Detekt's
     * `TooManyFunctions` ceiling).
     */
    @Binds
    @Singleton
    abstract fun bindPresenceSyncSink(impl: PresenceSyncForwarder): PresenceSyncSink

    /**
     * Invite/marker evidence spotted on SMS import: the importer
     * (`:data`) reports sender addresses through this port and the
     * connector schedules the delayed auto-connect.
     */
    @Binds
    @Singleton
    abstract fun bindRelayEvidenceSink(
        impl: ImportedRelayEvidenceConnector,
    ): RelayEvidenceSink

    companion object {

        /**
         * The crypto backend: one wrapper around a fresh Account (see
         * the class KDoc for why it is never pre-unpickled here).
         * `@Singleton`: the wrapper owns the Account and the live
         * session cache, and must be shared by every E2E manager.
         *
         * A native-load failure must never escape provisioning: the
         * first `Account()` loads `libvodozemac.so`, and a load
         * failure is an [UnsatisfiedLinkError] — an `Error`, not an
         * `Exception` — which sailed through every `runCatching` on
         * the E2E paths and crashed the app when the Settings
         * Encryption screen resolved this provider on the main thread
         * (round 37: R8 had stripped the uncalled JNI bindings, so
         * `JNI_OnLoad` returned `JNI_ERR`). Catch `Throwable` and
         * degrade to [UnavailableE2eCrypto]: every crypto operation
         * then throws `E2eCryptoException`, which every E2E entry
         * point already handles, so encryption is simply unavailable
         * instead of a crash.
         *
         * The failure is also recorded in the local error log
         * ([E2eFailureRecorder]): a silent degradation left the
         * round-38 device test with a missing fingerprint and no
         * trace of why, so the next failure must be visible in
         * Settings → Advanced. The recorder dedupes against the
         * settings screen's record of the same cause.
         */
        @Provides
        @Singleton
        fun provideE2eCrypto(recorder: E2eFailureRecorder): E2eCrypto {
            return try {
                VodozemacCrypto.createNew()
            } catch (t: Throwable) {
                Timber.w(t, "E2E: native crypto library failed to load; encryption unavailable")
                recorder.record("e2e-native-load", t)
                UnavailableE2eCrypto(t)
            }
        }
    }
}
