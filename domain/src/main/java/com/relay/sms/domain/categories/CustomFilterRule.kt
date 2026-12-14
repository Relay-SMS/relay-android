/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.categories

import java.text.Normalizer

/**
 * Relay Pro — one user filter rule: conversations matching the
 * condition are filed into the target category instead of wherever
 * the built-in classifier puts them.
 *
 * The condition is one of [MatchType.SENDER] (a sender name or
 * number fragment), [MatchType.KEYWORD] (a word or phrase in the
 * latest message), or [MatchType.CATEGORY] (the built-in category
 * the classifier assigned — [matchValue] is its
 * [MessageCategory.wireKey], so "everything Promotional goes to my
 * Deals category" is one rule). The target is exactly one of a
 * built-in category ([targetBuiltin]) or a custom category
 * ([targetCustomId]).
 *
 * Precedence, everywhere rules are applied: a conversation the user
 * assigned by hand is never re-filed by a rule; otherwise the first
 * matching enabled rule (creation order) wins over the classifier.
 * The built-in smart-filter tabs and the classifier itself stay
 * free — organizing categories and authoring rules is Pro
 * (Kristin 2026-12-14), and existing rules are kept but disabled
 * (delete-only) if Pro lapses.
 */
data class CustomFilterRule(
    val id: Long,
    val matchType: MatchType,
    val matchValue: String,
    val targetBuiltin: MessageCategory? = null,
    val targetCustomId: Long? = null,
    val enabled: Boolean = true,
    /** Optional user label (a desktop-authored rule may carry one). */
    val name: String? = null,
) {
    /** What a rule matches on. The wire strings are fixed; never rename them. */
    enum class MatchType(val wireValue: String) {
        SENDER("sender"),
        KEYWORD("keyword"),
        CATEGORY("category"),
        ;

        companion object {
            /** The type for a wire string, or null when unknown (dropped, never a crash). */
            fun fromWire(value: String?): MatchType? =
                entries.firstOrNull { it.wireValue == value }
        }
    }

    /**
     * Whether this rule fires for one conversation: [senderAddresses]
     * are its raw addresses, [senderName] its display name when it
     * has one, [latestBody] the latest message text (the list
     * preview, or the full body on the notification path), and
     * [classifierCategory] what the built-in classifier assigned.
     * Matching is case-insensitive; a sender value carrying digits
     * also matches on the digit sequence, so "555 0134" finds
     * "+1 (555) 013-4…" style numbers without exact formatting.
     */
    fun matches(
        senderAddresses: List<String>,
        senderName: String?,
        latestBody: String?,
        classifierCategory: MessageCategory,
    ): Boolean {
        if (!enabled) return false
        val needle = matchValue.trim()
        if (needle.isEmpty()) return false
        return when (matchType) {
            MatchType.SENDER -> senderMatches(needle, senderAddresses, senderName)
            MatchType.KEYWORD -> latestBody?.let { keywordMatches(needle, it) } == true
            MatchType.CATEGORY -> classifierCategory == MessageCategory.fromWireKey(needle)
        }
    }

    /**
     * Keyword matching, the desktop's semantics: accent-folded and
     * word-boundary-aware, so "invoice" matches "your invoice is
     * ready" and "facture" matches "Facturé" — but "cat" does not
     * match "concatenate". Folding strips diacritics and collapses
     * every non-alphanumeric run to one space; the needle must then
     * appear as whole words in the folded body.
     */
    private fun keywordMatches(needle: String, body: String): Boolean {
        val foldedNeedle = foldForKeyword(needle)
        if (foldedNeedle.isEmpty()) return false
        return " ${foldForKeyword(body)} ".contains(" $foldedNeedle ")
    }

    private fun senderMatches(
        needle: String,
        senderAddresses: List<String>,
        senderName: String?,
    ): Boolean {
        if (senderName?.contains(needle, ignoreCase = true) == true) return true
        if (senderAddresses.any { it.contains(needle, ignoreCase = true) }) return true
        val needleDigits = needle.filter { it.isDigit() }
        if (needleDigits.length < MIN_SENDER_DIGITS) return false
        return senderAddresses.any { address ->
            address.filter { it.isDigit() }.contains(needleDigits)
        }
    }

    companion object {
        /** A sender digit fragment shorter than this matches too much to be a rule. */
        const val MIN_SENDER_DIGITS: Int = 3

        /** The longest a rule name may be (wire validation cap). */
        const val MAX_NAME_CHARS: Int = 100

        /** The longest a match value may be (UI cap and wire validation share it). */
        const val MAX_MATCH_VALUE_CHARS: Int = 200

        /** The most rules one account may hold (wire validation cap). */
        const val MAX_RULES: Int = 100

        /** Accent-folded, lowercased, non-alphanumerics collapsed to spaces. */
        internal fun foldForKeyword(value: String): String =
            Normalizer.normalize(value, Normalizer.Form.NFD)
                .replace(DIACRITICS, "")
                .lowercase()
                .replace(NON_ALNUM, " ")
                .trim()

        private val DIACRITICS = Regex("\\p{M}+")
        private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")

        /**
         * The first rule in [rules] (creation order) matching one
         * conversation, or null. A rule targeting a custom category
         * that no longer exists ([knownCustomIds]) is skipped, so a
         * deleted category never swallows conversations.
         */
        fun firstMatch(
            rules: List<CustomFilterRule>,
            knownCustomIds: Set<Long>,
            senderAddresses: List<String>,
            senderName: String?,
            latestBody: String?,
            classifierCategory: MessageCategory,
        ): CustomFilterRule? = rules.firstOrNull { rule ->
            (rule.targetCustomId == null || rule.targetCustomId in knownCustomIds) &&
                (rule.targetBuiltin != null || rule.targetCustomId != null) &&
                rule.matches(senderAddresses, senderName, latestBody, classifierCategory)
        }
    }
}
