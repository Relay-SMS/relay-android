/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.stickers

/**
 * Round A (mobile only) — a custom sticker pack.
 *
 * The built-in Relay Mix pack (the flat 96-sticker WebP pack
 * bundled in the app) is NOT a stored [StickerPack]: it has
 * no Room row (the UI builds a synthetic pack for it), but
 * since Kristin 2026-12-14 it is removable from the manage
 * screen (freeing a Free pack slot) and reinstallable from
 * Discover, tracked by a local installed-state store. Every
 * pack here is a user-installed pack: IMPORTED
 * (from a zip, a signal.art link, or loose images), RECEIVED (a pack shared
 * to this phone — same storage, different install source for the gate),
 * PHONE (mirrored from the hub phone while this device is a linked
 * tablet — Sticker Round B pack sync) or BUILTIN (reserved; no built-in
 * pack is stored as a row in v1).
 *
 * Pack files live in `filesDir/sticker_packs/<id>/` (sticker files +
 * `manifest.json`); this model carries only metadata — the UI resolves a
 * sticker's file through [com.relay.sms.data.stickers.StickerPackFiles].
 * Sticker Round B syncs the hub phone's packs to linked devices
 * (desktop + tablet): the hub is the source of truth for PHONE packs.
 * Tablet pack upload closes the loop: a pack installed on a linked
 * device uploads to the hub and becomes a PHONE pack there and on
 * every other linked device, and a rename / removal / reorder on any
 * device replays to the hub (queued offline in
 * [PendingStickerPackChanges]) and back out in the hub's snapshot.
 * Removing a PHONE pack on a linked device tombstones it locally so
 * the next snapshot does not resurrect it before the hub confirms
 * the removal.
 */
data class StickerPack(
    /** Random UUID at import; stable per device, the dedup key. */
    val id: String,
    /** Required; blank titles are rejected at import. */
    val title: String,
    /** Optional. */
    val author: String?,
    /** File name of the cover sticker inside the pack dir. */
    val coverFile: String,
    val source: StickerPackSource,
    /** Epoch millis of the install. */
    val createdAt: Long,
    /** Number of stickers in the pack. */
    val stickerCount: Int,
    /** The stickers, in pack order. Empty when only metadata was loaded. */
    val items: List<StickerPackItem> = emptyList(),
    /**
     * For a pack installed from a Signal link, the hex pack key from
     * that link (stored from install time onward so the pack can be
     * sent on as its link). Null for custom packs and for Signal
     * packs installed before keys were stored — those send as a
     * pack file instead.
     */
    val signalPackKey: String? = null,
    /**
     * For a pack installed from a Telegram link (directly, from
     * a converted ZIP chosen in that flow, or received as a
     * link), the Telegram sticker-set name from that link —
     * case-sensitive, `[A-Za-z0-9_]{1,64}` — stored from
     * install time onward so the pack can be sent on as its
     * `https://t.me/addstickers/<name>` link. Null for custom
     * packs and for Telegram packs installed before set names
     * were stored — those send as a pack file instead.
     */
    val telegramSetName: String? = null,
    /**
     * For a Relay-hosted catalog pack, its catalog slug
     * (`[a-z0-9][a-z0-9-]{0,63}`), stored from install time
     * onward so the pack can be sent on as its one
     * `https://getrelaysms.com/stickers/<slug>` link. Null
     * for custom packs and for catalog packs installed
     * before slugs were stored — those fall back to the
     * unique-title catalog match at send time, then to a
     * pack file.
     */
    val relayCatalogSlug: String? = null,
    /**
     * Whether this pack is one of the active packs (Kristin
     * 2026-12-12): Free keeps 3 packs active — custom uploads
     * count — and the rest stay installed, visible dimmed with
     * a PRO pill, inaccessible, never deleted. Pro: all active.
     * Annotated by the repository on read; not a Room column.
     */
    val active: Boolean = true,
)

/** One sticker inside a [StickerPack]. */
data class StickerPackItem(
    /** File name inside the pack dir, e.g. `0.webp`. Never a path. */
    val file: String,
    /** The single emoji mapped to this sticker. */
    val emoji: String,
    /** Position in the pack, 0-based. */
    val sortOrder: Int,
)

/** Where a stored pack came from. */
enum class StickerPackSource {
    BUILTIN,
    IMPORTED,
    RECEIVED,

    /**
     * Sticker Round B — mirrored from the hub phone over the
     * device link. The hub's snapshot owns these rows: a PHONE
     * pack absent from the snapshot was removed on the phone
     * and leaves this device too.
     */
    PHONE,
}

/**
 * Sticker Round B — one pack of the hub phone's synced set, as
 * the mirror applies it: metadata plus each sticker's size +
 * SHA-256, so the store can tell a missing or stale local file
 * from a current one. The wire DTO maps to this at the sync
 * glue; the domain never sees the wire shape.
 */
data class SyncedStickerPack(
    val id: String,
    val title: String,
    val author: String?,
    val coverFile: String,
    /** Epoch millis of the install on the hub phone. */
    val createdAt: Long,
    val items: List<SyncedStickerPackItem>,
    /**
     * For a Signal-imported pack, the hex pack key from its
     * source link, so a linked device can send the pack on as
     * that one link instead of a pack file. Null for custom
     * packs and from an older peer that does not carry it.
     */
    val signalPackKey: String? = null,
    /**
     * For a Telegram-imported pack, the case-sensitive
     * sticker-set name from its source link, so a linked
     * device can send the pack on as that one link instead
     * of a pack file. Null for custom packs and from an
     * older peer that does not carry it — an omission never
     * erases a stored name.
     */
    val telegramSetName: String? = null,
    /**
     * For a Relay-hosted catalog pack, its catalog slug, so
     * a linked device can send the pack on as that one link
     * instead of a pack file. Null for custom packs and
     * from an older peer that does not carry it — an
     * omission never erases a stored slug.
     */
    val relayCatalogSlug: String? = null,
)

/**
 * A Relay catalog slug, only when it is exactly the
 * catalog's own shape: `[a-z0-9][a-z0-9-]{0,63}`. Anything
 * else — a malformed manifest field, a malformed sync
 * field — is dropped, never stored; the pack itself still
 * installs and syncs, it just sends as a file (or by the
 * unique-title match).
 */
fun validRelayCatalogSlug(slug: String?): String? =
    slug?.takeIf { RELAY_CATALOG_SLUG.matches(it) }

private val RELAY_CATALOG_SLUG = Regex("[a-z0-9][a-z0-9-]{0,63}")

/**
 * A Telegram sticker-set name, only when it is exactly the
 * shape a `t.me/addstickers/<name>` link carries:
 * `[A-Za-z0-9_]{1,64}`, case-sensitive (the name is kept
 * exactly as given, never folded). Anything else — a
 * malformed manifest field, a malformed sync field — is
 * dropped, never stored; the pack itself still installs
 * and syncs, it just sends as a file.
 */
fun validTelegramSetName(name: String?): String? =
    name?.takeIf { TELEGRAM_SET_NAME.matches(it) }

private val TELEGRAM_SET_NAME = Regex("[A-Za-z0-9_]{1,64}")

/** One sticker of a [SyncedStickerPack]. */
data class SyncedStickerPackItem(
    /** File name inside the pack dir, e.g. `0.webp`. Never a path. */
    val file: String,
    /** The single emoji mapped to this sticker. */
    val emoji: String,
    /** The file's size on the hub, in bytes (0 when unclaimed). */
    val sizeBytes: Long,
    /** The file's SHA-256 (lowercase hex), or null when unclaimed. */
    val sha256: String?,
)

/** Sticker Round B — one pack file a linked device still needs from the hub. */
data class StickerPackFileRef(
    val packId: String,
    val file: String,
)

/**
 * Tablet pack upload — how an announced pack relates to the
 * hub's store, decided before any file bytes move. The pack id
 * is the dedup key and the sticker file set + SHA-256s are the
 * content identity: the same id with the same content is the
 * same pack (a re-announce is a no-op apart from metadata),
 * the same id with different content is a conflict the hub
 * never overwrites, and anything malformed is invalid.
 */
enum class StickerPackUploadStatus {
    /** No pack with this id on the hub: pull every file, then install. */
    ABSENT,

    /** The hub holds this exact pack (same files, same digests). */
    IDENTICAL,

    /** The id exists on the hub with different sticker content. */
    CONFLICT,

    /** The announcement itself is malformed (names, sizes, digests). */
    INVALID,
}

/**
 * Tablet pack upload — the linked device's durable offline
 * queue of pack changes the hub has not confirmed yet. Local
 * edits land in the store immediately (the picker never waits
 * for the hub) and are recorded here; the sync layer replays
 * them on every (re)connect until the hub's snapshot or an
 * action result confirms them. A locally installed pack needs
 * no queue entry of its own: its IMPORTED / RECEIVED source
 * is the queue entry until the hub confirms the upload and
 * the pack becomes a PHONE pack.
 */
data class PendingStickerPackChanges(
    /** PHONE packs removed locally; the hub still holds them. */
    val removedPackIds: List<String> = emptyList(),

    /** PHONE packs renamed locally, pack id → the new title. */
    val renamedPacks: Map<String, String> = emptyMap(),

    /** The locally chosen pack order, or null when none is pending. */
    val packOrder: List<String>? = null,

    /** The locally chosen active pack ids, or null when none is pending. */
    val activePackIds: List<String>? = null,

    /**
     * Local packs whose id the hub holds with different
     * content. They stay local-only and are never re-announced
     * while the conflict stands, unless the user chose
     * [StickerPackConflictResolution.REPLACE_PHONE].
     */
    val conflictedPackIds: List<String> = emptyList(),

    /**
     * The user's chosen resolution per conflicted pack id,
     * recorded durably so it applies on reconnect. Only
     * [StickerPackConflictResolution.REPLACE_PHONE] stays
     * queued here: keep-both and keep-phone execute locally
     * at once and clear the conflict, so they need no queue
     * entry. A queued replace is the only thing that ever
     * lets an upload overwrite the hub's pack.
     */
    val conflictResolutions: Map<String, StickerPackConflictResolution> =
        emptyMap(),

    /**
     * Conflicted packs the user was already prompted about
     * once. The prompt never repeats (not on reconnect, not
     * on restart); the pack manage screen keeps a persistent
     * entry point to resolve it later.
     */
    val promptedConflictPackIds: List<String> = emptyList(),
)

/**
 * What the user chose for a pack whose id the hub holds with
 * different content. Nothing is overwritten or discarded
 * until one of these is picked explicitly.
 */
enum class StickerPackConflictResolution {
    /** Discard this device's copy; the phone's pack mirrors down. */
    KEEP_PHONE,

    /**
     * Overwrite the phone's pack with this device's copy.
     * Queued durably and announced with an explicit replace
     * flag; the hub overwrites only for that announcement.
     */
    REPLACE_PHONE,

    /**
     * Keep the phone's pack and install this device's copy
     * under a fresh id and a disambiguated title, which then
     * uploads as a new pack.
     */
    KEEP_BOTH,
}

/**
 * The keep-both title for [title]: `Cats` becomes `Cats (2)`,
 * or the next free number when that name is taken too
 * (case-insensitive, like pack ordering). Pure; the UI shows
 * exactly the name the store will install.
 */
fun disambiguatedStickerPackTitle(
    title: String,
    existingTitles: Collection<String>,
): String {
    val taken = existingTitles.map { it.trim().lowercase() }.toSet()
    var number = 2
    while ("${title.trim()} ($number)".lowercase() in taken) number++
    return "${title.trim()} ($number)"
}

/**
 * Which install path a pack arrived through (Kristin
 * 2026-12-14). Only [CUSTOM_CREATION] is Pro: creating a pack
 * from the user's own ZIP / image collection, or picking
 * individual sticker images to assemble one. Importing an
 * existing Signal or Telegram pack, and installing a pack a
 * Relay user sent, stay Free — the pack already exists; the
 * user is not creating it. Using, sending, sharing, renaming
 * and removing packs are never gated either, and a Pro lapse
 * never deletes a pack: Free keeps up to 3 installed packs
 * usable (the drawer overlay covers the rest until packs are
 * removed or Pro returns), Pro is unlimited.
 */
enum class StickerPackInstallSource {
    /** The user's own ZIP / images assembled into a new pack. Pro only. */
    CUSTOM_CREATION,

    /** An existing pack imported from a Signal link. Free. */
    SIGNAL_LINK,

    /**
     * An existing Telegram pack: its link downloads through
     * Relay's sticker proxy, or — when that is unavailable —
     * guides the user to convert it and the converted ZIP
     * chosen from that flow installs under this source. Free.
     */
    TELEGRAM_LINK,

    /** A pack a Relay user sent (pack card / offer install). Free. */
    RECEIVED_PACK,

    /**
     * A Relay-hosted catalog pack downloaded from Relay's own
     * server (Discover tab, Kristin 2026-12-14). Free, like
     * Signal/Telegram imports: the pack already exists. It
     * counts toward the Free 3-pack limit once installed.
     */
    RELAY_CATALOG,
}

/**
 * The install gate's one question: is Relay Pro active?
 * [StickerPackAccessPolicy.canInstall] decides what that
 * means per [StickerPackInstallSource]; the repository
 * enforces it on every install, so no entry point (manage
 * screen, deep link, received pack, tablet) can create a
 * custom pack on Free by reaching the store directly.
 */
interface StickerPackGate {
    /** True when Relay Pro is active right now. */
    fun isPro(): Boolean
}
