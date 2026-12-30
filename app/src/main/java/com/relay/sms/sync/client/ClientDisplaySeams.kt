/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.data.local.datastore.PeerProfileStore
import com.relay.sms.data.local.datastore.SecurityStore
import com.relay.sms.data.local.db.dao.CustomCategorySyncDao
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.e2e.E2eNoticeStore
import com.relay.sms.e2e.E2ePeerRepository
import com.relay.sms.e2e.PresenceManager
import com.relay.sms.e2e.TypingIndicatorManager
import com.relay.sms.profile.OwnProfileRepository
import javax.inject.Inject

/**
 * Round 67 — the linked tablet's optional display-only seams:
 * the typing store the `typing` frames feed, and the category
 * tables the `custom_categories` frames mirror into. Grouped so
 * [ClientSyncEngine]'s constructor stays under Detekt's
 * LongParameterList threshold (the category DAO pushed it to 20).
 *
 * Both nullable, same precedent as the nullable seams elsewhere
 * in this codebase: Hilt provides the real stores in production;
 * a hand-constructed engine in a test passes null (or a built
 * seams) and the frames are dropped — a display-only miss. The
 * client never sends typing and never writes categories back to
 * the hub.
 *
 * Round 71 — the presence store the `presence` and
 * `presence_snapshot` frames feed ([PresenceManager]): the same
 * store the thread header already reads on the hub, so a linked
 * device shows "Active now" / "Last seen …" from the forwarded
 * frames exactly like the phone shows it from data SMS. The
 * client never sends presence.
 *
 * Round 72 — the background applier the `set_chat_background`
 * frames feed ([ChatBackgroundApplier]): the same store the
 * thread background already reads on the hub, so a linked
 * device shows the same chat background as the phone. The
 * client applies what the hub sends; a hub-side pick on the
 * tablet goes through the action sender instead.
 *
 * Round 72 — the schedule mirror the `scheduled_messages`
 * snapshot and the live `scheduled_message_new` /
 * `scheduled_message_cancelled` frames feed
 * ([ClientScheduledMirror]): the tablet's mirror of the hub
 * phone's pending schedules. Null by default: a
 * hand-constructed engine drops the scheduled frames — a
 * display-only miss, the same precedent as the other seams.
 *
 * Gap 3 — the E2E stores the `e2e_safety_numbers` and
 * `e2e_notices` frames mirror into ([E2ePeerRepository] for the
 * per-peer safety number + verified flag, [E2eNoticeStore] for
 * the in-thread notice rows): the same stores the thread UI
 * already reads on the hub, so a linked device shows the same
 * system rows and the same safety number as the phone. The client
 * never runs crypto: the safety number lands as the hub's
 * FORMATTED string, verbatim — the verification sheet (wave 2)
 * reads it directly.
 *
 * Display-settings sync — the settings source the
 * `display_settings` frames write into ([AppSettingsSource]):
 * the same DataStore the list already reads, so the tablet's
 * conversation list re-renders from the hub's display choices
 * with no UI change — show avatars, show categories, preview
 * lines. The client applies what the hub sends; a hub-side
 * change on the tablet goes through the action sender instead.
 *
 * Round 74 — the profile seams the `own_profile` /
 * `peer_profiles` frames write into
 * ([com.relay.sms.profile.OwnProfileRepository] for the
 * phone's own profile — the same repository the tablet's
 * Settings screen reads — and
 * [com.relay.sms.data.local.datastore.PeerProfileStore] for
 * the peer profiles — the same store the list / thread
 * already read on the hub, so a linked device shows pushed
 * names and avatars exactly like the phone). The client
 * applies what the hub sends; a hub-side change on the
 * tablet goes through the action sender instead.
 *
 * Vault-PIN sync — the security store the `vault_pin` frames
 * write the synced verifier into ([SecurityStore]): the same
 * store the tablet's Vault gate already checks
 * ([com.relay.sms.security.VaultPinManager]), so the phone's
 * PIN unlocks the tablet's Vault with no UI change. The raw
 * PIN never crosses the link — only the salted verifier. The
 * client never writes a PIN back to the hub.
 *
 * NOTE: the parameters have NO defaults on purpose. An @Inject
 * constructor whose parameters ALL have defaults makes Kotlin
 * generate a second, parameterless @Inject constructor, and
 * Dagger allows exactly one injected constructor per type (CI:
 * "may only contain one injected constructor"). Callers that want
 * empty seams pass explicit nulls.
 */
class ClientDisplaySeams @Inject constructor(
    val typingManager: TypingIndicatorManager?,
    val customCategorySyncDao: CustomCategorySyncDao?,
    val presenceManager: PresenceManager?,
    val chatBackgroundApplier: ChatBackgroundApplier?,
    val scheduledMirror: ClientScheduledMirror?,
    val e2ePeerRepository: E2ePeerRepository?,
    val e2eNoticeStore: E2eNoticeStore?,
    val settingsSource: AppSettingsSource?,
    val ownProfileRepository: OwnProfileRepository?,
    val peerProfileStore: PeerProfileStore?,
    val stickerPackMirror: ClientStickerPackMirror?,
    val securityStore: SecurityStore?,
    // Direct-state sync — the hub direct-state store the
    // `direct_state` frames feed: the same snapshot shape
    // the thread UI already reads on the hub, so a linked
    // tablet shows "Relay direct" and the Details
    // direct-connection row from the hub's state. Null by
    // default in hand-built engines: the frames are dropped
    // — a display-only miss, the same precedent as the
    // other seams. (Last parameter, no default — the
    // round-67 Hilt trap in the class KDoc.)
    val directStateStore: ClientDirectStateStore?,
)
