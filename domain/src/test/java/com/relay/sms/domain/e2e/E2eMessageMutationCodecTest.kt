/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.reply.E2eReplyEnvelope
import com.relay.sms.domain.reply.ReplyQuote
import org.junit.jupiter.api.Test

/**
 * Edit/delete envelope codec tests: the strict
 * `{v,id,rev,at,body?}` shape, canonical UUIDs, and the reply
 * envelope's optional id. Every test ends with a void assertion —
 * JUnit silently skips a `@Test` whose body returns a value.
 */
class E2eMessageMutationCodecTest {

    private companion object {
        const val ID = "123e4567-e89b-12d3-a456-426614174000"
        const val AT = 1_700_000_000_000L
    }

    @Test
    fun `identified text round-trips with a stable id`() {
        val encoded = E2eMessageMutationCodec.encodeIdentified(ID, rev = 0, at = AT, body = "hi")

        val decoded = E2eMessageMutationCodec.decodeIdentified(encoded)

        assertThat(decoded).isNotNull()
        assertThat(decoded!!.id).isEqualTo(ID)
        assertThat(decoded.rev).isEqualTo(0)
        assertThat(decoded.at).isEqualTo(AT)
        assertThat(decoded.body).isEqualTo("hi")
    }

    @Test
    fun `edit and delete mutations round-trip`() {
        val edit = E2eMessageMutationCodec.encodeEdit(ID, rev = 2, at = AT, body = "fixed")
        val delete = E2eMessageMutationCodec.encodeDelete(ID, rev = 3, at = AT)

        val decodedEdit = E2eMessageMutationCodec.decodeMutation(edit, isDelete = false)
        val decodedDelete = E2eMessageMutationCodec.decodeMutation(delete, isDelete = true)

        assertThat(decodedEdit!!.body).isEqualTo("fixed")
        assertThat(decodedEdit.rev).isEqualTo(2)
        assertThat(decodedDelete!!.body).isNull()
        assertThat(decodedDelete.rev).isEqualTo(3)
        assertThat(delete).doesNotContain("body")
    }

    @Test
    fun `a delete carrying a body and an edit without one are both malformed`() {
        val deleteWithBody = E2eMessageMutationCodec.encodeEdit(ID, rev = 1, at = AT, body = "x")
        val editWithoutBody = E2eMessageMutationCodec.encodeDelete(ID, rev = 1, at = AT)

        assertThat(E2eMessageMutationCodec.decodeMutation(deleteWithBody, isDelete = true))
            .isNull()
        assertThat(E2eMessageMutationCodec.decodeMutation(editWithoutBody, isDelete = false))
            .isNull()
    }

    @Test
    fun `strict decode rejects unknown keys wrong version and string numbers`() {
        val extra = """{"v":1,"id":"$ID","rev":1,"at":$AT,"body":"x","extra":true}"""
        val wrongVersion = """{"v":2,"id":"$ID","rev":1,"at":$AT,"body":"x"}"""
        val stringRev = """{"v":1,"id":"$ID","rev":"1","at":$AT,"body":"x"}"""
        val missingBody = """{"v":1,"id":"$ID","rev":0,"at":$AT}"""

        assertThat(E2eMessageMutationCodec.decodeMutation(extra, isDelete = false)).isNull()
        assertThat(E2eMessageMutationCodec.decodeMutation(wrongVersion, isDelete = false))
            .isNull()
        assertThat(E2eMessageMutationCodec.decodeMutation(stringRev, isDelete = false)).isNull()
        assertThat(E2eMessageMutationCodec.decodeIdentified(missingBody)).isNull()
    }

    @Test
    fun `strict decode rejects non-canonical ids and bad revisions`() {
        val upper = """{"v":1,"id":"${ID.uppercase()}","rev":0,"at":$AT,"body":"x"}"""
        val notUuid = """{"v":1,"id":"not-a-uuid","rev":0,"at":$AT,"body":"x"}"""
        val negativeRev = """{"v":1,"id":"$ID","rev":-1,"at":$AT,"body":"x"}"""
        val zeroRevMutation = E2eMessageMutationCodec.encodeIdentified(ID, 0, AT, "x")
        val blankEdit = """{"v":1,"id":"$ID","rev":1,"at":$AT,"body":"  "}"""

        assertThat(E2eMessageMutationCodec.decodeIdentified(upper)).isNull()
        assertThat(E2eMessageMutationCodec.decodeIdentified(notUuid)).isNull()
        assertThat(E2eMessageMutationCodec.decodeIdentified(negativeRev)).isNull()
        assertThat(E2eMessageMutationCodec.decodeMutation(zeroRevMutation, isDelete = false))
            .isNull()
        assertThat(E2eMessageMutationCodec.decodeMutation(blankEdit, isDelete = false)).isNull()
    }

    @Test
    fun `new message ids are canonical uuids`() {
        val id = E2eMessageMutationCodec.newMessageId()

        assertThat(E2eMessageMutationCodec.isValidMessageId(id)).isTrue()
        assertThat(E2eMessageMutationCodec.isValidMessageId(ID.uppercase())).isFalse()
    }

    @Test
    fun `reply envelope carries the id only when given one`() {
        val quote = ReplyQuote(senderAddress = "+33611111111", text = "original")

        val legacy = E2eReplyEnvelope.encode(quote, "reply")
        val identified = E2eReplyEnvelope.encode(quote, "reply", ID)

        assertThat(E2eReplyEnvelope.decode(legacy)?.e2eMessageId).isNull()
        assertThat(E2eReplyEnvelope.decode(identified)?.e2eMessageId).isEqualTo(ID)
        assertThat(E2eReplyEnvelope.decode(identified)?.body).isEqualTo("reply")
    }

    @Test
    fun `reply envelope with a malformed id is malformed`() {
        val encoded = """{"v":1,"q":null,"t":"original","b":"reply","id":"nope"}"""

        assertThat(E2eReplyEnvelope.decode(encoded)).isNull()
    }
}
