/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.profile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.relay.sms.data.local.datastore.OwnProfileStore
import com.relay.sms.e2e.ProfileAvatarCodec
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Round 74 — the user's OWN profile (Settings → Profile / My
 * Avatar): the display name in DataStore
 * ([OwnProfileStore]) and the avatar image as a file in
 * filesDir. The phone is the source of truth: linked devices
 * never write here directly — a desktop/tablet edit arrives
 * as a `set_profile` write-back and the hub applies it
 * through this same repository (see
 * [com.relay.sms.sync.E2eSyncSource.setProfile]).
 *
 * Avatar files:
 * - `profile_avatar.jpg` — the picked image, center-cropped
 *   to a square and resized to at most
 *   [ProfileAvatarCodec.MAX_AVATAR_PX] px, JPEG quality 85.
 * - `profile_avatar_thumb.jpg` — the same image downscaled
 *   to [ProfileAvatarCodec.THUMBNAIL_PX] px, JPEG quality 70
 *   — the bytes that travel to peers (see
 *   [com.relay.sms.e2e.ProfileSender]). The full-size avatar
 *   never leaves the phone.
 *
 * A picked image that is not a valid image (wrong magic
 * bytes, undecodable, or over the pick cap) fails SOFT:
 * [AvatarSaveResult.InvalidImage] and the previous avatar
 * stays — the Settings screen shows "That image couldn't be
 * used" instead of crashing or storing a dead avatar.
 */
@Singleton
class OwnProfileRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: OwnProfileStore,
) {

    /** The own profile as last written (display name, write time, avatar hash). */
    val profile: Flow<OwnProfileStore.OwnProfile> = store.flow

    /**
     * The last stamp this process issued. Own writes stamp
     * MONOTONICALLY — max(now, last + 1) — never the raw wall
     * clock alone: two edits in one millisecond, or an edit
     * after the clock stepped backwards, otherwise produced a
     * stamp a peer's last-writer-wins merge could reject (or
     * tie-break by hash against), leaving the OLD avatar
     * showing on the peer with no later trigger to repair it.
     */
    private val lastIssuedStampMs = AtomicLong(0L)

    /**
     * The next own-write stamp: strictly greater than the
     * stored stamp, than every stamp issued this process, and
     * at least now. The stored read covers restarts and hub
     * snapshots applied with a future timestamp.
     */
    private suspend fun nextStamp(): Long {
        val stored = runCatching { store.flow.first().updatedAtMs }.getOrDefault(0L)
        return issueStamp(stored, System.currentTimeMillis())
    }

    /** Allocates one monotonic stamp above [storedMs] and [nowMs]. */
    private fun issueStamp(storedMs: Long, nowMs: Long): Long {
        while (true) {
            val last = lastIssuedStampMs.get()
            val next = monotonicStamp(nowMs, maxOf(storedMs, last))
            if (lastIssuedStampMs.compareAndSet(last, next)) return next
        }
    }

    /**
     * Re-stamps the current profile to [targetMs] without
     * changing its content, persisting the new stamp (the
     * avatar hash is rewritten at the target; the name is
     * untouched). The profile-request repair: a peer holding
     * a record stamped at/after ours with different content
     * would reject every resend last-writer-wins forever —
     * moving our stamp past theirs is what lets the resend
     * land. A target at/below the snapshot's stamp is a
     * no-op. Returns the snapshot to send.
     */
    suspend fun restamp(snapshot: Snapshot, targetMs: Long): Snapshot {
        if (targetMs <= snapshot.updatedAtMs) return snapshot
        runCatching { store.setAvatarHash(snapshot.avatarHashHex, targetMs) }
            .onFailure { t -> Timber.w(t, "OwnProfile: restamp write failed") }
        lastIssuedStampMs.accumulateAndGet(targetMs) { a, b -> maxOf(a, b) }
        return snapshot.copy(updatedAtMs = targetMs)
    }

    /** The stored avatar file, or null when no avatar is set. */
    fun avatarFile(): File? =
        File(context.filesDir, AVATAR_FILE_NAME).takeIf { it.exists() }

    /** The stored thumbnail file (the bytes that travel to peers), or null when none. */
    fun thumbnailFile(): File? =
        File(context.filesDir, THUMBNAIL_FILE_NAME).takeIf { it.exists() }

    /** The profile as a sendable snapshot: name, write time, hash, and thumbnail bytes. */
    suspend fun snapshot(): Snapshot {
        val current = store.flow.first()
        val thumbnail = runCatching { thumbnailFile()?.readBytes() }.getOrNull()
        // Legacy self-heal: a thumbnail saved before the chunk
        // cap was raised can exceed what the chunk transport
        // carries — sending it silently sent zero chunks.
        // Regenerate from the stored avatar instead of
        // requiring a re-pick. An invalid stored hash likewise
        // recomputes from the actual bytes (a bad hash used to
        // kill the whole profile packet, name included).
        if (thumbnail != null && thumbnail.size > ProfileAvatarCodec.TARGET_THUMBNAIL_BYTES) {
            regenerateThumbnail()?.let { return it }
        }
        // The hash must describe the actual thumbnail bytes:
        // a well-formed-but-wrong hash (or a hash with no
        // thumbnail, or a thumbnail with no hash) made every
        // resend deterministically un-storable on the peer.
        // Recompute from the bytes and repair the store.
        if (thumbnail != null) {
            val actual = ProfileAvatarCodec.avatarHashHex(thumbnail)
            if (current.avatarHashHex != actual) {
                val stamp = issueStamp(current.updatedAtMs, System.currentTimeMillis())
                runCatching { store.setAvatarHash(actual, stamp) }
                return Snapshot(current.displayName, stamp, actual, thumbnail)
            }
        }
        // Hash without a thumbnail: rebuild from the stored
        // avatar; if that fails, send name-only rather than
        // a hash no chunk can ever match.
        if (thumbnail == null && current.avatarHashHex != null) {
            regenerateThumbnail()?.let { return it }
        }
        return Snapshot(
            displayName = current.displayName,
            updatedAtMs = current.updatedAtMs,
            avatarHashHex = current.avatarHashHex.takeIf { thumbnail != null },
            thumbnailBytes = thumbnail,
        )
    }

    /** Rebuilds an oversize legacy thumbnail from the stored avatar; null on failure. */
    private suspend fun regenerateThumbnail(): Snapshot? = withContext(Dispatchers.IO) {
        runCatching {
            val avatarBytes = avatarFile()?.readBytes() ?: return@runCatching null
            val decoded = decodeSampled(avatarBytes) ?: return@runCatching null
            val square = centerCropSquare(decoded)
            if (square !== decoded) decoded.recycle()
            val thumb = resize(square, ProfileAvatarCodec.THUMBNAIL_PX)
            if (square !== thumb) square.recycle()
            val thumbBytes = jpegBytesFitting(
                thumb,
                ProfileAvatarCodec.THUMBNAIL_QUALITY_LADDER,
                ProfileAvatarCodec.TARGET_THUMBNAIL_BYTES,
            )
            thumb.recycle()
            if (thumbBytes == null) return@runCatching null
            File(context.filesDir, THUMBNAIL_FILE_NAME).writeBytes(thumbBytes)
            val hash = ProfileAvatarCodec.avatarHashHex(thumbBytes)
            val current = store.flow.first()
            val stamp = issueStamp(current.updatedAtMs, System.currentTimeMillis())
            store.setAvatarHash(hash, stamp)
            Snapshot(current.displayName, stamp, hash, thumbBytes)
        }.onFailure { t ->
            Timber.w(t, "OwnProfile: legacy thumbnail regeneration failed")
        }.getOrNull()
    }

    /** A sendable own profile: the name, its write time, the avatar hash, and the thumbnail. */
    data class Snapshot(
        val displayName: String?,
        val updatedAtMs: Long,
        val avatarHashHex: String?,
        val thumbnailBytes: ByteArray?,
    )

    /** Records a new display name (null clears it). Never throws. */
    suspend fun setDisplayName(name: String?): OwnProfileStore.OwnProfile {
        val normalized = ProfileAvatarCodec.normalizeDisplayName(name)
        return runCatching {
            store.setDisplayName(normalized, nextStamp())
        }.getOrElse { t ->
            Timber.w(t, "OwnProfile: display-name write failed")
            store.flow.first()
        }
    }

    /**
     * Stores the image at [uri] (a gallery pick) as the avatar:
     * validates the bytes, center-crops to a square, resizes to
     * at most 512 px, writes the avatar + thumbnail files, and
     * records the thumbnail's hash. Returns [AvatarSaveResult
     * .InvalidImage] when the bytes are not a usable image, and
     * keeps the previous avatar in that case. Never throws.
     */
    suspend fun setAvatarFromUri(uri: Uri): AvatarSaveResult = withContext(Dispatchers.IO) {
        // Bounded read: stop at the pick cap instead of
        // pulling an unbounded file into memory. A pick over
        // the cap is refused; a normal multi-MB photo is
        // accepted and downscaled by the sampled decode.
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { readCapped(it) }
        }.getOrNull() ?: return@withContext AvatarSaveResult.InvalidImage
        setAvatarFromBytes(bytes)
    }

    /** Reads at most [ProfileAvatarCodec.MAX_PICK_BYTES] + 1 bytes (the +1 proves oversize). */
    private fun readCapped(input: InputStream): ByteArray {
        val cap = ProfileAvatarCodec.MAX_PICK_BYTES + 1
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (out.size() < cap) {
            val read = input.read(buffer, 0, minOf(buffer.size, cap - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Stores a camera bitmap (from `TakePicturePreview`) as the
     * avatar: JPEG-encodes it first, then follows the same path
     * as [setAvatarFromBytes]. A null bitmap is an invalid pick.
     */
    suspend fun setAvatarFromBitmap(bitmap: Bitmap?): AvatarSaveResult =
        withContext(Dispatchers.IO) {
            if (bitmap == null) return@withContext AvatarSaveResult.InvalidImage
            val bytes = runCatching {
                ByteArrayOutputStream().also { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }.toByteArray()
            }.getOrNull() ?: return@withContext AvatarSaveResult.InvalidImage
            setAvatarFromBytes(bytes)
        }

    /**
     * Stores raw image [bytes] as the avatar (the shared path
     * for gallery picks and camera bitmaps). Validates the
     * magic bytes, decodes, center-crops to a square, resizes,
     * and writes both files. Never throws.
     */
    suspend fun setAvatarFromBytes(bytes: ByteArray): AvatarSaveResult =
        withContext(Dispatchers.IO) {
            if (!ProfileAvatarCodec.isValidImageBytes(bytes)) {
                return@withContext AvatarSaveResult.InvalidImage
            }
            val decoded = decodeSampled(bytes)
                ?: return@withContext AvatarSaveResult.InvalidImage
            encodeAndStore(decoded)
        }

    /**
     * Decodes [bytes] downsampled toward
     * [ProfileAvatarCodec.DECODE_TARGET_PX] — bounds first,
     * then a power-of-two sample size — so a multi-megapixel
     * pick never allocates a full-res bitmap. Every Bitmap
     * call is guarded end to end (even `BitmapFactory
     * .Options()` throws Stub! on plain JVM); null on any
     * failure.
     */
    private fun decodeSampled(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = ProfileAvatarCodec.decodeSampleSize(
                bounds.outWidth,
                bounds.outHeight,
                ProfileAvatarCodec.DECODE_TARGET_PX,
            )
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }.getOrNull()

    /** Center-crops, resizes, writes the avatar files and records the hash. Never throws. */
    private suspend fun encodeAndStore(decoded: Bitmap): AvatarSaveResult {
        return runCatching {
            val square = centerCropSquare(decoded)
            if (square !== decoded) decoded.recycle()
            val stored = resize(square, ProfileAvatarCodec.MAX_AVATAR_PX)
            val thumb = resize(square, ProfileAvatarCodec.THUMBNAIL_PX)
            if (stored !== square) square.recycle()
            // Re-encode down the quality ladder until each
            // file fits its cap — a valid pick is never
            // rejected for size, and bytes are never truncated
            // mid-JPEG. The final guard only trips if even the
            // lowest quality is oversize (pathological noise).
            val storedBytes = jpegBytesFitting(
                stored,
                ProfileAvatarCodec.STORED_QUALITY_LADDER,
                ProfileAvatarCodec.MAX_STORED_BYTES,
            )
            val thumbBytes = jpegBytesFitting(
                thumb,
                ProfileAvatarCodec.THUMBNAIL_QUALITY_LADDER,
                ProfileAvatarCodec.TARGET_THUMBNAIL_BYTES,
            )
            stored.recycle()
            thumb.recycle()
            if (storedBytes == null || thumbBytes == null) {
                return AvatarSaveResult.InvalidImage
            }
            writeFiles(storedBytes, thumbBytes)
            val hash = ProfileAvatarCodec.avatarHashHex(thumbBytes)
            store.setAvatarHash(hash, nextStamp())
            AvatarSaveResult.Saved(hash)
        }.onFailure { t ->
            Timber.w(t, "OwnProfile: avatar save failed")
        }.getOrElse { AvatarSaveResult.InvalidImage }
    }

    /** Removes the avatar: both files deleted, the hash cleared. The name is untouched. */
    suspend fun removeAvatar() {
        runCatching {
            avatarFile()?.delete()
            thumbnailFile()?.delete()
            store.setAvatarHash(null, nextStamp())
        }.onFailure { t ->
            Timber.w(t, "OwnProfile: avatar remove failed")
        }
    }

    /**
     * Applies a profile written back from a linked device
     * (the `set_profile` frame): the name through the same
     * store write the Settings screen uses, and the avatar
     * bytes (a base64 thumbnail from the desktop/tablet, at
     * most [ProfileAvatarCodec.MAX_THUMBNAIL_BYTES] bytes)
     * through the same file path — the desktop's pick is
     * already a 512 px JPEG, so it is stored as both the
     * avatar and the thumbnail. [clearAvatar] is the linked
     * device's Remove: both files deleted, the hash cleared
     * ([removeAvatar]) — the frame never carries bytes and
     * the clear flag together (the parse refuses that shape),
     * and the clear wins here if it ever did. Returns false
     * when the bytes fail validation (the name still applies
     * — a bad image must not veto a good name).
     */
    suspend fun applyFromLinkedDevice(
        displayName: String?,
        avatarBytes: ByteArray?,
        clearAvatar: Boolean = false,
    ): Boolean {
        setDisplayName(displayName)
        if (clearAvatar) {
            removeAvatar()
            return true
        }
        if (avatarBytes == null) return true
        if (avatarBytes.size > ProfileAvatarCodec.MAX_THUMBNAIL_BYTES ||
            !ProfileAvatarCodec.isValidImageBytes(avatarBytes)
        ) {
            return false
        }
        return runCatching {
            // The desktop/tablet pick is already small; store
            // it as both files so the Settings screen and the
            // peer thumbnail read the same bytes.
            File(context.filesDir, AVATAR_FILE_NAME).writeBytes(avatarBytes)
            File(context.filesDir, THUMBNAIL_FILE_NAME).writeBytes(avatarBytes)
            val hash = ProfileAvatarCodec.avatarHashHex(avatarBytes)
            store.setAvatarHash(hash, nextStamp())
            true
        }.onFailure { t ->
            Timber.w(t, "OwnProfile: linked-device avatar apply failed")
        }.getOrDefault(false)
    }

    /**
     * Round 74 — profile sync (client side): applies the hub's
     * `own_profile` frame wholesale. The hub is the source of
     * truth, so the frame applies unconditionally — even when
     * its timestamp is older than the local one (clock skew
     * between phone and tablet): the frame IS the confirmation
     * of the tablet's own `set_profile` write-back, and a
     * stale-frame guard here would leave the optimistic local
     * name standing after the hub rejected the change. The
     * hub's timestamp is stored as-is (the local clock never
     * re-stamps it). A null [avatarBytes] with a null hash
     * clears the avatar; a null [avatarBytes] WITH a hash
     * leaves the files untouched (the hub always sends the
     * thumbnail when a hash is present, so this is a corrupt
     * frame — the name still applies).
     */
    suspend fun applySnapshot(profile: OwnProfileStore.OwnProfile, avatarBytes: ByteArray?) {
        store.setDisplayName(profile.displayName, profile.updatedAtMs)
        when {
            avatarBytes != null -> {
                runCatching {
                    File(context.filesDir, AVATAR_FILE_NAME).writeBytes(avatarBytes)
                    File(context.filesDir, THUMBNAIL_FILE_NAME).writeBytes(avatarBytes)
                    val hash = ProfileAvatarCodec.avatarHashHex(avatarBytes)
                    store.setAvatarHash(hash, profile.updatedAtMs)
                }.onFailure { t ->
                    Timber.w(t, "OwnProfile: snapshot avatar apply failed")
                }
            }
            profile.avatarHashHex == null -> {
                runCatching {
                    File(context.filesDir, AVATAR_FILE_NAME).delete()
                    File(context.filesDir, THUMBNAIL_FILE_NAME).delete()
                    store.setAvatarHash(null, profile.updatedAtMs)
                }.onFailure { t ->
                    Timber.w(t, "OwnProfile: snapshot avatar clear failed")
                }
            }
            // Hash present but no bytes: corrupt frame — leave
            // the files and the stored hash untouched.
        }
    }

    private fun writeFiles(storedBytes: ByteArray, thumbBytes: ByteArray) {
        File(context.filesDir, AVATAR_FILE_NAME).writeBytes(storedBytes)
        File(context.filesDir, THUMBNAIL_FILE_NAME).writeBytes(thumbBytes)
    }

    /** Center-crops [bitmap] to a square (the middle of the longer side is dropped). */
    private fun centerCropSquare(bitmap: Bitmap): Bitmap {
        val side = minOf(bitmap.width, bitmap.height)
        if (bitmap.width == bitmap.height) return bitmap
        val x = (bitmap.width - side) / 2
        val y = (bitmap.height - side) / 2
        return Bitmap.createBitmap(bitmap, x, y, side, side)
    }

    /** Resizes [bitmap] so its longest side is at most [maxPx] (never upscales). */
    private fun resize(bitmap: Bitmap, maxPx: Int): Bitmap {
        val side = maxOf(bitmap.width, bitmap.height)
        if (side <= maxPx) return bitmap
        val scale = maxPx.toFloat() / side
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun jpegBytes(bitmap: Bitmap, quality: Int): ByteArray =
        ByteArrayOutputStream().also { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }.toByteArray()

    /** First ladder quality whose JPEG fits [maxBytes], or null if none does. */
    private fun jpegBytesFitting(bitmap: Bitmap, ladder: List<Int>, maxBytes: Int): ByteArray? {
        for (quality in ladder) {
            val bytes = jpegBytes(bitmap, quality)
            if (bytes.size <= maxBytes) return bytes
        }
        return null
    }

    /** The outcome of an avatar save: the stored thumbnail's hash, or a soft failure. */
    sealed interface AvatarSaveResult {
        /** Stored: the thumbnail hash now in the store (and in the next profile packet). */
        data class Saved(val avatarHashHex: String) : AvatarSaveResult

        /** Not a usable image (wrong bytes, undecodable, or an oversize thumbnail). */
        data object InvalidImage : AvatarSaveResult
    }

    companion object {
        /**
         * One monotonic stamp: at least [nowMs], and strictly
         * greater than [lastMs] — unless [lastMs] is already
         * the largest representable stamp, where it stays
         * (never wraps to a negative, instantly-stale stamp).
         * Pure.
         */
        internal fun monotonicStamp(nowMs: Long, lastMs: Long): Long =
            if (lastMs == Long.MAX_VALUE) lastMs else maxOf(nowMs, lastMs + 1)

        /** The stored avatar file in filesDir. */
        const val AVATAR_FILE_NAME = "profile_avatar.jpg"

        /** The transmitted thumbnail file in filesDir. */
        const val THUMBNAIL_FILE_NAME = "profile_avatar_thumb.jpg"
    }
}
