/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms. The
 * original work is copyright its respective holders and is licensed
 * under the Apache License 2.0. See LICENSE.
 */

package com.relay.sms.ui.components

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.relay.sms.core.ext.foldForSearch

/**
 * Kristin 2026-12-24 — the conversation rows above the Messages
 * section matched the list search (name / last-message preview)
 * with no highlight at all, while message hits below highlighted
 * theirs: some results showed the term, some did not. This marks
 * every occurrence of [query] in [text] with [style], matching the
 * same case/accent fold the list filter uses
 * ([foldForSearch]), so what matched is what lights up — searching
 * "con" lights the "con" of "confirm", searching "maite" lights
 * "Maïté".
 *
 * The fold can change length (accents drop), so the folded text is
 * built per original character with an index map back to the
 * original; spans always land on original indices.
 */
internal fun highlightedSearchText(
    text: String,
    query: String,
    style: SpanStyle,
): AnnotatedString {
    val needle = query.trim().foldForSearch()
    if (needle.isEmpty() || text.isEmpty()) return AnnotatedString(text)
    val folded = StringBuilder(text.length)
    // folded index -> original index, plus a sentinel for the end.
    val origin = ArrayList<Int>(text.length + 1)
    text.forEachIndexed { index, char ->
        val piece = char.toString().foldForSearch()
        repeat(piece.length) { origin.add(index) }
        folded.append(piece)
    }
    origin.add(text.length)
    val haystack = folded.toString()
    val ranges = ArrayList<IntRange>()
    var from = 0
    while (true) {
        val at = haystack.indexOf(needle, from)
        if (at < 0) break
        ranges.add(origin[at] until origin[at + needle.length])
        from = at + needle.length
    }
    if (ranges.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        var cursor = 0
        for (range in ranges) {
            append(text.substring(cursor, range.first))
            withStyle(style) { append(text.substring(range)) }
            cursor = range.last + 1
        }
        append(text.substring(cursor))
    }
}
