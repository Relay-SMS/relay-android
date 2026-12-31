/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import com.relay.sms.R
import com.relay.sms.data.local.db.entity.E2ePeerEntity
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.domain.model.Message
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.system.notifications.IncomingMessageNotifier
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk

/**
 * Shared harness for the E2eReceiveManager receive-path tests (split out of
 * E2eReceiveManagerTest in round 70 — that file crossed Detekt's LargeClass
 * threshold (600 lines). The constants, the throwing crypto, and the harness
 * live here once; E2eReceiveManagerTest and E2eReceiveManagerPlainTest share them.
 */
internal const val RECV_BOB = "+33612345678"
internal const val RECV_CONV_ID = 11L
internal const val RECV_NOW = 1_800_000_000_000L
internal const val RECV_MSG_ID = "a1b2c3"
internal const val RECV_MEDIA_FILE_ID = "0123456789abcdef"
internal val RECV_MEDIA_KEY_JSON: String = E2eMediaKeyMessage.encode(
    E2eMediaKeyMessage.MediaKey(
        id = RECV_MEDIA_FILE_ID,
        key = ByteArray(32) { it.toByte() },
        mime = "image/jpeg",
        sizeBytes = 12_345L,
        sha256Hex = "ab".repeat(32),
        fileName = "photo.jpg",
    ),
)
internal val RECV_MEDIA_KEY = E2eWireFormat.PayloadType.MEDIA_KEY

/** A crypto that throws when decrypting with [failingSessionId] (a corrupt current session). */
internal class ThrowingForSession(
    private val delegate: E2eCrypto,
    var failingSessionId: String? = null,
) : E2eCrypto by delegate {
    override fun decrypt(sessionId: String, message: EncryptedMessage): ByteArray {
        if (sessionId == failingSessionId) {
            throw E2eCryptoException("simulated corrupt session")
        }
        return delegate.decrypt(sessionId, message)
    }
}

internal class E2eReceiveManagerHarness(
    cryptoOverride: E2eCrypto? = null,
    // Round 59 — the client-mode fragment gate: the settings
    // decide the mode, the recorder takes the drop line. Both
    // default to null (hub behavior, no log), like the manager.
    settings: AppSettingsSource? = null,
    recorder: E2eFailureRecorder? = null,
    // Round 67 — the media-key request responder: the
    // MEDIA_KEY_REQUEST test passes a mock; the rest default
    // to null (requests dropped), like the manager.
    mediaKeyRequester: E2eMediaKeyRequester? = null,
    // Round 71 — the key-arrival caption restore: the
    // media-caption test passes a mock; the rest default to
    // null (no restore), like the manager.
    captionRestorer: E2eMediaCaptionRestorer? = null,
    // Last-seen on receipt: the last-seen test passes a real
    // manager; the rest default to null (no stamp), like the
    // production manager.
    presenceManager: PresenceManager? = null,
    // Lost phone (Pro): the decrypted-text trigger test passes a
    // mock manager; the rest default to null (no trigger check),
    // like the production manager's nullable deps.
    lostPhoneManager: com.relay.sms.lostphone.LostPhoneManager? = null,
) {
    val aliceCrypto = FakeE2eCrypto("alice")
    val bobCrypto = FakeE2eCrypto("bob")
    val bob2Crypto = FakeE2eCrypto("bob2")

    /** The crypto the receive path uses (a throwing wrapper for the fallback test). */
    val crypto: E2eCrypto = cryptoOverride ?: aliceCrypto

    val fragmentDao = FakeE2eFragmentDao()
    val peerDao = FakeE2ePeerDao()
    val sessionDao = FakeE2eSessionDao()
    val accountDao = FakeE2eAccountDao()
    val noticeDao = FakeE2eNoticeDao()

    val mirror = mockk<ConversationMirror>()
    val messageDao = mockk<com.relay.sms.data.local.db.dao.MessageDao>()
    val conversationRepo = mockk<ConversationRepository>()
    val notifier = mockk<IncomingMessageNotifier>()
    val probeManager = mockk<E2eProbeManager>()
    val handshakeHandler = mockk<E2eHandshakeHandler>()

    // Round 48 — relaxed: the declaration is best-effort and
    // invisible to the existing assertions.
    val mediaCapability = mockk<E2eMediaCapabilityManager>(relaxed = true)

    // Round 48 — a REAL store over the fake DAO (like the
    // fragment/peer stores above): the RECV_MEDIA_KEY tests assert
    // on the stored rows.
    val mediaKeyDao = FakeE2eMediaKeyDao()
    val mediaKeys = E2eMediaKeyStore(mediaKeyDao)

    // Round 49 — relaxed: the group branches are covered by
    // the group receive tests, not here.
    val groupSessions = mockk<E2eGroupSessionManager>(relaxed = true)
    val context = mockk<Context>()

    val peers = E2ePeerRepository(peerDao)
    val sessions = E2eSessionStore(sessionDao, crypto, fakeKeyManager())
    val accountManager = E2eAccountManager(accountDao, crypto, fakeKeyManager())
    val decryptor = E2eSessionDecryptor(lazyOf(crypto), lazyOf(sessions), lazyOf(accountManager))

    val manager = E2eReceiveManager(
        fragments = E2eFragmentStore(fragmentDao),
        peers = peers,
        decryptor = decryptor,
        notices = E2eNoticeStore(noticeDao),
        mirror = mirror,
        messageDao = messageDao,
        activityDeps = PeerActivityDeps(
            typingManager = null,
            conversationRepo = conversationRepo,
            typingSyncSink = null,
            presenceManager = presenceManager,
            presenceSyncSink = null,
        ),
        notifier = notifier,
        probeManager = probeManager,
        handshakeHandler = handshakeHandler,
        mediaCapability = mediaCapability,
        mediaKeys = mediaKeys,
        groupSessions = groupSessions,
        context = context,
        settings = settings,
        recorder = recorder,
        mediaKeyRequester = mediaKeyRequester,
        captionRestorer = captionRestorer,
        lostPhoneManager = lostPhoneManager?.let { dagger.Lazy { it } },
    )

    private var nextMsgId = 100L

    init {
        coEvery { mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            ConversationMirror.IncomingInsert(nextMsgId++, duplicate = false)
        }
        coEvery { mirror.applyIncomingReaction(any(), any(), any(), any(), any(), any(), any()) } returns null
        // Round 68 — a folded E2E reaction writes its sentinel.
        coEvery { mirror.upsertReactionSentinel(any(), any(), any()) } just Runs
        coEvery { messageDao.markDecryptFailed(any(), any()) } just Runs
        // Default: no encrypted message ever went out on this session
        // (the round-47 guard's never-sent path); tests that need a
        // first send re-stub this per test.
        coEvery { messageDao.firstOutgoingEncryptedSince(any(), any()) } returns null
        // Round 70 — default: the peer never sent encrypted here, so
        // the flap guard's veto never fires; tests that need a recent
        // encrypted message re-stub this per test.
        coEvery { messageDao.newestEncryptedIncomingDate(any()) } returns 0
        // Default: the just-arrived plain text is the first of its
        // streak (the round-48 override needs 3 to fire).
        coEvery { messageDao.countPlainIncomingSinceLastEncrypted(any(), any()) } returns 1
        coEvery { conversationRepo.findOneToOneConversationId(any()) } returns null
        coEvery { conversationRepo.findMessageForResend(any()) } answers {
            messageInConv(firstArg())
        }
        coEvery { notifier.notifyIncoming(any(), any(), any(), any()) } just Runs
        coEvery { handshakeHandler.retryDecryptFailed(any()) } returns 0
        every { probeManager.reprobeAfterDecryptFailure(any(), any()) } just Runs
        every { probeManager.reprobeAfterPeerLeft(any(), any()) } just Runs
        every { context.getString(R.string.e2e_decrypt_failed_notif) } returns
            "This message couldn't be decrypted."
        every {
            context.getString(R.string.reaction_notif_body_with_preview, any(), any())
        } returns "reaction"
        every { context.getString(R.string.reaction_notif_body_no_preview, any()) } returns
            "reaction"
    }

    private fun messageInConv(id: Long) = Message(
        id = id,
        conversationId = RECV_CONV_ID,
        address = RECV_BOB,
        body = "",
        type = Message.Type.SMS,
        direction = Message.Direction.INCOMING,
        date = RECV_NOW,
        dateSent = null,
        read = false,
        starred = false,
        status = Message.Status.RECEIVED,
        errorCode = null,
        attachmentsCount = 0,
        subId = null,
        scheduledAt = null,
    )

    /**
     * Bob encrypts [plaintext] on his outbound session to alice
     * (created on first use) and returns the fragment strings.
     */
    fun bobFragments(
        plaintext: String,
        bob: FakeE2eCrypto = bobCrypto,
        payloadType: E2eWireFormat.PayloadType = E2eWireFormat.PayloadType.TEXT,
        messageId: String = RECV_MSG_ID,
    ): List<String> {
        val sessionId = bobSessions.getOrPut(bob) {
            // Handing a key out empties the pool (vodozemac marks
            // the whole unpublished batch published): top it up
            // first so a second bob still finds a key.
            aliceCrypto.generateOneTimeKeys()
            val otk = aliceCrypto.nextOneTimeKey() ?: error("alice has no one-time key")
            bob.createOutboundSession(aliceCrypto.identityKeys().curve25519, otk)
        }
        val encrypted = bob.encrypt(sessionId, plaintext.toByteArray(Charsets.UTF_8))
        return E2eWireFormat.encode(messageId, encrypted, payloadType)
    }

    private val bobSessions = mutableMapOf<FakeE2eCrypto, String>()

    /** Feeds every fragment string of a set through the manager, in order. */
    suspend fun feed(
        fragments: List<String>,
        subId: Int? = 3,
        // Round 70 — repair-fed: the manager mints no placeholder
        // on a decrypt failure (the set is old, not a new message).
        fromRepair: Boolean = false,
        // Message date; defaults to now (fresh). A stale date
        // exercises the rescue freshness gate (2026-12-17).
        dateMs: Long = RECV_NOW,
    ) {
        for (text in fragments) {
            val fragment = E2eWireFormat.parseFragment(text)
                ?: error("not a fragment: $text")
            manager.handleFragment(
                RECV_BOB,
                fragment,
                "content://sms/1",
                dateMs,
                subId,
                RECV_NOW,
                fromRepair,
            )
        }
    }

    /** Seeds bob as an ENCRYPTED peer (verified when asked). */
    fun seedEncryptedPeer(verified: Boolean = false, updatedAt: Long = RECV_NOW) {
        peerDao.peers[RECV_BOB] = E2ePeerEntity(
            address = RECV_BOB,
            state = E2ePeerState.ENCRYPTED,
            verified = verified,
            updatedAt = updatedAt,
        )
    }

    /**
     * Round 48 — seeds bob ENCRYPTED with our first encrypted send
     * 10 minutes ago: inside the grace window, so a plain SMS only
     * fires the fallback via the consecutive-plain override.
     */
    fun seedGracePeer() {
        seedEncryptedPeer(verified = true, updatedAt = RECV_NOW - 2 * E2eReceiveManager.DEACTIVATED_GRACE_MS)
        coEvery { messageDao.firstOutgoingEncryptedSince(any(), any()) } returns
            RECV_NOW - 10 * 60 * 1000L
    }
}
