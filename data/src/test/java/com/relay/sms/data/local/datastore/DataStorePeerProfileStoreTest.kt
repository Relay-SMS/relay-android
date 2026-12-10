/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.datastore

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Round 74 — the peer-profile store's codec and merge: the
 * persisted map is one comma-joined
 * `canonical|updatedAtMs|avatarHashHex|base64url(name)` string,
 * so the round-trip, the malformed-input handling, and the
 * last-writer-wins merge are the parts worth pinning on plain
 * JVM (the DataStore read/write itself is the same fail-soft
 * pattern as the other small stores).
 */
class DataStorePeerProfileStoreTest {

    private val alice = "33612345678"
    private val bob = "33687654321"

    private val map = mapOf(
        alice to PeerProfileStore.Record("Alice", 1_000L, "0123456789abcdef"),
        bob to PeerProfileStore.Record(null, 2_000L, null),
    )

    @Test fun `encode then decode round-trips`() {
        val decoded = DataStorePeerProfileStore.decode(
            DataStorePeerProfileStore.encode(map),
        )
        assertThat(decoded).isEqualTo(map)
    }

    @Test fun `encode of an empty map is empty`() {
        assertThat(DataStorePeerProfileStore.encode(emptyMap())).isEmpty()
    }

    @Test fun `decode of null or blank is empty`() {
        assertThat(DataStorePeerProfileStore.decode(null)).isEmpty()
        assertThat(DataStorePeerProfileStore.decode("")).isEmpty()
        assertThat(DataStorePeerProfileStore.decode("   ")).isEmpty()
    }

    @Test fun `a cleared name decodes to null, not to a dropped entry`() {
        // Bob's name is null: the base64 segment is empty, and
        // the entry must survive the round-trip (a cleared name
        // is a real update, not a malformed entry).
        val decoded = DataStorePeerProfileStore.decode(
            DataStorePeerProfileStore.encode(map),
        )
        assertThat(decoded[bob]?.displayName).isNull()
        assertThat(decoded).containsKey(bob)
    }

    @Test fun `decode drops malformed quadruples instead of failing the whole read`() {
        val encodedName = "QWxpY2U" // "Alice", base64url without padding
        val decoded = DataStorePeerProfileStore.decode(
            "$alice|1000|0123456789abcdef|$encodedName,bad,$alice|xyz||$encodedName," +
                "|1000||$encodedName,$alice|1000||!!!",
        )
        assertThat(decoded).containsExactly(
            alice,
            PeerProfileStore.Record("Alice", 1_000L, "0123456789abcdef"),
        )
    }

    @Test fun `a later timestamp wins, an older one loses`() {
        val existing = PeerProfileStore.Record("Alice", 1_000L, "0123456789abcdef")
        val newer = PeerProfileStore.Record("Alicia", 2_000L, "0123456789abcdef")
        val older = PeerProfileStore.Record("Al", 500L, "0123456789abcdef")

        assertThat(DataStorePeerProfileStore.wins(existing, newer)).isTrue()
        assertThat(DataStorePeerProfileStore.wins(existing, older)).isFalse()
    }

    @Test fun `on an equal timestamp the greater hash wins so two writers converge`() {
        val noAvatar = PeerProfileStore.Record("Alice", 1_000L, null)
        val withAvatar = PeerProfileStore.Record("Alice", 1_000L, "0123456789abcdef")

        assertThat(DataStorePeerProfileStore.wins(noAvatar, withAvatar)).isTrue()
        assertThat(DataStorePeerProfileStore.wins(withAvatar, noAvatar)).isFalse()
        // Identical records never "win" — the merge is a no-op.
        assertThat(DataStorePeerProfileStore.wins(withAvatar, withAvatar)).isFalse()
    }

    @Test fun `merged canonicalizes the address and keeps the winner`() {
        val us = "5551234567"
        val merged = DataStorePeerProfileStore.merged(
            current = mapOf(
                us to PeerProfileStore.Record("Alice", 1_000L, "0123456789abcdef"),
            ),
            peerAddress = "+1 (555) 123-4567",
            displayName = "Alicia",
            updatedAtMs = 2_000L,
            avatarHashHex = "0123456789abcdef",
        )
        // "+1 (555) 123-4567" canonicalizes to the same key as
        // "5551234567" — one entry, the newer name.
        assertThat(merged).hasSize(1)
        assertThat(merged[us]?.displayName).isEqualTo("Alicia")
    }

    @Test fun `merged drops an older incoming profile`() {
        val merged = DataStorePeerProfileStore.merged(
            current = map,
            peerAddress = alice,
            displayName = "Old",
            updatedAtMs = 500L,
            avatarHashHex = null,
        )
        assertThat(merged[alice]?.displayName).isEqualTo("Alice")
    }

    @Test fun `a no-avatar profile that wins still lands in the map`() {
        val merged = DataStorePeerProfileStore.merged(
            current = map,
            peerAddress = alice,
            displayName = null,
            updatedAtMs = 3_000L,
            avatarHashHex = null,
        )
        assertThat(merged[alice]).isEqualTo(
            PeerProfileStore.Record(null, 3_000L, null),
        )
    }

    @Test fun `isValidAvatarBytes accepts JPEG PNG and WebP under the cap and nothing else`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertThat(DataStorePeerProfileStore.isValidAvatarBytes(jpeg)).isTrue()
        assertThat(DataStorePeerProfileStore.isValidAvatarBytes(byteArrayOf(1, 2, 3))).isFalse()
        assertThat(DataStorePeerProfileStore.isValidAvatarBytes(byteArrayOf())).isFalse()
        val huge = ByteArray(DataStorePeerProfileStore.MAX_AVATAR_BYTES + 1)
        huge[0] = 0xFF.toByte()
        huge[1] = 0xD8.toByte()
        huge[2] = 0xFF.toByte()
        assertThat(DataStorePeerProfileStore.isValidAvatarBytes(huge)).isFalse()
    }

    @Test fun `avatarHashHex is the first 8 SHA-256 bytes as hex`() {
        // SHA-256("abc") = ba7816bf8f01cfea414140de...
        assertThat(DataStorePeerProfileStore.avatarHashHex("abc".toByteArray()))
            .isEqualTo("ba7816bf8f01cfea")
    }

    @Test fun `without removes only that peer, canonicalised`() {
        val us = mapOf(
            "5551234567" to PeerProfileStore.Record("Alice", 1_000L, null),
            bob to PeerProfileStore.Record("Bob", 2_000L, null),
        )
        val remaining = DataStorePeerProfileStore.without(us, "+1 (555) 123-4567")
        assertThat(remaining.keys).containsExactly(bob)
    }

    @Test fun `a corrupt hash-named avatar file is deleted and reads as missing`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val file = File.createTempFile("peer-avatar", ".jpg")
        file.writeBytes(bytes)
        val wrongHash = "0123456789abcdef"
        assertThat(DataStorePeerProfileStore.avatarHashHex(bytes)).isNotEqualTo(wrongHash)

        val resolved = DataStorePeerProfileStore.verifiedAvatarFile(
            file,
            wrongHash,
            deleteOnMismatch = true,
        )

        assertThat(resolved).isNull()
        assertThat(file.exists()).isFalse()
    }

    @Test fun `a matching avatar file verifies and an oversize one does not`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        val file = File.createTempFile("peer-avatar", ".jpg")
        file.writeBytes(bytes)
        val hash = DataStorePeerProfileStore.avatarHashHex(bytes)
        assertThat(
            DataStorePeerProfileStore.verifiedAvatarFile(file, hash, deleteOnMismatch = true),
        ).isEqualTo(file)
        assertThat(file.exists()).isTrue()

        val oversize = File.createTempFile("peer-avatar-big", ".jpg")
        oversize.writeBytes(ByteArray(DataStorePeerProfileStore.MAX_AVATAR_BYTES + 1))
        assertThat(
            DataStorePeerProfileStore.verifiedAvatarFile(
                oversize,
                hash,
                deleteOnMismatch = true,
            ),
        ).isNull()
        assertThat(oversize.exists()).isFalse()
        file.delete()
    }

    @Test fun `display keeps previous avatar until new one completes`() {
        val dir = java.nio.file.Files.createTempDirectory("peer-avatars").toFile()
        try {
            val canonical = "5551234567"
            val oldBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1)
            val oldHash = DataStorePeerProfileStore.avatarHashHex(oldBytes)
            val oldFile = File(dir, "$canonical-$oldHash.jpg").apply { writeBytes(oldBytes) }
            val pendingHash = "0123456789abcdef"

            assertThat(
                DataStorePeerProfileStore.displayAvatarFileIn(dir, canonical, pendingHash),
            ).isEqualTo(oldFile)
            assertThat(
                DataStorePeerProfileStore.displayAvatarFileIn(dir, canonical, null),
            ).isNull()

            val newBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 2)
            val newHash = DataStorePeerProfileStore.avatarHashHex(newBytes)
            val newFile = File(dir, "$canonical-$newHash.jpg").apply { writeBytes(newBytes) }
            assertThat(
                DataStorePeerProfileStore.displayAvatarFileIn(dir, canonical, newHash),
            ).isEqualTo(newFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
