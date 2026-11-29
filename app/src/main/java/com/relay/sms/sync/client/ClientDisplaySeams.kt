/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.relay.sms.data.local.db.dao.CustomCategorySyncDao
import com.relay.sms.e2e.TypingIndicatorManager
import javax.inject.Inject

/**
 * Round 67 — the linked tablet's optional display-only seams:
 * the typing store the `typing` frames feed, and the category
 * tables the `custom_categories` frames mirror into. Grouped so
 * [ClientSyncEngine]'s constructor stays under Detekt's
 * LongParameterList threshold (the category DAO pushed it to 20).
 *
 * Both nullable with null defaults, same precedent as the
 * nullable seams elsewhere in this codebase: Hilt provides the
 * real stores in production; a hand-constructed engine in a test
 * passes null (or a built seams) and the frames are dropped — a
 * display-only miss. The client never sends typing and never
 * writes categories back to the hub.
 */
class ClientDisplaySeams @Inject constructor(
    val typingManager: TypingIndicatorManager? = null,
    val customCategorySyncDao: CustomCategorySyncDao? = null,
)
