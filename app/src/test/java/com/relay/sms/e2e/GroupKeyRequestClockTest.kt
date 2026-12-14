/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GroupKeyRequestClockTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `one request per group and sender per day, surviving restart`() {
        val file = File(Files.createTempDirectory("gkrc").toFile(), "clock.txt")
        assertThat(GroupKeyRequestClock(file).tryAcquire("g1", "+15550001", now)).isTrue()
        // A fresh instance (process restart / app reopen) still refuses.
        assertThat(
            GroupKeyRequestClock(file).tryAcquire("g1", "+15550001", now + 3_600_000L),
        ).isFalse()
        // After a day it may ask again.
        assertThat(
            GroupKeyRequestClock(file).tryAcquire("g1", "+15550001", now + 86_400_001L),
        ).isTrue()
    }

    @Test
    fun `global daily cap bounds fan-out to all contacts`() {
        val clock = GroupKeyRequestClock(null)
        repeat(GroupKeyRequestClock.MAX_PER_DAY) { i ->
            assertThat(clock.tryAcquire("g$i", "+1555000$i", now)).isTrue()
        }
        assertThat(clock.tryAcquire("gX", "+15559999", now)).isFalse()
    }
}
