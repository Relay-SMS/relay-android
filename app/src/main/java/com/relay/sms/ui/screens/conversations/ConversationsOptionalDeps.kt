/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.conversations

import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.domain.repository.BlockedNumberRepository
import com.relay.sms.domain.repository.CustomCategoryRepository
import com.relay.sms.domain.repository.RelayAnnouncementsRepository
import com.relay.sms.domain.repository.ScheduledMessageRepository
import com.relay.sms.e2e.E2eProbeManager
import com.relay.sms.e2e.TypingIndicatorManager
import javax.inject.Inject

/**
 * Round 74 — the nullable optional dependencies of
 * [ConversationsViewModel], grouped so the ViewModel's
 * constructor stays under Detekt's LongParameterList threshold
 * (the five optionals pushed it to 21). All five are
 * display-only: a null one reads as "no data" and the list
 * simply shows less — a null typing manager means no row ever
 * shows as typing, a null blocklist subtracts nothing from the
 * group-encrypted set, a null custom-category repo means no
 * custom tabs, a null scheduled repo means the "Scheduled"
 * menu item never shows, a null peer-profile store means no
 * pushed name / avatar ever shows, a null announcements repo
 * means Relay Official contributes no category tab (its row still
 * renders from its own ViewModel).
 *
 * All nullable, same precedent as
 * [com.relay.sms.e2e.PeerActivityDeps] /
 * [com.relay.sms.profile.ProfileSyncDeps]: Hilt provides the
 * real ones in production; a hand-constructed ViewModel in a
 * test passes nulls explicitly for the ones it does not need.
 * Client mode: round 66 has the hub forward PEER typing state
 * over the link, so a linked device's typing set fills from the
 * `typing` frames the engine feeds into this same store; the
 * hub likewise forwards peer profiles, so a linked device's
 * store fills from the `peer_profiles` frames.
 *
 * NOTE: the parameters have NO defaults on purpose. An @Inject
 * constructor whose parameters ALL have defaults makes Kotlin
 * generate a second, parameterless @Inject constructor, and
 * Dagger allows exactly one injected constructor per type (the
 * round-67 Hilt trap). Callers that want empty deps pass
 * explicit nulls.
 */
class ConversationsOptionalDeps @Inject constructor(
    val typingManager: TypingIndicatorManager?,
    val blockedRepo: BlockedNumberRepository?,
    val customCategoryRepo: CustomCategoryRepository?,
    val scheduledRepo: ScheduledMessageRepository?,
    val peerProfileStore: PeerProfileStore?,
    // Formerly the list-resume profile-refresh trigger; the
    // list no longer pings peers (2026-12-12 — profile
    // self-heal is thread-open only). Kept in the deps shape
    // so construction sites do not churn; unused.
    val probeManager: E2eProbeManager?,
    // Relay Official — its summary, so its assigned category gets
    // a tab (and its unread count) like a note's category does.
    val announcementsRepo: RelayAnnouncementsRepository?,
)
