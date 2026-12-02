/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.notes

import com.relay.sms.domain.model.Note
import com.relay.sms.domain.repository.NoteRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Pin handling for one note thread, extracted from
 * [NoteThreadViewModel] so the ViewModel stays under Detekt's
 * LargeClass (600 LOC) threshold: the note-level pin, the
 * entry-level pin (one per note), the pin jump target, and the
 * pinned-entry resolution that runs when the note re-emits.
 *
 * The pin state lives in the ViewModel's
 * [NoteThreadViewModel.UiState] and is read/written through
 * [state]; [onWidenWindow] widens the ViewModel's tail window to
 * the whole note when the pinned entry sits outside it.
 */
class NotePinController(
    private val scope: CoroutineScope,
    private val noteId: Long,
    private val noteRepo: NoteRepository,
    private val state: MutableStateFlow<NoteThreadViewModel.UiState>,
    private val onWidenWindow: () -> Unit,
) {
    /**
     * Round 63 — the pinned entry the banner wants the list to
     * scroll to. Set by [jumpToPinnedMessage]; the screen scrolls
     * to it once it is in the loaded window, then clears it with
     * [clearPinJumpTarget]. Mirrors `ThreadViewModel`'s pin jump.
     */
    private val _pinJumpTarget = MutableStateFlow<Long?>(null)
    val pinJumpTarget: StateFlow<Long?> = _pinJumpTarget.asStateFlow()

    fun clearPinJumpTarget() {
        _pinJumpTarget.value = null
    }

    /**
     * Round 63 — id of the pinned entry the [NoteThreadViewModel.UiState.pinnedOutsideWindow]
     * copy was resolved for (`null` = nothing pinned or not resolved yet).
     * Guards the pin resolution in [onNoteObserved] so a note re-emission (draft
     * keystroke, entry save) does not re-run the lookup.
     */
    private var pinnedResolveId: Long? = null

    /**
     * Round 63 — resolves the pinned entry when the pin changes. A
     * missing entry (deleted by a path the explicit delete hook did
     * not cover) self-heals: the pin is cleared so no banner points
     * at a ghost. Guarded by [pinnedResolveId] so a note re-emission
     * (draft keystroke, entry save) does not re-run the lookup (the
     * thread's `resolvePinnedMessage` guard). Called from the
     * ViewModel's note collector whenever a note emission lands.
     */
    fun onNoteObserved(note: Note?) {
        val pinnedId = note?.pinnedMessageId
        if (pinnedId == null) {
            pinnedResolveId = null
        } else if (pinnedId != pinnedResolveId) {
            pinnedResolveId = pinnedId
            scope.launch {
                val resolved = runCatching {
                    noteRepo.findMessageById(pinnedId)
                }.getOrNull()
                if (resolved == null) {
                    noteRepo.setPinnedMessage(noteId, null, null)
                } else {
                    state.update { it.copy(pinnedOutsideWindow = resolved) }
                }
            }
        }
    }

    /**
     * Round 60 (h) — toggles this note's pin. The pin lives on
     * the NOTE ([Note.pinned]), not on the entry — the long-press
     * menu's Pin flips the note the thread belongs to, exactly
     * like the list row's Pin. Routes through the repository
     * (which frames it to the hub in client mode).
     */
    fun toggleNotePin() {
        val note = state.value.note ?: return
        scope.launch { noteRepo.setPinned(noteId, !note.pinned) }
    }

    /**
     * Round 63 — pins [messageId] in this note, or unpins it when
     * it is already the pinned entry. One pin per note: pinning
     * another entry replaces the current pin. The pin date is "now"
     * — it is what the banner shows ("Pinned · 11/3/26 at 9:41 PM").
     * Mirrors `ThreadViewModel.togglePin`. The NOTE-level pin
     * ([toggleNotePin]) is untouched — the list row still pins the
     * note itself.
     */
    fun togglePinnedMessage(messageId: Long) {
        scope.launch {
            if (state.value.note?.pinnedMessageId == messageId) {
                noteRepo.setPinnedMessage(noteId, null, null)
            } else {
                noteRepo.setPinnedMessage(noteId, messageId, System.currentTimeMillis())
            }
        }
    }

    /**
     * Round 63 — jumps to the pinned entry from the banner. When it
     * is already in the loaded tail window, just scroll to it;
     * otherwise widen the window to the whole note first (a banner
     * tap is deliberate) and scroll once it lands. Mirrors
     * `ThreadViewModel.jumpToPinnedMessage` (the note thread has no
     * search-style window anchor — the tail window only grows).
     */
    fun jumpToPinnedMessage() {
        val pinnedId = state.value.note?.pinnedMessageId ?: return
        if (!state.value.messages.any { it.id == pinnedId }) {
            onWidenWindow()
        }
        _pinJumpTarget.value = pinnedId
    }
}
