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
import androidx.compose.ui.text.font.FontWeight
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Kristin 2026-12-24 — conversation rows matched by the list
 * search highlight the term like message hits do.
 */
class SearchHighlightTest {

    private val bold = SpanStyle(fontWeight = FontWeight.Bold)

    private fun AnnotatedString.passages() =
        spanStyles.map { text.substring(it.start, it.end) }

    @Test
    fun `a prefix query lights only the matched part of the word`() {
        val r = highlightedSearchText("Reply BLOCK to confirm this", "con", bold)

        assertThat(r.text).isEqualTo("Reply BLOCK to confirm this")
        assertThat(r.passages()).containsExactly("con")
    }

    @Test
    fun `every occurrence lights up, case-insensitively`() {
        val r = highlightedSearchText("Concern about the concern", "concer", bold)

        assertThat(r.passages()).containsExactly("Concer", "concer").inOrder()
    }

    @Test
    fun `accent-folded query lights the accented original`() {
        val r = highlightedSearchText("Maïté arrive", "maite", bold)

        assertThat(r.passages()).containsExactly("Maïté")
    }

    @Test
    fun `blank query and no match leave the text plain`() {
        assertThat(highlightedSearchText("confirm", "  ", bold).spanStyles).isEmpty()
        assertThat(highlightedSearchText("confirm", "xyz", bold).spanStyles).isEmpty()
        assertThat(highlightedSearchText("", "con", bold).text).isEmpty()
    }
}
