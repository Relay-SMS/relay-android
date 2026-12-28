/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

// EmojiSection lives in this file with its data (EMOJI_SECTIONS) rather than
// in a file of its own — the file-name rule is suppressed for the whole file.
@file:Suppress("MatchingDeclarationName")

package com.relay.sms.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import coil.ImageLoader
import coil.decode.GifDecoder
import com.caverock.androidsvg.SVG
import com.relay.sms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Emoji data for the picker, plus the legacy Twemoji subset.
 *
 * The emoji drawer/search/reaction picker render Unicode emoji with the
 * device's system emoji font (Kristin, 2026-12-15), matching the
 * quick-reaction bar and messages. No emoji font is bundled: GrapheneOS/
 * Pixel show Noto, Samsung shows Samsung's emoji, and older Android uses
 * its own system fallback. The emoji sent in a text or reaction is just
 * Unicode either way.
 *
 * Twemoji graphics ([STICKER_EMOJIS]) are no longer the
 * built-in Relay Mix pack — that is the flat 96-sticker WebP
 * pack in `stickers/BuiltinRelayMixArtwork.kt` (Kristin
 * 2026-12-21). They remain bundled for exactly one live path:
 * a linked desktop that still sends a built-in sticker as its
 * emoji alone (`sticker_emoji`, no bytes) has the phone render
 * it here ([stickerSendUri]); removing the assets would break
 * that send until desktop moves to the new pack. From the
 * jdecked/twemoji fork (Unicode 17), NOT the original
 * twitter/twemoji (unmaintained since 2023, Unicode 14 only).
 * Graphics CC-BY 4.0 — see THIRD_PARTY_NOTICES.md and the
 * `twemoji_attribution` string shown on the License screen.
 *
 * Assets, bundled from the fork's `assets/svg/` and `assets/72x72/`:
 * - `assets/twemoji/svg/<codepoint>.svg` — the 38-emoji subset,
 *   rendered to a 512px PNG at send time.
 * - `assets/twemoji/png/<codepoint>.png` — 72x72 PNG, same subset, the
 *   send-time fallback if the SVG render fails.
 *
 * Filename rule (verified against the fork, round 14): the emoji's code
 * points in lowercase hex joined with `-`. U+FE0F is stripped ONLY for a
 * single-codepoint emoji — the red heart is `2764.svg`, not
 * `2764-fe0f.svg` — but KEPT in multi-codepoint sequences: the man health
 * worker is `1f468-200d-2695-fe0f.svg`, the rainbow flag is
 * `1f3f3-fe0f-200d-1f308.svg` (see [twemojiFileName]).
 */

/** One titled section of the emoji grid. */
data class EmojiSection(
    @androidx.annotation.StringRes val titleRes: Int,
    val emojis: List<String>,
)

/**
 * The hand emojis — every one of them ships skin-tone variants (see
 * [SKIN_TONE_MODIFIERS]), so the list lives here once and the Hands section
 * below reuses it.
 */
val HAND_EMOJIS: List<String> = listOf(
    "👍", "👎", "👌", "✌️", "🤞", "🤟", "🤙", "👏",
    "🙌", "🙏", "💪", "👋", "🤝", "👊", "✊", "👈",
    "👉", "👆", "👇", "☝️",
    "🫰", "🫵", "🫶", "🤲", "👐", "🫳", "🫴",
    "✋", "🤌",
    "🖐️", "🤚", "🖖", "🤘", "🤏", "🖕", "✍️", "💅",
    "🤳", "🫸", "🫷",
)

/**
 * Round 14 — the people emojis (Kristin, 2026-11-11: the grid had no
 * man/woman/person). Single-codepoint only, like the rest of the set — no
 * ZWJ sequences (families, gendered professions), which need a different
 * tone-modifier placement. Every one of these supports skin tones, so they
 * all ship the five variants and long-press opens the tone picker, like
 * hands. Deliberately NOT here: 👼 🧞 🧟 — Unicode gives them no skin
 * tones at all, so they would be the only cells where long-press does
 * nothing.
 */
val PEOPLE_EMOJIS: List<String> = listOf(
    "👶", "👦", "👧", "🧑", "👨", "👩", "🧓", "👴", "👵",
    "👱", "👲", "👳", "👮", "👷", "💂", "🕵️", "👰", "🤵",
    "🎅", "🤶", "🦸", "🦹", "🧙", "🧚", "🧛", "🧜", "🧝",
    "💆", "💇", "🚶", "🏃", "💃", "🕺", "🧖", "🧗", "🤸",
    "🏄", "🏊", "🚴",
    "🏋️", "🤾", "🤽", "🧘", "🧎", "🧍", "🏌️", "⛹️",
    "🚣",
    "🤷", "🤦", "🙋", "💁", "🙅", "🙆",
    "🧒", "🧑‍🦰", "🧑‍🦱", "🧑‍🦳", "🧑‍🦲", "🥷", "🤴", "👸",
    "🧕", "🤰", "🤱", "🙍", "🙎", "🧏", "🙇", "🏂",
    "🏇", "🚵", "👯", "🛀", "🛌", "👂", "👃",
)

/**
 * Round 14 — the family emojis (Kristin, 2026-11-11). ZWJ sequences
 * (man/woman + children); families take no skin tones in Unicode, so
 * none of these is in [SKIN_TONE_BASES]. Round 15 — the same-sex-parent
 * families (👨‍👨‍👦 👨‍👨‍👧 👨‍👨‍👧‍👦 👩‍👩‍👦 👩‍👩‍👧
 * 👩‍👩‍👧‍👦) are deliberately not included, per Kristin.
 */
val FAMILY_EMOJIS: List<String> = listOf(
    "👨‍👩‍👦", "👨‍👩‍👧", "👨‍👩‍👧‍👦", "👨‍👦", "👨‍👧", "👨‍👧‍👦",
    "👩‍👦", "👩‍👧", "👩‍👧‍👦", "👪",
    "👨‍👩‍👦‍👦", "👨‍👩‍👧‍👧", "👨‍👦‍👦", "👨‍👧‍👧", "👩‍👦‍👦", "👩‍👧‍👧",
)

/**
 * Round 14 — the couples. Hearts and kisses take skin tones (Unicode 14,
 * both people — see [COUPLE_TONE_EMOJIS]); the plain holding-hands
 * pair (👫) does not. Only explicitly opposite-sex couples are
 * included, per Kristin: the same-sex pairs and the generic/neutral
 * couple glyphs (which system fonts may render as same-sex pairs) are
 * deliberately excluded — see [isExcludedCoupleEmoji].
 */
val COUPLE_EMOJIS: List<String> = listOf(
    "👩‍❤️‍👨",
    "👩‍❤️‍💋‍👨",
    "👫",
)

/**
 * Couple/family variants Kristin asked to keep out of the picker:
 * explicit same-sex couples and same-sex-parent families, plus the
 * generic couple-with-heart, kiss, and neutral holding-hands glyphs,
 * whose system-font rendering can depict a same-sex pair. Used to
 * filter stale recents as well as the grid itself.
 */
private val EXCLUDED_COUPLE_EMOJIS: Set<String> = setOf(
    "👨‍❤️‍👨", "👩‍❤️‍👩", "👨‍❤️‍💋‍👨", "👩‍❤️‍💋‍👩", "👭", "👬",
    "💑", "💏", "🧑‍🤝‍🧑",
    "👨‍👨‍👦", "👨‍👨‍👧", "👨‍👨‍👧‍👦",
    "👩‍👩‍👦", "👩‍👩‍👧", "👩‍👩‍👧‍👦",
)

/** True for an excluded couple/family emoji, including skin-tone variants. */
fun isExcludedCoupleEmoji(emoji: String): Boolean {
    fun base(value: String): String {
        val out = StringBuilder()
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (codePoint !in EMOJI_SKIN_TONES &&
                codePoint != EMOJI_VARIATION_SELECTOR
            ) {
                out.appendCodePoint(codePoint)
            }
            index += Character.charCount(codePoint)
        }
        return out.toString()
    }
    val stripped = base(emoji)
    return EXCLUDED_COUPLE_EMOJIS.any { base(it) == stripped }
}

/**
 * Couples that take skin tones — the opposite-sex heart and kiss.
 * One per line: the 3-3-1 grouping tripped ktlint's argument-wrapping rule.
 */
val COUPLE_TONE_EMOJIS: List<String> = listOf(
    "👩‍❤️‍👨",
    "👩‍❤️‍💋‍👨",
)

/**
 * Round 14 — the professions (woman/man/person × 16 jobs). ZWJ sequences;
 * the tone modifier follows the person component ([skinToneVariants]).
 */
val PROFESSION_EMOJIS: List<String> = listOf(
    "👩‍⚕️", "👨‍⚕️", "🧑‍⚕️", "👩‍🎓", "👨‍🎓", "🧑‍🎓", "👩‍🏫", "👨‍🏫",
    "🧑‍🏫", "👩‍⚖️", "👨‍⚖️", "🧑‍⚖️", "👩‍🌾", "👨‍🌾", "🧑‍🌾", "👩‍🍳",
    "👨‍🍳", "🧑‍🍳", "👩‍🔧", "👨‍🔧", "🧑‍🔧", "👩‍🏭", "👨‍🏭", "🧑‍🏭",
    "👩‍💼", "👨‍💼", "🧑‍💼", "👩‍🔬", "👨‍🔬", "🧑‍🔬", "👩‍💻", "👨‍💻",
    "🧑‍💻", "👩‍🎤", "👨‍🎤", "🧑‍🎤", "👩‍🎨", "👨‍🎨", "🧑‍🎨", "👩‍✈️",
    "👨‍✈️", "🧑‍✈️", "👩‍🚀", "👨‍🚀", "🧑‍🚀", "👩‍🚒", "👨‍🚒", "🧑‍🚒",
)

/**
 * Round 14 — the country flags (top 40) plus rainbow and pirate. Flag
 * sequences (regional indicators, or tag characters for 🇬🇧); no skin
 * tones. The 🇬🇧 file is a tag sequence (`1f3f4-e0067-…-e007f`),
 * handled by the same filename rule.
 */
val FLAG_EMOJIS: List<String> = listOf(
    "🇺🇸", "🇬🇧", "🇨🇦", "🇫🇷", "🇩🇪", "🇪🇸", "🇮🇹", "🇲🇽",
    "🇧🇷", "🇯🇵", "🇰🇷", "🇨🇳", "🇮🇳", "🇦🇺", "🇳🇱", "🇸🇪",
    "🇳🇴", "🇩🇰", "🇫🇮", "🇨🇭", "🇦🇹", "🇧🇪", "🇮🇪", "🇵🇹",
    "🇬🇷", "🇵🇱", "🇺🇦", "🇿🇦", "🇳🇿", "🇦🇷", "🏳️‍🌈", "🏴‍☠️",
    "🇷🇺", "🇮🇩", "🇵🇰", "🇳🇬", "🇧🇩", "🇵🇭", "🇻🇳", "🇹🇷",
    "🇪🇬", "🇮🇷",
)

/**
 * The curated emoji set, grouped into titled sections (same order as
 * before — most common first within each section). The grid renders one
 * header per section in the main screen's section-header style.
 */
val EMOJI_SECTIONS: List<EmojiSection> = listOf(
    EmojiSection(
        R.string.emoji_section_smileys,
        listOf(
            "😂", "🤣", "😊", "😍", "😘", "😅", "😁", "😉",
            "😋", "😎", "🥰", "😜", "🤔", "🙄", "😴", "🤯",
            "🥳", "😭", "😢", "😡", "🤗", "😇", "😏", "😌",
            "😬", "🤨", "🫠", "🥹", "😪", "😷", "🥵", "🥶",
            "😃", "😄", "😆", "😝", "😛", "🤪", "🙃", "😀",
            "🫡", "🤫", "😮", "🫢", "🫣", "🥴", "🤢", "🤮",
            "🤧", "🥱", "🤠", "🥸", "😈", "👻", "💀", "🤖",
            "👽", "🎃",
            "🙂", "😳", "🥺", "😱", "😲", "🤩", "😐", "🙁",
            "😔", "🤭", "🥲", "🤤",
            "😗", "😙", "😚", "☺️", "🤑", "🤐", "😑", "😶",
            "🫥", "🤥", "😵", "😵‍💫", "🤓", "🧐", "😕", "😟",
            "☹️", "😯", "😦", "😧", "😨", "😰", "😥", "😖",
            "😣", "😞", "😓", "😩", "😫", "😤", "😠", "🤬",
            "🤒", "🤕", "🫨", "🫤", "👿", "☠️", "💩", "🤡",
            "👾", "😺", "😸", "😹", "😻", "😼", "😽", "🙀",
            "😿", "😾", "👀", "👁️", "🧠", "🦷", "👅", "👄",
        ),
    ),
    EmojiSection(R.string.emoji_section_people, PEOPLE_EMOJIS),
    EmojiSection(R.string.emoji_section_families, FAMILY_EMOJIS),
    EmojiSection(R.string.emoji_section_couples, COUPLE_EMOJIS),
    EmojiSection(R.string.emoji_section_professions, PROFESSION_EMOJIS),
    EmojiSection(R.string.emoji_section_hands, HAND_EMOJIS),
    EmojiSection(
        R.string.emoji_section_hearts,
        listOf(
            "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
            "🤎", "💔", "💕", "💖", "💗", "💓", "💞", "💘",
            "💝",
            "💟", "❣️", "🫀", "🩷", "🩵", "🩶",
            "💋",
            "❤️‍🔥", "❤️‍🩹", "♥️",
        ),
    ),
    EmojiSection(
        R.string.emoji_section_animals,
        listOf(
            "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼",
            "🐨", "🐯", "🦁", "🐮", "🐷", "🐸", "🐵", "🙈",
            "🙉", "🙊", "🐔", "🐧", "🐦", "🦄", "🐝", "🦋",
            "🐢", "🐍", "🐳", "🐬",
            "🦒", "🦘", "🦥", "🦦", "🦔", "🦇", "🦉", "🦅",
            "🦆", "🦢", "🦩", "🐙", "🦀", "🦞", "🐠", "🦖",
            "🐾", "🐺", "🦈", "🐘",
            "🐕", "🐈", "🐴", "🐎", "🦌", "🐖", "🐑", "🐐",
            "🐪", "🦙", "🦛", "🦏", "🐇", "🦝", "🐓", "🦃",
            "🕊️", "🦜", "🐊", "🐋", "🐟", "🐡", "🦐", "🦑",
            "🐌", "🐜", "🐞", "🕷️", "🦂", "🦎", "🐉", "🦕",
            "🐛", "🐚",
        ),
    ),
    EmojiSection(
        R.string.emoji_section_food,
        listOf(
            "🍎", "🍐", "🍊", "🍋", "🍌", "🍉", "🍇", "🍓",
            "🫐", "🍒", "🍑", "🥭", "🍍", "🥥", "🥝", "🍅",
            "🍆", "🥑", "🥦", "🥕", "🌽", "🌶️", "🍕", "🍔",
            "🍟", "🌭", "🍿", "🍩", "🍪", "🎂", "🍰", "🧁",
            "🍫", "🍬", "🍭", "🍺", "🍷", "🥂", "🍾", "☕",
            "🧋", "🥤",
            "🥞", "🧇", "🥓", "🍗", "🌮", "🌯", "🥗", "🍝",
            "🍜", "🍣", "🍤", "🥟", "🍦", "🧃", "🥛", "🫖",
            "🍞", "🧀", "🍳", "🍻", "🍸", "🍯",
            "🍏", "🍈", "🥒", "🍄", "🥜", "🥔", "🧄", "🧅",
            "🥐", "🥖", "🥨", "🥯", "🥚", "🍖", "🥩", "🥪",
            "🥣", "🍱", "🍚", "🍛", "🍨", "🍮", "🍼", "🍵",
            "🍹", "🥃", "🧊", "🥢", "🍽️", "🥄", "🔪", "🍴",
        ),
    ),
    EmojiSection(
        R.string.emoji_section_activities,
        listOf(
            "⚽", "🏀", "🏈", "⚾", "🎾", "🏐", "🏉", "🎱",
            "🏓", "🏸", "🏆", "🎮", "🎲", "🧩", "🎯", "🎳",
            "🎸", "🎤", "🎧", "🎬", "🎨", "🎭", "🎪",
            "🎵", "🎶", "🥊", "⛳",
            "🥇", "🥈", "🥉", "🏅", "🥎", "🥏", "🏒", "🏏",
            "🎣", "🎿", "🛷", "♟️", "🃏", "🖼️", "🎼",
        ),
    ),
    EmojiSection(
        R.string.emoji_section_objects,
        listOf(
            "🎢", "🎁", "🎈", "🎉", "🎊", "✨", "💡", "📱",
            "💻", "⌚", "📷", "🔑", "🔒", "✂️", "📌", "📍",
            "✏️", "📚", "💰", "💎", "💍", "👑", "🎩", "👓",
            "🕶️", "🧢", "👕", "👗", "👠", "👟", "🧸",
            "💌", "📧", "🎟️", "🎫", "🪩", "🎻", "🥁", "🎺",
            "🎷", "🎹", "📸", "📹", "📺", "📻", "⏰", "⌛",
            "🚗", "✈️", "🚀", "🏠", "📞", "📦", "📝", "🔍",
            "🚙", "🚌", "🚓", "🚑", "🚒", "🚚", "🚲", "🛵",
            "🏍️", "🚨", "🚦", "⚓", "⛵", "🚢", "🚁", "🚆",
            "🗺️", "🧭", "🏖️", "🏝️", "🏔️", "🏕️", "🏡", "🏢",
            "🏥", "🏫", "🏨", "🏰", "🗽", "🎡", "🎠", "📲",
            "☎️", "🔋", "🔌", "🔦", "🕯️", "💸", "💵", "🪙",
            "💳", "🔧", "🔨", "🛠️", "🔫", "💣", "🧨", "🔮",
            "🧿", "🔭", "🔬", "💊", "💉", "🧹", "🧻", "🚽",
            "🚿", "🛁", "🧼", "🛒", "🚪", "🛏️", "🪑", "🧳",
            "🎒", "👜", "💼", "👢", "👒", "🎓", "🧣", "🧤",
            "🧥", "👔", "👖", "👙", "💄", "☂️",
        ),
    ),
    EmojiSection(
        R.string.emoji_section_nature,
        listOf(
            "☀️", "🌤️", "⛅", "🌧️", "⛈️", "❄️", "☃️", "⛄",
            "🌈", "🔥", "💧", "🌊", "🌍", "🌙", "⭐", "🌟",
            "🌸", "🌹", "🌺", "🌻", "🌼", "🌷", "🌱", "🌲",
            "🌵", "🍀",
            "🌋", "🌌", "🌠", "🌡️", "🌬️", "🌫️", "🌨️", "🌩️",
            "🌦️", "🪐", "🌕", "🌝",
            "🎆", "🎇", "🌴", "🌳", "🍁", "💐",
            "🌎", "🌏", "🌐", "🌅", "🌄", "🌇", "🌆", "🌃",
            "🌉", "♨️", "☁️", "💨", "🌪️", "💦", "☔", "⚡",
            "🌞", "🌛", "🌜", "🌚", "💫", "☄️", "💥", "💮",
            "🥀", "🪴", "🌾", "🌿", "☘️", "🍂", "🍃", "🌰",
        ),
    ),
    EmojiSection(
        R.string.emoji_section_symbols,
        listOf(
            "✅", "❌", "❓", "❗", "💯", "🔔", "🔕", "💬",
            "💭", "💤", "🛑", "⛔", "⚠️", "🚫",
            "➕", "➖", "✖️", "♾️", "©️", "®️", "™️", "🔱",
            "⚜️", "♻️", "✳️", "❇️",
            "➡️", "⬅️", "⬆️", "⬇️", "🔴", "🔵",
            "▶️", "⏸️", "⏹️", "⏭️", "⏮️", "⏩", "⏪", "🔀",
            "🔁", "◀️", "↗️", "↘️", "↙️", "↖️", "↔️", "↕️",
            "🔄", "☮️", "✝️", "☪️", "✡️", "☯️", "♀️", "♂️",
            "➗", "‼️", "⁉️", "❔", "❕", "☑️", "✔️", "❎",
            "⭕", "🟠", "🟡", "🟢", "🟣", "🟤", "⚫", "⚪",
        ),
    ),
    EmojiSection(R.string.emoji_section_flags, FLAG_EMOJIS),
)

/** Flat view of [EMOJI_SECTIONS], for callers that do not need sections. */
val EMOJI_GRID_EMOJIS: List<String> = EMOJI_SECTIONS.flatMap { it.emojis }

/**
 * Round 17 — true when the text is only emoji, up to [maxEmojis] of them
 * (default 3): a message that gets the big-emoji treatment in its bubble
 * (no background, enlarged glyph). A hand-rolled code-point scan, not
 * `BreakIterator`: the JDK one splits ZWJ sequences and skin tones, so a
 * detector built on it would disagree between local tests and the device
 * (see `dropLastGrapheme`). Counts grapheme clusters: a ZWJ chain, a
 * skin tone, VS16, a flag pair and a keycap each count as ONE emoji. Any
 * other character — letter, digit without its keycap mark, space inside
 * the text, punctuation — makes it not emoji-only.
 */
internal fun String.isEmojiOnlyMessage(maxEmojis: Int = 3): Boolean {
    val text = trim()
    if (text.isEmpty()) return false
    var count = 0
    var index = 0
    var valid = true
    var expectSecondRegional = false
    var justSawJoiner = false
    while (valid && index < text.length) {
        val codePoint = text.codePointAt(index)
        val charCount = Character.charCount(codePoint)
        when {
            codePoint == EMOJI_ZERO_WIDTH_JOINER -> justSawJoiner = true
            codePoint == EMOJI_VARIATION_SELECTOR ||
                codePoint in EMOJI_SKIN_TONES ||
                codePoint == EMOJI_KEYCAP_MARK -> {
                // Continuation of the current emoji: no count.
            }
            codePoint in EMOJI_REGIONAL_INDICATORS -> {
                // Flags are RI pairs; a pair counts as one emoji.
                if (expectSecondRegional) {
                    expectSecondRegional = false
                } else if (justSawJoiner) {
                    valid = false
                } else {
                    count++
                    expectSecondRegional = true
                }
                justSawJoiner = false
            }
            isKeycapBase(codePoint) -> {
                // A digit, # or * only counts with its keycap mark after
                // it — with an optional VS16 in between ("1" + VS16 +
                // U+20E3 is the usual form; VS16 is BMP, so one char).
                val afterBase = index + charCount
                val next = if (afterBase < text.length) text.codePointAt(afterBase) else -1
                val vs16Keycap = next == EMOJI_VARIATION_SELECTOR &&
                    afterBase + 1 < text.length &&
                    text.codePointAt(afterBase + 1) == EMOJI_KEYCAP_MARK
                val marked = next == EMOJI_KEYCAP_MARK || vs16Keycap
                if (marked && !justSawJoiner && !expectSecondRegional) {
                    count++
                } else {
                    valid = false
                }
                justSawJoiner = false
            }
            isEmojiBase(codePoint) -> {
                if (expectSecondRegional) {
                    valid = false
                } else if (!justSawJoiner) {
                    count++
                }
                justSawJoiner = false
            }
            else -> valid = false
        }
        if (count > maxEmojis) valid = false
        index += charCount
    }
    return valid && !expectSecondRegional && count in 1..maxEmojis
}

private fun isKeycapBase(codePoint: Int): Boolean =
    codePoint in '0'.code..'9'.code || codePoint == '#'.code || codePoint == '*'.code

/** Code points that can START an emoji (Unicode emoji-data ranges, pragmatic subset). */
private fun isEmojiBase(codePoint: Int): Boolean = when (codePoint) {
    0x00A9, 0x00AE, 0x203C, 0x2049, 0x2122, 0x2139 -> true
    in 0x2194..0x21AA, in 0x231A..0x231B, 0x2328, 0x2388, 0x23CF,
    in 0x23E9..0x23F3, in 0x23F8..0x23FA, 0x24C2,
    in 0x25AA..0x25AB, 0x25B6, 0x25C0, in 0x25FB..0x25FE,
    in 0x2600..0x27BF, in 0x2934..0x2935, in 0x2B05..0x2B07,
    in 0x2B1B..0x2B1C, 0x2B50, 0x2B55, 0x3030, 0x303D, 0x3297, 0x3299,
    in 0x1F000..0x1FAFF -> true
    else -> false
}

private const val EMOJI_ZERO_WIDTH_JOINER = 0x200D
private const val EMOJI_VARIATION_SELECTOR = 0xFE0F
private const val EMOJI_KEYCAP_MARK = 0x20E3
private val EMOJI_SKIN_TONES = 0x1F3FB..0x1F3FF
private val EMOJI_REGIONAL_INDICATORS = 0x1F1E6..0x1F1FF

/**
 * The legacy 38-emoji set: the emoji-slot choices when
 * assembling a custom pack from images (rendered with the
 * system font there), and the emojis a linked desktop can
 * still send by emoji alone for the phone to render from the
 * bundled Twemoji graphics. Not the Relay Mix pack anymore.
 */
val STICKER_EMOJIS: List<String> = listOf(
    "😂",
    "🤣",
    "😊",
    "😍",
    "😘",
    "😭",
    "😅",
    "😁",
    "😉",
    "😋",
    "😎",
    "🥰",
    "😜",
    "🤔",
    "😢",
    "😡",
    "🤗",
    "😇",
    "😏",
    "🙃",
    "🤯",
    "🥳",
    "😴",
    "🫠",
    "🥹",
    "🙈",
    "🙉",
    "🙊",
    "❤️",
    "💔",
    "💕",
    "🔥",
    "💯",
    "👍",
    "👏",
    "🙌",
    "💪",
    "🎉",
)

/**
 * Skin-tone modifiers, lightest to darkest (U+1F3FB–U+1F3FF). Built from
 * code points rather than written as literals: a modifier character is
 * invisible on its own, so a literal would be unreadable in source.
 */
private const val SKIN_TONE_LIGHT = 0x1F3FB
private const val SKIN_TONE_MEDIUM_LIGHT = 0x1F3FC
private const val SKIN_TONE_MEDIUM = 0x1F3FD
private const val SKIN_TONE_MEDIUM_DARK = 0x1F3FE
private const val SKIN_TONE_DARK = 0x1F3FF

val SKIN_TONE_MODIFIERS: List<String> = listOf(
    SKIN_TONE_LIGHT,
    SKIN_TONE_MEDIUM_LIGHT,
    SKIN_TONE_MEDIUM,
    SKIN_TONE_MEDIUM_DARK,
    SKIN_TONE_DARK,
).map { Character.toString(it) }

/** Emojis that ship skin-tone variants — hands, people, professions, and the tone-capable couples (round 14). */
val SKIN_TONE_BASES: Set<String> =
    (HAND_EMOJIS + PEOPLE_EMOJIS + PROFESSION_EMOJIS + COUPLE_TONE_EMOJIS).toSet()

/** Whether long-pressing [emoji] in the grid offers skin tones. */
fun supportsSkinTones(emoji: String): Boolean = emoji in SKIN_TONE_BASES

/**
 * The person emojis that take a tone modifier inside a ZWJ sequence — the
 * only person components in the set's sequences (professions, couples).
 * The modifier goes right after each of these, never after the other
 * components (the ❤️ in a couple keeps its
 * U+FE0F).
 */
private val ZWJ_PERSON_COMPONENTS: Set<String> = setOf("👨", "👩", "🧑")

/** Zero-width joiner, U+200D — the glue in ZWJ sequences (families, couples, professions, flags). */
private const val ZERO_WIDTH_JOINER = 0x200D

/**
 * The base emoji plus its five skin-tone variants, for the long-press
 * picker. For a single emoji the modifier replaces U+FE0F — "✌🏻" is U+270C
 * U+1F3FB. For a ZWJ sequence the modifier follows each person component
 * and the other components keep their FE0F: "👩🏻‍⚕️" is U+1F469 U+1F3FB
 * U+200D U+2695 U+FE0F. The base itself stays first: the
 * default yellow is a valid pick too.
 */
fun skinToneVariants(base: String): List<String> {
    val zwj = ZERO_WIDTH_JOINER.toChar().toString()
    val parts = base.split(zwj)
    if (parts.size == 1) {
        val stripped = base.filter { it.code != VARIATION_SELECTOR_16 }
        return listOf(base) + SKIN_TONE_MODIFIERS.map { stripped + it }
    }
    return listOf(base) + SKIN_TONE_MODIFIERS.map { modifier ->
        parts.joinToString(zwj) { component ->
            val person = component.filter { it.code != VARIATION_SELECTOR_16 }
            if (person in ZWJ_PERSON_COMPONENTS) person + modifier else component
        }
    }
}

/**
 * Live emoji search (round 13 fix): English keywords per grid emoji,
 * lowercase, space-separated. Typing "cry" matches 😭 and 😢 ("cry") and
 * 😂 ("tears" only — it stays out of a "cry" search on purpose; tears of
 * joy are not crying). Matching is substring per word, so "cry" also finds
 * "crying". English only for now — the picker search is a typing aid, not
 * a translation layer.
 */
val EMOJI_KEYWORDS: Map<String, String> = mapOf(
    // Smileys
    "😂" to "laugh tears joy funny lol",
    "🤣" to "laugh rofl funny lol",
    "😊" to "smile happy blush",
    "😍" to "love heart eyes crush",
    "😘" to "kiss love wink",
    "😅" to "laugh sweat nervous relief",
    "😁" to "grin happy smile teeth",
    "😉" to "wink smile flirt",
    "😋" to "yum silly tongue tasty",
    "😎" to "cool sunglasses smile",
    "🥰" to "love smile hearts adore",
    "😜" to "silly tongue wink crazy",
    "🤔" to "think hmm confused wonder",
    "🙄" to "eyeroll annoyed whatever",
    "😴" to "sleep tired snore",
    "🤯" to "mind blown shock wow",
    "🥳" to "party celebrate birthday",
    "😭" to "cry sob tears sad",
    "😢" to "cry sad tear",
    "😡" to "angry mad rage",
    "🤗" to "hug love happy",
    "😇" to "angel innocent halo",
    "😏" to "smirk sly smile",
    "😌" to "calm relief peaceful",
    "😬" to "awkward grimace nervous",
    "🤨" to "suspicious skeptical eyebrow",
    "🫠" to "melt hot embarrassed",
    "🥹" to "holding back tears emotional",
    "😪" to "sleepy tired",
    "😷" to "sick mask ill",
    "🥵" to "hot sweat heat",
    "🥶" to "cold freeze ice",
    "😃" to "smile happy",
    "😄" to "smile laugh happy",
    "😆" to "laugh smile happy",
    "😝" to "tongue silly",
    "😛" to "tongue silly",
    "🤪" to "crazy silly zany",
    "🙃" to "upside down silly",
    "😀" to "smile happy grin",
    "🫡" to "salute respect yes sir",
    "🤫" to "shush quiet secret",
    "😮" to "face open mouth surprised wow shock",
    "🫢" to "surprise shock hand mouth oops",
    "🫣" to "peek shy hiding",
    "🥴" to "woozy dizzy drunk",
    "🤢" to "nauseated sick gross",
    "🤮" to "vomit sick puke",
    "🤧" to "sneeze sick achoo",
    "🥱" to "yawn tired sleepy bored",
    "🤠" to "cowboy hat yeehaw",
    "🥸" to "disguise glasses mustache spy",
    "😈" to "devil evil smirk horns",
    "👻" to "ghost boo halloween spooky",
    "💀" to "skull death dead",
    "🤖" to "robot bot ai",
    "👽" to "alien ufo space",
    "🎃" to "pumpkin halloween jack lantern",
    // People
    "👶" to "baby infant child",
    "👦" to "boy child kid son",
    "👧" to "girl child kid daughter",
    "🧑" to "person adult human",
    "👨" to "man adult male guy",
    "👩" to "woman adult female lady",
    "🧓" to "older person elderly senior",
    "👴" to "old man grandpa elderly senior",
    "👵" to "old woman grandma elderly senior",
    "👱" to "blond blonde person hair",
    "👲" to "skullcap person hat",
    "👳" to "turban person hat",
    "👮" to "police officer cop",
    "👷" to "construction worker builder hard hat",
    "💂" to "guard soldier royal",
    "🕵️" to "detective spy sleuth",
    "👰" to "bride veil wedding married",
    "🤵" to "groom tuxedo wedding married",
    "🎅" to "santa claus christmas",
    "🤶" to "mrs claus christmas santa",
    "🦸" to "superhero hero cape",
    "🦹" to "supervillain villain evil",
    "🧙" to "mage wizard witch magic",
    "🧚" to "fairy magic wings",
    "🧛" to "vampire dracula fangs",
    "🧜" to "merperson mermaid merman sea",
    "🧝" to "elf fantasy ears magic",
    "💆" to "massage spa face relax",
    "💇" to "haircut barber salon hair",
    "🚶" to "walking walk pedestrian",
    "🏃" to "running run jog sprint",
    "💃" to "dancing dance woman flamenco",
    "🕺" to "dancing dance man disco",
    "🧖" to "sauna steam spa relax",
    "🧗" to "climbing rock climb",
    "🤸" to "cartwheel gymnastics flip",
    "🏄" to "surfing surf wave",
    "🏊" to "swimming swim pool",
    "🚴" to "biking cycling bike ride",
    "🏋️" to "weightlifting gym lift weights",
    "🤾" to "handball sport ball",
    "🤽" to "water polo sport pool ball",
    "🧘" to "yoga meditation lotus calm",
    "🧎" to "kneeling person",
    "🧍" to "standing person",
    "🏌️" to "golf golfer sport",
    "⛹️" to "basketball ball sport",
    "🚣" to "rowing boat row",
    // Families
    "👨‍👩‍👦" to "family man woman boy",
    "👨‍👩‍👧" to "family man woman girl",
    "👨‍👩‍👧‍👦" to "family man woman girl boy",
    "👨‍👦" to "family man boy dad son",
    "👨‍👧" to "family man girl dad daughter",
    "👨‍👧‍👦" to "family man girl boy dad",
    "👩‍👦" to "family woman boy mom son",
    "👩‍👧" to "family woman girl mom daughter",
    "👩‍👧‍👦" to "family woman girl boy mom",
    "👪" to "family",
    // Couples
    "👩‍❤️‍👨" to "couple love heart woman man",
    "👩‍❤️‍💋‍👨" to "kiss couple love woman man",
    "👫" to "couple holding hands man woman",
    // Professions
    "👩‍⚕️" to "woman doctor nurse health worker medical",
    "👨‍⚕️" to "man doctor nurse health worker medical",
    "🧑‍⚕️" to "health worker doctor nurse medical person",
    "👩‍🎓" to "woman student graduate school college",
    "👨‍🎓" to "man student graduate school college",
    "🧑‍🎓" to "student graduate school college person",
    "👩‍🏫" to "woman teacher school",
    "👨‍🏫" to "man teacher school",
    "🧑‍🏫" to "teacher school person",
    "👩‍⚖️" to "woman judge court law",
    "👨‍⚖️" to "man judge court law",
    "🧑‍⚖️" to "judge court law person",
    "👩‍🌾" to "woman farmer farm",
    "👨‍🌾" to "man farmer farm",
    "🧑‍🌾" to "farmer farm person",
    "👩‍🍳" to "woman cook chef kitchen",
    "👨‍🍳" to "man cook chef kitchen",
    "🧑‍🍳" to "cook chef kitchen person",
    "👩‍🔧" to "woman mechanic wrench fix",
    "👨‍🔧" to "man mechanic wrench fix",
    "🧑‍🔧" to "mechanic wrench fix person",
    "👩‍🏭" to "woman factory worker industrial",
    "👨‍🏭" to "man factory worker industrial",
    "🧑‍🏭" to "factory worker industrial person",
    "👩‍💼" to "woman office worker business briefcase",
    "👨‍💼" to "man office worker business briefcase",
    "🧑‍💼" to "office worker business briefcase person",
    "👩‍🔬" to "woman scientist lab science",
    "👨‍🔬" to "man scientist lab science",
    "🧑‍🔬" to "scientist lab science person",
    "👩‍💻" to "woman technologist coder computer developer",
    "👨‍💻" to "man technologist coder computer developer",
    "🧑‍💻" to "technologist coder computer developer person",
    "👩‍🎤" to "woman singer music mic",
    "👨‍🎤" to "man singer music mic",
    "🧑‍🎤" to "singer music mic person",
    "👩‍🎨" to "woman artist paint art",
    "👨‍🎨" to "man artist paint art",
    "🧑‍🎨" to "artist paint art person",
    "👩‍✈️" to "woman pilot plane fly",
    "👨‍✈️" to "man pilot plane fly",
    "🧑‍✈️" to "pilot plane fly person",
    "👩‍🚀" to "woman astronaut space rocket",
    "👨‍🚀" to "man astronaut space rocket",
    "🧑‍🚀" to "astronaut space rocket person",
    "👩‍🚒" to "woman firefighter fire truck",
    "👨‍🚒" to "man firefighter fire truck",
    "🧑‍🚒" to "firefighter fire truck person",
    // Hands
    "👍" to "thumbs up like good yes approve",
    "👎" to "thumbs down dislike no bad",
    "👌" to "ok perfect good",
    "✌️" to "peace victory v",
    "🤞" to "fingers crossed luck hope",
    "🤟" to "rock love you horns",
    "🤙" to "call me hang loose shaka",
    "👏" to "clap applause bravo",
    "🙌" to "celebrate praise hooray hands up",
    "🙏" to "pray please thanks",
    "💪" to "strong muscle flex power",
    "👋" to "wave hello hi bye",
    "🤝" to "handshake deal agree",
    "👊" to "fist bump punch",
    "✊" to "fist power solidarity",
    "👈" to "point left",
    "👉" to "point right",
    "👆" to "point up",
    "👇" to "point down",
    "☝️" to "point up one finger",
    "🫰" to "hand fingers crossed money",
    "🫵" to "hand pointing you finger",
    "🫶" to "heart hands love",
    "🤲" to "palms up hands together pray",
    "👐" to "open hands hug",
    "🫳" to "palm down hand",
    "🫴" to "palm up hand",
    // Hearts
    "❤️" to "red heart love",
    "🧡" to "orange heart love",
    "💛" to "yellow heart love",
    "💚" to "green heart love",
    "💙" to "blue heart love",
    "💜" to "purple heart love",
    "🖤" to "black heart love",
    "🤍" to "white heart love",
    "🤎" to "brown heart love",
    "💔" to "broken heart sad breakup",
    "💕" to "two hearts love",
    "💖" to "sparkling heart love",
    "💗" to "growing heart love",
    "💓" to "beating heart love",
    "💞" to "revolving hearts love",
    "💘" to "arrow heart love cupid",
    "💝" to "gift heart love",
    "💟" to "heart decoration",
    "❣️" to "heart exclamation love",
    "🫀" to "heart anatomical organ",
    "🩷" to "pink heart love",
    "🩵" to "light blue heart love",
    "🩶" to "grey gray heart love",
    // Animals
    "🐶" to "dog puppy",
    "🐱" to "cat kitten",
    "🐭" to "mouse",
    "🐹" to "hamster",
    "🐰" to "bunny rabbit",
    "🦊" to "fox",
    "🐻" to "bear",
    "🐼" to "panda",
    "🐨" to "koala",
    "🐯" to "tiger",
    "🦁" to "lion",
    "🐮" to "cow",
    "🐷" to "pig",
    "🐸" to "frog",
    "🐵" to "monkey",
    "🙈" to "see no evil monkey",
    "🙉" to "hear no evil monkey",
    "🙊" to "speak no evil monkey",
    "🐔" to "chicken",
    "🐧" to "penguin",
    "🐦" to "bird",
    "🦄" to "unicorn",
    "🐝" to "bee",
    "🦋" to "butterfly",
    "🐢" to "turtle",
    "🐍" to "snake",
    "🐳" to "whale",
    "🐬" to "dolphin",
    "🦒" to "giraffe",
    "🦘" to "kangaroo",
    "🦥" to "sloth slow",
    "🦦" to "otter",
    "🦔" to "hedgehog",
    "🦇" to "bat halloween vampire",
    "🦉" to "owl bird wise",
    "🦅" to "eagle bird",
    "🦆" to "duck bird",
    "🦢" to "swan bird",
    "🦩" to "flamingo bird pink",
    "🐙" to "octopus sea",
    "🦀" to "crab sea",
    "🦞" to "lobster sea food",
    "🐠" to "tropical fish sea",
    "🦖" to "t rex dinosaur",
    // Food
    "🍎" to "apple fruit",
    "🍐" to "pear fruit",
    "🍊" to "orange fruit",
    "🍋" to "lemon fruit",
    "🍌" to "banana fruit",
    "🍉" to "watermelon fruit",
    "🍇" to "grapes fruit",
    "🍓" to "strawberry fruit",
    "🫐" to "blueberries fruit",
    "🍒" to "cherries fruit",
    "🍑" to "peach fruit",
    "🥭" to "mango fruit",
    "🍍" to "pineapple fruit",
    "🥥" to "coconut fruit",
    "🥝" to "kiwi fruit",
    "🍅" to "tomato",
    "🍆" to "eggplant",
    "🥑" to "avocado",
    "🥦" to "broccoli",
    "🥕" to "carrot",
    "🌽" to "corn",
    "🌶️" to "pepper spicy hot",
    "🍕" to "pizza",
    "🍔" to "burger hamburger",
    "🍟" to "fries french fries",
    "🌭" to "hot dog",
    "🍿" to "popcorn",
    "🍩" to "donut doughnut",
    "🍪" to "cookie",
    "🎂" to "cake birthday",
    "🍰" to "cake slice dessert",
    "🧁" to "cupcake",
    "🍫" to "chocolate",
    "🍬" to "candy",
    "🍭" to "lollipop candy",
    "🍺" to "beer",
    "🍷" to "wine",
    "🥂" to "cheers champagne toast",
    "🍾" to "champagne bottle celebrate",
    "☕" to "coffee",
    "🧋" to "bubble tea boba",
    "🥤" to "drink soda cup",
    "🥞" to "pancakes breakfast",
    "🧇" to "waffle breakfast",
    "🥓" to "bacon breakfast meat",
    "🍗" to "chicken leg meat food",
    "🌮" to "taco mexican food",
    "🌯" to "burrito wrap mexican food",
    "🥗" to "salad green healthy food",
    "🍝" to "spaghetti pasta italian food",
    "🍜" to "noodles ramen soup food",
    "🍣" to "sushi japanese food",
    "🍤" to "shrimp tempura food",
    "🥟" to "dumpling food",
    "🍦" to "ice cream soft serve dessert",
    "🧃" to "juice box drink",
    "🥛" to "milk glass drink",
    "🫖" to "teapot tea",
    // Activities
    "⚽" to "soccer football",
    "🏀" to "basketball",
    "🏈" to "american football",
    "⚾" to "baseball",
    "🎾" to "tennis",
    "🏐" to "volleyball",
    "🏉" to "rugby",
    "🎱" to "pool billiards 8 ball",
    "🏓" to "ping pong table tennis",
    "🏸" to "badminton",
    "🏆" to "trophy win award",
    "🎮" to "game video game controller",
    "🎲" to "dice game",
    "🧩" to "puzzle",
    "🎯" to "target dart bullseye",
    "🎳" to "bowling",
    "🎸" to "guitar music",
    "🎤" to "mic microphone karaoke sing",
    "🎧" to "headphones music",
    "🎬" to "movie film clapper",
    "🎨" to "art paint palette",
    "🎭" to "theater drama masks",
    "🎪" to "circus tent",
    // Objects
    "🎢" to "roller coaster",
    "🎁" to "gift present",
    "🎈" to "balloon",
    "🎉" to "party popper celebrate",
    "🎊" to "confetti celebrate",
    "✨" to "sparkles magic stars",
    "💡" to "light bulb idea",
    "📱" to "phone mobile iphone",
    "💻" to "laptop computer",
    "⌚" to "watch",
    "📷" to "camera photo",
    "🔑" to "key",
    "🔒" to "lock locked",
    "✂️" to "scissors cut",
    "📌" to "pin pushpin",
    "📍" to "location pin map",
    "✏️" to "pencil write",
    "📚" to "books read",
    "💰" to "money bag dollar rich",
    "💎" to "diamond gem",
    "💍" to "ring engagement wedding",
    "👑" to "crown royal king queen",
    "🎩" to "top hat magic",
    "👓" to "glasses",
    "🕶️" to "sunglasses cool",
    "🧢" to "cap hat",
    "👕" to "shirt tshirt",
    "👗" to "dress",
    "👠" to "heel shoe",
    "👟" to "sneaker shoe",
    "🧸" to "teddy bear toy",
    "💌" to "love letter mail",
    "📧" to "email mail",
    "🎟️" to "ticket admission",
    "🎫" to "ticket",
    "🪩" to "disco ball mirror party",
    "🎻" to "violin music",
    "🥁" to "drum music",
    "🎺" to "trumpet music horn",
    "🎷" to "saxophone music jazz",
    "🎹" to "piano music keyboard",
    "📸" to "camera flash photo",
    "📹" to "video camera film",
    "📺" to "tv television",
    "📻" to "radio",
    "⏰" to "alarm clock morning",
    "⌛" to "hourglass time sand",
    // Nature
    "☀️" to "sun sunny",
    "🌤️" to "sun cloud partly cloudy",
    "⛅" to "cloud sun",
    "🌧️" to "rain cloud",
    "⛈️" to "thunder storm rain",
    "❄️" to "snow snowflake winter",
    "☃️" to "snowman winter",
    "⛄" to "snowman winter",
    "🌈" to "rainbow",
    "🔥" to "fire flame hot lit",
    "💧" to "water drop",
    "🌊" to "wave ocean sea",
    "🌍" to "earth world globe",
    "🌙" to "moon night crescent",
    "⭐" to "star",
    "🌟" to "star glowing",
    "🌸" to "cherry blossom flower",
    "🌹" to "rose flower",
    "🌺" to "hibiscus flower",
    "🌻" to "sunflower flower",
    "🌼" to "flower",
    "🌷" to "tulip flower",
    "🌱" to "seedling plant sprout",
    "🌲" to "tree pine evergreen",
    "🌵" to "cactus",
    "🍀" to "clover lucky four leaf",
    "🌋" to "volcano eruption lava",
    "🌌" to "milky way galaxy stars night",
    "🌠" to "shooting star wish",
    "🌡️" to "thermometer temperature hot cold",
    "🌬️" to "wind blow face",
    "🌫️" to "fog mist",
    "🌨️" to "snow cloud winter",
    "🌩️" to "lightning cloud storm",
    "🌦️" to "sun rain cloud",
    "🪐" to "planet saturn ring space",
    "🌕" to "full moon night",
    "🌝" to "full moon face night",
    // Symbols
    "✅" to "check yes correct",
    "❌" to "cross no wrong x",
    "❓" to "question what",
    "❗" to "exclamation important",
    "💯" to "100 hundred percent perfect",
    "🔔" to "bell notification",
    "🔕" to "bell mute silent notification off",
    "💬" to "speech bubble chat comment",
    "💭" to "thought bubble think",
    "💤" to "sleep zzz",
    "🛑" to "stop sign",
    "⛔" to "no entry prohibited",
    "⚠️" to "warning caution alert",
    "🚫" to "prohibited no banned",
    "➕" to "plus add math",
    "➖" to "minus subtract math",
    "✖️" to "multiply x math",
    "♾️" to "infinity forever",
    "©️" to "copyright",
    "®️" to "registered",
    "™️" to "trademark tm",
    "🔱" to "trident",
    "⚜️" to "fleur de lis",
    "♻️" to "recycle green",
    "✳️" to "asterisk star",
    "❇️" to "sparkle star",
    // Flags
    "🇺🇸" to "flag usa america united states",
    "🇬🇧" to "flag uk britain england united kingdom",
    "🇨🇦" to "flag canada",
    "🇫🇷" to "flag france french",
    "🇩🇪" to "flag germany german",
    "🇪🇸" to "flag spain spanish",
    "🇮🇹" to "flag italy italian",
    "🇲🇽" to "flag mexico mexican",
    "🇧🇷" to "flag brazil brazilian",
    "🇯🇵" to "flag japan japanese",
    "🇰🇷" to "flag korea korean south",
    "🇨🇳" to "flag china chinese",
    "🇮🇳" to "flag india indian",
    "🇦🇺" to "flag australia australian",
    "🇳🇱" to "flag netherlands dutch holland",
    "🇸🇪" to "flag sweden swedish",
    "🇳🇴" to "flag norway norwegian",
    "🇩🇰" to "flag denmark danish",
    "🇫🇮" to "flag finland finnish",
    "🇨🇭" to "flag switzerland swiss",
    "🇦🇹" to "flag austria austrian",
    "🇧🇪" to "flag belgium belgian",
    "🇮🇪" to "flag ireland irish",
    "🇵🇹" to "flag portugal portuguese",
    "🇬🇷" to "flag greece greek",
    "🇵🇱" to "flag poland polish",
    "🇺🇦" to "flag ukraine ukrainian",
    "🇿🇦" to "flag south africa african",
    "🇳🇿" to "flag new zealand",
    "🇦🇷" to "flag argentina argentinian",
    "🏳️‍🌈" to "flag rainbow pride lgbt",
    "🏴‍☠️" to "flag pirate skull",
    // Audit additions 2026-12-28 — basic emojis found missing.
    "🙂" to "slight smile happy",
    "😳" to "flushed embarrassed shy blush",
    "🥺" to "pleading puppy eyes begging",
    "😱" to "scream fear scared shocked",
    "😲" to "astonished surprised shock wow",
    "🤩" to "star struck excited wow",
    "😐" to "neutral blank meh",
    "🙁" to "slight frown sad",
    "😔" to "pensive sad disappointed",
    "🤭" to "hand over mouth giggle oops",
    "🥲" to "smiling tear happy sad relief",
    "🤤" to "drooling hungry yum",
    "🤷" to "shrug whatever dunno",
    "🤦" to "facepalm frustrated duh",
    "🙋" to "raising hand question volunteer",
    "💁" to "tipping hand sassy info",
    "🙅" to "no gesture forbidden stop",
    "🙆" to "ok gesture okay yes",
    "✋" to "raised hand stop high five",
    "🤌" to "pinched fingers italian chef kiss",
    "💋" to "kiss mark lips",
    "🐾" to "paw prints pet",
    "🐺" to "wolf",
    "🦈" to "shark",
    "🐘" to "elephant",
    "🍞" to "bread loaf toast",
    "🧀" to "cheese",
    "🍳" to "cooking egg fried breakfast",
    "🍻" to "beers cheers drinks",
    "🍸" to "cocktail martini drink",
    "🍯" to "honey pot sweet",
    "🎵" to "musical note music song",
    "🎶" to "musical notes music song",
    "🥊" to "boxing glove fight",
    "⛳" to "golf flag hole",
    "🚗" to "car automobile drive",
    "✈️" to "airplane plane flight travel",
    "🚀" to "rocket space launch",
    "🏠" to "house home",
    "📞" to "telephone phone call",
    "📦" to "package box parcel delivery",
    "📝" to "memo note write pencil",
    "🔍" to "magnifying glass search zoom",
    "🎆" to "fireworks celebration",
    "🎇" to "sparkler fireworks",
    "🌴" to "palm tree beach tropical",
    "🌳" to "tree nature park",
    "🍁" to "maple leaf autumn fall",
    "💐" to "bouquet flowers",
    "➡️" to "right arrow next",
    "⬅️" to "left arrow back",
    "⬆️" to "up arrow",
    "⬇️" to "down arrow",
    "🔴" to "red circle",
    "🔵" to "blue circle",
    // Second expansion 2026-12-28 — remaining common emojis (Kristin: "more added").
    "😗" to "kissing kiss",
    "😙" to "kissing smiling eyes kiss",
    "😚" to "kissing closed eyes kiss",
    "☺️" to "smiling blush happy",
    "🤑" to "money mouth rich dollar",
    "🤐" to "zipper mouth secret quiet",
    "😑" to "expressionless blank meh",
    "😶" to "no mouth silent speechless",
    "🫥" to "dotted line invisible hidden",
    "🤥" to "lying pinocchio nose",
    "😵" to "dizzy dead x eyes",
    "😵‍💫" to "dizzy spiral confused",
    "🤓" to "nerd glasses geek",
    "🧐" to "monocle curious inspect",
    "😕" to "confused worried",
    "😟" to "worried anxious",
    "☹️" to "frowning sad",
    "😯" to "hushed surprised wow",
    "😦" to "frowning open mouth shocked",
    "😧" to "anguished worried",
    "😨" to "fearful scared anxious",
    "😰" to "anxious sweat nervous",
    "😥" to "sad relieved disappointed",
    "😖" to "confounded frustrated",
    "😣" to "persevering struggling",
    "😞" to "disappointed sad",
    "😓" to "downcast sweat sad",
    "😩" to "weary tired frustrated",
    "😫" to "tired exhausted frustrated",
    "😤" to "triumph huff proud angry",
    "😠" to "angry mad",
    "🤬" to "swearing cursing angry symbols",
    "🤒" to "sick thermometer fever ill",
    "🤕" to "hurt injured bandage",
    "🫨" to "shaking face trembling",
    "🫤" to "diagonal mouth unsure skeptical",
    "👿" to "devil angry imp horns",
    "☠️" to "skull crossbones death danger",
    "💩" to "poop pile dung",
    "🤡" to "clown circus",
    "👾" to "alien monster space invader game",
    "😺" to "cat smile happy",
    "😸" to "cat grin smile",
    "😹" to "cat laugh tears joy",
    "😻" to "cat heart eyes love",
    "😼" to "cat smirk wry",
    "😽" to "cat kiss",
    "🙀" to "cat scream scared surprised",
    "😿" to "cat cry sad tear",
    "😾" to "cat angry pouting",
    "👀" to "eyes looking watch see",
    "👁️" to "eye see watch",
    "🧠" to "brain smart think",
    "🦷" to "tooth teeth dentist",
    "👅" to "tongue taste lick",
    "👄" to "mouth lips kiss",
    "🧒" to "child kid",
    "🧑‍🦰" to "red hair person ginger",
    "🧑‍🦱" to "curly hair person",
    "🧑‍🦳" to "white hair person gray",
    "🧑‍🦲" to "bald person",
    "🥷" to "ninja stealth",
    "🤴" to "prince crown royal",
    "👸" to "princess crown royal",
    "🧕" to "headscarf hijab woman",
    "🤰" to "pregnant woman expecting",
    "🤱" to "breastfeeding nursing baby",
    "🙍" to "frowning person sad",
    "🙎" to "pouting person angry",
    "🧏" to "deaf person ear",
    "🙇" to "bowing person sorry respect",
    "🏂" to "snowboarding snowboard winter",
    "🏇" to "horse racing jockey",
    "🚵" to "mountain biking cycling",
    "👯" to "bunny ears dancers party",
    "🛀" to "bath bathtub shower",
    "🛌" to "bed sleep person in bed",
    "👂" to "ear hear listen",
    "👃" to "nose smell",
    "👨‍👩‍👦‍👦" to "family man woman boy boy",
    "👨‍👩‍👧‍👧" to "family man woman girl girl",
    "👨‍👦‍👦" to "family man boy boy dad sons",
    "👨‍👧‍👧" to "family man girl girl dad daughters",
    "👩‍👦‍👦" to "family woman boy boy mom sons",
    "👩‍👧‍👧" to "family woman girl girl mom daughters",
    "🖐️" to "hand fingers splayed stop five",
    "🤚" to "raised back hand stop",
    "🖖" to "vulcan salute spock",
    "🤘" to "metal horns rock sign",
    "🤏" to "pinching hand small tiny",
    "🖕" to "middle finger",
    "✍️" to "writing hand pen write",
    "💅" to "nail polish manicure",
    "🤳" to "selfie phone camera",
    "🫸" to "pushing hand right stop",
    "🫷" to "pushing hand left stop",
    "❤️‍🔥" to "heart fire burning love",
    "❤️‍🩹" to "mending heart healing recovery",
    "♥️" to "heart suit love",
    "🐕" to "dog puppy",
    "🐈" to "cat kitten",
    "🐴" to "horse face",
    "🐎" to "horse racehorse",
    "🦌" to "deer stag",
    "🐖" to "pig sow",
    "🐑" to "sheep ewe lamb",
    "🐐" to "goat",
    "🐪" to "camel desert",
    "🦙" to "llama alpaca",
    "🦛" to "hippopotamus hippo",
    "🦏" to "rhinoceros rhino",
    "🐇" to "rabbit bunny",
    "🦝" to "raccoon",
    "🐓" to "rooster chicken",
    "🦃" to "turkey thanksgiving",
    "🕊️" to "dove peace bird",
    "🦜" to "parrot bird",
    "🐊" to "crocodile alligator",
    "🐋" to "whale",
    "🐟" to "fish",
    "🐡" to "blowfish pufferfish",
    "🦐" to "shrimp prawn",
    "🦑" to "squid",
    "🐌" to "snail slow",
    "🐜" to "ant insect",
    "🐞" to "ladybug ladybird beetle",
    "🕷️" to "spider",
    "🦂" to "scorpion",
    "🦎" to "lizard gecko",
    "🐉" to "dragon",
    "🦕" to "sauropod dinosaur long neck",
    "🐛" to "bug caterpillar insect",
    "🐚" to "shell seashell beach",
    "🍏" to "green apple fruit",
    "🍈" to "melon cantaloupe fruit",
    "🥒" to "cucumber pickle",
    "🍄" to "mushroom",
    "🥜" to "peanuts nuts",
    "🥔" to "potato",
    "🧄" to "garlic",
    "🧅" to "onion",
    "🥐" to "croissant pastry",
    "🥖" to "baguette bread french",
    "🥨" to "pretzel",
    "🥯" to "bagel",
    "🥚" to "egg",
    "🍖" to "meat bone barbecue",
    "🥩" to "steak meat beef",
    "🥪" to "sandwich",
    "🥣" to "bowl spoon cereal soup",
    "🍱" to "bento box lunch",
    "🍚" to "rice bowl cooked",
    "🍛" to "curry rice",
    "🍨" to "ice cream sundae",
    "🍮" to "custard pudding flan",
    "🍼" to "baby bottle milk",
    "🍵" to "tea cup green matcha",
    "🍹" to "tropical drink cocktail",
    "🥃" to "whisky tumbler glass drink",
    "🧊" to "ice cube cold",
    "🥢" to "chopsticks",
    "🍽️" to "plate fork knife dinner",
    "🥄" to "spoon",
    "🔪" to "knife kitchen cut",
    "🍴" to "fork knife cutlery",
    "🥇" to "gold medal first winner",
    "🥈" to "silver medal second",
    "🥉" to "bronze medal third",
    "🏅" to "medal award sports",
    "🥎" to "softball ball",
    "🥏" to "frisbee flying disc",
    "🏒" to "ice hockey stick puck",
    "🏏" to "cricket bat ball",
    "🎣" to "fishing pole fish",
    "🎿" to "skis skiing snow",
    "🛷" to "sled sleigh snow",
    "♟️" to "chess pawn game",
    "🃏" to "joker card game",
    "🖼️" to "framed picture painting art",
    "🎼" to "musical score sheet music",
    "🚙" to "suv car vehicle",
    "🚌" to "bus",
    "🚓" to "police car cop",
    "🚑" to "ambulance emergency",
    "🚒" to "fire truck engine",
    "🚚" to "truck delivery",
    "🚲" to "bicycle bike cycling",
    "🛵" to "motor scooter vespa",
    "🏍️" to "motorcycle motorbike",
    "🚨" to "siren alarm police emergency",
    "🚦" to "traffic light signal",
    "⚓" to "anchor ship boat",
    "⛵" to "sailboat boat sailing",
    "🚢" to "ship boat cruise",
    "🚁" to "helicopter",
    "🚆" to "train railway",
    "🗺️" to "map world travel",
    "🧭" to "compass direction navigate",
    "🏖️" to "beach umbrella vacation",
    "🏝️" to "desert island beach",
    "🏔️" to "mountain snow peak",
    "🏕️" to "camping tent outdoors",
    "🏡" to "house garden home",
    "🏢" to "office building work",
    "🏥" to "hospital medical",
    "🏫" to "school building",
    "🏨" to "hotel building",
    "🏰" to "castle",
    "🗽" to "statue liberty new york",
    "🎡" to "ferris wheel carnival",
    "🎠" to "carousel merry go round",
    "📲" to "mobile phone arrow call",
    "☎️" to "telephone phone call",
    "🔋" to "battery charge",
    "🔌" to "electric plug power",
    "🔦" to "flashlight torch",
    "🕯️" to "candle light",
    "💸" to "money wings flying cash",
    "💵" to "dollar banknote money cash",
    "🪙" to "coin money",
    "💳" to "credit card payment",
    "🔧" to "wrench tool fix",
    "🔨" to "hammer tool build",
    "🛠️" to "hammer wrench tools",
    "🔫" to "water pistol gun",
    "💣" to "bomb boom explosion",
    "🧨" to "firecracker dynamite explosion",
    "🔮" to "crystal ball fortune magic",
    "🧿" to "evil eye nazar amulet",
    "🔭" to "telescope astronomy stars",
    "🔬" to "microscope science lab",
    "💊" to "pill medicine drug",
    "💉" to "syringe shot vaccine needle",
    "🧹" to "broom sweep clean",
    "🧻" to "toilet paper roll",
    "🚽" to "toilet bathroom",
    "🚿" to "shower bathroom",
    "🛁" to "bathtub bath",
    "🧼" to "soap bar clean wash",
    "🛒" to "shopping cart trolley",
    "🚪" to "door",
    "🛏️" to "bed sleep bedroom",
    "🪑" to "chair seat",
    "🧳" to "luggage suitcase travel",
    "🎒" to "backpack school bag",
    "👜" to "handbag purse bag",
    "💼" to "briefcase work business",
    "👢" to "boot shoe",
    "👒" to "hat sun womans",
    "🎓" to "graduation cap school college",
    "🧣" to "scarf winter",
    "🧤" to "gloves winter hands",
    "🧥" to "coat jacket winter",
    "👔" to "necktie tie shirt work",
    "👖" to "jeans pants trousers",
    "👙" to "bikini swimsuit beach",
    "💄" to "lipstick makeup",
    "☂️" to "umbrella rain",
    "🌎" to "earth americas globe world",
    "🌏" to "earth asia globe world",
    "🌐" to "globe meridians internet world",
    "🌅" to "sunrise sun morning",
    "🌄" to "sunrise mountains morning",
    "🌇" to "sunset city evening",
    "🌆" to "city dusk evening skyline",
    "🌃" to "night stars city",
    "🌉" to "bridge night",
    "♨️" to "hot springs onsen steam",
    "☁️" to "cloud weather",
    "💨" to "wind dash gust air",
    "🌪️" to "tornado storm twister",
    "💦" to "sweat droplets water splash",
    "☔" to "umbrella rain drops",
    "⚡" to "lightning bolt zap electric",
    "🌞" to "sun face sunshine",
    "🌛" to "moon face first quarter",
    "🌜" to "moon face last quarter",
    "🌚" to "new moon face dark",
    "💫" to "dizzy star sparkle",
    "☄️" to "comet space",
    "💥" to "collision boom explosion crash",
    "💮" to "white flower",
    "🥀" to "wilted flower rose dead",
    "🪴" to "potted plant houseplant",
    "🌾" to "sheaf rice wheat grain",
    "🌿" to "herb leaf plant",
    "☘️" to "shamrock clover irish",
    "🍂" to "fallen leaf autumn fall",
    "🍃" to "leaf flutter wind green",
    "🌰" to "chestnut nut",
    "▶️" to "play button triangle",
    "⏸️" to "pause button",
    "⏹️" to "stop button square",
    "⏭️" to "next track skip forward",
    "⏮️" to "previous track skip back",
    "⏩" to "fast forward",
    "⏪" to "rewind fast reverse",
    "🔀" to "shuffle tracks random",
    "🔁" to "repeat loop",
    "◀️" to "reverse play back triangle",
    "↗️" to "up right arrow northeast",
    "↘️" to "down right arrow southeast",
    "↙️" to "down left arrow southwest",
    "↖️" to "up left arrow northwest",
    "↔️" to "left right arrow horizontal",
    "↕️" to "up down arrow vertical",
    "🔄" to "refresh reload cycle arrows",
    "☮️" to "peace symbol",
    "✝️" to "cross christian",
    "☪️" to "crescent star islam muslim",
    "✡️" to "star david jewish",
    "☯️" to "yin yang balance",
    "♀️" to "female sign woman",
    "♂️" to "male sign man",
    "➗" to "divide division math",
    "‼️" to "double exclamation",
    "⁉️" to "exclamation question mark",
    "❔" to "grey question mark",
    "❕" to "grey exclamation mark",
    "☑️" to "ballot box check done",
    "✔️" to "check mark tick done",
    "❎" to "cross mark button no",
    "⭕" to "hollow red circle ring",
    "🟠" to "orange circle",
    "🟡" to "yellow circle",
    "🟢" to "green circle",
    "🟣" to "purple circle",
    "🟤" to "brown circle",
    "⚫" to "black circle",
    "⚪" to "white circle",
    "🇷🇺" to "flag russia russian",
    "🇮🇩" to "flag indonesia indonesian",
    "🇵🇰" to "flag pakistan pakistani",
    "🇳🇬" to "flag nigeria nigerian",
    "🇧🇩" to "flag bangladesh",
    "🇵🇭" to "flag philippines filipino",
    "🇻🇳" to "flag vietnam vietnamese",
    "🇹🇷" to "flag turkey turkiye turkish",
    "🇪🇬" to "flag egypt egyptian",
    "🇮🇷" to "flag iran iranian",
)

/**
 * Whether [emoji] matches [query]: every word of the query must appear as
 * a substring of the emoji's keywords. The caller shows the sectioned grid
 * while the query is blank; this only runs on a non-blank query.
 */
fun emojiMatchesQuery(emoji: String, query: String): Boolean {
    val keywords = EMOJI_KEYWORDS[emoji] ?: return false
    return query.trim().lowercase(java.util.Locale.ROOT).split(" ")
        .filter { it.isNotEmpty() }
        .all { word -> word in keywords }
}

/** Variation selector stripped from Twemoji filenames (see above). */
private const val VARIATION_SELECTOR_16 = 0xFE0F

/**
 * Twemoji asset filename for [unicode], e.g. "1f602" for 😂, "2764" for ❤️.
 * Round 14 — U+FE0F is stripped ONLY for a single-codepoint emoji; a
 * multi-codepoint sequence keeps it (the fork's files do: man health
 * worker is `1f468-200d-2695-fe0f.svg`, rainbow flag is
 * `1f3f3-fe0f-200d-1f308.svg`). Stripping it for sequences was the round-14
 * expansion's first bug: every FE0F-bearing ZWJ file 404'd.
 */
fun twemojiFileName(unicode: String): String {
    val codePoints = ArrayList<Int>()
    var index = 0
    while (index < unicode.length) {
        val codePoint = unicode.codePointAt(index)
        codePoints.add(codePoint)
        index += Character.charCount(codePoint)
    }
    val single = codePoints.count { it != VARIATION_SELECTOR_16 } == 1
    return codePoints
        .filter { !single || it != VARIATION_SELECTOR_16 }
        .joinToString("-") { it.toString(16) }
}

/** `file:///android_asset/` URI of the bundled SVG for [unicode]. */
fun twemojiSvgAssetUri(unicode: String): String =
    "file:///android_asset/twemoji/svg/${twemojiFileName(unicode)}.svg"

/** `file:///android_asset/` URI of the bundled 72x72 PNG for [unicode]. */
fun twemojiPngAssetUri(unicode: String): String =
    "file:///android_asset/twemoji/png/${twemojiFileName(unicode)}.png"

/**
 * Local file URI for a sticker's Twemoji graphic: the bundled 72x72 PNG
 * under `assets/twemoji/png/`.
 *
 * This identifies the bundled asset (Coil renders it). It is NOT directly
 * readable by the MMS send path, which reads attachments through
 * `ContentResolver.openInputStream` — an asset is not a file, so that call
 * cannot open a `file:///android_asset/` URI. To send a sticker, call
 * [stickerSendUri], which copies the PNG to a real file and returns a
 * FileProvider `content://` URI the send path accepts.
 */
fun stickerAssetUri(unicode: String): String = twemojiPngAssetUri(unicode)

/**
 * Renders the sticker's bundled SVG to a 512px PNG in the outgoing-MMS
 * cache (`cacheDir/mms_outgoing/`, covered by the FileProvider paths) and
 * returns a `content://` URI the MMS send path can read via
 * `ContentResolver.openInputStream`.
 *
 * Round 16 — the bundled PNGs are only 72x72, and the thread bubble shows
 * them at 240dp, so sent stickers looked grainy and stretched. Rendering
 * the vector at 512px (about 2x the bubble size) keeps them crisp. The
 * renderer is AndroidSVG, already a dependency through `coil-svg` (and
 * already ProGuard-kept). When the SVG render fails for any reason, the
 * old 72px PNG copy is the fallback — a grainy sticker still beats no
 * sticker. Returns `null` on IO failure or when the emoji has no bundled
 * asset (only [STICKER_EMOJIS] do). The file is reused across sends, so
 * no duplicates pile up in the cache; the `-512` suffix in the name keeps
 * a stale 72px file from an older build from being reused.
 */
suspend fun stickerSendUri(context: Context, unicode: String): Uri? =
    withContext(Dispatchers.IO) {
        runCatching {
            val name = twemojiFileName(unicode)
            val dir = File(context.cacheDir, "mms_outgoing").apply { mkdirs() }
            val target = File(dir, "sticker-$name-512.png")
            if (!target.exists()) {
                val rendered = renderStickerSvg(context, name, target)
                if (!rendered) {
                    context.assets.open("twemoji/png/$name.png").use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            runCatching {
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    target,
                )
            }.getOrElse { Uri.fromFile(target) }
        }.getOrNull()
    }

/**
 * Renders the bundled Twemoji SVG for [name] into [target] as a
 * [STICKER_SEND_PX] PNG. `false` on any failure — the caller falls back
 * to the bundled 72px PNG. Never throws.
 */
private fun renderStickerSvg(context: Context, name: String, target: File): Boolean =
    runCatching {
        val svg = context.assets.open("twemoji/svg/$name.svg").use { SVG.getFromInputStream(it) }
        svg.documentWidth = STICKER_SEND_PX.toFloat()
        svg.documentHeight = STICKER_SEND_PX.toFloat()
        val bitmap = Bitmap.createBitmap(STICKER_SEND_PX, STICKER_SEND_PX, Bitmap.Config.ARGB_8888)
        try {
            svg.renderToCanvas(Canvas(bitmap))
            val ok = target.outputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            }
            check(ok) { "PNG compress failed" }
        } finally {
            bitmap.recycle()
        }
        true
    }.onFailure {
        // Never leave a partial file behind: `stickerSendUri` reuses an
        // existing target, and a truncated PNG would be sent as-is.
        runCatching { target.delete() }
    }.getOrDefault(false)

/** Send-time sticker render size: ~2x the 240dp thread bubble, crisp on every density. */
private const val STICKER_SEND_PX = 512

/**
 * Local Coil loader with the GIF decoder, remembered for the lifetime of
 * the calling composable. A local loader leaves the app-wide Coil setup untouched, and
 * `RealImageLoader` appends the default fetchers/decoders on top of the
 * added factory. Used by the GIF search grid ([GifGrid]) so thumbnails
 * animate instead of showing a static first frame.
 */
@Composable
fun rememberGifImageLoader(): ImageLoader {
    val context = LocalContext.current
    return remember(context) {
        ImageLoader.Builder(context)
            .components { add(GifDecoder.Factory()) }
            .build()
    }
}
