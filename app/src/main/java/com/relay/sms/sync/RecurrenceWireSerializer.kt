/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.relay.sms.domain.scheduler.RecurrenceCadence
import com.relay.sms.domain.scheduler.RecurrenceRule
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.ZoneId

/**
 * Relay Pro — the recurrence object on the sync wire, exactly the
 * desktop contract (`docs/pro-filters-recurring-sync.md` in the
 * desktop repo): `{freq, interval, weekdays, until_ms, count}`,
 * `freq` daily/weekly/monthly, `interval` 1–52, `weekdays` weekly
 * only (0 = Sunday), `until_ms` inclusive, `count` total
 * occurrences including the first (in a snapshot/live entry: the
 * remaining count, the pending occurrence included).
 *
 * One extra field rides along: `anchor_day` (monthly only) — the
 * desktop parser ignores unknown fields, and a linked tablet needs
 * it so a Jan-31 series clamped to Feb 28 still returns to Mar 31
 * in its mirror. A desktop-authored rule never carries it (the hub
 * derives the anchor from the first send), so the
 * `message_scheduled` echo compares equal to what desktop asked.
 *
 * Reading is tolerant, writing is canonical: an older peer's
 * string form (`"daily"` / `"monthly:31"`) and the alias field
 * names the desktop parser accepts (`frequency`, `every`, `days`,
 * `ends_at_ms`, `occurrences`) all read as the same rule; anything
 * unusable reads as a wire value [SyncProtocol.RecurrenceWire.isValid]
 * refuses, so the hub answers `invalid_request` instead of silently
 * scheduling one-time. Never a throw, never a dropped frame.
 */
internal object RecurrenceWireSerializer : KSerializer<SyncProtocol.RecurrenceWire> {

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("RecurrenceWire", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: SyncProtocol.RecurrenceWire) {
        val jsonEncoder = encoder as? JsonEncoder
        if (jsonEncoder == null) {
            encoder.encodeString(value.freq)
            return
        }
        jsonEncoder.encodeJsonElement(
            buildJsonObject {
                put("freq", JsonPrimitive(value.freq))
                put("interval", JsonPrimitive(value.interval))
                value.weekdays?.takeIf { it.isNotEmpty() }?.let { days ->
                    put(
                        "weekdays",
                        buildJsonArray { days.sorted().forEach { add(JsonPrimitive(it)) } },
                    )
                }
                value.untilMs?.let { put("until_ms", JsonPrimitive(it)) }
                value.count?.let { put("count", JsonPrimitive(it)) }
                value.anchorDay?.let { put("anchor_day", JsonPrimitive(it)) }
            },
        )
    }

    override fun deserialize(decoder: Decoder): SyncProtocol.RecurrenceWire {
        val jsonDecoder = decoder as? JsonDecoder
            ?: return SyncProtocol.RecurrenceWire(freq = decoder.decodeString())
        return parseElement(jsonDecoder.decodeJsonElement())
    }

    private fun parseElement(element: JsonElement): SyncProtocol.RecurrenceWire =
        when (element) {
            is JsonPrimitive -> parseLegacyString(element.contentOrNull)
            is JsonObject -> parseObject(element)
            else -> SyncProtocol.RecurrenceWire(freq = "")
        }

    /** The pre-contract string form an older linked tablet sends. */
    private fun parseLegacyString(raw: String?): SyncProtocol.RecurrenceWire {
        val value = raw?.trim()?.lowercase().orEmpty()
        return when {
            value == "daily" || value == "weekly" || value == "monthly" ->
                SyncProtocol.RecurrenceWire(freq = value)
            value.startsWith("monthly:") -> SyncProtocol.RecurrenceWire(
                freq = "monthly",
                anchorDay = value.removePrefix("monthly:").toIntOrNull(),
            )
            else -> SyncProtocol.RecurrenceWire(freq = value)
        }
    }

    private fun parseObject(obj: JsonObject): SyncProtocol.RecurrenceWire {
        fun pick(vararg keys: String): JsonElement? =
            keys.firstNotNullOfOrNull { obj[it] }
        fun intOf(element: JsonElement?): Int? =
            (element as? JsonPrimitive)?.intOrNull
        fun longOf(element: JsonElement?): Long? =
            (element as? JsonPrimitive)?.longOrNull
        val freq = (pick("freq", "frequency", "type", "unit") as? JsonPrimitive)
            ?.contentOrNull?.trim()?.lowercase().orEmpty()
        val weekdaysElement = pick("weekdays", "days", "days_of_week")
        val weekdays = (weekdaysElement as? JsonArray)?.map {
            (it as? JsonPrimitive)?.intOrNull
        }
        return SyncProtocol.RecurrenceWire(
            freq = when (freq) {
                "day", "days" -> "daily"
                "week", "weeks" -> "weekly"
                "month", "months" -> "monthly"
                else -> freq
            },
            // A present-but-unreadable interval/count/until becomes
            // an out-of-range marker, never a silent default: the
            // rule the sender asked for is not the rule a default
            // would store, and isValid() must refuse it.
            interval = pick("interval", "every")
                ?.let { intOf(it) ?: -1 } ?: 1,
            weekdays = when {
                weekdaysElement == null -> null
                weekdays == null || weekdays.any { it == null } -> listOf(-1)
                else -> weekdays.filterNotNull().distinct().sorted()
            },
            untilMs = pick("until_ms", "untilMs", "ends_at_ms", "endsAtMs", "until")
                ?.takeIf { it !is JsonPrimitive || it.contentOrNull != null }
                ?.let { longOf(it) ?: -1L },
            count = pick("count", "occurrences", "max_occurrences")
                ?.takeIf { it !is JsonPrimitive || it.contentOrNull != null }
                ?.let { intOf(it) ?: -1 },
            anchorDay = intOf(obj["anchor_day"]),
        )
    }
}

/**
 * The domain rule this wire value means for a first send at
 * [firstSendAtMs], or null when it is outside the contract. The
 * monthly anchor defaults to the first send's day; [seriesKey] is
 * the originating client key (see [RecurrenceRule.seriesKey]).
 */
fun SyncProtocol.RecurrenceWire.toRuleOrNull(
    firstSendAtMs: Long,
    zone: ZoneId,
    seriesKey: String? = null,
): RecurrenceRule? {
    if (!isValid()) return null
    val cadence = when (freq) {
        "daily" -> RecurrenceCadence.DAILY
        "weekly" -> RecurrenceCadence.WEEKLY
        "monthly" -> RecurrenceCadence.MONTHLY
        else -> return null
    }
    return RecurrenceRule(
        cadence = cadence,
        anchorDay = if (cadence == RecurrenceCadence.MONTHLY) {
            anchorDay ?: Instant.ofEpochMilli(firstSendAtMs).atZone(zone).dayOfMonth
        } else {
            null
        },
        interval = interval,
        weekdays = if (cadence == RecurrenceCadence.WEEKLY) {
            weekdays?.toSet()
        } else {
            null
        },
        untilMs = untilMs,
        count = count,
        anchorMs = firstSendAtMs,
        seriesKey = seriesKey,
    )
}

/** This rule as the canonical wire object (see the serializer doc). */
fun RecurrenceRule.toWire(): SyncProtocol.RecurrenceWire = SyncProtocol.RecurrenceWire(
    freq = when (cadence) {
        RecurrenceCadence.DAILY -> "daily"
        RecurrenceCadence.WEEKLY -> "weekly"
        RecurrenceCadence.MONTHLY -> "monthly"
    },
    interval = interval,
    weekdays = if (cadence == RecurrenceCadence.WEEKLY) {
        weekdays?.sorted()
    } else {
        null
    },
    untilMs = untilMs,
    count = count,
    anchorDay = if (cadence == RecurrenceCadence.MONTHLY) anchorDay else null,
)

/** A stored recurrence string as the wire object, or null for one-time. */
fun recurrenceWireOf(stored: String?, fallbackAnchorDay: Int = 1): SyncProtocol.RecurrenceWire? =
    RecurrenceRule.parse(stored, fallbackAnchorDay)?.toWire()

/** A wire object as the storage string a mirrored row carries. */
fun SyncProtocol.RecurrenceWire.toStoredString(
    firstSendAtMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String? = toRuleOrNull(firstSendAtMs, zone)?.wireValue
