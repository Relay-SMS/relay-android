/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Authenticated E2E group-leave notice JSON, sent pairwise Olm to each remaining member. */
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
}
