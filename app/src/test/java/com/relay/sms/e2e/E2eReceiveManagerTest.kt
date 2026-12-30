/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.repository.ConversationMirror
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * The ciphertext receive path (design §3.5): fragment reassembly,
 * pre-key inbound, fallback decrypt, placeholders, reaction folding,
 * and media-key receive. The plain-body / fallback tests live in
 * E2eReceiveManagerPlainTest; the harness lives in E2eReceiveManagerHarness.
 *
 * Two [FakeE2eCrypto] parties ("alice" = us, "bob" = the peer); the
 * stores are the real ones over in-memory fake DAOs. The mirror,
 * notifier, and probe manager are mocked: what lands in Room and what
 * notifies is asserted on the mocks.
 *
 * Every test ends with a void assertion — JUnit silently skips a `@Test`
 * whose `runTest` body returns a value.
 */
class E2eReceiveManagerTest {
    // ──────────────────────────── Reassembly + decrypt ────────────────────────────

    @Test
    fun `a pre-key message establishes the session and inserts one decrypted message`() = runTest {
        val harness = E2eReceiveManagerHarness()

        harness.feed(harness.bobFragments("hello alice"))

        // One message, decrypted, encrypted-flagged.
        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = "hello alice",
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
        // The peer flipped to ENCRYPTED with the one-time ACTIVATED notice.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
        assertThat(harness.noticeDao.notices).hasSize(1)
        assertThat(harness.noticeDao.notices.single().kind).isEqualTo(E2eNoticeKind.ACTIVATED)
        // The fragment rows are gone, the user is notified with plaintext.
        assertThat(harness.fragmentDao.fragments).isEmpty()
        coVerify(exactly = 1) {
            harness.notifier.notifyIncoming(RECV_BOB, "hello alice", 100L, RECV_CONV_ID)
        }
        // A new session means kept ciphertext gets retried.
        coVerify(exactly = 1) { harness.handshakeHandler.retryDecryptFailed(RECV_BOB) }
    }

    @Test
    fun `a later normal message decrypts with the current session`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.feed(harness.bobFragments("first"))
        harness.noticeDao.notices.clear()

        harness.feed(harness.bobFragments("second", messageId = "d4e5f6"))

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = "second",
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
        // No new session, no new notice, no retry.
        assertThat(harness.noticeDao.notices).isEmpty()
        coVerify(exactly = 1) { harness.handshakeHandler.retryDecryptFailed(RECV_BOB) }
    }

    // ──────── Round 59: client-mode fragment gate ────────

    @Test
    fun `a fragment in client mode is dropped before any state changes`() = runTest {
        val settings = mockk<AppSettingsSource>()
        coEvery { settings.hydratedOrNull() } returns AppSettings(mode = DeviceMode.CLIENT)
        val recorder = mockk<E2eFailureRecorder>(relaxed = true)
        val harness = E2eReceiveManagerHarness(settings = settings, recorder = recorder)

        harness.feed(harness.bobFragments("hello alice"))

        // Nothing stored, nothing inserted, no session, no notice, no notify.
        assertThat(harness.fragmentDao.fragments).isEmpty()
        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        assertThat(harness.peerDao.peers[RECV_BOB]).isNull()
        assertThat(harness.noticeDao.notices).isEmpty()
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
        verify(exactly = 1) {
            recorder.recordEvent(
                "e2e-fragment-client-mode",
                "RLY1 fragment from $RECV_BOB swallowed in client mode; no identity provisioned.",
            )
        }
    }

    @Test
    fun `a fragment in hub mode still decrypts when settings are present`() = runTest {
        val settings = mockk<AppSettingsSource>()
        coEvery { settings.hydratedOrNull() } returns AppSettings(mode = DeviceMode.HUB)
        val harness = E2eReceiveManagerHarness(settings = settings)

        harness.feed(harness.bobFragments("hello alice"))

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = "hello alice",
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
    }

    @Test
    fun `out-of-order fragments with duplicates reassemble into one message`() = runTest {
        val harness = E2eReceiveManagerHarness()
        val fragments = harness.bobFragments("x".repeat(300))
        assertThat(fragments.size).isGreaterThan(2)
        val shuffled = listOf(
            fragments[2],
            fragments[0],
            fragments[1],
            fragments[1],
            fragments[2],
        ) + fragments.drop(3)

        harness.feed(shuffled)

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = "x".repeat(300),
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
        assertThat(harness.fragmentDao.fragments).isEmpty()
    }

    @Test
    fun `an incomplete set inserts nothing and keeps its fragments`() = runTest {
        val harness = E2eReceiveManagerHarness()
        val fragments = harness.bobFragments("x".repeat(300))

        harness.feed(fragments.dropLast(1))

        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
        assertThat(harness.fragmentDao.fragments).hasSize(fragments.size - 1)
    }

    @Test
    fun `a re-sent set after success inserts no duplicate`() = runTest {
        val harness = E2eReceiveManagerHarness()
        val fragments = harness.bobFragments("hello alice")

        harness.feed(fragments)
        harness.feed(fragments)

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
    }

    // ──────────────────────────── Fallback decrypt ────────────────────────────

    @Test
    fun `a corrupt current session falls back to the older session`() = runTest {
        val throwing = ThrowingForSession(FakeE2eCrypto("alice"))
        val harness = E2eReceiveManagerHarness(cryptoOverride = throwing)
        // Session 1: bob's first install.
        harness.feed(harness.bobFragments("from bob 1", messageId = "111111"))
        val session1 = harness.sessions.currentSessionId(RECV_BOB)
        // Session 2: bob's reinstall — current, session 1 a fallback.
        harness.feed(harness.bobFragments("from bob 2", bob = harness.bob2Crypto, messageId = "222222"))
        val session2 = harness.sessions.currentSessionId(RECV_BOB)
        assertThat(session2).isNotEqualTo(session1)
        // Now the current session is corrupt: decrypt throws on it.
        throwing.failingSessionId = session2

        // A late NORMAL message on session 1 (bob's old install).
        harness.feed(harness.bobFragments("late on session 1", messageId = "333333"))

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = "late on session 1",
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
    }

    // ──────────────────────────── Placeholders ────────────────────────────

    @Test
    fun `an undecryptable message becomes a silent placeholder and triggers a re-probe`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // A NORMAL message for a session alice never saw: bob encrypts
        // twice (pre-key, then normal) and only the normal half arrives.
        val otk = harness.aliceCrypto.nextOneTimeKey()!!
        val bobSession = harness.bobCrypto.createOutboundSession(
            harness.aliceCrypto.identityKeys().curve25519,
            otk,
        )
        harness.bobCrypto.encrypt(bobSession, "unseen pre-key".toByteArray(Charsets.UTF_8))
        val normal = harness.bobCrypto.encrypt(bobSession, "undecryptable".toByteArray(Charsets.UTF_8))
        assertThat(normal.type).isEqualTo(OlmMessageType.NORMAL)
        val fragments = E2eWireFormat.encode(RECV_MSG_ID, normal, E2eWireFormat.PayloadType.TEXT)

        harness.feed(fragments)

        // A placeholder row: empty body, encrypted, decrypt-failed with
        // the ciphertext kept for a later retry.
        val bodySlot = slot<String>()
        val cipherSlot = slot<String>()
        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = capture(bodySlot),
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
                // Round 68 — a placeholder inserts read: it is
                // content the user cannot read, so it never badges.
                read = true,
            )
        }
        assertThat(bodySlot.captured).isEmpty()
        coVerify(exactly = 1) { harness.messageDao.markDecryptFailed(100L, capture(cipherSlot)) }
        assertThat(cipherSlot.captured).isNotEmpty()
        // Round 67 — silent: the placeholder is written, but it
        // never notifies (the message is unrecoverable either way,
        // so the popup was pure noise). The re-probe still goes
        // out (the peer probably reinstalled).
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
        verify(exactly = 1) { harness.probeManager.reprobeAfterDecryptFailure(RECV_BOB, 3) }
        // And it does not count as recovered.
        assertThat(harness.manager.isSetProcessed(RECV_BOB, RECV_MSG_ID)).isFalse()
        assertThat(harness.fragmentDao.fragments).isEmpty()
    }

    @Test
    fun `a media key request hands off to the requester, silently`() = runTest {
        val requester = mockk<E2eMediaKeyRequester>()
        coEvery { requester.onMediaKeyRequestReceived(any(), any(), any(), any()) } just Runs
        val harness = E2eReceiveManagerHarness(mediaKeyRequester = requester)
        val requestJson = E2eMediaKeyRequestMessage.encode(RECV_MEDIA_FILE_ID)

        harness.feed(
            harness.bobFragments(
                requestJson,
                payloadType = E2eWireFormat.PayloadType.MEDIA_KEY_REQUEST,
            ),
        )

        // The request is a control message: no thread message, no
        // notification, no placeholder — just the handoff.
        coVerify(exactly = 1) {
            requester.onMediaKeyRequestReceived(RECV_BOB, requestJson, 3, RECV_NOW)
        }
        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
        coVerify(exactly = 0) { harness.messageDao.markDecryptFailed(any(), any()) }
        verify(exactly = 0) { harness.probeManager.reprobeAfterDecryptFailure(any(), any()) }
    }

    @Test
    fun `a successfully decrypted set counts as processed`() = runTest {
        val harness = E2eReceiveManagerHarness()

        harness.feed(harness.bobFragments("hello alice"))

        assertThat(harness.manager.isSetProcessed(RECV_BOB, RECV_MSG_ID)).isTrue()
    }

    @Test
    fun `a malformed payload becomes a placeholder`() = runTest {
        val harness = E2eReceiveManagerHarness()
        val garbage = Base64.getEncoder().encodeToString("garbage, not a payload".toByteArray())
        val fragmentText = "RLY1:$RECV_MSG_ID:01/01:$garbage"

        harness.feed(listOf(fragmentText))

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = "",
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
                // Round 68 — a placeholder inserts read, never badging.
                read = true,
            )
        }
        coVerify(exactly = 1) { harness.messageDao.markDecryptFailed(any(), any()) }
        // Round 67 — silent like any other decrypt failure.
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
        verify(exactly = 1) { harness.probeManager.reprobeAfterDecryptFailure(RECV_BOB, 3) }
    }

    // ──────────────────── Repair-fed decrypt failures (round 70) ────────────────────
    // The live path still mints a placeholder for both failures above
    // (feed() defaults fromRepair to false). The repair re-feeds OLD
    // sets on every cold start until its once-flag is set, so a
    // repair-fed failure must not mint a bubble for a message that
    // never arrived — and since 2026-12-17 it must not re-probe
    // either: the repair re-feeds unmirrored old sets on every
    // resume, and one rescue probe per peer per pass was
    // hundreds of automatic SMS a day.

    @Test
    fun `a repair-fed undecryptable message creates no placeholder and does not re-probe`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // Same setup as the live placeholder test above: a NORMAL
        // message for a session alice never saw.
        val otk = harness.aliceCrypto.nextOneTimeKey()!!
        val bobSession = harness.bobCrypto.createOutboundSession(
            harness.aliceCrypto.identityKeys().curve25519,
            otk,
        )
        harness.bobCrypto.encrypt(bobSession, "unseen pre-key".toByteArray(Charsets.UTF_8))
        val normal = harness.bobCrypto.encrypt(bobSession, "undecryptable".toByteArray(Charsets.UTF_8))
        assertThat(normal.type).isEqualTo(OlmMessageType.NORMAL)
        val fragments = E2eWireFormat.encode(RECV_MSG_ID, normal, E2eWireFormat.PayloadType.TEXT)

        harness.feed(fragments, fromRepair = true)

        // No row at all: no placeholder bubble, no kept ciphertext.
        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { harness.messageDao.markDecryptFailed(any(), any()) }
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
        // And no rescue re-probe: background repair of old sets
        // never emits automatic traffic.
        verify(exactly = 0) { harness.probeManager.reprobeAfterDecryptFailure(any(), any()) }
        // And it does not count as recovered.
        assertThat(harness.manager.isSetProcessed(RECV_BOB, RECV_MSG_ID)).isFalse()
        assertThat(harness.fragmentDao.fragments).isEmpty()
    }

    @Test
    fun `a repair-fed malformed payload creates no placeholder and does not re-probe`() = runTest {
        val harness = E2eReceiveManagerHarness()
        val garbage = Base64.getEncoder().encodeToString("garbage, not a payload".toByteArray())
        val fragmentText = "RLY1:$RECV_MSG_ID:01/01:$garbage"

        harness.feed(listOf(fragmentText), fromRepair = true)

        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { harness.messageDao.markDecryptFailed(any(), any()) }
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
        verify(exactly = 0) { harness.probeManager.reprobeAfterDecryptFailure(any(), any()) }
    }

    @Test
    fun `a repair-fed message that decrypts inserts locally and sends nothing`() = runTest {
        // Zero-SMS repair (2026-12-17, Kristin): the missed
        // message is recovered, but the background pass must
        // not announce capability/profile or probe — those
        // wait for the next live contact point.
        val harness = E2eReceiveManagerHarness()

        harness.feed(harness.bobFragments("missed while away"), fromRepair = true)

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                RECV_BOB,
                "missed while away",
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        }
        coVerify(exactly = 0) { harness.mediaCapability.announceNow(any(), any(), any()) }
        coVerify(exactly = 0) { harness.mediaCapability.announceIfNeeded(any(), any(), any()) }
        verify(exactly = 0) { harness.probeManager.reprobeAfterDecryptFailure(any(), any()) }
        assertThat(harness.manager.isSetProcessed(RECV_BOB, RECV_MSG_ID)).isTrue()
    }

    @Test
    fun `a stale live undecryptable message shows a placeholder but does not re-probe`() = runTest {
        val harness = E2eReceiveManagerHarness()
        val garbage = Base64.getEncoder().encodeToString("garbage, not a payload".toByteArray())
        val fragmentText = "RLY1:$RECV_MSG_ID:01/01:$garbage"

        // Sent two days ago, surfacing only now (carrier
        // redelivery / restored inbox): the placeholder still
        // shows, but no rescue probe emits on app open — the
        // thread-open rescue heals it instead (2026-12-17).
        harness.feed(
            listOf(fragmentText),
            dateMs = RECV_NOW - 2 * 24 * 60 * 60 * 1000L,
        )

        coVerify(exactly = 1) { harness.messageDao.markDecryptFailed(any(), any()) }
        verify(exactly = 0) { harness.probeManager.reprobeAfterDecryptFailure(any(), any()) }
    }

    @Test
    fun `an undecryptable internal payload creates no placeholder but still re-probes`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // A NORMAL media-key message for a session alice never
        // saw: the session is desynced, but a media key has no
        // bubble of its own — no phantom "couldn't be
        // decrypted" row (and no phantom conversation preview).
        // The rescue re-probe still fires.
        val otk = harness.aliceCrypto.nextOneTimeKey()!!
        val bobSession = harness.bobCrypto.createOutboundSession(
            harness.aliceCrypto.identityKeys().curve25519,
            otk,
        )
        harness.bobCrypto.encrypt(bobSession, "unseen pre-key".toByteArray(Charsets.UTF_8))
        val normal = harness.bobCrypto.encrypt(bobSession, "key".toByteArray(Charsets.UTF_8))
        assertThat(normal.type).isEqualTo(OlmMessageType.NORMAL)
        val fragments = E2eWireFormat.encode(
            RECV_MSG_ID,
            normal,
            E2eWireFormat.PayloadType.MEDIA_KEY,
        )

        harness.feed(fragments)

        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { harness.messageDao.markDecryptFailed(any(), any()) }
        verify(exactly = 1) { harness.probeManager.reprobeAfterDecryptFailure(RECV_BOB, 3) }
    }

    // ──────────────────────────── Encrypted reactions ────────────────────────────

    @Test
    fun `an encrypted reaction folds onto its target`() = runTest {
        val harness = E2eReceiveManagerHarness()
        coEvery {
            harness.mirror.applyIncomingReaction(any(), any(), any(), any(), any(), any(), any())
        } returns ConversationMirror.ReactionApplied(
            conversationId = RECV_CONV_ID,
            targetMessageId = 55L,
            targetBody = "Hello",
        )

        harness.feed(
            harness.bobFragments(
                "Reacted ❤️ to «Hello»",
                payloadType = E2eWireFormat.PayloadType.REACTION,
            ),
        )

        // No bubble: the reaction folded.
        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) {
            harness.mirror.applyIncomingReaction(
                address = RECV_BOB,
                emoji = "❤️",
                bodyPrefix = "Hello",
                kind = any(),
                wasTruncated = false,
                isRemoval = false,
                reactionDateMs = RECV_NOW,
            )
        }
        // Round 68 — the folded E2E reaction writes its sentinel,
        // so the repair's URI-based dedup recognises it as handled
        // and never re-feeds + re-notifies it.
        coVerify(exactly = 1) {
            harness.mirror.upsertReactionSentinel(RECV_BOB, "content://sms/1", RECV_NOW)
        }
        coVerify(exactly = 1) { harness.notifier.notifyIncoming(RECV_BOB, "reaction", 55L, RECV_CONV_ID) }
    }

    @Test
    fun `a re-fed encrypted reaction folds silently but still writes its sentinel`() = runTest {
        val harness = E2eReceiveManagerHarness()
        coEvery {
            harness.mirror.applyIncomingReaction(any(), any(), any(), any(), any(), any(), any())
        } returns ConversationMirror.ReactionApplied(
            conversationId = RECV_CONV_ID,
            targetMessageId = 55L,
            targetBody = "Hello",
            // Round 70 — the repair re-fed a fragment set whose
            // reaction was folded before round 68 (no sentinel):
            // the badge is already on the target.
            wasAlreadyPresent = true,
        )

        harness.feed(
            harness.bobFragments(
                "Reacted ❤️ to «Hello»",
                payloadType = E2eWireFormat.PayloadType.REACTION,
            ),
        )

        // No bubble: the reaction folded.
        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        // No notification for a re-fold — but the sentinel IS
        // written, so the next repair run skips the set.
        coVerify(exactly = 0) { harness.notifier.notifyIncoming(any(), any(), any(), any()) }
        coVerify(exactly = 1) {
            harness.mirror.upsertReactionSentinel(RECV_BOB, "content://sms/1", RECV_NOW)
        }
    }

    @Test
    fun `an encrypted reaction with no target becomes a message`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // applyIncomingReaction returns null (the default stub): no fold.

        harness.feed(
            harness.bobFragments(
                "Reacted ❤️ to «Hello»",
                payloadType = E2eWireFormat.PayloadType.REACTION,
            ),
        )

        coVerify(exactly = 1) {
            harness.mirror.upsertIncomingSmsResult(
                address = RECV_BOB,
                body = "Reacted ❤️ to «Hello»",
                date = RECV_NOW,
                telephonyUri = "content://sms/1",
                subId = 3,
                encrypted = true,
            )
        }
    }

    // ---- Round 48 — RECV_MEDIA_KEY messages ----

    @Test
    fun `a media key message is stored, with no message, notification or re-probe`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.feed(harness.bobFragments(RECV_MEDIA_KEY_JSON, payloadType = RECV_MEDIA_KEY))

        val stored = harness.mediaKeyDao.keys[RECV_MEDIA_FILE_ID]
        assertThat(stored).isNotNull()
        assertThat(stored!!.mime).isEqualTo("image/jpeg")
        assertThat(stored.size).isEqualTo(12_345L)
        assertThat(stored.sha256).isEqualTo("ab".repeat(32))
        assertThat(stored.name).isEqualTo("photo.jpg")
        // The key is invisible: no thread message, no notification,
        // no decrypt-failure placeholder, no re-probe.
        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            harness.notifier.notifyIncoming(any(), any(), any(), any())
        }
        coVerify(exactly = 0) { harness.messageDao.markDecryptFailed(any(), any()) }
        verify(exactly = 0) { harness.probeManager.reprobeAfterDecryptFailure(any(), any()) }
        assertThat(harness.noticeDao.notices).isEmpty()
        // The key still counts as a valid session message: the peer
        // flips to ENCRYPTED like any first pre-key message.
        assertThat(harness.peerDao.peers[RECV_BOB]?.state).isEqualTo(E2ePeerState.ENCRYPTED)
    }

    @Test
    fun `a malformed media key is dropped silently`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.feed(harness.bobFragments("not json at all", payloadType = RECV_MEDIA_KEY))

        assertThat(harness.mediaKeyDao.keys).isEmpty()
        coVerify(exactly = 0) {
            harness.mirror.upsertIncomingSmsResult(any(), any(), any(), any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            harness.notifier.notifyIncoming(any(), any(), any(), any())
        }
        coVerify(exactly = 0) { harness.messageDao.markDecryptFailed(any(), any()) }
        verify(exactly = 0) { harness.probeManager.reprobeAfterDecryptFailure(any(), any()) }
    }

    @Test
    fun `a media key with a short key is dropped silently`() = runTest {
        val harness = E2eReceiveManagerHarness()
        // 16 bytes after base64 — the contract is exactly 32.
        val shortKey = Base64.getEncoder().encodeToString(ByteArray(16))
        val json = """{"v":1,"id":"$RECV_MEDIA_FILE_ID","key":"$shortKey","mime":"image/jpeg",""" +
            """"size":1,"sha256":"${"ab".repeat(32)}","name":null}"""
        harness.feed(harness.bobFragments(json, payloadType = RECV_MEDIA_KEY))

        assertThat(harness.mediaKeyDao.keys).isEmpty()
        coVerify(exactly = 0) { harness.messageDao.markDecryptFailed(any(), any()) }
        verify(exactly = 0) { harness.probeManager.reprobeAfterDecryptFailure(any(), any()) }
    }

    @Test
    fun `a duplicate media key keeps the first row`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.feed(harness.bobFragments(RECV_MEDIA_KEY_JSON, payloadType = RECV_MEDIA_KEY))
        // A re-sent key for the same file id, under a new message
        // id (the same message id would be deduped as processed),
        // carrying DIFFERENT key bytes.
        val otherKey = E2eMediaKeyMessage.encode(
            E2eMediaKeyMessage.MediaKey(
                id = RECV_MEDIA_FILE_ID,
                key = ByteArray(32) { 0xFF.toByte() },
                mime = "image/jpeg",
                sizeBytes = 12_345L,
                sha256Hex = "ab".repeat(32),
                fileName = "photo.jpg",
            ),
        )
        harness.feed(
            harness.bobFragments(otherKey, payloadType = RECV_MEDIA_KEY, messageId = "d4e5f6"),
        )

        assertThat(harness.mediaKeyDao.keys).hasSize(1)
        val stored = harness.mediaKeyDao.keys[RECV_MEDIA_FILE_ID]!!
        assertThat(stored.keyB64).isEqualTo(
            Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
        )
    }

    @Test
    fun `a media key on an established session stores without a new-session retry`() = runTest {
        val harness = E2eReceiveManagerHarness()
        harness.feed(harness.bobFragments("hello"))
        // The text's new session retried decrypt-failed rows once.
        coVerify(exactly = 1) { harness.handshakeHandler.retryDecryptFailed(any()) }

        harness.feed(
            harness.bobFragments(RECV_MEDIA_KEY_JSON, payloadType = RECV_MEDIA_KEY, messageId = "d4e5f6"),
        )

        assertThat(harness.mediaKeyDao.keys).hasSize(1)
        // The key ride on the existing session: no second retry.
        coVerify(exactly = 1) { harness.handshakeHandler.retryDecryptFailed(any()) }
    }
}
