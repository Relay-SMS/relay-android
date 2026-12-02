/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.profile

import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.e2e.ProfileSender
import javax.inject.Inject

/**
 * Round 74 — the profile dependencies for the sync source: the
 * repository the Settings screen writes, the store the handshake
 * handler fills, and the sender that pushes a changed profile to
 * ENCRYPTED peers. Grouped so
 * [com.relay.sms.system.sync.RepositoryE2eSyncSource]'s constructor
 * stays under Detekt's LongParameterList threshold (the three
 * profile params pushed it to 21).
 *
 * All nullable, same precedent as
 * [com.relay.sms.e2e.PeerActivityDeps]: Hilt provides the real
 * ones in production; a hand-constructed source in a test passes
 * nulls explicitly and the profile frames are skipped, like a
 * null E2E source. A null repository / store reads as "no
 * profile" and drops the write-back.
 *
 * NOTE: the parameters have NO defaults on purpose. An @Inject
 * constructor whose parameters ALL have defaults makes Kotlin
 * generate a second, parameterless @Inject constructor, and
 * Dagger allows exactly one injected constructor per type (the
 * round-67 Hilt trap). Callers that want an empty deps pass
 * explicit nulls.
 */
class ProfileSyncDeps @Inject constructor(
    val ownProfileRepository: OwnProfileRepository?,
    val peerProfileStore: PeerProfileStore?,
    val profileSender: ProfileSender?,
)
