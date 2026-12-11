/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.relay.sms.core.ext.formatPhoneNumberForDisplay
import com.relay.sms.domain.model.Conversation

/**
 * Round 71 — the members line under a NAMED group's title in the
 * thread header ("Group name" / "Mark, Michelle, (467) 46..."):
 * the same joined names-and-numbers the header shows when the
 * group has NO name — the members' contact names where known, raw
 * numbers elsewhere, each part formatted for display, truncated
 * with an ellipsis by the header. `null` when the header must not
 * show the line: not a group, or the group has no chosen name
 * ([Conversation.customName] — the name set in the rename dialog;
 * the joined member names in [Conversation.displayName] are not a
 * name, they are what the header shows instead when unnamed).
 */
fun namedGroupMembersLine(
    conversation: Conversation?,
    recomposedTitle: String? = null,
): String? {
    val conv = conversation?.takeIf { it.isGroup && !it.customName.isNullOrBlank() } ?: return null
    // The recomposed title (member names under the
    // address-book toggle) wins over the stored
    // contact-joined name, same as the unnamed group's
    // header title.
    val joined = recomposedTitle?.takeIf { it.isNotBlank() }
        ?: conv.displayName?.takeIf { it.isNotBlank() }
    return joined?.let { display ->
        display.split(", ").joinToString(", ") { it.formatPhoneNumberForDisplay() }
    } ?: conv.addresses.joinToString { it.raw.formatPhoneNumberForDisplay() }
}
