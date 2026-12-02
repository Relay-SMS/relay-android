/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Round 71 (item 15) — the "Chat colors and background" rename
 * and the new Background-section strings exist in ALL 5 locales
 * with the English label (no translations were invented). Scoped
 * to this round's keys so other rounds' in-flight strings cannot
 * fail it. The res directory is located by walking up from the
 * test working directory, so the test does not depend on which
 * directory the runner starts in.
 */
class AppearanceStringsTest {

    private companion object {
        val LOCALES = listOf("values", "values-de", "values-es", "values-fr", "values-it")

        // The expected values are the RAW strings.xml text: `\'`
        // is an XML escape aapt unescapes at runtime, so the file
        // holds a literal backslash here and the app shows `'`.
        val EXPECTED = mapOf(
            "appearance_dialog_title" to "Chat colors and background",
            "appearance_section_background" to "Background",
            "appearance_background_choose_image" to "Choose image",
            "appearance_background_clear" to "Remove background",
            "appearance_background_brightness" to "Background brightness",
            "appearance_background_save_failed" to "Couldn\\'t save that image",
            // Display-settings sync — the preview-lines row: the
            // title + the two options, English in every locale
            // like the round-71 keys above.
            "settings_preview_lines" to "Preview lines",
            "settings_preview_lines_1" to "1 line",
            "settings_preview_lines_2" to "2 lines",
        )
    }

    private fun stringsFile(locale: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "src/main/res/$locale/strings.xml")
            if (candidate.isFile) return candidate
            val appCandidate = File(dir, "app/src/main/res/$locale/strings.xml")
            if (appCandidate.isFile) return appCandidate
            // The local harness runs from its own tree with the
            // repo as a SIBLING (~/workspace/relay-test-build-rename
            // vs ~/workspace/relay-rename), so the walk-up above
            // never reaches the sources — check the sibling tree
            // too. Under Gradle the direct hit above wins first,
            // so this changes nothing there.
            val siblingCandidate = File(dir, "relay-rename/app/src/main/res/$locale/strings.xml")
            if (siblingCandidate.isFile) return siblingCandidate
            dir = dir.parentFile
        }
        throw AssertionError("strings.xml not found for $locale from ${System.getProperty("user.dir")}")
    }

    private fun strings(locale: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stringsFile(locale))
        val out = mutableMapOf<String, String>()
        val nodes = doc.getElementsByTagName("string")
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as Element
            out[element.getAttribute("name")] = element.textContent.trim()
        }
        return out
    }

    @Test
    fun `the renamed title and the background strings exist in every locale`() {
        for (locale in LOCALES) {
            val found = strings(locale)
            for ((key, value) in EXPECTED) {
                assertThat(found[key]).isEqualTo(value)
            }
        }
    }

    @Test
    fun `no locale still carries the old Chat colors title`() {
        for (locale in LOCALES) {
            val title = strings(locale)["appearance_dialog_title"]
            assertThat(title).isNotEqualTo("Chat colors")
        }
    }
}
