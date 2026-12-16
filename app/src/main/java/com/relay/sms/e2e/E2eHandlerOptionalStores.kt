/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.relay.sms.data.local.datastore.GroupNameStore
import com.relay.sms.system.carrier.CarrierSafeRecovery
import com.relay.sms.data.local.datastore.GroupReadReceiptStore
import com.relay.sms.data.local.datastore.PeerProfileStore
import javax.inject.Inject

/**
 * Round 71 — the handler's optional feature stores: the per-member
 * group read state (round 69), the boot status responder
 * (round 70), and the group-name last-writer-wins state
 * (round 71). Grouped so [E2eHandshakeHandler]'s constructor
 * stays under Detekt's LongParameterList threshold — the group-name
 * store was the 20th parameter, and 20 already trips the rule at
 * its threshold of 20. Same pattern as [PeerActivityDeps]
 * (round 67).
 *
 * All nullable, same precedent as the handler's other optional
 * seams: Hilt provides the real stores; a hand-constructed handler
 * in a test passes null (or a built stores) and the branches drop
 * the same way they did without their store.
 *
 * NOTE: the parameters have NO defaults on purpose — except
 * the round-74 peer-profile store, which defaults to null so
 * hand-constructed stores in the existing handler tests (built
 * with three arguments) keep compiling untouched; Hilt provides
 * the real store in production. (The no-second-@Inject-
 * constructor rule only bites when ALL parameters have
 * defaults — three here are still required, so no parameterless
 * constructor is generated.)
 */
class E2eHandlerOptionalStores @Inject constructor(
    val groupReadStore: GroupReadReceiptStore?,
    val bootStatusResponder: BootStatusResponder?,
    val groupNameStore: GroupNameStore?,
    val peerProfileStore: PeerProfileStore? = null,
    val profileSender: ProfileSender? = null,
    // Carrier-safe recovery: a peer read receipt covering an
    // outgoing message sent after a carrier notice proves
    // texting works again and ends the cooldown/banner.
    val carrierRecovery: CarrierSafeRecovery? = null,
)
