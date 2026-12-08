/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Round 36 phase 2 — the hub note engine, driven without a socket:
 * a fake [NoteSyncSource] holds the notes and entries, and the
 * harness records every outbound frame. Pinned here: the stream
 * phase (snapshot → per-note pages, the `since_note_message_id`
 * delta, `new_only` list-only), the write-back answers, and the
 * live collectors (note diff + edits + entry deletions).
 */
class NoteSyncEngineTest {

    private class FakeNoteSyncSource : NoteSyncSource {
        val notesFlow = MutableStateFlow<List<SyncedNote>>(emptyList())
        val editedFlow = MutableStateFlow<List<EditedNoteMessage>>(emptyList())
        val entryIdsFlow = MutableStateFlow<List<NoteMessageRef>>(emptyList())
        val messagesByNote = mutableMapOf<Long, MutableList<SyncedNoteMessage>>()
        var maxMessageId = 0L
        var createResult: (String, String) -> CreateNoteResult =
            { _, title -> CreateNoteResult.Created(sampleNote(99, title)) }
        var saveResult: (String, Long, String, List<SyncProtocol.SendAttachment>?) ->
        SaveNoteMessageResult = { _, _, _, _ -> SaveNoteMessageResult.Saved(42L) }
        var actionResult: ActionResult = ActionResult(ok = true)
        val calls = mutableListOf<String>()

        /** Round 71 item 18 — the quoted target's hub id from the last save. */
        var lastSaveReplyTo: Long? = null

        fun store(message: SyncedNoteMessage) {
            val noteId = message.noteId.toLong()
            val list = messagesByNote.getOrPut(noteId) { mutableListOf() }
            list.removeAll { it.id == message.id }
            list.add(message)
            maxMessageId = maxOf(maxMessageId, message.id.toLong())
            publishEntryIds()
        }

        /** Deletes one entry from a note that stays — the phone-local delete. */
        fun deleteEntry(noteId: Long, messageId: Long) {
            messagesByNote[noteId]?.removeAll { it.id.toLong() == messageId }
            publishEntryIds()
        }

        /** Deletes a whole note: its entries cascade, then the note row goes. */
        fun deleteWholeNote(noteId: Long) {
            messagesByNote.remove(noteId)
            publishEntryIds()
            notesFlow.value = notesFlow.value.filter { it.id.toLong() != noteId }
        }

        private fun publishEntryIds() {
            entryIdsFlow.value = messagesByNote.entries
                .flatMap { (noteId, messages) ->
                    messages.map { NoteMessageRef(it.id.toLong(), noteId) }
                }
                .sortedBy { it.id }
        }

        override suspend fun notes(): List<SyncedNote> = notesFlow.value

        override fun observeNotes(): Flow<List<SyncedNote>> = notesFlow

        override suspend fun totalNotes(): Int = notesFlow.value.size

        override suspend fun maxNoteMessageId(): Long = maxMessageId

        override suspend fun noteMessagesBefore(
            noteId: Long,
            beforeId: Long,
            limit: Int,
        ): List<SyncedNoteMessage> {
            val all = (messagesByNote[noteId] ?: emptyList())
                .sortedByDescending { it.id.toLong() }
            val filtered = if (beforeId == 0L) all else all.filter { it.id.toLong() < beforeId }
            return filtered.take(limit)
        }

        override suspend fun noteMessagesAfter(
            noteId: Long,
            afterId: Long,
        ): List<SyncedNoteMessage> =
            (messagesByNote[noteId] ?: emptyList())
                .filter { it.id.toLong() > afterId }
                .sortedBy { it.id.toLong() }

        override suspend fun noteMessagesAfterAll(afterId: Long): List<SyncedNoteMessage> =
            messagesByNote.values.flatten()
                .filter { it.id.toLong() > afterId }
                .sortedBy { it.id.toLong() }

        override suspend fun noteMessageById(messageId: Long): SyncedNoteMessage? =
            messagesByNote.values.flatten().firstOrNull { it.id.toLong() == messageId }

        override fun observeEditedMessages(): Flow<List<EditedNoteMessage>> = editedFlow

        override fun observeNoteMessageIds(): Flow<List<NoteMessageRef>> = entryIdsFlow

        override suspend fun createNote(clientNoteId: String, title: String): CreateNoteResult {
            calls += "createNote:$title"
            return createResult(clientNoteId, title)
        }

        override suspend fun saveNoteMessage(
            clientMessageId: String,
            noteId: Long,
            body: String,
            attachments: List<SyncProtocol.SendAttachment>?,
            replyToMessageId: Long?,
        ): SaveNoteMessageResult {
            calls += "saveNoteMessage:$noteId"
            lastSaveReplyTo = replyToMessageId
            return saveResult(clientMessageId, noteId, body, attachments)
        }

        override suspend fun editNoteMessage(
            noteId: Long,
            messageId: Long,
            body: String,
        ): ActionResult {
            calls += "editNoteMessage:$noteId:$messageId"
            return actionResult
        }

        override suspend fun renameNote(noteId: Long, title: String): ActionResult {
            calls += "renameNote:$noteId"
            return actionResult
        }

        override suspend fun setNoteColor(noteId: Long, color: String?): ActionResult {
            calls += "setNoteColor:$noteId:$color"
            return actionResult
        }

        override suspend fun deleteNote(noteId: Long): ActionResult {
            calls += "deleteNote:$noteId"
            return actionResult
        }

        override suspend fun deleteNoteMessage(noteId: Long, messageId: Long): ActionResult {
            calls += "deleteNoteMessage:$noteId:$messageId"
            return actionResult
        }

        override suspend fun setNotePinned(noteId: Long, pinned: Boolean): ActionResult {
            calls += "setNotePinned:$noteId:$pinned"
            return actionResult
        }

        override suspend fun setNotePinnedMessage(
            noteId: Long,
            messageId: Long?,
        ): ActionResult {
            calls += "setNotePinnedMessage:$noteId:$messageId"
            return actionResult
        }

        override suspend fun setNoteArchived(noteId: Long, archived: Boolean): ActionResult {
            calls += "setNoteArchived:$noteId:$archived"
            return actionResult
        }

        override suspend fun setNoteInVault(noteId: Long, inVault: Boolean): ActionResult {
            calls += "setNoteInVault:$noteId:$inVault"
            notesFlow.value = notesFlow.value.map {
                if (it.id.toLong() == noteId) it.copy(inVault = inVault) else it
            }
            return actionResult
        }

        override suspend fun setNoteCategory(
            noteId: Long,
            category: String?,
            customCategoryId: Long?,
        ): ActionResult {
            calls += "setNoteCategory:$noteId:$category:$customCategoryId"
            notesFlow.value = notesFlow.value.map {
                if (it.id.toLong() == noteId) {
                    it.copy(
                        category = category,
                        customCategoryId = customCategoryId?.toString(),
                    )
                } else {
                    it
                }
            }
            return actionResult
        }

        override suspend fun noteMessageIds(noteId: Long): List<Long> =
            (messagesByNote[noteId] ?: emptyList()).map { it.id.toLong() }.sorted()

        override suspend fun openNoteAttachment(
            attachmentId: Long,
            messageId: Long,
        ): AttachmentOpenResult = AttachmentOpenResult.Unknown
    }

    private suspend fun TestScope.runNoteEngine(
        source: FakeNoteSyncSource,
        block: suspend TestScope.(NoteSyncEngine, MutableList<String>) -> Unit,
    ) {
        val sent = mutableListOf<String>()
        val engine = NoteSyncEngine(source, this, send = { sent += it })
        try {
            block(engine, sent)
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }

    // -- Stream phase ---------------------------------------------------

    @Test fun `streamNotesPhase streams the snapshot then each note's entries`() = runTest {
        val source = FakeNoteSyncSource()
        val notes = listOf(sampleNote(7), sampleNote(8))
        source.store(sampleNoteMessage(42, 7))
        source.store(sampleNoteMessage(41, 7))
        source.store(sampleNoteMessage(50, 8))
        runNoteEngine(source) { engine, sent ->
            engine.streamNotesPhase(SyncProtocol.SyncRequest(mode = "full"), notes)

            assertThat(sent.map { it.frameType() }).containsExactly(
                "notes",
                "note_message_ids",
                "note_message_ids",
                "note_messages_batch",
                "note_messages_batch",
            ).inOrder()
            val snapshot = sent[0].asObject()
            assertThat(snapshot["has_more"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(snapshot["notes"]?.jsonArray?.size).isEqualTo(2)
            // The reconcile id sets: full sets, ascending, final chunk.
            val firstIds = sent[1].asObject()
            assertThat(firstIds["note_id"]?.jsonPrimitive?.content).isEqualTo("7")
            assertThat(firstIds["message_ids"]?.jsonArray?.map { it.jsonPrimitive.content })
                .containsExactly("41", "42").inOrder()
            assertThat(firstIds["has_more"]?.jsonPrimitive?.content).isEqualTo("false")
            val secondIds = sent[2].asObject()
            assertThat(secondIds["note_id"]?.jsonPrimitive?.content).isEqualTo("8")
            assertThat(secondIds["message_ids"]?.jsonArray?.map { it.jsonPrimitive.content })
                .containsExactly("50")
            val firstPage = sent[3].asObject()
            assertThat(firstPage["note_id"]?.jsonPrimitive?.content).isEqualTo("7")
            assertThat(firstPage["messages"]?.jsonArray?.map { it.jsonObject["id"]?.jsonPrimitive?.content })
                .containsExactly("42", "41").inOrder()
            val secondPage = sent[4].asObject()
            assertThat(secondPage["note_id"]?.jsonPrimitive?.content).isEqualTo("8")
        }
    }

    @Test fun `streamNotesPhase honors since_note_message_id for entries only`() = runTest {
        val source = FakeNoteSyncSource()
        val notes = listOf(sampleNote(7), sampleNote(8))
        source.store(sampleNoteMessage(42, 7))
        source.store(sampleNoteMessage(41, 7))
        source.store(sampleNoteMessage(50, 8))
        runNoteEngine(source) { engine, sent ->
            engine.streamNotesPhase(
                SyncProtocol.SyncRequest(mode = "full", sinceNoteMessageId = "41"),
                notes,
            )

            // The LIST still streams in full (the cursor is an entry
            // id — there is no "note newer than the cursor" filter);
            // the ENTRIES are the delta above the cursor.
            assertThat(sent.map { it.frameType() }).containsExactly(
                "notes",
                "note_message_ids",
                "note_message_ids",
                "note_messages_batch",
                "note_messages_batch",
            ).inOrder()
            val firstPage = sent[3].asObject()
            assertThat(firstPage["messages"]?.jsonArray?.map { it.jsonObject["id"]?.jsonPrimitive?.content })
                .containsExactly("42")
            val secondPage = sent[4].asObject()
            assertThat(secondPage["messages"]?.jsonArray?.map { it.jsonObject["id"]?.jsonPrimitive?.content })
                .containsExactly("50")
        }
    }

    @Test fun `streamNotesPhase in new_only streams the list and id sets, no pages`() = runTest {
        val source = FakeNoteSyncSource()
        val notes = listOf(sampleNote(7))
        source.store(sampleNoteMessage(42, 7))
        runNoteEngine(source) { engine, sent ->
            engine.streamNotesPhase(SyncProtocol.SyncRequest(mode = "new_only"), notes)

            // No entry pages in new_only, but the delete-reconcile
            // id set still streams (mirrored entries may be stale).
            assertThat(sent.map { it.frameType() }).containsExactly(
                "notes",
                "note_message_ids",
            ).inOrder()
            assertThat(
                sent[1].asObject()["message_ids"]?.jsonArray
                    ?.map { it.jsonPrimitive.content },
            ).containsExactly("42")
        }
    }

    @Test fun `an empty note streams one empty final id chunk`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.streamNotesPhase(
                SyncProtocol.SyncRequest(mode = "full"),
                listOf(sampleNote(7)),
            )

            val ids = sent.filter { it.frameType() == "note_message_ids" }
            assertThat(ids).hasSize(1)
            assertThat(ids.single().asObject()["message_ids"]?.jsonArray?.size).isEqualTo(0)
            assertThat(ids.single().asObject()["has_more"]?.jsonPrimitive?.content)
                .isEqualTo("false")
        }
    }

    @Test fun `streamNotesPhase with no notes still sends one empty batch`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.streamNotesPhase(SyncProtocol.SyncRequest(mode = "full"), emptyList())

            assertThat(sent.map { it.frameType() }).containsExactly("notes")
            assertThat(sent[0].asObject()["has_more"]?.jsonPrimitive?.content).isEqualTo("false")
        }
    }

    // -- Write-back handlers --------------------------------------------

    @Test fun `create_note answers note_created`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onCreateNote(SyncProtocol.CreateNote("uuid-9", "Ideas"))
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val frame = sent.single().asObject()
            assertThat(frame["type"]?.jsonPrimitive?.content).isEqualTo("note_created")
            assertThat(frame["note"]?.jsonObject?.get("title")?.jsonPrimitive?.content)
                .isEqualTo("Ideas")
        }
    }

    @Test fun `a failed create answers action_result ok false`() = runTest {
        val source = FakeNoteSyncSource()
        source.createResult = { _, _ ->
            CreateNoteResult.Failed("internal", "This note couldn't be created.")
        }
        runNoteEngine(source) { engine, sent ->
            engine.onCreateNote(SyncProtocol.CreateNote("uuid-9", "Ideas"))
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val frame = sent.single().asObject()
            assertThat(frame["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(frame["action"]?.jsonPrimitive?.content).isEqualTo("create_note")
            assertThat(frame["ok"]?.jsonPrimitive?.content).isEqualTo("false")
        }
    }

    @Test fun `save_note_message answers note_message_saved`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onSaveNoteMessage(
                SyncProtocol.SaveNoteMessage("uuid-1", "7", "hello"),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val frame = sent.single().asObject()
            assertThat(frame["type"]?.jsonPrimitive?.content).isEqualTo("note_message_saved")
            assertThat(frame["client_message_id"]?.jsonPrimitive?.content).isEqualTo("uuid-1")
            assertThat(frame["message_id"]?.jsonPrimitive?.content).isEqualTo("42")
            assertThat(source.calls).containsExactly("saveNoteMessage:7")
        }
    }

    @Test fun `save_note_message to an unknown note answers note_message_failed`() = runTest {
        val source = FakeNoteSyncSource()
        source.saveResult = { _, _, _, _ ->
            SaveNoteMessageResult.Failed("unknown_note", "This note doesn't exist.")
        }
        runNoteEngine(source) { engine, sent ->
            engine.onSaveNoteMessage(
                SyncProtocol.SaveNoteMessage("uuid-1", "7", "hello"),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val frame = sent.single().asObject()
            assertThat(frame["type"]?.jsonPrimitive?.content).isEqualTo("note_message_failed")
            assertThat(frame["code"]?.jsonPrimitive?.content).isEqualTo("unknown_note")
        }
    }

    @Test fun `save_note_message with an unparseable note id answers unknown_note`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onSaveNoteMessage(
                SyncProtocol.SaveNoteMessage("uuid-1", "abc", "hello"),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            assertThat(sent.single().asObject()["code"]?.jsonPrimitive?.content)
                .isEqualTo("unknown_note")
            assertThat(source.calls).isEmpty()
        }
    }

    @Test fun `save_note_message forwards the quoted target to the source`() = runTest {
        // Round 71 item 18 — the desktop sends
        // reply_to_message_id on the frame; the phone must
        // accept it and hand the hub id to the store.
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onSaveNoteMessage(
                SyncProtocol.SaveNoteMessage(
                    "uuid-1",
                    "7",
                    "got it",
                    replyToMessageId = "41",
                ),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            assertThat(sent.single().asObject()["type"]?.jsonPrimitive?.content)
                .isEqualTo("note_message_saved")
            assertThat(source.lastSaveReplyTo).isEqualTo(41L)
        }
    }

    @Test fun `save_note_message without a quote forwards null`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onSaveNoteMessage(
                SyncProtocol.SaveNoteMessage("uuid-1", "7", "hello"),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            assertThat(source.lastSaveReplyTo).isNull()
        }
    }

    @Test fun `save_note_message with an unparseable quote drops the link but saves`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onSaveNoteMessage(
                SyncProtocol.SaveNoteMessage(
                    "uuid-1",
                    "7",
                    "hello",
                    replyToMessageId = "abc",
                ),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            assertThat(sent.single().asObject()["type"]?.jsonPrimitive?.content)
                .isEqualTo("note_message_saved")
            assertThat(source.lastSaveReplyTo).isNull()
        }
    }

    @Test fun `edit_note_message answers action_result with both ids`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onEditNoteMessage(
                SyncProtocol.EditNoteMessage("7", "42", "Fixed"),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val frame = sent.single().asObject()
            assertThat(frame["type"]?.jsonPrimitive?.content).isEqualTo("action_result")
            assertThat(frame["action"]?.jsonPrimitive?.content).isEqualTo("edit_note_message")
            assertThat(frame["conversation_id"]?.jsonPrimitive?.content).isEqualTo("7")
            assertThat(frame["message_id"]?.jsonPrimitive?.content).isEqualTo("42")
            assertThat(frame["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(source.calls).containsExactly("editNoteMessage:7:42")
        }
    }

    @Test fun `edit_note_message with an unparseable message id answers unknown_message`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onEditNoteMessage(
                SyncProtocol.EditNoteMessage("7", "abc", "Fixed"),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val frame = sent.single().asObject()
            assertThat(frame["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(frame["code"]?.jsonPrimitive?.content).isEqualTo("unknown_message")
            assertThat(source.calls).isEmpty()
        }
    }

    @Test fun `rename delete pin and archive answer action_result`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onRenameNote(SyncProtocol.RenameNote("7", "New"))
            engine.onDeleteNote(SyncProtocol.DeleteNote("7"))
            engine.onDeleteNoteMessage(SyncProtocol.DeleteNoteMessage("7", "42"))
            engine.onSetNotePin(SyncProtocol.SetNotePin("7", true))
            engine.onSetNotePinnedMessage(SyncProtocol.SetNotePinnedMessage("7", "42"))
            engine.onSetNotePinnedMessage(SyncProtocol.SetNotePinnedMessage("7", null))
            engine.onSetNoteArchived(SyncProtocol.SetNoteArchived("7", false))
            advanceUntilIdle()

            assertThat(sent).hasSize(7)
            assertThat(sent.map { it.asObject()["action"]?.jsonPrimitive?.content })
                .containsExactly(
                    "rename_note",
                    "delete_note",
                    "delete_note_message",
                    "set_note_pin",
                    "set_note_pinned_message",
                    "set_note_pinned_message",
                    "set_note_archived",
                ).inOrder()
            sent.forEach {
                assertThat(it.asObject()["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            }
            assertThat(source.calls).containsExactly(
                "renameNote:7",
                "deleteNote:7",
                "deleteNoteMessage:7:42",
                "setNotePinned:7:true",
                "setNotePinnedMessage:7:42",
                "setNotePinnedMessage:7:null",
                "setNoteArchived:7:false",
            ).inOrder()
        }
    }

    @Test fun `set_note_color answers action_result`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onSetNoteColor(SyncProtocol.SetNoteColor("7", "#C2185B"))
            engine.onSetNoteColor(SyncProtocol.SetNoteColor("7", null))
            advanceUntilIdle()

            assertThat(sent).hasSize(2)
            sent.forEach {
                assertThat(it.asObject()["action"]?.jsonPrimitive?.content)
                    .isEqualTo("set_note_color")
                assertThat(it.asObject()["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            }
            assertThat(source.calls).containsExactly(
                "setNoteColor:7:#C2185B",
                "setNoteColor:7:null",
            ).inOrder()
        }
    }

    @Test fun `set_note_vault and set_note_category answer action_result`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7))
        runNoteEngine(source) { engine, sent ->
            engine.onSetNoteVault(SyncProtocol.SetNoteVault("7", true))
            engine.onSetNoteCategory(
                SyncProtocol.SetNoteCategory("7", category = "transactions"),
            )
            engine.onSetNoteCategory(
                SyncProtocol.SetNoteCategory("7", customCategoryId = "3"),
            )
            engine.onSetNoteCategory(SyncProtocol.SetNoteCategory("7"))
            advanceUntilIdle()

            assertThat(sent.map { it.asObject()["action"]?.jsonPrimitive?.content })
                .containsExactly(
                    "set_note_vault",
                    "set_note_category",
                    "set_note_category",
                    "set_note_category",
                ).inOrder()
            sent.forEach {
                assertThat(it.asObject()["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            }
            assertThat(source.calls).containsExactly(
                "setNoteInVault:7:true",
                "setNoteCategory:7:transactions:null",
                "setNoteCategory:7:null:3",
                "setNoteCategory:7:null:null",
            ).inOrder()
        }
    }

    @Test fun `set_note_category with an unparseable custom id answers invalid_request`() =
        runTest {
            val source = FakeNoteSyncSource()
            runNoteEngine(source) { engine, sent ->
                engine.onSetNoteCategory(
                    SyncProtocol.SetNoteCategory("7", customCategoryId = "nope"),
                )
                advanceUntilIdle()

                assertThat(sent).hasSize(1)
                assertThat(sent.single().asObject()["ok"]?.jsonPrimitive?.content)
                    .isEqualTo("false")
                assertThat(source.calls).isEmpty()
            }
        }

    @Test fun `note_messages_request answers one page`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7))
        source.store(sampleNoteMessage(42, 7))
        source.store(sampleNoteMessage(41, 7))
        runNoteEngine(source) { engine, sent ->
            engine.onNoteMessagesRequest(
                SyncProtocol.NoteMessagesRequest(noteId = "7", limit = 500),
            )
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            val frame = sent.single().asObject()
            assertThat(frame["type"]?.jsonPrimitive?.content).isEqualTo("note_messages_batch")
            assertThat(frame["messages"]?.jsonArray?.map { it.jsonObject["id"]?.jsonPrimitive?.content })
                .containsExactly("42", "41").inOrder()
            assertThat(frame["has_more"]?.jsonPrimitive?.content).isEqualTo("false")
        }
    }

    @Test fun `note_messages_request for an unknown note answers an error`() = runTest {
        val source = FakeNoteSyncSource()
        runNoteEngine(source) { engine, sent ->
            engine.onNoteMessagesRequest(SyncProtocol.NoteMessagesRequest(noteId = "7"))
            advanceUntilIdle()

            assertThat(sent).hasSize(1)
            assertThat(sent.single().frameType()).isEqualTo("error")
        }
    }

    // -- Live collectors --------------------------------------------------

    @Test fun `collectNotes pushes note_new note_updated and note_deleted`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7))
        runNoteEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            // The first emission is the baseline — silent.
            assertThat(sent).isEmpty()

            source.notesFlow.value = listOf(sampleNote(7), sampleNote(8))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("note_new")
            assertThat(sent.single().asObject()["note"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
                .isEqualTo("8")

            sent.clear()
            source.notesFlow.value = listOf(sampleNote(7, "Renamed"), sampleNote(8))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("note_updated")

            sent.clear()
            source.notesFlow.value = listOf(sampleNote(7, "Renamed"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("note_deleted")
            assertThat(sent.single().asObject()["note_id"]?.jsonPrimitive?.content).isEqualTo("8")
        }
    }

    @Test fun `a note this session created gets no duplicate note_new`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7))
        runNoteEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            engine.onCreateNote(SyncProtocol.CreateNote("uuid-9", "Ideas"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("note_created")

            sent.clear()
            // The collector now sees the note the create just made —
            // the skip-set swallows the `note_new` for this session.
            source.notesFlow.value = listOf(sampleNote(7), sampleNote(99, "Ideas"))
            advanceUntilIdle()
            assertThat(sent).isEmpty()
        }
    }

    @Test fun `a new entry in a known note pushes note_message_new`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7))
        runNoteEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            // A new entry lands: the preview changes + the count grows.
            source.store(sampleNoteMessage(42, 7))
            source.notesFlow.value = listOf(
                sampleNote(7).copy(
                    lastMessageAt = 1_794_670_200_000L,
                    lastMessagePreview = "entry 42",
                    messageCount = 4,
                ),
            )
            advanceUntilIdle()

            assertThat(sent.map { it.frameType() }).containsExactly(
                "note_updated",
                "note_message_new",
            ).inOrder()
            val pushed = sent[1].asObject()
            assertThat(pushed["message"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
                .isEqualTo("42")
        }
    }

    @Test fun `the edits collector pushes note_message_updated on a first edit`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7))
        source.store(sampleNoteMessage(42, 7, body = "Fixed", edited = true))
        runNoteEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            // The row APPEARS in a later emission: a first edit, pushed.
            source.editedFlow.value = listOf(EditedNoteMessage(42L, 7L, "Fixed"))
            advanceUntilIdle()

            assertThat(sent.map { it.frameType() }).containsExactly("note_message_updated")
            val pushed = sent.single().asObject()
            assertThat(pushed["message"]?.jsonObject?.get("body")?.jsonPrimitive?.content)
                .isEqualTo("Fixed")
            assertThat(pushed["message"]?.jsonObject?.get("edited")?.jsonPrimitive?.content)
                .isEqualTo("true")
        }
    }

    @Test fun `the edits collector stays silent for an unchanged baseline row`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7))
        source.store(sampleNoteMessage(42, 7, body = "Fixed", edited = true))
        source.editedFlow.value = listOf(EditedNoteMessage(42L, 7L, "Fixed"))
        runNoteEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            // The row was already edited at baseline — no push.
            assertThat(sent).isEmpty()

            // Same body re-emitted: still no push.
            source.editedFlow.value = listOf(EditedNoteMessage(42L, 7L, "Fixed"))
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            // A changed body IS a re-edit: pushed.
            source.store(sampleNoteMessage(42, 7, body = "Fixed again", edited = true))
            source.editedFlow.value = listOf(EditedNoteMessage(42L, 7L, "Fixed again"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("note_message_updated")
            assertThat(sent.single().asObject()["message"]?.jsonObject?.get("body")?.jsonPrimitive?.content)
                .isEqualTo("Fixed again")
        }
    }

    @Test fun `the deletions collector pushes note_message_deleted for a deleted entry`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7))
        source.store(sampleNoteMessage(41, 7))
        source.store(sampleNoteMessage(42, 7))
        runNoteEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            // The first emission is the baseline — silent, even
            // though it already holds entries.
            assertThat(sent).isEmpty()

            source.deleteEntry(7, 42)
            advanceUntilIdle()

            assertThat(sent.map { it.frameType() })
                .containsExactly("note_message_deleted")
            val frame = sent.single().asObject()
            assertThat(frame["note_id"]?.jsonPrimitive?.content).isEqualTo("7")
            assertThat(frame["message_id"]?.jsonPrimitive?.content).isEqualTo("42")

            // The surviving entry is untouched, and a later
            // deletion of it pushes its own frame.
            sent.clear()
            source.deleteEntry(7, 41)
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() })
                .containsExactly("note_message_deleted")
            assertThat(sent.single().asObject()["message_id"]?.jsonPrimitive?.content)
                .isEqualTo("41")
        }
    }

    @Test fun `deleting a whole note sends note_deleted only, no per-entry frames`() = runTest {
        val source = FakeNoteSyncSource()
        source.notesFlow.value = listOf(sampleNote(7), sampleNote(8))
        source.store(sampleNoteMessage(41, 7))
        source.store(sampleNoteMessage(42, 7))
        source.store(sampleNoteMessage(50, 8))
        runNoteEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            // The entries cascade with the note: `note_deleted`
            // covers them, so no `note_message_deleted` spam.
            source.deleteWholeNote(7)
            advanceUntilIdle()

            assertThat(sent.map { it.frameType() }).containsExactly("note_deleted")
            assertThat(sent.single().asObject()["note_id"]?.jsonPrimitive?.content)
                .isEqualTo("7")
        }
    }

    @Test fun `an entry deleted from a surviving note still pushes beside a note deletion`() =
        runTest {
            val source = FakeNoteSyncSource()
            source.notesFlow.value = listOf(sampleNote(7), sampleNote(8))
            source.store(sampleNoteMessage(41, 7))
            source.store(sampleNoteMessage(50, 8))
            runNoteEngine(source) { engine, sent ->
                engine.start()
                advanceUntilIdle()
                assertThat(sent).isEmpty()

                // Note 8 goes whole (cascade suppressed); entry
                // 41 is deleted from note 7, which survives.
                source.deleteEntry(7, 41)
                source.deleteWholeNote(8)
                advanceUntilIdle()

                assertThat(sent.map { it.frameType() }).containsExactly(
                    "note_message_deleted",
                    "note_deleted",
                )
                val deleted = sent.first { it.frameType() == "note_message_deleted" }
                assertThat(deleted.asObject()["note_id"]?.jsonPrimitive?.content)
                    .isEqualTo("7")
                assertThat(deleted.asObject()["message_id"]?.jsonPrimitive?.content)
                    .isEqualTo("41")
            }
        }
}
private fun sampleNote(id: Long, title: String = "Groceries") = SyncedNote(
    id = id.toString(),
    title = title,
    createdAt = 1_794_670_000_000L,
    updatedAt = 1_794_670_100_000L,
    lastMessageAt = 1_794_670_100_000L,
    lastMessagePreview = "Milk",
    pinned = false,
    archived = false,
    messageCount = 3,
)

private fun sampleNoteMessage(
    id: Long,
    noteId: Long,
    body: String = "entry $id",
    edited: Boolean = false,
) = SyncedNoteMessage(
    id = id.toString(),
    noteId = noteId.toString(),
    body = body,
    date = 1_794_670_100_000L,
    attachments = emptyList(),
    edited = edited,
)

private fun String.asObject(): JsonObject = Json.parseToJsonElement(this).jsonObject

private fun String.frameType(): String? = asObject()["type"]?.jsonPrimitive?.content
