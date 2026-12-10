/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.details

import com.google.common.truth.Truth.assertThat
import com.relay.sms.ui.screens.compose.ComposeViewModel
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.math.abs

/** Details action row — states, shared vCard, group preselection. */
class DetailsActionsTest {

    @Test fun `known contact with email shows Call Email Share Add`() {
        assertThat(
            detailsContactActions(
                isGroup = false,
                isNote = false,
                addressCount = 1,
                hasEmail = true,
            ),
        ).containsExactly(
            DetailsContactAction.Call,
            DetailsContactAction.Email,
            DetailsContactAction.Share,
            DetailsContactAction.Add,
        ).inOrder()
    }

    @Test fun `no email and unknown never show Email`() {
        assertThat(
            detailsContactActions(
                isGroup = false,
                isNote = false,
                addressCount = 1,
                hasEmail = false,
            ),
        ).containsExactly(
            DetailsContactAction.Call,
            DetailsContactAction.Share,
            DetailsContactAction.Add,
        ).inOrder()
    }

    @Test fun `encrypted group Add Leave, plain group Add Invite Leave`() {
        assertThat(
            detailsContactActions(true, false, 3, false, canLeaveGroup = true),
        ).containsExactly(DetailsContactAction.Add, DetailsContactAction.Leave).inOrder()
        assertThat(
            detailsContactActions(
                true,
                false,
                3,
                false,
                canInviteGroup = true,
                canLeaveGroup = true,
            ),
        ).containsExactly(
            DetailsContactAction.Add,
            DetailsContactAction.Invite,
            DetailsContactAction.Leave,
        ).inOrder()
    }

    @Test fun `group shows Add alone, note and empty show none`() {
        assertThat(
            detailsContactActions(
                isGroup = true,
                isNote = false,
                addressCount = 3,
                hasEmail = true,
            ),
        ).containsExactly(DetailsContactAction.Add)
        assertThat(
            detailsContactActions(
                isGroup = false,
                isNote = true,
                addressCount = 1,
                hasEmail = true,
            ),
        ).isEmpty()
        assertThat(
            detailsContactActions(
                isGroup = false,
                isNote = false,
                addressCount = 0,
                hasEmail = false,
            ),
        ).isEmpty()
    }

    @Test fun `vCard escapes values and carries number and emails`() {
        assertThat(
            buildContactVCard(
                displayName = "Marie; Curie, Dr.",
                number = "+15551234567",
                emails = listOf("marie@example.com", "marie@example.com"),
            ),
        ).isEqualTo(
            "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Marie\\; Curie\\, Dr.\r\n" +
                "TEL;TYPE=CELL:+15551234567\r\nEMAIL:marie@example.com\r\n" +
                "END:VCARD\r\n",
        )
        assertThat(contactShareFileName("Marie/Curie", "+15551234567"))
            .isEqualTo("MarieCurie.vcf")
    }

    @Test fun `Details Call stroke matches Email and Share at 24dp`() {
        // Effective stroke in the row's 24dp icon slot:
        // Call 1.19 in a 19 viewBox, Email 1.625 in 26, Share 1.5
        // in 24 — all 1.50dp. The thread header keeps the heavier
        // ic_call_outline (1.71).
        fun strokeWidth(name: String): Double {
            val text = drawableFile(name).readText()
            return Regex("""android:strokeWidth="([0-9.]+)"""")
                .find(text)!!.groupValues[1].toDouble()
        }
        assertThat(abs(strokeWidth("ic_call_outline_details.xml") * 24 / 19 - 1.5))
            .isLessThan(0.01)
        assertThat(abs(strokeWidth("ic_mail_outline.xml") * 24 / 26 - 1.5))
            .isLessThan(0.01)
        assertThat(strokeWidth("ic_share_contact_outline.xml")).isEqualTo(1.5)
        assertThat(strokeWidth("ic_call_outline.xml")).isEqualTo(1.71)
    }

    private fun drawableFile(name: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "src/main/res/drawable/$name"),
                File(dir, "app/src/main/res/drawable/$name"),
                File(dir, "relay-rename/app/src/main/res/drawable/$name"),
                File(dir, "workspace/relay-rename/app/src/main/res/drawable/$name"),
            )) {
                if (candidate.isFile) return candidate
            }
            dir = dir.parentFile
        }
        throw AssertionError("drawable $name not found from ${System.getProperty("user.dir")}")
    }

    @Test fun `group preselection dedupes and needs two members`() {
        assertThat(
            ComposeViewModel.initialRecipients(
                initialAddress = null,
                initialAddresses = "+15551234567\n+15551234567\n5557654321",
            ).map { it.raw },
        ).containsExactly("+15551234567", "5557654321").inOrder()
        assertThat(ComposeViewModel.canCreateGroup(1)).isFalse()
        assertThat(ComposeViewModel.canCreateGroup(2)).isTrue()
    }
}
