/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.dao.MessageDao
import com.relay.sms.data.local.db.dao.NoteDao
import com.relay.sms.data.local.db.dao.NoteMessageDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.local.db.entity.NoteEntity
import com.relay.sms.data.local.db.entity.NoteMessageEntity
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.DeviceMode
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Round 71 — the shared drive for the client-action sender tests:
 * a fake channel records every outbound frame, mock DAOs resolve
 * the local ids to hub ids, and the revert lambdas are plain
 * counters. Split out of [ClientActionSenderTest] when that class
 * crossed Detekt's LargeClass threshold (round 71 item 3 added
 * the read-receipt tests); the read-receipt suite lives in
 * [ClientActionSenderReadReceiptTest], the rest stays in
 * [ClientActionSenderTest].
 */
class FakeChannel : ClientSyncChannel {
    override val state: StateFlow<ClientConnectionState> =
        MutableStateFlow(ClientConnectionState.Disconnected)
    override val frames: SharedFlow<ServerFrame> =
        MutableSharedFlow(extraBufferCapacity = 64)
    val sent = mutableListOf<String>()
    var sendResult = true

    override suspend fun send(text: String): Boolean {
        sent += text
        return sendResult
    }
}

class Harness(
    val sender: ClientActionSender,
    val channel: FakeChannel,
    val conversationDao: ConversationDao,
    val messageDao: MessageDao,
    /** Round 36 phase 2 — the note DAOs (the note action tests seed them). */
    val noteDao: NoteDao,
    val noteMessageDao: NoteMessageDao,
)

fun harness(channelOnline: Boolean = true): Harness {
    val channel = FakeChannel().also { it.sendResult = channelOnline }
    val conversationDao = mockk<ConversationDao>(relaxed = true)
    val messageDao = mockk<MessageDao>(relaxed = true)
    coEvery { conversationDao.findById(7L) } returns ConversationEntity(
        id = 7L,
        threadId = null,
        addressesCsv = "+33612345678",
        displayName = null,
        hubConversationId = 7L,
        lastMessageAt = 1000L,
        lastMessagePreview = null,
    )
    coEvery { messageDao.findById(50L) } returns MessageEntity(
        id = 50L,
        conversationId = 7L,
        telephonyUri = null,
        address = "+33612345678",
        body = "hello",
        type = MessageType.SMS,
        direction = MessageDirection.INCOMING,
        date = 1700000000000,
        dateSent = null,
        read = true,
        status = MessageStatus.RECEIVED,
        hubMessageId = 50L,
    )
    val settings = mockk<AppSettingsSource>()
    coEvery { settings.hydratedOrNull() } returns AppSettings(mode = DeviceMode.CLIENT)
    // Round 36 phase 2 — the note DAOs resolve local ids to hub
    // ids (note 3 ↔ hub 30, entry 40 ↔ hub 400).
    val noteDao = mockk<NoteDao>(relaxed = true)
    val noteMessageDao = mockk<NoteMessageDao>(relaxed = true)
    coEvery { noteDao.findById(3L) } returns NoteEntity(
        id = 3L,
        uuid = "note-uuid",
        title = "Shopping",
        createdAt = 1000L,
        updatedAt = 1000L,
        lastMessageAt = null,
        lastMessagePreview = null,
        hubNoteId = 30L,
    )
    coEvery { noteMessageDao.findById(40L) } returns NoteMessageEntity(
        id = 40L,
        uuid = "msg-uuid",
        noteId = 3L,
        body = "milk",
        date = 1000L,
        hubNoteMessageId = 400L,
    )
    coEvery { noteDao.findByHubId(30L) } returns NoteEntity(
        id = 3L,
        uuid = "note-uuid",
        title = "Shopping",
        createdAt = 1000L,
        updatedAt = 1000L,
        lastMessageAt = null,
        lastMessagePreview = null,
        hubNoteId = 30L,
    )
    val sender = ClientActionSender(
        channel,
        conversationDao,
        messageDao,
        settings,
        noteDao,
        noteMessageDao,
        // Round 74 — the four write-backs live in their own
        // sender now; the harness drives the real one so the
        // E2E tests exercise the full awaited path.
        ClientWritebackSender(channel, conversationDao),
        ClientActionEncoder(conversationDao, messageDao, noteDao, noteMessageDao),
        ClientCallSender(channel, conversationDao),
    )
    return Harness(sender, channel, conversationDao, messageDao, noteDao, noteMessageDao)
}

fun sentFrame(h: Harness): JsonObject {
    assertThat(h.channel.sent).hasSize(1)
    return h.channel.sent.single().asActionObject()
}

fun String.asActionObject(): JsonObject = Json.parseToJsonElement(this).jsonObject

fun JsonObject.actionType(): String? = this["type"]?.jsonPrimitive?.content
