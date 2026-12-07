/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.details

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Details Share — hand the contact to another app as a vCard.
 *
 * On the hub phone a saved contact shares the provider's own
 * vCard (every number, email and photo the address book holds),
 * copied into the cache so the chooser target reads a plain
 * file. On a linked tablet (and for an unknown number anywhere)
 * the card is generated from what Relay knows: the display
 * name, this thread's number and the synced email addresses.
 * Nothing is written to the local contacts provider.
 *
 * Returns false when no share target could be opened, so the
 * caller can say so instead of failing silently.
 */
internal suspend fun shareContact(
    context: Context,
    displayName: String,
    number: String,
    emails: List<String>,
    contactId: Long?,
    chooserTitle: String,
): Boolean {
    val file = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "contact_share").apply { mkdirs() }
            val target = File(dir, contactShareFileName(displayName, number))
            val providerBytes = contactId?.let { providerVCardBytes(context, it) }
            if (providerBytes != null) {
                target.writeBytes(providerBytes)
            } else {
                target.writeText(buildContactVCard(displayName, number, emails))
            }
            target
        }.getOrNull()
    } ?: return false
    return runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/x-vcard"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, chooserTitle))
        true
    }.getOrDefault(false)
}

/** The provider vCard bytes for [contactId], or null when unreadable. */
private fun providerVCardBytes(context: Context, contactId: Long): ByteArray? = runCatching {
    val lookupKey = context.contentResolver.query(
        Uri.withAppendedPath(
            ContactsContract.Contacts.CONTENT_URI,
            contactId.toString(),
        ),
        arrayOf(ContactsContract.Contacts.LOOKUP_KEY),
        null,
        null,
        null,
    )?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: return null
    val vcardUri = Uri.withAppendedPath(
        ContactsContract.Contacts.CONTENT_VCARD_URI,
        Uri.encode(lookupKey),
    )
    context.contentResolver.openInputStream(vcardUri)?.use { it.readBytes() }
        ?.takeIf { it.isNotEmpty() }
}.getOrNull()

/**
 * A vCard 3.0 for the generated-card path. Values are escaped
 * per RFC 2426 (backslash, comma, semicolon, newline) so a name
 * can never break out of its line.
 */
internal fun buildContactVCard(
    displayName: String,
    number: String,
    emails: List<String>,
): String {
    val name = displayName.trim().ifEmpty { number.trim() }
    return buildString {
        append("BEGIN:VCARD\r\n")
        append("VERSION:3.0\r\n")
        append("FN:").append(escapeVCardValue(name)).append("\r\n")
        if (number.isNotBlank()) {
            append("TEL;TYPE=CELL:").append(escapeVCardValue(number.trim())).append("\r\n")
        }
        emails.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { email ->
            append("EMAIL:").append(escapeVCardValue(email)).append("\r\n")
        }
        append("END:VCARD\r\n")
    }
}

private fun escapeVCardValue(value: String): String = value
    .replace("\\", "\\\\")
    .replace("\r\n", "\\n")
    .replace("\n", "\\n")
    .replace("\r", "\\n")
    .replace(",", "\\,")
    .replace(";", "\\;")

/** A safe `.vcf` file name from the display name (number fallback). */
internal fun contactShareFileName(displayName: String, number: String): String {
    val base = displayName.trim().ifEmpty { number.trim() }
        .replace(Regex("[^\\p{L}\\p{N} _-]+"), "")
        .trim()
        .ifEmpty { "contact" }
    return "$base.vcf"
}
