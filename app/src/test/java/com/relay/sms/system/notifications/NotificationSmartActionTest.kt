/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.notifications

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.smartactions.SmartAction
import com.relay.sms.domain.smartactions.SmartActionMatch
import com.relay.sms.domain.smartactions.TrackingCarrier
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Round 53 — the notification's single smart action
 * ([pickNotificationSmartAction]): the earliest of the first detector
 * match and the first phone number, by text position. Pure — the caller
 * supplies both candidates, so no `Context` or `Patterns` is needed
 * here.
 */
class NotificationSmartActionTest {

    private fun emailMatch(start: Int, end: Int) = SmartActionMatch(
        start..end,
        SmartAction.Email("bob@example.com"),
    )

    private fun trackingMatch(start: Int, end: Int) = SmartActionMatch(
        start..end,
        SmartAction.Tracking(TrackingCarrier.UPS, "1Z999AA10123456784"),
    )

    @Test fun `no match and no phone means no action`() {
        assertThat(pickNotificationSmartAction(null, null)).isNull()
    }

    @Test fun `a detector match alone is the action`() {
        assertThat(pickNotificationSmartAction(emailMatch(5, 20), null))
            .isEqualTo(SmartAction.Email("bob@example.com"))
    }

    @Test fun `a phone alone is a call action`() {
        assertThat(pickNotificationSmartAction(null, 5 to "+33612345678"))
            .isEqualTo(SmartAction.Call("+33612345678"))
    }

    @Test fun `an earlier phone beats a later detector match`() {
        assertThat(pickNotificationSmartAction(trackingMatch(30, 48), 5 to "+33612345678"))
            .isEqualTo(SmartAction.Call("+33612345678"))
    }

    @Test fun `an earlier detector match beats a later phone`() {
        assertThat(pickNotificationSmartAction(emailMatch(5, 20), 30 to "+33612345678"))
            .isEqualTo(SmartAction.Email("bob@example.com"))
    }

    @Test fun `a tie goes to the detector match`() {
        assertThat(pickNotificationSmartAction(emailMatch(5, 20), 5 to "+33612345678"))
            .isEqualTo(SmartAction.Email("bob@example.com"))
    }

    // 2026-12-29 — Kristin saw the same verification-code pill twice in
    // the shade, above Reply / Copy code / Mark as read. Those chips
    // were not Relay's: Android's notification assistant generates
    // contextual actions from the body (which rides both setContentText
    // and the MessagingStyle message, so it extracted the code twice),
    // duplicating Relay's own "Copy code" action. The notifier opts out
    // of system-generated contextual actions; this wiring guard keeps
    // the opt-out from dropping out in a later edit. Source scan, same
    // pattern as BanniereRoleSmsCablageTest — the builder itself cannot
    // run on plain JVM.
    @Test fun `incoming notification opts out of system contextual actions`() {
        val source = notifierSource()
        assertThat(source.exists()).isTrue()
        assertThat(source.readText())
            .contains(".setAllowSystemGeneratedContextualActions(false)")
    }

    private fun notifierSource(): File {
        val relative =
            "src/main/java/com/relay/sms/system/notifications/IncomingMessageNotifier.kt"
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val inModule = File(dir, relative)
            if (inModule.isFile) return inModule
            val inRepo = File(dir, "app/$relative")
            if (inRepo.isFile) return inRepo
            // Local harness: the repo is a sibling of the working dir.
            val sibling = File(dir, "relay-rename/app/$relative")
            if (sibling.isFile) return sibling
            dir = dir.parentFile
        }
        error("IncomingMessageNotifier.kt not found from ${File("").absolutePath}")
    }
}
