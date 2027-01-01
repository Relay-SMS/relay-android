/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Incoming whole-file direct streams the thread can render
 * (Kristin, 2026-12-31): a large direct send showed nothing
 * on the recipient phone until the one insert landed — no
 * loading tile, no loader bar, no way to cancel. The
 * receiver publishes each accepted BEGIN v2 here and updates
 * the byte count as DATA lands on disk; the thread collects
 * it, so the incoming tile survives recomposition and
 * thread re-entry while the transfer is active, and retires
 * the moment the transfer completes, cancels, expires, or
 * the channel closes. Process death drops it with the
 * partial itself — the sender's fallback covers that.
 */
@Singleton
class DirectStreamProgressStore @Inject constructor() {

    data class Incoming(
        /** Canonical peer address (channel key). */
        val address: String,
        val transferId: String,
        val opId: Long,
        val receivedBytes: Long,
        val totalBytes: Long,
    ) {
        val fraction: Float
            get() = if (totalBytes <= 0L) {
                0f
            } else {
                (receivedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
            }
    }

    private val _incoming = MutableStateFlow<List<Incoming>>(emptyList())
    val incoming: StateFlow<List<Incoming>> = _incoming.asStateFlow()

    fun begin(incoming: Incoming) {
        _incoming.update { current ->
            current.filterNot {
                it.address == incoming.address && it.opId == incoming.opId
            } + incoming
        }
    }

    fun progress(address: String, opId: Long, receivedBytes: Long) {
        _incoming.update { current ->
            current.map { entry ->
                if (entry.address == address && entry.opId == opId) {
                    entry.copy(
                        receivedBytes = receivedBytes
                            .coerceIn(0L, entry.totalBytes),
                    )
                } else {
                    entry
                }
            }
        }
    }

    fun retire(address: String, opId: Long) {
        _incoming.update { current ->
            current.filterNot { it.address == address && it.opId == opId }
        }
    }

    fun retireTransfer(address: String, transferId: String) {
        _incoming.update { current ->
            current.filterNot {
                it.address == address &&
                    it.transferId.equals(transferId, ignoreCase = true)
            }
        }
    }

    fun retireAddress(address: String) {
        _incoming.update { current ->
            current.filterNot { it.address == address }
        }
    }
}
