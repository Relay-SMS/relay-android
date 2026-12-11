/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.system.receiver

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.ext.stripMmsAddressSuffix
import org.junit.Test

class MmsWapPushReceiverTest {

    @Test
    fun `auto-download cap is an internal sanity limit, not a 1 MiB user limit`() {
        assertThat(MmsWapPushReceiver.MAX_AUTO_DOWNLOAD_BYTES)
            .isEqualTo(100L * 1024L * 1024L)
        assertThat(2L * 1024L * 1024L)
            .isLessThan(MmsWapPushReceiver.MAX_AUTO_DOWNLOAD_BYTES)
    }

    @Test
    fun `gateway PLMN suffix is stripped from the sender address`() {
        assertThat("+15551234567/TYPE=PLMN".stripMmsAddressSuffix())
            .isEqualTo("+15551234567")
    }
}
