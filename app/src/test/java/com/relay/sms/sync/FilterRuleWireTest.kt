/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.categories.CustomFilterRule
import com.relay.sms.domain.categories.MessageCategory
import org.junit.jupiter.api.Test

/**
 * Relay Pro — the filter-rule wire alphabets and the protocol
 * frames around them: the canonical desktop contract
 * (`custom_filters` / `set_custom_filters`, recurrence objects),
 * the legacy tablet shape (`filter_rules`, recurrence strings),
 * whole-set validation for the legacy write-back, malformed-drop
 * for the canonical one, the authoring gate comparison, and
 * old-peer JSON still decoding.
 */
class FilterRuleWireTest {

    @Test
    fun `a rule round-trips through the wire form`() {
        val rule = CustomFilterRule(
            id = 5,
            matchType = CustomFilterRule.MatchType.SENDER,
            matchValue = "555 0134",
            targetBuiltin = null,
            targetCustomId = 7,
            enabled = false,
        )
        val wire = rule.toSyncedFilterRule()
        assertThat(wire.target).isEqualTo("custom:7")
        assertThat(wire.toFilterRuleOrNull(knownCustomIds = setOf(7))).isEqualTo(rule)

        val builtin = rule.copy(targetBuiltin = MessageCategory.PROMOTIONAL, targetCustomId = null)
        assertThat(builtin.toSyncedFilterRule().target).isEqualTo("builtin:promotional")
        assertThat(builtin.toSyncedFilterRule().toFilterRuleOrNull()).isEqualTo(builtin)
    }

    @Test
    fun `invalid wire rules parse to null`() {
        val base = SyncProtocol.SyncedFilterRule(
            id = "1",
            matchType = "keyword",
            matchValue = "invoice",
            target = "builtin:promotional",
        )
        assertThat(base.toFilterRuleOrNull()).isNotNull()
        assertThat(base.copy(id = "0").toFilterRuleOrNull()).isNull()
        assertThat(base.copy(matchType = "regex").toFilterRuleOrNull()).isNull()
        assertThat(base.copy(matchValue = "  ").toFilterRuleOrNull()).isNull()
        assertThat(base.copy(target = "builtin:nope").toFilterRuleOrNull()).isNull()
        assertThat(base.copy(target = "custom:9").toFilterRuleOrNull(setOf(7))).isNull()
        assertThat(
            base.copy(matchType = "category", matchValue = "nope").toFilterRuleOrNull(),
        ).isNull()
        assertThat(
            base.copy(matchType = "category", matchValue = "otp").toFilterRuleOrNull(),
        ).isNotNull()
    }

    @Test
    fun `one invalid rule refuses the whole set`() {
        val good = SyncProtocol.SyncedFilterRule("1", "keyword", "a", "builtin:other")
        val bad = SyncProtocol.SyncedFilterRule("2", "keyword", "", "builtin:other")
        assertThat(parseSyncedFilterRules(listOf(good), emptySet())).hasSize(1)
        assertThat(parseSyncedFilterRules(listOf(good, bad), emptySet())).isNull()
        // Duplicate ids refuse too.
        assertThat(parseSyncedFilterRules(listOf(good, good), emptySet())).isNull()
    }

    @Test
    fun `old custom_categories JSON without filter_rules decodes empty`() {
        val parsed = SyncProtocol.parse(
            """{"type":"custom_categories","categories":[],"assignments":[]}""",
        )
        // The hub-side parser does not accept server frames; the
        // DTO decode is what the tablet uses, so check it directly.
        assertThat(parsed).isNotNull()
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.CustomCategories>(
            """{"categories":[],"assignments":[]}""",
        )
        assertThat(decoded.filterRules).isEmpty()
    }

    @Test
    fun `set_custom_filter_rules parses as a settings command`() {
        val parsed = SyncProtocol.parse(
            """{"type":"set_custom_filter_rules","filter_rules":[""" +
                """{"id":"3","match_type":"keyword","match_value":"invoice",""" +
                """"target":"custom:7","enabled":true}]}""",
        )
        assertThat(parsed).isInstanceOf(SyncProtocol.Parsed.SetCustomFilterRules::class.java)
        val value = (parsed as SyncProtocol.Parsed.SetCustomFilterRules).value
        assertThat(value.filterRules).hasSize(1)
        assertThat(value.filterRules[0].target).isEqualTo("custom:7")
    }

    @Test
    fun `schedule_message recurrence is optional and round-trips`() {
        val old = SyncProtocol.json.decodeFromString<SyncProtocol.ScheduleMessage>(
            """{"client_message_id":"k","conversation_id":"1","body":"hi","send_at":5}""",
        )
        assertThat(old.recurrence).isNull()
        val parsed = SyncProtocol.parse(
            """{"type":"schedule_message","client_message_id":"k",""" +
                """"conversation_id":"1","body":"hi","send_at":5,""" +
                """"recurrence":"monthly:31"}""",
        )
        assertThat(parsed).isInstanceOf(SyncProtocol.Parsed.ScheduleMessage::class.java)
        // The legacy string form reads as the canonical object.
        assertThat(
            (parsed as SyncProtocol.Parsed.ScheduleMessage).value.recurrence,
        ).isEqualTo(
            SyncProtocol.RecurrenceWire(freq = "monthly", anchorDay = 31),
        )
    }

    @Test
    fun `canonical custom_filters snapshot encodes the desktop shape`() {
        val rules = listOf(
            CustomFilterRule(
                id = 42,
                matchType = CustomFilterRule.MatchType.KEYWORD,
                matchValue = "invoice",
                targetBuiltin = MessageCategory.TRANSACTIONS,
                name = "Invoices",
            ),
            CustomFilterRule(
                id = 43,
                matchType = CustomFilterRule.MatchType.SENDER,
                matchValue = "+15551234567",
                targetCustomId = 7,
            ),
        )
        val frame = SyncProtocol.encodeCustomFilters(rules.toCustomFilters())
        assertThat(frame).contains("\"type\":\"custom_filters\"")
        assertThat(frame).contains("\"kind\":\"keyword\"")
        assertThat(frame).contains("\"pattern\":\"invoice\"")
        assertThat(frame).contains("\"target_category_key\":\"builtin:transactions\"")
        assertThat(frame).contains("\"sort_order\":0")
        assertThat(frame).contains("\"name\":\"Invoices\"")
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.CustomFilters>(
            frame.substringAfter("\"rules\":").let { "{\"rules\":$it" },
        )
        assertThat(parseCustomFilterWires(decoded.rules, emptySet())).isEqualTo(rules)
    }

    @Test
    fun `set_custom_filters drops malformed, dedupes, assigns hub ids`() {
        val parsed = SyncProtocol.parse(
            "{\"type\":\"set_custom_filters\",\"rules\":[" +
                "{\"id\":\"filter-abc\",\"enabled\":true,\"kind\":\"keyword\"," +
                "\"pattern\":\"invoice\",\"target_category_key\":\"custom:9\"," +
                "\"sort_order\":1}," +
                "{\"id\":\"5\",\"kind\":\"bogus\",\"pattern\":\"x\"," +
                "\"target_category_key\":\"builtin:other\",\"sort_order\":0}," +
                "{\"id\":\"5\",\"kind\":\"category\",\"pattern\":\"promotional\"," +
                "\"target_category_key\":\"promotional\",\"sort_order\":0}]}",
        )
        assertThat(parsed).isInstanceOf(SyncProtocol.Parsed.SetCustomFilters::class.java)
        val rules = parseCustomFilterWires(
            (parsed as SyncProtocol.Parsed.SetCustomFilters).value.rules,
            existingIds = setOf(5),
        )
        assertThat(rules).hasSize(2)
        // sort_order wins; the duplicate id kept the last entry;
        // the desktop-minted id got a fresh hub id above existing.
        assertThat(rules!![0].id).isEqualTo(5)
        assertThat(rules[0].targetBuiltin).isEqualTo(MessageCategory.PROMOTIONAL)
        assertThat(rules[1].id).isGreaterThan(5)
        // A custom target the hub no longer lists is kept, not lost.
        assertThat(rules[1].targetCustomId).isEqualTo(9)
    }

    @Test
    fun `authoring gate - delete and switch off are free, the rest is Pro`() {
        val on = CustomFilterRule(
            id = 1,
            matchType = CustomFilterRule.MatchType.KEYWORD,
            matchValue = "invoice",
            targetBuiltin = MessageCategory.OTHER,
        )
        val other = on.copy(id = 2, matchValue = "rent")
        val current = listOf(on, other)
        assertThat(filterSetAuthors(current, current)).isFalse()
        assertThat(filterSetAuthors(current, listOf(on.copy(enabled = false), other))).isFalse()
        assertThat(filterSetAuthors(current, listOf(other))).isFalse()
        assertThat(filterSetAuthors(current, emptyList())).isFalse()
        assertThat(filterSetAuthors(current, current + on.copy(id = 3))).isTrue()
        assertThat(
            filterSetAuthors(current, listOf(on.copy(matchValue = "bill"), other)),
        ).isTrue()
        val off = on.copy(enabled = false)
        assertThat(filterSetAuthors(listOf(off), listOf(on))).isTrue()
    }

    @Test
    fun `recurrence object parses, validates, and echoes canonically`() {
        val parsed = SyncProtocol.parse(
            "{\"type\":\"schedule_message\",\"client_message_id\":\"k\"," +
                "\"conversation_id\":\"1\",\"body\":\"hi\",\"send_at\":1795123456789," +
                "\"recurrence\":{\"freq\":\"weekly\",\"interval\":2," +
                "\"weekdays\":[1,3],\"count\":10}}",
        )
        val wire = (parsed as SyncProtocol.Parsed.ScheduleMessage).value.recurrence
        assertThat(wire).isEqualTo(
            SyncProtocol.RecurrenceWire(
                freq = "weekly",
                interval = 2,
                weekdays = listOf(1, 3),
                count = 10,
            ),
        )
        assertThat(wire!!.isValid()).isTrue()
        val ack = SyncProtocol.encodeMessageScheduled(
            SyncProtocol.MessageScheduled("k", "9", "1", 1795123456789, wire),
        )
        assertThat(ack).contains(
            "\"recurrence\":{\"freq\":\"weekly\",\"interval\":2," +
                "\"weekdays\":[1,3],\"count\":10}",
        )
        // Out-of-contract values read as invalid, never one-time.
        val bad = SyncProtocol.parse(
            "{\"type\":\"schedule_message\",\"client_message_id\":\"k\"," +
                "\"conversation_id\":\"1\",\"body\":\"hi\",\"send_at\":5," +
                "\"recurrence\":{\"freq\":\"daily\",\"interval\":99}}",
        )
        assertThat(
            (bad as SyncProtocol.Parsed.ScheduleMessage).value.recurrence!!.isValid(),
        ).isFalse()
        // One-time frames carry no recurrence key at all.
        val oneTime = SyncProtocol.encodeMessageScheduled(
            SyncProtocol.MessageScheduled("k", "9", "1", 5, null),
        )
        assertThat(oneTime).doesNotContain("recurrence")
    }
}
