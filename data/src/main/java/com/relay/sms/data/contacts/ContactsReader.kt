/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.data.contacts

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.util.LruCache
import com.relay.sms.core.ext.normalizePhone
import com.relay.sms.core.ext.numbersMatchStrict
import com.relay.sms.domain.model.Contact
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.repository.ContactPhotoWriteResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import java.io.File
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lightweight cache around the system contact provider.
 *
 * We resolve `phoneNumber → displayName` lazily; the cache is invalidated whenever
 * the provider notifies a change ([invalidate], called from the ContentObserver
 * `MainApplication` registers at startup).
 *
 * A miss is only cached while `READ_CONTACTS` is granted: with the permission
 * denied the query comes back empty for every number, and caching that "miss"
 * would keep the fallback showing after the grant until the process restarts —
 * a grant is not a provider change, so the ContentObserver never invalidates
 * it. The lookup itself still runs (and still lets a `SecurityException`
 * propagate, which the block policy needs to tell "couldn't look" apart from
 * "unknown sender"); only the negative-cache write is gated.
 *
 * **Thread-safety.** This is a Hilt `@Singleton` consumed concurrently from receiver threads
 * (SmsDeliverReceiver, MmsDownloadedReceiver), Worker threads (TelephonySyncWorker), and
 * viewModelScopes (ConversationsViewModel.refreshContactNames).
 *
 * Slice 5 adds the detailed list read ([listAllDetailed]) and the photo
 * stream ([openPhotoStream]) for contact sync — the snapshot source
 * and the avatar bytes. Both go through the same provider the UI
 * already reads; no new permission, no new dependency.
 *
 * **v1.6.1 (audit PERF-07).** Le précédent `ConcurrentHashMap` non-borné laissait le
 * cache grossir indéfiniment : chaque numéro inconnu rencontré (SMS spam, codes 2FA,
 * livraisons) s'accumulait pour la durée de vie du processus. Sur deux ans d'usage =
 * potentiellement 10 000+ entrées ≈ 3 Mo heap permanent. Remplacé par [LruCache] (qui
 * est thread-safe et déjà disponible via `android.util` — pas de dep additionnelle).
 * Bornes choisies pour rester sous ~500 KB heap dans le pire cas : 500 entrées
 * positives × ~250 B = 125 KB ; 1000 entrées négatives × 50 B = 50 KB.
 */
@Singleton
class ContactsReader @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val resolver: ContentResolver get() = context.contentResolver
    private val cache = LruCache<String, CachedContact>(CONTACT_CACHE_MAX)
    private val negativeCache = LruCache<String, Long>(NEGATIVE_CACHE_MAX)

    /**
     * Contact-name live refresh — a version counter bumped on
     * every [invalidate] (i.e. on every provider change the
     * `MainApplication` ContentObserver sees, and on a photo
     * write). The ViewModels collect it through
     * [com.relay.sms.domain.repository.ContactRepository
     * .observeContactChanges] and re-run their in-memory
     * resolutions (list photos, thread member names) when it
     * moves — the Room display-name rows themselves are
     * refreshed by [com.relay.sms.data.repository
     * .ConversationMirror.refreshContactNames] and re-emit
     * through the repository flows. Bumping here, next to the
     * evict, keeps the two invalidations in one place: a caller
     * that evicts the cache can never forget the signal.
     */
    private val _changes = MutableStateFlow(0L)
    val changes: StateFlow<Long> get() = _changes.asStateFlow()

    /**
     * The contact behind [rawPhone], or null when no contact owns
     * that number.
     *
     * Round 44 — the `PhoneLookup` hit is VERIFIED before it is
     * believed: Android's provider matches on the last 7 digits
     * only (its `min_match` column), so a lookup for
     * `(610) 842-3232` returns the contact stored as
     * `(215) 842-3232` — and the wrong name used to be cached on
     * the conversation permanently. The result already carries the
     * matched number ([ContactsContract.PhoneLookup.NUMBER], index
     * 4), so the check costs no second query: every returned row
     * is compared against the queried number with
     * [numbersMatchStrict]; among the rows that match
     * strictly, a photo-bearing duplicate wins over a
     * photo-less one. A row with no number is skipped, never
     * trusted — fail closed, as everywhere a wrong attribution
     * costs more than a missing name.
     */
    fun lookupByPhone(rawPhone: String): Contact? {
        val key = rawPhone.normalizePhone()
        val now = System.currentTimeMillis()
        cache.get(key)?.let { cached ->
            if (!isStale(cached.cachedAtMs, now)) return cached.contact
            cache.remove(key)
        }
        negativeCache.get(key)?.let { cachedAtMs ->
            if (now - cachedAtMs < STALE_CACHE_TTL_MS) return null
            negativeCache.remove(key)
        }
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(rawPhone))
        val proj = arrayOf(
            ContactsContract.PhoneLookup._ID,
            ContactsContract.PhoneLookup.DISPLAY_NAME,
            ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI,
            // Round 43 — the full-size photo too: the 96dp Details
            // header and the desktop's avatar request read it (the
            // ~96px thumbnail pixelates at that size). The cursor
            // columns follow the projection order, so the full URI
            // is index 3 below.
            ContactsContract.PhoneLookup.PHOTO_URI,
            // Round 44 — the matched number itself ("the phone
            // number as the user entered it"): the strict check
            // reads it at index 4.
            ContactsContract.PhoneLookup.NUMBER,
            // The photo row id (index 5): versions the photo
            // URIs below — the URI itself is stable across a
            // photo replacement, so the image cache served the
            // OLD face forever (2026-12-09).
            ContactsContract.PhoneLookup.PHOTO_ID,
        )
        // Scan EVERY strict-matching row, not just the first:
        // duplicate contacts for one number are common (a synced
        // copy beside the local one), and the first row may be
        // the photo-less copy while a later row carries the
        // photo the user sees in their address book. Prefer a
        // thumbnail-bearing row, then a full-photo-only row,
        // then the first strict row. A full-photo-only contact
        // still exposes that photo as [Contact.photoUri] (the
        // thumbnail slot every avatar surface reads), with
        // [Contact.photoFullUri] keeping the same URI for the
        // large surfaces — otherwise initials showed despite an
        // address-book image.
        var best: Contact? = null
        var bestRank = Int.MAX_VALUE
        var sawRow = false
        resolver.query(uri, proj, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                sawRow = true
                val storedNumber = c.getString(4)
                if (storedNumber == null || !numbersMatchStrict(rawPhone, storedNumber)) {
                    continue
                }
                val photoId = if (c.isNull(5)) null else c.getLong(5)
                val thumbnail = versionedPhotoUri(c.getString(2), photoId)
                val full = versionedPhotoUri(c.getString(3), photoId)
                val rank = when {
                    thumbnail != null -> 0
                    full != null -> 1
                    else -> 2
                }
                if (rank < bestRank) {
                    bestRank = rank
                    best = Contact(
                        id = c.getLong(0),
                        displayName = c.getString(1),
                        phones = listOf(PhoneAddress.of(rawPhone)),
                        photoUri = thumbnail ?: full,
                        photoFullUri = full,
                    )
                }
            }
        }
        // Photo-less strict hit: PhoneLookup's photo columns
        // can be null while the contact DOES carry a photo —
        // some sync adapters store only the aggregate display
        // photo, or only the raw Photo blob, and never fill
        // PHOTO_THUMBNAIL_URI / PHOTO_URI. The address book
        // shows that image; Relay showed initials. Ask the
        // provider the other two ways before believing
        // "no photo" (see [fallbackPhotoUri]).
        val photoLess = best
        val resolved = if (photoLess != null && photoLess.photoUri == null) {
            val fallback = photoLess.id?.let { fallbackPhotoUri(it) }
            if (fallback == null) {
                photoLess
            } else {
                photoLess.copy(photoUri = fallback, photoFullUri = fallback)
            }
        } else {
            photoLess
        }?.let { contact ->
            contact.id?.let { contact.copy(emails = emailsForContact(it)) } ?: contact
        }
        // PII-free diagnostic: found/photo shape only, never
        // the number, name, or URI.
        Timber.i(
            "ContactsReader: lookup found=%s photo=%s",
            resolved != null,
            resolved?.photoUri != null,
        )
        if (resolved != null) {
            cache.put(key, CachedContact(resolved, now))
        } else if (!sawRow && hasContactsPermission()) {
            // Only a miss the provider could actually answer is worth
            // caching — see the class KDoc. With the permission denied
            // the lookup stays uncached, so the first lookup after the
            // grant re-queries instead of replaying a stale miss.
            // Rows that were all REJECTED by the strict check are
            // not a provider miss either: the real contact may be
            // created (or merged) moments later, and a negative
            // entry would hide it — re-query next time instead.
            negativeCache.put(key, now)
        }
        return resolved
    }

    /**
     * The photo PhoneLookup did not surface for [contactId],
     * or null. Two provider shapes, in order:
     *
     * 1. The aggregate display photo
     *    (`Contacts/<id>/photo`): some sync adapters store
     *    only this, leaving both PHOTO columns null. The URI
     *    is only returned after a stream actually opens —
     *    handing the UI a dead URI would swap initials for
     *    an empty circle.
     * 2. The raw Photo blob on a Data row: materialized to
     *    a cache file the image loader can read. Bounded
     *    size; anything larger is not a contact photo.
     *
     * Never throws: a provider refusal reads as no photo.
     */
    /** Emails for one contact, primary first; a provider failure reads as none. */
    private fun emailsForContact(contactId: Long): List<String> = runCatching {
        val rows = mutableListOf<Pair<Boolean, String?>>()
        resolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.ADDRESS,
                ContactsContract.CommonDataKinds.Email.IS_PRIMARY,
            ),
            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
            arrayOf(contactId.toString()),
            "${ContactsContract.CommonDataKinds.Email.IS_PRIMARY} DESC, " +
                "${ContactsContract.CommonDataKinds.Email._ID} ASC",
        )?.use { cursor ->
            val addressIndex = cursor.getColumnIndexOrThrow(
                ContactsContract.CommonDataKinds.Email.ADDRESS,
            )
            val primaryIndex = cursor.getColumnIndexOrThrow(
                ContactsContract.CommonDataKinds.Email.IS_PRIMARY,
            )
            while (cursor.moveToNext()) {
                rows += (cursor.getInt(primaryIndex) != 0) to cursor.getString(addressIndex)
            }
        }
        normalizeContactEmails(rows)
    }.getOrDefault(emptyList())

    /** Every contact's emails grouped by contact id, primary first. */
    private fun emailsByContactId(): Map<Long, List<String>> = runCatching {
        val rowsByContactId = mutableMapOf<Long, MutableList<Pair<Boolean, String?>>>()
        resolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                ContactsContract.CommonDataKinds.Email.ADDRESS,
                ContactsContract.CommonDataKinds.Email.IS_PRIMARY,
            ),
            null,
            null,
            "${ContactsContract.CommonDataKinds.Email.IS_PRIMARY} DESC, " +
                "${ContactsContract.CommonDataKinds.Email._ID} ASC",
        )?.use { cursor ->
            val contactIndex = cursor.getColumnIndexOrThrow(
                ContactsContract.CommonDataKinds.Email.CONTACT_ID,
            )
            val addressIndex = cursor.getColumnIndexOrThrow(
                ContactsContract.CommonDataKinds.Email.ADDRESS,
            )
            val primaryIndex = cursor.getColumnIndexOrThrow(
                ContactsContract.CommonDataKinds.Email.IS_PRIMARY,
            )
            while (cursor.moveToNext()) {
                val contactId = cursor.getLong(contactIndex)
                rowsByContactId.getOrPut(contactId) { mutableListOf() } +=
                    (cursor.getInt(primaryIndex) != 0) to cursor.getString(addressIndex)
            }
        }
        rowsByContactId.mapValues { (_, rows) -> normalizeContactEmails(rows) }
    }.getOrDefault(emptyMap())

    private fun fallbackPhotoUri(contactId: Long): String? {
        val displayUri = Uri.withAppendedPath(
            ContentUris.withAppendedId(
                ContactsContract.Contacts.CONTENT_URI,
                contactId,
            ),
            ContactsContract.Contacts.Photo.CONTENT_DIRECTORY,
        )
        val displayOpens = try {
            resolver.openInputStream(displayUri)?.use { it.read() >= 0 } == true
        } catch (e: Exception) {
            Timber.d(
                "ContactsReader: display photo unreadable (%s)",
                e.javaClass.simpleName,
            )
            false
        }
        if (displayOpens) return displayUri.toString()
        return try {
            var blob: ByteArray? = null
            resolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Photo.PHOTO),
                "${ContactsContract.Data.CONTACT_ID} = ? AND " +
                    "${ContactsContract.Data.MIMETYPE} = ?",
                arrayOf(
                    contactId.toString(),
                    ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE,
                ),
                null,
            )?.use { c ->
                while (blob == null && c.moveToNext()) {
                    val bytes = c.getBlob(0)
                    if (bytes != null && bytes.isNotEmpty() &&
                        bytes.size <= MAX_CONTACT_PHOTO_BLOB_BYTES
                    ) {
                        blob = bytes
                    }
                }
            }
            val bytes = blob ?: return null
            val dir = File(context.cacheDir, "contact-photos")
            if (!dir.exists()) dir.mkdirs()
            // Hash-named: the same path overwritten with a new
            // photo read as the cached old bitmap in the image
            // loader (2026-12-09).
            val hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(bytes).take(8)
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val file = File(dir, "$contactId-$hash.jpg")
            val tmp = File(dir, "$contactId.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return null
            }
            Uri.fromFile(file).toString()
        } catch (e: Exception) {
            Timber.d(
                "ContactsReader: photo blob unreadable (%s)",
                e.javaClass.simpleName,
            )
            null
        }
    }

    /**
     * Battery — the one-row readability probe behind
     * [com.relay.sms.domain.repository.ContactRepository
     * .probeContactsReadable]: asks the Contacts table for a
     * single `_ID` (the `QUERY_ARG_LIMIT` bundle, API 26+ — the
     * minSdk) and closes the cursor. A refused read throws
     * [SecurityException] out of the query, exactly as [listAll]
     * does; an empty address book returns normally. This replaces
     * a full Phone-table scan in the contact-sync readiness check,
     * which ran on every connect and every contact-change delta.
     */
    fun probeReadable() {
        val args = Bundle().apply {
            putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
        }
        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID),
            args,
            null,
        )?.use { it.moveToFirst() }
    }

    /** Read all visible contacts that have at least one phone number. Used by the new-message picker. */
    fun listAll(): List<Contact> {
        val proj = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
            // Full-size photo too, same fallback as the lookup:
            // a contact with only PHOTO_URI must not read as
            // photo-less in the picker / contact sync.
            ContactsContract.CommonDataKinds.Phone.PHOTO_URI,
            // Photo row id (index 5): versions the URIs, see
            // the lookup projection.
            ContactsContract.CommonDataKinds.Phone.PHOTO_ID,
        )
        val rows = mutableMapOf<Long, Contact>()
        resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            proj,
            null,
            null,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1)
                val number = c.getString(2) ?: continue
                val photoId = if (c.isNull(5)) null else c.getLong(5)
                val thumbnail = versionedPhotoUri(c.getString(3), photoId)
                val full = versionedPhotoUri(c.getString(4), photoId)
                val photo = thumbnail ?: full
                val existing = rows[id]
                if (existing == null) {
                    rows[id] = Contact(
                        id,
                        name,
                        listOf(PhoneAddress.of(number)),
                        photo,
                        full,
                    )
                } else {
                    rows[id] = existing.copy(
                        phones = existing.phones + PhoneAddress.of(number),
                        // A later phone row of the same contact may
                        // carry the photo the first row lacked.
                        photoUri = existing.photoUri ?: photo,
                        photoFullUri = existing.photoFullUri ?: full,
                    )
                }
            }
        }
        return rows.values.toList()
    }

    /**
     * Slice 5 — [listAll] plus the photo-staleness version
     * ([Contact.photoUpdatedAt]) per contact. The timestamp lives on
     * the Contacts table, not the Phone view, so it cannot be
     * projected from the [listAll] query: this is a second,
     * lightweight query on `ContactsContract.Contacts.CONTENT_URI`
     * for `_ID` + `CONTACT_LAST_UPDATED_TIMESTAMP`, joined in memory
     * by contact id. The existing [listAll] is untouched — the
     * compose picker keeps using it.
     */
    fun listAllDetailed(): List<Contact> {
        val timestamps = mutableMapOf<Long, Long>()
        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(
                ContactsContract.Contacts._ID,
                ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP,
            ),
            null,
            null,
            null,
        )?.use { c ->
            while (c.moveToNext()) {
                timestamps[c.getLong(0)] = c.getLong(1)
            }
        }
        val emailsByContactId = emailsByContactId()
        return listAll().map { contact ->
            // Same display-photo / blob fallback as the
            // lookup: the snapshot's hasPhoto drives the
            // desktop avatar, and a photo PhoneLookup's
            // columns miss must not read as photo-less there
            // either. Only photo-less contacts pay the query.
            val withPhoto = if (contact.photoUri == null) {
                val fallback = contact.id?.let { fallbackPhotoUri(it) }
                if (fallback == null) {
                    contact
                } else {
                    contact.copy(photoUri = fallback, photoFullUri = fallback)
                }
            } else {
                contact
            }
            val updatedAt = withPhoto.id?.let { timestamps[it] }
            val withEmails = withPhoto.copy(
                emails = withPhoto.id?.let { emailsByContactId[it] }.orEmpty(),
            )
            if (updatedAt == null) {
                withEmails
            } else {
                withEmails.copy(photoUpdatedAt = updatedAt)
            }
        }
    }

    /**
     * Slice 5 — opens the photo stream for the contact behind
     * [address], the way the phone's own UI reads it:
     * [lookupByPhone] (the same lookup, so the desktop's avatar for
     * a number is the contact the phone would show for it), then
     * `ContentResolver.openInputStream` on the photo URI.
     *
     * Round 43 — the FULL-SIZE photo (`PHOTO_URI`) first: the
     * desktop shows the avatar at 96dp+ in the detail pane, where
     * the ~96px thumbnail pixelates, and downscales fine for the
     * list. A contact with a thumbnail but no full photo (or an
     * unreadable full stream) falls back to the thumbnail — never
     * Unknown when a photo exists. Null when there is no contact,
     * no photo, or an unreadable stream. The caller closes the
     * stream.
     */
    fun openPhotoStream(address: String): InputStream? {
        // Contacts-permission fix — the lookup throws
        // `SecurityException` when READ_CONTACTS is denied, and it
        // used to sit outside the try below: a denied permission
        // escaped this function despite its "null when unreadable"
        // contract. The lookup itself stays throwing (the block
        // policy needs the exception to tell "couldn't look" from
        // "unknown sender") — only this call site swallows it, the
        // way `setPhoto` already does for its own lookup.
        val contact = try {
            lookupByPhone(address)
        } catch (e: SecurityException) {
            Timber.d("ContactsReader: photo lookup denied (%s)", e.javaClass.simpleName)
            return null
        } ?: return null
        return openStream(contact.photoFullUri) ?: openStream(contact.photoUri)
    }

    /**
     * Opens one photo URI, or null when it is missing or
     * unreadable — never a throw. The full photo tries first and
     * the thumbnail is the fallback (see [openPhotoStream]).
     */
    private fun openStream(uriString: String?): InputStream? {
        if (uriString == null) return null
        return try {
            resolver.openInputStream(Uri.parse(uriString))
        } catch (e: Exception) {
            // File gone, URI won't open, permission revoked — the
            // photo is unreadable, not a crash. The log carries the
            // exception TYPE only, never its message: a provider
            // error message can embed the photo URI, and contact
            // data never reaches the log.
            Timber.d("ContactsReader: photo stream unreadable (%s)", e.javaClass.simpleName)
            null
        }
    }

    /**
     * Round 3 — writes the photo for the contact behind [address]
     * (the same [lookupByPhone] the UI uses, so the desktop's photo
     * lands on the contact the phone shows for the number). An
     * existing PHOTO row is replaced, never duplicated; a contact
     * with no photo row gets one, on its first raw contact (a Data
     * row hangs off a raw contact, not the aggregate). The provider
     * bumps `CONTACT_LAST_UPDATED_TIMESTAMP` on the write, so the
     * next contact snapshot carries the new photo version.
     * [ContactPhotoWriteResult.NotFound] when there is no contact
     * (the phone never creates one for a photo set);
     * [ContactPhotoWriteResult.NoPermission] when WRITE_CONTACTS is
     * not granted. The cache invalidates on success: the cached
     * contact carries the old photo URI.
     */
    fun setPhoto(address: String, photoBytes: ByteArray): ContactPhotoWriteResult {
        val contactId = try {
            lookupByPhone(address)?.id
        } catch (e: SecurityException) {
            // READ_CONTACTS revoked (or never granted): the lookup
            // itself throws, and the write cannot proceed either.
            // The log carries the exception TYPE only, never its
            // message: a provider error message can embed contact
            // data, and contact data never reaches the log.
            Timber.d("ContactsReader: photo lookup failed (%s)", e.javaClass.simpleName)
            return ContactPhotoWriteResult.NoPermission
        }
        return try {
            // No contact, or a contact with no raw contact to hang
            // the Data row off: nothing to attach the photo to.
            val rawContactId = contactId?.let { findRawContactId(it) }
                ?: return ContactPhotoWriteResult.NotFound
            val values = ContentValues().apply {
                put(ContactsContract.CommonDataKinds.Photo.PHOTO, photoBytes)
            }
            val updated = resolver.update(
                ContactsContract.Data.CONTENT_URI,
                values,
                "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                arrayOf(
                    contactId.toString(),
                    ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE,
                ),
            )
            val written = if (updated == 0) {
                values.put(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
                values.put(
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE,
                )
                resolver.insert(ContactsContract.Data.CONTENT_URI, values) != null
            } else {
                true
            }
            if (written) {
                invalidate()
                ContactPhotoWriteResult.Ok
            } else {
                ContactPhotoWriteResult.Failed
            }
        } catch (e: SecurityException) {
            // WRITE_CONTACTS revoked between the check and the
            // write — not-granted, never a crash.
            Timber.d("ContactsReader: photo write denied (%s)", e.javaClass.simpleName)
            ContactPhotoWriteResult.NoPermission
        } catch (e: Exception) {
            // The log carries the exception TYPE only, never its
            // message: a provider error message can embed contact
            // data, and contact data never reaches the log.
            Timber.d("ContactsReader: photo write failed (%s)", e.javaClass.simpleName)
            ContactPhotoWriteResult.Failed
        }
    }

    /** The first raw contact of a contact (the photo row hangs off a raw contact, not the aggregate). */
    private fun findRawContactId(contactId: Long): Long? {
        var rawId: Long? = null
        resolver.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts._ID),
            "${ContactsContract.RawContacts.CONTACT_ID} = ?",
            arrayOf(contactId.toString()),
            null,
        )?.use { c ->
            if (c.moveToFirst()) rawId = c.getLong(0)
        }
        return rawId
    }

    fun invalidate() {
        cache.evictAll()
        negativeCache.evictAll()
        _changes.update { it + 1 }
    }

    /**
     * Round 44 — whether READ_CONTACTS is granted right now.
     * Internal: the repository exposes it so the stale-display-name
     * heal can tell "the provider answered, no contact" from "the
     * provider could not be asked".
     */
    internal fun hasContactsPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /** One cached lookup with its write time (the stale-entry TTL reads it). */
    private class CachedContact(
        val contact: Contact,
        val cachedAtMs: Long,
    )

    internal companion object {
        /** Max positive entries kept in RAM ; ~500 × 250 B = 125 KB ceiling. */
        const val CONTACT_CACHE_MAX = 500

        /** Max "no contact" entries kept in RAM ; bornes le pire cas SMS spam / 2FA. */
        const val NEGATIVE_CACHE_MAX = 1000

        /**
         * How long a negative or photo-less positive entry may
         * be replayed before the provider is asked again. The
         * ContentObserver invalidation should catch contact
         * edits, but a missed observer event (or a photo added
         * by a sync adapter that does not notify) otherwise
         * pinned initials for the whole process lifetime.
         * Photo-bearing entries do not expire here — they stay
         * until [invalidate], so a working avatar never flickers
         * back to initials on a TTL boundary.
         */
        const val STALE_CACHE_TTL_MS: Long = 5 * 60 * 1000L

        /** Largest raw Photo blob materialized as a contact photo. */
        const val MAX_CONTACT_PHOTO_BLOB_BYTES: Int = 2 * 1024 * 1024

        /**
         * Whether a cached contact must be revalidated at
         * [nowMs]. Pure. Photo-bearing contacts revalidate
         * too: the old rule cached them for the process
         * lifetime, so a replaced address-book photo never
         * re-read its new photo id (2026-12-09).
         */
        fun isStale(cachedAtMs: Long, nowMs: Long): Boolean =
            nowMs - cachedAtMs >= STALE_CACHE_TTL_MS

        /**
         * [uri] with the photo row id as a fragment, or [uri]
         * unchanged when either is absent. The contact photo
         * URI (`contacts/<id>/photo`) does not change when
         * the photo is replaced, and the image loader caches
         * by URI — memory and disk — so the old face showed
         * indefinitely. The fragment is ignored by the
         * provider and changes the cache key with the photo.
         * Pure.
         */
        fun versionedPhotoUri(uri: String?, photoId: Long?): String? =
            if (uri == null || photoId == null) uri else "$uri#photo$photoId"
    }
}

/**
 * Normalize address-book email rows for display, sync and sharing:
 * primary addresses first (stable within each group), trimmed,
 * blank/malformed rows dropped, duplicates removed case-insensitively
 * while preserving the first spelling.
 */
internal fun normalizeContactEmails(rows: List<Pair<Boolean, String?>>): List<String> {
    val seen = mutableSetOf<String>()
    return rows.sortedByDescending { it.first }.mapNotNull { (_, raw) ->
        val email = raw?.trim().orEmpty()
        val at = email.indexOf('@')
        val valid = at > 0 && at < email.lastIndex &&
            email.none { it.isWhitespace() || it.isISOControl() }
        if (!valid || !seen.add(email.lowercase())) null else email
    }
}
