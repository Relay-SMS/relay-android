/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.relay.sms.data.local.datastore.SettingsRepository
import com.relay.sms.data.local.db.dao.AttachmentDao
import com.relay.sms.data.local.db.entity.E2ePeerState
import com.relay.sms.data.mms.ContenuMmsRecu
import com.relay.sms.data.mms.PartieMms
import com.relay.sms.domain.settings.DeviceMode
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.E2eReceiveManager
import com.relay.sms.system.receiver.IncomingBlockPolicy
import com.relay.sms.system.receiver.TraitementMmsRecu
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Receiving half of direct media: BEGIN validation and
 * dedupe, in-order reassembly of the ciphertext parts, key
 * storage, the durable insert through the same path a
 * downloaded MMS takes ([TraitementMmsRecu.traiterDirect]),
 * the system-provider row, and only then the final ack —
 * the ack is the sender's proof it can skip the MMS, so it
 * never precedes the insert.
 *
 * Refusals are honest and cheap: a peer that is not
 * ENCRYPTED, a client-mode device, or direct switched off
 * refuses at BEGIN and the sender falls back to key SMS +
 * MMS exactly once. A BLOCKED sender is acked and dropped
 * instead (like direct text): withholding the ack would
 * only spend the sender an MMS to reach the same drop.
 * Carrier-safe mode does not refuse — the channel is
 * already open and receiving spends no SMS.
 *
 * Reassembly state is in-memory and bounded (per-peer
 * partial cap, codec size caps, strict sequential offsets
 * on the ordered channel, expiry). A process death or
 * channel drop mid-op loses the partial; the sender's ack
 * timeout falls back to MMS, and the part-name dedupe
 * makes a late duplicate harmless.
 */
@Singleton
class DirectMediaReceiver @Inject constructor(
    private val settings: SettingsRepository,
    private val peers: E2ePeerRepository,
    private val blockPolicy: IncomingBlockPolicy,
    private val attachmentDao: AttachmentDao,
    private val receiveManager: E2eReceiveManager,
    private val traitement: TraitementMmsRecu,
    private val providerWriter: DirectMediaProviderWriter,
) {

    private class Partial(
        val begin: DirectMediaCodec.Begin,
        val buffers: List<ByteArray> =
            begin.parts.map { ByteArray(it.totalBytes) },
        val filled: IntArray = IntArray(begin.parts.size),
        var lastDataAtMs: Long = System.currentTimeMillis(),
        /** Blocked sender: reassemble nothing, ack the drop. */
        val dropOnly: Boolean = false,
    ) {
        val complete: Boolean
            get() = begin.parts.indices.all { filled[it] == begin.parts[it].totalBytes }
    }

    private val lock = Any()
    private val partials = mutableMapOf<String, MutableMap<Long, Partial>>()

    /** Drops a peer's partials (channel closed / replaced). */
    fun onChannelClosed(address: String) {
        synchronized(lock) { partials.remove(address) }
    }

    suspend fun onBegin(
        address: String,
        begin: DirectMediaCodec.Begin,
        reply: (ByteArray) -> Unit,
    ) {
        fun ack(status: DirectMediaCodec.AckStatus) = reply(
            DirectMediaCodec.encodeAck(
                begin.opId,
                DirectMediaCodec.AckPhase.BEGIN,
                status,
            ),
        )
        val appSettings = settings.hydratedOrNull()
        if (appSettings == null ||
            appSettings.mode == DeviceMode.CLIENT ||
            !appSettings.encryption.directExtras
        ) {
            ack(DirectMediaCodec.AckStatus.REFUSED)
            return
        }
        if (peers.state(address) != E2ePeerState.ENCRYPTED) {
            ack(DirectMediaCodec.AckStatus.REFUSED)
            return
        }
        // Already stored (a lost final ack, an MMS that beat
        // the retry): delivered without moving a byte.
        val existing = begin.parts.map { attachmentDao.findByFileName(it.name) }
        if (existing.all { it != null }) {
            ack(DirectMediaCodec.AckStatus.ALREADY_HAVE)
            return
        }
        val blocked = blockPolicy.doitEcarter(address)
        val accepted = synchronized(lock) {
            pruneLocked(address)
            val mine = partials.getOrPut(address) { mutableMapOf() }
            when {
                mine.containsKey(begin.opId) -> true
                mine.size >= DirectMediaPolicy.MAX_PARTIALS_PER_PEER -> false
                else -> {
                    mine[begin.opId] = Partial(begin, dropOnly = blocked)
                    true
                }
            }
        }
        ack(
            if (accepted) {
                DirectMediaCodec.AckStatus.OK
            } else {
                DirectMediaCodec.AckStatus.REFUSED
            },
        )
    }

    @Suppress("ReturnCount")
    suspend fun onData(
        address: String,
        data: DirectMediaCodec.Data,
        reply: (ByteArray) -> Unit,
    ) {
        val partial = synchronized(lock) {
            pruneLocked(address)
            val candidate = partials[address]?.get(data.opId)
                ?: return
            if (candidate.dropOnly) {
                // Count the bytes without storing them; the
                // final ack fires when the op is complete.
                if (data.partIndex in candidate.filled.indices) {
                    candidate.filled[data.partIndex] += data.bytes.size
                }
                candidate.lastDataAtMs = System.currentTimeMillis()
                if (!candidate.complete) return
                partials[address]?.remove(data.opId)
                return@synchronized candidate
            }
            val part = candidate.begin.parts.getOrNull(data.partIndex)
                ?: return
            // Ordered reliable channel: the next bytes are
            // exactly at the filled offset. Anything else is
            // a broken peer; drop the op and let the sender's
            // timeout fall back to MMS.
            if (data.offset != candidate.filled[data.partIndex] ||
                data.offset + data.bytes.size > part.totalBytes
            ) {
                partials[address]?.remove(data.opId)
                return
            }
            data.bytes.copyInto(
                candidate.buffers[data.partIndex],
                data.offset,
            )
            candidate.filled[data.partIndex] += data.bytes.size
            candidate.lastDataAtMs = System.currentTimeMillis()
            if (!candidate.complete) return
            partials[address]?.remove(data.opId)
            candidate
        }
        if (partial.dropOnly) {
            // The whole op arrived and was dropped: ack it
            // so the sender spends no MMS reaching the same
            // drop.
            reply(finalAck(data.opId))
            return
        }
        finish(address, partial, reply)
    }

    fun onCancel(address: String, opId: Long) {
        synchronized(lock) { partials[address]?.remove(opId) }
    }

    /**
     * Keys first (so the caption restore and the readable
     * provider row can decrypt immediately), then the
     * durable insert, then the provider row, then the ack.
     * A malformed key payload or a failed insert withholds
     * the ack: the sender falls back to key SMS + MMS.
     */
    private suspend fun finish(
        address: String,
        partial: Partial,
        reply: (ByteArray) -> Unit,
    ) {
        val begin = partial.begin
        for (part in begin.parts) {
            if (part.keyPayload.isEmpty()) continue
            if (!receiveManager.onDirectMediaKey(part.keyPayload)) {
                Timber.w("Direct media: malformed key payload, op refused")
                return
            }
        }
        val now = System.currentTimeMillis()
        val contenu = ContenuMmsRecu(
            expediteur = address,
            // A sender clock ahead of ours must not future-date
            // the bubble; the MMS path dates by arrival too.
            date = begin.sentAtMs.coerceAtMost(now),
            sujet = null,
            legende = null,
            parties = begin.parts.mapIndexed { index, part ->
                PartieMms(
                    octets = partial.buffers[index],
                    mime = "application/octet-stream",
                    name = part.name,
                )
            },
            destinataires = emptyList(),
            copies = emptyList(),
        )
        val messageId = runCatching {
            traitement.traiterDirect(contenu, subId = null)
        }.onFailure {
            Timber.w(it, "Direct media: insert failed, ack withheld")
        }.getOrNull() ?: return
        if (messageId == TraitementMmsRecu.DIRECT_BLOCKED) {
            reply(finalAck(begin.opId))
            return
        }
        providerWriter.writeIncoming(messageId, address, contenu.date)
        reply(finalAck(begin.opId))
    }

    private fun finalAck(opId: Long): ByteArray = DirectMediaCodec.encodeAck(
        opId,
        DirectMediaCodec.AckPhase.FINAL,
        DirectMediaCodec.AckStatus.OK,
    )

    private fun pruneLocked(address: String) {
        val mine = partials[address] ?: return
        val cutoff = System.currentTimeMillis() -
            DirectMediaPolicy.PARTIAL_EXPIRY_MS
        mine.entries.removeAll { it.value.lastDataAtMs < cutoff }
        if (mine.isEmpty()) partials.remove(address)
    }
}
