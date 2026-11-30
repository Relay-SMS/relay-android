/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.core.ext.canonicalPhone
import com.relay.sms.data.local.datastore.GroupNameStore
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 71 — group name sync (Relay-to-Relay, data SMS): the
 * send side. One [GroupNamePacket] (type `0x0B` — the group id,
 * the rename timestamp, and the new name) as a data SMS on the
 * handshake port, via the same sender the probes use —
 * invisible, never stored, no new permission. One data SMS per
 * member per rename.
 *
 * No gate — deliberately unlike typing and the read receipts:
 * the name syncs for plain SMS/MMS groups too, and anyone can
 * rename, so there is no encryption state to check and no
 * toggle to honour. A rename to a phone without Relay is
 * silently dropped by its OS, like a probe. The send is
 * best-effort: the local rename already landed before this
 * runs, so a refused send only loses the sync (the next rename
 * retries it — there is no heartbeat to re-send, unlike
 * typing). The local last-writer-wins record is written first
 * (see [GroupNameStore]), so a delayed older packet arriving
 * while the broadcast is in flight cannot rewind the fresh
 * local name.
 */
@Singleton
class GroupNameSender @Inject constructor(
    private val dataSmsSender: E2eDataSmsSender,
    private val groupSessions: E2eGroupSessionManager,
    private val groupNameStore: GroupNameStore,
) {
    /**
     * Sends one group-name packet to every member of the group
     * ([memberAddresses] = the thread's addresses, the other
     * members — never ourselves). The group id is derived from
     * the full member list, so this suspends on the session
     * manager's lookup. Returns `true` when at least one
     * member's send was accepted; `false` when the member list
     * (and so the group id) could not be resolved, or every
     * send failed. Best-effort per member: one member's failure
     * never blocks the rest.
     */
    suspend fun sendGroupName(
        memberAddresses: List<String>,
        subId: Int?,
        name: String?,
        updatedAtMs: Long,
    ): Boolean {
        if (memberAddresses.isEmpty()) return false
        val full = runCatching { groupSessions.resolveMemberList(memberAddresses) }.getOrNull()
            ?: return false
        val groupIdHex = E2eGroupWireFormat.deriveGroupIdHex(full)
        val own = runCatching { groupSessions.ownNumber() }.getOrNull()
            ?.canonicalPhone().orEmpty()
        runCatching { groupNameStore.applyIfNewer(groupIdHex, name, updatedAtMs, own) }
        val packet = runCatching {
            GroupNamePacket.encode(groupIdHex, name, updatedAtMs)
        }.getOrNull() ?: return false
        var anySent = false
        for (address in memberAddresses) {
            if (sendData(address, subId, packet)) anySent = true
        }
        return anySent
    }

    /** One data SMS on the handshake port, under the group-name kind; `true` when accepted. */
    private fun sendData(address: String, subId: Int?, data: ByteArray): Boolean =
        dataSmsSender.sendDataMessage(
            address = address,
            subId = subId,
            port = E2eHandshake.E2E_DATA_SMS_PORT,
            data = data,
            kind = DataSmsKind.GROUP_NAME,
        )
}
