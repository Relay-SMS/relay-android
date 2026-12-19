/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.domain.e2e.CompactBinaryCodec
import com.relay.sms.domain.e2e.CompactBinaryCodec.members
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Authenticated E2E group-leave notice, sent pairwise Olm to
 * each remaining member. Legacy form is JSON; the compact
 * binary form (2026-12-18, flags2 bit 3) is
 * `[0xC3][leftAt varint][members]` for leave and
 * `[0xC4][rejoinedAt varint][leaverIndex][members]` for
 * rejoin — packed phones, group id omitted (re-derived from
 * the member list and checked, like the JSON form), the
 * leaver named by index into the sorted list. ~25 bytes for
 * a 3-member group instead of 125/151: one SMS segment
 * instead of two, per remaining member. Only sent to a
 * member that declared compact-binary capability, and only
 * when every member address packs; otherwise the JSON form.
 * Receivers accept both.
 */
object E2eGroupLeaveMessage {
    data class Leave(val groupId: String, val members: List<String>, val leftAt: Long)

    data class Rejoin(
        val groupId: String,
        val members: List<String>,
        val leaver: String,
        val rejoinedAt: Long,
    )

    @Serializable
    private data class LeaveJson(
        val v: Int,
        val group: String,
        val members: List<String>,
        @SerialName("left_at") val leftAt: Long = 0,
        val leaver: String? = null,
        @SerialName("rejoined_at") val rejoinedAt: Long = 0,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(leave: Leave): String = json.encodeToString(
        LeaveJson.serializer(),
        LeaveJson(1, leave.groupId, leave.members, leave.leftAt),
    )

    @Suppress("ReturnCount")
    fun decode(text: String): Leave? {
        val parsed = runCatching { json.decodeFromString(LeaveJson.serializer(), text) }
            .getOrNull() ?: return null
        if (parsed.v != 1 || parsed.leftAt <= 0) return null
        if (!E2eGroupWireFormat.isValidGroupIdHex(parsed.group)) return null
        val members = E2eGroupWireFormat.canonicalMembers(parsed.members)
        if (members.size < 3) return null
        if (E2eGroupWireFormat.deriveGroupIdHex(members) != parsed.group) return null
        return Leave(parsed.group, members, parsed.leftAt)
    }

    fun encodeRejoin(rejoin: Rejoin): String = json.encodeToString(
        LeaveJson.serializer(),
        LeaveJson(
            v = 2,
            group = rejoin.groupId,
            members = rejoin.members,
            leaver = rejoin.leaver,
            rejoinedAt = rejoin.rejoinedAt,
        ),
    )

    @Suppress("ReturnCount")
    fun decodeRejoin(text: String): Rejoin? {
        val parsed = runCatching { json.decodeFromString(LeaveJson.serializer(), text) }
            .getOrNull() ?: return null
        if (parsed.v != 2 || parsed.rejoinedAt <= 0) return null
        if (!E2eGroupWireFormat.isValidGroupIdHex(parsed.group)) return null
        val members = E2eGroupWireFormat.canonicalMembers(parsed.members)
        if (members.size < 3) return null
        if (E2eGroupWireFormat.deriveGroupIdHex(members) != parsed.group) return null
        val leaver = parsed.leaver?.let {
            E2eGroupWireFormat.canonicalMembers(listOf(it)).firstOrNull()
        } ?: return null
        if (leaver !in members) return null
        return Rejoin(parsed.group, members, leaver, parsed.rejoinedAt)
    }

    /** Largest member list a binary notice may carry. */
    private const val MAX_BINARY_MEMBERS: Int = 256

    /** Binary leave notice, or null when a member cannot pack. */
    fun encodeBinary(leave: Leave): ByteArray? {
        val canonical = E2eGroupWireFormat.canonicalMembers(leave.members)
        val members = CompactBinaryCodec.packMembers(canonical) ?: return null
        return CompactBinaryCodec.Writer()
            .byte(CompactBinaryCodec.TAG_LEAVE)
            .varint(leave.leftAt)
            .bytes(members)
            .build()
    }

    /** Binary rejoin notice, or null when a member cannot pack. */
    fun encodeRejoinBinary(rejoin: Rejoin): ByteArray? {
        val canonical = E2eGroupWireFormat.canonicalMembers(rejoin.members)
        val leaverIndex = canonical.indexOf(
            E2eGroupWireFormat.canonicalMembers(listOf(rejoin.leaver)).firstOrNull(),
        )
        if (leaverIndex < 0 || leaverIndex > 255) return null
        val members = CompactBinaryCodec.packMembers(canonical) ?: return null
        return CompactBinaryCodec.Writer()
            .byte(CompactBinaryCodec.TAG_REJOIN)
            .varint(rejoin.rejoinedAt)
            .byte(leaverIndex)
            .bytes(members)
            .build()
    }

    /** Decode a leave notice from either form; null when malformed. */
    @Suppress("ReturnCount")
    fun decodeBytes(plaintext: ByteArray): Leave? {
        if (!isTag(plaintext, CompactBinaryCodec.TAG_LEAVE)) {
            return decode(plaintext.toString(Charsets.UTF_8))
        }
        val reader = CompactBinaryCodec.Reader(plaintext)
        if (reader.tag() != CompactBinaryCodec.TAG_LEAVE) return null
        val leftAt = reader.varint() ?: return null
        val members = readMembers(reader) ?: return null
        if (leftAt <= 0) return null
        return Leave(E2eGroupWireFormat.deriveGroupIdHex(members), members, leftAt)
    }

    /** Decode a rejoin notice from either form; null when malformed. */
    @Suppress("ReturnCount")
    fun decodeRejoinBytes(plaintext: ByteArray): Rejoin? {
        if (!isTag(plaintext, CompactBinaryCodec.TAG_REJOIN)) {
            return decodeRejoin(plaintext.toString(Charsets.UTF_8))
        }
        val reader = CompactBinaryCodec.Reader(plaintext)
        if (reader.tag() != CompactBinaryCodec.TAG_REJOIN) return null
        val rejoinedAt = reader.varint() ?: return null
        val leaverIndex = reader.byte() ?: return null
        val members = readMembers(reader) ?: return null
        if (rejoinedAt <= 0 || leaverIndex >= members.size) return null
        return Rejoin(
            E2eGroupWireFormat.deriveGroupIdHex(members),
            members,
            members[leaverIndex],
            rejoinedAt,
        )
    }

    private fun isTag(plaintext: ByteArray, tag: Int): Boolean =
        plaintext.isNotEmpty() && (plaintext[0].toInt() and 0xFF) == tag

    /** Canonical member list from a binary notice; null when malformed. */
    private fun readMembers(reader: CompactBinaryCodec.Reader): List<String>? {
        val raw = reader.members(MAX_BINARY_MEMBERS) ?: return null
        if (!reader.exhausted()) return null
        val members = E2eGroupWireFormat.canonicalMembers(raw)
        // The sender packs the canonical sorted list; anything
        // else (duplicates, unsorted) is malformed — the leaver
        // index and the derived group id both depend on it.
        if (members.size < 3 || members != raw) return null
        return members
    }
}
