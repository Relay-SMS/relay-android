/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

/**
 * Domain port for Relay evidence found while IMPORTING messages:
 * the importer (`:data`) spots incoming invite links and first-text
 * markers (see [RelayInviteEvidence] / [FirstTextMarker]) but cannot
 * see the encryption code (`:app`), so it reports the sender
 * addresses here and the app side schedules the auto-connect a few
 * minutes after the import completes. Live-received evidence does
 * not come through this port — the receiver probes directly.
 *
 * Only NEWLY imported incoming rows are reported, so the periodic
 * delta sync never re-reports an old invite. An imported thread by
 * itself is never evidence and is never reported.
 */
interface RelayEvidenceSink {

    /**
     * Fire-and-forget: [addresses] sent us invite/marker evidence
     * that was just imported. Returns immediately; scheduling and
     * probing happen on the app side.
     */
    fun onImportedRelayEvidence(addresses: List<String>)

    companion object {
        /** No-op sink: imports report evidence to nobody. */
        val NoOp: RelayEvidenceSink = object : RelayEvidenceSink {
            override fun onImportedRelayEvidence(addresses: List<String>) = Unit
        }
    }
}
