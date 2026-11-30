/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.model.PhoneAddress
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile

/**
 * Round 71 — the length limit is OFF by default, so a clip can
 * grow past the carrier's 280 KB MMS cap. The use case refuses
 * it in `refusPrealable`, before any mirror row exists: nothing
 * is dispatched, nothing is mirrored, and the caller keeps the
 * draft. (The thread ViewModel checks first and shows the
 * specific message; this is the backstop for any other caller.)
 */
class SendVoiceMmsUseCaseTest {

    @TempDir
    lateinit var tempDir: File

    private val recipient = PhoneAddress.of("+33612345678")

    private fun useCase(dispatcher: RecordingMmsDispatcher = RecordingMmsDispatcher()) =
        SendVoiceMmsUseCase(
            defaultAppManager = alwaysDefaultSmsApp(),
            blockedRepo = NeverBlocked(),
            mirror = NoopMirror(),
            sender = dispatcher,
            settings = DefaultSettingsSource(),
            attachmentStore = PassthroughAttachmentStore(),
            ownNumberEnsurer = FakeOwnNumberEnsurer(),
        )

    /** A sparse file of exactly [sizeBytes] — no 300 KB of I/O. */
    private fun clipOf(sizeBytes: Long): File {
        val file = File(tempDir, "voice-$sizeBytes.3gp")
        RandomAccessFile(file, "rw").use { it.setLength(sizeBytes) }
        return file
    }

    @Test
    fun `oversize clip is refused before any dispatch or mirror row`() = runTest {
        val dispatcher = RecordingMmsDispatcher()
        val mirror = NoopMirror()
        val useCase = SendVoiceMmsUseCase(
            defaultAppManager = alwaysDefaultSmsApp(),
            blockedRepo = NeverBlocked(),
            mirror = mirror,
            sender = dispatcher,
            settings = DefaultSettingsSource(),
            attachmentStore = PassthroughAttachmentStore(),
            ownNumberEnsurer = FakeOwnNumberEnsurer(),
        )
        val result = useCase(
            recipients = listOf(recipient),
            audioFile = clipOf(300L * 1024L),
            mimeType = "audio/3gpp",
            durationMs = 200_000L,
        )
        assertThat(result).isInstanceOf(Outcome.Failure::class.java)
        assertThat(dispatcher.appelsVoix).isEqualTo(0)
        assertThat(mirror.lignes).isEmpty()
        assertThat(mirror.lignesMms).isEmpty()
    }

    @Test
    fun `clip at exactly the cap still sends`() = runTest {
        val dispatcher = RecordingMmsDispatcher()
        val result = useCase(dispatcher)(
            recipients = listOf(recipient),
            audioFile = clipOf(280L * 1024L),
            mimeType = "audio/3gpp",
            durationMs = 180_000L,
        )
        assertThat(result).isInstanceOf(Outcome.Success::class.java)
        assertThat(dispatcher.appelsVoix).isEqualTo(1)
    }

    @Test
    fun `small clip sends as before`() = runTest {
        val dispatcher = RecordingMmsDispatcher()
        val result = useCase(dispatcher)(
            recipients = listOf(recipient),
            audioFile = clipOf(100L * 1024L),
            mimeType = "audio/3gpp",
            durationMs = 60_000L,
        )
        assertThat(result).isInstanceOf(Outcome.Success::class.java)
        assertThat(dispatcher.appelsVoix).isEqualTo(1)
    }
}
