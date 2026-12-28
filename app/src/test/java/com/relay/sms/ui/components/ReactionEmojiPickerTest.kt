/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 24 — the "+" reaction picker's testable surface
 * ([ReactionEmojiPickerSheet]): the emoji set it shows, the search
 * filtering ([emojiMatchesQuery]) and the tap toggle ([toggleReaction]).
 * The sheet itself is a composable (no Compose test harness in this
 * repo), so these pure functions are what the tests cover. The toggle is
 * shared with the quick-reaction row ([QuickReactionRowTest] covers it
 * from the row's side); the cases here pin the picker's contract,
 * including the skin-tone variants its long-press picker hands it.
 */
class ReactionEmojiPickerTest {

    // The set: 880 emojis in titled sections, no more, no duplicates.

    @Test fun `the picker shows all 880 emojis`() {
        assertThat(EMOJI_GRID_EMOJIS).hasSize(880)
    }

    @Test fun `face with open mouth is in the smileys and searchable`() {
        // Kristin 2026-12-28: 😮 was missing from the grid entirely.
        // Exactly U+1F62E, no variation selector, once, in Smileys.
        val smileys = EMOJI_SECTIONS.first().emojis
        assertThat(smileys.count { it == "😮" }).isEqualTo(1)
        assertThat("😮".codePointCount(0, "😮".length)).isEqualTo(1)
        assertThat("😮".codePointAt(0)).isEqualTo(0x1F62E)
        assertThat(emojiMatchesQuery("😮", "open mouth")).isTrue()
        assertThat(emojiMatchesQuery("😮", "surprised")).isTrue()
        assertThat(emojiMatchesQuery("😮", "wow")).isTrue()
    }

    @Test fun `the audit additions are in the picker and searchable`() {
        // Kristin 2026-12-28 asked to check for other missing basics;
        // these 55 were the plainly common omissions.
        assertThat(EMOJI_GRID_EMOJIS).containsAtLeast(
            "🙂", "😳", "🥺", "😱", "😲", "🤩", "😐", "🙁",
            "😔", "🤭", "🥲", "🤤", "🤷", "🤦", "🙋", "💁",
            "🙅", "🙆", "✋", "🤌", "💋", "🐾", "🐺", "🦈",
            "🐘", "🍞", "🧀", "🍳", "🍻", "🍸", "🍯", "🎵",
            "🎶", "🥊", "⛳", "🚗", "✈️", "🚀", "🏠", "📞",
            "📦", "📝", "🔍", "🎆", "🎇", "🌴", "🌳", "🍁",
            "💐", "➡️", "⬅️", "⬆️", "⬇️", "🔴", "🔵",
        )
        assertThat(emojiMatchesQuery("🙂", "slight smile")).isTrue()
        assertThat(emojiMatchesQuery("🤷", "shrug")).isTrue()
        assertThat(emojiMatchesQuery("✋", "raised hand")).isTrue()
        assertThat(emojiMatchesQuery("🚗", "car")).isTrue()
        assertThat(emojiMatchesQuery("🎆", "fireworks")).isTrue()
        // Gesture people and hands keep long-press skin tones.
        assertThat(supportsSkinTones("🤷")).isTrue()
        assertThat(supportsSkinTones("✋")).isTrue()
    }

    @Test fun `the second expansion additions are in the picker and searchable`() {
        // Kristin 2026-12-28, after the first audit: "more added, are
        // there more missing that are common (outside the ones I chose
        // to remove)?" 340 more common emojis, every category.
        assertThat(EMOJI_GRID_EMOJIS).containsAtLeast(
            "😗", "🤐", "😑", "😶", "🤓", "😕", "😟", "😨",
            "😰", "😤", "😠", "🤬", "💩", "🤡", "👀", "🧠",
            "🧒", "🥷", "🤴", "👸", "🧕", "🤰", "🙇", "👂",
            "👨‍👩‍👦‍👦", "👩‍👧‍👧", "🖐️", "🤘", "🤏", "✍️", "💅",
            "❤️‍🔥", "🐕", "🐈", "🐎", "🐑", "🦃", "🐊", "🐟",
            "🍏", "🥒", "🍄", "🥐", "🥚", "🥩", "🥪", "🍵",
            "🥇", "🥈", "🥉", "🎣", "♟️", "🚙", "🚌", "🚲",
            "🏍️", "🏖️", "🏥", "🏫", "🔋", "💵", "💳", "🔨",
            "💊", "🚽", "🧳", "🎒", "👖", "💄", "🌎", "🌅",
            "🌇", "☁️", "⚡", "💥", "🍂", "▶️", "⏸️", "🔀",
            "☮️", "✝️", "☪️", "✔️", "🟢", "⚫", "🇷🇺", "🇵🇭",
        )
        assertThat(emojiMatchesQuery("🤐", "zipper")).isTrue()
        assertThat(emojiMatchesQuery("👀", "eyes")).isTrue()
        assertThat(emojiMatchesQuery("🐕", "dog")).isTrue()
        assertThat(emojiMatchesQuery("🥇", "gold medal")).isTrue()
        assertThat(emojiMatchesQuery("🚲", "bike")).isTrue()
        assertThat(emojiMatchesQuery("🇷🇺", "russia")).isTrue()
        // New people and hands keep long-press skin tones; the
        // body parts in Smileys do not offer them.
        assertThat(supportsSkinTones("🥷")).isTrue()
        assertThat(supportsSkinTones("🖐️")).isTrue()
        assertThat(supportsSkinTones("👀")).isFalse()
        // Every grid emoji is searchable (no keyword orphans either way).
        EMOJI_GRID_EMOJIS.forEach { emoji ->
            assertThat(EMOJI_KEYWORDS).containsKey(emoji)
        }
        assertThat(EMOJI_KEYWORDS.keys).containsExactlyElementsIn(EMOJI_GRID_EMOJIS)
    }

    @Test fun `no emoji appears twice in the picker`() {
        assertThat(EMOJI_GRID_EMOJIS).containsNoDuplicates()
    }

    @Test fun `the picker keeps its fourteen titled sections`() {
        assertThat(EMOJI_SECTIONS).hasSize(14)
        assertThat(EMOJI_SECTIONS.map { it.titleRes }).containsNoDuplicates()
        EMOJI_SECTIONS.forEach { section ->
            assertThat(section.emojis).isNotEmpty()
        }
    }

    @Test fun `the excluded same-sex couples stay out of the picker`() {
        // Rounds 15-16, per Kristin: these stay out of the grid.
        assertThat(EMOJI_GRID_EMOJIS).containsNoneOf(
            "👨‍❤️‍👨",
            "👩‍❤️‍👩",
            "👨‍❤️‍💋‍👨",
            "👩‍❤️‍💋‍👩",
            "👭",
            "👬",
            "💑",
            "💏",
            "🧑‍🤝‍🧑",
        )
    }

    @Test fun `the excluded same-sex-parent families stay out of the picker`() {
        // Rounds 15-16, per Kristin: these stay out of the grid.
        assertThat(EMOJI_GRID_EMOJIS).containsNoneOf(
            "👨‍👨‍👦",
            "👨‍👨‍👧",
            "👨‍👨‍👧‍👦",
            "👩‍👩‍👦",
            "👩‍👩‍👧",
            "👩‍👩‍👧‍👦",
        )
    }

    @Test fun `the kept couples and families are still in the picker`() {
        // Guards the two tests above against a vacuous pass (e.g. a
        // broken exclusion list hiding a missing section).
        assertThat(EMOJI_GRID_EMOJIS).containsAtLeast(
            "👩‍❤️‍👨",
            "👩‍❤️‍💋‍👨",
            "👫",
            "👨‍👩‍👦",
            "👨‍👩‍👧",
            "👨‍👩‍👧‍👦",
            "👪",
        )
    }

    @Test fun `excluded couple recents are recognised with skin tones`() {
        assertThat(isExcludedCoupleEmoji("🧑🏽‍🤝‍🧑🏽")).isTrue()
        assertThat(isExcludedCoupleEmoji("👩🏽‍❤️‍👩🏽")).isTrue()
        assertThat(isExcludedCoupleEmoji("👩🏽‍❤️‍👨🏽")).isFalse()
        assertThat(quickReactionEmojis(listOf("💑", "🎉"))).doesNotContain("💑")
    }

    // Search filtering — while the query is non-blank the picker
    // collapses the sections into the flat match list (see [EmojiGrid]).

    @Test fun `searching cry finds the crying faces`() {
        val results = EMOJI_GRID_EMOJIS.filter { emojiMatchesQuery(it, "cry") }
        assertThat(results).containsAtLeast("😭", "😢")
    }

    @Test fun `search is case-insensitive`() {
        val results = EMOJI_GRID_EMOJIS.filter { emojiMatchesQuery(it, "CRY") }
        assertThat(results).containsAtLeast("😭", "😢")
    }

    @Test fun `every word of the query must match`() {
        assertThat(emojiMatchesQuery("👍", "thumbs up")).isTrue()
        assertThat(emojiMatchesQuery("👍", "thumbs down")).isFalse()
    }

    @Test fun `surrounding whitespace in the query is ignored`() {
        assertThat(emojiMatchesQuery("😭", "  cry  ")).isTrue()
    }

    @Test fun `an unknown word matches nothing`() {
        val results = EMOJI_GRID_EMOJIS.filter { emojiMatchesQuery(it, "zzqzx") }
        assertThat(results).isEmpty()
    }

    // Tap behaviour — the picker applies [toggleReaction] and stores
    // the result (`null` = removal), then closes.

    @Test fun `tapping an emoji with no reaction applies it`() {
        assertThat(toggleReaction(null, "🎉", isOwnReaction = true)).isEqualTo("🎉")
    }

    @Test fun `tapping the applied emoji again removes the reaction`() {
        assertThat(toggleReaction("🎉", "🎉", isOwnReaction = true)).isNull()
    }

    @Test fun `tapping a different emoji swaps the reaction`() {
        assertThat(toggleReaction("🎉", "🔥", isOwnReaction = true)).isEqualTo("🔥")
    }

    @Test fun `a skin-tone variant from the long-press picker swaps the reaction`() {
        // The grid's tone picker hands the picker a toned variant; it is
        // a different emoji from the base, so it swaps rather than removes.
        assertThat(toggleReaction("👍", "👍🏽", isOwnReaction = true)).isEqualTo("👍🏽")
    }

    @Test fun `tapping the applied skin-tone variant again removes the reaction`() {
        assertThat(toggleReaction("👍🏽", "👍🏽", isOwnReaction = true)).isNull()
    }

    // Round 54 — ownership: the full picker shares the quick row's
    // toggle, so someone else's emoji never toggles off here either.

    @Test fun `tapping someone else's emoji in the picker does not remove it`() {
        assertThat(toggleReaction("🎉", "🎉", isOwnReaction = false)).isEqualTo("🎉")
    }

    @Test fun `tapping a different emoji in the picker replaces someone else's reaction`() {
        assertThat(toggleReaction("🎉", "🔥", isOwnReaction = false)).isEqualTo("🔥")
    }
}
