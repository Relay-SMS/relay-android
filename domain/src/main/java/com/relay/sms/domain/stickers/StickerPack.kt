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
 * The built-in "Relay" pack (the 38 Twemoji in
 * [com.relay.sms.ui.components.STICKER_EMOJIS]) is NOT a
 * [StickerPack]: it stays a hardcoded list, has no Room row, no 3-dot menu
 * and cannot be removed. Every pack here is a user-installed pack: IMPORTED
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
)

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
 * Round A — which install path a pack arrived through. The gate applies
 * ONLY to [SELF_IMPORT] (the plus icon); installing a [RECEIVED_PACK]
 * is never gated, even after a trial ends.
 */
enum class StickerPackInstallSource {
    SELF_IMPORT,
    RECEIVED_PACK,
}

/**
 * The install gate. ONLY the plus-icon install flow consults this;
 * sharing, sending from an installed pack, receiving a friend's pack
 * and the built-in pack are never gated.
 *
 * Barebones licensing: free up to three packs, unlimited with Relay
 * Pro (custom uploads are self-imports, so they count the same way).
 * Trial end / Pro lapse never revokes installed packs, only the
 * ability to install NEW packs via the plus icon.
 */
interface StickerPackGate {
    /**
     * True when Relay Pro is active: every pack is active.
     * Installing is never refused (Kristin 2026-12-12) — a
     * Free install beyond the 3 active packs lands inactive,
     * visible dimmed, until the user swaps it in.
     */
    fun isPro(): Boolean
}
