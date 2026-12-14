/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.announcements

/**
 * The built-in Relay Official announcements, shipped with the app —
 * one entry per app version that has something major to say. There
 * is NO network fetch, no admin feed and no daily check: updating
 * the app is how a new announcement arrives, and the entry below is
 * seeded locally the first time the conversation list opens.
 *
 * Adding an entry for a future version: append it with a NEW id
 * (`relay-<version>`), never reuse or edit an old id — the id is
 * the tombstone key, so a reused id would stay deleted for everyone
 * who deleted the earlier announcement, and an edited entry would
 * never reach anyone who already seeded it. Keep old entries: a
 * fresh install seeds the whole catalog, a user who deleted an old
 * entry keeps it deleted (tombstone), and only the genuinely new
 * entry recreates a deleted conversation.
 *
 * Only major announcements belong here (a major new feature, an
 * important improvement, a significant announcement) — never
 * routine fixes, minor changes, advertising or anything
 * promotional.
 */
object RelayAnnouncementCatalog {

    /** One catalog entry: the text as shipped, before seeding stamps it. */
    data class Entry(
        val id: String,
        val title: String,
        val body: String,
    )

    /** Every built-in announcement, oldest first. */
    val entries: List<Entry> = listOf(
        Entry(
            id = "relay-1.0.0",
            title = "Welcome to Relay 1.0.0",
            body = "This is Relay Official, where major Relay news and " +
                "announcements will appear — a major new feature, an " +
                "important improvement, or a significant announcement. " +
                "Never routine fixes, and never advertising.\n\n" +
                "Announcements are built into the app itself, so nothing " +
                "is downloaded and nothing about you is sent. You can't " +
                "reply here, but you can mute, categorise, block or " +
                "delete this conversation like any other. For help, " +
                "email support@getrelaysms.com.",
        ),
    )

    /**
     * Which catalog entries may be seeded now: everything the user
     * has not deleted, and nothing at all while Relay Official is
     * blocked (blocking means "stop showing me this" — a new app
     * version must not quietly recreate it behind the block; after
     * unblocking, the next list open seeds whatever is still
     * undeleted). Already-seeded entries are returned too — the
     * caller inserts with IGNORE, preserving the local read flag
     * and the original seed date — so seeding is idempotent and
     * safe on every list open.
     */
    fun seedableEntries(
        tombstonedIds: Set<String>,
        blocked: Boolean,
        catalog: List<Entry> = entries,
    ): List<Entry> = if (blocked) {
        emptyList()
    } else {
        catalog.filter { it.id !in tombstonedIds }.distinctBy { it.id }
    }
}
