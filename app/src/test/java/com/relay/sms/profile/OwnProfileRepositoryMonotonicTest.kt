/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.profile

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.datastore.OwnProfileStore
import com.relay.sms.e2e.ProfileAvatarCodec
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * Avatar-propagation self-heal — own-profile stamps are
 * monotonic (max(now, last + 1)) on every own write, so a
 * same-millisecond edit or a backwards clock can never
 * produce a stamp a peer's last-writer-wins merge rejects,
 * leaving the old avatar showing there.
 */
class OwnProfileRepositoryMonotonicTest {

    private class FakeOwnProfileStore(
        initial: OwnProfileStore.OwnProfile,
    ) : OwnProfileStore {
        private val state = MutableStateFlow(initial)
        override val flow: Flow<OwnProfileStore.OwnProfile> = state

        override suspend fun setDisplayName(
            name: String?,
            updatedAtMs: Long,
        ): OwnProfileStore.OwnProfile {
            state.value = state.value.copy(displayName = name, updatedAtMs = updatedAtMs)
            return state.value
        }

        override suspend fun setAvatarHash(
            avatarHashHex: String?,
            updatedAtMs: Long,
        ): OwnProfileStore.OwnProfile {
            state.value = state.value.copy(
                avatarHashHex = avatarHashHex,
                updatedAtMs = updatedAtMs,
            )
            return state.value
        }

        fun current(): OwnProfileStore.OwnProfile = state.value
    }

    private fun repository(
        store: FakeOwnProfileStore,
        filesDir: File,
    ): OwnProfileRepository {
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        return OwnProfileRepository(context, store)
    }

    private fun tempDir(): File = Files.createTempDirectory("own-profile-test").toFile()

    @Test fun `monotonicStamp is at least now and strictly above last`() {
        assertThat(OwnProfileRepository.monotonicStamp(nowMs = 100L, lastMs = 50L))
            .isEqualTo(100L)
        assertThat(OwnProfileRepository.monotonicStamp(nowMs = 100L, lastMs = 100L))
            .isEqualTo(101L)
        assertThat(OwnProfileRepository.monotonicStamp(nowMs = 100L, lastMs = 500L))
            .isEqualTo(501L)
        assertThat(
            OwnProfileRepository.monotonicStamp(nowMs = 100L, lastMs = Long.MAX_VALUE),
        ).isEqualTo(Long.MAX_VALUE)
    }

    @Test fun `name writes stamp above a future stored stamp and keep rising`() = runTest {
        // Stored stamp far ahead of this clock (peer restamp /
        // clock step): raw now would lose LWW on every peer.
        val future = System.currentTimeMillis() + 1_000_000_000L
        val store = FakeOwnProfileStore(
            OwnProfileStore.OwnProfile("Old", future, null),
        )
        val repository = repository(store, tempDir())

        val first = repository.setDisplayName("New")
        val second = repository.setDisplayName("Newer")

        assertThat(first.updatedAtMs).isEqualTo(future + 1)
        assertThat(second.updatedAtMs).isEqualTo(future + 2)
        assertThat(store.current().displayName).isEqualTo("Newer")
    }

    @Test fun `remove and linked-device writes also stamp monotonically`() = runTest {
        val future = System.currentTimeMillis() + 1_000_000_000L
        val store = FakeOwnProfileStore(
            OwnProfileStore.OwnProfile("Kristin", future, "0123456789abcdef"),
        )
        val repository = repository(store, tempDir())

        repository.removeAvatar()
        assertThat(store.current().updatedAtMs).isEqualTo(future + 1)
        assertThat(store.current().avatarHashHex).isNull()

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val applied = repository.applyFromLinkedDevice("Kristin", jpeg)
        assertThat(applied).isTrue()
        // Name write then avatar write, each above the last.
        assertThat(store.current().updatedAtMs).isEqualTo(future + 3)
        assertThat(store.current().avatarHashHex)
            .isEqualTo(ProfileAvatarCodec.avatarHashHex(jpeg))
    }

    @Test fun `snapshot hash repair stamps monotonically and repairs the store`() = runTest {
        val future = System.currentTimeMillis() + 1_000_000_000L
        val dir = tempDir()
        val thumbnail = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 4, 5, 6)
        File(dir, OwnProfileRepository.THUMBNAIL_FILE_NAME).writeBytes(thumbnail)
        val store = FakeOwnProfileStore(
            OwnProfileStore.OwnProfile("Kristin", future, "0123456789abcdef"),
        )
        val repository = repository(store, dir)

        val snapshot = repository.snapshot()

        val actual = ProfileAvatarCodec.avatarHashHex(thumbnail)
        assertThat(snapshot.avatarHashHex).isEqualTo(actual)
        assertThat(snapshot.updatedAtMs).isEqualTo(future + 1)
        assertThat(store.current().avatarHashHex).isEqualTo(actual)
        assertThat(store.current().updatedAtMs).isEqualTo(future + 1)
    }

    @Test fun `restamp persists the target and later writes stay above it`() = runTest {
        val store = FakeOwnProfileStore(
            OwnProfileStore.OwnProfile("Kristin", 1_000L, "0123456789abcdef"),
        )
        val repository = repository(store, tempDir())
        val snapshot = OwnProfileRepository.Snapshot(
            displayName = "Kristin",
            updatedAtMs = 1_000L,
            avatarHashHex = "0123456789abcdef",
            thumbnailBytes = byteArrayOf(1, 2, 3),
        )

        val target = System.currentTimeMillis() + 1_000_000_000L
        val restamped = repository.restamp(snapshot, targetMs = target)

        assertThat(restamped.updatedAtMs).isEqualTo(target)
        assertThat(store.current().updatedAtMs).isEqualTo(target)
        assertThat(store.current().displayName).isEqualTo("Kristin")
        val next = repository.setDisplayName("Kristin")
        assertThat(next.updatedAtMs).isEqualTo(target + 1)
    }
}
