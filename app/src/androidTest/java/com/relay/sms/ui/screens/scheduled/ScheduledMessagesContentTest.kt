/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.scheduled

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import com.relay.sms.R
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.ui.util.ChatFormatters
import org.junit.Rule
import org.junit.Test
import java.util.Calendar
import java.util.Locale

/**
 * Round 71 item 22 — the Scheduled screen as a thread: avatar on the
 * left, thread-style bubble at full opacity, Cancel pill underneath
 * the bubble, day headers grouping the entries.
 *
 * Mounts [ScheduledMessagesContent] directly on fake data (the
 * screen itself owns the Hilt ViewModel, so it cannot be mounted
 * here — androidTest has no mockk, and the content is the
 * ViewModel-free half by design). Expected strings come from the
 * activity's resources, so the test does not assume a device locale.
 *
 * Full opacity is by construction — the bubble carries no `.alpha`
 * modifier, unlike the item-21 inline display — and is not
 * assertable through semantics; the device check confirms it
 * visually. What IS asserted here: the avatar, the bubble, the
 * "Scheduled for:" line inside it, and the Cancel pill sitting
 * below the bubble (its top edge at or below the bubble's bottom
 * edge).
 */
class ScheduledMessagesContentTest {

    @get:Rule val compose = createComposeRule()

    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun schedule(
        id: Long,
        dayOffset: Int,
        hour: Int,
        key: String?,
        body: String,
        state: ScheduledMessage.State = ScheduledMessage.State.PENDING,
    ): ScheduledMessage {
        val at = Calendar.getInstance(Locale.US).apply {
            add(Calendar.DATE, dayOffset)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return ScheduledMessage(
            id = id,
            conversationId = 7L,
            addresses = listOf(PhoneAddress.of("+33612345678")),
            body = body,
            scheduledAt = at,
            subId = null,
            state = state,
            createdAt = at,
            clientMessageId = key,
        )
    }

    private fun setContent(
        pending: List<ScheduledMessage>,
        failed: List<ScheduledMessage>,
        cancelled: MutableList<Long>,
        retried: MutableList<Long>,
        deleted: MutableList<Long>,
    ) {
        val recipients = (pending + failed).associate { msg ->
            msg.id to listOf(ScheduledRecipient("Alice", false, null))
        }
        compose.setContent {
            ScheduledMessagesContent(
                pending = pending,
                failed = failed,
                recipients = recipients,
                formatters = ChatFormatters(Locale.US),
                todayLabel = targetContext.getString(R.string.date_today),
                tomorrowLabel = targetContext.getString(R.string.date_tomorrow),
                onCancelRequest = { cancelled += it.id },
                onRetry = { retried += it.id },
                onDeleteRequest = { deleted += it.id },
            )
        }
    }

    @Test
    fun pendingEntryRendersAvatarBubbleAndCancelUnderneath() {
        val cancelled = mutableListOf<Long>()
        setContent(
            pending = listOf(schedule(1L, 0, 20, null, "Hello tonight")),
            failed = emptyList(),
            cancelled = cancelled,
            retried = mutableListOf(),
            deleted = mutableListOf(),
        )

        // Avatar on the left, bubble with the body, "Scheduled for:"
        // inside the bubble, and the Cancel pill below it.
        compose.onNodeWithTag("scheduled-avatar-1", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("scheduled-bubble-1", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Hello tonight").assertExists()
        val whenPrefix = targetContext.getString(R.string.scheduled_when, "")
        compose.onAllNodesWithText(whenPrefix, substring = true).assertCountEquals(1)
        compose.onNodeWithTag("scheduled-cancel-1", useUnmergedTree = true).assertExists()

        val bubbleBounds = compose.onNodeWithTag("scheduled-bubble-1", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val cancelBounds = compose.onNodeWithTag("scheduled-cancel-1", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertThat(cancelBounds.top).isAtLeast(bubbleBounds.bottom)
        assertThat(cancelBounds.left).isAtLeast(bubbleBounds.left)

        compose.onNodeWithTag("scheduled-cancel-1", useUnmergedTree = true).performClick()
        assertThat(cancelled).containsExactly(1L)
    }

    @Test
    fun dayHeadersGroupBothOriginsUnderTodayAndTomorrow() {
        setContent(
            pending = listOf(
                // Phone-created (no client key) and desktop-created
                // (client key) rows both appear on the phone, under
                // the same day header.
                schedule(1L, 0, 10, null, "from phone"),
                schedule(2L, 0, 20, "key-2", "from desktop"),
                schedule(3L, 1, 9, null, "tomorrow"),
            ),
            failed = emptyList(),
            cancelled = mutableListOf(),
            retried = mutableListOf(),
            deleted = mutableListOf(),
        )

        compose.onNodeWithText(targetContext.getString(R.string.date_today)).assertExists()
        compose.onNodeWithText(targetContext.getString(R.string.date_tomorrow)).assertExists()
        compose.onNodeWithText("from phone").assertExists()
        compose.onNodeWithText("from desktop").assertExists()
        compose.onNodeWithText("tomorrow").assertExists()
        compose.onNodeWithTag("scheduled-cancel-1", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("scheduled-cancel-2", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("scheduled-cancel-3", useUnmergedTree = true).assertExists()
    }

    @Test
    fun failedRowKeepsRetryAndDeleteUnderItsBubble() {
        val retried = mutableListOf<Long>()
        val deleted = mutableListOf<Long>()
        setContent(
            pending = emptyList(),
            failed = listOf(
                schedule(4L, 0, 9, null, "did not send", ScheduledMessage.State.FAILED),
            ),
            cancelled = mutableListOf(),
            retried = retried,
            deleted = deleted,
        )

        compose.onNodeWithTag("scheduled-bubble-4", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("did not send").assertExists()
        compose.onNodeWithTag("scheduled-retry-4", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("scheduled-delete-4", useUnmergedTree = true).assertExists()

        val bubbleBounds = compose.onNodeWithTag("scheduled-bubble-4", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val retryBounds = compose.onNodeWithTag("scheduled-retry-4", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertThat(retryBounds.top).isAtLeast(bubbleBounds.bottom)

        compose.onNodeWithTag("scheduled-retry-4", useUnmergedTree = true).performClick()
        assertThat(retried).containsExactly(4L)
        compose.onNodeWithTag("scheduled-delete-4", useUnmergedTree = true).performClick()
        assertThat(deleted).containsExactly(4L)
    }
}
