/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.carrier

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * The carrier message-blocking detector (2026-12-11): the
 * canonical carrier notice and its close variants match;
 * ordinary user text merely mentioning blocking never does.
 */
class CarrierBlockNoticeTest {

    @Test
    fun `the canonical carrier notice matches`() {
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Free Msg: Unable to send message - Message Blocking is active",
            ),
        ).isTrue()
    }

    @Test
    fun `case and punctuation variants match`() {
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "FREE MSG: unable to send message. Message blocking is active.",
            ),
        ).isTrue()
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Free Msg - Unable to send message — message blocking is active!",
            ),
        ).isTrue()
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "  free   msg:  Unable to send message - Message Blocking is active  ",
            ),
        ).isTrue()
    }

    @Test
    fun `the full phrase pair matches without the prefix`() {
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Unable to send message - Message Blocking is active",
            ),
        ).isTrue()
    }

    @Test
    fun `the prefix with blocking semantics matches`() {
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Free Msg: Message blocking is active on your line.",
            ),
        ).isTrue()
    }

    @Test
    fun `ordinary text mentioning blocking does not match`() {
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "I think message blocking is active on your phone",
            ),
        ).isFalse()
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "blocking is active lol, my carrier is the worst",
            ),
        ).isFalse()
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Unable to send message, are you blocking me?",
            ),
        ).isFalse()
    }

    @Test
    fun `other carrier free messages do not match`() {
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Free Msg: Your bill is ready to view online.",
            ),
        ).isFalse()
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Free Msg: Unable to send message - invalid destination.",
            ),
        ).isFalse()
    }

    @Test
    fun `a long message quoting the phrase does not match`() {
        val quoted = "Look what my carrier sent me earlier today, it said " +
            "Free Msg: Unable to send message - Message Blocking is active " +
            "and then it happened again twice more, so annoying"
        assertThat(CarrierBlockNotice.isCarrierBlockNotice(quoted)).isFalse()
    }

    @Test
    fun `empty and ordinary messages do not match`() {
        assertThat(CarrierBlockNotice.isCarrierBlockNotice("")).isFalse()
        assertThat(CarrierBlockNotice.isCarrierBlockNotice("See you at 7!")).isFalse()
    }

    @Test
    fun `an ordinary outgoing text with a drive link does not match`() {
        // 2026-12-29 field report: a friend's own sent text was
        // believed treated as carrier blocking. It cannot match
        // this detector — no blocking phrase, and the normalized
        // body is over the notice length cap — and outgoing rows
        // never reach the detector at all (live receiver is
        // incoming-only; bulk import gates on INCOMING). The
        // cooldown she saw must have come from a real carrier
        // notice reply (hidden pre-audit) or an earlier episode.
        // Link id replaced with a same-shape placeholder.
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Hey this is Henry. This is the messages for Dan " +
                    "for the commercial he needed. Thanks " +
                    "https://drive.google.com/drive/folders/" +
                    "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA?usp=drive_link",
            ),
        ).isFalse()
    }

    @Test
    fun `substring lookalikes do not match`() {
        // Word boundaries (2026-12-29 audit): these contain
        // "blocking is active" only as a substring.
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Free Msg: unblocking is active",
            ),
        ).isFalse()
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Free Msg: blocking is actively being investigated",
            ),
        ).isFalse()
        assertThat(
            CarrierBlockNotice.isCarrierBlockNotice(
                "Free Msgx: blocking is active",
            ),
        ).isFalse()
    }
}
