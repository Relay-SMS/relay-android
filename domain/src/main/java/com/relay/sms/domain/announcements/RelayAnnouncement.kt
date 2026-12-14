/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.announcements

import com.relay.sms.domain.categories.MessageCategory

/**
 * One built-in Relay announcement, shipped inside the app itself.
 *
 * This is a LOCAL system item, not a message: it has no address, no
 * thread id and no telephony counterpart, it is never sent anywhere,
 * and it lives in its own table (see the data layer) so no SMS path —
 * probing, presence, sending, smart filters, backup or device sync —
 * can ever touch it. The conversation around it ("Relay Official")
 * still behaves like a normal conversation for the things the user
 * controls locally: mute, category, block and delete (see
 * [RelayAnnouncementsSummary]).
 */
data class RelayAnnouncement(
    /** Stable built-in id (`relay-<version>`); the tombstone key. */
    val id: String,
    val title: String,
    val body: String,
    /**
     * When this copy was seeded on this device (epoch millis). The
     * catalog carries no date: an announcement is "new" when the app
     * version carrying it first opens the conversation list, so the
     * row sorts and dates like a message that just arrived.
     */
    val publishedAt: Long,
    /** False until the user opens the Relay Official conversation. */
    val read: Boolean = false,
)

/**
 * The conversation-list summary of Relay Official. Present while at
 * least one announcement is visible (not deleted), and also while
 * the conversation is blocked with none visible — the blocked row
 * must stay reachable so the user can always unblock (see the list
 * UI). The list renders it as one row named "Relay Official",
 * previewing the newest announcement's title, sorted by
 * [lastPublishedAt] like any other conversation.
 */
data class RelayAnnouncementsSummary(
    val lastPublishedAt: Long,
    /** Preview line: the newest announcement's title (empty when blocked-empty). */
    val preview: String,
    val unreadCount: Int,
    /** Muted like a normal conversation: the row shows the mute icon. */
    val muted: Boolean = false,
    /**
     * Blocked like a normal conversation: hidden from the active
     * list (it sits in the Blocked section instead) and seeding of
     * new built-in announcements is suppressed while blocked.
     */
    val blocked: Boolean = false,
    /**
     * The built-in category the user moved Relay Official to; null =
     * no explicit category (it shows in Personal, like a note).
     * Mutually exclusive with [customCategoryId] — exactly one home,
     * the note rule.
     */
    val category: MessageCategory? = null,
    /** The custom category the user moved Relay Official to; null = none. */
    val customCategoryId: Long? = null,
    /** False only for the blocked-but-empty summary (unblock path). */
    val hasAnnouncements: Boolean = true,
) {
    /**
     * The built-in category Relay Official effectively belongs to:
     * its explicit built-in, or Personal when it has no category at
     * all. Null when it sits in a CUSTOM category (then it shows in
     * no built-in tab) — the note rule ([noteEffectiveBuiltinCategory]
     * in the app module is the note twin).
     */
    val effectiveBuiltinCategory: MessageCategory?
        get() = if (customCategoryId != null) {
            null
        } else {
            category ?: MessageCategory.PERSONAL
        }
}
