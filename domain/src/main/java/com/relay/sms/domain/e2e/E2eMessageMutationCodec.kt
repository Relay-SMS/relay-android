/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Edit/delete-for-everyone wire envelopes (capability flags bit 4).
 *
 * An ordinary encrypted text to a capable peer travels as an
 * IDENTIFIED_TEXT / GROUP_IDENTIFIED_TEXT payload whose plaintext is
 * the strict JSON envelope `{v,id,rev,at,body}`: [id] is a stable
 * UUID minted once for the visible message row (a retry re-sends the
 * same envelope, never a new id), [rev] starts at 0, [at] is the
 * send time in epoch millis and [body] is the final text (signature
 * included, exactly what the sender's mirror row holds). A reply to
 * a capable peer instead keeps the TEXT_REPLY payload and carries
 * the same UUID in the reply envelope's optional `id` field (see
 * [com.relay.sms.domain.reply.E2eReplyEnvelope]) — an old build's
 * `ignoreUnknownKeys` decoder would skip it, but the capability gate
 * means an old build never receives either form: it gets the legacy
 * TEXT / TEXT_REPLY payload with no id at all.
 *
 * An edit or delete is a MESSAGE_EDIT / MESSAGE_DELETE (1:1) or
 * GROUP_MESSAGE_EDIT / GROUP_MESSAGE_DELETE (group) payload whose
 * plaintext is `{v,id,rev,at,body?}`: [rev] is the sender's
 * per-message revision (the original is 0, every mutation
 * increments it), [at] is the mutation time, and [body] is present
 * exactly for an edit. There is no edit window.
 *
 * Decoding is STRICT, unlike the reply envelope: the key set must be
 * exactly the contract's, the version must be 1, the id must be a
 * canonical lowercase UUID, revisions and timestamps must be in
 * range, and a delete must not carry a body. Anything else decodes
 * to null and the receiver drops it — a malformed envelope is never
 * displayed as message text and never applied as a mutation.
 *
 * Compact binary form (2026-12-18, flags2 bit 3): the JSON
 * envelope's fixed overhead is ~88 bytes, so even a two-letter
 * identified text needed two SMS segments and a delete (78
 * bytes) did too. The binary form —
 * `[0xC1][flags][uuid:16][rev varint][at varint][body?]`,
 * flags bit 0 = a body follows — has 25 bytes of overhead, so
 * a short text and every delete fit ONE segment. Same fields,
 * same strictness (exact timestamp, revision rules, a delete
 * carries no body); only sent to a peer (or group whose every
 * member) declared compact-binary capability, and the
 * byte decoders accept the legacy JSON form too, so a mixed
 * pair keeps working in both directions.
 *
 * Pure Kotlin, no Android APIs — fully unit-testable on the JVM.
 */
object E2eMessageMutationCodec {

    /** The encrypted-plaintext character cap the envelope must fit. */
    const val MAX_WIRE_CHARS: Int = 8_000

    private const val VERSION: Int = 1
    private val json: Json = Json { ignoreUnknownKeys = false }
    private val IDENTIFIED_KEYS: Set<String> = setOf("v", "id", "rev", "at", "body")
    private val DELETE_KEYS: Set<String> = setOf("v", "id", "rev", "at")

    /** One identified original text: the envelope an IDENTIFIED payload carries. */
    data class IdentifiedText(
        val id: String,
        val rev: Int,
        val at: Long,
        val body: String,
    )

    /**
     * One edit/delete mutation. [body] is the replacement text for
     * an edit and null for a delete — the payload type, not the
     * presence of the field alone, says which mutation this is, and
     * [decodeMutation] enforces that the two agree.
     */
    data class Mutation(
        val id: String,
        val rev: Int,
        val at: Long,
        val body: String?,
    )

    /** A fresh stable message UUID (canonical lowercase form). */
    fun newMessageId(): String = UUID.randomUUID().toString()

    /** Whether [id] is a canonical lowercase UUID, the only form the wire carries. */
    fun isValidMessageId(id: String): Boolean =
        runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

    /** Encodes one identified original text (revision 0 for a first send). */
    fun encodeIdentified(id: String, rev: Int, at: Long, body: String): String {
        require(isValidMessageId(id)) { "e2e message id must be a canonical UUID" }
        require(rev >= 0) { "revision must not be negative" }
        require(at > 0) { "timestamp must be positive" }
        return json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("v", VERSION)
                put("id", id)
                put("rev", rev)
                put("at", at)
                put("body", body)
            },
        )
    }

    /** Encodes one edit mutation ([body] is the replacement text). */
    fun encodeEdit(id: String, rev: Int, at: Long, body: String): String {
        require(rev >= 1) { "a mutation revision starts at 1" }
        require(body.isNotBlank()) { "an edit body must not be blank" }
        return encodeIdentified(id, rev, at, body)
    }

    /** Encodes one delete mutation (no body field at all). */
    fun encodeDelete(id: String, rev: Int, at: Long): String {
        require(isValidMessageId(id)) { "e2e message id must be a canonical UUID" }
        require(rev >= 1) { "a mutation revision starts at 1" }
        require(at > 0) { "timestamp must be positive" }
        return json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("v", VERSION)
                put("id", id)
                put("rev", rev)
                put("at", at)
            },
        )
    }

    /** Strictly decodes an identified original; null when malformed in any way. */
    fun decodeIdentified(plaintext: String): IdentifiedText? {
        val fields = strictFields(plaintext, IDENTIFIED_KEYS) ?: return null
        val body = fields.body ?: return null
        if (body.isEmpty()) return null
        return IdentifiedText(fields.id, fields.rev, fields.at, body)
    }

    /**
     * Strictly decodes one mutation. [isDelete] comes from the
     * payload type: a delete envelope must have no body field, an
     * edit envelope must carry a non-blank one. Null when malformed.
     */
    fun decodeMutation(plaintext: String, isDelete: Boolean): Mutation? {
        val fields = strictFields(
            plaintext,
            if (isDelete) DELETE_KEYS else IDENTIFIED_KEYS,
        ) ?: return null
        if (fields.rev < 1) return null
        if (!isDelete && fields.body.isNullOrBlank()) return null
        return Mutation(fields.id, fields.rev, fields.at, if (isDelete) null else fields.body)
    }

    /** Flags bit 0 of the binary form: a body follows the header. */
    private const val BINARY_FLAG_BODY: Int = 0x01

    /** Longest body the binary form accepts (the char cap, UTF-8 worst case). */
    private const val MAX_BODY_BYTES: Int = MAX_WIRE_CHARS * 4

    /** Encodes one identified original in the compact binary form. */
    fun encodeIdentifiedBinary(id: String, rev: Int, at: Long, body: String): ByteArray {
        require(body.isNotEmpty()) { "an identified body must not be empty" }
        return encodeBinary(id, rev, at, body)
    }

    /** Encodes one edit mutation in the compact binary form. */
    fun encodeEditBinary(id: String, rev: Int, at: Long, body: String): ByteArray {
        require(rev >= 1) { "a mutation revision starts at 1" }
        require(body.isNotBlank()) { "an edit body must not be blank" }
        return encodeBinary(id, rev, at, body)
    }

    /** Encodes one delete mutation in the compact binary form (25 bytes). */
    fun encodeDeleteBinary(id: String, rev: Int, at: Long): ByteArray {
        require(rev >= 1) { "a mutation revision starts at 1" }
        return encodeBinary(id, rev, at, null)
    }

    private fun encodeBinary(id: String, rev: Int, at: Long, body: String?): ByteArray {
        require(isValidMessageId(id)) { "e2e message id must be a canonical UUID" }
        require(rev >= 0) { "revision must not be negative" }
        require(at > 0) { "timestamp must be positive" }
        val writer = CompactBinaryCodec.Writer()
            .byte(CompactBinaryCodec.TAG_MUTATION)
            .byte(if (body != null) BINARY_FLAG_BODY else 0)
            .uuid(id)
            .varint(rev.toLong())
            .varint(at)
        if (body != null) writer.bytes(body.toByteArray(Charsets.UTF_8))
        return writer.build()
    }

    /**
     * Decodes an identified original from either form: the
     * compact binary form when the tag says so, the legacy
     * strict JSON otherwise. Null when malformed in any way.
     */
    @Suppress("ReturnCount")
    fun decodeIdentifiedBytes(plaintext: ByteArray): IdentifiedText? {
        if (!isBinary(plaintext)) {
            return decodeIdentified(plaintext.toString(Charsets.UTF_8))
        }
        val fields = decodeBinaryFields(plaintext) ?: return null
        val body = fields.body ?: return null
        if (body.isEmpty()) return null
        return IdentifiedText(fields.id, fields.rev, fields.at, body)
    }

    /**
     * Decodes one mutation from either form (see
     * [decodeIdentifiedBytes]). [isDelete] comes from the
     * payload type and must agree with the body flag.
     */
    @Suppress("ReturnCount")
    fun decodeMutationBytes(plaintext: ByteArray, isDelete: Boolean): Mutation? {
        if (!isBinary(plaintext)) {
            return decodeMutation(plaintext.toString(Charsets.UTF_8), isDelete)
        }
        val fields = decodeBinaryFields(plaintext) ?: return null
        if (fields.rev < 1) return null
        if (isDelete != (fields.body == null)) return null
        if (!isDelete && fields.body.isNullOrBlank()) return null
        return Mutation(fields.id, fields.rev, fields.at, if (isDelete) null else fields.body)
    }

    private fun isBinary(plaintext: ByteArray): Boolean =
        plaintext.isNotEmpty() &&
            (plaintext[0].toInt() and 0xFF) == CompactBinaryCodec.TAG_MUTATION

    /** Strict binary decode of the common fields; null when malformed. */
    @Suppress("ReturnCount")
    private fun decodeBinaryFields(plaintext: ByteArray): Fields? {
        val reader = CompactBinaryCodec.Reader(plaintext)
        if (reader.tag() != CompactBinaryCodec.TAG_MUTATION) return null
        val flags = reader.byte() ?: return null
        if (flags and BINARY_FLAG_BODY.inv() != 0) return null
        val id = reader.uuid() ?: return null
        val rev = reader.varint() ?: return null
        val at = reader.varint() ?: return null
        val body = if (flags and BINARY_FLAG_BODY != 0) {
            reader.restText(MAX_BODY_BYTES) ?: return null
        } else {
            null
        }
        val valid = rev in 0..Int.MAX_VALUE.toLong() && at > 0 && reader.exhausted()
        return if (valid) Fields(id, rev.toInt(), at, body) else null
    }

    /** The validated common fields of one envelope. */
    private data class Fields(val id: String, val rev: Int, val at: Long, val body: String?)

    private fun strictFields(plaintext: String, expectedKeys: Set<String>): Fields? {
        val obj = runCatching { json.parseToJsonElement(plaintext) as? JsonObject }.getOrNull()
        val version = (obj?.get("v") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        val id = (obj?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val rev = (obj?.get("rev") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        val at = (obj?.get("at") as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        val bodyElement = obj?.get("body")
        val body = (bodyElement as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val valid = obj != null &&
            obj.keys == expectedKeys &&
            version == VERSION &&
            id != null &&
            isValidMessageId(id) &&
            rev != null &&
            rev >= 0 &&
            at != null &&
            at > 0 &&
            (bodyElement == null || body != null)
        return if (valid) Fields(checkNotNull(id), checkNotNull(rev), checkNotNull(at), body) else null
    }
}
