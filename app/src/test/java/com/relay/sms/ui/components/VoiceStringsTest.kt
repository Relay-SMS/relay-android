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
 * Round 71 (item 20) — the two Sending voice toggles and the
 * voice-oversize snackbar exist in ALL 5 locales with the English
 * label (no translations were invented). Scoped to this round's
 * keys so other rounds' in-flight strings cannot fail it. The res
 * directory is located by walking up from the test working
 * directory, so the test does not depend on which directory the
 * runner starts in.
 */
class VoiceStringsTest {

    private companion object {
        val LOCALES = listOf("values", "values-de", "values-es", "values-fr", "values-it")

        // The expected values are the RAW strings.xml text.
        val EXPECTED = mapOf(
            "settings_voice_compatible_title" to "Compatible voice format",
            "settings_voice_compatible_desc" to "Record voice messages in the older narrowband format (AMR-NB) for " +
                "maximum carrier compatibility. Off by default: recordings use the clearer wideband format (AMR-WB).",
            "settings_voice_limit_title" to "Limit voice message length",
            "settings_voice_limit_desc" to "Stop recordings automatically at 2 minutes (280 KB), the old limit. " +
                "Off by default: recordings run until you stop them. A message over the 280 KB MMS cap cannot be sent.",
            "snack_thread_voice_too_large" to "Voice message is too large to send (280 KB limit). " +
                "Record a shorter message.",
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
    fun `the voice toggles and the oversize snackbar exist in every locale`() {
        for (locale in LOCALES) {
            val found = strings(locale)
            for ((key, value) in EXPECTED) {
                assertThat(found[key]).isEqualTo(value)
            }
        }
    }
}
