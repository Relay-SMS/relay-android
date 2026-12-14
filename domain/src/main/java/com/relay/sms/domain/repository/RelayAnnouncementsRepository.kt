/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.repository

import com.relay.sms.domain.announcements.RelayAnnouncement
import com.relay.sms.domain.announcements.RelayAnnouncementsSummary
import com.relay.sms.domain.categories.MessageCategory
import kotlinx.coroutines.flow.Flow

/**
 * Relay Official: the built-in announcement conversation. Major new
 * features, important improvements and significant announcements
 * only — never routine fixes, minor changes, advertising or spam.
 *
 * Everything here is LOCAL to this device and built into the app:
 * there is no network fetch, no admin feed and no daily check — a
 * new announcement arrives with a new app version and is seeded
 * from the built-in catalog when the conversation list opens.
 * Announcements are not SMS: they have no address or thread, are
 * never probed, presence-checked, sent, smart-filtered, backed up
 * or synced to linked devices. A linked tablet/phone runs its own
 * local copy (its own seeding, its own deletions); the desktop has
 * none yet.
 *
 * The conversation itself behaves like a normal one for the local
 * controls: mute, category (built-in or custom, single assignment
 * like a note), block and delete all work, and the state survives
 * deleting the announcements — a future version's entry recreates
 * the conversation with the same mute/category, and while blocked
 * seeding is suppressed entirely.
 */
interface RelayAnnouncementsRepository {

    /** Every visible announcement, oldest first. Empty = none visible. */
    fun observeAnnouncements(): Flow<List<RelayAnnouncement>>

    /**
     * The list-row summary, or null while nothing is visible and the
     * conversation is not blocked. While blocked with nothing
     * visible the summary is still present (hasAnnouncements =
     * false) so the Blocked section can offer the unblock path.
     */
    fun observeSummary(): Flow<RelayAnnouncementsSummary?>

    /**
     * Seeds the built-in catalog entries the user has not deleted.
     * Idempotent and purely local (no network): safe to call on
     * every main-list open. Deleted announcements (tombstoned ids)
     * never come back; a new app version's entry recreates the
     * conversation. While blocked, seeding is suppressed.
     */
    suspend fun seedBuiltInAnnouncements()

    /** Marks every visible announcement read (the conversation opened). */
    suspend fun markAllRead()

    /**
     * Deletes the whole Relay Official conversation: every visible
     * announcement is tombstoned by id and removed, so none of them
     * reappears on a later seed. A future version's announcement
     * still recreates it. Mute/category/block state is kept.
     */
    suspend fun deleteConversation()

    /** Mutes/unmutes Relay Official, like a normal conversation. */
    suspend fun setMuted(muted: Boolean)

    /**
     * Blocks/unblocks Relay Official, like a normal conversation:
     * blocked hides it from the active list (Blocked section) and
     * suppresses seeding until unblocked.
     */
    suspend fun setBlocked(blocked: Boolean)

    /**
     * Moves Relay Official to a category: a built-in [category] OR
     * a [customCategoryId], mutually exclusive (the note rule);
     * both null = the default home, Personal.
     */
    suspend fun setCategory(category: MessageCategory?, customCategoryId: Long?)
}
