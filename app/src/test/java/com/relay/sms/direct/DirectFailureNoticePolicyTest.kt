/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.E2eNoticeKind
import org.junit.jupiter.api.Test

/**
 * The two direct-failure pills (Kristin, 2026-12-30):
 * no path on this phone vs. tried and the peer never
 * answered, plus the media variants. The
 * honest-detection rule is the point: local Wi-Fi
 * without internet still tries.
 */
class DirectFailureNoticePolicyTest {

    private fun snapshot(
        wifi: Boolean = false,
        cellular: Boolean = false,
        ethernet: Boolean = false,
        vpn: Boolean = false,
        internet: Boolean = false,
    ) = DirectFailureNoticePolicy.NetworkSnapshot(
        wifi = wifi,
        cellular = cellular,
        ethernet = ethernet,
        vpn = vpn,
        internet = internet,
    )

    @Test
    fun `no networks at all is no path`() {
        assertThat(DirectFailureNoticePolicy.classify(emptyList()))
            .isEqualTo(DirectFailureNoticePolicy.NetworkPath.NO_PATH)
    }

    @Test
    fun `cellular without internet and no local transport is no path`() {
        assertThat(
            DirectFailureNoticePolicy.classify(
                listOf(snapshot(cellular = true, internet = false)),
            ),
        ).isEqualTo(DirectFailureNoticePolicy.NetworkPath.NO_PATH)
    }

    @Test
    fun `wifi without internet is local only and still tries`() {
        assertThat(
            DirectFailureNoticePolicy.classify(
                listOf(snapshot(wifi = true, internet = false)),
            ),
        ).isEqualTo(DirectFailureNoticePolicy.NetworkPath.LOCAL_ONLY)
    }

    @Test
    fun `ethernet without internet is local only`() {
        assertThat(
            DirectFailureNoticePolicy.classify(
                listOf(snapshot(ethernet = true, internet = false)),
            ),
        ).isEqualTo(DirectFailureNoticePolicy.NetworkPath.LOCAL_ONLY)
    }

    @Test
    fun `any internet network is usable even beside a dead one`() {
        assertThat(
            DirectFailureNoticePolicy.classify(
                listOf(
                    snapshot(cellular = true, internet = false),
                    snapshot(wifi = true, vpn = true, internet = true),
                ),
            ),
        ).isEqualTo(DirectFailureNoticePolicy.NetworkPath.USABLE)
    }

    @Test
    fun `unreadable platform state is unknown never no path`() {
        assertThat(DirectFailureNoticePolicy.classify(null))
            .isEqualTo(DirectFailureNoticePolicy.NetworkPath.UNKNOWN)
    }

    @Test
    fun `thread arm kind follows the path`() {
        assertThat(
            DirectFailureNoticePolicy.kindFor(
                DirectFailureNoticePolicy.Arm.THREAD,
                DirectFailureNoticePolicy.NetworkPath.NO_PATH,
            ),
        ).isEqualTo(E2eNoticeKind.DIRECT_NO_INTERNET)
        for (path in listOf(
            DirectFailureNoticePolicy.NetworkPath.USABLE,
            DirectFailureNoticePolicy.NetworkPath.LOCAL_ONLY,
            DirectFailureNoticePolicy.NetworkPath.UNKNOWN,
        )) {
            assertThat(
                DirectFailureNoticePolicy.kindFor(
                    DirectFailureNoticePolicy.Arm.THREAD,
                    path,
                ),
            ).isEqualTo(E2eNoticeKind.DIRECT_PEER_OFFLINE)
        }
    }

    @Test
    fun `media arm kind follows the path`() {
        assertThat(
            DirectFailureNoticePolicy.kindFor(
                DirectFailureNoticePolicy.Arm.MEDIA,
                DirectFailureNoticePolicy.NetworkPath.NO_PATH,
            ),
        ).isEqualTo(E2eNoticeKind.DIRECT_MEDIA_NO_INTERNET)
        assertThat(
            DirectFailureNoticePolicy.kindFor(
                DirectFailureNoticePolicy.Arm.MEDIA,
                DirectFailureNoticePolicy.NetworkPath.LOCAL_ONLY,
            ),
        ).isEqualTo(E2eNoticeKind.DIRECT_CONNECT_FAILED)
    }

    @Test
    fun `thread kinds need an encrypted extras capable peer`() {
        for (kind in listOf(
            E2eNoticeKind.DIRECT_NO_INTERNET,
            E2eNoticeKind.DIRECT_PEER_OFFLINE,
        )) {
            assertThat(
                DirectFailureNoticePolicy.mayRecord(
                    kind = kind,
                    peerEncrypted = true,
                    webrtcExtrasCapable = true,
                    directMediaCapable = false,
                ),
            ).isTrue()
            assertThat(
                DirectFailureNoticePolicy.mayRecord(
                    kind = kind,
                    peerEncrypted = true,
                    webrtcExtrasCapable = false,
                    directMediaCapable = true,
                ),
            ).isFalse()
            assertThat(
                DirectFailureNoticePolicy.mayRecord(
                    kind = kind,
                    peerEncrypted = false,
                    webrtcExtrasCapable = true,
                    directMediaCapable = true,
                ),
            ).isFalse()
        }
    }

    @Test
    fun `media kinds need an encrypted direct media capable peer`() {
        for (kind in listOf(
            E2eNoticeKind.DIRECT_MEDIA_NO_INTERNET,
            E2eNoticeKind.DIRECT_CONNECT_FAILED,
        )) {
            assertThat(
                DirectFailureNoticePolicy.mayRecord(
                    kind = kind,
                    peerEncrypted = true,
                    webrtcExtrasCapable = false,
                    directMediaCapable = true,
                ),
            ).isTrue()
            assertThat(
                DirectFailureNoticePolicy.mayRecord(
                    kind = kind,
                    peerEncrypted = true,
                    webrtcExtrasCapable = true,
                    directMediaCapable = false,
                ),
            ).isFalse()
            assertThat(
                DirectFailureNoticePolicy.mayRecord(
                    kind = kind,
                    peerEncrypted = false,
                    webrtcExtrasCapable = true,
                    directMediaCapable = true,
                ),
            ).isFalse()
        }
    }

    @Test
    fun `non failure kinds never record through this policy`() {
        assertThat(
            DirectFailureNoticePolicy.mayRecord(
                kind = E2eNoticeKind.ACTIVATED,
                peerEncrypted = true,
                webrtcExtrasCapable = true,
                directMediaCapable = true,
            ),
        ).isFalse()
    }
}
