/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.sync.SyncProtocol
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test

/**
 * Round 73 CI fix — split out of [ServerFrameParserTest]: the contacts + avatar,
 * attachment and call frames, and the client-side encoders.
 */
class ServerFrameParserContactsTest {

    // -- Client mode C4: contacts + avatar frames --------------------

    @Test fun `contacts batch parses`() {
        val frame = ServerFrameParser.parse(
            """{"type":"contacts","has_more":false,"contacts":[""" +
                """{"display_name":"Alice","phones":["+33611111111"],"has_photo":true,"photo_updated_at":7}]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.Contacts::class.java)
        val value = (frame as ServerFrame.Contacts).value
        assertThat(value.hasMore).isFalse()
        assertThat(value.contacts.single().displayName).isEqualTo("Alice")
        assertThat(value.contacts.single().photoUpdatedAt).isEqualTo(7L)
    }

    @Test fun `contact_updated parses with removed phones`() {
        val frame = ServerFrameParser.parse(
            """{"type":"contact_updated","contact":""" +
                """{"display_name":"Alice","phones":["+33611111111"],"has_photo":false},""" +
                """"removed_phones":["+33622222222"]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.ContactUpdated::class.java)
        val value = (frame as ServerFrame.ContactUpdated).value
        assertThat(value.contact.displayName).isEqualTo("Alice")
        assertThat(value.removedPhones).containsExactly("+33622222222").inOrder()
    }

    @Test fun `contact_deleted parses`() {
        val frame = ServerFrameParser.parse(
            """{"type":"contact_deleted","phones":["+33611111111"]}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.ContactDeleted::class.java)
        val value = (frame as ServerFrame.ContactDeleted).value
        assertThat(value.phones).containsExactly("+33611111111").inOrder()
    }

    @Test fun `contacts_error parses`() {
        val frame = ServerFrameParser.parse(
            """{"type":"contacts_error","code":"hub_no_contacts_access","message":"no permission"}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.ContactsError::class.java)
        val value = (frame as ServerFrame.ContactsError).value
        assertThat(value.code).isEqualTo(SyncProtocol.ContactsError.HUB_NO_CONTACTS_ACCESS)
        assertThat(value.message).isEqualTo("no permission")
    }

    @Test fun `attachment_chunk parses`() {
        val frame = ServerFrameParser.parse(
            """{"type":"attachment_chunk","attachment_id":"avatar:+33611111111","offset":0,""" +
                """"data_base64url":"AAEC","final":true,"sha256":"deadbeef","size_bytes":3}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.AttachmentChunk::class.java)
        val value = (frame as ServerFrame.AttachmentChunk).value
        assertThat(value.attachmentId).isEqualTo("avatar:+33611111111")
        assertThat(value.isFinal).isTrue()
        assertThat(value.sizeBytes).isEqualTo(3L)
    }

    @Test fun `encodeContactsRequest carries only the type`() {
        val json = ClientFrames.encodeContactsRequest()
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("contacts_request")
        assertThat(obj.size).isEqualTo(1)
    }

    @Test fun `encodeAvatarRequest carries type and address`() {
        val json = ClientFrames.encodeAvatarRequest(SyncProtocol.AvatarRequest("+33611111111"))
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("avatar_request")
        assertThat(obj["address"]?.jsonPrimitive?.content).isEqualTo("+33611111111")
    }

    @Test fun `encodeAttachmentRequest carries type, attachment id and message id`() {
        val json = ClientFrames.encodeAttachmentRequest(SyncProtocol.AttachmentRequest("42", "7"))
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("attachment_request")
        assertThat(obj["attachment_id"]?.jsonPrimitive?.content).isEqualTo("42")
        assertThat(obj["message_id"]?.jsonPrimitive?.content).isEqualTo("7")
    }

    @Test fun `encodeAttachmentUploadStart carries type and upload fields`() {
        val json = ClientFrames.encodeAttachmentUploadStart(
            SyncProtocol.AttachmentUploadStart(
                clientMessageId = "key-1",
                index = 0,
                mimeType = "image/jpeg",
                fileName = "photo.jpg",
                sizeBytes = 5L,
                sha256 = "deadbeef",
            ),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("attachment_upload_start")
        assertThat(obj["client_message_id"]?.jsonPrimitive?.content).isEqualTo("key-1")
        assertThat(obj["index"]?.jsonPrimitive?.content).isEqualTo("0")
        assertThat(obj["mime_type"]?.jsonPrimitive?.content).isEqualTo("image/jpeg")
        assertThat(obj["file_name"]?.jsonPrimitive?.content).isEqualTo("photo.jpg")
        assertThat(obj["size_bytes"]?.jsonPrimitive?.content).isEqualTo("5")
        assertThat(obj["sha256"]?.jsonPrimitive?.content).isEqualTo("deadbeef")
    }

    @Test fun `encodeAttachmentUploadChunk carries type and chunk fields`() {
        val json = ClientFrames.encodeAttachmentUploadChunk(
            SyncProtocol.AttachmentUploadChunk(
                clientMessageId = "key-1",
                index = 0,
                offset = 0L,
                dataBase64Url = "aGVsbG8",
                isFinal = true,
            ),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("attachment_upload_chunk")
        assertThat(obj["client_message_id"]?.jsonPrimitive?.content).isEqualTo("key-1")
        assertThat(obj["index"]?.jsonPrimitive?.content).isEqualTo("0")
        assertThat(obj["offset"]?.jsonPrimitive?.content).isEqualTo("0")
        assertThat(obj["data_base64url"]?.jsonPrimitive?.content).isEqualTo("aGVsbG8")
        assertThat(obj["final"]?.jsonPrimitive?.content).isEqualTo("true")
    }

    @Test fun `incoming_call parses with number and timestamp`() {
        val frame = ServerFrameParser.parse(
            """{"type":"incoming_call","number":"+33612345678","timestamp":1700000000000}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.IncomingCall::class.java)
        val value = (frame as ServerFrame.IncomingCall).value
        assertThat(value.number).isEqualTo("+33612345678")
        assertThat(value.timestamp).isEqualTo(1700000000000L)
    }

    @Test fun `call_state parses with state and number`() {
        val frame = ServerFrameParser.parse(
            """{"type":"call_state","state":"ringing","number":"+33612345678"}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.CallState::class.java)
        val value = (frame as ServerFrame.CallState).value
        assertThat(value.state).isEqualTo(SyncProtocol.CallState.RINGING)
        assertThat(value.number).isEqualTo("+33612345678")
    }

    @Test fun `dial_result parses ok and error`() {
        val ok = ServerFrameParser.parse("""{"type":"dial_result","ok":true}""")
        assertThat(ok).isInstanceOf(ServerFrame.DialResult::class.java)
        assertThat((ok as ServerFrame.DialResult).value.ok).isTrue()
        val refused = ServerFrameParser.parse(
            """{"type":"dial_result","ok":false,"error":"permission_denied"}""",
        )
        assertThat(refused).isInstanceOf(ServerFrame.DialResult::class.java)
        val value = (refused as ServerFrame.DialResult).value
        assertThat(value.ok).isFalse()
        assertThat(value.error).isEqualTo(SyncProtocol.DialResult.PERMISSION_DENIED)
    }

    @Test fun `a malformed incoming_call is Malformed`() {
        val frame = ServerFrameParser.parse("""{"type":"incoming_call","number":"+33612345678"}""")
        assertThat(frame).isEqualTo(ServerFrame.Malformed)
    }

    @Test fun `encodeDialRequest carries type and number`() {
        val json = ClientFrames.encodeDialRequest(SyncProtocol.DialRequest("+33612345678"))
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("dial_request")
        assertThat(obj["number"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
    }

    @Test fun `end_call_result parses ok and error`() {
        val ok = ServerFrameParser.parse("""{"type":"end_call_result","ok":true}""")
        assertThat(ok).isInstanceOf(ServerFrame.EndCallResult::class.java)
        assertThat((ok as ServerFrame.EndCallResult).value.ok).isTrue()
        val refused = ServerFrameParser.parse(
            """{"type":"end_call_result","ok":false,"error":"no_call"}""",
        )
        assertThat(refused).isInstanceOf(ServerFrame.EndCallResult::class.java)
        val value = (refused as ServerFrame.EndCallResult).value
        assertThat(value.ok).isFalse()
        assertThat(value.error).isEqualTo(SyncProtocol.EndCallResult.NO_CALL)
    }

    @Test fun `encodeEndCallRequest carries only its type`() {
        val json = ClientFrames.encodeEndCallRequest()
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("end_call_request")
        assertThat(obj.size).isEqualTo(1)
    }

    @Test fun `encodeSendTyping carries type, conversation id and typing`() {
        val start = ClientFrames.encodeSendTyping(SyncProtocol.SendTyping("42", true))
        val startObj: JsonObject = SyncProtocol.json.parseToJsonElement(start).jsonObject
        assertThat(startObj["type"]?.jsonPrimitive?.content).isEqualTo("send_typing")
        assertThat(startObj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("42")
        assertThat(startObj["typing"]?.jsonPrimitive?.boolean).isTrue()
        val stop = ClientFrames.encodeSendTyping(SyncProtocol.SendTyping("42", false))
        val stopObj: JsonObject = SyncProtocol.json.parseToJsonElement(stop).jsonObject
        assertThat(stopObj["typing"]?.jsonPrimitive?.boolean).isFalse()
    }

    @Test fun `encodeSendReadReceipt carries type, hub conversation id and watermark`() {
        val json = ClientFrames.encodeSendReadReceipt(
            SyncProtocol.SendReadReceipt("7", 1732800000000L),
        )
        val obj: JsonObject = SyncProtocol.json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("send_read_receipt")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("7")
        assertThat(obj["read_up_to"]?.jsonPrimitive?.long).isEqualTo(1732800000000L)
    }
}
