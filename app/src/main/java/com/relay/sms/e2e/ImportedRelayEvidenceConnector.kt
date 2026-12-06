/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import android.content.Context
import com.relay.sms.domain.e2e.RelayEvidenceSink
import com.relay.sms.system.scheduler.ImportedEvidenceWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The app side of [RelayEvidenceSink]: invite-link / first-text
 * marker evidence spotted during SMS import schedules the
 * auto-connect a few minutes out ([ImportedEvidenceWorker]) —
 * never mid-import, so the handshake starts once importing is
 * done and the conversation list has settled. Each import batch
 * appends its own link, so evidence from an early page is never
 * replaced away by a later page's report.
 */
@Singleton
class ImportedRelayEvidenceConnector @Inject constructor(
    @ApplicationContext private val context: Context,
) : RelayEvidenceSink {

    override fun onImportedRelayEvidence(addresses: List<String>) {
        if (addresses.isEmpty()) return
        ImportedEvidenceWorker.enqueue(context, addresses)
    }
}
