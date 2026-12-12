/*
 * Copyright 2026 Relay Messaging (modifications). Relay's modifications
 * to this file are proprietary to Relay Messaging and are not licensed
 * under the Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.screens.scheduled

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.relay.sms.R
import com.relay.sms.domain.model.ScheduledMessage
import com.relay.sms.ui.components.GroupMemberAvatar
import com.relay.sms.ui.components.RelayAvatar
import com.relay.sms.ui.components.RelayGroupAvatar
import com.relay.sms.ui.components.SmartActionPill
import com.relay.sms.ui.screens.thread.ScheduledInline
import com.relay.sms.ui.theme.FixedTypeSize
import com.relay.sms.ui.theme.RelayText
import com.relay.sms.ui.theme.brandBlue
import com.relay.sms.ui.theme.bubbleIncomingColor
import com.relay.sms.ui.theme.onBrandBlue
import com.relay.sms.ui.theme.resolveBubbleColors
import com.relay.sms.ui.util.ChatFormatters
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Round 71 item 22 — the scheduled list as a thread: each entry
 * shows the recipient's avatar on the LEFT, then the message as a
 * thread-style bubble at FULL opacity (the 50% opacity is only for
 * the inline thread display in item 21), with the Cancel / Retry /
 * Delete pill UNDERNEATH the bubble. The day-group labels ("Today",
 * "Tomorrow", …) stay, grouping the entries, and the FAILED section
 * keeps its retry + delete behaviour — only the rendering changed.
 *
 * Split out of [ScheduledMessagesScreen] so the instrumented test
 * can mount the list on fake data without Hilt: the screen owns the
 * ViewModel, the dialogs and the snackbar; this owns the rows.
 */
@Composable
fun ScheduledMessagesContent(
    pending: List<ScheduledMessage>,
    failed: List<ScheduledMessage>,
    recipients: Map<Long, List<ScheduledRecipient>>,
    formatters: ChatFormatters,
    todayLabel: String,
    tomorrowLabel: String,
    onCancelRequest: (ScheduledMessage) -> Unit,
    onRetry: (ScheduledMessage) -> Unit,
    onDeleteRequest: (ScheduledMessage) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.Top,
    ) {
        // L'en-tête « En attente » n'a de sens que s'il y a une seconde section à en
        // distinguer : sans échec, la liste reste exactement celle d'avant.
        if (pending.isNotEmpty() && failed.isNotEmpty()) {
            item(key = "header-pending") {
                SectionHeader(title = stringResource(R.string.scheduled_section_pending))
            }
        }
        // Pending rows grouped by send day (Today / Tomorrow / …),
        // like the conversations list groups by last-message day.
        // Without failures there is no "Pending" header, so the
        // first day header opens the list.
        pendingDayGroups(
            pending = pending,
            opensList = failed.isEmpty(),
            formatters = formatters,
            todayLabel = todayLabel,
            tomorrowLabel = tomorrowLabel,
            recipients = recipients,
            onCancelRequest = onCancelRequest,
        )
        if (failed.isNotEmpty()) {
            // v1.28.3 (F20) — la section accueille désormais deux natures de lignes.
            // Tant qu'elle n'en contient qu'une, elle s'annonce comme avant ; dès qu'un
            // envoi interrompu s'y trouve, le titre et l'explication le disent, sans
            // quoi l'utilisateur lirait « Échecs » au-dessus d'un message peut-être
            // parti — l'erreur exactement dans le mauvais sens.
            val interrompus = failed.any { it.state == ScheduledMessage.State.INTERRUPTED }
            item(key = "header-failed") {
                SectionHeader(
                    title = stringResource(
                        if (interrompus) {
                            R.string.scheduled_section_failed_or_interrupted
                        } else {
                            R.string.scheduled_section_failed
                        },
                    ),
                    explainer = stringResource(R.string.scheduled_failed_explainer) +
                        if (interrompus) {
                            "\n" + stringResource(R.string.scheduled_interrupted_explainer)
                        } else {
                            ""
                        },
                    color = MaterialTheme.colorScheme.error,
                )
            }
            items(failed, key = { "failed-${it.id}" }) { msg ->
                ScheduledRow(
                    message = msg,
                    resolvedRecipients = recipients[msg.id] ?: emptyList(),
                    // v1.28.3 (F20) — un envoi interrompu n'est pas un envoi échoué, et
                    // le lui faire dire serait mentir dans le sens dangereux : il est
                    // peut-être parti. Il partage la section parce qu'il y trouve les
                    // deux seules actions qui lui conviennent — relancer, retirer — mais
                    // il porte son propre libellé.
                    whenLabelRes = if (msg.state == ScheduledMessage.State.INTERRUPTED) {
                        R.string.scheduled_interrupted_when
                    } else {
                        R.string.scheduled_failed_when
                    },
                    actions = {
                        SmartActionPill(
                            icon = Icons.Outlined.Refresh,
                            labelRes = R.string.action_retry,
                            onClick = { onRetry(msg) },
                            modifier = Modifier.semantics {
                                testTag = "scheduled-retry-${msg.id}"
                            },
                        )
                        SmartActionPill(
                            icon = Icons.Outlined.DeleteForever,
                            labelRes = R.string.action_delete,
                            onClick = { onDeleteRequest(msg) },
                            modifier = Modifier.semantics {
                                testTag = "scheduled-delete-${msg.id}"
                            },
                        )
                    },
                )
            }
        }
    }
}

/** En-tête de section, avec un explicatif optionnel sous le titre. */
@Composable
private fun SectionHeader(
    title: String,
    explainer: String? = null,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp)) {
        Text(
            text = title.uppercase(Locale.ROOT),
            style = RelayText.SectionHeader,
            color = color,
        )
        if (explainer != null) {
            Text(
                text = explainer,
                style = RelayText.Timestamp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Round 71 item 22 — one scheduled entry as a thread row: the
 * recipient's avatar on the left (the avatar identifies the
 * recipient — round 72 removed the "To:" name line above the
 * bubble), the message as a thread-style outgoing bubble at
 * full opacity, the "Scheduled for:" / "Was due:" line INSIDE the
 * bubble as its second line (Kristin's item-21 mockup puts it
 * there), and the action pills UNDERNEATH the bubble — Cancel for a
 * pending entry, Retry + Delete for a failed one.
 *
 * The bubble is the thread's outgoing bubble: the 24dp corners with
 * the 6dp tail on the speaker side ([scheduledBubbleShape], the same
 * values as [com.relay.sms.ui.components.MessageBubble]'s Solo
 * shape), the same vertical gradient over the fill, the same
 * 16dp / 12dp inner padding, the same 320dp max width, the same
 * body text style — and NO alpha modifier anywhere, so it renders
 * at full opacity, unlike the item-21 inline display.
 *
 * The colour is the default outgoing blue, NOT the thread's
 * per-conversation rule: the thread reads blue-vs-green from the
 * E2E peer state machine (a live per-thread subscription) and the
 * custom colour from the conversation row — this screen owns
 * neither, and guessing at per-row encryption state would
 * mis-signal it. [resolveBubbleColors] with `encrypted = true` and
 * no custom colour resolves to [brandBlue], the same blue the
 * thread shows for an encrypted conversation.
 */
@Composable
private fun ScheduledRow(
    message: ScheduledMessage,
    whenLabelRes: Int,
    actions: @Composable () -> Unit,
    resolvedRecipients: List<ScheduledRecipient> = emptyList(),
) {
    val cs = MaterialTheme.colorScheme
    // The recipients line shows contact names once resolved (like the
    // conversation list); until then — or with no contacts access — the
    // raw numbers, exactly as before.
    val recipients = if (resolvedRecipients.isNotEmpty()) {
        resolvedRecipients.joinToString(", ") { it.label }
    } else {
        message.addresses.joinToString(", ") { it.toString() }
    }
    val whenLabel = remember(message.scheduledAt) {
        // Format date+time locale system — pas de lib externe, DateFormat AOSP.
        val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        df.format(Date(message.scheduledAt))
    }
    val bubbleColors = resolveBubbleColors(
        isOutgoing = true,
        encrypted = true,
        customBubbleColorArgb = null,
        defaultBlue = brandBlue(),
        onDefaultBlue = onBrandBlue(),
        incomingBackground = bubbleIncomingColor(cs),
        incomingText = cs.onSurface,
    )
    val outgoingBrush = remember(bubbleColors.background) {
        Brush.linearGradient(
            colors = listOf(
                bubbleColors.background,
                bubbleColors.background.copy(alpha = 0.88f),
            ),
            start = Offset(0f, 0f),
            end = Offset(0f, Float.POSITIVE_INFINITY),
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier.semantics { testTag = "scheduled-avatar-${message.id}" },
        ) {
            ScheduledAvatar(
                recipientsLabel = recipients,
                resolvedRecipients = resolvedRecipients,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Box(
                modifier = Modifier
                    .widthIn(min = 32.dp, max = 320.dp)
                    .semantics { testTag = "scheduled-bubble-${message.id}" }
                    .clip(scheduledBubbleShape())
                    .drawBehind { drawRect(outgoingBrush) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Column {
                    when (
                        val content = scheduledBubbleContent(
                            message.body,
                            // A mirrored hub schedule has the flag
                            // but no local files (tablet display).
                            message.hasAttachments || message.attachments.isNotEmpty(),
                        )
                    ) {
                        is ScheduledBubbleContent.Text -> Text(
                            text = content.body,
                            style = RelayText.MessageBody,
                            color = bubbleColors.text,
                        )
                        ScheduledBubbleContent.AttachmentOnly -> Text(
                            text = stringResource(
                                message.attachments.firstOrNull()?.let { attachment ->
                                    ScheduledInline.scheduledAttachmentLabelRes(
                                        attachment.mimeType,
                                    )
                                } ?: R.string.conversations_preview_attachment,
                            ),
                            style = RelayText.MessageBody.copy(
                                fontStyle = FontStyle.Italic,
                            ),
                            color = bubbleColors.text,
                        )
                    }
                    // Round 72 — the "Scheduled for …" / "Was due:" line
                    // reads in the message timestamp's exact style:
                    // [RelayText.BubbleMeta] (12sp) in [BubbleTimestamp]'s
                    // meta colour (the bubble text at 0.85 on a
                    // white-on-coloured bubble, full opacity otherwise),
                    // pinned to a 1x font scale by [FixedTypeSize]. It was
                    // RelayText.Timestamp (13sp) before.
                    FixedTypeSize {
                        val repeatsLabel =
                            com.relay.sms.ui.components.recurrenceLabel(message.recurrence)
                        Text(
                            text = stringResource(whenLabelRes, whenLabel) +
                                (repeatsLabel?.let { " · $it" } ?: ""),
                            style = RelayText.BubbleMeta,
                            color = if (bubbleColors.text == Color.White) {
                                bubbleColors.text.copy(alpha = 0.85f)
                            } else {
                                bubbleColors.text
                            },
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                actions()
            }
        }
    }
}

/**
 * The thread's outgoing Solo bubble shape: 24dp corners, the
 * speaker-side (bottom-end) tail softened to 6dp. The same values
 * as `bubbleShape` in [com.relay.sms.ui.components.MessageBubble]
 * — that function is private to the bubble file and takes a burst
 * position this screen never needs (every scheduled entry is a
 * Solo), so the shape is restated here rather than threaded
 * through a shared helper.
 */
private fun scheduledBubbleShape(): RoundedCornerShape = RoundedCornerShape(
    topStart = 24.dp,
    topEnd = 24.dp,
    bottomStart = 24.dp,
    bottomEnd = 6.dp,
)

/**
 * The leading avatar of a scheduled row: the two overlapping member
 * minis for a group (first two recipients), the single avatar
 * otherwise — the contact photo when the contact has one, the grey
 * person glyph for an unknown number, initials from the contact name
 * otherwise. With no resolved recipients yet (the lookup hasn't
 * emitted, or contacts are unreachable), the plain initials avatar
 * from the recipient text — the rendering this screen had before.
 */
@Composable
private fun ScheduledAvatar(
    recipientsLabel: String,
    resolvedRecipients: List<ScheduledRecipient>,
) {
    if (resolvedRecipients.size > 1) {
        RelayGroupAvatar(
            members = resolvedRecipients.take(2).map {
                GroupMemberAvatar(
                    label = it.label,
                    isUnknownContact = it.isUnknownContact,
                    photoUri = it.photoUri,
                )
            },
        )
    } else if (resolvedRecipients.size == 1) {
        val recipient = resolvedRecipients[0]
        RelayAvatar(
            label = recipient.label,
            customUri = recipient.photoUri,
            isUnknownContact = recipient.isUnknownContact,
        )
    } else {
        RelayAvatar(label = recipientsLabel)
    }
}

/**
 * Day-group header for the pending list, in the conversation list's
 * date-header style: sentence case (unlike the uppercased section
 * headers above), same text style, colour and paddings.
 */
@Composable
private fun DayHeader(text: String, topPadding: Dp) {
    Text(
        text = text,
        style = RelayText.SectionHeader,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            start = 16.dp,
            end = 16.dp,
            top = topPadding,
            bottom = 4.dp,
        ),
    )
}

/**
 * Future-facing day label for the pending groups: Today / Tomorrow /
 * full weekday name within the next six days / short day+month after
 * that. The conversations list's past-date grouper does not fit —
 * scheduled sends point forward, not back. Today/Tomorrow are injected
 * as translated strings, like [ChatFormatters.daySeparatorLabel]. A
 * past-due pending message (worker not yet run) reads as Today.
 */
private fun ChatFormatters.futureDayLabel(
    dayStartMillis: Long,
    todayLabel: String,
    tomorrowLabel: String,
    now: Calendar = Calendar.getInstance(locale),
): String {
    val todayStart = startOfDayMillis(now.timeInMillis, locale)
    val tomorrowStart = Calendar.getInstance(locale).apply {
        timeInMillis = todayStart
        add(Calendar.DATE, 1)
    }.timeInMillis
    val weekOut = Calendar.getInstance(locale).apply {
        timeInMillis = todayStart
        add(Calendar.DATE, 6)
    }.timeInMillis
    return when {
        dayStartMillis <= todayStart -> todayLabel
        dayStartMillis == tomorrowStart -> tomorrowLabel
        dayStartMillis <= weekOut -> weekdayFull.format(Date(dayStartMillis))
        else -> dateMedium.format(Date(dayStartMillis))
    }
}

/**
 * Emits the pending messages grouped by send day, each group under its
 * day header. The list is already scheduledAt-sorted, so the grouping
 * keeps the groups earliest-first and the order inside each group. The
 * first header takes the 16dp top padding when it opens the list, 12dp
 * when the "Pending" section header sits above it — the conversation
 * list's rule. Extracted from the screen for the same Detekt reason as
 * the conversations list's section emitter.
 */
private fun LazyListScope.pendingDayGroups(
    pending: List<ScheduledMessage>,
    opensList: Boolean,
    formatters: ChatFormatters,
    todayLabel: String,
    tomorrowLabel: String,
    recipients: Map<Long, List<ScheduledRecipient>>,
    onCancelRequest: (ScheduledMessage) -> Unit,
) {
    val locale = formatters.locale
    val now = Calendar.getInstance(locale)
    val grouped = groupScheduledByDay(pending, locale)
    var firstHeader = true
    for ((dayStart, rows) in grouped) {
        item(key = "header-day-$dayStart") {
            DayHeader(
                text = formatters.futureDayLabel(dayStart, todayLabel, tomorrowLabel, now),
                topPadding = if (firstHeader && opensList) 16.dp else 12.dp,
            )
        }
        firstHeader = false
        items(rows, key = { "pending-${it.id}" }) { msg ->
            ScheduledRow(
                message = msg,
                resolvedRecipients = recipients[msg.id] ?: emptyList(),
                whenLabelRes = R.string.scheduled_when,
                actions = {
                    SmartActionPill(
                        icon = Icons.Outlined.Close,
                        labelRes = R.string.action_cancel,
                        onClick = { onCancelRequest(msg) },
                        modifier = Modifier.semantics {
                            testTag = "scheduled-cancel-${msg.id}"
                        },
                    )
                },
            )
        }
    }
}
